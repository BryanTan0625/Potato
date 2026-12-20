//! Decodes standard JPEG and Android 14+ Ultra HDR (`JPEG_R` gain-map) negatives.
//!
//! Memory optimization for 50MP–200MP sensors:
//! - Standard 8-bit JPEGs remain in a single `PixelBuffer::Srgb8(Vec<u8>)` (`3 B/px` -> 600 MB at 200MP)
//!   with zero copy from `zune-jpeg` and are film-graded **in-place** during rendering.
//! - Ultra HDR (`JPEG_R`) gain-map negatives reconstruct into `PixelBuffer::LinearFp16(Vec<u16>)`
//!   (`8192 == 1.0`, up to `8.0` linear = +3 EV highlight headroom).

use rayon::prelude::*;
use zune_jpeg::zune_core::colorspace::ColorSpace;
use zune_jpeg::zune_core::options::DecoderOptions;
use zune_jpeg::JpegDecoder;

use crate::color::{
    inverse_display_tone, srgb8_to_fp_lut, srgb8_to_linear_lut, srgb8_to_scene_lut, LINEAR_FP_INV, LINEAR_FP_ONE,
};
use crate::PotatoError;

#[derive(Clone)]
pub enum PixelBuffer {
    /// Interleaved 8-bit sRGB (`width * height * 3` bytes).
    Srgb8(Vec<u8>),
    /// Interleaved fixed-point linear HDR (`8192 == 1.0`, `width * height * 3` u16s).
    LinearFp16(Vec<u16>),
}

/// Upright decoded negative ready for film rendering.
#[derive(Clone)]
pub struct LinearImage {
    pub width: usize,
    pub height: usize,
    pub buffer: PixelBuffer,
    pub is_ultra_hdr: bool,
}

impl LinearImage {
    /// Construct from linear fixed-point `u16` (`8192 = 1.0`) pixels.
    pub fn from_fp16(width: usize, height: usize, pixels: Vec<u16>, is_ultra_hdr: bool) -> Self {
        Self { width, height, buffer: PixelBuffer::LinearFp16(pixels), is_ultra_hdr }
    }

    /// Construct from 8-bit sRGB pixels (`3 * width * height`).
    pub fn from_srgb8(width: usize, height: usize, pixels: Vec<u8>) -> Self {
        Self { width, height, buffer: PixelBuffer::Srgb8(pixels), is_ultra_hdr: false }
    }

    #[inline]
    pub fn read_linear_rgb(&self, pixel_index: usize) -> [f32; 3] {
        let base = pixel_index * 3;
        match &self.buffer {
            PixelBuffer::Srgb8(bytes) => {
                let lut = srgb8_to_linear_lut();
                [lut[bytes[base] as usize], lut[bytes[base + 1] as usize], lut[bytes[base + 2] as usize]]
            }
            PixelBuffer::LinearFp16(words) => [
                words[base] as f32 * LINEAR_FP_INV,
                words[base + 1] as f32 * LINEAR_FP_INV,
                words[base + 2] as f32 * LINEAR_FP_INV,
            ],
        }
    }

    pub fn checksum_seed(&self) -> u32 {
        let mut h = 0x811C_9DC5u32 ^ (self.width as u32) ^ ((self.height as u32) << 16);
        match &self.buffer {
            PixelBuffer::Srgb8(b) => {
                let step = (b.len() / 64).max(1);
                for i in (0..b.len()).step_by(step) {
                    h ^= b[i] as u32;
                    h = h.wrapping_mul(0x0100_0193);
                }
            }
            PixelBuffer::LinearFp16(w) => {
                let step = (w.len() / 64).max(1);
                for i in (0..w.len()).step_by(step) {
                    h ^= w[i] as u32;
                    h = h.wrapping_mul(0x0100_0193);
                }
            }
        }
        h
    }
}

#[derive(Debug, Clone)]
struct GainMapMeta {
    gain_min: [f32; 3],
    gain_max: [f32; 3],
    gamma: [f32; 3],
    offset_sdr: [f32; 3],
    offset_hdr: [f32; 3],
}

impl Default for GainMapMeta {
    fn default() -> Self {
        Self {
            gain_min: [0.0; 3],
            gain_max: [1.0; 3],
            gamma: [1.0; 3],
            offset_sdr: [1.0 / 64.0; 3],
            offset_hdr: [1.0 / 64.0; 3],
        }
    }
}

/// Decode a JPEG or Ultra HDR (`JPEG_R`) negative from memory, apply EXIF orientation so
/// pixels are upright (`Orientation = 1`), and optionally area-downsample to `max_long_edge`.
pub fn decode_negative_bytes(bytes: &[u8], max_long_edge: Option<u32>) -> Result<LinearImage, PotatoError> {
    decode_negative_bytes_cropped(bytes, None, max_long_edge)
}

/// Decode a JPEG or Ultra HDR (`JPEG_R`) negative, apply EXIF orientation, optionally center-crop
/// to `aspect_ratio` (`long / short >= 1.0`, orientation-aware), and optionally area-downsample to
/// `max_long_edge`.
pub fn decode_negative_bytes_cropped(
    bytes: &[u8],
    aspect_ratio: Option<f32>,
    max_long_edge: Option<u32>,
) -> Result<LinearImage, PotatoError> {
    let orientation = parse_exif_orientation(bytes).unwrap_or(1);
    let (mut primary_w, mut primary_h, mut primary_rgb) = decode_rgb_jpeg(bytes)?;
    primary_rgb.truncate(primary_w * primary_h * 3);

    // Check for an Ultra HDR secondary gain-map JPEG + hdrgm XMP metadata
    if let Some((meta, gm_w, gm_h, gm_bytes, gm_channels)) = extract_ultra_hdr_gain_map(bytes) {
        // Downscale primary 8-bit sRGB before allocating full-res LinearFp16 when max_long_edge is set.
        if let Some(limit) = max_long_edge.filter(|&l| l > 0) {
            let long = primary_w.max(primary_h);
            if long > limit as usize {
                let scale = limit as f32 / long as f32;
                let nw = ((primary_w as f32 * scale).round() as usize).max(1);
                let nh = ((primary_h as f32 * scale).round() as usize).max(1);
                primary_rgb = downsample_srgb8(&primary_rgb, primary_w, primary_h, nw, nh);
                primary_w = nw;
                primary_h = nh;
            }
        }

        let srgb_lut = srgb8_to_linear_lut();
        let mut linear_pixels = vec![0u16; primary_w * primary_h * 3];

        linear_pixels
            .par_chunks_mut(primary_w * 3)
            .enumerate()
            .for_each(|(y, row_out)| {
                let src_row = &primary_rgb[y * primary_w * 3..(y + 1) * primary_w * 3];
                let gy = ((y as f32 + 0.5) * gm_h as f32 / primary_h as f32 - 0.5).clamp(0.0, (gm_h - 1) as f32);
                let gy0 = gy.floor() as usize;
                let gy1 = (gy0 + 1).min(gm_h - 1);
                let fy = gy - gy0 as f32;

                for x in 0..primary_w {
                    let gx = ((x as f32 + 0.5) * gm_w as f32 / primary_w as f32 - 0.5).clamp(0.0, (gm_w - 1) as f32);
                    let gx0 = gx.floor() as usize;
                    let gx1 = (gx0 + 1).min(gm_w - 1);
                    let fx = gx - gx0 as f32;

                    for c in 0..3 {
                        let gc = if gm_channels >= 3 { c } else { 0 };
                        let g00 = gm_bytes[(gy0 * gm_w + gx0) * gm_channels + gc] as f32 / 255.0;
                        let g10 = gm_bytes[(gy0 * gm_w + gx1) * gm_channels + gc] as f32 / 255.0;
                        let g01 = gm_bytes[(gy1 * gm_w + gx0) * gm_channels + gc] as f32 / 255.0;
                        let g11 = gm_bytes[(gy1 * gm_w + gx1) * gm_channels + gc] as f32 / 255.0;
                        let g_val = (g00 * (1.0 - fx) + g10 * fx) * (1.0 - fy)
                            + (g01 * (1.0 - fx) + g11 * fx) * fy;

                        let gamma = meta.gamma[c].max(1e-3);
                        let recovery = if (gamma - 1.0).abs() < 1e-3 {
                            g_val
                        } else {
                            g_val.powf(1.0 / gamma)
                        };
                        let log2_boost = meta.gain_min[c] + (meta.gain_max[c] - meta.gain_min[c]) * recovery;
                        let sdr = srgb_lut[src_row[x * 3 + c] as usize];
                        let hdr = ((sdr + meta.offset_sdr[c]) * log2_boost.exp2() - meta.offset_hdr[c]).max(0.0);
                        row_out[x * 3 + c] = (hdr * LINEAR_FP_ONE + 0.5).clamp(0.0, u16::MAX as f32) as u16;
                    }
                }
            });

        // Free primary 8-bit buffer before rotation/cropping/downscaling
        drop(primary_rgb);
        let img = apply_orientation(
            LinearImage::from_fp16(primary_w, primary_h, linear_pixels, true),
            orientation,
        );
        let img = crop_center_aspect(img, aspect_ratio);
        return Ok(maybe_downscale(img, max_long_edge));
    }

    // Standard 8-bit sRGB JPEG zero-copy fast path (crucial for 50MP–200MP sensors!)
    let img = apply_orientation(
        LinearImage::from_srgb8(primary_w, primary_h, primary_rgb),
        orientation,
    );
    let img = crop_center_aspect(img, aspect_ratio);
    Ok(maybe_downscale(img, max_long_edge))
}

fn decode_rgb_jpeg(bytes: &[u8]) -> Result<(usize, usize, Vec<u8>), PotatoError> {
    let opts = DecoderOptions::default()
        .jpeg_set_out_colorspace(ColorSpace::RGB)
        .set_max_width(20000)
        .set_max_height(20000);
    let mut decoder = JpegDecoder::new_with_options(bytes, opts);
    let pixels = decoder
        .decode()
        .map_err(|e| PotatoError::Decode(format!("JPEG decode failed: {e}")))?;
    let info = decoder
        .info()
        .ok_or_else(|| PotatoError::Decode("Missing JPEG header info".to_string()))?;
    let (w, h) = (info.width as usize, info.height as usize);
    if w == 0 || h == 0 || pixels.len() < w * h * 3 {
        return Err(PotatoError::Decode("Invalid decoded JPEG dimensions".to_string()));
    }
    Ok((w, h, pixels))
}

fn extract_ultra_hdr_gain_map(bytes: &[u8]) -> Option<(GainMapMeta, usize, usize, Vec<u8>, usize)> {
    let primary_eoi = find_primary_eoi(bytes)?;
    let tail = &bytes[primary_eoi..];
    let sec_offset = tail.windows(2).position(|w| w == [0xFF, 0xD8])?;
    let sec_jpeg = &tail[sec_offset..];

    let meta = parse_hdrgm_xmp(sec_jpeg).or_else(|| parse_hdrgm_xmp(&bytes[..primary_eoi]))?;

    let opts = DecoderOptions::default().set_max_width(16384).set_max_height(16384);
    let mut dec = JpegDecoder::new_with_options(sec_jpeg, opts);
    let gm_pixels = dec.decode().ok()?;
    let info = dec.info()?;
    let (w, h) = (info.width as usize, info.height as usize);
    if w == 0 || h == 0 {
        return None;
    }
    let channels = gm_pixels.len() / (w * h);
    if channels != 1 && channels != 3 {
        return None;
    }
    Some((meta, w, h, gm_pixels, channels))
}

fn find_primary_eoi(bytes: &[u8]) -> Option<usize> {
    if bytes.len() < 4 || bytes[0] != 0xFF || bytes[1] != 0xD8 {
        return None;
    }
    let mut i = 2;
    while i + 1 < bytes.len() {
        if bytes[i] != 0xFF {
            i += 1;
            continue;
        }
        while i < bytes.len() && bytes[i] == 0xFF {
            i += 1;
        }
        if i >= bytes.len() {
            return None;
        }
        let marker = bytes[i];
        i += 1;
        match marker {
            0x00 => continue,
            0xD8 | 0xD0..=0xD7 | 0x01 => continue,
            0xD9 => return Some(i),
            0xDA => {
                if i + 2 > bytes.len() {
                    return None;
                }
                let seg_len = u16::from_be_bytes([bytes[i], bytes[i + 1]]) as usize;
                i += seg_len;
                while i + 1 < bytes.len() {
                    if bytes[i] == 0xFF {
                        let next = bytes[i + 1];
                        if next == 0x00 || (0xD0..=0xD7).contains(&next) {
                            i += 2;
                            continue;
                        } else if next == 0xD9 {
                            return Some(i + 2);
                        } else if next == 0xFF {
                            i += 1;
                            continue;
                        } else {
                            break;
                        }
                    }
                    i += 1;
                }
            }
            _ => {
                if i + 2 > bytes.len() {
                    return None;
                }
                let seg_len = u16::from_be_bytes([bytes[i], bytes[i + 1]]) as usize;
                if seg_len < 2 {
                    return None;
                }
                i += seg_len;
            }
        }
    }
    None
}

fn downsample_srgb8(src: &[u8], sw: usize, sh: usize, nw: usize, nh: usize) -> Vec<u8> {
    let mut out = vec![0u8; nw * nh * 3];
    let x_ratio = sw as f32 / nw as f32;
    let y_ratio = sh as f32 / nh as f32;
    out.par_chunks_mut(nw * 3).enumerate().for_each(|(dy, row)| {
        let sy0 = (dy as f32 * y_ratio).floor() as usize;
        let sy1 = (((dy + 1) as f32 * y_ratio).ceil() as usize).clamp(sy0 + 1, sh);
        for dx in 0..nw {
            let sx0 = (dx as f32 * x_ratio).floor() as usize;
            let sx1 = (((dx + 1) as f32 * x_ratio).ceil() as usize).clamp(sx0 + 1, sw);
            let mut acc = [0u64; 3];
            let mut count = 0u64;
            for sy in sy0..sy1 {
                let base = sy * sw * 3;
                for sx in sx0..sx1 {
                    let idx = base + sx * 3;
                    acc[0] += src[idx] as u64;
                    acc[1] += src[idx + 1] as u64;
                    acc[2] += src[idx + 2] as u64;
                    count += 1;
                }
            }
            row[dx * 3] = (acc[0] / count) as u8;
            row[dx * 3 + 1] = (acc[1] / count) as u8;
            row[dx * 3 + 2] = (acc[2] / count) as u8;
        }
    });
    out
}

/// Iterates APP1 (`0xE1`) segment payloads before SOS/EOI, skipping `0xFF` fill bytes
/// and standalone markers.
fn for_each_app1_segment<'a>(jpeg: &'a [u8], mut f: impl FnMut(&'a [u8]) -> bool) {
    if jpeg.len() < 4 || jpeg[0] != 0xFF || jpeg[1] != 0xD8 {
        return;
    }
    let mut i = 2;
    while i + 1 < jpeg.len() {
        if jpeg[i] != 0xFF {
            i += 1;
            continue;
        }
        while i < jpeg.len() && jpeg[i] == 0xFF {
            i += 1;
        }
        if i >= jpeg.len() {
            break;
        }
        let marker = jpeg[i];
        i += 1;
        match marker {
            0x00 | 0x01 | 0xD0..=0xD7 | 0xD8 => continue,
            0xDA | 0xD9 => break,
            _ => {
                if i + 2 > jpeg.len() {
                    break;
                }
                let len = u16::from_be_bytes([jpeg[i], jpeg[i + 1]]) as usize;
                if len < 2 || i + len > jpeg.len() {
                    break;
                }
                if marker == 0xE1 && f(&jpeg[i + 2..i + len]) {
                    break;
                }
                i += len;
            }
        }
    }
}

fn parse_hdrgm_xmp(jpeg: &[u8]) -> Option<GainMapMeta> {
    let mut found: Option<GainMapMeta> = None;
    for_each_app1_segment(jpeg, |payload| {
        if let Ok(text) = std::str::from_utf8(payload).or_else(|_| {
            payload
                .iter()
                .position(|&b| b == 0)
                .ok_or(())
                .and_then(|nul| std::str::from_utf8(&payload[nul + 1..]).map_err(|_| ()))
        }) {
            if text.contains("hdrgm:") {
                let mut meta = GainMapMeta::default();
                let mut has_attr = false;
                if let Some(v) = parse_hdrgm_field(text, "hdrgm:GainMapMin", -16.0, 16.0) {
                    meta.gain_min = v;
                    has_attr = true;
                }
                if let Some(v) = parse_hdrgm_field(text, "hdrgm:GainMapMax", -16.0, 16.0) {
                    meta.gain_max = v;
                    has_attr = true;
                } else if let Some(v) = parse_hdrgm_field(text, "hdrgm:HDRCapacityMax", -16.0, 16.0) {
                    meta.gain_max = v;
                    has_attr = true;
                }
                if let Some(v) = parse_hdrgm_field(text, "hdrgm:Gamma", 0.01, 16.0) {
                    meta.gamma = v;
                }
                if let Some(v) = parse_hdrgm_field(text, "hdrgm:OffsetSDR", 0.0, 4.0) {
                    meta.offset_sdr = v;
                }
                if let Some(v) = parse_hdrgm_field(text, "hdrgm:OffsetHDR", 0.0, 4.0) {
                    meta.offset_hdr = v;
                }
                if has_attr {
                    found = Some(meta);
                    return true;
                }
            }
        }
        false
    });
    found
}

fn parse_finite_clamped(s: &str, min_v: f32, max_v: f32) -> Option<f32> {
    let v = s.trim().parse::<f32>().ok()?;
    if v.is_finite() { Some(v.clamp(min_v, max_v)) } else { None }
}

fn parse_hdrgm_field(xmp: &str, key: &str, min_v: f32, max_v: f32) -> Option<[f32; 3]> {
    let attr_pat = format!("{key}=\"");
    if let Some(pos) = xmp.find(&attr_pat) {
        let rest = &xmp[pos + attr_pat.len()..];
        let end = rest.find('"')?;
        let val = parse_finite_clamped(&rest[..end], min_v, max_v)?;
        return Some([val, val, val]);
    }
    let open_tag = format!("<{key}>");
    let close_tag = format!("</{key}>");
    if let Some(pos) = xmp.find(&open_tag) {
        let rest = &xmp[pos + open_tag.len()..];
        let end = rest.find(&close_tag)?;
        let inner = &rest[..end];
        if inner.contains("<rdf:li>") {
            let mut vals = Vec::new();
            let mut cur = inner;
            while let Some(li) = cur.find("<rdf:li>") {
                let after = &cur[li + 8..];
                let li_end = after.find("</rdf:li>")?;
                if let Some(v) = parse_finite_clamped(&after[..li_end], min_v, max_v) {
                    vals.push(v);
                }
                cur = &after[li_end + 9..];
            }
            return match vals.as_slice() {
                [a] => Some([*a, *a, *a]),
                [a, b, c, ..] => Some([*a, *b, *c]),
                _ => None,
            };
        } else if let Some(v) = parse_finite_clamped(inner, min_v, max_v) {
            return Some([v, v, v]);
        }
    }
    None
}

pub fn parse_exif_orientation(jpeg: &[u8]) -> Option<u16> {
    let mut orientation = None;
    for_each_app1_segment(jpeg, |payload| {
        if payload.starts_with(b"Exif\0\0") && payload.len() >= 14 {
            let tiff = &payload[6..];
            let le = match &tiff[0..2] {
                b"II" => true,
                b"MM" => false,
                _ => return false,
            };
            let rd16 = |off: usize| -> Option<u16> {
                let b = tiff.get(off..off + 2)?;
                Some(if le { u16::from_le_bytes([b[0], b[1]]) } else { u16::from_be_bytes([b[0], b[1]]) })
            };
            let rd32 = |off: usize| -> Option<u32> {
                let b = tiff.get(off..off + 4)?;
                Some(if le {
                    u32::from_le_bytes([b[0], b[1], b[2], b[3]])
                } else {
                    u32::from_be_bytes([b[0], b[1], b[2], b[3]])
                })
            };
            if rd16(2) != Some(42) {
                return false;
            }
            let Some(ifd0) = rd32(4).map(|v| v as usize) else { return false };
            let Some(count) = rd16(ifd0).map(|v| v as usize) else { return false };
            for e in 0..count {
                let base = ifd0 + 2 + e * 12;
                if rd16(base) == Some(0x0112) {
                    orientation = rd16(base + 8);
                    return true;
                }
            }
        }
        false
    });
    orientation
}

#[inline]
fn map_oriented_coords(orientation: u16, w: usize, h: usize, nx: usize, ny: usize) -> (usize, usize) {
    match orientation {
        2 => (w - 1 - nx, ny),
        3 => (w - 1 - nx, h - 1 - ny),
        4 => (nx, h - 1 - ny),
        5 => (ny, nx),
        6 => (ny, h - 1 - nx),
        7 => (w - 1 - ny, h - 1 - nx),
        8 => (w - 1 - ny, nx),
        _ => (nx, ny),
    }
}

fn apply_orientation(img: LinearImage, orientation: u16) -> LinearImage {
    if orientation <= 1 || orientation > 8 {
        return img;
    }
    let (w, h) = (img.width, img.height);
    let (nw, nh) = if orientation >= 5 { (h, w) } else { (w, h) };

    match img.buffer {
        PixelBuffer::Srgb8(src) => {
            let mut out = vec![0u8; nw * nh * 3];
            out.par_chunks_mut(nw * 3).enumerate().for_each(|(ny, row)| {
                for nx in 0..nw {
                    let (sx, sy) = map_oriented_coords(orientation, w, h, nx, ny);
                    let s = (sy * w + sx) * 3;
                    let d = nx * 3;
                    row[d] = src[s];
                    row[d + 1] = src[s + 1];
                    row[d + 2] = src[s + 2];
                }
            });
            LinearImage { width: nw, height: nh, buffer: PixelBuffer::Srgb8(out), is_ultra_hdr: false }
        }
        PixelBuffer::LinearFp16(src) => {
            let mut out = vec![0u16; nw * nh * 3];
            out.par_chunks_mut(nw * 3).enumerate().for_each(|(ny, row)| {
                for nx in 0..nw {
                    let (sx, sy) = map_oriented_coords(orientation, w, h, nx, ny);
                    let s = (sy * w + sx) * 3;
                    let d = nx * 3;
                    row[d] = src[s];
                    row[d + 1] = src[s + 1];
                    row[d + 2] = src[s + 2];
                }
            });
            LinearImage { width: nw, height: nh, buffer: PixelBuffer::LinearFp16(out), is_ultra_hdr: img.is_ultra_hdr }
        }
    }
}

/// Center-crops an upright [LinearImage] to match `target_long_over_short` (`long / short >= 1.0`)
/// while preserving its portrait/landscape orientation.
///
/// Zero-copy no-op when `target_long_over_short` is `None`, invalid, or already within `0.5%`
/// of the image's native aspect ratio (such as default 4:3 on a native 4:3 sensor).
pub fn crop_center_aspect(img: LinearImage, target_long_over_short: Option<f32>) -> LinearImage {
    let Some(raw) = target_long_over_short else {
        return img;
    };
    if !raw.is_finite() || raw <= 0.0 || img.width == 0 || img.height == 0 {
        return img;
    }

    let long_over_short = raw.max(1.0);
    let target_w_over_h = if img.width >= img.height {
        long_over_short
    } else {
        1.0 / long_over_short
    };
    let cur_w_over_h = img.width as f32 / img.height as f32;
    if (cur_w_over_h - target_w_over_h).abs() / target_w_over_h < 0.005 {
        return img;
    }

    fn snap_even(v: f32, max_dim: usize) -> usize {
        if max_dim < 2 {
            return max_dim.max(1);
        }
        let max_even = max_dim & !1;
        ((v / 2.0).round() as usize * 2).clamp(2, max_even)
    }

    let (cw, ch) = if cur_w_over_h > target_w_over_h {
        (snap_even(img.height as f32 * target_w_over_h, img.width), img.height)
    } else {
        (img.width, snap_even(img.width as f32 / target_w_over_h, img.height))
    };
    if cw == img.width && ch == img.height {
        return img;
    }

    let x0 = (img.width - cw) / 2;
    let y0 = (img.height - ch) / 2;
    let sw = img.width;

    match img.buffer {
        PixelBuffer::Srgb8(src) => {
            let mut out = vec![0u8; cw * ch * 3];
            out.par_chunks_mut(cw * 3).enumerate().for_each(|(dy, dst_row)| {
                let src_start = ((y0 + dy) * sw + x0) * 3;
                dst_row.copy_from_slice(&src[src_start..src_start + cw * 3]);
            });
            LinearImage { width: cw, height: ch, buffer: PixelBuffer::Srgb8(out), is_ultra_hdr: false }
        }
        PixelBuffer::LinearFp16(src) => {
            let mut out = vec![0u16; cw * ch * 3];
            out.par_chunks_mut(cw * 3).enumerate().for_each(|(dy, dst_row)| {
                let src_start = ((y0 + dy) * sw + x0) * 3;
                dst_row.copy_from_slice(&src[src_start..src_start + cw * 3]);
            });
            LinearImage {
                width: cw,
                height: ch,
                buffer: PixelBuffer::LinearFp16(out),
                is_ultra_hdr: img.is_ultra_hdr,
            }
        }
    }
}

pub fn maybe_downscale(img: LinearImage, max_long_edge: Option<u32>) -> LinearImage {
    let Some(limit) = max_long_edge else { return img };
    let long = img.width.max(img.height);
    if limit == 0 || long <= limit as usize {
        return img;
    }
    let scale = limit as f32 / long as f32;
    let nw = ((img.width as f32 * scale).round() as usize).max(1);
    let nh = ((img.height as f32 * scale).round() as usize).max(1);
    resize_linear(&img, nw, nh)
}

/// Area-averaging resize performed in linear light (produces a `LinearFp16` buffer).
pub fn resize_linear(img: &LinearImage, nw: usize, nh: usize) -> LinearImage {
    let (sw, sh) = (img.width, img.height);
    let mut out = vec![0u16; nw * nh * 3];
    let x_ratio = sw as f32 / nw as f32;
    let y_ratio = sh as f32 / nh as f32;
    let fp_lut = srgb8_to_fp_lut();

    out.par_chunks_mut(nw * 3).enumerate().for_each(|(dy, row)| {
        let sy0 = (dy as f32 * y_ratio).floor() as usize;
        let sy1 = (((dy + 1) as f32 * y_ratio).ceil() as usize).clamp(sy0 + 1, sh);
        for dx in 0..nw {
            let sx0 = (dx as f32 * x_ratio).floor() as usize;
            let sx1 = (((dx + 1) as f32 * x_ratio).ceil() as usize).clamp(sx0 + 1, sw);
            let mut acc = [0u64; 3];
            let mut count = 0u64;
            match &img.buffer {
                PixelBuffer::Srgb8(bytes) => {
                    for sy in sy0..sy1 {
                        let base = sy * sw * 3;
                        for sx in sx0..sx1 {
                            let idx = base + sx * 3;
                            acc[0] += fp_lut[bytes[idx] as usize] as u64;
                            acc[1] += fp_lut[bytes[idx + 1] as usize] as u64;
                            acc[2] += fp_lut[bytes[idx + 2] as usize] as u64;
                            count += 1;
                        }
                    }
                }
                PixelBuffer::LinearFp16(words) => {
                    for sy in sy0..sy1 {
                        let base = sy * sw * 3;
                        for sx in sx0..sx1 {
                            let idx = base + sx * 3;
                            acc[0] += words[idx] as u64;
                            acc[1] += words[idx + 1] as u64;
                            acc[2] += words[idx + 2] as u64;
                            count += 1;
                        }
                    }
                }
            }
            row[dx * 3] = (acc[0] / count) as u16;
            row[dx * 3 + 1] = (acc[1] / count) as u16;
            row[dx * 3 + 2] = (acc[2] / count) as u16;
        }
    });

    LinearImage {
        width: nw,
        height: nh,
        buffer: PixelBuffer::LinearFp16(out),
        is_ultra_hdr: img.is_ultra_hdr,
    }
}

/// Automatic film exposure compensation (`-0.62 EV`) applied when summing two normally-metered
/// exposures on the same virtual emulsion so shadows stay transparent and midtones stay luminous
/// without blowing highlights before the film's H&D shoulder.
pub const DOUBLE_EXPOSURE_GAIN: f32 = 0.65;

/// Reads pre-desaturation scene-linear photon irradiance for pixel `pixel_index`.
/// Standard SDR negatives have their ISP highlight shoulder inverted; Ultra HDR negatives already
/// contain linear highlight headroom and are read directly.
#[inline]
fn read_scene_pre_desat(img: &LinearImage, pixel_index: usize, scene_lut: &[f32; 256]) -> [f32; 3] {
    let base = pixel_index * 3;
    match &img.buffer {
        PixelBuffer::Srgb8(bytes) => [
            scene_lut[bytes[base] as usize],
            scene_lut[bytes[base + 1] as usize],
            scene_lut[bytes[base + 2] as usize],
        ],
        PixelBuffer::LinearFp16(words) => {
            let lin = [
                words[base] as f32 * LINEAR_FP_INV,
                words[base + 1] as f32 * LINEAR_FP_INV,
                words[base + 2] as f32 * LINEAR_FP_INV,
            ];
            if img.is_ultra_hdr {
                lin
            } else {
                [
                    inverse_display_tone(lin[0]),
                    inverse_display_tone(lin[1]),
                    inverse_display_tone(lin[2]),
                ]
            }
        }
    }
}

#[inline]
fn sample_scene_bilinear(img: &LinearImage, fx_norm: f32, fy_norm: f32, scene_lut: &[f32; 256]) -> [f32; 3] {
    let (sw, sh) = (img.width, img.height);
    let gx = (fx_norm * sw as f32 - 0.5).clamp(0.0, (sw - 1) as f32);
    let gy = (fy_norm * sh as f32 - 0.5).clamp(0.0, (sh - 1) as f32);
    let x0 = gx.floor() as usize;
    let y0 = gy.floor() as usize;
    let x1 = (x0 + 1).min(sw - 1);
    let y1 = (y0 + 1).min(sh - 1);
    let tx = gx - x0 as f32;
    let ty = gy - y0 as f32;

    let c00 = read_scene_pre_desat(img, y0 * sw + x0, scene_lut);
    let c10 = read_scene_pre_desat(img, y0 * sw + x1, scene_lut);
    let c01 = read_scene_pre_desat(img, y1 * sw + x0, scene_lut);
    let c11 = read_scene_pre_desat(img, y1 * sw + x1, scene_lut);

    let mut out = [0.0f32; 3];
    for c in 0..3 {
        let top = c00[c] + (c10[c] - c00[c]) * tx;
        let bot = c01[c] + (c11[c] - c01[c]) * tx;
        out[c] = top + (bot - top) * ty;
    }
    out
}

/// Physically combines two exposures on the same film frame by summing scene-linear photon
/// irradiance (`(E1 + E2) * DOUBLE_EXPOSURE_GAIN`) into a high-headroom `LinearFp16` negative
/// (`is_ultra_hdr = true` so downstream development applies ISP desaturation once without
/// re-inverting the tone curve). Handles mismatched resolutions via on-the-fly bilinear sampling.
pub fn combine_double_exposure(first: &LinearImage, second: &LinearImage) -> LinearImage {
    let (w, h) = (first.width, first.height);
    let same_dims = second.width == w && second.height == h;
    let scene_lut = srgb8_to_scene_lut();
    let mut out = vec![0u16; w * h * 3];
    let inv_w = 1.0 / w.max(1) as f32;
    let inv_h = 1.0 / h.max(1) as f32;

    out.par_chunks_mut(w * 3).enumerate().for_each(|(y, row_out)| {
        let fy = (y as f32 + 0.5) * inv_h;
        for x in 0..w {
            let idx = y * w + x;
            let e1 = read_scene_pre_desat(first, idx, scene_lut);
            let e2 = if same_dims {
                read_scene_pre_desat(second, idx, scene_lut)
            } else {
                sample_scene_bilinear(second, (x as f32 + 0.5) * inv_w, fy, scene_lut)
            };
            let di = x * 3;
            for c in 0..3 {
                let combined = (e1[c] + e2[c]) * DOUBLE_EXPOSURE_GAIN;
                row_out[di + c] = (combined * LINEAR_FP_ONE + 0.5).clamp(0.0, u16::MAX as f32) as u16;
            }
        }
    });

    LinearImage::from_fp16(w, h, out, true)
}
