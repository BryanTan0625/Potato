//! Fast, accurate color space conversions and HDR highlight roll-off.
//!
//! Uses precomputed lookup tables for sRGB8 -> linear and linear -> sRGB8
//! so 50MP-200MP renders avoid per-pixel `powf` calls while remaining exact.

use std::sync::OnceLock;

/// Fixed-point scale for `u16` linear HDR buffers: `8192 == 1.0`, max `65535 ~= 8.0` (+3 EV headroom).
pub const LINEAR_FP_ONE: f32 = 8192.0;
pub const LINEAR_FP_INV: f32 = 1.0 / LINEAR_FP_ONE;

#[inline]
pub fn srgb_to_linear(c: f32) -> f32 {
    let c = c.clamp(0.0, 1.0);
    if c <= 0.04045 {
        c / 12.92
    } else {
        ((c + 0.055) / 1.055).powf(2.4)
    }
}

#[inline]
pub fn linear_to_srgb(l: f32) -> f32 {
    let l = l.clamp(0.0, 1.0);
    if l <= 0.0031308 {
        l * 12.92
    } else {
        1.055 * l.powf(1.0 / 2.4) - 0.055
    }
}

// ------------------------------------------------------------------ phone de-processing
//
// Film must be exposed to *scene* light. Phone JPEGs are display-referred: the ISP has already
// applied a highlight shoulder (scene highlights squeezed into the last ~half of the code range) and
// a saturation boost. We undo both so the film's own curves and dyes do the rendering.

/// Display-linear value above which the phone's highlight shoulder is inverted.
pub const DEPROC_KNEE: f32 = 0.55;
/// Scene-linear value a clipped phone white (1.0) is expanded to (~ +4.5 stops over grey).
pub const DEPROC_WHITE: f32 = 4.0;
/// Saturation multiplier that removes the typical ISP colour boost.
pub const DEPROC_SAT: f32 = 0.88;

/// Inverse of a generic phone display tone curve: identity below the knee, rational expansion
/// above it with C1 continuity, mapping display 1.0 -> `DEPROC_WHITE`.
#[inline]
pub fn inverse_display_tone(y: f32) -> f32 {
    let y = y.max(0.0);
    if y <= DEPROC_KNEE {
        return y;
    }
    let k = DEPROC_KNEE;
    let c = 1.0 - (1.0 - k) / (DEPROC_WHITE - k);
    let u = ((y - k) / (1.0 - k)).min(1.0);
    k + (1.0 - k) * u / (1.0 - c * u)
}

/// Remove the ISP saturation boost (in linear light, around Rec.709 luminance).
#[inline]
pub fn desaturate_isp(rgb: [f32; 3]) -> [f32; 3] {
    let y = 0.2126 * rgb[0] + 0.7152 * rgb[1] + 0.0722 * rgb[2];
    [
        (y + (rgb[0] - y) * DEPROC_SAT).max(0.0),
        (y + (rgb[1] - y) * DEPROC_SAT).max(0.0),
        (y + (rgb[2] - y) * DEPROC_SAT).max(0.0),
    ]
}

/// Display-linear (or Ultra HDR linear) -> scene-linear camera RGB.
/// Ultra HDR negatives already carry real highlight headroom, so only the saturation is undone.
#[inline]
pub fn deprocess_rgb(lin: [f32; 3], ultra_hdr: bool) -> [f32; 3] {
    if ultra_hdr {
        desaturate_isp(lin)
    } else {
        desaturate_isp([
            inverse_display_tone(lin[0]),
            inverse_display_tone(lin[1]),
            inverse_display_tone(lin[2]),
        ])
    }
}

/// sRGB8 code value -> inverse-tone scene-linear value (before ISP desaturation).
pub fn srgb8_to_scene_lut() -> &'static [f32; 256] {
    static LUT: OnceLock<[f32; 256]> = OnceLock::new();
    LUT.get_or_init(|| {
        let mut table = [0.0f32; 256];
        for (i, slot) in table.iter_mut().enumerate() {
            *slot = inverse_display_tone(srgb_to_linear(i as f32 / 255.0));
        }
        table
    })
}

// ------------------------------------------------------------------ fast log2

const LOG2_TABLE_BITS: u32 = 10;

fn log2_mantissa_table() -> &'static [f32; 1025] {
    static T: OnceLock<[f32; 1025]> = OnceLock::new();
    T.get_or_init(|| {
        let mut t = [0.0f32; 1025];
        for (i, v) in t.iter_mut().enumerate() {
            *v = (1.0 + i as f64 / 1024.0).log2() as f32;
        }
        t
    })
}

/// `log2(x)` for positive normal floats, max abs error ~2e-7 (table + linear interpolation).
#[inline]
pub fn fast_log2(x: f32) -> f32 {
    let x = x.max(1e-30);
    let bits = x.to_bits();
    let e = ((bits >> 23) & 0xff) as i32 - 127;
    let mant = bits & 0x007f_ffff;
    let idx = (mant >> (23 - LOG2_TABLE_BITS)) as usize;
    let frac = (mant & ((1 << (23 - LOG2_TABLE_BITS)) - 1)) as f32 * (1.0 / (1 << (23 - LOG2_TABLE_BITS)) as f32);
    let t = log2_mantissa_table();
    e as f32 + t[idx] + (t[idx + 1] - t[idx]) * frac
}

pub fn srgb8_to_linear_lut() -> &'static [f32; 256] {
    static LUT: OnceLock<[f32; 256]> = OnceLock::new();
    LUT.get_or_init(|| {
        let mut table = [0.0f32; 256];
        for (i, slot) in table.iter_mut().enumerate() {
            *slot = srgb_to_linear(i as f32 / 255.0);
        }
        table
    })
}

pub fn srgb8_to_fp_lut() -> &'static [u16; 256] {
    static LUT: OnceLock<[u16; 256]> = OnceLock::new();
    LUT.get_or_init(|| {
        let f = srgb8_to_linear_lut();
        let mut table = [0u16; 256];
        for i in 0..256 {
            table[i] = (f[i] * LINEAR_FP_ONE + 0.5) as u16;
        }
        table
    })
}

const OUT_LUT_SIZE: usize = 8192;

pub fn linear_to_srgb8_lut() -> &'static [u8; OUT_LUT_SIZE + 1] {
    static LUT: OnceLock<[u8; OUT_LUT_SIZE + 1]> = OnceLock::new();
    LUT.get_or_init(|| {
        let mut table = [0u8; OUT_LUT_SIZE + 1];
        for (i, slot) in table.iter_mut().enumerate() {
            let l = i as f32 / OUT_LUT_SIZE as f32;
            *slot = (linear_to_srgb(l) * 255.0 + 0.5).clamp(0.0, 255.0) as u8;
        }
        table
    })
}

#[inline]
pub fn linear_to_srgb8_fast(l: f32) -> u8 {
    let lut = linear_to_srgb8_lut();
    let idx = (l.clamp(0.0, 1.0) * OUT_LUT_SIZE as f32 + 0.5) as usize;
    lut[idx.min(OUT_LUT_SIZE)]
}

/// Convert linear RGB `[0..1]` to `(hue_turns [0..1), saturation [0..1], value)`.
#[inline]
pub fn rgb_to_hsv(rgb: [f32; 3]) -> (f32, f32, f32) {
    let (r, g, b) = (rgb[0], rgb[1], rgb[2]);
    let max = r.max(g).max(b);
    let min = r.min(g).min(b);
    let d = max - min;
    let s = if max <= 1e-6 { 0.0 } else { d / max };
    if d <= 1e-6 {
        return (0.0, 0.0, max);
    }
    let mut h = if (max - r).abs() < 1e-6 {
        (g - b) / d + if g < b { 6.0 } else { 0.0 }
    } else if (max - g).abs() < 1e-6 {
        (b - r) / d + 2.0
    } else {
        (r - g) / d + 4.0
    };
    h /= 6.0;
    (h.rem_euclid(1.0), s, max)
}

#[inline]
pub fn hsv_to_rgb(h: f32, s: f32, v: f32) -> [f32; 3] {
    if s <= 1e-6 {
        return [v, v, v];
    }
    let h = h.rem_euclid(1.0) * 6.0;
    let i = h.floor() as i32;
    let f = h - i as f32;
    let p = v * (1.0 - s);
    let q = v * (1.0 - s * f);
    let t = v * (1.0 - s * (1.0 - f));
    match i.rem_euclid(6) {
        0 => [v, t, p],
        1 => [q, v, p],
        2 => [p, v, t],
        3 => [p, q, v],
        4 => [t, p, v],
        _ => [v, p, q],
    }
}
