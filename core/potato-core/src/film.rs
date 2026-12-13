//! Data-driven film stock definitions and 33^3 3D LUT generator.

use std::sync::OnceLock;
use serde::Deserialize;
use crate::color::{hsv_to_rgb, linear_to_srgb, rgb_to_hsv, srgb_to_linear};

pub const LUT_DIM: usize = 33;

const BUILTIN_TOMLS: &[&str] = &[
    include_str!("../../../films/portrait-400.toml"),
    include_str!("../../../films/portrait-160.toml"),
    include_str!("../../../films/gold-200.toml"),
    include_str!("../../../films/ultra-400.toml"),
    include_str!("../../../films/vivid-100.toml"),
    include_str!("../../../films/chrome-100.toml"),
    include_str!("../../../films/vista-50.toml"),
    include_str!("../../../films/classic-chrome.toml"),
    include_str!("../../../films/superior-400.toml"),
    include_str!("../../../films/cine-800t.toml"),
    include_str!("../../../films/mono-400.toml"),
    include_str!("../../../films/mono-pan-400.toml"),
];

#[derive(Debug, Clone, Deserialize)]
pub struct FilmSpec {
    pub id: String,
    pub name: String,
    pub iso: u32,
    pub kind: String,
    #[serde(default = "default_accent")]
    pub accent_hex: String,
    #[serde(default)]
    pub description: String,
    #[serde(default)]
    pub tone: ToneParams,
    #[serde(default)]
    pub color: ColorParams,
    #[serde(default)]
    pub grain: GrainParams,
    #[serde(default)]
    pub halation: HalationParams,
    #[serde(default)]
    pub vignette: VignetteParams,
}

fn default_accent() -> String {
    "#E8A33D".to_string()
}

#[derive(Debug, Clone, Deserialize)]
pub struct ToneParams {
    #[serde(default = "default_toe")]
    pub toe: f32,
    #[serde(default = "default_shoulder")]
    pub shoulder: f32,
    #[serde(default = "default_one")]
    pub contrast: f32,
    #[serde(default)]
    pub black_lift: f32,
}

impl Default for ToneParams {
    fn default() -> Self {
        Self { toe: 0.2, shoulder: 0.82, contrast: 1.0, black_lift: 0.0 }
    }
}

fn default_toe() -> f32 { 0.2 }
fn default_shoulder() -> f32 { 0.82 }
fn default_one() -> f32 { 1.0 }
fn default_identity_matrix() -> [[f32; 3]; 3] {
    [[1.0, 0.0, 0.0], [0.0, 1.0, 0.0], [0.0, 0.0, 1.0]]
}
fn default_bw_weights() -> [f32; 3] {
    [0.299, 0.587, 0.114]
}

#[derive(Debug, Clone, Deserialize)]
pub struct ColorParams {
    #[serde(default)]
    pub monochrome: bool,
    #[serde(default = "default_bw_weights")]
    pub bw_weights: [f32; 3],
    #[serde(default = "default_identity_matrix")]
    pub matrix: [[f32; 3]; 3],
    #[serde(default)]
    pub warmth: f32,
    #[serde(default)]
    pub tint: f32,
    #[serde(default = "default_one")]
    pub saturation: f32,
    #[serde(default)]
    pub skin_hue_shift: f32,
    #[serde(default = "default_one")]
    pub skin_sat: f32,
    #[serde(default)]
    pub green_hue_shift: f32,
    #[serde(default = "default_one")]
    pub green_sat: f32,
    #[serde(default)]
    pub blue_hue_shift: f32,
    #[serde(default = "default_one")]
    pub blue_sat: f32,
    #[serde(default)]
    pub shadow_tint: [f32; 3],
    #[serde(default)]
    pub highlight_tint: [f32; 3],
}

impl Default for ColorParams {
    fn default() -> Self {
        Self {
            monochrome: false,
            bw_weights: default_bw_weights(),
            matrix: default_identity_matrix(),
            warmth: 0.0,
            tint: 0.0,
            saturation: 1.0,
            skin_hue_shift: 0.0,
            skin_sat: 1.0,
            green_hue_shift: 0.0,
            green_sat: 1.0,
            blue_hue_shift: 0.0,
            blue_sat: 1.0,
            shadow_tint: [0.0; 3],
            highlight_tint: [0.0; 3],
        }
    }
}

#[derive(Debug, Clone, Deserialize)]
pub struct GrainParams {
    #[serde(default)]
    pub amount: f32,
    #[serde(default = "default_one")]
    pub size: f32,
}

impl Default for GrainParams {
    fn default() -> Self {
        Self { amount: 0.0, size: 1.0 }
    }
}

#[derive(Debug, Clone, Deserialize)]
pub struct HalationParams {
    #[serde(default)]
    pub amount: f32,
    #[serde(default = "default_hal_radius")]
    pub radius: f32,
    #[serde(default = "default_hal_thresh")]
    pub threshold: f32,
}

fn default_hal_radius() -> f32 { 0.008 }
fn default_hal_thresh() -> f32 { 0.85 }

impl Default for HalationParams {
    fn default() -> Self {
        Self { amount: 0.0, radius: 0.008, threshold: 0.85 }
    }
}

#[derive(Debug, Clone, Deserialize, Default)]
pub struct VignetteParams {
    #[serde(default)]
    pub amount: f32,
}

/// Public metadata returned over UniFFI for the film picker strip.
#[derive(Debug, Clone, uniffi::Record)]
pub struct FilmInfo {
    pub id: String,
    pub name: String,
    pub iso: u32,
    pub kind: String,
    pub accent_hex: String,
    pub description: String,
}

/// 3D LUT + spatial effect parameters passed to the OpenGL ES 3.0 live preview shader.
#[derive(Debug, Clone, uniffi::Record)]
pub struct PreviewLut {
    pub film_id: String,
    pub size: u32,
    /// `size^3 * 4` RGBA8 bytes ordered with R fastest, then G, then B (matches `glTexImage3D`).
    pub rgba_bytes: Vec<u8>,
    pub grain_amount: f32,
    pub grain_size: f32,
    pub halation_amount: f32,
    pub halation_threshold: f32,
    pub halation_radius: f32,
    pub vignette_amount: f32,
}

/// High-precision f32 33^3 3D LUT used by the full-resolution CPU pipeline.
/// Domain: post-rolloff sRGB `[0..1]^3` -> output: film-graded linear RGB `[0..1]^3`.
#[derive(Clone)]
pub struct Lut3DFloat {
    /// Flat array of `LUT_DIM^3` entries indexed by `(b * D + g) * D + r`.
    pub nodes: Vec<[f32; 3]>,
}

impl Lut3DFloat {
    /// Identity LUT (output linear == srgb_to_linear(input_srgb)).
    pub fn identity() -> Self {
        let d = LUT_DIM;
        let max_f = (d - 1) as f32;
        let mut nodes = Vec::with_capacity(d * d * d);
        for b in 0..d {
            for g in 0..d {
                for r in 0..d {
                    nodes.push([
                        srgb_to_linear(r as f32 / max_f),
                        srgb_to_linear(g as f32 / max_f),
                        srgb_to_linear(b as f32 / max_f),
                    ]);
                }
            }
        }
        Self { nodes }
    }

    /// Parse an Adobe/Resolve `.cube` 3D LUT file (assumed sRGB-in, sRGB-out) into linear output nodes.
    pub fn from_cube(cube_text: &str) -> Result<(usize, Vec<[f32; 3]>), String> {
        let mut size: Option<usize> = None;
        let mut values = Vec::new();
        for raw in cube_text.lines() {
            let line = raw.trim();
            if line.is_empty() || line.starts_with('#') || line.starts_with("TITLE") || line.starts_with("DOMAIN_") {
                continue;
            }
            if let Some(rest) = line.strip_prefix("LUT_3D_SIZE") {
                size = Some(rest.trim().parse::<usize>().map_err(|e| e.to_string())?);
                continue;
            }
            let mut parts = line.split_whitespace();
            if let (Some(r), Some(g), Some(b)) = (parts.next(), parts.next(), parts.next()) {
                let rf: f32 = r.parse().map_err(|e: std::num::ParseFloatError| e.to_string())?;
                let gf: f32 = g.parse().map_err(|e: std::num::ParseFloatError| e.to_string())?;
                let bf: f32 = b.parse().map_err(|e: std::num::ParseFloatError| e.to_string())?;
                values.push([srgb_to_linear(rf), srgb_to_linear(gf), srgb_to_linear(bf)]);
            }
        }
        let s = size.ok_or_else(|| "Missing LUT_3D_SIZE".to_string())?;
        if values.len() != s * s * s {
            return Err(format!("Expected {} LUT rows, found {}", s * s * s, values.len()));
        }
        Ok((s, values))
    }

    /// Tetrahedral interpolation in `[0..1]^3` sRGB coordinates (superior to trilinear along neutrals).
    #[inline]
    pub fn sample_tetra(&self, srgb: [f32; 3]) -> [f32; 3] {
        let scale = (LUT_DIM - 1) as f32;
        let rx = (srgb[0].clamp(0.0, 1.0)) * scale;
        let gx = (srgb[1].clamp(0.0, 1.0)) * scale;
        let bx = (srgb[2].clamp(0.0, 1.0)) * scale;

        let r0 = (rx.floor() as usize).min(LUT_DIM - 2);
        let g0 = (gx.floor() as usize).min(LUT_DIM - 2);
        let b0 = (bx.floor() as usize).min(LUT_DIM - 2);
        let r1 = r0 + 1;
        let g1 = g0 + 1;
        let b1 = b0 + 1;

        let fr = rx - r0 as f32;
        let fg = gx - g0 as f32;
        let fb = bx - b0 as f32;

        #[inline(always)]
        fn idx(r: usize, g: usize, b: usize) -> usize {
            (b * LUT_DIM + g) * LUT_DIM + r
        }

        let c000 = self.nodes[idx(r0, g0, b0)];
        let c111 = self.nodes[idx(r1, g1, b1)];

        // 6 sub-tetrahedra based on ordering of (fr, fg, fb)
        let (w1, c_a, w2, c_b, w3) = if fr >= fg {
            if fg >= fb {
                // fr >= fg >= fb
                (fr - fg, self.nodes[idx(r1, g0, b0)], fg - fb, self.nodes[idx(r1, g1, b0)], fb)
            } else if fr >= fb {
                // fr >= fb > fg
                (fr - fb, self.nodes[idx(r1, g0, b0)], fb - fg, self.nodes[idx(r1, g0, b1)], fg)
            } else {
                // fb > fr >= fg
                (fb - fr, self.nodes[idx(r0, g0, b1)], fr - fg, self.nodes[idx(r1, g0, b1)], fg)
            }
        } else if fr >= fb {
            // fg > fr >= fb
            (fg - fr, self.nodes[idx(r0, g1, b0)], fr - fb, self.nodes[idx(r1, g1, b0)], fb)
        } else if fg >= fb {
            // fg >= fb > fr
            (fg - fb, self.nodes[idx(r0, g1, b0)], fb - fr, self.nodes[idx(r0, g1, b1)], fr)
        } else {
            // fb > fg > fr
            (fb - fg, self.nodes[idx(r0, g0, b1)], fg - fr, self.nodes[idx(r0, g1, b1)], fr)
        };

        let w0 = 1.0 - (w1 + w2 + w3);
        [
            w0 * c000[0] + w1 * c_a[0] + w2 * c_b[0] + w3 * c111[0],
            w0 * c000[1] + w1 * c_a[1] + w2 * c_b[1] + w3 * c111[1],
            w0 * c000[2] + w1 * c_a[2] + w2 * c_b[2] + w3 * c111[2],
        ]
    }
}

struct CachedFilm {
    spec: FilmSpec,
    lut_f32: Lut3DFloat,
    preview_rgba: Vec<u8>,
}

fn catalog() -> &'static Vec<CachedFilm> {
    static CATALOG: OnceLock<Vec<CachedFilm>> = OnceLock::new();
    CATALOG.get_or_init(|| {
        BUILTIN_TOMLS
            .iter()
            .map(|src| {
                let spec: FilmSpec = toml::from_str(src).expect("Invalid built-in film TOML");
                let (lut_f32, preview_rgba) = build_film_lut(&spec);
                CachedFilm { spec, lut_f32, preview_rgba }
            })
            .collect()
    })
}

pub fn list_films() -> Vec<FilmInfo> {
    catalog()
        .iter()
        .map(|f| FilmInfo {
            id: f.spec.id.clone(),
            name: f.spec.name.clone(),
            iso: f.spec.iso,
            kind: f.spec.kind.clone(),
            accent_hex: f.spec.accent_hex.clone(),
            description: f.spec.description.clone(),
        })
        .collect()
}

pub fn get_film(film_id: &str) -> Option<(&'static FilmSpec, &'static Lut3DFloat)> {
    catalog().iter().find(|f| f.spec.id == film_id).map(|f| (&f.spec, &f.lut_f32))
}

pub fn get_preview_lut(film_id: &str) -> Option<PreviewLut> {
    catalog().iter().find(|f| f.spec.id == film_id).map(|f| PreviewLut {
        film_id: f.spec.id.clone(),
        size: LUT_DIM as u32,
        rgba_bytes: f.preview_rgba.clone(),
        grain_amount: f.spec.grain.amount,
        grain_size: f.spec.grain.size,
        halation_amount: f.spec.halation.amount,
        halation_threshold: f.spec.halation.threshold,
        halation_radius: f.spec.halation.radius,
        vignette_amount: f.spec.vignette.amount,
    })
}

/// Evaluates the parametric film emulation at every node of a 33^3 sRGB-domain lattice.
/// Returns both the linear-light f32 LUT (for CPU tetrahedral pipeline) and sRGB RGBA8 bytes (for OpenGL ES 3D texture).
pub fn build_film_lut(spec: &FilmSpec) -> (Lut3DFloat, Vec<u8>) {
    let d = LUT_DIM;
    let max_f = (d - 1) as f32;
    let mut nodes = Vec::with_capacity(d * d * d);
    let mut rgba = Vec::with_capacity(d * d * d * 4);

    for b in 0..d {
        for g in 0..d {
            for r in 0..d {
                let srgb_in = [r as f32 / max_f, g as f32 / max_f, b as f32 / max_f];
                let lin_in = [
                    srgb_to_linear(srgb_in[0]),
                    srgb_to_linear(srgb_in[1]),
                    srgb_to_linear(srgb_in[2]),
                ];
                let lin_out = evaluate_film_color(spec, lin_in);
                nodes.push(lin_out);

                let sr = (linear_to_srgb(lin_out[0]) * 255.0 + 0.5).clamp(0.0, 255.0) as u8;
                let sg = (linear_to_srgb(lin_out[1]) * 255.0 + 0.5).clamp(0.0, 255.0) as u8;
                let sb = (linear_to_srgb(lin_out[2]) * 255.0 + 0.5).clamp(0.0, 255.0) as u8;
                rgba.extend_from_slice(&[sr, sg, sb, 255]);
            }
        }
    }

    (Lut3DFloat { nodes }, rgba)
}

/// Core parametric color & tone-curve response for a single linear RGB `[0..1]` sample.
pub fn evaluate_film_color(spec: &FilmSpec, mut rgb: [f32; 3]) -> [f32; 3] {
    let c = &spec.color;

    if c.monochrome {
        let y = (rgb[0] * c.bw_weights[0] + rgb[1] * c.bw_weights[1] + rgb[2] * c.bw_weights[2]).clamp(0.0, 1.0);
        let curved = film_tone_curve(&spec.tone, y);
        let shadow_w = (1.0 - curved).powi(2);
        let high_w = curved.powi(2);
        return [
            (curved + c.shadow_tint[0] * shadow_w + c.highlight_tint[0] * high_w).clamp(0.0, 1.0),
            (curved + c.shadow_tint[1] * shadow_w + c.highlight_tint[1] * high_w).clamp(0.0, 1.0),
            (curved + c.shadow_tint[2] * shadow_w + c.highlight_tint[2] * high_w).clamp(0.0, 1.0),
        ];
    }

    // 1. White-balance warmth & green/magenta tint in linear light (preserve green luminance anchor)
    let r_gain = 1.0 + c.warmth * 0.55 + c.tint * 0.18;
    let g_gain = 1.0 - c.tint * 0.25;
    let b_gain = 1.0 - c.warmth * 0.60 + c.tint * 0.18;
    rgb[0] *= r_gain;
    rgb[1] *= g_gain;
    rgb[2] *= b_gain;

    // 2. 3x3 cross-talk dye matrix
    let m = &c.matrix;
    rgb = [
        (m[0][0] * rgb[0] + m[0][1] * rgb[1] + m[0][2] * rgb[2]).max(0.0),
        (m[1][0] * rgb[0] + m[1][1] * rgb[1] + m[1][2] * rgb[2]).max(0.0),
        (m[2][0] * rgb[0] + m[2][1] * rgb[1] + m[2][2] * rgb[2]).max(0.0),
    ];

    // 3. Characteristic film S-curve per channel (creates natural color-negative dye crossover in highlights/shadows)
    rgb = [
        film_tone_curve(&spec.tone, rgb[0]),
        film_tone_curve(&spec.tone, rgb[1]),
        film_tone_curve(&spec.tone, rgb[2]),
    ];

    // 4. Selective hue rotation & saturation (skin ~25 deg, foliage green ~125 deg, sky blue ~215 deg)
    let (mut h, mut s, v) = rgb_to_hsv(rgb);
    if s > 1e-4 {
        let skin_w = hue_bell(h, 25.0 / 360.0, 0.085);
        let green_w = hue_bell(h, 125.0 / 360.0, 0.14);
        let blue_w = hue_bell(h, 215.0 / 360.0, 0.14);

        h += skin_w * c.skin_hue_shift + green_w * c.green_hue_shift + blue_w * c.blue_hue_shift;
        let local_sat = 1.0
            + skin_w * (c.skin_sat - 1.0)
            + green_w * (c.green_sat - 1.0)
            + blue_w * (c.blue_sat - 1.0);
        // Film desaturates deep shadows and rolled-off highlights naturally,
        // and uses a smooth shoulder near max saturation so vivid skies never band.
        let luma_roll = 1.0 - 0.30 * (v - 0.5).abs().mul_add(2.0, 0.0).powi(3);
        let raw_s = (s * c.saturation * local_sat * luma_roll).max(0.0);
        s = if raw_s <= 0.72 {
            raw_s
        } else {
            0.72 + 0.26 * ((raw_s - 0.72) / 0.26).tanh()
        };
        rgb = hsv_to_rgb(h, s, v);
    }

    // 5. Split-toning (shadow cast & highlight warmth) in perceptual domain, converted back to linear
    let luma = (0.2126 * rgb[0] + 0.7152 * rgb[1] + 0.0722 * rgb[2]).clamp(0.0, 1.0);
    let p_luma = luma.sqrt();
    let shadow_w = (1.0 - p_luma).powi(2) * (p_luma * 3.5).min(1.0); // fade near pure black so blacks don't clip weirdly
    let high_w = p_luma.powi(2);

    [
        (rgb[0] + c.shadow_tint[0] * shadow_w * 0.45 + c.highlight_tint[0] * high_w * 0.65).clamp(0.0, 1.0),
        (rgb[1] + c.shadow_tint[1] * shadow_w * 0.45 + c.highlight_tint[1] * high_w * 0.65).clamp(0.0, 1.0),
        (rgb[2] + c.shadow_tint[2] * shadow_w * 0.45 + c.highlight_tint[2] * high_w * 0.65).clamp(0.0, 1.0),
    ]
}

/// Smooth cosine bell centered at `center` (in `[0..1)` hue turns) with half-width `radius`.
#[inline]
fn hue_bell(h: f32, center: f32, radius: f32) -> f32 {
    let mut diff = (h - center).abs();
    if diff > 0.5 {
        diff = 1.0 - diff;
    }
    if diff >= radius {
        0.0
    } else {
        let t = diff / radius;
        0.5 * (1.0 + (std::f32::consts::PI * t).cos())
    }
}

/// Filmic density S-curve operating in perceptual (`sqrt(linear)`) space, returning linear `[0..1]`.
#[inline]
fn film_tone_curve(tone: &ToneParams, lin: f32) -> f32 {
    let x = lin.clamp(0.0, 1.0).sqrt();
    // Centered S-curve around mid-grey (0.5 in sqrt-linear ~= 0.25 linear, slightly above 18% grey)
    let pivot = 0.46f32;
    let c = tone.contrast.clamp(0.6, 1.6);

    // Contrast slope around pivot using smooth logistic-like power curve
    let contrasted = if x <= 0.0 {
        0.0
    } else if x >= 1.0 {
        1.0
    } else if x < pivot {
        pivot * (x / pivot).powf(c)
    } else {
        1.0 - (1.0 - pivot) * ((1.0 - x) / (1.0 - pivot)).powf(c)
    };

    // Toe lift & soft highlight shoulder compression
    let toe_lift = tone.black_lift + tone.toe * 0.045 * (1.0 - contrasted).powi(2);
    let shoulder_start = tone.shoulder.clamp(0.55, 0.96);
    let y = if contrasted > shoulder_start {
        let span = (1.0 - shoulder_start).max(0.04);
        let t = (contrasted - shoulder_start) / span;
        // Soft shoulder compression that reaches ~0.985 at white
        shoulder_start + span * (1.0 - (-1.85 * t).exp()) / (1.0 - (-1.85f32).exp()) * 0.985
    } else {
        contrasted
    };

    let out_p = (y * (1.0 - tone.black_lift) + toe_lift).clamp(0.0, 1.0);
    out_p * out_p
}
