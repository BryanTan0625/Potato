//! Physical film model: scene light -> layer exposures -> DIR interimage -> H&D curves -> dye densities
//! -> finish (lab scan / optical RA-4 print / slide projection / B&W print) -> display linear sRGB.
//!
//! The model is evaluated only at LUT-bake time:
//! - **Stage 1** (`negative_densities`): log2 scene-linear camera RGB -> three dye-layer densities.
//! - **Stage 2** (`finish_rgb`): dye-layer densities -> display linear sRGB.
//!
//! Grain is applied *between* the two stages, in density space, exactly where it lives on real film.

use super::spectral::{
    camera_basis, dot, gauss_mix, log10c, mat_inv, mat_vec, planck, Mat3, Observer, Spectrum, N_L,
};
use super::stock::{Curve, DyeSet, FinishSpec, FinishTrim, StockKind, StockSpec};

/// Stage-1 LUT input domain: per-channel log2 exposure relative to an 18% grey card.
pub const LOG_MIN: f32 = -11.0;
pub const LOG_MAX: f32 = 6.0;
pub const MID_GREY: f32 = 0.18;
const LOG10_2: f32 = std::f32::consts::LOG10_2;
const LUMA: [f32; 3] = [0.2126, 0.7152, 0.0722];

#[derive(Clone)]
struct DyeSpectra {
    /// Index 0 = cyan (red record), 1 = magenta (green record), 2 = yellow (blue record).
    main: [Spectrum; 3],
    unwanted: [Spectrum; 3],
    mask: f32,
}

impl DyeSpectra {
    fn from_set(set: &DyeSet) -> Self {
        Self {
            main: [gauss_mix(&set.cyan.main), gauss_mix(&set.magenta.main), gauss_mix(&set.yellow.main)],
            unwanted: [
                gauss_mix(&set.cyan.unwanted),
                gauss_mix(&set.magenta.unwanted),
                gauss_mix(&set.yellow.unwanted),
            ],
            mask: set.mask.clamp(0.0, 1.0),
        }
    }

    /// Scale the three dye absorption profiles so `[1, 1, 1]` yields neutral 1.0 visual density
    /// under `observer` (ISO Equivalent Neutral Density, END — how E-6 slide & RA-4 paper
    /// datasheet curves are defined). Ensures neutral grey scales track cleanly from d_min to d_max.
    fn normalise_end(&mut self, observer: &Observer) {
        let base = self.clone();
        let log_s = solve3(
            |u| {
                let a = [u[0].exp(), u[1].exp(), u[2].exp()];
                observer.rgb_of(&base.transmittance(a, [0.0; 3]))
            },
            [0.1, 0.1, 0.1],
        );
        for (k, &ls) in log_s.iter().enumerate() {
            let s = ls.exp();
            for i in 0..N_L {
                self.main[k][i] *= s;
                self.unwanted[k][i] *= s;
            }
        }
    }

    /// Spectral transmittance for dye amounts `a`. With masking, the coloured couplers that remain
    /// where little dye formed cancel the dyes' unwanted absorptions (the orange mask of C-41 film).
    fn transmittance(&self, a: [f32; 3], a_max: [f32; 3]) -> Spectrum {
        let mut t = [0.0f32; N_L];
        for (i, v) in t.iter_mut().enumerate() {
            let mut d = 0.0;
            for k in 0..3 {
                let ak = a[k].max(0.0);
                d += ak * self.main[k][i]
                    + self.unwanted[k][i] * (ak + self.mask * (a_max[k] - ak).max(0.0));
            }
            *v = 10f32.powf(-d);
        }
        t
    }
}

#[derive(Clone)]
enum Finish {
    /// Lab scanner (Frontier / Noritsu): narrow-band scan densities, per-channel levels, tone curve.
    Scan { q: [Spectrum; 3], s_mid: [f32; 3], gamma: [f32; 3], curve: Curve },
    /// Optical print on colour paper.
    Print {
        q: Box<[Spectrum; 3]>,
        lp_mid: [f32; 3],
        offsets: [f32; 3],
        curve: Curve,
        dyes: Box<DyeSpectra>,
        observer: Observer,
        white: [f32; 3],
    },
    /// Reversal film viewed directly on a light box / projector.
    View { observer: Observer, white: [f32; 3] },
    /// Silver B&W negative -> neutral print.
    Bw { d_mid: f32, gamma: f32, curve: Curve, tone: [f32; 3] },
}

#[derive(Clone)]
pub struct FilmModel {
    pub kind: StockKind,
    cam_to_layer: Mat3,
    curves: [Curve; 3],
    direction: f32,
    dir: Mat3,
    balance_x: [f32; 3],
    dyes: Option<DyeSpectra>,
    a_max: [f32; 3],
    finish: Finish,
    trim: FinishTrim,
    saturation: f32,
    matrix: Option<Mat3>,
    flare: f32,
    /// Stage-1 output normalisation range per layer.
    pub d_lo: [f32; 3],
    pub d_hi: [f32; 3],
}

impl FilmModel {
    pub fn build(stock: &StockSpec, finish: &FinishSpec) -> Result<Self, String> {
        let kind = StockKind::parse(&stock.kind);
        let trim = stock.trim.clone();
        let basis = camera_basis();
        let scene = planck(stock.light.scene_cct);
        let balance = planck(stock.light.balance_cct);

        // ---- Spectral sensitivities -> exact 3x3 camera-RGB -> layer-exposure matrix
        let sens: [Spectrum; 3] = match kind {
            StockKind::BlackWhite => {
                let pan = gauss_mix(stock.panchromatic.as_ref().ok_or("B&W stock needs `panchromatic`")?);
                [pan, pan, pan]
            }
            _ => {
                let s = stock.sensitivity.as_ref().ok_or("colour stock needs [sensitivity]")?;
                [gauss_mix(&s.red), gauss_mix(&s.green), gauss_mix(&s.blue)]
            }
        };
        let mut kn = [[0.0f32; 3]; 3];
        for (i, row) in kn.iter_mut().enumerate() {
            let norm = dot(&balance, &sens[i]).max(1e-9);
            for (k, slot) in row.iter_mut().enumerate() {
                let mut lit = basis.bands[k];
                for (w, e) in lit.iter_mut().zip(scene.iter()) {
                    *w *= e;
                }
                *slot = dot(&lit, &sens[i]) / norm;
            }
        }
        let cam_to_layer = mul3(&kn, &basis.a_inv);

        // ---- Characteristic curves
        let direction = if kind == StockKind::Slide { -1.0 } else { 1.0 };
        let mut curves: [Curve; 3] = match kind {
            StockKind::BlackWhite => {
                let c = stock.neutral_curve.ok_or("B&W stock needs [neutral_curve]")?;
                [c, c, c]
            }
            _ => stock.curves.as_ref().ok_or("colour stock needs [curves]")?.to_array(),
        };
        if kind == StockKind::Slide {
            for c in curves.iter_mut() {
                *c = c.scaled(trim.contrast);
            }
        }
        let a_max = [curves[0].d_max, curves[1].d_max, curves[2].d_max];
        let dyes = match kind {
            StockKind::BlackWhite => None,
            _ => Some(DyeSpectra::from_set(stock.dyes.as_ref().ok_or("colour stock needs [dyes]")?)),
        };

        let mut model = FilmModel {
            kind,
            cam_to_layer,
            curves,
            direction,
            dir: stock.interimage.matrix,
            balance_x: [0.0; 3],
            dyes,
            a_max,
            finish: Finish::View { observer: Observer::new(planck(5400.0)), white: [1.0; 3] },
            trim: trim.clone(),
            saturation: finish.saturation * trim.saturation,
            matrix: finish.matrix,
            flare: finish.flare.max(0.0),
            d_lo: [0.0; 3],
            d_hi: [1.0; 3],
        };

        // ---- Finish
        model.finish = match kind {
            StockKind::BlackWhite => {
                let curve = finish.curve.ok_or("B&W finish needs [curve]")?.scaled(trim.contrast);
                let d0 = model.negative_densities_lin([MID_GREY; 3])[0];
                let up = model.negative_densities_lin([MID_GREY * 2.0; 3])[0];
                let dn = model.negative_densities_lin([MID_GREY * 0.5; 3])[0];
                Finish::Bw { d_mid: d0, gamma: ((up - dn) * 0.5).max(1e-3), curve, tone: finish.tone }
            }
            StockKind::Slide => {
                let observer = Observer::new(planck(finish.viewing_cct));
                if let Some(ref mut d) = model.dyes {
                    d.normalise_end(&observer);
                }
                let dyes = model.dyes.clone().unwrap();
                let clear = dyes.transmittance(
                    [model.curves[0].d_min, model.curves[1].d_min, model.curves[2].d_min],
                    a_max,
                );
                let white = observer.rgb_of(&clear);
                model.finish = Finish::View { observer, white };
                // Manufacturer balance: per-layer speed offsets so a grey card is reproduced neutral.
                let target = MID_GREY * 2f32.powf(trim.exposure);
                let tgt = [
                    target * 2f32.powf(trim.balance[0]),
                    target * 2f32.powf(trim.balance[1]),
                    target * 2f32.powf(trim.balance[2]),
                ];
                let base = model.clone();
                let off = solve3(
                    |o| {
                        let mut m = base.clone();
                        m.balance_x = o;
                        m.finish_rgb_raw(m.negative_densities_lin([MID_GREY; 3]))
                    },
                    tgt,
                );
                model.balance_x = off;
                model.finish.clone()
            }
            StockKind::ColorNegative => match finish.mode.as_str() {
                "print" => {
                    let mut paper_dyes =
                        DyeSpectra::from_set(finish.paper_dyes.as_ref().ok_or("print finish needs [paper_dyes]")?);
                    let ps = finish.paper_sensitivity.as_ref().ok_or("print finish needs [paper_sensitivity]")?;
                    let enl = planck(finish.enlarger_cct);
                    let q = normalise3([gauss_mix(&ps.red), gauss_mix(&ps.green), gauss_mix(&ps.blue)], &enl);
                    let curve = finish.curve.ok_or("print finish needs [curve]")?.scaled(trim.contrast);
                    let observer = Observer::new(planck(finish.viewing_cct));
                    paper_dyes.normalise_end(&observer);
                    let paper_white = paper_dyes.transmittance([curve.d_min; 3], [0.0; 3]);
                    let white = observer.rgb_of(&paper_white);
                    let neg_dyes = model.dyes.as_ref().unwrap();
                    let d_mid = model.negative_densities_layer_exposure([MID_GREY; 3]);
                    let t_mid = neg_dyes.transmittance(d_mid, a_max);
                    let lp_mid = [
                        log10c(dot(&t_mid, &q[0])),
                        log10c(dot(&t_mid, &q[1])),
                        log10c(dot(&t_mid, &q[2])),
                    ];
                    model.finish = Finish::Print {
                        q: Box::new(q),
                        lp_mid,
                        offsets: [0.0; 3],
                        curve,
                        dyes: Box::new(paper_dyes),
                        observer,
                        white,
                    };
                    // Enlarger filtration: neutral 18% grey shot under balance_cct prints neutral.
                    let base = model.clone();
                    let off = solve3(
                        |o| {
                            let mut m = base.clone();
                            if let Finish::Print { offsets, .. } = &mut m.finish {
                                *offsets = o;
                            }
                            m.finish_rgb_raw(d_mid)
                        },
                        [MID_GREY; 3],
                    );
                    if let Finish::Print { offsets, .. } = &mut model.finish {
                        *offsets = off;
                    }
                    model.finish.clone()
                }
                _ => {
                    let sc = finish.scanner.as_ref().ok_or("scan finish needs [scanner]")?;
                    let flat = [1.0f32; N_L];
                    let q = normalise3([gauss_mix(&sc.red), gauss_mix(&sc.green), gauss_mix(&sc.blue)], &flat);
                    let curve = finish.curve.ok_or("scan finish needs [curve]")?.scaled(trim.contrast);
                    let dyes = model.dyes.as_ref().unwrap();
                    let scan = |d: [f32; 3]| -> [f32; 3] {
                        let t = dyes.transmittance(d, a_max);
                        [-log10c(dot(&t, &q[0])), -log10c(dot(&t, &q[1])), -log10c(dot(&t, &q[2]))]
                    };
                    let s_mid = scan(model.negative_densities_layer_exposure([MID_GREY; 3]));
                    let s_up = scan(model.negative_densities_layer_exposure([MID_GREY * 2.0; 3]));
                    let s_dn = scan(model.negative_densities_layer_exposure([MID_GREY * 0.5; 3]));
                    let gamma = [
                        ((s_up[0] - s_dn[0]) * 0.5).max(1e-3),
                        ((s_up[1] - s_dn[1]) * 0.5).max(1e-3),
                        ((s_up[2] - s_dn[2]) * 0.5).max(1e-3),
                    ];
                    Finish::Scan { q, s_mid, gamma, curve }
                }
            },
        };

        // ---- Stage-1 output range (over the whole input cube, incl. DIR excursions)
        let mut lo = [f32::MAX; 3];
        let mut hi = [f32::MIN; 3];
        let n = 13;
        for bi in 0..n {
            for gi in 0..n {
                for ri in 0..n {
                    let t = [ri as f32 / (n - 1) as f32, gi as f32 / (n - 1) as f32, bi as f32 / (n - 1) as f32];
                    let d = model.negative_densities_log(t);
                    for c in 0..3 {
                        lo[c] = lo[c].min(d[c]);
                        hi[c] = hi[c].max(d[c]);
                    }
                }
            }
        }
        for c in 0..3 {
            let pad = (hi[c] - lo[c]).max(0.05) * 0.03;
            model.d_lo[c] = lo[c] - pad;
            model.d_hi[c] = hi[c] + pad;
        }
        Ok(model)
    }

    // ------------------------------------------------------------------ stage 1

    /// Dye densities for linear scene camera RGB (exposure-relative, 0.18 = grey card).
    pub fn negative_densities_lin(&self, cam: [f32; 3]) -> [f32; 3] {
        self.negative_densities_layer_exposure(mat_vec(&self.cam_to_layer, cam))
    }

    /// Dye densities from already-integrated layer exposures `h` (0.18 = balanced grey card).
    pub fn negative_densities_layer_exposure(&self, h: [f32; 3]) -> [f32; 3] {
        let x = [
            log10c(h[0] / MID_GREY) + self.balance_x[0],
            log10c(h[1] / MID_GREY) + self.balance_x[1],
            log10c(h[2] / MID_GREY) + self.balance_x[2],
        ];
        if self.kind == StockKind::BlackWhite {
            let d = self.curves[0].eval(x[0], 1.0);
            return [d, d, d];
        }
        let s = self.direction;
        let d0 = [self.curves[0].eval(x[0], s), self.curves[1].eval(x[1], s), self.curves[2].eval(x[2], s)];
        // DIR-coupler interimage effect: layers that developed more than the neutral average
        // inhibit their neighbours, increasing colour separation without touching neutrals.
        let c = [
            (d0[0] - self.curves[0].d_mid) / (s * self.curves[0].gamma.max(1e-4)),
            (d0[1] - self.curves[1].d_mid) / (s * self.curves[1].gamma.max(1e-4)),
            (d0[2] - self.curves[2].d_mid) / (s * self.curves[2].gamma.max(1e-4)),
        ];
        let mean = (c[0] + c[1] + c[2]) / 3.0;
        let dev = [c[0] - mean, c[1] - mean, c[2] - mean];
        let mut d = [0.0f32; 3];
        for i in 0..3 {
            let mut xi = x[i];
            for (j, &dj) in dev.iter().enumerate() {
                if i != j {
                    xi -= self.dir[i][j] * dj;
                }
            }
            d[i] = self.curves[i].eval(xi, s);
        }
        d
    }

    /// Stage-1 LUT node: `t` in `[0,1]^3` encodes per-channel log2 exposure over `[LOG_MIN, LOG_MAX]`.
    pub fn negative_densities_log(&self, t: [f32; 3]) -> [f32; 3] {
        let cam = [decode_log(t[0]), decode_log(t[1]), decode_log(t[2])];
        self.negative_densities_lin(cam)
    }

    /// Stage-1 normalised output in `[0,1]^3`.
    pub fn stage1(&self, t: [f32; 3]) -> [f32; 3] {
        let d = self.negative_densities_log(t);
        [
            (d[0] - self.d_lo[0]) / (self.d_hi[0] - self.d_lo[0]),
            (d[1] - self.d_lo[1]) / (self.d_hi[1] - self.d_lo[1]),
            (d[2] - self.d_lo[2]) / (self.d_hi[2] - self.d_lo[2]),
        ]
    }

    // ------------------------------------------------------------------ stage 2

    /// Stage-2 LUT node: normalised densities -> display sRGB `[0,1]^3`.
    /// Storing perceptual sRGB directly improves shadow interpolation accuracy and eliminates
    /// per-pixel linear->sRGB conversion on both CPU and GPU.
    pub fn stage2(&self, dn: [f32; 3]) -> [f32; 3] {
        let d = [
            self.d_lo[0] + dn[0] * (self.d_hi[0] - self.d_lo[0]),
            self.d_lo[1] + dn[1] * (self.d_hi[1] - self.d_lo[1]),
            self.d_lo[2] + dn[2] * (self.d_hi[2] - self.d_lo[2]),
        ];
        let lin = self.finish_rgb(d);
        [
            crate::color::linear_to_srgb(lin[0]),
            crate::color::linear_to_srgb(lin[1]),
            crate::color::linear_to_srgb(lin[2]),
        ]
    }

    /// Full colour rendering of a density triplet including saturation, flare and gamut mapping.
    pub fn finish_rgb(&self, d: [f32; 3]) -> [f32; 3] {
        let mut rgb = self.finish_rgb_raw(d);
        if self.kind != StockKind::BlackWhite {
            let y = luma(rgb);
            let s = self.saturation;
            rgb = [y + (rgb[0] - y) * s, y + (rgb[1] - y) * s, y + (rgb[2] - y) * s];
            if let Some(m) = &self.matrix {
                rgb = mat_vec(m, rgb);
            }
        }
        let f = self.flare;
        rgb = [(rgb[0] + f) / (1.0 + f), (rgb[1] + f) / (1.0 + f), (rgb[2] + f) / (1.0 + f)];
        gamut_soft_clip(rgb)
    }

    /// Finish stage without saturation / flare (used for neutral balancing).
    fn finish_rgb_raw(&self, d: [f32; 3]) -> [f32; 3] {
        match &self.finish {
            Finish::Scan { q, s_mid, gamma, curve } => {
                let t = self.dyes.as_ref().unwrap().transmittance(d, self.a_max);
                let mut out = [0.0f32; 3];
                for c in 0..3 {
                    let s = -log10c(dot(&t, &q[c]));
                    let p = (s - s_mid[c]) / gamma[c] + self.trim.exposure + self.trim.balance[c];
                    out[c] = 10f32.powf(-curve.eval(p * LOG10_2, -1.0));
                }
                out
            }
            Finish::Print { q, lp_mid, offsets, curve, dyes, observer, white } => {
                let t = self.dyes.as_ref().unwrap().transmittance(d, self.a_max);
                let mut dp = [0.0f32; 3];
                for c in 0..3 {
                    let lp = log10c(dot(&t, &q[c]));
                    let xp = lp - lp_mid[c] + offsets[c]
                        - (self.trim.exposure + self.trim.balance[c]) * LOG10_2;
                    dp[c] = curve.eval(xp, 1.0);
                }
                let refl = dyes.transmittance(dp, [0.0; 3]);
                let rgb = observer.rgb_of(&refl);
                [rgb[0] / white[0], rgb[1] / white[1], rgb[2] / white[2]]
            }
            Finish::View { observer, white } => {
                let t = self.dyes.as_ref().unwrap().transmittance(d, self.a_max);
                let rgb = observer.rgb_of(&t);
                [rgb[0] / white[0], rgb[1] / white[1], rgb[2] / white[2]]
            }
            Finish::Bw { d_mid, gamma, curve, tone } => {
                let dm = (d[0] + d[1] + d[2]) / 3.0;
                let p = (dm - d_mid) / gamma + self.trim.exposure;
                let y = 10f32.powf(-curve.eval(p * LOG10_2, -1.0));
                [y * tone[0], y * tone[1], y * tone[2]]
            }
        }
    }

    /// Convenience: full scene-linear -> display-linear rendering (no grain), for tests & tooling.
    pub fn render_scene(&self, cam: [f32; 3]) -> [f32; 3] {
        self.finish_rgb(self.negative_densities_lin(cam))
    }
}

// ---------------------------------------------------------------------- helpers

#[inline]
pub fn encode_log(lin: f32) -> f32 {
    ((lin.max(1e-12) / MID_GREY).log2() - LOG_MIN) / (LOG_MAX - LOG_MIN)
}

#[inline]
pub fn decode_log(t: f32) -> f32 {
    MID_GREY * 2f32.powf(LOG_MIN + t * (LOG_MAX - LOG_MIN))
}

#[inline]
fn luma(rgb: [f32; 3]) -> f32 {
    LUMA[0] * rgb[0] + LUMA[1] * rgb[1] + LUMA[2] * rgb[2]
}

fn mul3(a: &Mat3, b: &Mat3) -> Mat3 {
    super::spectral::mat_mul(a, b)
}

/// Normalise channel responses (sensitivity × light) to unit integral.
fn normalise3(s: [Spectrum; 3], light: &Spectrum) -> [Spectrum; 3] {
    let mut out = s;
    for ch in out.iter_mut() {
        for (v, l) in ch.iter_mut().zip(light.iter()) {
            *v = (*v * l).max(0.0);
        }
        let sum: f32 = ch.iter().sum::<f32>().max(1e-9);
        for v in ch.iter_mut() {
            *v /= sum;
        }
    }
    out
}

/// Hue-preserving soft gamut mapping into `[0, 1]`: out-of-gamut negatives are desaturated toward
/// luminance, and super-whites are compressed with a smooth shoulder instead of hard clipping.
pub fn gamut_soft_clip(rgb: [f32; 3]) -> [f32; 3] {
    let y = luma(rgb).max(0.0);
    let mut c = rgb;
    let min = c[0].min(c[1]).min(c[2]);
    if min < 0.0 {
        let k = if y > 1e-6 { y / (y - min) } else { 0.0 };
        c = [y + (c[0] - y) * k, y + (c[1] - y) * k, y + (c[2] - y) * k];
    }
    for v in c.iter_mut() {
        if *v > 0.9 {
            let e = (*v - 0.9) / 0.1;
            *v = 0.9 + 0.1 * (e / (1.0 + e));
        }
        *v = v.clamp(0.0, 1.0);
    }
    c
}

/// Damped Newton solve for 3 offsets so that `f(o)` hits `target` (in log space).
fn solve3<F: Fn([f32; 3]) -> [f32; 3]>(f: F, target: [f32; 3]) -> [f32; 3] {
    let mut o = [0.0f32; 3];
    let ln = |v: [f32; 3]| [v[0].max(1e-6).ln(), v[1].max(1e-6).ln(), v[2].max(1e-6).ln()];
    let tl = ln(target);
    for _ in 0..40 {
        let y = ln(f(o));
        let r = [y[0] - tl[0], y[1] - tl[1], y[2] - tl[2]];
        if r.iter().all(|v| v.abs() < 1e-5) {
            break;
        }
        let h = 0.005;
        let mut j = [[0.0f32; 3]; 3];
        for k in 0..3 {
            let mut ok = o;
            ok[k] += h;
            let yk = ln(f(ok));
            for i in 0..3 {
                j[i][k] = (yk[i] - y[i]) / h;
            }
        }
        let step = mat_vec(&mat_inv(&j), r);
        for (ok, &sk) in o.iter_mut().zip(step.iter()) {
            *ok -= if sk.is_finite() { sk.clamp(-0.3, 0.3) } else { 0.0 };
        }
    }
    o
}
