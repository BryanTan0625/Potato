//! Spectral color science primitives used to *bake* the film LUTs.
//!
//! - 380–730 nm wavelength grid at 5 nm (71 samples)
//! - CIE 1931 2° colour-matching functions (Wyman–Sloan–Shirley 2013 multi-lobe fit, < 1% error)
//! - Planckian illuminants (tungsten 3200 K, daylight-like 5000–6500 K)
//! - Bradford chromatic adaptation and XYZ -> linear sRGB (D65)
//! - A smooth, energy-conserving RGB -> reflectance basis so that every scene colour is turned
//!   into a physically plausible spectrum before it "exposes" the film layers.
//!
//! Nothing here runs per pixel: it is only evaluated while generating the 3D LUTs.

use std::sync::OnceLock;

pub const L_MIN: f32 = 380.0;
pub const L_STEP: f32 = 5.0;
pub const N_L: usize = 71;

pub type Spectrum = [f32; N_L];
pub type Mat3 = [[f32; 3]; 3];

#[inline]
pub fn wavelength(i: usize) -> f32 {
    L_MIN + i as f32 * L_STEP
}

/// Sum of Gaussian lobes `[peak_nm, sigma_nm, weight]` (weights may be negative, e.g. Fuji's
/// 4th-layer inhibition acting on the red record).
pub fn gauss_mix(lobes: &[[f32; 3]]) -> Spectrum {
    let mut s = [0.0f32; N_L];
    for (i, v) in s.iter_mut().enumerate() {
        let l = wavelength(i);
        for lobe in lobes {
            let t = (l - lobe[0]) / lobe[1].max(1.0);
            *v += lobe[2] * (-0.5 * t * t).exp();
        }
    }
    s
}

/// Planck black-body spectral radiance, normalised to 1.0 at 560 nm.
pub fn planck(cct: f32) -> Spectrum {
    const C2: f64 = 1.4388e7; // nm·K
    let raw = |l: f64| -> f64 { l.powi(-5) / ((C2 / (l * cct as f64)).exp() - 1.0) };
    let norm = raw(560.0);
    let mut s = [0.0f32; N_L];
    for (i, v) in s.iter_mut().enumerate() {
        *v = (raw(wavelength(i) as f64) / norm) as f32;
    }
    s
}

#[inline]
fn piecewise_gauss(l: f32, mu: f32, s1: f32, s2: f32) -> f32 {
    let t = (l - mu) / if l < mu { s1 } else { s2 };
    (-0.5 * t * t).exp()
}

/// CIE 1931 2° observer (Wyman, Sloan & Shirley, JCGT 2013).
pub fn cmf() -> &'static [[f32; 3]; N_L] {
    static CMF: OnceLock<[[f32; 3]; N_L]> = OnceLock::new();
    CMF.get_or_init(|| {
        let mut t = [[0.0f32; 3]; N_L];
        for (i, row) in t.iter_mut().enumerate() {
            let l = wavelength(i);
            row[0] = 1.056 * piecewise_gauss(l, 599.8, 37.9, 31.0)
                + 0.362 * piecewise_gauss(l, 442.0, 16.0, 26.7)
                - 0.065 * piecewise_gauss(l, 501.1, 20.4, 26.2);
            row[1] = 0.821 * piecewise_gauss(l, 568.8, 46.9, 40.5)
                + 0.286 * piecewise_gauss(l, 530.9, 16.3, 31.1);
            row[2] = 1.217 * piecewise_gauss(l, 437.0, 11.8, 36.0)
                + 0.681 * piecewise_gauss(l, 459.0, 26.0, 13.8);
        }
        t
    })
}

#[inline]
pub fn dot(a: &Spectrum, b: &Spectrum) -> f32 {
    a.iter().zip(b.iter()).map(|(x, y)| x * y).sum()
}

#[inline]
pub fn mul(a: &Spectrum, b: &Spectrum) -> Spectrum {
    let mut o = [0.0f32; N_L];
    for i in 0..N_L {
        o[i] = a[i] * b[i];
    }
    o
}

/// Un-normalised tristimulus integral of a stimulus spectrum.
pub fn spectrum_xyz(s: &Spectrum) -> [f32; 3] {
    let c = cmf();
    let mut xyz = [0.0f32; 3];
    for i in 0..N_L {
        xyz[0] += s[i] * c[i][0];
        xyz[1] += s[i] * c[i][1];
        xyz[2] += s[i] * c[i][2];
    }
    xyz
}

// ---------------------------------------------------------------- 3x3 helpers

#[inline]
pub fn mat_vec(m: &Mat3, v: [f32; 3]) -> [f32; 3] {
    [
        m[0][0] * v[0] + m[0][1] * v[1] + m[0][2] * v[2],
        m[1][0] * v[0] + m[1][1] * v[1] + m[1][2] * v[2],
        m[2][0] * v[0] + m[2][1] * v[1] + m[2][2] * v[2],
    ]
}

pub fn mat_mul(a: &Mat3, b: &Mat3) -> Mat3 {
    let mut o = [[0.0f32; 3]; 3];
    for r in 0..3 {
        for c in 0..3 {
            o[r][c] = a[r][0] * b[0][c] + a[r][1] * b[1][c] + a[r][2] * b[2][c];
        }
    }
    o
}

pub fn mat_inv(m: &Mat3) -> Mat3 {
    let a = m;
    let det = a[0][0] * (a[1][1] * a[2][2] - a[1][2] * a[2][1])
        - a[0][1] * (a[1][0] * a[2][2] - a[1][2] * a[2][0])
        + a[0][2] * (a[1][0] * a[2][1] - a[1][1] * a[2][0]);
    if det.abs() < 1e-12 || !det.is_finite() {
        return [[1.0, 0.0, 0.0], [0.0, 1.0, 0.0], [0.0, 0.0, 1.0]];
    }
    let inv_det = 1.0 / det;
    [
        [
            (a[1][1] * a[2][2] - a[1][2] * a[2][1]) * inv_det,
            (a[0][2] * a[2][1] - a[0][1] * a[2][2]) * inv_det,
            (a[0][1] * a[1][2] - a[0][2] * a[1][1]) * inv_det,
        ],
        [
            (a[1][2] * a[2][0] - a[1][0] * a[2][2]) * inv_det,
            (a[0][0] * a[2][2] - a[0][2] * a[2][0]) * inv_det,
            (a[0][2] * a[1][0] - a[0][0] * a[1][2]) * inv_det,
        ],
        [
            (a[1][0] * a[2][1] - a[1][1] * a[2][0]) * inv_det,
            (a[0][1] * a[2][0] - a[0][0] * a[2][1]) * inv_det,
            (a[0][0] * a[1][1] - a[0][1] * a[1][0]) * inv_det,
        ],
    ]
}

pub const XYZ_TO_SRGB: Mat3 = [
    [3.2404542, -1.5371385, -0.4985314],
    [-0.969_266, 1.8760108, 0.0415560],
    [0.0556434, -0.2040259, 1.0572252],
];

pub const D65_WHITE: [f32; 3] = [0.95047, 1.0, 1.08883];

const BRADFORD: Mat3 = [
    [0.8951, 0.2664, -0.1614],
    [-0.7502, 1.7135, 0.0367],
    [0.0389, -0.0685, 1.0296],
];

/// Bradford adaptation matrix from `src_white` XYZ to D65.
pub fn bradford_to_d65(src_white: [f32; 3]) -> Mat3 {
    let s = mat_vec(&BRADFORD, src_white);
    let d = mat_vec(&BRADFORD, D65_WHITE);
    let scale = [[d[0] / s[0], 0.0, 0.0], [0.0, d[1] / s[1], 0.0], [0.0, 0.0, d[2] / s[2]]];
    mat_mul(&mat_inv(&BRADFORD), &mat_mul(&scale, &BRADFORD))
}

/// Converts stimuli seen under a given illuminant into adapted linear sRGB (D65),
/// normalised so that a perfect diffuser (flat spectrum = 1) maps to RGB (1, 1, 1).
#[derive(Clone)]
pub struct Observer {
    illum: Spectrum,
    to_srgb: Mat3,
}

impl Observer {
    pub fn new(illum: Spectrum) -> Self {
        let white = spectrum_xyz(&illum);
        let k = 1.0 / white[1];
        let white_n = [white[0] * k, 1.0, white[2] * k];
        let adapt = bradford_to_d65(white_n);
        let mut to_srgb = mat_mul(&XYZ_TO_SRGB, &adapt);
        for row in to_srgb.iter_mut() {
            for v in row.iter_mut() {
                *v *= k;
            }
        }
        Self { illum, to_srgb }
    }

    /// Linear sRGB of a reflectance / transmittance spectrum viewed under this observer's illuminant.
    pub fn rgb_of(&self, refl: &Spectrum) -> [f32; 3] {
        mat_vec(&self.to_srgb, spectrum_xyz(&mul(refl, &self.illum)))
    }

    pub fn illuminant(&self) -> &Spectrum {
        &self.illum
    }
}

// ---------------------------------------------------------------- RGB -> spectrum

/// Smooth three-function reflectance basis (blue / green / red bands, summing to exactly 1 at
/// every wavelength) plus the 3x3 correction that makes the reconstruction colorimetrically exact
/// for linear sRGB under D65: `refl(λ) = Σ_k (A⁻¹·rgb)_k · B_k(λ)`.
///
/// Because the mapping is linear, every film layer's exposure becomes an exact 3x3 matrix
/// of the scene's linear RGB -> HDR- and exposure-consistent, and cheap.
pub struct CameraBasis {
    pub bands: [Spectrum; 3], // [red, green, blue]
    pub a_inv: Mat3,
}

pub fn camera_basis() -> &'static CameraBasis {
    static BASIS: OnceLock<CameraBasis> = OnceLock::new();
    BASIS.get_or_init(|| {
        let sig = |x: f32| 1.0 / (1.0 + (-x).exp());
        let mut red = [0.0f32; N_L];
        let mut green = [0.0f32; N_L];
        let mut blue = [0.0f32; N_L];
        for i in 0..N_L {
            let l = wavelength(i);
            blue[i] = 1.0 - sig((l - 492.0) / 11.0);
            red[i] = sig((l - 588.0) / 10.0);
            green[i] = (1.0 - blue[i] - red[i]).max(0.0);
        }
        let d65 = Observer::new(planck(6504.0));
        let cr = d65.rgb_of(&red);
        let cg = d65.rgb_of(&green);
        let cb = d65.rgb_of(&blue);
        // Columns = sRGB of each band
        let a = [[cr[0], cg[0], cb[0]], [cr[1], cg[1], cb[1]], [cr[2], cg[2], cb[2]]];
        CameraBasis { bands: [red, green, blue], a_inv: mat_inv(&a) }
    })
}

/// Reconstruct a reflectance-like spectrum for linear sRGB (used by tests / tooling).
pub fn rgb_to_spectrum(rgb: [f32; 3]) -> Spectrum {
    let b = camera_basis();
    let c = mat_vec(&b.a_inv, rgb);
    let mut s = [0.0f32; N_L];
    for (i, slot) in s.iter_mut().enumerate() {
        *slot = c[0] * b.bands[0][i] + c[1] * b.bands[1][i] + c[2] * b.bands[2][i];
    }
    s
}

/// Log10 of a strictly positive value (with floor).
#[inline]
pub fn log10c(x: f32) -> f32 {
    x.max(1e-9).log10()
}
