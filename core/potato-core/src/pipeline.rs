//! Multi-core full-resolution film rendering pipeline:
//! Exposure -> HDR Highlight Roll-off -> 33^3 Tetrahedral LUT -> Halation -> Vignette -> Scale-aware Grain -> JPEG.
//!
//! 50–200MP zero-copy strip optimization:
//! - Standard 8-bit JPEG negatives (`PixelBuffer::Srgb8`) are graded **in-place** in parallel 64-row bands,
//!   requiring zero full-resolution temporary allocations (peak RAM at 200MP = 600 MB single buffer).
//! - Ultra HDR negatives (`PixelBuffer::LinearFp16`) drop their 16-bit buffer immediately before JPEG encoding.

use jpeg_encoder::{ColorType, Encoder};
use rayon::prelude::*;

use crate::color::{
    hdr_rolloff_rgb, linear_to_srgb, linear_to_srgb8_fast, srgb8_to_linear_lut, LINEAR_FP_INV,
};
use crate::exposure::exposure_gain;
use crate::film::{get_film, FilmSpec, Lut3DFloat};
use crate::negative::{decode_negative_bytes, resize_linear, LinearImage, PixelBuffer};
use crate::PotatoError;

const STRIP_ROWS: usize = 64;

#[derive(Debug, Clone, uniffi::Record)]
pub struct RenderRequest {
    pub negative_path: String,
    pub film_id: String,
    /// Post-shot exposure wheel offset in stops (`-2.0 ..= +2.0`).
    pub edit_ev: f32,
    pub output_path: String,
    pub thumb_path: String,
    pub jpeg_quality: u8,
    pub max_long_edge: Option<u32>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct RenderOutput {
    pub width: u32,
    pub height: u32,
    pub is_ultra_hdr_source: bool,
    pub elapsed_ms: u64,
}

/// RGBA8 preview frame returned by `EditSession` for zero-copy Android `Bitmap.copyPixelsFromBuffer`.
#[derive(Debug, Clone, uniffi::Record)]
pub struct PreviewFrame {
    pub width: u32,
    pub height: u32,
    pub is_ultra_hdr_source: bool,
    pub rgba_bytes: Vec<u8>,
    pub elapsed_ms: u64,
}

/// Cached in-memory linear HDR proxy negative for instant (<15 ms) interactive post-shot EV wheel dragging.
#[derive(uniffi::Object)]
pub struct EditSession {
    proxy: LinearImage,
    halation_small: Option<LinearImage>,
    film: &'static FilmSpec,
    lut: &'static Lut3DFloat,
    seed: u32,
}

#[uniffi::export]
impl EditSession {
    #[uniffi::constructor]
    pub fn open(
        negative_path: String,
        film_id: String,
        max_preview_edge: u32,
    ) -> Result<std::sync::Arc<Self>, PotatoError> {
        let (film, lut) = get_film(&film_id)
            .ok_or(PotatoError::InvalidFilm(film_id))?;
        let bytes = std::fs::read(&negative_path)
            .map_err(|e| PotatoError::Io(format!("Read {negative_path}: {e}")))?;
        let edge = max_preview_edge.clamp(320, 2560);
        let proxy = decode_negative_bytes(&bytes, Some(edge))?;
        let halation_small = if film.halation.amount > 1e-4 {
            let (pw, ph) = halation_proxy_dims(&proxy);
            Some(resize_linear(&proxy, pw, ph))
        } else {
            None
        };
        let seed = proxy.checksum_seed();
        Ok(std::sync::Arc::new(Self {
            proxy,
            halation_small,
            film,
            lut,
            seed,
        }))
    }

    pub fn is_ultra_hdr(&self) -> bool {
        self.proxy.is_ultra_hdr
    }

    pub fn width(&self) -> u32 {
        self.proxy.width as u32
    }

    pub fn height(&self) -> u32 {
        self.proxy.height as u32
    }

    /// Renders the cached linear HDR proxy at `edit_ev` (`-2.0 ..= +2.0`) directly to RGBA8 bytes in one pass.
    pub fn render_preview(&self, edit_ev: f32) -> PreviewFrame {
        let t0 = std::time::Instant::now();
        let u = RenderUniforms::with_halation_source(
            &self.proxy,
            self.halation_small.as_ref(),
            self.film,
            edit_ev,
            self.seed,
        );
        let (w, h) = (self.proxy.width, self.proxy.height);
        let mut rgba = vec![0u8; w * h * 4];
        let strip_bytes = w * 4 * STRIP_ROWS;
        let srgb_lut = srgb8_to_linear_lut();

        rgba.par_chunks_mut(strip_bytes)
            .enumerate()
            .for_each(|(band_idx, band)| {
                let y_start = band_idx * STRIP_ROWS;
                for (local_y, row_out) in band.chunks_exact_mut(w * 4).enumerate() {
                    let y = y_start + local_y;
                    let ny = (y as f32 + 0.5) * u.inv_h;
                    let dy = (ny - 0.5) * 2.0 * u.aspect_y;
                    let gy = y as f32 * u.grain_coord_scale;
                    match &self.proxy.buffer {
                        PixelBuffer::Srgb8(bytes) => {
                            let src_row = &bytes[y * w * 3..(y + 1) * w * 3];
                            for x in 0..w {
                                let si = x * 3;
                                let di = x * 4;
                                let lin = [
                                    srgb_lut[src_row[si] as usize],
                                    srgb_lut[src_row[si + 1] as usize],
                                    srgb_lut[src_row[si + 2] as usize],
                                ];
                                let px = u.shade_pixel(self.lut, x, ny, dy, gy, lin);
                                row_out[di] = px[0];
                                row_out[di + 1] = px[1];
                                row_out[di + 2] = px[2];
                                row_out[di + 3] = 255;
                            }
                        }
                        PixelBuffer::LinearFp16(words) => {
                            let src_row = &words[y * w * 3..(y + 1) * w * 3];
                            for x in 0..w {
                                let si = x * 3;
                                let di = x * 4;
                                let lin = [
                                    src_row[si] as f32 * LINEAR_FP_INV,
                                    src_row[si + 1] as f32 * LINEAR_FP_INV,
                                    src_row[si + 2] as f32 * LINEAR_FP_INV,
                                ];
                                let px = u.shade_pixel(self.lut, x, ny, dy, gy, lin);
                                row_out[di] = px[0];
                                row_out[di + 1] = px[1];
                                row_out[di + 2] = px[2];
                                row_out[di + 3] = 255;
                            }
                        }
                    }
                }
            });

        PreviewFrame {
            width: w as u32,
            height: h as u32,
            is_ultra_hdr_source: self.proxy.is_ultra_hdr,
            rgba_bytes: rgba,
            elapsed_ms: t0.elapsed().as_millis() as u64,
        }
    }
}

/// Full pipeline entry point from file paths (used by Android via UniFFI and by `potato-cli`).
pub fn render_file(req: &RenderRequest) -> Result<RenderOutput, PotatoError> {
    let started = std::time::Instant::now();
    let (film, lut) = get_film(&req.film_id)
        .ok_or_else(|| PotatoError::InvalidFilm(req.film_id.clone()))?;

    let bytes = std::fs::read(&req.negative_path)
        .map_err(|e| PotatoError::Io(format!("Read {}: {e}", req.negative_path)))?;
    let neg = decode_negative_bytes(&bytes, req.max_long_edge)?;
    // Free compressed input file bytes immediately
    drop(bytes);

    let (w, h) = (neg.width, neg.height);
    let is_hdr = neg.is_ultra_hdr;
    let seed = neg.checksum_seed();

    // Generate the 512px thumbnail BEFORE consuming `neg` in-place
    if !req.thumb_path.is_empty() {
        let (tw, th, thumb_rgb) = build_thumbnail_from_linear(&neg, film, lut, req.edit_ev, seed, 512);
        encode_jpeg_file(&req.thumb_path, tw, th, &thumb_rgb, 88)?;
    }

    // Zero-copy in-place render for 8-bit negatives; drops 16-bit HDR buffer right before JPEG encode
    let rgb_out = render_owned_image(neg, film, lut, req.edit_ev, seed);
    encode_jpeg_file(&req.output_path, w, h, &rgb_out, req.jpeg_quality.clamp(70, 100))?;

    Ok(RenderOutput {
        width: w as u32,
        height: h as u32,
        is_ultra_hdr_source: is_hdr,
        elapsed_ms: started.elapsed().as_millis() as u64,
    })
}

struct RenderUniforms {
    gain: f32,
    grain_coord_scale: f32,
    grain_amt: f32,
    vig_amt: f32,
    hal_amt: f32,
    inv_w: f32,
    inv_h: f32,
    aspect_x: f32,
    aspect_y: f32,
    seed: u32,
    halation_proxy: Option<HalationProxy>,
}

impl RenderUniforms {
    fn new(neg: &LinearImage, film: &FilmSpec, edit_ev: f32, seed: u32) -> Self {
        Self::with_halation_source(neg, None, film, edit_ev, seed)
    }

    fn with_halation_source(
        neg: &LinearImage,
        halation_small: Option<&LinearImage>,
        film: &FilmSpec,
        edit_ev: f32,
        seed: u32,
    ) -> Self {
        let (w, h) = (neg.width, neg.height);
        let gain = exposure_gain(edit_ev.clamp(-4.0, 4.0));
        let halation_proxy = if film.halation.amount > 1e-4 {
            match halation_small {
                Some(small) => Some(compute_halation_from_small(
                    small,
                    gain,
                    film.halation.threshold,
                    film.halation.radius,
                )),
                None => Some(compute_halation_proxy(
                    neg,
                    gain,
                    film.halation.threshold,
                    film.halation.radius,
                )),
            }
        } else {
            None
        };
        let long_edge = w.max(h).max(1) as f32;
        Self {
            gain,
            grain_coord_scale: (2400.0 / long_edge) / film.grain.size.max(0.25),
            grain_amt: film.grain.amount,
            vig_amt: film.vignette.amount,
            hal_amt: film.halation.amount,
            inv_w: 1.0 / w as f32,
            inv_h: 1.0 / h as f32,
            aspect_x: w as f32 / long_edge,
            aspect_y: h as f32 / long_edge,
            seed,
            halation_proxy,
        }
    }

    #[inline(always)]
    fn shade_pixel(&self, lut: &Lut3DFloat, x: usize, ny: f32, dy: f32, gy: f32, lin_in: [f32; 3]) -> [u8; 3] {
        let nx = (x as f32 + 0.5) * self.inv_w;
        let dx = (nx - 0.5) * 2.0 * self.aspect_x;

        let exposed = [lin_in[0] * self.gain, lin_in[1] * self.gain, lin_in[2] * self.gain];
        let rolled = hdr_rolloff_rgb(exposed);
        let srgb_coords = [
            linear_to_srgb(rolled[0]),
            linear_to_srgb(rolled[1]),
            linear_to_srgb(rolled[2]),
        ];
        let mut rgb = lut.sample_tetra(srgb_coords);

        if let Some(ref proxy) = self.halation_proxy {
            let glow = proxy.sample_bilinear(nx, ny) * self.hal_amt;
            rgb[0] += glow * 0.85;
            rgb[1] += glow * 0.22;
            rgb[2] += glow * 0.05;
        }

        if self.vig_amt > 1e-4 {
            let r2 = dx * dx + dy * dy;
            let falloff = (1.0 - self.vig_amt * r2 * 0.85).clamp(0.25, 1.0);
            rgb[0] *= falloff;
            rgb[1] *= falloff;
            rgb[2] *= falloff;
        }

        if self.grain_amt > 1e-4 {
            let gx = x as f32 * self.grain_coord_scale;
            let n = film_grain_noise(gx, gy, self.seed);
            let luma = (0.2126 * rgb[0] + 0.7152 * rgb[1] + 0.0722 * rgb[2]).clamp(0.0, 1.0);
            let weight = (4.0 * luma.sqrt() * (1.0 - luma * 0.88)).clamp(0.0, 1.0);
            let delta = n * self.grain_amt * 0.14 * weight;
            let factor = (1.0 + delta / luma.sqrt().max(0.18)).max(0.0);
            rgb[0] *= factor;
            rgb[1] *= factor;
            rgb[2] *= factor;
        }

        [
            linear_to_srgb8_fast(rgb[0]),
            linear_to_srgb8_fast(rgb[1]),
            linear_to_srgb8_fast(rgb[2]),
        ]
    }
}

/// Consumes `neg`, mutating 8-bit `Srgb8` buffers **in-place** in 64-row parallel strips (zero copy!).
pub fn render_owned_image(
    neg: LinearImage,
    film: &FilmSpec,
    lut: &Lut3DFloat,
    edit_ev: f32,
    seed: u32,
) -> Vec<u8> {
    let u = RenderUniforms::new(&neg, film, edit_ev, seed);
    let w = neg.width;
    let h = neg.height;

    match neg.buffer {
        PixelBuffer::Srgb8(mut buf) => {
            let srgb_lut = srgb8_to_linear_lut();
            let strip_bytes = w * 3 * STRIP_ROWS;
            buf.par_chunks_mut(strip_bytes)
                .enumerate()
                .for_each(|(band_idx, band)| {
                    let y_start = band_idx * STRIP_ROWS;
                    for (local_y, row) in band.chunks_exact_mut(w * 3).enumerate() {
                        let y = y_start + local_y;
                        let ny = (y as f32 + 0.5) * u.inv_h;
                        let dy = (ny - 0.5) * 2.0 * u.aspect_y;
                        let gy = y as f32 * u.grain_coord_scale;
                        for x in 0..w {
                            let i = x * 3;
                            let lin = [
                                srgb_lut[row[i] as usize],
                                srgb_lut[row[i + 1] as usize],
                                srgb_lut[row[i + 2] as usize],
                            ];
                            let out = u.shade_pixel(lut, x, ny, dy, gy, lin);
                            row[i] = out[0];
                            row[i + 1] = out[1];
                            row[i + 2] = out[2];
                        }
                    }
                });
            buf
        }
        PixelBuffer::LinearFp16(words) => {
            let mut out = vec![0u8; w * h * 3];
            let strip_bytes = w * 3 * STRIP_ROWS;
            out.par_chunks_mut(strip_bytes)
                .enumerate()
                .for_each(|(band_idx, band)| {
                    let y_start = band_idx * STRIP_ROWS;
                    for (local_y, row_out) in band.chunks_exact_mut(w * 3).enumerate() {
                        let y = y_start + local_y;
                        let src_row = &words[y * w * 3..(y + 1) * w * 3];
                        let ny = (y as f32 + 0.5) * u.inv_h;
                        let dy = (ny - 0.5) * 2.0 * u.aspect_y;
                        let gy = y as f32 * u.grain_coord_scale;
                        for x in 0..w {
                            let i = x * 3;
                            let lin = [
                                src_row[i] as f32 * LINEAR_FP_INV,
                                src_row[i + 1] as f32 * LINEAR_FP_INV,
                                src_row[i + 2] as f32 * LINEAR_FP_INV,
                            ];
                            let px = u.shade_pixel(lut, x, ny, dy, gy, lin);
                            row_out[i] = px[0];
                            row_out[i + 1] = px[1];
                            row_out[i + 2] = px[2];
                        }
                    }
                });
            out
        }
    }
}

/// Non-consuming render (used by `EditSession` cached previews, thumbnails, and contact sheets).
pub fn render_linear_image(
    neg: &LinearImage,
    film: &FilmSpec,
    lut: &Lut3DFloat,
    edit_ev: f32,
    seed: u32,
) -> Vec<u8> {
    let u = RenderUniforms::new(neg, film, edit_ev, seed);
    let (w, h) = (neg.width, neg.height);
    let mut out = vec![0u8; w * h * 3];
    let strip_bytes = w * 3 * STRIP_ROWS;
    let srgb_lut = srgb8_to_linear_lut();

    out.par_chunks_mut(strip_bytes)
        .enumerate()
        .for_each(|(band_idx, band)| {
            let y_start = band_idx * STRIP_ROWS;
            for (local_y, row_out) in band.chunks_exact_mut(w * 3).enumerate() {
                let y = y_start + local_y;
                let ny = (y as f32 + 0.5) * u.inv_h;
                let dy = (ny - 0.5) * 2.0 * u.aspect_y;
                let gy = y as f32 * u.grain_coord_scale;
                match &neg.buffer {
                    PixelBuffer::Srgb8(bytes) => {
                        let src_row = &bytes[y * w * 3..(y + 1) * w * 3];
                        for x in 0..w {
                            let i = x * 3;
                            let lin = [
                                srgb_lut[src_row[i] as usize],
                                srgb_lut[src_row[i + 1] as usize],
                                srgb_lut[src_row[i + 2] as usize],
                            ];
                            let px = u.shade_pixel(lut, x, ny, dy, gy, lin);
                            row_out[i..i + 3].copy_from_slice(&px);
                        }
                    }
                    PixelBuffer::LinearFp16(words) => {
                        let src_row = &words[y * w * 3..(y + 1) * w * 3];
                        for x in 0..w {
                            let i = x * 3;
                            let lin = [
                                src_row[i] as f32 * LINEAR_FP_INV,
                                src_row[i + 1] as f32 * LINEAR_FP_INV,
                                src_row[i + 2] as f32 * LINEAR_FP_INV,
                            ];
                            let px = u.shade_pixel(lut, x, ny, dy, gy, lin);
                            row_out[i..i + 3].copy_from_slice(&px);
                        }
                    }
                }
            }
        });

    out
}

fn build_thumbnail_from_linear(
    neg: &LinearImage,
    film: &FilmSpec,
    lut: &Lut3DFloat,
    edit_ev: f32,
    seed: u32,
    max_edge: usize,
) -> (usize, usize, Vec<u8>) {
    let long = neg.width.max(neg.height).max(1);
    let scale = (max_edge as f32 / long as f32).min(1.0);
    let tw = ((neg.width as f32 * scale).round() as usize).max(1);
    let th = ((neg.height as f32 * scale).round() as usize).max(1);
    let small = resize_linear(neg, tw, th);
    let rgb = render_owned_image(small, film, lut, edit_ev, seed);
    (tw, th, rgb)
}

pub fn encode_jpeg_file(path: &str, w: usize, h: usize, rgb: &[u8], quality: u8) -> Result<(), PotatoError> {
    if let Some(parent) = std::path::Path::new(path).parent() {
        if !parent.as_os_str().is_empty() {
            std::fs::create_dir_all(parent)
                .map_err(|e| PotatoError::Io(format!("Create dir {}: {e}", parent.display())))?;
        }
    }
    let encoder = Encoder::new_file(path, quality)
        .map_err(|e| PotatoError::Encode(format!("Create JPEG {path}: {e}")))?;
    encoder
        .encode(rgb, w as u16, h as u16, ColorType::Rgb)
        .map_err(|e| PotatoError::Encode(format!("Encode JPEG {path}: {e}")))?;
    Ok(())
}

#[inline]
pub fn film_grain_noise(x: f32, y: f32, seed: u32) -> f32 {
    let coarse = value_noise_2d(x, y, seed);
    let fine = value_noise_2d(x * 2.17 + 19.3, y * 2.17 + 7.1, seed ^ 0x9E37_79B9);
    (coarse * 0.68 + fine * 0.32) * 2.0 - 1.0
}

#[inline]
fn value_noise_2d(x: f32, y: f32, seed: u32) -> f32 {
    let x0 = x.floor();
    let y0 = y.floor();
    let fx = x - x0;
    let fy = y - y0;
    let ux = fx * fx * (3.0 - 2.0 * fx);
    let uy = fy * fy * (3.0 - 2.0 * fy);

    let ix = x0 as i32;
    let iy = y0 as i32;
    let n00 = hash2d(ix, iy, seed);
    let n10 = hash2d(ix + 1, iy, seed);
    let n01 = hash2d(ix, iy + 1, seed);
    let n11 = hash2d(ix + 1, iy + 1, seed);

    let nx0 = n00 + (n10 - n00) * ux;
    let nx1 = n01 + (n11 - n01) * ux;
    nx0 + (nx1 - nx0) * uy
}

#[inline]
fn hash2d(x: i32, y: i32, seed: u32) -> f32 {
    let mut h = (x as u32).wrapping_mul(0x27D4_EB2D) ^ (y as u32).wrapping_mul(0x1656_67B1) ^ seed;
    h ^= h >> 15;
    h = h.wrapping_mul(0x85EB_CA6B);
    h ^= h >> 13;
    (h & 0x00FF_FFFF) as f32 * (1.0 / 16_777_215.0)
}

struct HalationProxy {
    w: usize,
    h: usize,
    data: Vec<f32>,
}

impl HalationProxy {
    #[inline]
    fn sample_bilinear(&self, u: f32, v: f32) -> f32 {
        let gx = (u * self.w as f32 - 0.5).clamp(0.0, (self.w - 1) as f32);
        let gy = (v * self.h as f32 - 0.5).clamp(0.0, (self.h - 1) as f32);
        let x0 = gx.floor() as usize;
        let y0 = gy.floor() as usize;
        let x1 = (x0 + 1).min(self.w - 1);
        let y1 = (y0 + 1).min(self.h - 1);
        let fx = gx - x0 as f32;
        let fy = gy - y0 as f32;
        let v00 = self.data[y0 * self.w + x0];
        let v10 = self.data[y0 * self.w + x1];
        let v01 = self.data[y1 * self.w + x0];
        let v11 = self.data[y1 * self.w + x1];
        (v00 * (1.0 - fx) + v10 * fx) * (1.0 - fy) + (v01 * (1.0 - fx) + v11 * fx) * fy
    }
}

fn halation_proxy_dims(neg: &LinearImage) -> (usize, usize) {
    let long = neg.width.max(neg.height).max(1);
    let proxy_long = 480usize.min(long);
    let scale = proxy_long as f32 / long as f32;
    let pw = ((neg.width as f32 * scale).round() as usize).max(4);
    let ph = ((neg.height as f32 * scale).round() as usize).max(4);
    (pw, ph)
}

fn compute_halation_proxy(neg: &LinearImage, gain: f32, threshold: f32, radius_frac: f32) -> HalationProxy {
    let (pw, ph) = halation_proxy_dims(neg);
    let small = resize_linear(neg, pw, ph);
    compute_halation_from_small(&small, gain, threshold, radius_frac)
}

fn compute_halation_from_small(small: &LinearImage, gain: f32, threshold: f32, radius_frac: f32) -> HalationProxy {
    let (pw, ph) = (small.width, small.height);
    let thresh_lin = threshold.powi(2) * 0.85;
    let mut energy = vec![0.0f32; pw * ph];
    for (i, slot) in energy.iter_mut().enumerate() {
        let rgb = small.read_linear_rgb(i);
        let r = rgb[0] * gain;
        let g = rgb[1] * gain;
        let b = rgb[2] * gain;
        let peak = (0.35 * r + 0.50 * g + 0.15 * b).max(r * 0.85);
        if peak > thresh_lin {
            let excess = peak - thresh_lin;
            *slot = (excess / (1.0 + excess)) * 1.4;
        }
    }

    let sigma = (radius_frac * pw.max(ph) as f32).clamp(1.2, 24.0);
    let kernel = gaussian_kernel(sigma);
    let half = kernel.len() / 2;

    let mut tmp = vec![0.0f32; pw * ph];
    tmp.par_chunks_mut(pw)
        .enumerate()
        .for_each(|(y, dst)| {
            let row = &energy[y * pw..(y + 1) * pw];
            for (x, out_val) in dst.iter_mut().enumerate() {
                let mut sum = 0.0;
                for (k, &w) in kernel.iter().enumerate() {
                    let sx = (x as isize + k as isize - half as isize).clamp(0, pw as isize - 1) as usize;
                    sum += row[sx] * w;
                }
                *out_val = sum;
            }
        });
    energy.par_chunks_mut(pw)
        .enumerate()
        .for_each(|(y, dst)| {
            for (x, out_val) in dst.iter_mut().enumerate() {
                let mut sum = 0.0;
                for (k, &w) in kernel.iter().enumerate() {
                    let sy = (y as isize + k as isize - half as isize).clamp(0, ph as isize - 1) as usize;
                    sum += tmp[sy * pw + x] * w;
                }
                *out_val = sum;
            }
        });

    HalationProxy { w: pw, h: ph, data: energy }
}

fn gaussian_kernel(sigma: f32) -> Vec<f32> {
    let radius = ((sigma * 2.5).ceil() as usize).clamp(1, 48);
    let mut k = Vec::with_capacity(radius * 2 + 1);
    let denom = 2.0 * sigma * sigma;
    let mut sum = 0.0f32;
    for i in -(radius as isize)..=(radius as isize) {
        let w = (-(i * i) as f32 / denom).exp();
        k.push(w);
        sum += w;
    }
    for w in &mut k {
        *w /= sum;
    }
    k
}
