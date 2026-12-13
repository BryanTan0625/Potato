//! Exposure math (EV <-> camera index, linear gain).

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

/// Linear-light gain for an exposure change of `ev` stops.
pub fn exposure_gain(ev: f32) -> f32 {
    2f32.powf(ev)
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
}
