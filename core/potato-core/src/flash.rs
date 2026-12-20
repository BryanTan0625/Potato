//! 3D Depth-Aware Xenon Film Flash physics engine (scene-linear light domain).
//!
//! Operates right after exposure gain and *before* lens vignette, halation, and the two-stage
//! film LUTs so each film stock's real H&D highlight shoulder, DIR couplers, halation glow, and
//! Selwyn density-dependent grain respond authentically to the simulated Xenon strobe.
//!
//! Pipeline on the ~480px proxy (precomputed once per render / `EditSession`):
//! 1. Load compact `PDEP` monocular inverse-depth map (or synthesize a luminance + radial fallback).
//! 2. Refine depth boundaries onto scene luminance edges with an O(N) Box Guided Filter (<3 ms).
//! 3. Compute scene foreground pivot (`z_pivot`, 65th percentile) and a subtle depth-gated
//!    off-axis directional shadow map (casting only onto nearby surfaces, never onto distant sky).
//!
//! Per-pixel in `shade_pixel` (bilinearly sampled from the ~480px proxy, zero extra full-res RAM):
//! - Compact flash reflector beam cone
//! - Physical inverse-square (`1/d²`) depth falloff + ambient shadow-crush
//! - Depth-gated off-axis shadow attenuation
//! - Xenon strobe (~5600K) foreground vs. deep cool ambient background color split
//! - Foreground specular micro-pop (feeding organically into flash-boosted emulsion halation)

use std::sync::Arc;

use rayon::prelude::*;

use crate::color::{deprocess_rgb, fast_log2};
use crate::negative::LinearImage;
use crate::PotatoError;

pub const PDEP_MAGIC: &[u8; 4] = b"PDEP";

/// Raw compact inverse-depth map (`0 = far background`, `255 = close foreground`).
#[derive(Debug, Clone)]
pub struct RawDepthMap {
    pub width: usize,
    pub height: usize,
    pub data: Vec<u8>,
}

impl RawDepthMap {
    pub fn new(width: usize, height: usize, data: Vec<u8>) -> Result<Self, PotatoError> {
        if width < 2 || height < 2 {
            return Err(PotatoError::Decode("Depth map dimensions must be >= 2x2".into()));
        }
        if data.len() != width * height {
            return Err(PotatoError::Decode(format!(
                "Depth map size mismatch: expected {}, got {}",
                width * height,
                data.len()
            )));
        }
        Ok(Self { width, height, data })
    }

    pub fn from_pdep_bytes(bytes: &[u8]) -> Result<Self, PotatoError> {
        if bytes.len() < 8 || &bytes[0..4] != PDEP_MAGIC {
            return Err(PotatoError::Decode("Invalid PDEP depth map header".into()));
        }
        let width = u16::from_le_bytes([bytes[4], bytes[5]]) as usize;
        let height = u16::from_le_bytes([bytes[6], bytes[7]]) as usize;
        Self::new(width, height, bytes[8..].to_vec())
    }

    pub fn to_pdep_bytes(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(8 + self.data.len());
        let w = self.width.min(u16::MAX as usize) as u16;
        let h = self.height.min(u16::MAX as usize) as u16;
        out.extend_from_slice(PDEP_MAGIC);
        out.extend_from_slice(&w.to_le_bytes());
        out.extend_from_slice(&h.to_le_bytes());
        out.extend_from_slice(&self.data);
        out
    }

    pub fn load_file(path: &str) -> Result<Self, PotatoError> {
        let bytes = std::fs::read(path)
            .map_err(|e| PotatoError::Io(format!("Read depth map {path}: {e}")))?;
        Self::from_pdep_bytes(&bytes)
    }

    #[inline]
    fn sample_bilinear(&self, u: f32, v: f32) -> f32 {
        let gx = (u * self.width as f32 - 0.5).clamp(0.0, (self.width - 1) as f32);
        let gy = (v * self.height as f32 - 0.5).clamp(0.0, (self.height - 1) as f32);
        let x0 = gx as usize;
        let y0 = gy as usize;
        let x1 = (x0 + 1).min(self.width - 1);
        let y1 = (y0 + 1).min(self.height - 1);
        let fx = gx - x0 as f32;
        let fy = gy - y0 as f32;
        let v00 = self.data[y0 * self.width + x0] as f32;
        let v10 = self.data[y0 * self.width + x1] as f32;
        let v01 = self.data[y1 * self.width + x0] as f32;
        let v11 = self.data[y1 * self.width + x1] as f32;
        let top = v00 + (v10 - v00) * fx;
        let bot = v01 + (v11 - v01) * fx;
        (top + (bot - top) * fy) * (1.0 / 255.0)
    }
}

/// Precomputed guided-refined depth + depth-gated off-axis shadow field at ~480px proxy resolution.
/// Cached inside `EditSession` so dragging the EV or Flash wheel incurs zero recomputation.
#[derive(Clone)]
pub struct FlashGeometry {
    pub w: usize,
    pub h: usize,
    /// Anchor inverse-depth for the primary foreground subject (65th percentile, clamped).
    pub z_pivot: f32,
    /// Edge-refined inverse depth `[0 = far .. 1 = close]`, length `w * h`.
    pub depth: Vec<f32>,
    /// Softened depth-gated off-axis shadow mask `[0 = unoccluded .. 1 = shadow]`, length `w * h`.
    pub shadow: Vec<f32>,
    /// True when built from a real monocular depth map; false for luminance+radial fallback.
    pub has_model_depth: bool,
}

impl FlashGeometry {
    /// Builds `FlashGeometry` from the ~480px linear proxy and an optional raw `PDEP` depth map.
    pub fn build(small: &LinearImage, ultra_hdr: bool, raw_depth: Option<&RawDepthMap>) -> Arc<Self> {
        let (w, h) = (small.width, small.height);
        let guide = build_luminance_guide(small, ultra_hdr);

        let (refined_depth, has_model_depth) = match raw_depth {
            Some(raw) => {
                let mut resampled = vec![0.0f32; w * h];
                let inv_w = 1.0 / w as f32;
                let inv_h = 1.0 / h as f32;
                for y in 0..h {
                    let v = (y as f32 + 0.5) * inv_h;
                    let row = &mut resampled[y * w..(y + 1) * w];
                    for (x, slot) in row.iter_mut().enumerate() {
                        let u = (x as f32 + 0.5) * inv_w;
                        *slot = raw.sample_bilinear(u, v);
                    }
                }
                let r = ((w.max(h) as f32 * 0.013).round() as usize).clamp(3, 8);
                let guided = guided_filter(&guide, &resampled, w, h, r, 0.008);
                (guided, true)
            }
            None => (fallback_depth_from_guide(&guide, w, h), false),
        };

        let z_pivot = compute_percentile(&refined_depth, 0.65).clamp(0.35, 0.78);
        let shadow = if has_model_depth {
            compute_off_axis_shadow(&refined_depth, w, h)
        } else {
            // Without true 3D depth geometry, avoid inventing misleading shadow edges.
            vec![0.0f32; w * h]
        };

        Arc::new(Self {
            w,
            h,
            z_pivot,
            depth: refined_depth,
            shadow,
            has_model_depth,
        })
    }

    /// Bilinearly samples `(refined_depth, off_axis_shadow)` at normalized coordinates `(u, v)`.
    #[inline(always)]
    pub fn sample(&self, u: f32, v: f32) -> (f32, f32) {
        let gx = (u * self.w as f32 - 0.5).clamp(0.0, (self.w - 1) as f32);
        let gy = (v * self.h as f32 - 0.5).clamp(0.0, (self.h - 1) as f32);
        let x0 = gx as usize;
        let y0 = gy as usize;
        let x1 = (x0 + 1).min(self.w - 1);
        let y1 = (y0 + 1).min(self.h - 1);
        let fx = gx - x0 as f32;
        let fy = gy - y0 as f32;

        let i00 = y0 * self.w + x0;
        let i10 = y0 * self.w + x1;
        let i01 = y1 * self.w + x0;
        let i11 = y1 * self.w + x1;

        let d0 = self.depth[i00] + (self.depth[i10] - self.depth[i00]) * fx;
        let d1 = self.depth[i01] + (self.depth[i11] - self.depth[i01]) * fx;
        let d = d0 + (d1 - d0) * fy;

        let s0 = self.shadow[i00] + (self.shadow[i10] - self.shadow[i00]) * fx;
        let s1 = self.shadow[i01] + (self.shadow[i11] - self.shadow[i01]) * fx;
        let s = s0 + (s1 - s0) * fy;
        (d, s)
    }
}

/// Active Xenon flash uniforms passed into `RenderUniforms` when `strength > 1e-4`.
pub struct FlashUniforms {
    pub geom: Arc<FlashGeometry>,
    pub strength: f32,
    pub d_pivot: f32,
    pub aspect_x: f32,
    pub aspect_y: f32,
}

impl FlashUniforms {
    pub fn new(geom: Arc<FlashGeometry>, strength: f32, aspect_x: f32, aspect_y: f32) -> Self {
        let s = strength.clamp(0.0, 1.0);
        let d_pivot = inv_depth_to_dist(geom.z_pivot);
        Self {
            geom,
            strength: s,
            d_pivot,
            aspect_x,
            aspect_y,
        }
    }

    /// Relights a single scene-linear RGB pixel at normalized `(nx, ny)` using the 3D Xenon strobe model.
    #[inline(always)]
    pub fn apply(&self, nx: f32, ny: f32, rgb: [f32; 3]) -> [f32; 3] {
        let s = self.strength;
        let (z, shadow) = self.geom.sample(nx, ny);

        // 1. Compact 35mm flash reflector beam cone (slightly off-center toward flash tube)
        let fx = (nx - 0.48) * 2.0 * self.aspect_x;
        let fy = (ny - 0.46) * 2.0 * self.aspect_y;
        let r2_beam = fx * fx * 0.85 + fy * fy * 1.05;
        let beam = (1.0 - 0.50 * s * r2_beam).clamp(0.32, 1.0);

        // 2. Physical inverse-square (1/d²) depth falloff around foreground pivot
        let d = inv_depth_to_dist(z);
        let ratio = self.d_pivot / d;
        let mut delta_ev = (2.0 * fast_log2(ratio)).clamp(-2.10, 0.68);

        // Undo smartphone HDR ambient shadow lifting in distant dark backgrounds
        let z_piv = self.geom.z_pivot;
        let far_t = ((z_piv - z) / z_piv.max(0.15)).clamp(0.0, 1.0);
        let luma_in = 0.2126 * rgb[0] + 0.7152 * rgb[1] + 0.0722 * rgb[2];
        let dark_t = 1.0 - smoothstep(0.04, 0.36, luma_in);
        delta_ev -= 0.48 * far_t * far_t * dark_t;

        let depth_gain = (delta_ev * s).exp2();

        // 3. Subtle depth-gated off-axis shadow attenuation
        let shadow_att = 1.0 - 0.38 * s * shadow;
        let gain = depth_gain * beam * shadow_att;

        // 4. Xenon strobe color-temperature split (crisp ~5600K foreground vs. deep cool ambient shadows)
        let w_flash = (z * beam * (1.0 - 0.50 * shadow)).clamp(0.0, 1.0);
        let tr = 1.0 + s * (-0.09 * (1.0 - w_flash));
        let tg = 1.0 + s * (-0.02 * (1.0 - w_flash) + 0.01 * w_flash);
        let tb = 1.0 + s * (0.06 * (1.0 - w_flash) + 0.05 * w_flash);

        let mut out = [
            (rgb[0] * gain * tr).max(0.0),
            (rgb[1] * gain * tg).max(0.0),
            (rgb[2] * gain * tb).max(0.0),
        ];

        // 5. Specular micro-pop on flash-hit foreground highlights (skin sheen, eyes, glass)
        if w_flash > 0.40 {
            let luma_out = 0.2126 * out[0] + 0.7152 * out[1] + 0.0722 * out[2];
            if luma_out > 0.38 {
                let spec_w = smoothstep(0.40, 0.85, w_flash) * smoothstep(0.38, 1.35, luma_out);
                let spec_boost = 1.0 + 0.32 * s * spec_w;
                out[0] *= spec_boost;
                out[1] *= spec_boost;
                out[2] *= spec_boost;
            }
        }

        out
    }
}

#[inline(always)]
fn inv_depth_to_dist(z: f32) -> f32 {
    1.0 / (0.35 + 1.35 * z.clamp(0.0, 1.0))
}

#[inline(always)]
fn smoothstep(edge0: f32, edge1: f32, x: f32) -> f32 {
    let t = ((x - edge0) / (edge1 - edge0)).clamp(0.0, 1.0);
    t * t * (3.0 - 2.0 * t)
}

/// Builds a perceptually compressed `[0, 1]` luminance guidance image for the Guided Filter.
fn build_luminance_guide(small: &LinearImage, ultra_hdr: bool) -> Vec<f32> {
    let n = small.width * small.height;
    let mut guide = vec![0.0f32; n];
    for (i, slot) in guide.iter_mut().enumerate() {
        let s = deprocess_rgb(small.read_linear_rgb(i), ultra_hdr);
        let y = (0.2126 * s[0] + 0.7152 * s[1] + 0.0722 * s[2]).max(0.0);
        // Reinhard compression around 18% grey keeps edges crisp in both shadows and highlights.
        *slot = y / (y + 0.18);
    }
    guide
}

/// Luminance + radial-center heuristic used when no MiDaS depth map is supplied.
fn fallback_depth_from_guide(guide: &[f32], w: usize, h: usize) -> Vec<f32> {
    let blurred = box_blur_2d(guide, w, h, ((w.max(h) as f32 * 0.025) as usize).clamp(4, 14));
    let long = w.max(h).max(1) as f32;
    let ax = w as f32 / long;
    let ay = h as f32 / long;
    let inv_w = 1.0 / w as f32;
    let inv_h = 1.0 / h as f32;

    let mut raw = vec![0.0f32; w * h];
    for y in 0..h {
        let dy = (((y as f32 + 0.5) * inv_h) - 0.5) * 2.0 * ay;
        for x in 0..w {
            let dx = (((x as f32 + 0.5) * inv_w) - 0.5) * 2.0 * ax;
            let center_dome = (1.0 - 0.65 * (dx * dx + dy * dy)).clamp(0.0, 1.0);
            let idx = y * w + x;
            raw[idx] = 0.62 * blurred[idx] + 0.38 * center_dome;
        }
    }
    normalize_percentile(&mut raw, 0.02, 0.98);
    guided_filter(guide, &raw, w, h, 4, 0.012)
}

/// Fast O(N) Box Guided Filter (He et al., 2010): snaps coarse depth `p` to luminance guide `guide`.
pub(crate) fn guided_filter(guide: &[f32], p: &[f32], w: usize, h: usize, radius: usize, eps: f32) -> Vec<f32> {
    let n = w * h;
    let mean_i = box_blur_2d(guide, w, h, radius);
    let mean_p = box_blur_2d(p, w, h, radius);

    let mut ii = vec![0.0f32; n];
    let mut ip = vec![0.0f32; n];
    for k in 0..n {
        ii[k] = guide[k] * guide[k];
        ip[k] = guide[k] * p[k];
    }
    let mean_ii = box_blur_2d(&ii, w, h, radius);
    let mean_ip = box_blur_2d(&ip, w, h, radius);

    let mut a = vec![0.0f32; n];
    let mut b = vec![0.0f32; n];
    for k in 0..n {
        let var_i = (mean_ii[k] - mean_i[k] * mean_i[k]).max(0.0);
        let cov_ip = mean_ip[k] - mean_i[k] * mean_p[k];
        let ak = cov_ip / (var_i + eps);
        a[k] = ak;
        b[k] = mean_p[k] - ak * mean_i[k];
    }

    let mean_a = box_blur_2d(&a, w, h, radius);
    let mean_b = box_blur_2d(&b, w, h, radius);

    let mut out = vec![0.0f32; n];
    for k in 0..n {
        out[k] = (mean_a[k] * guide[k] + mean_b[k]).clamp(0.0, 1.0);
    }
    out
}

/// Separable O(N) clamped-border 2D box blur using running sums.
fn box_blur_2d(src: &[f32], w: usize, h: usize, radius: usize) -> Vec<f32> {
    if radius == 0 || w == 0 || h == 0 {
        return src.to_vec();
    }
    let win = (2 * radius + 1) as f32;
    let inv_win = 1.0 / win;
    let r = radius as isize;

    // Horizontal pass
    let mut tmp = vec![0.0f32; w * h];
    tmp.par_chunks_mut(w).enumerate().for_each(|(y, dst)| {
        let row = &src[y * w..(y + 1) * w];
        let mut sum = 0.0f32;
        for dx in -r..=r {
            sum += row[dx.clamp(0, w as isize - 1) as usize];
        }
        dst[0] = sum * inv_win;
        for (x, slot) in dst.iter_mut().enumerate().skip(1) {
            let add_x = (x as isize + r).min(w as isize - 1) as usize;
            let rem_x = (x as isize - r - 1).max(0) as usize;
            sum += row[add_x] - row[rem_x];
            *slot = sum * inv_win;
        }
    });

    // Vertical pass
    let mut out = vec![0.0f32; w * h];
    out.par_chunks_mut(w).enumerate().for_each(|(y, dst)| {
        let y0 = (y as isize - r).max(0) as usize;
        let y1 = (y as isize + r).min(h as isize - 1) as usize;
        let top_pad = (r - y as isize).max(0) as f32;
        let bot_pad = (y as isize + r - (h as isize - 1)).max(0) as f32;
        let top_row = &tmp[0..w];
        let bot_row = &tmp[(h - 1) * w..h * w];
        for (x, slot) in dst.iter_mut().enumerate() {
            let mut sum = top_pad * top_row[x] + bot_pad * bot_row[x];
            for sy in y0..=y1 {
                sum += tmp[sy * w + x];
            }
            *slot = sum * inv_win;
        }
    });

    out
}

/// Depth-gated off-axis directional shadow simulating a flash tube offset slightly up-left from lens.
/// Only casts a subtle shadow onto *nearby* background surfaces behind an occluder (never onto sky).
pub(crate) fn compute_off_axis_shadow(depth: &[f32], w: usize, h: usize) -> Vec<f32> {
    let long = w.max(h).max(1) as f32;
    // Offset toward upper-left flash tube (~1.5% of long edge horizontally, ~1.1% vertically)
    let off_x = -0.015 * long;
    let off_y = -0.011 * long;

    let mut raw = vec![0.0f32; w * h];
    raw.par_chunks_mut(w).enumerate().for_each(|(y, row_out)| {
        for (x, slot) in row_out.iter_mut().enumerate() {
            let z_here = depth[y * w + x];
            // Never cast shadows onto distant sky / very far background.
            if z_here < 0.14 {
                *slot = 0.0;
                continue;
            }
            let mut max_occ = z_here;
            for &t in &[0.38f32, 0.72, 1.0] {
                let sx = (x as f32 + off_x * t).round().clamp(0.0, (w - 1) as f32) as usize;
                let sy = (y as f32 + off_y * t).round().clamp(0.0, (h - 1) as f32) as usize;
                let z_s = depth[sy * w + sx];
                if z_s > max_occ {
                    max_occ = z_s;
                }
            }
            let dz = (max_occ - z_here).max(0.0);
            // Depth-gap gate: requires clear occlusion (>0.07) but fades out for huge gaps (>0.32..0.48)
            // where a subject stands far in front of an open background.
            let near_in = smoothstep(0.07, 0.14, dz);
            let far_out = 1.0 - smoothstep(0.32, 0.48, dz);
            let bg_gate = smoothstep(0.14, 0.24, z_here);
            *slot = near_in * far_out * bg_gate;
        }
    });

    // Soften slightly like a real ~2 cm compact flash reflector tube.
    gaussian_blur_2d(&raw, w, h, 1.4)
}

fn gaussian_blur_2d(src: &[f32], w: usize, h: usize, sigma: f32) -> Vec<f32> {
    let radius = ((sigma * 2.5).ceil() as usize).clamp(1, 12);
    let mut kernel = Vec::with_capacity(radius * 2 + 1);
    let denom = 2.0 * sigma * sigma;
    let mut sum = 0.0f32;
    for i in -(radius as isize)..=(radius as isize) {
        let k = (-(i * i) as f32 / denom).exp();
        kernel.push(k);
        sum += k;
    }
    for k in &mut kernel {
        *k /= sum;
    }
    let half = radius as isize;

    let mut tmp = vec![0.0f32; w * h];
    tmp.par_chunks_mut(w).enumerate().for_each(|(y, dst)| {
        let row = &src[y * w..(y + 1) * w];
        for (x, slot) in dst.iter_mut().enumerate() {
            let mut acc = 0.0f32;
            for (ki, &kw) in kernel.iter().enumerate() {
                let sx = (x as isize + ki as isize - half).clamp(0, w as isize - 1) as usize;
                acc += row[sx] * kw;
            }
            *slot = acc;
        }
    });

    let mut out = vec![0.0f32; w * h];
    out.par_chunks_mut(w).enumerate().for_each(|(y, dst)| {
        for (x, slot) in dst.iter_mut().enumerate() {
            let mut acc = 0.0f32;
            for (ki, &kw) in kernel.iter().enumerate() {
                let sy = (y as isize + ki as isize - half).clamp(0, h as isize - 1) as usize;
                acc += tmp[sy * w + x] * kw;
            }
            *slot = acc;
        }
    });
    out
}

fn compute_percentile(data: &[f32], p: f32) -> f32 {
    if data.is_empty() {
        return 0.5;
    }
    // 256-bin histogram O(N) quantile — avoids allocating/sorting 200k floats.
    let mut hist = [0u32; 256];
    for &v in data {
        let bin = (v.clamp(0.0, 1.0) * 255.0 + 0.5) as usize;
        hist[bin.min(255)] += 1;
    }
    let target = (data.len() as f32 * p.clamp(0.0, 1.0)).round() as u32;
    let mut cum = 0u32;
    for (bin, &count) in hist.iter().enumerate() {
        cum += count;
        if cum >= target {
            return bin as f32 / 255.0;
        }
    }
    1.0
}

fn normalize_percentile(data: &mut [f32], lo_p: f32, hi_p: f32) {
    let lo = compute_percentile(data, lo_p);
    let hi = compute_percentile(data, hi_p);
    let span = (hi - lo).max(1e-4);
    let inv = 1.0 / span;
    for v in data.iter_mut() {
        *v = ((*v - lo) * inv).clamp(0.0, 1.0);
    }
}
