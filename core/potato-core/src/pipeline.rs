//! Multi-core full-resolution film rendering pipeline (physically ordered):
//!
//! phone JPEG / Ultra HDR -> de-process to scene light -> exposure (EV) & white balance (WB) ->
//! optional 3D Xenon flash relighting -> lens vignette ->
//! optional optical lens filter (Black Mist / White Mist / Anamorphic Glare / 3D Atmos Mist) ->
//! halation (back-scattered light re-exposing mostly the red record) -> log2 encode ->
//! **LUT 1** (spectral layer exposure, DIR couplers, H&D curves -> dye densities) ->
//! **per-layer density grain** -> **LUT 2** (dyes -> scan / print / projection -> display) -> JPEG.
//!
//! 50–200MP zero-copy strip optimisation:
//! - Standard 8-bit JPEG negatives (`PixelBuffer::Srgb8`) are graded **in-place** in parallel 64-row bands.
//! - Ultra HDR negatives (`PixelBuffer::LinearFp16`) drop their 16-bit buffer immediately before JPEG encoding.

use std::sync::{Arc, Mutex};

use jpeg_encoder::{ColorType, Encoder};
use rayon::prelude::*;

use crate::color::{deprocess_rgb, desaturate_isp, fast_log2, srgb8_to_scene_lut, LINEAR_FP_INV};
use crate::date_stamp::{apply_date_stamp_rgb, apply_date_stamp_rgba, DateStampSpec};
use crate::emulsion::{LOG_MAX, LOG_MIN, MID_GREY};
use crate::exposure::{exposure_gain, wb_rgb_gains};
use crate::film::{get_film, halation_threshold_linear, FilmLuts, FilmSpec};
use crate::flash::{FlashGeometry, FlashUniforms, RawDepthMap};
use crate::lens_filter::{LensFilterSpec, OpticalFilterUniforms};
use crate::negative::{
    combine_double_exposure, decode_negative_bytes_cropped, resize_linear, LinearImage, PixelBuffer,
};
use crate::PotatoError;

const STRIP_ROWS: usize = 64;

#[inline]
fn sanitize_ev(ev: f32) -> f32 {
    if ev.is_finite() { ev.clamp(-4.0, 4.0) } else { 0.0 }
}

#[inline]
fn sanitize_wb(wb: f32) -> f32 {
    if wb.is_finite() { wb.clamp(-100.0, 100.0) } else { 0.0 }
}

#[inline]
fn sanitize_flash(strength: f32) -> f32 {
    if strength.is_finite() { strength.clamp(0.0, 1.0) } else { 0.0 }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct RenderRequest {
    pub negative_path: String,
    /// Optional second exposure negative for physical additive double exposure (`files/negatives/{id}_2.jpg`).
    pub second_negative_path: Option<String>,
    pub film_id: String,
    /// Post-shot exposure wheel offset in stops (`-2.0 ..= +2.0`).
    pub edit_ev: f32,
    /// Post-shot white balance temperature offset (`-100.0 ..= +100.0`, `0.0` = neutral).
    pub edit_wb: f32,
    /// Non-destructive 3D Xenon film flash strength (`0.0 ..= 1.0`, `0.0` = disabled).
    pub flash_strength: f32,
    /// Optional path to a `PDEP` monocular inverse-depth map file (`files/depth/{id}.bin`).
    pub depth_map_path: Option<String>,
    /// Capture-time optical lens filter ID (`"none"`, `"black_mist"`, `"white_mist"`, `"glare"`, `"atmos"`).
    pub lens_filter_type: String,
    /// Capture-time optical lens filter strength grade (`0` = Off, `1..=3` = Light / Medium / Strong).
    pub lens_filter_strength: u8,
    pub output_path: String,
    pub thumb_path: String,
    pub jpeg_quality: u8,
    pub max_long_edge: Option<u32>,
    /// Optional target aspect ratio (`long / short >= 1.0`, orientation-aware center crop).
    pub aspect_ratio: Option<f32>,
    /// Optional capture-time vintage date/time stamp text (e.g. `"2026/12/29  21:56"`). `None` disables stamp.
    pub date_stamp_text: Option<String>,
    /// Date stamp typography preset (`"quartz"` or `"ccd_pixel"`).
    pub date_stamp_style: String,
    /// Date stamp color preset (`"amber"`, `"yellow"`, or `"white"`).
    pub date_stamp_color: String,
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

/// Cached in-memory linear HDR proxy negative for instant interactive post-shot EV & Flash dragging.
#[derive(uniffi::Object)]
pub struct EditSession {
    proxy: LinearImage,
    /// ~480px downscaled proxy shared between halation, optical lens filter, and guided depth refinement.
    proxy_small: LinearImage,
    /// Cached guided-refined 3D depth + off-axis shadow geometry (upgradable lazily via `set_depth_map`).
    flash_geom: Mutex<Option<Arc<FlashGeometry>>>,
    lens_filter: LensFilterSpec,
    date_stamp: Option<DateStampSpec>,
    film: &'static FilmSpec,
    luts: &'static FilmLuts,
    seed: u32,
}

#[uniffi::export]
impl EditSession {
    #[uniffi::constructor]
    #[allow(clippy::too_many_arguments)]
    pub fn open(
        negative_path: String,
        second_negative_path: Option<String>,
        film_id: String,
        max_preview_edge: u32,
        depth_map_path: Option<String>,
        aspect_ratio: Option<f32>,
        lens_filter_type: String,
        lens_filter_strength: u8,
        date_stamp_text: Option<String>,
        date_stamp_style: String,
        date_stamp_color: String,
    ) -> Result<std::sync::Arc<Self>, PotatoError> {
        let (film, luts) = get_film(&film_id).ok_or(PotatoError::InvalidFilm(film_id))?;
        let edge = max_preview_edge.clamp(320, 2560);
        let proxy = decode_and_maybe_combine(
            &negative_path,
            second_negative_path.as_deref(),
            aspect_ratio,
            Some(edge),
        )?;
        let (pw, ph) = halation_proxy_dims(&proxy);
        let proxy_small = resize_linear(&proxy, pw, ph);
        let raw_depth = match depth_map_path.as_deref().filter(|p| !p.is_empty()) {
            Some(p) => Some(RawDepthMap::load_file(p)?),
            None => None,
        };
        let initial_geom = raw_depth.as_ref().map(|d| FlashGeometry::build(&proxy_small, proxy.is_ultra_hdr, Some(d)));
        let lens_filter = LensFilterSpec::from_raw(&lens_filter_type, lens_filter_strength);
        let date_stamp = DateStampSpec::from_raw(date_stamp_text.as_deref(), &date_stamp_style, &date_stamp_color);
        let seed = proxy.checksum_seed();
        Ok(std::sync::Arc::new(Self {
            proxy,
            proxy_small,
            flash_geom: Mutex::new(initial_geom),
            lens_filter,
            date_stamp,
            film,
            luts,
            seed,
        }))
    }

    /// Attaches or replaces the monocular depth map on an open session (e.g. after background MiDaS finishes).
    pub fn set_depth_map(&self, depth_map_path: Option<String>) -> Result<(), PotatoError> {
        let raw = match depth_map_path.as_deref().filter(|p| !p.is_empty()) {
            Some(path) => Some(RawDepthMap::load_file(path)?),
            None => None,
        };
        let geom = FlashGeometry::build(&self.proxy_small, self.proxy.is_ultra_hdr, raw.as_ref());
        let mut guard = self.flash_geom.lock().unwrap_or_else(|e| e.into_inner());
        *guard = Some(geom);
        Ok(())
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

    /// Renders the cached proxy at `edit_ev` (`-2.0 ..= +2.0`), `edit_wb` (`-100.0 ..= +100.0`),
    /// and `flash_strength` (`0.0 ..= 1.0`), preserving the capture-time optical lens filter.
    pub fn render_preview(&self, edit_ev: f32, edit_wb: f32, flash_strength: f32) -> PreviewFrame {
        let t0 = std::time::Instant::now();
        let flash_s = sanitize_flash(flash_strength);
        let ev = sanitize_ev(edit_ev);
        let wb = sanitize_wb(edit_wb);
        let need_geom = flash_s > 1e-4 || self.lens_filter.uses_depth();
        let geom = if need_geom {
            let mut guard = self.flash_geom.lock().unwrap_or_else(|e| e.into_inner());
            if guard.is_none() {
                *guard = Some(FlashGeometry::build(&self.proxy_small, self.proxy.is_ultra_hdr, None));
            }
            guard.clone()
        } else {
            None
        };

        let u = RenderUniforms::with_sources(
            &self.proxy,
            Some(&self.proxy_small),
            self.film,
            self.luts,
            ev,
            wb,
            flash_s,
            geom,
            self.lens_filter,
            self.seed,
        );
        let (w, h) = (self.proxy.width, self.proxy.height);
        if w == 0 || h == 0 {
            return PreviewFrame {
                width: w as u32,
                height: h as u32,
                is_ultra_hdr_source: self.proxy.is_ultra_hdr,
                rgba_bytes: Vec::new(),
                elapsed_ms: t0.elapsed().as_millis() as u64,
            };
        }
        let mut rgba = vec![0u8; w * h * 4];
        let strip_bytes = w * 4 * STRIP_ROWS;

        rgba.par_chunks_mut(strip_bytes).enumerate().for_each(|(band_idx, band)| {
            let y_start = band_idx * STRIP_ROWS;
            for (local_y, row_out) in band.chunks_exact_mut(w * 4).enumerate() {
                let y = y_start + local_y;
                let row = u.row(y);
                for x in 0..w {
                    let scene = u.scene_at(&self.proxy.buffer, y * w + x);
                    let px = u.shade_pixel(self.luts, x, &row, scene);
                    let di = x * 4;
                    row_out[di] = px[0];
                    row_out[di + 1] = px[1];
                    row_out[di + 2] = px[2];
                    row_out[di + 3] = 255;
                }
            }
        });

        if let Some(ref stamp) = self.date_stamp {
            apply_date_stamp_rgba(&mut rgba, w, h, stamp, self.seed);
        }

        PreviewFrame {
            width: w as u32,
            height: h as u32,
            is_ultra_hdr_source: self.proxy.is_ultra_hdr,
            rgba_bytes: rgba,
            elapsed_ms: t0.elapsed().as_millis() as u64,
        }
    }
}

/// Decodes `primary_path` and, when `second_path` is provided, decodes the second exposure
/// with matching crop/edge settings and sums both in physical linear scene light.
fn decode_and_maybe_combine(
    primary_path: &str,
    second_path: Option<&str>,
    aspect_ratio: Option<f32>,
    max_long_edge: Option<u32>,
) -> Result<LinearImage, PotatoError> {
    let bytes1 = std::fs::read(primary_path)
        .map_err(|e| PotatoError::Io(format!("Read {primary_path}: {e}")))?;
    let first = decode_negative_bytes_cropped(&bytes1, aspect_ratio, max_long_edge)?;
    drop(bytes1);

    let Some(path2) = second_path.filter(|p| !p.is_empty()) else {
        return Ok(first);
    };

    let bytes2 = std::fs::read(path2)
        .map_err(|e| PotatoError::Io(format!("Read {path2}: {e}")))?;
    let second = decode_negative_bytes_cropped(&bytes2, aspect_ratio, max_long_edge)?;
    drop(bytes2);

    Ok(combine_double_exposure(&first, &second))
}

/// Full pipeline entry point from file paths (used by Android via UniFFI and by `potato-cli`).
pub fn render_file(req: &RenderRequest) -> Result<RenderOutput, PotatoError> {
    let started = std::time::Instant::now();
    let (film, luts) =
        get_film(&req.film_id).ok_or_else(|| PotatoError::InvalidFilm(req.film_id.clone()))?;

    let neg = decode_and_maybe_combine(
        &req.negative_path,
        req.second_negative_path.as_deref(),
        req.aspect_ratio,
        req.max_long_edge,
    )?;

    let (w, h) = (neg.width, neg.height);
    let is_hdr = neg.is_ultra_hdr;
    let seed = neg.checksum_seed();
    let edit_ev = sanitize_ev(req.edit_ev);
    let edit_wb = sanitize_wb(req.edit_wb);
    let flash_s = sanitize_flash(req.flash_strength);
    let lens_filter = LensFilterSpec::from_raw(&req.lens_filter_type, req.lens_filter_strength);
    let date_stamp = DateStampSpec::from_raw(
        req.date_stamp_text.as_deref(),
        &req.date_stamp_style,
        &req.date_stamp_color,
    );

    let (pw, ph) = halation_proxy_dims(&neg);
    let need_small = film.halation.amount > 1e-4 || flash_s > 1e-4 || lens_filter.is_active();
    let small_proxy = if need_small { Some(resize_linear(&neg, pw, ph)) } else { None };

    let need_geom = flash_s > 1e-4 || lens_filter.uses_depth();
    let flash_geom = if need_geom {
        let raw_depth = match req.depth_map_path.as_deref().filter(|p| !p.is_empty()) {
            Some(p) => Some(RawDepthMap::load_file(p)?),
            None => None,
        };
        Some(FlashGeometry::build(small_proxy.as_ref().unwrap(), is_hdr, raw_depth.as_ref()))
    } else {
        None
    };

    if !req.thumb_path.is_empty() {
        let (tw, th, mut thumb_rgb) = build_thumbnail_from_linear(
            &neg,
            small_proxy.as_ref(),
            film,
            luts,
            edit_ev,
            edit_wb,
            flash_s,
            flash_geom.clone(),
            lens_filter,
            seed,
            512,
        );
        if let Some(ref stamp) = date_stamp {
            apply_date_stamp_rgb(&mut thumb_rgb, tw, th, stamp, seed);
        }
        encode_jpeg_file(&req.thumb_path, tw, th, &thumb_rgb, 88)?;
    }

    let mut rgb_out = render_owned_image_full(
        neg,
        small_proxy.as_ref(),
        film,
        luts,
        edit_ev,
        edit_wb,
        flash_s,
        flash_geom,
        lens_filter,
        seed,
    );
    if let Some(ref stamp) = date_stamp {
        apply_date_stamp_rgb(&mut rgb_out, w, h, stamp, seed);
    }
    encode_jpeg_file(&req.output_path, w, h, &rgb_out, req.jpeg_quality.clamp(70, 100))?;

    Ok(RenderOutput {
        width: w as u32,
        height: h as u32,
        is_ultra_hdr_source: is_hdr,
        elapsed_ms: started.elapsed().as_millis() as u64,
    })
}

/// Per-row precomputed values.
struct RowCtx {
    ny: f32,
    dy: f32,
    gy: f32,
}

struct RenderUniforms {
    channel_gain: [f32; 3],
    ultra_hdr: bool,
    grain_coord_scale: f32,
    grain_on: bool,
    grain_inv_layer: [f32; 3],
    grain_amp: [f32; 3],
    grain_w_fine: f32,
    grain_w_shared: f32,
    monochrome: bool,
    vig_amt: f32,
    hal_amt: f32,
    hal_tint: [f32; 3],
    inv_w: f32,
    inv_h: f32,
    aspect_x: f32,
    aspect_y: f32,
    seed: u32,
    flash: Option<FlashUniforms>,
    optical_filter: Option<OpticalFilterUniforms>,
    halation_proxy: Option<HalationProxy>,
    scene_lut: &'static [f32; 256],
}

const INV_LOG_SPAN: f32 = 1.0 / (LOG_MAX - LOG_MIN);

impl RenderUniforms {
    #[allow(clippy::too_many_arguments)]
    fn with_sources(
        neg: &LinearImage,
        small_proxy: Option<&LinearImage>,
        film: &FilmSpec,
        luts: &FilmLuts,
        edit_ev: f32,
        edit_wb: f32,
        flash_strength: f32,
        flash_geom: Option<Arc<FlashGeometry>>,
        lens_filter: LensFilterSpec,
        seed: u32,
    ) -> Self {
        let (w, h) = (neg.width, neg.height);
        let long_edge = w.max(h).max(1) as f32;
        let aspect_x = w as f32 / long_edge;
        let aspect_y = h as f32 / long_edge;
        let ev_gain = exposure_gain(sanitize_ev(edit_ev));
        let wb_gains = wb_rgb_gains(sanitize_wb(edit_wb));
        let channel_gain = [ev_gain * wb_gains[0], ev_gain * wb_gains[1], ev_gain * wb_gains[2]];
        let flash_s = sanitize_flash(flash_strength);

        let built_small;
        let need_small = film.halation.amount > 1e-4 || flash_s > 1e-4 || lens_filter.is_active();
        let small_opt: Option<&LinearImage> = if need_small {
            Some(match small_proxy {
                Some(s) => s,
                None => {
                    let (pw, ph) = halation_proxy_dims(neg);
                    built_small = resize_linear(neg, pw, ph);
                    &built_small
                }
            })
        } else {
            None
        };

        let need_geom = flash_s > 1e-4 || lens_filter.uses_depth();
        let resolved_geom = if need_geom {
            Some(match flash_geom {
                Some(g) => g,
                None => FlashGeometry::build(small_opt.unwrap(), neg.is_ultra_hdr, None),
            })
        } else {
            None
        };

        let flash = if flash_s > 1e-4 {
            Some(FlashUniforms::new(resolved_geom.clone().unwrap(), flash_s, aspect_x, aspect_y))
        } else {
            None
        };

        let optical_filter = if lens_filter.is_active() {
            OpticalFilterUniforms::build(
                lens_filter,
                small_opt.unwrap(),
                neg.is_ultra_hdr,
                channel_gain,
                flash.as_ref(),
                film.vignette.amount,
                aspect_x,
                aspect_y,
                if lens_filter.uses_depth() { resolved_geom } else { None },
            )
        } else {
            None
        };

        let base_hal_amt = film.halation.amount;
        let hal_amt = if flash.is_some() {
            base_hal_amt + 0.09 * flash_s
        } else {
            base_hal_amt
        };
        let base_thresh = halation_threshold_linear(film);
        let thresh = if flash.is_some() {
            base_thresh * (-0.40 * flash_s).exp2()
        } else {
            base_thresh
        };

        let halation_proxy = if hal_amt > 1e-4 {
            let small = small_opt.unwrap();
            Some(compute_halation_from_small(
                small,
                neg.is_ultra_hdr,
                channel_gain,
                flash.as_ref(),
                thresh,
                film.halation.radius,
            ))
        } else {
            None
        };
        let shared = film.grain.shared.clamp(0.0, 1.0);
        let ls = film.grain.layer_size;
        Self {
            channel_gain,
            ultra_hdr: neg.is_ultra_hdr,
            grain_coord_scale: (2400.0 / long_edge) / film.grain.size.max(0.25),
            grain_on: film.grain.amount > 1e-4,
            grain_inv_layer: [1.0 / ls[0].max(0.2), 1.0 / ls[1].max(0.2), 1.0 / ls[2].max(0.2)],
            grain_amp: luts.grain_amp,
            grain_w_fine: (1.0 - shared).sqrt(),
            grain_w_shared: shared.sqrt(),
            monochrome: luts.monochrome,
            vig_amt: film.vignette.amount,
            hal_amt,
            hal_tint: film.halation.tint,
            inv_w: 1.0 / w as f32,
            inv_h: 1.0 / h as f32,
            aspect_x,
            aspect_y,
            seed,
            flash,
            optical_filter,
            halation_proxy,
            scene_lut: srgb8_to_scene_lut(),
        }
    }

    #[inline]
    fn row(&self, y: usize) -> RowCtx {
        let ny = (y as f32 + 0.5) * self.inv_h;
        RowCtx { ny, dy: (ny - 0.5) * 2.0 * self.aspect_y, gy: y as f32 * self.grain_coord_scale }
    }

    /// Scene-linear camera RGB for pixel `i` of a negative buffer.
    #[inline]
    fn scene_at(&self, buf: &PixelBuffer, i: usize) -> [f32; 3] {
        match buf {
            PixelBuffer::Srgb8(bytes) => self.scene_from_srgb8(&bytes[i * 3..i * 3 + 3]),
            PixelBuffer::LinearFp16(words) => self.scene_from_fp(&words[i * 3..i * 3 + 3]),
        }
    }

    #[inline]
    fn scene_from_srgb8(&self, px: &[u8]) -> [f32; 3] {
        desaturate_isp([
            self.scene_lut[px[0] as usize],
            self.scene_lut[px[1] as usize],
            self.scene_lut[px[2] as usize],
        ])
    }

    #[inline]
    fn scene_from_fp(&self, px: &[u16]) -> [f32; 3] {
        deprocess_rgb(
            [px[0] as f32 * LINEAR_FP_INV, px[1] as f32 * LINEAR_FP_INV, px[2] as f32 * LINEAR_FP_INV],
            self.ultra_hdr,
        )
    }

    #[inline(always)]
    fn shade_pixel(&self, luts: &FilmLuts, x: usize, row: &RowCtx, scene: [f32; 3]) -> [u8; 3] {
        let nx = (x as f32 + 0.5) * self.inv_w;
        let mut s = [
            scene[0] * self.channel_gain[0],
            scene[1] * self.channel_gain[1],
            scene[2] * self.channel_gain[2],
        ];

        // 3D Depth-Aware Xenon flash strobe in scene-linear light (before vignette, halation & film LUTs).
        if let Some(ref flash) = self.flash {
            s = flash.apply(nx, row.ny, s);
        }

        // Lens fall-off reduces the exposure reaching the emulsion.
        if self.vig_amt > 1e-4 {
            let dx = (nx - 0.5) * 2.0 * self.aspect_x;
            let r2 = dx * dx + row.dy * row.dy;
            let falloff = (1.0 - self.vig_amt * r2 * 0.85).clamp(0.25, 1.0);
            s = [s[0] * falloff, s[1] * falloff, s[2] * falloff];
        }

        // Optical screw-on lens filter (Black Mist / White Mist / Anamorphic Glare / 3D Atmos).
        if let Some(ref filter) = self.optical_filter {
            s = filter.apply(nx, row.ny, s);
        }

        // Halation: light scattered back from the film base re-exposes the (mostly red) layers.
        if let Some(ref proxy) = self.halation_proxy {
            let glow = proxy.sample_bilinear(nx, row.ny) * self.hal_amt;
            s[0] += glow * self.hal_tint[0];
            s[1] += glow * self.hal_tint[1];
            s[2] += glow * self.hal_tint[2];
        }

        let t = [encode_log_fast(s[0]), encode_log_fast(s[1]), encode_log_fast(s[2])];
        let mut dn = luts.lut1.sample_tetra(t);

        // Grain lives in the dye clouds: per-layer, density-dependent (Selwyn σ ∝ √D), in density space.
        if self.grain_on {
            let gx = x as f32 * self.grain_coord_scale;
            let gy = row.gy;
            let shared = signed_noise(gx * 0.6 + 37.1, gy * 0.6 + 11.7, self.seed ^ 0x5bd1_e995);
            if self.monochrome {
                let fine = signed_noise(gx, gy, self.seed);
                let n = fine * self.grain_w_fine + shared * self.grain_w_shared;
                let d = n * self.grain_amp[0] * (dn[0].max(0.0) + 0.02).sqrt();
                dn = [dn[0] + d, dn[1] + d, dn[2] + d];
            } else {
                for (c, d) in dn.iter_mut().enumerate() {
                    let k = self.grain_inv_layer[c];
                    let off = c as f32 * 71.3;
                    let fine = signed_noise(
                        gx * k + off,
                        gy * k + off * 0.37,
                        self.seed.wrapping_add((c as u32 + 1).wrapping_mul(0x9E37_79B9)),
                    );
                    let n = fine * self.grain_w_fine + shared * self.grain_w_shared;
                    *d += n * self.grain_amp[c] * (d.max(0.0) + 0.02).sqrt();
                }
            }
        }

        let srgb = luts.lut2.sample_tetra(dn);
        [
            (srgb[0] * 255.0 + 0.5).clamp(0.0, 255.0) as u8,
            (srgb[1] * 255.0 + 0.5).clamp(0.0, 255.0) as u8,
            (srgb[2] * 255.0 + 0.5).clamp(0.0, 255.0) as u8,
        ]
    }
}

#[inline(always)]
fn encode_log_fast(lin: f32) -> f32 {
    (fast_log2(lin.max(1e-9) * (1.0 / MID_GREY)) - LOG_MIN) * INV_LOG_SPAN
}

/// Consumes `neg`, mutating 8-bit `Srgb8` buffers **in-place** in 64-row parallel strips (zero copy!).
pub fn render_owned_image(neg: LinearImage, film: &FilmSpec, luts: &FilmLuts, edit_ev: f32, seed: u32) -> Vec<u8> {
    render_owned_image_with_wb(neg, None, film, luts, edit_ev, 0.0, 0.0, None, seed)
}

/// Zero-copy owned render with optional 3D Xenon flash strength & precomputed geometry.
#[allow(clippy::too_many_arguments)]
pub fn render_owned_image_with_flash(
    neg: LinearImage,
    small_proxy: Option<&LinearImage>,
    film: &FilmSpec,
    luts: &FilmLuts,
    edit_ev: f32,
    flash_strength: f32,
    flash_geom: Option<Arc<FlashGeometry>>,
    seed: u32,
) -> Vec<u8> {
    render_owned_image_with_wb(neg, small_proxy, film, luts, edit_ev, 0.0, flash_strength, flash_geom, seed)
}

/// Zero-copy owned render with exposure (EV), white balance (WB), and optional 3D Xenon flash.
#[allow(clippy::too_many_arguments)]
pub fn render_owned_image_with_wb(
    neg: LinearImage,
    small_proxy: Option<&LinearImage>,
    film: &FilmSpec,
    luts: &FilmLuts,
    edit_ev: f32,
    edit_wb: f32,
    flash_strength: f32,
    flash_geom: Option<Arc<FlashGeometry>>,
    seed: u32,
) -> Vec<u8> {
    render_owned_image_full(
        neg,
        small_proxy,
        film,
        luts,
        edit_ev,
        edit_wb,
        flash_strength,
        flash_geom,
        LensFilterSpec::none(),
        seed,
    )
}

/// Zero-copy owned render with exposure (EV), white balance (WB), 3D Xenon flash, and optical lens filter.
#[allow(clippy::too_many_arguments)]
pub fn render_owned_image_full(
    neg: LinearImage,
    small_proxy: Option<&LinearImage>,
    film: &FilmSpec,
    luts: &FilmLuts,
    edit_ev: f32,
    edit_wb: f32,
    flash_strength: f32,
    flash_geom: Option<Arc<FlashGeometry>>,
    lens_filter: LensFilterSpec,
    seed: u32,
) -> Vec<u8> {
    let w = neg.width;
    let h = neg.height;
    if w == 0 || h == 0 {
        return Vec::new();
    }
    let expected = w.saturating_mul(h).saturating_mul(3);
    match &neg.buffer {
        PixelBuffer::Srgb8(b) if b.len() < expected => return Vec::new(),
        PixelBuffer::LinearFp16(b) if b.len() < expected => return Vec::new(),
        _ => {}
    }
    let u = RenderUniforms::with_sources(
        &neg,
        small_proxy,
        film,
        luts,
        edit_ev,
        edit_wb,
        flash_strength,
        flash_geom,
        lens_filter,
        seed,
    );

    match neg.buffer {
        PixelBuffer::Srgb8(mut buf) => {
            let strip_bytes = w * 3 * STRIP_ROWS;
            buf.par_chunks_mut(strip_bytes).enumerate().for_each(|(band_idx, band)| {
                let y_start = band_idx * STRIP_ROWS;
                for (local_y, row) in band.chunks_exact_mut(w * 3).enumerate() {
                    let rc = u.row(y_start + local_y);
                    for x in 0..w {
                        let i = x * 3;
                        let scene = u.scene_from_srgb8(&row[i..i + 3]);
                        let out = u.shade_pixel(luts, x, &rc, scene);
                        row[i..i + 3].copy_from_slice(&out);
                    }
                }
            });
            buf
        }
        PixelBuffer::LinearFp16(words) => {
            let mut out = vec![0u8; w * h * 3];
            let strip_bytes = w * 3 * STRIP_ROWS;
            out.par_chunks_mut(strip_bytes).enumerate().for_each(|(band_idx, band)| {
                let y_start = band_idx * STRIP_ROWS;
                for (local_y, row_out) in band.chunks_exact_mut(w * 3).enumerate() {
                    let y = y_start + local_y;
                    let rc = u.row(y);
                    let src_row = &words[y * w * 3..(y + 1) * w * 3];
                    for x in 0..w {
                        let i = x * 3;
                        let scene = u.scene_from_fp(&src_row[i..i + 3]);
                        let px = u.shade_pixel(luts, x, &rc, scene);
                        row_out[i..i + 3].copy_from_slice(&px);
                    }
                }
            });
            out
        }
    }
}

/// Non-consuming render (used by thumbnails, contact sheets and tests).
pub fn render_linear_image(neg: &LinearImage, film: &FilmSpec, luts: &FilmLuts, edit_ev: f32, seed: u32) -> Vec<u8> {
    render_linear_image_with_wb(neg, film, luts, edit_ev, 0.0, 0.0, None, seed)
}

/// Non-consuming render with optional 3D Xenon flash strength & depth geometry.
pub fn render_linear_image_with_flash(
    neg: &LinearImage,
    film: &FilmSpec,
    luts: &FilmLuts,
    edit_ev: f32,
    flash_strength: f32,
    flash_geom: Option<Arc<FlashGeometry>>,
    seed: u32,
) -> Vec<u8> {
    render_linear_image_with_wb(neg, film, luts, edit_ev, 0.0, flash_strength, flash_geom, seed)
}

/// Non-consuming render with exposure (EV), white balance (WB), and optional 3D Xenon flash.
#[allow(clippy::too_many_arguments)]
pub fn render_linear_image_with_wb(
    neg: &LinearImage,
    film: &FilmSpec,
    luts: &FilmLuts,
    edit_ev: f32,
    edit_wb: f32,
    flash_strength: f32,
    flash_geom: Option<Arc<FlashGeometry>>,
    seed: u32,
) -> Vec<u8> {
    render_linear_image_full(
        neg,
        film,
        luts,
        edit_ev,
        edit_wb,
        flash_strength,
        flash_geom,
        LensFilterSpec::none(),
        seed,
    )
}

/// Non-consuming render with exposure (EV), white balance (WB), 3D Xenon flash, and optical lens filter.
#[allow(clippy::too_many_arguments)]
pub fn render_linear_image_full(
    neg: &LinearImage,
    film: &FilmSpec,
    luts: &FilmLuts,
    edit_ev: f32,
    edit_wb: f32,
    flash_strength: f32,
    flash_geom: Option<Arc<FlashGeometry>>,
    lens_filter: LensFilterSpec,
    seed: u32,
) -> Vec<u8> {
    let (w, h) = (neg.width, neg.height);
    if w == 0 || h == 0 {
        return Vec::new();
    }
    let expected = w.saturating_mul(h).saturating_mul(3);
    match &neg.buffer {
        PixelBuffer::Srgb8(b) if b.len() < expected => return Vec::new(),
        PixelBuffer::LinearFp16(b) if b.len() < expected => return Vec::new(),
        _ => {}
    }
    let u = RenderUniforms::with_sources(
        neg,
        None,
        film,
        luts,
        edit_ev,
        edit_wb,
        flash_strength,
        flash_geom,
        lens_filter,
        seed,
    );
    let mut out = vec![0u8; w * h * 3];
    let strip_bytes = w * 3 * STRIP_ROWS;

    out.par_chunks_mut(strip_bytes).enumerate().for_each(|(band_idx, band)| {
        let y_start = band_idx * STRIP_ROWS;
        for (local_y, row_out) in band.chunks_exact_mut(w * 3).enumerate() {
            let y = y_start + local_y;
            let rc = u.row(y);
            for x in 0..w {
                let scene = u.scene_at(&neg.buffer, y * w + x);
                let px = u.shade_pixel(luts, x, &rc, scene);
                row_out[x * 3..x * 3 + 3].copy_from_slice(&px);
            }
        }
    });

    out
}

#[allow(clippy::too_many_arguments)]
fn build_thumbnail_from_linear(
    neg: &LinearImage,
    small_proxy: Option<&LinearImage>,
    film: &FilmSpec,
    luts: &FilmLuts,
    edit_ev: f32,
    edit_wb: f32,
    flash_strength: f32,
    flash_geom: Option<Arc<FlashGeometry>>,
    lens_filter: LensFilterSpec,
    seed: u32,
    max_edge: usize,
) -> (usize, usize, Vec<u8>) {
    // Reuse the ~480px halation/flash proxy when available to avoid re-scanning 50-200MP negatives.
    if let Some(proxy) = small_proxy {
        let (tw, th) = (proxy.width, proxy.height);
        let rgb = render_linear_image_full(
            proxy,
            film,
            luts,
            edit_ev,
            edit_wb,
            flash_strength,
            flash_geom,
            lens_filter,
            seed,
        );
        return (tw, th, rgb);
    }
    let long = neg.width.max(neg.height).max(1);
    let scale = (max_edge as f32 / long as f32).min(1.0);
    let tw = ((neg.width as f32 * scale).round() as usize).max(1);
    let th = ((neg.height as f32 * scale).round() as usize).max(1);
    let small = resize_linear(neg, tw, th);
    let rgb = render_owned_image_full(
        small,
        None,
        film,
        luts,
        edit_ev,
        edit_wb,
        flash_strength,
        flash_geom,
        lens_filter,
        seed,
    );
    (tw, th, rgb)
}

pub fn encode_jpeg_file(path: &str, w: usize, h: usize, rgb: &[u8], quality: u8) -> Result<(), PotatoError> {
    let w_u16 = u16::try_from(w)
        .map_err(|_| PotatoError::Encode(format!("JPEG width {w} exceeds 65535")))?;
    let h_u16 = u16::try_from(h)
        .map_err(|_| PotatoError::Encode(format!("JPEG height {h} exceeds 65535")))?;
    if w_u16 == 0 || h_u16 == 0 {
        return Err(PotatoError::Encode("JPEG dimensions must be non-zero".to_string()));
    }
    if let Some(parent) = std::path::Path::new(path).parent() {
        if !parent.as_os_str().is_empty() {
            std::fs::create_dir_all(parent)
                .map_err(|e| PotatoError::Io(format!("Create dir {}: {e}", parent.display())))?;
        }
    }
    let encoder =
        Encoder::new_file(path, quality).map_err(|e| PotatoError::Encode(format!("Create JPEG {path}: {e}")))?;
    encoder
        .encode(rgb, w_u16, h_u16, ColorType::Rgb)
        .map_err(|e| PotatoError::Encode(format!("Encode JPEG {path}: {e}")))?;
    Ok(())
}

/// Zero-mean grain noise in `[-1, 1]` (smooth value noise; cells scale with film format, not pixels).
#[inline]
pub fn signed_noise(x: f32, y: f32, seed: u32) -> f32 {
    value_noise_2d(x, y, seed) * 2.0 - 1.0
}

/// Legacy two-octave grain noise (kept for tooling).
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
        let x0 = gx as usize;
        let y0 = gy as usize;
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

/// Scene-linear highlight energy above `thresh`, soft-limited, blurred by a separable Gaussian.
pub fn halation_energy(scene: [f32; 3], thresh: f32) -> f32 {
    let luma = 0.2126 * scene[0] + 0.7152 * scene[1] + 0.0722 * scene[2];
    let peak = 0.5 * luma + 0.5 * scene[0].max(scene[1]).max(scene[2]);
    let excess = (peak - thresh).max(0.0);
    excess / (1.0 + excess * 0.25)
}

fn compute_halation_from_small(
    small: &LinearImage,
    ultra_hdr: bool,
    channel_gain: [f32; 3],
    flash: Option<&FlashUniforms>,
    thresh: f32,
    radius_frac: f32,
) -> HalationProxy {
    let (pw, ph) = (small.width, small.height);
    let inv_w = 1.0 / pw as f32;
    let inv_h = 1.0 / ph as f32;
    let mut energy = vec![0.0f32; pw * ph];
    for y in 0..ph {
        let ny = (y as f32 + 0.5) * inv_h;
        for x in 0..pw {
            let i = y * pw + x;
            let s = deprocess_rgb(small.read_linear_rgb(i), ultra_hdr);
            let mut lit = [s[0] * channel_gain[0], s[1] * channel_gain[1], s[2] * channel_gain[2]];
            if let Some(fl) = flash {
                let nx = (x as f32 + 0.5) * inv_w;
                lit = fl.apply(nx, ny, lit);
            }
            energy[i] = halation_energy(lit, thresh);
        }
    }

    let sigma = (radius_frac * pw.max(ph) as f32).clamp(1.2, 24.0);
    let kernel = gaussian_kernel(sigma);
    let half = kernel.len() / 2;

    let mut tmp = vec![0.0f32; pw * ph];
    tmp.par_chunks_mut(pw).enumerate().for_each(|(y, dst)| {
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
    energy.par_chunks_mut(pw).enumerate().for_each(|(y, dst)| {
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
