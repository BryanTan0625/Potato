//! Film catalog, lazy two-stage LUT baking and the GPU preview LUT export.
//!
//! Each film is described physically in `films/*.toml` (see [`crate::emulsion`]) and rendered through
//! a finish profile in `films/finishes/*.toml`. On first use a film bakes two 48³ LUTs:
//! - **LUT 1**: log2 scene exposure (per channel) -> normalised dye-layer densities
//! - **LUT 2**: normalised dye-layer densities -> display linear sRGB
//!
//! Grain is injected between the two, in density space.

use std::sync::OnceLock;

use rayon::prelude::*;

use crate::emulsion::{FilmModel, FinishSpec, StockKind, StockSpec, LOG_MAX, LOG_MIN, MID_GREY};

/// The physical stock description doubles as the public film spec.
pub type FilmSpec = StockSpec;

pub const LUT_DIM: usize = 48;

/// Grain amplitude constant (density units per unit `grain.amount`).
const GRAIN_K: f32 = 0.085;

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
    include_str!("../../../films/cinema-250d.toml"),
    include_str!("../../../films/pastel-400.toml"),
    include_str!("../../../films/chrome-64.toml"),
    include_str!("../../../films/cine-400d.toml"),
    include_str!("../../../films/mono-cine-250.toml"),
    include_str!("../../../films/ember-200.toml"),
];

const BUILTIN_FINISHES: &[&str] = &[
    include_str!("../../../films/finishes/frontier.toml"),
    include_str!("../../../films/finishes/noritsu.toml"),
    include_str!("../../../films/finishes/endura.toml"),
    include_str!("../../../films/finishes/lightbox.toml"),
    include_str!("../../../films/finishes/bw_print.toml"),
    include_str!("../../../films/finishes/print_2383.toml"),
];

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

/// Two-stage film LUTs + spatial-effect parameters for the OpenGL ES 3.0 live preview shader.
#[derive(Debug, Clone, uniffi::Record)]
pub struct PreviewLut {
    pub film_id: String,
    pub size: u32,
    /// Stage 1 (log2 exposure -> normalised densities), `size^3` RGBA16F texels (little-endian
    /// half floats, R fastest then G then B — matches `glTexImage3D`).
    pub lut1_rgba16f: Vec<u8>,
    /// Stage 2 (normalised densities -> display linear sRGB), same layout.
    pub lut2_rgba16f: Vec<u8>,
    pub log_min: f32,
    pub log_max: f32,
    pub monochrome: bool,
    pub grain_size: f32,
    pub grain_layer_r: f32,
    pub grain_layer_g: f32,
    pub grain_layer_b: f32,
    pub grain_amp_r: f32,
    pub grain_amp_g: f32,
    pub grain_amp_b: f32,
    pub grain_shared: f32,
    pub halation_amount: f32,
    /// Scene-linear threshold (0.18 = grey card).
    pub halation_threshold: f32,
    pub halation_radius: f32,
    pub halation_tint_r: f32,
    pub halation_tint_g: f32,
    pub halation_tint_b: f32,
    pub vignette_amount: f32,
}

/// High-precision f32 3D LUT over `[0,1]^3` with tetrahedral interpolation.
#[derive(Clone)]
pub struct Lut3DFloat {
    pub dim: usize,
    /// Flat array of `dim^3` entries indexed by `(b * D + g) * D + r`.
    pub nodes: Vec<[f32; 3]>,
}

impl Lut3DFloat {
    /// Bake `f` over the lattice (parallel).
    pub fn bake<F: Fn([f32; 3]) -> [f32; 3] + Sync>(dim: usize, f: F) -> Self {
        let max_f = (dim - 1) as f32;
        let nodes: Vec<[f32; 3]> = (0..dim * dim * dim)
            .into_par_iter()
            .map(|i| {
                let r = i % dim;
                let g = (i / dim) % dim;
                let b = i / (dim * dim);
                f([r as f32 / max_f, g as f32 / max_f, b as f32 / max_f])
            })
            .collect();
        Self { dim, nodes }
    }

    /// Identity LUT (output == input coordinates).
    pub fn identity(dim: usize) -> Self {
        Self::bake(dim, |c| c)
    }

    /// Tetrahedral interpolation (superior to trilinear along the neutral axis).
    #[inline]
    pub fn sample_tetra(&self, c: [f32; 3]) -> [f32; 3] {
        let d = self.dim;
        let scale = (d - 1) as f32;
        let rx = c[0].clamp(0.0, 1.0) * scale;
        let gx = c[1].clamp(0.0, 1.0) * scale;
        let bx = c[2].clamp(0.0, 1.0) * scale;

        let r0 = (rx as usize).min(d - 2);
        let g0 = (gx as usize).min(d - 2);
        let b0 = (bx as usize).min(d - 2);
        let fr = rx - r0 as f32;
        let fg = gx - g0 as f32;
        let fb = bx - b0 as f32;

        let sr = 1usize;
        let sg = d;
        let sb = d * d;
        let base = b0 * sb + g0 * sg + r0;
        let n = &self.nodes;
        let c000 = n[base];
        let c111 = n[base + sr + sg + sb];

        let (w1, c_a, w2, c_b, w3) = if fr >= fg {
            if fg >= fb {
                (fr - fg, n[base + sr], fg - fb, n[base + sr + sg], fb)
            } else if fr >= fb {
                (fr - fb, n[base + sr], fb - fg, n[base + sr + sb], fg)
            } else {
                (fb - fr, n[base + sb], fr - fg, n[base + sr + sb], fg)
            }
        } else if fr >= fb {
            (fg - fr, n[base + sg], fr - fb, n[base + sr + sg], fb)
        } else if fg >= fb {
            (fg - fb, n[base + sg], fb - fr, n[base + sg + sb], fr)
        } else {
            (fb - fg, n[base + sb], fg - fr, n[base + sg + sb], fr)
        };

        let w0 = 1.0 - (w1 + w2 + w3);
        [
            w0 * c000[0] + w1 * c_a[0] + w2 * c_b[0] + w3 * c111[0],
            w0 * c000[1] + w1 * c_a[1] + w2 * c_b[1] + w3 * c111[1],
            w0 * c000[2] + w1 * c_a[2] + w2 * c_b[2] + w3 * c111[2],
        ]
    }

    /// RGBA16F little-endian bytes for GPU upload.
    pub fn to_rgba16f_bytes(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(self.nodes.len() * 8);
        for n in &self.nodes {
            for v in [n[0], n[1], n[2], 1.0] {
                out.extend_from_slice(&f32_to_f16_bits(v).to_le_bytes());
            }
        }
        out
    }
}

/// Baked, ready-to-render film.
pub struct FilmLuts {
    pub model: FilmModel,
    pub lut1: Lut3DFloat,
    pub lut2: Lut3DFloat,
    /// Per-layer grain amplitude in normalised-density units (multiplied by `sqrt(dn + 0.02)`).
    pub grain_amp: [f32; 3],
    pub monochrome: bool,
}

impl FilmLuts {
    pub fn bake(spec: &FilmSpec, finish: &FinishSpec) -> Result<Self, String> {
        let model = FilmModel::build(spec, finish)?;
        let lut1 = Lut3DFloat::bake(LUT_DIM, |t| model.stage1(t));
        let lut2 = Lut3DFloat::bake(LUT_DIM, |dn| model.stage2(dn));
        let mut grain_amp = [0.0f32; 3];
        for (c, amp) in grain_amp.iter_mut().enumerate() {
            let range = (model.d_hi[c] - model.d_lo[c]).max(0.1);
            *amp = spec.grain.amount * GRAIN_K * spec.grain.layer_size[c].max(0.1).sqrt() / range.sqrt();
        }
        let monochrome = model.kind == StockKind::BlackWhite;
        Ok(Self { model, lut1, lut2, grain_amp, monochrome })
    }
}

struct CachedFilm {
    spec: FilmSpec,
    finish: FinishSpec,
    luts: OnceLock<FilmLuts>,
}

fn strip_bom(s: &str) -> &str {
    s.trim_start_matches('\u{feff}')
}

fn catalog() -> &'static Vec<CachedFilm> {
    static CATALOG: OnceLock<Vec<CachedFilm>> = OnceLock::new();
    CATALOG.get_or_init(|| {
        let finishes: Vec<FinishSpec> = BUILTIN_FINISHES
            .iter()
            .map(|src| toml::from_str(strip_bom(src)).expect("Invalid built-in finish TOML"))
            .collect();
        BUILTIN_TOMLS
            .iter()
            .map(|src| {
                let spec: FilmSpec = toml::from_str(strip_bom(src))
                    .unwrap_or_else(|e| panic!("Invalid built-in film TOML: {e}"));
                let finish = finishes
                    .iter()
                    .find(|f| f.id == spec.finish)
                    .unwrap_or_else(|| panic!("Unknown finish '{}' for film {}", spec.finish, spec.id))
                    .clone();
                CachedFilm { spec, finish, luts: OnceLock::new() }
            })
            .collect()
    })
}

impl CachedFilm {
    fn luts(&self) -> &FilmLuts {
        self.luts.get_or_init(|| {
            FilmLuts::bake(&self.spec, &self.finish)
                .unwrap_or_else(|e| panic!("Film {} failed to bake: {e}", self.spec.id))
        })
    }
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

pub fn get_film(film_id: &str) -> Option<(&'static FilmSpec, &'static FilmLuts)> {
    catalog().iter().find(|f| f.spec.id == film_id).map(|f| (&f.spec, f.luts()))
}

pub fn get_preview_lut(film_id: &str) -> Option<PreviewLut> {
    let (spec, luts) = get_film(film_id)?;
    Some(PreviewLut {
        film_id: spec.id.clone(),
        size: LUT_DIM as u32,
        lut1_rgba16f: luts.lut1.to_rgba16f_bytes(),
        lut2_rgba16f: luts.lut2.to_rgba16f_bytes(),
        log_min: LOG_MIN,
        log_max: LOG_MAX,
        monochrome: luts.monochrome,
        grain_size: spec.grain.size,
        grain_layer_r: spec.grain.layer_size[0],
        grain_layer_g: spec.grain.layer_size[1],
        grain_layer_b: spec.grain.layer_size[2],
        grain_amp_r: luts.grain_amp[0],
        grain_amp_g: luts.grain_amp[1],
        grain_amp_b: luts.grain_amp[2],
        grain_shared: spec.grain.shared.clamp(0.0, 1.0),
        halation_amount: spec.halation.amount,
        halation_threshold: halation_threshold_linear(spec),
        halation_radius: spec.halation.radius,
        halation_tint_r: spec.halation.tint[0],
        halation_tint_g: spec.halation.tint[1],
        halation_tint_b: spec.halation.tint[2],
        vignette_amount: spec.vignette.amount,
    })
}

pub fn halation_threshold_linear(spec: &FilmSpec) -> f32 {
    MID_GREY * 2f32.powf(spec.halation.threshold_ev)
}

/// IEEE-754 binary32 -> binary16 (round-to-nearest-even, handles subnormals / overflow).
pub fn f32_to_f16_bits(v: f32) -> u16 {
    let x = v.to_bits();
    let sign = ((x >> 16) & 0x8000) as u16;
    let exp = ((x >> 23) & 0xff) as i32;
    let mant = x & 0x007f_ffff;
    if exp == 0xff {
        return sign | 0x7c00 | if mant != 0 { 0x200 } else { 0 };
    }
    let e = exp - 127 + 15;
    if e >= 0x1f {
        return sign | 0x7c00;
    }
    if e <= 0 {
        if e < -10 {
            return sign;
        }
        let m = mant | 0x0080_0000;
        let shift = (14 - e) as u32;
        let half = 1u32 << (shift - 1);
        let mut r = m >> shift;
        let rem = m & ((1 << shift) - 1);
        if rem > half || (rem == half && (r & 1) == 1) {
            r += 1;
        }
        return sign | r as u16;
    }
    let mut r = ((e as u32) << 10) | (mant >> 13);
    let rem = mant & 0x1fff;
    if rem > 0x1000 || (rem == 0x1000 && (r & 1) == 1) {
        r += 1;
    }
    sign | r as u16
}
