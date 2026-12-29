//! Physically based optical lens filter simulation in scene-linear light.
//!
//! Operates after exposure/WB/flash and lens vignette, and *before* film-base halation and
//! Stage-1 emulsion LUTs so every film stock's real H&D highlight shoulder, DIR couplers, and
//! Selwyn density grain respond organically to optical glass diffusion, streaks, and mist.
//!
//! Supported optical lens filters (each with 3 discrete grades: `1 = Light`, `2 = Medium`, `3 = Strong`):
//! - **Black Mist** (`black_mist`): Tiffen Black Pro-Mist style dual-scale RGB highlight bloom with
//!   shadow-preserving damping so deep blacks remain crisp and inky.
//! - **White Mist** (`white_mist`): Dream Glow / CineBloom style lower-threshold broad diffusion with
//!   subtle warm-neutral veiling flare and gentle midtone contrast softening.
//! - **Glare** (`glare`): Anamorphic horizontal specular light streaks (exponential-tail horizontal
//!   scatter + tight vertical focus + subtle cinema prism tint).
//! - **Atmos** (`atmos`): 3D Depth-Aware Atmospheric Mist reusing Potato's `FlashGeometry` (MiDaS
//!   inverse-depth refined by an O(N) Box Guided Filter) for physical Beer-Lambert distance haze
//!   combined with soft optical highlight bloom.

use std::sync::Arc;

use rayon::prelude::*;

use crate::color::deprocess_rgb;
use crate::flash::{FlashGeometry, FlashUniforms};
use crate::negative::LinearImage;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum LensFilterKind {
    None,
    BlackMist,
    WhiteMist,
    Glare,
    Atmos,
}

impl LensFilterKind {
    pub fn from_id(raw: &str) -> Self {
        match raw.trim().to_ascii_lowercase().as_str() {
            "black_mist" | "blackmist" | "bm" => Self::BlackMist,
            "white_mist" | "whitemist" | "wm" | "glow" => Self::WhiteMist,
            "glare" | "streak" | "anamorphic" => Self::Glare,
            "atmos" | "atmos_3d" | "3d_mist" | "depth_mist" => Self::Atmos,
            _ => Self::None,
        }
    }

    pub fn as_id(self) -> &'static str {
        match self {
            Self::None => "none",
            Self::BlackMist => "black_mist",
            Self::WhiteMist => "white_mist",
            Self::Glare => "glare",
            Self::Atmos => "atmos",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct LensFilterSpec {
    pub kind: LensFilterKind,
    /// Discrete strength grade: `0` = Off, `1` = Light (1/8), `2` = Medium (1/4), `3` = Strong (1/2).
    pub grade: u8,
}

impl Default for LensFilterSpec {
    fn default() -> Self {
        Self::none()
    }
}

impl LensFilterSpec {
    pub const fn none() -> Self {
        Self {
            kind: LensFilterKind::None,
            grade: 0,
        }
    }

    pub fn from_raw(type_id: &str, strength: u8) -> Self {
        let kind = LensFilterKind::from_id(type_id);
        let grade = strength.min(3);
        if kind == LensFilterKind::None || grade == 0 {
            Self::none()
        } else {
            Self { kind, grade }
        }
    }

    #[inline]
    pub fn is_active(self) -> bool {
        self.kind != LensFilterKind::None && self.grade > 0
    }

    #[inline]
    pub fn uses_depth(self) -> bool {
        self.kind == LensFilterKind::Atmos && self.grade > 0
    }

    /// Maps discrete grade `1..=3` onto an optically perceptual strength curve.
    #[inline]
    pub fn strength_scalar(self) -> f32 {
        match self.grade {
            1 => 0.38,
            2 => 0.68,
            3 => 1.00,
            _ => 0.0,
        }
    }
}

/// Precomputed optical scatter field at ~480px proxy resolution (zero extra full-res RAM).
pub struct OpticalFilterUniforms {
    spec: LensFilterSpec,
    strength: f32,
    w: usize,
    h: usize,
    /// RGB optical scatter / streak buffer at `(w, h)` resolution.
    scatter: Vec<[f32; 3]>,
    /// Subtle warm-neutral veiling flare (White Mist).
    veil_rgb: [f32; 3],
    /// Scene-adapted atmospheric airlight color (Atmos 3D).
    airlight_rgb: [f32; 3],
    /// Guided-refined 3D depth geometry (Atmos 3D only).
    depth_geom: Option<Arc<FlashGeometry>>,
}

impl OpticalFilterUniforms {
    /// Builds the precomputed ~480px optical scatter field from the shared linear proxy.
    #[allow(clippy::too_many_arguments)]
    pub fn build(
        spec: LensFilterSpec,
        small: &LinearImage,
        ultra_hdr: bool,
        channel_gain: [f32; 3],
        flash: Option<&FlashUniforms>,
        vig_amt: f32,
        aspect_x: f32,
        aspect_y: f32,
        depth_geom: Option<Arc<FlashGeometry>>,
    ) -> Option<Self> {
        if !spec.is_active() {
            return None;
        }
        let strength = spec.strength_scalar();
        let (pw, ph) = (small.width, small.height);
        if pw < 2 || ph < 2 {
            return None;
        }
        let inv_w = 1.0 / pw as f32;
        let inv_h = 1.0 / ph as f32;
        let long_edge = pw.max(ph) as f32;

        // 1. Evaluate scene-linear lit proxy & extract highlight/specular energy + scene statistics
        let (thresh, soft_limit) = match spec.kind {
            LensFilterKind::BlackMist => (0.36, 0.20),
            LensFilterKind::WhiteMist => (0.20, 0.20),
            LensFilterKind::Glare => (0.90, 0.16),
            LensFilterKind::Atmos => (0.36, 0.22),
            LensFilterKind::None => return None,
        };

        let mut energy = vec![[0.0f32; 3]; pw * ph];
        let mut luma_sum = 0.0f64;
        let mut sky_r = 0.0f64;
        let mut sky_g = 0.0f64;
        let mut sky_b = 0.0f64;
        let mut sky_w = 0.0f64;

        for y in 0..ph {
            let ny = (y as f32 + 0.5) * inv_h;
            let dy = (ny - 0.5) * 2.0 * aspect_y;
            for x in 0..pw {
                let i = y * pw + x;
                let nx = (x as f32 + 0.5) * inv_w;
                let raw = deprocess_rgb(small.read_linear_rgb(i), ultra_hdr);
                let mut lit = [
                    raw[0] * channel_gain[0],
                    raw[1] * channel_gain[1],
                    raw[2] * channel_gain[2],
                ];
                if let Some(fl) = flash {
                    lit = fl.apply(nx, ny, lit);
                }
                if vig_amt > 1e-4 {
                    let dx = (nx - 0.5) * 2.0 * aspect_x;
                    let r2 = dx * dx + dy * dy;
                    let falloff = (1.0 - vig_amt * r2 * 0.85).clamp(0.25, 1.0);
                    lit = [lit[0] * falloff, lit[1] * falloff, lit[2] * falloff];
                }

                let luma = 0.2126 * lit[0] + 0.7152 * lit[1] + 0.0722 * lit[2];
                luma_sum += luma.min(4.0) as f64;

                if spec.kind == LensFilterKind::Atmos {
                    // Weight far-depth (or upper-frame) luminous pixels for physically matched airlight.
                    let depth_far = if let Some(ref g) = depth_geom {
                        let (z, _) = g.sample(nx, ny);
                        (1.0 - z).clamp(0.0, 1.0)
                    } else {
                        (1.0 - ny).clamp(0.0, 1.0)
                    };
                    let w = (0.15 + depth_far * depth_far) * (0.25 + luma.min(2.0));
                    sky_r += lit[0].min(2.5) as f64 * w as f64;
                    sky_g += lit[1].min(2.5) as f64 * w as f64;
                    sky_b += lit[2].min(2.5) as f64 * w as f64;
                    sky_w += w as f64;
                }

                let peak = 0.5 * luma + 0.5 * lit[0].max(lit[1]).max(lit[2]);
                let excess = (peak - thresh).max(0.0);
                if excess > 0.0 {
                    let limited = excess / (1.0 + excess * soft_limit);
                    let scale = limited / peak.max(1e-5);
                    energy[i] = [lit[0] * scale, lit[1] * scale, lit[2] * scale];
                }
            }
        }

        let mean_luma = (luma_sum / (pw * ph) as f64) as f32;

        // 2. Convolve with optical Point Spread Function (PSF) matched to filter glass physics
        let scatter = match spec.kind {
            LensFilterKind::BlackMist => {
                let s1 = (0.012 * long_edge).clamp(1.2, 10.0);
                let s2 = (0.044 * long_edge).clamp(3.0, 28.0);
                let tight = separable_blur_rgb(&energy, pw, ph, &gaussian_kernel(s1), &gaussian_kernel(s1));
                let wide = separable_blur_rgb(&energy, pw, ph, &gaussian_kernel(s2), &gaussian_kernel(s2));
                combine_rgb(&tight, 0.58, &wide, 0.42)
            }
            LensFilterKind::WhiteMist => {
                let s1 = (0.017 * long_edge).clamp(1.5, 14.0);
                let s2 = (0.062 * long_edge).clamp(4.0, 36.0);
                let tight = separable_blur_rgb(&energy, pw, ph, &gaussian_kernel(s1), &gaussian_kernel(s1));
                let wide = separable_blur_rgb(&energy, pw, ph, &gaussian_kernel(s2), &gaussian_kernel(s2));
                combine_rgb(&tight, 0.48, &wide, 0.52)
            }
            LensFilterKind::Glare => {
                // Wide exponential-tail horizontal streak + very tight vertical focus, plus soft core glow
                let tau_x = (0.048 * long_edge * (0.72 + 0.28 * strength)).clamp(5.0, 32.0);
                let radius_x = ((tau_x * 2.8).ceil() as usize).clamp(10, 76);
                let kx = anamorphic_streak_kernel(tau_x, radius_x);
                let ky = gaussian_kernel((0.0035 * long_edge).clamp(0.8, 2.5));
                let streak = separable_blur_rgb(&energy, pw, ph, &kx, &ky);

                let core_sigma = (0.010 * long_edge).clamp(1.1, 8.0);
                let k_core = gaussian_kernel(core_sigma);
                let core = separable_blur_rgb(&energy, pw, ph, &k_core, &k_core);
                combine_rgb(&streak, 1.0, &core, 0.26)
            }
            LensFilterKind::Atmos => {
                let s1 = (0.015 * long_edge).clamp(1.4, 12.0);
                let s2 = (0.056 * long_edge).clamp(3.6, 32.0);
                let tight = separable_blur_rgb(&energy, pw, ph, &gaussian_kernel(s1), &gaussian_kernel(s1));
                let wide = separable_blur_rgb(&energy, pw, ph, &gaussian_kernel(s2), &gaussian_kernel(s2));
                combine_rgb(&tight, 0.45, &wide, 0.55)
            }
            LensFilterKind::None => unreachable!(),
        };

        // 3. Compute White Mist veiling flare and Atmos airlight radiance
        let veil_mag = (mean_luma * 0.022 * strength).clamp(0.0020 * strength, 0.016 * strength);
        let veil_rgb = [veil_mag * 1.04, veil_mag * 1.01, veil_mag * 0.96];

        let airlight_rgb = if spec.kind == LensFilterKind::Atmos && sky_w > 1e-6 {
            let ar = (sky_r / sky_w) as f32;
            let ag = (sky_g / sky_w) as f32;
            let ab = (sky_b / sky_w) as f32;
            let aluma = (0.2126 * ar + 0.7152 * ag + 0.0722 * ab).max(1e-4);
            // Desaturate 65% toward neutral mist so strong colors don't dye the fog unrealistically
            let mut nr = aluma + (ar - aluma) * 0.35;
            let mut ng = aluma + (ag - aluma) * 0.35;
            let mut nb = aluma + (ab - aluma) * 0.35;
            // Clamp airlight radiance to realistic scene-linear mist levels
            let target_luma = (aluma * 0.68 + 0.08).clamp(0.11, 0.50);
            let scale = target_luma / aluma;
            nr *= scale;
            ng *= scale;
            nb *= scale;
            [nr, ng, nb]
        } else {
            [0.34, 0.35, 0.37]
        };

        Some(Self {
            spec,
            strength,
            w: pw,
            h: ph,
            scatter,
            veil_rgb,
            airlight_rgb,
            depth_geom: if spec.uses_depth() { depth_geom } else { None },
        })
    }

    #[inline(always)]
    fn sample_scatter(&self, u: f32, v: f32) -> [f32; 3] {
        let gx = (u * self.w as f32 - 0.5).clamp(0.0, (self.w - 1) as f32);
        let gy = (v * self.h as f32 - 0.5).clamp(0.0, (self.h - 1) as f32);
        let x0 = gx as usize;
        let y0 = gy as usize;
        let x1 = (x0 + 1).min(self.w - 1);
        let y1 = (y0 + 1).min(self.h - 1);
        let fx = gx - x0 as f32;
        let fy = gy - y0 as f32;

        let c00 = self.scatter[y0 * self.w + x0];
        let c10 = self.scatter[y0 * self.w + x1];
        let c01 = self.scatter[y1 * self.w + x0];
        let c11 = self.scatter[y1 * self.w + x1];

        let w00 = (1.0 - fx) * (1.0 - fy);
        let w10 = fx * (1.0 - fy);
        let w01 = (1.0 - fx) * fy;
        let w11 = fx * fy;

        [
            c00[0] * w00 + c10[0] * w10 + c01[0] * w01 + c11[0] * w11,
            c00[1] * w00 + c10[1] * w10 + c01[1] * w01 + c11[1] * w11,
            c00[2] * w00 + c10[2] * w10 + c01[2] * w01 + c11[2] * w11,
        ]
    }

    /// Applies the precomputed optical lens filter to a scene-linear RGB pixel at `(nx, ny)`.
    #[inline(always)]
    pub fn apply(&self, nx: f32, ny: f32, s: [f32; 3]) -> [f32; 3] {
        let g = self.strength;
        let bloom = self.sample_scatter(nx, ny);

        match self.spec.kind {
            LensFilterKind::BlackMist => {
                // Tiffen Black Pro-Mist: luminous highlight halo with zero global shadow veil.
                let luma = 0.2126 * s[0] + 0.7152 * s[1] + 0.0722 * s[2];
                let shadow_guard = 0.46 + 0.54 * smoothstep(0.015, 0.14, luma);
                let direct = 1.0 - 0.06 * g;
                let amt = 0.66 * g * shadow_guard;
                [
                    (s[0] * direct + bloom[0] * amt * 1.03).max(0.0),
                    (s[1] * direct + bloom[1] * amt * 1.00).max(0.0),
                    (s[2] * direct + bloom[2] * amt * 0.96).max(0.0),
                ]
            }
            LensFilterKind::WhiteMist => {
                // Dream Glow / White Mist: lush scatter + subtle warm-neutral shadow veil & contrast lift.
                let direct = 1.0 - 0.10 * g;
                let amt = 0.56 * g;
                [
                    (s[0] * direct + bloom[0] * amt * 1.04 + self.veil_rgb[0]).max(0.0),
                    (s[1] * direct + bloom[1] * amt * 1.01 + self.veil_rgb[1]).max(0.0),
                    (s[2] * direct + bloom[2] * amt * 0.96 + self.veil_rgb[2]).max(0.0),
                ]
            }
            LensFilterKind::Glare => {
                // Anamorphic horizontal specular streak with subtle cinema blue-prism sheen.
                let amt = 0.88 * g;
                let direct = 1.0 - 0.02 * g;
                [
                    (s[0] * direct + bloom[0] * amt * 0.96).max(0.0),
                    (s[1] * direct + bloom[1] * amt * 1.00).max(0.0),
                    (s[2] * direct + bloom[2] * amt * 1.14).max(0.0),
                ]
            }
            LensFilterKind::Atmos => {
                // 3D Depth-Aware Atmospheric Mist: foreground stays crisp, distant layers recede into mist.
                let far_t = if let Some(ref geom) = self.depth_geom {
                    let (z, _) = geom.sample(nx, ny);
                    ((geom.z_pivot - z) / geom.z_pivot.max(0.20)).clamp(0.0, 1.0)
                } else {
                    // Graceful vertical depth fallback when no depth map is attached
                    (1.0 - ny).clamp(0.0, 1.0) * 0.65
                };
                // Physical Beer-Lambert exponential atmospheric transmittance
                let beta = 0.48 * g;
                let fog = (1.0 - (-beta * far_t * far_t.sqrt()).exp()).clamp(0.0, 0.48);
                let keep = 1.0 - fog;
                let bloom_amt = 0.36 * g * (0.42 + 0.58 * far_t);
                [
                    (s[0] * keep + self.airlight_rgb[0] * fog + bloom[0] * bloom_amt * 1.02).max(0.0),
                    (s[1] * keep + self.airlight_rgb[1] * fog + bloom[1] * bloom_amt * 1.00).max(0.0),
                    (s[2] * keep + self.airlight_rgb[2] * fog + bloom[2] * bloom_amt * 0.98).max(0.0),
                ]
            }
            LensFilterKind::None => s,
        }
    }
}

#[inline(always)]
fn smoothstep(edge0: f32, edge1: f32, x: f32) -> f32 {
    let t = ((x - edge0) / (edge1 - edge0).max(1e-6)).clamp(0.0, 1.0);
    t * t * (3.0 - 2.0 * t)
}

fn gaussian_kernel(sigma: f32) -> Vec<f32> {
    let radius = ((sigma * 2.5).ceil() as usize).clamp(1, 56);
    let mut k = Vec::with_capacity(radius * 2 + 1);
    let denom = 2.0 * sigma * sigma;
    let mut sum = 0.0f32;
    for i in -(radius as isize)..=(radius as isize) {
        let w = (-(i * i) as f32 / denom).exp();
        k.push(w);
        sum += w;
    }
    let inv = 1.0 / sum.max(1e-6);
    for w in &mut k {
        *w *= inv;
    }
    k
}

/// Exponential-tail anamorphic streak kernel (sharp specular center + long cinema flare falloff).
fn anamorphic_streak_kernel(tau: f32, radius: usize) -> Vec<f32> {
    let mut k = Vec::with_capacity(radius * 2 + 1);
    let mut sum = 0.0f32;
    let core_denom = 2.0 * (tau * 0.22).max(1.0).powi(2);
    for i in -(radius as isize)..=(radius as isize) {
        let d = i.unsigned_abs() as f32;
        let tail = (-d / tau).exp();
        let core = (-(d * d) / core_denom).exp();
        let w = 0.72 * tail + 0.28 * core;
        k.push(w);
        sum += w;
    }
    let inv = 1.0 / sum.max(1e-6);
    for w in &mut k {
        *w *= inv;
    }
    k
}

fn separable_blur_rgb(src: &[[f32; 3]], w: usize, h: usize, kx: &[f32], ky: &[f32]) -> Vec<[f32; 3]> {
    let hx = kx.len() / 2;
    let hy = ky.len() / 2;

    let mut tmp = vec![[0.0f32; 3]; w * h];
    tmp.par_chunks_mut(w).enumerate().for_each(|(y, dst)| {
        let row = &src[y * w..(y + 1) * w];
        for (x, out) in dst.iter_mut().enumerate() {
            let mut r = 0.0f32;
            let mut g = 0.0f32;
            let mut b = 0.0f32;
            for (k, &weight) in kx.iter().enumerate() {
                let sx = (x as isize + k as isize - hx as isize).clamp(0, w as isize - 1) as usize;
                let px = row[sx];
                r += px[0] * weight;
                g += px[1] * weight;
                b += px[2] * weight;
            }
            *out = [r, g, b];
        }
    });

    let mut dst_all = vec![[0.0f32; 3]; w * h];
    dst_all.par_chunks_mut(w).enumerate().for_each(|(y, dst)| {
        for (x, out) in dst.iter_mut().enumerate() {
            let mut r = 0.0f32;
            let mut g = 0.0f32;
            let mut b = 0.0f32;
            for (k, &weight) in ky.iter().enumerate() {
                let sy = (y as isize + k as isize - hy as isize).clamp(0, h as isize - 1) as usize;
                let px = tmp[sy * w + x];
                r += px[0] * weight;
                g += px[1] * weight;
                b += px[2] * weight;
            }
            *out = [r, g, b];
        }
    });

    dst_all
}

fn combine_rgb(a: &[[f32; 3]], wa: f32, b: &[[f32; 3]], wb: f32) -> Vec<[f32; 3]> {
    a.par_iter()
        .zip(b.par_iter())
        .map(|(pa, pb)| [pa[0] * wa + pb[0] * wb, pa[1] * wa + pb[1] * wb, pa[2] * wa + pb[2] * wb])
        .collect()
}
