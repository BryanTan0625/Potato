//! Vintage CCD & Quartz-Date photographic date/time imprint renderer.
//!
//! Renders resolution-independent date/time stamps post-LUT in display space (right before JPEG
//! encoding or preview copy) inside a tight bottom-right Region of Interest (ROI). Because only the
//! bottom-right bounding box is touched, 50–200 MP images incur zero extra full-frame allocations
//! and only a few milliseconds of overhead.
//!
//! Two authentic historical presets are supported:
//! - **Quartz 7-Segment** (`quartz`): classic 1980s–2000s quartz data-back beveled 7-segment LED
//!   digits with slight italic slant, hot luminous core, dual-scale optical halation glow, adaptive
//!   bright-sky contrast, and subtle film micro-grain.
//! - **CCD Pixel** (`ccd_pixel`): early-2000s consumer CCD digicam firmware `5×7` pixel-block font
//!   with crisp stepped strokes, subtle dark legibility backing, gentle edge warmth, and micro-grain.

use crate::color::{linear_to_srgb, srgb8_to_linear_lut, srgb_to_linear};
use crate::pipeline::signed_noise;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DateStampStyle {
    Quartz,
    CcdPixel,
}

impl DateStampStyle {
    pub fn from_id(raw: &str) -> Self {
        match raw.trim().to_ascii_lowercase().as_str() {
            "ccd_pixel" | "pixel" | "ccd" | "dot_matrix" => Self::CcdPixel,
            _ => Self::Quartz,
        }
    }

    pub fn as_id(self) -> &'static str {
        match self {
            Self::Quartz => "quartz",
            Self::CcdPixel => "ccd_pixel",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DateStampColor {
    Amber,
    Yellow,
    White,
}

impl DateStampColor {
    pub fn from_id(raw: &str) -> Self {
        match raw.trim().to_ascii_lowercase().as_str() {
            "yellow" | "vintage_yellow" => Self::Yellow,
            "white" | "classic_white" => Self::White,
            _ => Self::Amber,
        }
    }

    pub fn as_id(self) -> &'static str {
        match self {
            Self::Amber => "amber",
            Self::Yellow => "yellow",
            Self::White => "white",
        }
    }

    /// Returns `(core_lin, body_lin, glow_lin, bright_backing_strength)` in linear light.
    fn linear_palette(self) -> ([f32; 3], [f32; 3], [f32; 3], f32) {
        let to_lin = |r: f32, g: f32, b: f32| {
            [
                srgb_to_linear(r / 255.0),
                srgb_to_linear(g / 255.0),
                srgb_to_linear(b / 255.0),
            ]
        };
        match self {
            Self::Amber => (
                to_lin(255.0, 214.0, 108.0), // hot amber-gold LED core
                to_lin(255.0, 118.0, 12.0),  // deep saturated vintage amber-orange body
                to_lin(255.0, 62.0, 2.0),    // warm orange-red optical halation bleed
                0.48,
            ),
            Self::Yellow => (
                to_lin(255.0, 240.0, 148.0), // hot golden-yellow core
                to_lin(255.0, 196.0, 18.0),  // rich vintage digicam golden-yellow
                to_lin(255.0, 134.0, 4.0),   // warm amber-yellow bloom
                0.56,
            ),
            Self::White => (
                to_lin(255.0, 255.0, 255.0), // crisp LCD white core
                to_lin(246.0, 244.0, 238.0), // warm-neutral camera white
                to_lin(222.0, 218.0, 208.0), // subtle neutral glow
                0.68,
            ),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DateStampSpec {
    pub text: String,
    pub style: DateStampStyle,
    pub color: DateStampColor,
}

impl DateStampSpec {
    /// Parses optional raw stamp inputs from FFI/CLI. Returns `None` when text is absent or empty.
    pub fn from_raw(text: Option<&str>, style: &str, color: &str) -> Option<Self> {
        let raw = text?.trim();
        if raw.is_empty() {
            return None;
        }
        let sanitized: String = raw
            .chars()
            .filter(|c| matches!(c, '0'..='9' | '/' | ':' | '.' | '-' | '\'' | ' '))
            .take(32)
            .collect();
        if sanitized.trim().is_empty() {
            return None;
        }
        Some(Self {
            text: sanitized,
            style: DateStampStyle::from_id(style),
            color: DateStampColor::from_id(color),
        })
    }
}

/// Burns the vintage date/time stamp into an interleaved 8-bit `RGB` buffer (`width * height * 3`).
pub fn apply_date_stamp_rgb(
    buf: &mut [u8],
    width: usize,
    height: usize,
    spec: &DateStampSpec,
    seed: u32,
) {
    apply_date_stamp_interleaved(buf, width, height, 3, spec, seed);
}

/// Burns the vintage date/time stamp into an interleaved 8-bit `RGBA` buffer (`width * height * 4`).
pub fn apply_date_stamp_rgba(
    buf: &mut [u8],
    width: usize,
    height: usize,
    spec: &DateStampSpec,
    seed: u32,
) {
    apply_date_stamp_interleaved(buf, width, height, 4, spec, seed);
}

fn apply_date_stamp_interleaved(
    buf: &mut [u8],
    width: usize,
    height: usize,
    stride: usize,
    spec: &DateStampSpec,
    seed: u32,
) {
    if width < 32 || height < 32 || stride < 3 {
        return;
    }
    let expected = width.saturating_mul(height).saturating_mul(stride);
    if buf.len() < expected {
        return;
    }

    match spec.style {
        DateStampStyle::Quartz => render_quartz(buf, width, height, stride, spec, seed),
        DateStampStyle::CcdPixel => render_ccd_pixel(buf, width, height, stride, spec, seed),
    }
}

// ============================================================================
// Style 1: Quartz 7-Segment LED Glow
// ============================================================================

const QUARTZ_DIGIT_W: f32 = 0.54;
const QUARTZ_SLANT: f32 = 0.11;

fn quartz_advance(ch: char) -> f32 {
    match ch {
        '1' => 0.44,
        '0'..='9' => 0.68,
        '/' => 0.46,
        ':' => 0.30,
        '.' => 0.26,
        '-' => 0.52,
        '\'' => 0.26,
        ' ' => 0.28,
        _ => 0.0,
    }
}

fn quartz_visual_width(ch: char) -> f32 {
    match ch {
        '1' => 0.28,
        '0'..='9' => QUARTZ_DIGIT_W,
        '/' => 0.34,
        ':' => 0.18,
        '.' => 0.16,
        '-' => 0.40,
        '\'' => 0.16,
        ' ' => 0.0,
        _ => 0.0,
    }
}

/// 7-segment bitmask (`a=0, b=1, c=2, d=3, e=4, f=5, g=6`).
#[inline]
fn seven_seg_mask(digit: char) -> u8 {
    match digit {
        '0' => 0b011_1111, // a b c d e f
        '1' => 0b000_0110, // b c
        '2' => 0b101_1011, // a b d e g
        '3' => 0b100_1111, // a b c d g
        '4' => 0b110_0110, // b c f g
        '5' => 0b110_1101, // a c d f g
        '6' => 0b111_1101, // a c d e f g
        '7' => 0b000_0111, // a b c
        '8' => 0b111_1111, // a b c d e f g
        '9' => 0b110_1111, // a b c d f g
        '-' => 0b100_0000, // g
        _ => 0,
    }
}

/// Signed distance to a 45-degree beveled horizontal LED bar centered at `(cx, cy)`.
#[inline]
fn sd_hseg(px: f32, py: f32, cx: f32, cy: f32, half_len: f32, half_thick: f32) -> f32 {
    let dx = (px - cx).abs();
    let dy = (py - cy).abs();
    let flat = dy - half_thick;
    let bevel = (dx + dy - half_len) * 0.707_106_77;
    flat.max(bevel) - 0.008
}

/// Signed distance to a 45-degree beveled vertical LED bar centered at `(cx, cy)`.
#[inline]
fn sd_vseg(px: f32, py: f32, cx: f32, cy: f32, half_len: f32, half_thick: f32) -> f32 {
    let dx = (px - cx).abs();
    let dy = (py - cy).abs();
    let flat = dx - half_thick;
    let bevel = (dx + dy - half_len) * 0.707_106_77;
    flat.max(bevel) - 0.008
}

/// Signed distance to a capsule segment from `(ax, ay)` to `(bx, by)` with radius `r`.
#[inline]
fn sd_capsule(px: f32, py: f32, ax: f32, ay: f32, bx: f32, by: f32, r: f32) -> f32 {
    let pax = px - ax;
    let pay = py - ay;
    let bax = bx - ax;
    let bay = by - ay;
    let h = ((pax * bax + pay * bay) / (bax * bax + bay * bay).max(1e-6)).clamp(0.0, 1.0);
    let dx = pax - bax * h;
    let dy = pay - bay * h;
    (dx * dx + dy * dy).sqrt() - r
}

/// Signed distance to a single quartz glyph in normalized coordinates (`y in [0, 1]`).
#[inline]
fn quartz_glyph_sdf(ch: char, ux: f32, uy: f32) -> f32 {
    // Apply classic subtle forward italic slant (top shifts right, bottom shifts left).
    let px = ux + (uy - 0.5) * QUARTZ_SLANT;
    let py = uy;

    match ch {
        '0'..='9' | '-' => {
            let mask = seven_seg_mask(ch);
            let ht = 0.056;
            let gap = 0.022;
            let w = QUARTZ_DIGIT_W;
            // Center '1' horizontally inside its compact advance so pairs like "12" / "21" stay balanced
            let px_adj = if ch == '1' { px + (w - 0.28) } else { px };
            let mx = w * 0.5;
            let my = 0.5;
            let h_half_len = (w * 0.5 - ht - gap).max(0.06);
            let v_half_len = (0.25 - ht * 0.5 - gap).max(0.06);
            let top_v_cy = (ht + my) * 0.5;
            let bot_v_cy = (my + (1.0 - ht)) * 0.5;

            let mut d = 10.0f32;
            if (mask & (1 << 0)) != 0 {
                d = d.min(sd_hseg(px_adj, py, mx, ht, h_half_len, ht));
            }
            if (mask & (1 << 1)) != 0 {
                d = d.min(sd_vseg(px_adj, py, w - ht, top_v_cy, v_half_len, ht));
            }
            if (mask & (1 << 2)) != 0 {
                d = d.min(sd_vseg(px_adj, py, w - ht, bot_v_cy, v_half_len, ht));
            }
            if (mask & (1 << 3)) != 0 {
                d = d.min(sd_hseg(px_adj, py, mx, 1.0 - ht, h_half_len, ht));
            }
            if (mask & (1 << 4)) != 0 {
                d = d.min(sd_vseg(px_adj, py, ht, bot_v_cy, v_half_len, ht));
            }
            if (mask & (1 << 5)) != 0 {
                d = d.min(sd_vseg(px_adj, py, ht, top_v_cy, v_half_len, ht));
            }
            if (mask & (1 << 6)) != 0 {
                d = d.min(sd_hseg(px_adj, py, mx, my, h_half_len, ht));
            }
            d
        }
        '/' => sd_capsule(px, py, 0.05, 0.90, 0.29, 0.10, 0.048),
        ':' => {
            let d1 = ((px - 0.09).powi(2) + (py - 0.31).powi(2)).sqrt() - 0.060;
            let d2 = ((px - 0.09).powi(2) + (py - 0.69).powi(2)).sqrt() - 0.060;
            d1.min(d2)
        }
        '.' => ((px - 0.08).powi(2) + (py - 0.89).powi(2)).sqrt() - 0.060,
        '\'' => sd_capsule(px, py, 0.08, 0.09, 0.05, 0.30, 0.046),
        _ => 10.0,
    }
}

fn render_quartz(
    buf: &mut [u8],
    width: usize,
    height: usize,
    stride: usize,
    spec: &DateStampSpec,
    seed: u32,
) {
    let chars: Vec<char> = spec.text.chars().collect();
    if chars.is_empty() {
        return;
    }

    // Compute normalized horizontal positions & total ink width
    let mut glyph_x = Vec::with_capacity(chars.len());
    let mut cursor = 0.0f32;
    let mut ink_end = 0.0f32;
    for &ch in &chars {
        glyph_x.push(cursor);
        let vw = quartz_visual_width(ch);
        if vw > 0.0 {
            ink_end = cursor + vw;
        }
        cursor += quartz_advance(ch);
    }
    let total_units = ink_end.max(cursor).max(0.5);

    let short_edge = width.min(height) as f32;
    let margin_x = (short_edge * 0.044).max(8.0);
    let margin_y = (short_edge * 0.042).max(8.0);
    let max_stamp_w = (width as f32 - margin_x * 2.0).max(16.0).min(width as f32 * 0.46);
    let mut digit_h = (short_edge * 0.0275).clamp(11.0, short_edge * 0.055);
    if digit_h * total_units > max_stamp_w {
        digit_h = (max_stamp_w / total_units).max(8.0);
    }

    let stamp_w = total_units * digit_h;
    let origin_x = (width as f32 - margin_x - stamp_w).max(4.0);
    let origin_y = (height as f32 - margin_y - digit_h).max(4.0);

    // Tight ROI padded enough for outer optical LED bloom
    let sigma_inner = (digit_h * 0.13).clamp(0.9, 14.0);
    let sigma_outer = (digit_h * 0.36).clamp(1.8, 34.0);
    let pad = (sigma_outer * 2.6).ceil().max(4.0) as isize;

    let roi_x0 = ((origin_x - digit_h * QUARTZ_SLANT).floor() as isize - pad).clamp(0, width as isize) as usize;
    let roi_y0 = (origin_y.floor() as isize - pad).clamp(0, height as isize) as usize;
    let roi_x1 = ((origin_x + stamp_w + digit_h * QUARTZ_SLANT).ceil() as isize + pad).clamp(0, width as isize) as usize;
    let roi_y1 = ((origin_y + digit_h).ceil() as isize + pad).clamp(0, height as isize) as usize;
    if roi_x1 <= roi_x0 || roi_y1 <= roi_y0 {
        return;
    }

    let rw = roi_x1 - roi_x0;
    let rh = roi_y1 - roi_y0;
    let mut body_mask = vec![0.0f32; rw * rh];
    let mut core_mask = vec![0.0f32; rw * rh];

    let inv_h = 1.0 / digit_h;
    // Soft optical edge width (~0.85 px minimum for crisp AA, wider fraction on tiny thumbs)
    let aa = (0.90 * inv_h).clamp(0.014, 0.09);

    for (gi, &ch) in chars.iter().enumerate() {
        if ch == ' ' {
            continue;
        }
        let gx_px = origin_x + glyph_x[gi] * digit_h;
        let vw_px = (quartz_visual_width(ch) + QUARTZ_SLANT * 1.4) * digit_h;
        let bx0 = ((gx_px - digit_h * 0.16).floor() as isize)
            .clamp(roi_x0 as isize, roi_x1 as isize) as usize;
        let bx1 = ((gx_px + vw_px + digit_h * 0.16).ceil() as isize)
            .clamp(roi_x0 as isize, roi_x1 as isize) as usize;
        let by0 = ((origin_y - digit_h * 0.12).floor() as isize)
            .clamp(roi_y0 as isize, roi_y1 as isize) as usize;
        let by1 = ((origin_y + digit_h * 1.12).ceil() as isize)
            .clamp(roi_y0 as isize, roi_y1 as isize) as usize;

        for py in by0..by1 {
            let uy = (py as f32 + 0.5 - origin_y) * inv_h;
            let row_off = (py - roi_y0) * rw;
            for px in bx0..bx1 {
                let ux = (px as f32 + 0.5 - gx_px) * inv_h;
                let d = quartz_glyph_sdf(ch, ux, uy);
                if d < aa {
                    let b = smoothstep(aa, -aa, d);
                    let c = smoothstep(aa, -aa, d + 0.022);
                    let idx = row_off + (px - roi_x0);
                    if b > body_mask[idx] {
                        body_mask[idx] = b;
                    }
                    if c > core_mask[idx] {
                        core_mask[idx] = c;
                    }
                }
            }
        }
    }

    let inner_glow = separable_blur_f32(&body_mask, rw, rh, &gaussian_kernel(sigma_inner));
    let outer_glow = separable_blur_f32(&body_mask, rw, rh, &gaussian_kernel(sigma_outer));

    let (core_lin, body_lin, glow_lin, bright_backing) = spec.color.linear_palette();
    let srgb_lut = srgb8_to_linear_lut();
    let grain_scale = 2400.0 / width.max(height).max(1) as f32;
    let stamp_seed = seed ^ 0xA341_316C;

    for ly in 0..rh {
        let y = roi_y0 + ly;
        let row_off = ly * rw;
        let gy = y as f32 * grain_scale;
        for lx in 0..rw {
            let idx = row_off + lx;
            let b = body_mask[idx];
            let ig = inner_glow[idx];
            let og = outer_glow[idx];
            if b <= 1e-4 && ig <= 1e-4 && og <= 1e-4 {
                continue;
            }
            let c = core_mask[idx];
            let x = roi_x0 + lx;
            let pi = (y * width + x) * stride;

            let bg = [
                srgb_lut[buf[pi] as usize],
                srgb_lut[buf[pi + 1] as usize],
                srgb_lut[buf[pi + 2] as usize],
            ];
            let bg_luma = 0.2126 * bg[0] + 0.7152 * bg[1] + 0.0722 * bg[2];

            // Adaptive contrast backing over bright highlights so amber/yellow/white stay legible on white skies
            let bright_t = smoothstep(0.24, 0.78, bg_luma);
            let backing = (ig * 0.95 + og * 0.40).min(1.0) * bright_t * bright_backing;
            let bg_att = 1.0 - backing;

            // Subtle deterministic micro-grain so the stamp integrates physically into the film photo
            let n = signed_noise(x as f32 * grain_scale, gy, stamp_seed);
            let grain_mod = 1.0 + n * 0.032;

            // Over dark areas: hot core + rich LED bloom; over white sky: deeper saturated body ink
            let core_weight = c * (0.62 * (1.0 - 0.58 * bright_t));
            let halo = (ig * 0.66 + og * 0.44).min(1.20) * (1.0 - 0.45 * bright_t);
            let body_cov = (b * 0.96).clamp(0.0, 1.0);

            let mut out_rgb = [0u8; 3];
            for ch_i in 0..3 {
                let base = bg[ch_i] * bg_att;
                let led_ink = body_lin[ch_i] * (1.0 - core_weight * 0.65) + core_lin[ch_i] * core_weight;
                let inked = base * (1.0 - body_cov * 0.92) + led_ink * body_cov * (1.08 - 0.14 * bright_t);
                let bloom = glow_lin[ch_i] * halo * 0.78 + body_lin[ch_i] * (ig * 0.24 * (1.0 - 0.5 * bright_t));
                let combined = (inked + bloom * (1.0 - inked * 0.40)) * grain_mod;
                let tone = soft_clip_led(combined);
                out_rgb[ch_i] = (linear_to_srgb(tone) * 255.0 + 0.5).clamp(0.0, 255.0) as u8;
            }
            buf[pi] = out_rgb[0];
            buf[pi + 1] = out_rgb[1];
            buf[pi + 2] = out_rgb[2];
        }
    }
}

// ============================================================================
// Style 2: 2000s CCD Pixel (5x7 Firmware Dot-Matrix Bitmap Font)
// ============================================================================

/// Classic early-2000s Sony Cyber-shot / Canon PowerShot / Fujifilm FinePix `5×7` pixel bitmap glyphs.
/// Each row stores 5 bits (bit 4 = leftmost column, bit 0 = rightmost column).
fn ccd_glyph_bitmap(ch: char) -> (&'static [u8; 7], usize) {
    const D0: [u8; 7] = [0b01110, 0b10001, 0b10001, 0b10001, 0b10001, 0b10001, 0b01110];
    const D1: [u8; 7] = [0b00100, 0b01100, 0b00100, 0b00100, 0b00100, 0b00100, 0b01110];
    const D2: [u8; 7] = [0b01110, 0b10001, 0b00001, 0b00110, 0b01000, 0b10000, 0b11111];
    const D3: [u8; 7] = [0b01110, 0b10001, 0b00001, 0b00110, 0b00001, 0b10001, 0b01110];
    const D4: [u8; 7] = [0b00010, 0b00110, 0b01010, 0b10010, 0b11111, 0b00010, 0b00010];
    const D5: [u8; 7] = [0b11111, 0b10000, 0b11110, 0b00001, 0b00001, 0b10001, 0b01110];
    const D6: [u8; 7] = [0b00110, 0b01000, 0b10000, 0b11110, 0b10001, 0b10001, 0b01110];
    const D7: [u8; 7] = [0b11111, 0b00001, 0b00010, 0b00100, 0b01000, 0b01000, 0b01000];
    const D8: [u8; 7] = [0b01110, 0b10001, 0b10001, 0b01110, 0b10001, 0b10001, 0b01110];
    const D9: [u8; 7] = [0b01110, 0b10001, 0b10001, 0b01111, 0b00001, 0b00010, 0b01100];
    const SLASH: [u8; 7] = [0b00001, 0b00010, 0b00010, 0b00100, 0b01000, 0b01000, 0b10000];
    const COLON: [u8; 7] = [0b00000, 0b01100, 0b01100, 0b00000, 0b01100, 0b01100, 0b00000];
    const DOT: [u8; 7] = [0b00000, 0b00000, 0b00000, 0b00000, 0b00000, 0b01100, 0b01100];
    const DASH: [u8; 7] = [0b00000, 0b00000, 0b00000, 0b11111, 0b00000, 0b00000, 0b00000];
    const APOS: [u8; 7] = [0b01100, 0b01100, 0b01000, 0b00000, 0b00000, 0b00000, 0b00000];
    const BLANK: [u8; 7] = [0; 7];

    match ch {
        '0' => (&D0, 5),
        '1' => (&D1, 5),
        '2' => (&D2, 5),
        '3' => (&D3, 5),
        '4' => (&D4, 5),
        '5' => (&D5, 5),
        '6' => (&D6, 5),
        '7' => (&D7, 5),
        '8' => (&D8, 5),
        '9' => (&D9, 5),
        '/' => (&SLASH, 5),
        ':' => (&COLON, 2),
        '.' => (&DOT, 2),
        '-' => (&DASH, 5),
        '\'' => (&APOS, 2),
        _ => (&BLANK, 2),
    }
}

fn ccd_advance_cells(ch: char) -> f32 {
    match ch {
        '0'..='9' | '-' => 6.2,
        '/' => 5.6,
        ':' | '.' | '\'' => 3.4,
        ' ' => 2.6,
        _ => 0.0,
    }
}

fn render_ccd_pixel(
    buf: &mut [u8],
    width: usize,
    height: usize,
    stride: usize,
    spec: &DateStampSpec,
    seed: u32,
) {
    let chars: Vec<char> = spec.text.chars().collect();
    if chars.is_empty() {
        return;
    }

    let mut glyph_cell_x = Vec::with_capacity(chars.len());
    let mut cursor_cells = 0.0f32;
    let mut ink_end_cells = 0.0f32;
    for &ch in &chars {
        glyph_cell_x.push(cursor_cells);
        let (_, gw) = ccd_glyph_bitmap(ch);
        if ch != ' ' {
            ink_end_cells = cursor_cells + gw as f32;
        }
        cursor_cells += ccd_advance_cells(ch);
    }
    let total_cells = ink_end_cells.max(cursor_cells).max(5.0);

    let short_edge = width.min(height) as f32;
    let margin_x = (short_edge * 0.044).max(8.0);
    let margin_y = (short_edge * 0.042).max(8.0);
    let max_stamp_w = (width as f32 - margin_x * 2.0).max(16.0).min(width as f32 * 0.46);
    let mut digit_h = (short_edge * 0.0245).clamp(10.0, short_edge * 0.050);
    let mut cell_px = digit_h / 7.0;
    if cell_px * total_cells > max_stamp_w {
        cell_px = (max_stamp_w / total_cells).max(1.0);
        digit_h = cell_px * 7.0;
    }

    let stamp_w = total_cells * cell_px;
    let origin_x = (width as f32 - margin_x - stamp_w).max(4.0);
    let origin_y = (height as f32 - margin_y - digit_h).max(4.0);

    let shadow_dx = cell_px * 0.55;
    let shadow_dy = cell_px * 0.55;
    let sigma_shadow = (cell_px * 0.55).clamp(0.7, 6.0);
    let sigma_warm = (cell_px * 0.85).clamp(0.9, 9.0);
    let pad = (sigma_warm * 2.6 + shadow_dx.max(shadow_dy)).ceil().max(3.0) as isize;

    let roi_x0 = (origin_x.floor() as isize - pad).clamp(0, width as isize) as usize;
    let roi_y0 = (origin_y.floor() as isize - pad).clamp(0, height as isize) as usize;
    let roi_x1 = ((origin_x + stamp_w).ceil() as isize + pad).clamp(0, width as isize) as usize;
    let roi_y1 = ((origin_y + digit_h).ceil() as isize + pad).clamp(0, height as isize) as usize;
    if roi_x1 <= roi_x0 || roi_y1 <= roi_y0 {
        return;
    }

    let rw = roi_x1 - roi_x0;
    let rh = roi_y1 - roi_y0;
    let mut ink_mask = vec![0.0f32; rw * rh];
    let mut shadow_src = vec![0.0f32; rw * rh];

    // Rasterize crisp pixel-matrix blocks with subtle subpixel AA so edges stay clean at any MP
    let edge_aa = (0.35 / cell_px).clamp(0.04, 0.28);

    for (gi, &ch) in chars.iter().enumerate() {
        if ch == ' ' {
            continue;
        }
        let (rows, gw) = ccd_glyph_bitmap(ch);
        let gx_px = origin_x + glyph_cell_x[gi] * cell_px;

        for (ry, &bits) in rows.iter().enumerate() {
            if bits == 0 {
                continue;
            }
            for rx in 0..gw {
                let bit = (bits >> (4 - rx)) & 1;
                if bit == 0 {
                    continue;
                }
                let cx0 = gx_px + rx as f32 * cell_px;
                let cy0 = origin_y + ry as f32 * cell_px;
                stamp_pixel_block(&mut ink_mask, rw, rh, roi_x0, roi_y0, cx0, cy0, cell_px, edge_aa);
                stamp_pixel_block(
                    &mut shadow_src,
                    rw,
                    rh,
                    roi_x0,
                    roi_y0,
                    cx0 + shadow_dx,
                    cy0 + shadow_dy,
                    cell_px * 1.08,
                    edge_aa,
                );
            }
        }
    }

    let shadow_mask = separable_blur_f32(&shadow_src, rw, rh, &gaussian_kernel(sigma_shadow));
    let warm_halo = separable_blur_f32(&ink_mask, rw, rh, &gaussian_kernel(sigma_warm));

    let (core_lin, body_lin, glow_lin, _) = spec.color.linear_palette();
    // CCD firmware digits sit cleanly between bright core and saturated body
    let ink_lin = [
        body_lin[0] * 0.72 + core_lin[0] * 0.28,
        body_lin[1] * 0.72 + core_lin[1] * 0.28,
        body_lin[2] * 0.72 + core_lin[2] * 0.28,
    ];

    let srgb_lut = srgb8_to_linear_lut();
    let grain_scale = 2400.0 / width.max(height).max(1) as f32;
    let stamp_seed = seed ^ 0x517C_C1B7;

    for ly in 0..rh {
        let y = roi_y0 + ly;
        let row_off = ly * rw;
        let gy = y as f32 * grain_scale;
        for lx in 0..rw {
            let idx = row_off + lx;
            let ink = ink_mask[idx];
            let sh = shadow_mask[idx];
            let halo = warm_halo[idx];
            if ink <= 1e-4 && sh <= 1e-4 && halo <= 1e-4 {
                continue;
            }
            let x = roi_x0 + lx;
            let pi = (y * width + x) * stride;

            let bg = [
                srgb_lut[buf[pi] as usize],
                srgb_lut[buf[pi + 1] as usize],
                srgb_lut[buf[pi + 2] as usize],
            ];
            let n = signed_noise(x as f32 * grain_scale, gy, stamp_seed);
            let grain_mod = 1.0 + n * 0.025;

            // Subtle dark contrast backing under offset shadow (stronger over bright white skies)
            let bg_luma = 0.2126 * bg[0] + 0.7152 * bg[1] + 0.0722 * bg[2];
            let bright_boost = 0.48 + 0.24 * smoothstep(0.30, 0.85, bg_luma);
            let shadow_att = 1.0 - (sh * (1.0 - ink * 0.85) * bright_boost).clamp(0.0, 0.68);
            let alpha = (ink * 0.96).clamp(0.0, 1.0);

            let mut out_rgb = [0u8; 3];
            for ch_i in 0..3 {
                let darkened = bg[ch_i] * shadow_att;
                let composited = darkened * (1.0 - alpha) + ink_lin[ch_i] * alpha;
                let edge_glow = glow_lin[ch_i] * halo * 0.16 * (1.0 - alpha * 0.65);
                let val = soft_clip_led((composited + edge_glow) * grain_mod);
                out_rgb[ch_i] = (linear_to_srgb(val) * 255.0 + 0.5).clamp(0.0, 255.0) as u8;
            }
            buf[pi] = out_rgb[0];
            buf[pi + 1] = out_rgb[1];
            buf[pi + 2] = out_rgb[2];
        }
    }
}

#[allow(clippy::too_many_arguments)]
fn stamp_pixel_block(
    mask: &mut [f32],
    rw: usize,
    rh: usize,
    roi_x0: usize,
    roi_y0: usize,
    bx0: f32,
    by0: f32,
    size: f32,
    edge_aa_cells: f32,
) {
    let bx1 = bx0 + size;
    let by1 = by0 + size;
    let aa_px = (edge_aa_cells * size).max(0.35);
    let ix0 = ((bx0 - aa_px).floor() as isize).clamp(roi_x0 as isize, (roi_x0 + rw) as isize) as usize;
    let ix1 = ((bx1 + aa_px).ceil() as isize).clamp(roi_x0 as isize, (roi_x0 + rw) as isize) as usize;
    let iy0 = ((by0 - aa_px).floor() as isize).clamp(roi_y0 as isize, (roi_y0 + rh) as isize) as usize;
    let iy1 = ((by1 + aa_px).ceil() as isize).clamp(roi_y0 as isize, (roi_y0 + rh) as isize) as usize;

    for py in iy0..iy1 {
        let cy = py as f32 + 0.5;
        let cov_y = smoothstep(by0 - aa_px, by0 + aa_px, cy)
            * smoothstep(by1 + aa_px, by1 - aa_px, cy);
        if cov_y <= 1e-4 {
            continue;
        }
        let row_off = (py - roi_y0) * rw;
        for px in ix0..ix1 {
            let cx = px as f32 + 0.5;
            let cov_x = smoothstep(bx0 - aa_px, bx0 + aa_px, cx)
                * smoothstep(bx1 + aa_px, bx1 - aa_px, cx);
            let cov = cov_x * cov_y;
            let idx = row_off + (px - roi_x0);
            if cov > mask[idx] {
                mask[idx] = cov;
            }
        }
    }
}

// ============================================================================
// Shared Math & ROI Blur Utilities
// ============================================================================

#[inline(always)]
fn smoothstep(edge0: f32, edge1: f32, x: f32) -> f32 {
    let denom = edge1 - edge0;
    if denom.abs() < 1e-6 {
        return if x >= edge1 { 1.0 } else { 0.0 };
    }
    let t = ((x - edge0) / denom).clamp(0.0, 1.0);
    t * t * (3.0 - 2.0 * t)
}

/// Soft shoulder above 0.88 linear so glowing LED highlights roll off naturally without harsh clipping.
#[inline(always)]
fn soft_clip_led(v: f32) -> f32 {
    let x = v.max(0.0);
    if x <= 0.88 {
        x
    } else {
        let excess = x - 0.88;
        0.88 + 0.12 * (excess / (excess + 0.12))
    }
}

fn gaussian_kernel(sigma: f32) -> Vec<f32> {
    let radius = ((sigma * 2.5).ceil() as usize).clamp(1, 64);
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

fn separable_blur_f32(src: &[f32], w: usize, h: usize, kernel: &[f32]) -> Vec<f32> {
    let half = kernel.len() / 2;
    let mut tmp = vec![0.0f32; w * h];

    for y in 0..h {
        let row = &src[y * w..(y + 1) * w];
        let dst = &mut tmp[y * w..(y + 1) * w];
        for (x, out_val) in dst.iter_mut().enumerate() {
            let mut sum = 0.0f32;
            for (k, &weight) in kernel.iter().enumerate() {
                let sx = (x as isize + k as isize - half as isize).clamp(0, w as isize - 1) as usize;
                sum += row[sx] * weight;
            }
            *out_val = sum;
        }
    }

    let mut out = vec![0.0f32; w * h];
    for y in 0..h {
        let dst = &mut out[y * w..(y + 1) * w];
        for (x, out_val) in dst.iter_mut().enumerate() {
            let mut sum = 0.0f32;
            for (k, &weight) in kernel.iter().enumerate() {
                let sy = (y as isize + k as isize - half as isize).clamp(0, h as isize - 1) as usize;
                sum += tmp[sy * w + x] * weight;
            }
            *out_val = sum;
        }
    }

    out
}
