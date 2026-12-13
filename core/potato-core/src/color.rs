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

/// Soft filmic highlight compression for linear HDR values (`>= 0`).
///
/// Below `knee` (`0.72`), response is strictly 1:1 linear so normal midtones are untouched.
/// Above `knee`, values smoothly roll off toward `1.0` (`x -> 1.0` as `x -> inf`), preserving
/// Ultra HDR sky/highlight gradation when lifting or lowering exposure without harsh digital clipping.
#[inline]
pub fn hdr_rolloff(x: f32) -> f32 {
    const KNEE: f32 = 0.72;
    const HEADROOM: f32 = 1.0 - KNEE; // 0.28
    if x <= 0.0 {
        0.0
    } else if x <= KNEE {
        x
    } else {
        let excess = (x - KNEE) / HEADROOM;
        KNEE + HEADROOM * (excess / (1.0 + excess))
    }
}

#[inline]
pub fn hdr_rolloff_rgb(rgb: [f32; 3]) -> [f32; 3] {
    [hdr_rolloff(rgb[0]), hdr_rolloff(rgb[1]), hdr_rolloff(rgb[2])]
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
