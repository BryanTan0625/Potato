//! Exposure and white-balance math (EV <-> camera index, linear gains).

/// Map an EV value to the camera's AE compensation index, clamped to the device range.
pub fn ev_to_ae_index(ev: f32, step: f32, min_index: i32, max_index: i32) -> i32 {
    let (lo, hi) = if min_index <= max_index { (min_index, max_index) } else { (max_index, min_index) };
    if !step.is_finite() || step <= 0.0 || !ev.is_finite() {
        return 0.clamp(lo, hi);
    }
    let idx = (ev / step).round();
    if idx >= hi as f32 {
        hi
    } else if idx <= lo as f32 {
        lo
    } else {
        idx as i32
    }
}

/// Snap EV to a multiple of `step` (e.g. 1/3 stop). Removes float noise like 0.6666667 -> 2/3.
pub fn snap_ev(ev: f32, step: f32) -> f32 {
    if !step.is_finite() || step <= 0.0 || !ev.is_finite() {
        return 0.0;
    }
    let snapped = (ev / step).round() * step;
    if snapped == 0.0 { 0.0 } else { snapped }
}

/// Snap white balance temperature (`-100.0 ..= +100.0`) to a multiple of `step`.
/// Clamps to `[-100.0, 100.0]` and returns clean `+0.0` (never `-0.0`) for zero or non-finite inputs.
pub fn snap_wb(wb: f32, step: f32) -> f32 {
    if !step.is_finite() || step <= 0.0 || !wb.is_finite() {
        return 0.0;
    }
    let snapped = ((wb.clamp(-100.0, 100.0) / step).round() * step).clamp(-100.0, 100.0);
    if snapped == 0.0 { 0.0 } else { snapped }
}

/// Linear-light gain for an exposure change of `ev` stops.
pub fn exposure_gain(ev: f32) -> f32 {
    2f32.powf(ev)
}

/// Scene-linear, Rec.709 luminance-preserving RGB gains for a white-balance temperature offset
/// (`wb` in `-100.0 ..= +100.0`; positive = warmer, negative = cooler).
///
/// Normalized so `0.2126 * r + 0.7152 * g + 0.0722 * b == 1.0`, ensuring warming/cooling
/// never shifts exposure brightness.
pub fn wb_rgb_gains(wb: f32) -> [f32; 3] {
    if !wb.is_finite() || wb.abs() < 1e-6 {
        return [1.0, 1.0, 1.0];
    }
    let t = wb.clamp(-100.0, 100.0) / 100.0;
    let r_raw = 2f32.powf(0.42 * t);
    let g_raw = 2f32.powf(0.03 * t);
    let b_raw = 2f32.powf(-0.46 * t);
    let luma = 0.2126 * r_raw + 0.7152 * g_raw + 0.0722 * b_raw;
    [r_raw / luma, g_raw / luma, b_raw / luma]
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn index_rounds_and_clamps() {
        let step = 1.0 / 6.0;
        assert_eq!(ev_to_ae_index(0.0, step, -12, 12), 0);
        assert_eq!(ev_to_ae_index(1.0, step, -12, 12), 6);
        assert_eq!(ev_to_ae_index(-0.66, step, -12, 12), -4);
        assert_eq!(ev_to_ae_index(5.0, step, -12, 12), 12);
        assert_eq!(ev_to_ae_index(-5.0, step, -12, 12), -12);
    }

    #[test]
    fn index_handles_bad_input() {
        assert_eq!(ev_to_ae_index(1.0, 0.0, -6, 6), 0);
        assert_eq!(ev_to_ae_index(f32::NAN, 0.5, -6, 6), 0);
        assert_eq!(ev_to_ae_index(1.0, 0.5, 2, 6), 2); // 0 outside range -> clamped
    }

    #[test]
    fn snapping() {
        let third = 1.0 / 3.0;
        assert!((snap_ev(0.7, third) - 2.0 / 3.0).abs() < 1e-6);
        assert_eq!(snap_ev(-0.1, third), 0.0);
        assert!((snap_ev(-1.9, third) + 2.0).abs() < 1e-6);
    }

    #[test]
    fn gain_doubles_per_stop() {
        assert!((exposure_gain(1.0) - 2.0).abs() < 1e-6);
        assert!((exposure_gain(-2.0) - 0.25).abs() < 1e-6);
        assert!((exposure_gain(0.0) - 1.0).abs() < 1e-6);
    }

    #[test]
    fn snap_wb_rounds_clamps_and_avoids_negative_zero() {
        assert_eq!(snap_wb(0.0, 5.0).to_bits(), 0.0f32.to_bits());
        assert_eq!(snap_wb(-1.0, 5.0).to_bits(), 0.0f32.to_bits());
        assert_eq!(snap_wb(23.0, 5.0), 25.0);
        assert_eq!(snap_wb(-23.0, 5.0), -25.0);
        assert_eq!(snap_wb(150.0, 5.0), 100.0);
        assert_eq!(snap_wb(-150.0, 5.0), -100.0);
        assert_eq!(snap_wb(f32::NAN, 5.0), 0.0);
        assert_eq!(snap_wb(f32::INFINITY, 5.0), 0.0);
        assert_eq!(snap_wb(f32::NEG_INFINITY, 5.0), 0.0);
        assert_eq!(snap_wb(20.0, 0.0), 0.0);
        assert_eq!(snap_wb(20.0, -5.0), 0.0);
        assert_eq!(snap_wb(20.0, f32::NAN), 0.0);
    }

    #[test]
    fn wb_gains_identity_unit_luma_direction_and_nan_safety() {
        assert_eq!(wb_rgb_gains(0.0), [1.0, 1.0, 1.0]);
        assert_eq!(wb_rgb_gains(-0.0), [1.0, 1.0, 1.0]);
        assert_eq!(wb_rgb_gains(1e-7), [1.0, 1.0, 1.0]);
        assert_eq!(wb_rgb_gains(f32::NAN), [1.0, 1.0, 1.0]);
        assert_eq!(wb_rgb_gains(f32::INFINITY), [1.0, 1.0, 1.0]);
        assert_eq!(wb_rgb_gains(f32::NEG_INFINITY), [1.0, 1.0, 1.0]);

        for wb in (-100..=100).step_by(5) {
            let g = wb_rgb_gains(wb as f32);
            let luma = 0.2126 * g[0] + 0.7152 * g[1] + 0.0722 * g[2];
            assert!(
                (luma - 1.0).abs() < 1e-6,
                "Rec.709 luminance drift at wb={wb}: luma={luma}, gains={g:?}"
            );
            assert!(g.iter().all(|&v| v.is_finite() && v > 0.0));
            if wb > 0 {
                assert!(g[0] > g[2], "warm wb={wb} must have R > B: {g:?}");
            } else if wb < 0 {
                assert!(g[2] > g[0], "cool wb={wb} must have B > R: {g:?}");
            }
        }

        // Clamping beyond [-100, +100]
        assert_eq!(wb_rgb_gains(200.0), wb_rgb_gains(100.0));
        assert_eq!(wb_rgb_gains(-200.0), wb_rgb_gains(-100.0));
    }
}
