use super::*;
use crate::color::{
    deprocess_rgb, fast_log2, inverse_display_tone, linear_to_srgb, srgb_to_linear, LINEAR_FP_ONE,
};
use crate::date_stamp::{
    apply_date_stamp_rgb, apply_date_stamp_rgba, DateStampColor, DateStampSpec, DateStampStyle,
};
use crate::emulsion::spectral::{planck, rgb_to_spectrum, Observer};
use crate::emulsion::{encode_log, StockKind, MID_GREY};
use crate::film::{f32_to_f16_bits, LUT_DIM};
use crate::flash::{compute_off_axis_shadow, guided_filter, FlashGeometry, RawDepthMap};
use crate::lens_filter::{LensFilterKind, LensFilterSpec};
use crate::negative::{
    combine_double_exposure, crop_center_aspect, decode_negative_bytes, resize_linear, LinearImage,
    DOUBLE_EXPOSURE_GAIN,
};
use crate::pipeline::{
    render_linear_image, render_linear_image_full, render_linear_image_with_flash, render_linear_image_with_wb,
    render_owned_image, render_owned_image_with_wb,
};
use jpeg_encoder::{ColorType, Encoder};

fn f16_bits_to_f32(h: u16) -> f32 {
    let sign = ((h >> 15) & 1) as u32;
    let exp = ((h >> 10) & 0x1f) as i32;
    let mant = (h & 0x3ff) as u32;
    let bits = if exp == 0 {
        if mant == 0 {
            sign << 31
        } else {
            let mut m = mant;
            let mut e = -14i32;
            while (m & 0x400) == 0 {
                m <<= 1;
                e -= 1;
            }
            m &= 0x3ff;
            (sign << 31) | (((e + 127) as u32) << 23) | (m << 13)
        }
    } else if exp == 31 {
        (sign << 31) | (0xff << 23) | (mant << 13)
    } else {
        (sign << 31) | (((exp - 15 + 127) as u32) << 23) | (mant << 13)
    };
    f32::from_bits(bits)
}

fn srgb_to_lab(srgb: [f32; 3]) -> [f32; 3] {
    let r = srgb_to_linear(srgb[0]);
    let g = srgb_to_linear(srgb[1]);
    let b = srgb_to_linear(srgb[2]);
    let x = (0.4124564 * r + 0.3575761 * g + 0.1804375 * b) / 0.95047;
    let y = (0.2126729 * r + 0.7151522 * g + 0.0721750 * b) / 1.00000;
    let z = (0.0193339 * r + 0.119_192 * g + 0.9503041 * b) / 1.08883;
    let f = |t: f32| {
        if t > 0.008856 {
            t.cbrt()
        } else {
            7.787 * t + 16.0 / 116.0
        }
    };
    let (fx, fy, fz) = (f(x), f(y), f(z));
    [116.0 * fy - 16.0, 500.0 * (fx - fy), 200.0 * (fy - fz)]
}

#[test]
fn all_eighteen_films_load_and_generate_valid_luts() {
    let films = list_films();
    assert_eq!(films.len(), 18);
    let expected_bytes = LUT_DIM * LUT_DIM * LUT_DIM * 8;
    for f in &films {
        let (_, luts) = film::get_film(&f.id).expect("film");
        assert_eq!(luts.lut1.dim, LUT_DIM);
        assert_eq!(luts.lut2.dim, LUT_DIM);
        for node in luts.lut1.nodes.iter().chain(luts.lut2.nodes.iter()) {
            assert!(node[0].is_finite() && node[1].is_finite() && node[2].is_finite());
        }
        let preview = film_preview_lut(f.id.clone()).expect("preview lut");
        assert_eq!(preview.size as usize, LUT_DIM);
        assert_eq!(preview.lut1_rgba16f.len(), expected_bytes);
        assert_eq!(preview.lut2_rgba16f.len(), expected_bytes);
    }
}

#[test]
fn spectral_roundtrip_reproduces_srgb_exactly() {
    let d65 = Observer::new(planck(6504.0));
    let samples = [
        [0.18, 0.18, 0.18],
        [0.95, 0.95, 0.95],
        [0.80, 0.15, 0.10],
        [0.12, 0.65, 0.18],
        [0.10, 0.25, 0.85],
        [0.72, 0.45, 0.30],
    ];
    for rgb in samples {
        let spec = rgb_to_spectrum(rgb);
        let back = d65.rgb_of(&spec);
        for c in 0..3 {
            assert!(
                (back[c] - rgb[c]).abs() < 1e-4,
                "spectral round-trip drift for {rgb:?}: got {back:?}"
            );
        }
    }
}

#[test]
fn neutral_axis_is_monotonic_and_calibrated() {
    for info in list_films() {
        let (_, luts) = film::get_film(&info.id).unwrap();
        let mut prev_luma = -1.0f32;
        for step in -6..=6 {
            let ev = step as f32 * 0.5;
            let e = MID_GREY * 2f32.powf(ev);
            let out = luts.model.render_scene([e, e, e]);
            let luma = 0.2126 * out[0] + 0.7152 * out[1] + 0.0722 * out[2];
            assert!(
                luma >= prev_luma - 1e-4,
                "film {} non-monotonic at EV {ev}: {luma} < {prev_luma}",
                info.id
            );
            prev_luma = luma;
        }

        // Check middle-grey neutrality (Cine 800T is intentionally tungsten-balanced so cool under D55)
        let mid_lin = luts.model.render_scene([MID_GREY; 3]);
        let mid_srgb = [linear_to_srgb(mid_lin[0]), linear_to_srgb(mid_lin[1]), linear_to_srgb(mid_lin[2])];
        let lab = srgb_to_lab(mid_srgb);
        assert!(
            (32.0..=66.0).contains(&lab[0]),
            "film {} middle-grey L* out of sane range: {:.1}",
            info.id,
            lab[0]
        );
        let chroma = (lab[1] * lab[1] + lab[2] * lab[2]).sqrt();
        if info.id == "cine800t" {
            // Tungsten stock shot in warmer/mixed ambient still has a cool blue-cyan shift (b* < 0)
            assert!(lab[2] < -2.0, "cine800t should render cool at mid-grey, got b*={:.1}", lab[2]);
        } else if info.id == "gold200" {
            // Gold 200 has an intentional warm golden lab balance (b* > 0)
            assert!(chroma < 14.0 && lab[2] > 1.0, "gold200 mid-grey unexpected Lab={lab:?}");
        } else {
            assert!(
                chroma < 8.5,
                "film {} mid-grey too strongly tinted: Lab={lab:?} (C*={chroma:.1})",
                info.id
            );
        }
    }
}

#[test]
fn negative_latitude_preserves_highlights_better_than_slide() {
    let (_, portra) = film::get_film("portrait400").unwrap();
    let (_, velvia) = film::get_film("vista50").unwrap();

    let eval_l = |m: &crate::emulsion::FilmModel, ev: f32| -> f32 {
        let e = MID_GREY * 2f32.powf(ev);
        let rgb = m.render_scene([e, e, e]);
        let srgb = [linear_to_srgb(rgb[0]), linear_to_srgb(rgb[1]), linear_to_srgb(rgb[2])];
        srgb_to_lab(srgb)[0]
    };

    // Portra 400 preserves highlight gradation even from +2 to +3.5 EV
    let p_hi_sep = eval_l(&portra.model, 3.5) - eval_l(&portra.model, 2.0);
    assert!(
        p_hi_sep > 2.5,
        "Portra 400 should retain highlight separation between +2 and +3.5 EV, got ΔL*={p_hi_sep:.2}"
    );

    // Velvia 50 has higher midtone contrast than Portra 400
    let p_mid = eval_l(&portra.model, 1.0) - eval_l(&portra.model, -1.0);
    let v_mid = eval_l(&velvia.model, 1.0) - eval_l(&velvia.model, -1.0);
    assert!(
        v_mid > p_mid + 6.0,
        "Velvia 50 midtone contrast ({v_mid:.1}) should clearly exceed Portra 400 ({p_mid:.1})"
    );
}

#[test]
fn subtractive_saturation_darkens_saturated_patches() {
    // On film, a saturated colour has higher optical dye density than a neutral of the same
    // luminance — so deep colours feel rich and weighted instead of glowing like additive RGB.
    let (_, velvia) = film::get_film("vista50").unwrap();
    let neutral = velvia.model.render_scene([0.18, 0.18, 0.18]);
    // Pure green with equal Rec.709 scene luminance (0.7152 * 0.2517 ≈ 0.18)
    let sat_green = velvia.model.render_scene([0.02, 0.24, 0.02]);
    let luma = |c: [f32; 3]| 0.2126 * c[0] + 0.7152 * c[1] + 0.0722 * c[2];
    assert!(
        luma(sat_green) < luma(neutral),
        "expected subtractive darkening on saturated patch: green={:.4} vs neutral={:.4}",
        luma(sat_green),
        luma(neutral)
    );
}

#[test]
fn deprocess_and_fast_log2_are_monotonic_and_accurate() {
    let mut prev = -1.0f32;
    for i in 0..=200 {
        let y = i as f32 / 200.0;
        let s = inverse_display_tone(y);
        assert!(s >= prev, "inverse_display_tone not monotonic at {y}");
        prev = s;
    }
    assert!((inverse_display_tone(1.0) - crate::color::DEPROC_WHITE).abs() < 1e-4);

    for k in -12..=8 {
        let x = 2f32.powi(k) * 1.37;
        let err = (fast_log2(x) - x.log2()).abs();
        assert!(err < 1e-5, "fast_log2 error at {x}: {err}");
    }
}

#[test]
fn preview_lut_f16_matches_pipeline_lut_nodes() {
    for f in list_films() {
        let (_, luts) = film::get_film(&f.id).unwrap();
        let preview = film_preview_lut(f.id.clone()).unwrap();
        // Sample every 19th node across both LUTs for speed while covering the full 3D lattice
        for (i, node) in luts.lut1.nodes.iter().enumerate().step_by(19) {
            let off = i * 8;
            for (c, &expected) in node.iter().enumerate().take(3) {
                let bits = u16::from_le_bytes([preview.lut1_rgba16f[off + c * 2], preview.lut1_rgba16f[off + c * 2 + 1]]);
                let decoded = f16_bits_to_f32(bits);
                assert!((decoded - expected).abs() < 2e-3, "lut1 mismatch on {} idx {i}: {decoded} vs {expected}", f.id);
            }
        }
        for (i, node) in luts.lut2.nodes.iter().enumerate().step_by(19) {
            let off = i * 8;
            for (c, &expected) in node.iter().enumerate().take(3) {
                let bits = u16::from_le_bytes([preview.lut2_rgba16f[off + c * 2], preview.lut2_rgba16f[off + c * 2 + 1]]);
                let decoded = f16_bits_to_f32(bits);
                assert!((decoded - expected).abs() < 2e-3, "lut2 mismatch on {} idx {i}: {decoded} vs {expected}", f.id);
            }
        }
    }
}

#[test]
fn cpu_and_gpu_shader_paths_match_within_one_code_value() {
    // Replicate the GLES shader's tetrahedral fp16 lookup (with grain & halation disabled)
    // and compare against the Rust CPU f32 tetrahedral pipeline across all 12 films & diverse colors.
    let sample_tetra_f16 = |bytes: &[u8], dim: usize, coord: [f32; 3]| -> [f32; 3] {
        let scale = (dim - 1) as f32;
        let rx = coord[0].clamp(0.0, 1.0) * scale;
        let gx = coord[1].clamp(0.0, 1.0) * scale;
        let bx = coord[2].clamp(0.0, 1.0) * scale;
        let r0 = (rx as usize).min(dim - 2);
        let g0 = (gx as usize).min(dim - 2);
        let b0 = (bx as usize).min(dim - 2);
        let fr = rx - r0 as f32;
        let fg = gx - g0 as f32;
        let fb = bx - b0 as f32;
        let get = |r: usize, g: usize, b: usize| -> [f32; 3] {
            let off = ((b * dim + g) * dim + r) * 8;
            [
                f16_bits_to_f32(u16::from_le_bytes([bytes[off], bytes[off + 1]])),
                f16_bits_to_f32(u16::from_le_bytes([bytes[off + 2], bytes[off + 3]])),
                f16_bits_to_f32(u16::from_le_bytes([bytes[off + 4], bytes[off + 5]])),
            ]
        };
        let c000 = get(r0, g0, b0);
        let c111 = get(r0 + 1, g0 + 1, b0 + 1);
        let (w1, ca, w2, cb, w3) = if fr >= fg {
            if fg >= fb {
                (fr - fg, get(r0 + 1, g0, b0), fg - fb, get(r0 + 1, g0 + 1, b0), fb)
            } else if fr >= fb {
                (fr - fb, get(r0 + 1, g0, b0), fb - fg, get(r0 + 1, g0, b0 + 1), fg)
            } else {
                (fb - fr, get(r0, g0, b0 + 1), fr - fg, get(r0 + 1, g0, b0 + 1), fg)
            }
        } else if fr >= fb {
            (fg - fr, get(r0, g0 + 1, b0), fr - fb, get(r0 + 1, g0 + 1, b0), fb)
        } else if fg >= fb {
            (fg - fb, get(r0, g0 + 1, b0), fb - fr, get(r0, g0 + 1, b0 + 1), fr)
        } else {
            (fb - fg, get(r0, g0, b0 + 1), fg - fr, get(r0, g0 + 1, b0 + 1), fr)
        };
        let w0 = 1.0 - (w1 + w2 + w3);
        [
            w0 * c000[0] + w1 * ca[0] + w2 * cb[0] + w3 * c111[0],
            w0 * c000[1] + w1 * ca[1] + w2 * cb[1] + w3 * c111[1],
            w0 * c000[2] + w1 * ca[2] + w2 * cb[2] + w3 * c111[2],
        ]
    };

    for info in list_films() {
        let id = info.id.as_str();
        let (_, luts) = film::get_film(id).unwrap();
        let preview = film_preview_lut(id.to_string()).unwrap();
        let dim = preview.size as usize;

        for r in [24u8, 80, 128, 196, 240] {
            for g in [24u8, 128, 220] {
                for b in [24u8, 128, 220] {
                    let lin = [srgb_to_linear(r as f32 / 255.0), srgb_to_linear(g as f32 / 255.0), srgb_to_linear(b as f32 / 255.0)];
                    let scene = deprocess_rgb(lin, false);
                    let t = [encode_log(scene[0]), encode_log(scene[1]), encode_log(scene[2])];

                    let cpu_dn = luts.lut1.sample_tetra(t);
                    let cpu_srgb = luts.lut2.sample_tetra(cpu_dn);
                    let cpu_u8 = [
                        (cpu_srgb[0] * 255.0 + 0.5).clamp(0.0, 255.0) as i32,
                        (cpu_srgb[1] * 255.0 + 0.5).clamp(0.0, 255.0) as i32,
                        (cpu_srgb[2] * 255.0 + 0.5).clamp(0.0, 255.0) as i32,
                    ];

                    let gpu_dn = sample_tetra_f16(&preview.lut1_rgba16f, dim, t);
                    let gpu_srgb = sample_tetra_f16(&preview.lut2_rgba16f, dim, gpu_dn);
                    let gpu_u8 = [
                        (gpu_srgb[0] * 255.0 + 0.5).clamp(0.0, 255.0) as i32,
                        (gpu_srgb[1] * 255.0 + 0.5).clamp(0.0, 255.0) as i32,
                        (gpu_srgb[2] * 255.0 + 0.5).clamp(0.0, 255.0) as i32,
                    ];

                    for c in 0..3 {
                        let diff = (cpu_u8[c] - gpu_u8[c]).abs();
                        assert!(
                            diff <= 1,
                            "CPU/GPU mismatch on {id} input ({r},{g},{b}): cpu={cpu_u8:?} gpu={gpu_u8:?}"
                        );
                    }
                }
            }
        }
    }
}

#[test]
fn f16_roundtrip_accuracy() {
    for v in [0.0f32, 0.001, 0.18, 0.5, 0.999, 1.0, 2.5] {
        let back = f16_bits_to_f32(f32_to_f16_bits(v));
        assert!((back - v).abs() < 2e-3, "f16 roundtrip failed for {v}: got {back}");
    }
}

#[test]
fn inplace_srgb8_render_matches_non_consuming_render_bit_for_bit() {
    let (spec, luts) = film::get_film("cine800t").unwrap();
    let w = 200usize;
    let h = 150usize;
    let mut srgb = Vec::with_capacity(w * h * 3);
    for i in 0..(w * h) {
        srgb.push(((i * 7) % 256) as u8);
        srgb.push(((i * 13) % 256) as u8);
        srgb.push(((i * 23) % 256) as u8);
    }
    let img = LinearImage::from_srgb8(w, h, srgb);
    let expected = render_linear_image(&img, spec, luts, 0.66, 12345);
    let inplace = render_owned_image(img, spec, luts, 0.66, 12345);
    assert_eq!(expected, inplace);
}

#[test]
fn ultra_hdr_gain_map_reconstructs_linear_values_above_one() {
    let mut primary = Vec::new();
    Encoder::new(&mut primary, 100)
        .encode(&[255u8; 8 * 8 * 3], 8, 8, ColorType::Rgb)
        .unwrap();

    let mut sec_raw = Vec::new();
    Encoder::new(&mut sec_raw, 100)
        .encode(&[255u8; 4 * 4], 4, 4, ColorType::Luma)
        .unwrap();

    let xmp = br#"http://ns.adobe.com/xap/1.0/\0<x:xmpmeta xmlns:hdrgm="http://ns.adobe.com/hdr-gain-map/1.0/" hdrgm:Version="1.0" hdrgm:GainMapMin="0.0" hdrgm:GainMapMax="2.0" hdrgm:Gamma="1.0" hdrgm:OffsetSDR="0.0" hdrgm:OffsetHDR="0.0"/>"#;
    let seg_len = (xmp.len() + 2) as u16;
    let mut sec_with_xmp = Vec::new();
    sec_with_xmp.extend_from_slice(&sec_raw[..2]);
    sec_with_xmp.extend_from_slice(&[0xFF, 0xE1]);
    sec_with_xmp.extend_from_slice(&seg_len.to_be_bytes());
    sec_with_xmp.extend_from_slice(xmp);
    sec_with_xmp.extend_from_slice(&sec_raw[2..]);

    let mut jpeg_r = primary;
    jpeg_r.extend_from_slice(&sec_with_xmp);

    let decoded = decode_negative_bytes(&jpeg_r, None).expect("decode ultra hdr");
    assert!(decoded.is_ultra_hdr);
    let reconstructed = decoded.read_linear_rgb(0)[0];
    assert!(
        reconstructed > 3.5 && reconstructed < 4.2,
        "expected ~4.0 linear HDR, got {reconstructed}"
    );
}

#[test]
fn grain_is_scale_invariant_and_chromatic_for_color_stocks() {
    // 1. Scale invariance on Mono 400
    let (spec, luts) = film::get_film("mono400").unwrap();
    let mid_fp = (0.22 * LINEAR_FP_ONE) as u16;
    let low = LinearImage::from_fp16(300, 200, vec![mid_fp; 300 * 200 * 3], true);
    let high = LinearImage::from_fp16(900, 600, vec![mid_fp; 900 * 600 * 3], true);

    let low_rgb = render_linear_image(&low, spec, luts, 0.0, 777);
    let high_rgb = render_linear_image(&high, spec, luts, 0.0, 777);

    let high_lin = LinearImage::from_fp16(900, 600, high_rgb.iter().map(|&v| v as u16 * 32).collect(), true);
    let high_down = resize_linear(&high_lin, 300, 200);

    let std_dev = |vals: &[f32]| -> f32 {
        let mean = vals.iter().sum::<f32>() / vals.len() as f32;
        let var = vals.iter().map(|v| (v - mean).powi(2)).sum::<f32>() / vals.len() as f32;
        var.sqrt()
    };

    let low_luma: Vec<f32> = low_rgb.as_chunks::<3>().0.iter().map(|p| p[0] as f32).collect();
    let high_luma: Vec<f32> =
        (0..(300 * 200)).map(|i| high_down.read_linear_rgb(i)[0] * LINEAR_FP_ONE / 32.0).collect();

    let sd_low = std_dev(&low_luma);
    let sd_high = std_dev(&high_luma);
    assert!(sd_low > 1.5, "grain should be visible: sd_low={sd_low}");
    let ratio = sd_high / sd_low;
    assert!(
        (0.70..=1.30).contains(&ratio),
        "grain amplitude should match across resolutions after downscale: low={sd_low:.2}, high={sd_high:.2}"
    );

    // 2. Color stock produces per-layer chromatic grain (R-G difference has real variance)
    let (cspec, cluts) = film::get_film("ultra400").unwrap();
    assert_eq!(cluts.model.kind, StockKind::ColorNegative);
    let color_rgb = render_linear_image(&low, cspec, cluts, 0.0, 777);
    let rg_diff: Vec<f32> =
        color_rgb.as_chunks::<3>().0.iter().map(|p| p[0] as f32 - p[1] as f32).collect();
    let chroma_sd = std_dev(&rg_diff);
    assert!(
        chroma_sd > 1.0,
        "color film should have independent per-layer dye grain (R-G std={chroma_sd:.2})"
    );
}

#[test]
fn edit_session_adjusts_exposure_monotonically_from_negative() {
    let dir = std::env::temp_dir();
    let neg_path = dir.join("potato_m4_test_neg.jpg");
    let w = 64usize;
    let h = 48usize;
    let src = vec![110u8; w * h * 3];
    Encoder::new_file(&neg_path, 98)
        .unwrap()
        .encode(&src, w as u16, h as u16, ColorType::Rgb)
        .unwrap();

    let session = EditSession::open(
        neg_path.to_string_lossy().to_string(),
        None,
        "portrait400".to_string(),
        512,
        None,
        None,
        "none".to_string(),
        0,
        None,
        "quartz".to_string(),
        "amber".to_string(),
    )
    .expect("open edit session");

    let dark = session.render_preview(-1.33, 0.0, 0.0);
    let zero = session.render_preview(0.0, 0.0, 0.0);
    let bright = session.render_preview(1.33, 0.0, 0.0);
    let _ = std::fs::remove_file(&neg_path);

    assert_eq!(zero.rgba_bytes.len(), w * h * 4);
    let mean_r = |f: &PreviewFrame| -> f32 {
        f.rgba_bytes.as_chunks::<4>().0.iter().map(|p| p[0] as f32).sum::<f32>() / (w * h) as f32
    };
    let (md, mz, mb) = (mean_r(&dark), mean_r(&zero), mean_r(&bright));
    assert!(md < mz && mz < mb, "expected dark < zero < bright, got {md:.1}, {mz:.1}, {mb:.1}");
}

#[test]
fn twenty_consecutive_renders_across_all_films_and_evs_succeed() {
    let dir = std::env::temp_dir();
    let neg_path = dir.join("potato_m4_stress_neg.jpg");
    let out_path = dir.join("potato_m4_stress_out.jpg");
    let thumb_path = dir.join("potato_m4_stress_thumb.jpg");

    let w = 1280usize;
    let h = 960usize;
    let mut src = vec![0u8; w * h * 3];
    for (i, byte) in src.iter_mut().enumerate() {
        *byte = ((i * 19) % 256) as u8;
    }
    Encoder::new_file(&neg_path, 95)
        .unwrap()
        .encode(&src, w as u16, h as u16, ColorType::Rgb)
        .unwrap();

    let films = list_films();
    for shot in 0..20 {
        let film = &films[shot % films.len()];
        let ev = -1.5 + (shot as f32 * 0.15);
        let res = render(RenderRequest {
            negative_path: neg_path.to_string_lossy().to_string(),
            second_negative_path: None,
            film_id: film.id.clone(),
            edit_ev: ev,
            edit_wb: 0.0,
            flash_strength: if shot % 3 == 0 { 0.70 } else { 0.0 },
            depth_map_path: None,
            lens_filter_type: "none".to_string(),
            lens_filter_strength: 0,
            output_path: out_path.to_string_lossy().to_string(),
            thumb_path: thumb_path.to_string_lossy().to_string(),
            jpeg_quality: 95,
            max_long_edge: None,
            aspect_ratio: None,
            date_stamp_text: None,
            date_stamp_style: "quartz".to_string(),
            date_stamp_color: "amber".to_string(),
        })
        .expect("consecutive render failed");
        assert_eq!(res.width, w as u32);
        assert_eq!(res.height, h as u32);
    }

    let _ = std::fs::remove_file(&neg_path);
    let _ = std::fs::remove_file(&out_path);
    let _ = std::fs::remove_file(&thumb_path);
}

#[test]
fn flash_strength_zero_is_bit_identical() {
    let (spec, luts) = film::get_film("portrait400").unwrap();
    let w = 128usize;
    let h = 96usize;
    let mut px = vec![0u8; w * h * 3];
    for y in 0..h {
        for x in 0..w {
            let i = (y * w + x) * 3;
            px[i] = ((x * 2) % 256) as u8;
            px[i + 1] = ((y * 2 + 40) % 256) as u8;
            px[i + 2] = (((x + y) * 2) % 256) as u8;
        }
    }
    let img = LinearImage::from_srgb8(w, h, px);
    let base = render_linear_image(&img, spec, luts, 0.0, 123);
    let zero_flash = render_linear_image_with_flash(&img, spec, luts, 0.0, 0.0, None, 123);
    assert_eq!(base, zero_flash);
}

#[test]
fn flash_increases_foreground_background_contrast_with_depth() {
    let (spec, luts) = film::get_film("gold200").unwrap();
    let w = 160usize;
    let h = 120usize;
    // Uniform flat grey photo (simulating flat smartphone LED HDR)
    let img = LinearImage::from_srgb8(w, h, vec![128u8; w * h * 3]);

    // Depth map: close subject circle in center (240), far background around edges (20)
    let mut depth_bytes = vec![20u8; w * h];
    for y in 0..h {
        for x in 0..w {
            let dx = x as f32 - w as f32 * 0.5;
            let dy = y as f32 - h as f32 * 0.5;
            if dx * dx + dy * dy < 30.0 * 30.0 {
                depth_bytes[y * w + x] = 240;
            }
        }
    }
    let raw = RawDepthMap::new(w, h, depth_bytes).unwrap();
    let geom = FlashGeometry::build(&img, false, Some(&raw));

    let off = render_linear_image_with_flash(&img, spec, luts, 0.0, 0.0, Some(geom.clone()), 99);
    let mid = render_linear_image_with_flash(&img, spec, luts, 0.0, 0.5, Some(geom.clone()), 99);
    let high = render_linear_image_with_flash(&img, spec, luts, 0.0, 1.0, Some(geom), 99);

    let sample_luma = |rgb: &[u8], x: usize, y: usize| -> f32 {
        let i = (y * w + x) * 3;
        0.2126 * rgb[i] as f32 + 0.7152 * rgb[i + 1] as f32 + 0.0722 * rgb[i + 2] as f32
    };
    let fg_off = sample_luma(&off, w / 2, h / 2);
    let bg_off = sample_luma(&off, 10, 10);
    let fg_mid = sample_luma(&mid, w / 2, h / 2);
    let bg_mid = sample_luma(&mid, 10, 10);
    let fg_high = sample_luma(&high, w / 2, h / 2);
    let bg_high = sample_luma(&high, 10, 10);

    let sep_off = fg_off - bg_off;
    let sep_mid = fg_mid - bg_mid;
    let sep_high = fg_high - bg_high;
    assert!(
        fg_high > fg_off && bg_high < bg_off,
        "flash must brighten foreground and darken background: fg {fg_off:.1}->{fg_high:.1}, bg {bg_off:.1}->{bg_high:.1}"
    );
    assert!(
        sep_off < sep_mid && sep_mid < sep_high,
        "foreground-background separation should grow monotonically: {sep_off:.1} < {sep_mid:.1} < {sep_high:.1}"
    );
}

#[test]
fn off_axis_shadow_only_casts_on_nearby_wall_not_sky() {
    let w = 200usize;
    let h = 150usize;

    // Case 1: Close foreground block (z=0.72) in front of a nearby wall (z=0.52 -> dz=0.20, near-wall band)
    let mut near_wall = vec![0.52f32; w * h];
    for y in 40..110 {
        for x in 70..130 {
            near_wall[y * w + x] = 0.72;
        }
    }
    let sh_wall = compute_off_axis_shadow(&near_wall, w, h);
    // Just down-right of the foreground block (offset from upper-left flash tube) should be shadowed
    let wall_shadow_peak = sh_wall[75 * w + 132];

    // Case 2: Same foreground block (z=0.72) against distant night sky (z=0.05)
    let mut far_sky = vec![0.05f32; w * h];
    for y in 40..110 {
        for x in 70..130 {
            far_sky[y * w + x] = 0.72;
        }
    }
    let sh_sky = compute_off_axis_shadow(&far_sky, w, h);
    let sky_shadow_peak = sh_sky[75 * w + 132];

    assert!(wall_shadow_peak > 0.25, "expected shadow on nearby wall, got {wall_shadow_peak:.3}");
    assert!(sky_shadow_peak < 0.02, "expected no shadow cast onto distant sky, got {sky_shadow_peak:.3}");
}

#[test]
fn guided_filter_snaps_coarse_depth_to_sharp_luminance_edge() {
    let w = 64usize;
    let h = 64usize;
    let mut guide = vec![0.15f32; w * h];
    let mut coarse = vec![0.20f32; w * h];
    for y in 0..h {
        for x in 0..w {
            if x >= 32 {
                guide[y * w + x] = 0.85;
            }
            // Blurry ramp across x = 28..36
            let t = ((x as f32 - 28.0) / 8.0).clamp(0.0, 1.0);
            coarse[y * w + x] = 0.20 + 0.65 * t;
        }
    }
    let refined = guided_filter(&guide, &coarse, w, h, 4, 0.004);
    let left_edge = refined[32 * w + 31];
    let right_edge = refined[32 * w + 32];
    let coarse_jump = coarse[32 * w + 32] - coarse[32 * w + 31];
    let refined_jump = right_edge - left_edge;
    assert!(
        refined_jump > coarse_jump * 3.0,
        "guided filter should sharpen depth transition at luminance edge: coarse={coarse_jump:.3}, refined={refined_jump:.3}"
    );
}

#[test]
fn pdep_binary_roundtrip_and_edit_session_lazy_depth() {
    let raw = RawDepthMap::new(8, 6, (0..48u8).map(|v| v * 5).collect()).unwrap();
    let bytes = raw.to_pdep_bytes();
    let parsed = RawDepthMap::from_pdep_bytes(&bytes).expect("parse PDEP");
    assert_eq!(parsed.width, 8);
    assert_eq!(parsed.height, 6);
    assert_eq!(parsed.data, raw.data);
    assert!(RawDepthMap::from_pdep_bytes(b"NOPE1234").is_err());

    // Also test attaching depth lazily to an open EditSession
    let dir = std::env::temp_dir();
    let neg_path = dir.join("potato_flash_lazy_neg.jpg");
    let dep_path = dir.join("potato_flash_lazy_dep.bin");
    Encoder::new_file(&neg_path, 96)
        .unwrap()
        .encode(&vec![120u8; 64 * 48 * 3], 64, 48, ColorType::Rgb)
        .unwrap();
    std::fs::write(&dep_path, &bytes).unwrap();

    let session = EditSession::open(
        neg_path.to_string_lossy().to_string(),
        None,
        "portrait400".to_string(),
        256,
        None,
        None,
        "none".to_string(),
        0,
        None,
        "quartz".to_string(),
        "amber".to_string(),
    )
    .expect("open session");
    let _fallback_frame = session.render_preview(0.0, 0.0, 0.7);
    session
        .set_depth_map(Some(dep_path.to_string_lossy().to_string()))
        .expect("attach lazy depth");
    let model_frame = session.render_preview(0.0, 0.0, 0.7);
    assert_eq!(model_frame.rgba_bytes.len(), 64 * 48 * 4);

    let _ = std::fs::remove_file(&neg_path);
    let _ = std::fs::remove_file(&dep_path);
}

#[test]
fn crop_center_aspect_handles_all_five_film_ratios_in_portrait_and_landscape() {
    let ratios = [
        ("1:1", 1.0f32),
        ("7:6", 7.0 / 6.0),
        ("5:4", 5.0 / 4.0),
        ("4:3", 4.0 / 3.0),
        ("3:2", 3.0 / 2.0),
    ];

    // Landscape native 4:3 (400 x 300)
    for (label, target) in ratios {
        let mut srgb = vec![0u8; 400 * 300 * 3];
        // Mark exact center pixel with distinctive RGB
        let center_idx = (150 * 400 + 200) * 3;
        srgb[center_idx..center_idx + 3].copy_from_slice(&[201, 137, 77]);

        let cropped = crop_center_aspect(LinearImage::from_srgb8(400, 300, srgb), Some(target));
        assert!(cropped.width >= cropped.height, "{label} landscape must stay landscape");
        let actual = cropped.width as f32 / cropped.height as f32;
        assert!(
            (actual - target).abs() / target < 0.01,
            "{label} landscape aspect drift: got {}x{} ({actual:.4}) vs {target:.4}",
            cropped.width,
            cropped.height
        );
        // Center pixel stays centered
        let cx = cropped.width / 2;
        let cy = cropped.height / 2;
        match &cropped.buffer {
            crate::negative::PixelBuffer::Srgb8(b) => {
                let ci = (cy * cropped.width + cx) * 3;
                assert_eq!(&b[ci..ci + 3], &[201, 137, 77], "{label} landscape center pixel shifted");
            }
            _ => panic!("expected Srgb8 buffer to remain Srgb8"),
        }
    }

    // Portrait native 3:4 (300 x 400) with Ultra HDR LinearFp16 buffer
    for (label, target) in ratios {
        let fp = vec![4096u16; 300 * 400 * 3];
        let cropped = crop_center_aspect(LinearImage::from_fp16(300, 400, fp, true), Some(target));
        assert!(cropped.is_ultra_hdr, "{label} must preserve Ultra HDR flag");
        if target > 1.01 {
            assert!(cropped.height > cropped.width, "{label} portrait must stay portrait");
        }
        let actual = cropped.height as f32 / cropped.width as f32;
        assert!(
            (actual - target).abs() / target < 0.01,
            "{label} portrait aspect drift: got {}x{} ({actual:.4}) vs {target:.4}",
            cropped.width,
            cropped.height
        );
    }
}

#[test]
fn render_and_edit_session_apply_matching_aspect_crop() {
    let dir = std::env::temp_dir();
    let neg_path = dir.join("potato_ratio_test_neg.jpg");
    let out_path = dir.join("potato_ratio_test_out.jpg");
    let thumb_path = dir.join("potato_ratio_test_thumb.jpg");

    let (w, h) = (320usize, 240usize); // 4:3 landscape
    Encoder::new_file(&neg_path, 96)
        .unwrap()
        .encode(&vec![128u8; w * h * 3], w as u16, h as u16, ColorType::Rgb)
        .unwrap();

    // 1:1 crop -> 240x240
    let res = render(RenderRequest {
        negative_path: neg_path.to_string_lossy().to_string(),
        second_negative_path: None,
        film_id: "portrait400".to_string(),
        edit_ev: 0.0,
        edit_wb: 0.0,
        flash_strength: 0.0,
        depth_map_path: None,
        lens_filter_type: "none".to_string(),
        lens_filter_strength: 0,
        output_path: out_path.to_string_lossy().to_string(),
        thumb_path: thumb_path.to_string_lossy().to_string(),
        jpeg_quality: 94,
        max_long_edge: None,
        aspect_ratio: Some(1.0),
        date_stamp_text: None,
        date_stamp_style: "quartz".to_string(),
        date_stamp_color: "amber".to_string(),
    })
    .expect("render 1:1");
    assert_eq!((res.width, res.height), (240, 240));

    let session = EditSession::open(
        neg_path.to_string_lossy().to_string(),
        None,
        "portrait400".to_string(),
        512,
        None,
        Some(1.0),
        "none".to_string(),
        0,
        None,
        "quartz".to_string(),
        "amber".to_string(),
    )
    .expect("edit session 1:1");
    assert_eq!((session.width(), session.height()), (240, 240));

    // 3:2 crop -> 320x214 (nearest even to 320 / 1.5 = 213.33)
    let res32 = render(RenderRequest {
        negative_path: neg_path.to_string_lossy().to_string(),
        second_negative_path: None,
        film_id: "portrait400".to_string(),
        edit_ev: 0.0,
        edit_wb: 0.0,
        flash_strength: 0.0,
        depth_map_path: None,
        lens_filter_type: "none".to_string(),
        lens_filter_strength: 0,
        output_path: out_path.to_string_lossy().to_string(),
        thumb_path: thumb_path.to_string_lossy().to_string(),
        jpeg_quality: 94,
        max_long_edge: None,
        aspect_ratio: Some(1.5),
        date_stamp_text: None,
        date_stamp_style: "quartz".to_string(),
        date_stamp_color: "amber".to_string(),
    })
    .expect("render 3:2");
    assert_eq!((res32.width, res32.height), (320, 214));

    let _ = std::fs::remove_file(&neg_path);
    let _ = std::fs::remove_file(&out_path);
    let _ = std::fs::remove_file(&thumb_path);
}

#[test]
fn double_exposure_adds_scene_light_preserving_transparent_shadows_and_hdr_headroom() {
    let (w, h) = (32usize, 24usize);
    // Shot 1: dark silhouette on left half (0), bright highlight on right half (240)
    let mut px1 = vec![0u8; w * h * 3];
    for y in 0..h {
        for x in 0..w {
            let v = if x < w / 2 { 0u8 } else { 240u8 };
            let i = (y * w + x) * 3;
            px1[i..i + 3].copy_from_slice(&[v, v, v]);
        }
    }
    // Shot 2: uniform midtone (140)
    let px2 = vec![140u8; w * h * 3];

    let img1 = LinearImage::from_srgb8(w, h, px1);
    let img2 = LinearImage::from_srgb8(w, h, px2);
    let combined = combine_double_exposure(&img1, &img2);

    assert!(combined.is_ultra_hdr, "combined linear negative must flag ultra_hdr to avoid double tone-inversion");
    assert_eq!((combined.width, combined.height), (w, h));

    let e_mid = inverse_display_tone(srgb_to_linear(140.0 / 255.0));
    let e_hi = inverse_display_tone(srgb_to_linear(240.0 / 255.0));

    // Left (shadow in Shot 1) receives 0.65 * E2
    let shadow_px = combined.read_linear_rgb(12 * w + 4);
    let expected_shadow = e_mid * DOUBLE_EXPOSURE_GAIN;
    assert!(
        (shadow_px[0] - expected_shadow).abs() < 0.005,
        "shadow region mismatch: got {:.4}, expected {:.4}",
        shadow_px[0],
        expected_shadow
    );

    // Right (bright in Shot 1 + midtone in Shot 2) sums linearly above 1.0 HDR without clipping
    let bright_px = combined.read_linear_rgb(12 * w + (w - 4));
    let expected_bright = (e_hi + e_mid) * DOUBLE_EXPOSURE_GAIN;
    assert!(expected_bright > 1.0, "expected HDR headroom > 1.0");
    assert!(
        (bright_px[0] - expected_bright).abs() < 0.01,
        "highlight sum mismatch: got {:.4}, expected {:.4}",
        bright_px[0],
        expected_bright
    );
}

#[test]
fn double_exposure_handles_mismatched_dimensions_and_edit_session_roundtrip() {
    let dir = std::env::temp_dir();
    let neg1 = dir.join("potato_dbl_exp_1.jpg");
    let neg2 = dir.join("potato_dbl_exp_2.jpg");
    let out = dir.join("potato_dbl_exp_out.jpg");
    let thumb = dir.join("potato_dbl_exp_thumb.jpg");

    // Different resolutions (simulating lens switch between Shot 1 and Shot 2)
    Encoder::new_file(&neg1, 95)
        .unwrap()
        .encode(&vec![40u8; 160 * 120 * 3], 160, 120, ColorType::Rgb)
        .unwrap();
    Encoder::new_file(&neg2, 95)
        .unwrap()
        .encode(&vec![180u8; 96 * 72 * 3], 96, 72, ColorType::Rgb)
        .unwrap();

    let res = render(RenderRequest {
        negative_path: neg1.to_string_lossy().to_string(),
        second_negative_path: Some(neg2.to_string_lossy().to_string()),
        film_id: "portrait400".to_string(),
        edit_ev: 0.0,
        edit_wb: 0.0,
        flash_strength: 0.0,
        depth_map_path: None,
        lens_filter_type: "none".to_string(),
        lens_filter_strength: 0,
        output_path: out.to_string_lossy().to_string(),
        thumb_path: thumb.to_string_lossy().to_string(),
        jpeg_quality: 94,
        max_long_edge: None,
        aspect_ratio: Some(4.0 / 3.0),
        date_stamp_text: None,
        date_stamp_style: "quartz".to_string(),
        date_stamp_color: "amber".to_string(),
    })
    .expect("double exposure render");
    assert_eq!((res.width, res.height), (160, 120));

    let session = EditSession::open(
        neg1.to_string_lossy().to_string(),
        Some(neg2.to_string_lossy().to_string()),
        "portrait400".to_string(),
        512,
        None,
        Some(4.0 / 3.0),
        "none".to_string(),
        0,
        None,
        "quartz".to_string(),
        "amber".to_string(),
    )
    .expect("double exposure edit session");
    let dark = session.render_preview(-1.0, 0.0, 0.0);
    let bright = session.render_preview(1.0, 0.0, 0.0);
    let mean = |f: &PreviewFrame| -> f32 {
        f.rgba_bytes.as_chunks::<4>().0.iter().map(|p| p[0] as f32).sum::<f32>() / (f.width * f.height) as f32
    };
    assert!(mean(&bright) > mean(&dark), "EV roulette must remain monotonic on double exposures");

    let _ = std::fs::remove_file(&neg1);
    let _ = std::fs::remove_file(&neg2);
    let _ = std::fs::remove_file(&out);
    let _ = std::fs::remove_file(&thumb);
}

#[test]
fn non_finite_ev_and_flash_are_sanitized() {
    let (spec, luts) = film::get_film("portrait400").unwrap();
    let img = LinearImage::from_srgb8(16, 16, vec![128u8; 16 * 16 * 3]);
    let base = render_linear_image_with_flash(&img, spec, luts, 0.0, 0.0, None, 7);
    let nan_ev = render_linear_image_with_flash(&img, spec, luts, f32::NAN, f32::NAN, None, 7);
    let inf_ev = render_linear_image_with_flash(&img, spec, luts, f32::INFINITY, f32::NEG_INFINITY, None, 7);
    assert_eq!(base, nan_ev, "NaN EV/flash must sanitize to 0.0 rather than turning output black");
    assert_eq!(base, inf_ev, "Inf EV/flash must sanitize to 0.0");
}

#[test]
fn malformed_and_empty_jpegs_return_decode_error() {
    assert!(decode_negative_bytes(&[], None).is_err());
    assert!(decode_negative_bytes(b"not a jpeg", None).is_err());
    assert!(decode_negative_bytes(&[0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x05], None).is_err());
}

#[test]
fn boundary_and_zero_dimensions_do_not_panic() {
    let (spec, luts) = film::get_film("cine800t").unwrap();
    let zero = LinearImage::from_srgb8(0, 10, Vec::new());
    assert!(render_owned_image(zero, spec, luts, 0.0, 1).is_empty());

    for (w, h) in [(1usize, 1usize), (1, 32), (32, 1), (17, 13)] {
        let neg = LinearImage::from_srgb8(w, h, vec![120u8; w * h * 3]);
        let out = render_linear_image_with_flash(&neg, spec, luts, 0.0, 0.5, None, 42);
        assert_eq!(out.len(), w * h * 3);
    }
}

#[test]
fn invalid_film_and_missing_depth_map_return_error() {
    let tmp = std::env::temp_dir().join("potato_neg_test_missing_depth.jpg");
    Encoder::new_file(&tmp, 90)
        .unwrap()
        .encode(&vec![128u8; 32 * 24 * 3], 32, 24, ColorType::Rgb)
        .unwrap();
    let out = std::env::temp_dir().join("potato_neg_test_missing_depth_out.jpg");

    let bad_film = render(RenderRequest {
        negative_path: tmp.to_string_lossy().to_string(),
        second_negative_path: None,
        film_id: "does_not_exist".to_string(),
        edit_ev: 0.0,
        edit_wb: 0.0,
        flash_strength: 0.0,
        depth_map_path: None,
        lens_filter_type: "none".to_string(),
        lens_filter_strength: 0,
        output_path: out.to_string_lossy().to_string(),
        thumb_path: String::new(),
        jpeg_quality: 90,
        max_long_edge: None,
        aspect_ratio: None,
        date_stamp_text: None,
        date_stamp_style: "quartz".to_string(),
        date_stamp_color: "amber".to_string(),
    });
    assert!(matches!(bad_film, Err(PotatoError::InvalidFilm(_))));

    let bad_depth = EditSession::open(
        tmp.to_string_lossy().to_string(),
        None,
        "portrait400".to_string(),
        320,
        Some("Z:\\definitely_missing_depth.bin".to_string()),
        None,
        "none".to_string(),
        0,
        None,
        "quartz".to_string(),
        "amber".to_string(),
    );
    assert!(bad_depth.is_err());

    let bad_render_depth = render(RenderRequest {
        negative_path: tmp.to_string_lossy().to_string(),
        second_negative_path: None,
        film_id: "portrait400".to_string(),
        edit_ev: 0.0,
        edit_wb: 0.0,
        flash_strength: 0.6,
        depth_map_path: Some("Z:\\definitely_missing_depth.bin".to_string()),
        lens_filter_type: "none".to_string(),
        lens_filter_strength: 0,
        output_path: out.to_string_lossy().to_string(),
        thumb_path: String::new(),
        jpeg_quality: 90,
        max_long_edge: None,
        aspect_ratio: None,
        date_stamp_text: None,
        date_stamp_style: "quartz".to_string(),
        date_stamp_color: "amber".to_string(),
    });
    assert!(bad_render_depth.is_err());

    let _ = std::fs::remove_file(&tmp);
    let _ = std::fs::remove_file(&out);
}

#[test]
fn endura_print_finish_builds_and_renders_valid_output() {
    let stock_toml = include_str!("../../../films/portrait-400.toml").replace("finish = \"frontier\"", "finish = \"endura\"");
    let finish_toml = include_str!("../../../films/finishes/endura.toml");
    let stock: crate::emulsion::StockSpec = toml::from_str(&stock_toml).unwrap();
    let finish: crate::emulsion::FinishSpec = toml::from_str(finish_toml).unwrap();
    let model = crate::emulsion::FilmModel::build(&stock, &finish).expect("endura print finish must build");
    let rgb = model.render_scene([MID_GREY, MID_GREY, MID_GREY]);
    assert!(rgb.iter().all(|v| v.is_finite() && (0.0..=1.0).contains(v)));
}

#[test]
fn crop_center_aspect_ignores_non_finite_and_negative_ratios() {
    let img = LinearImage::from_srgb8(100, 80, vec![90u8; 100 * 80 * 3]);
    for bad in [f32::NAN, f32::INFINITY, f32::NEG_INFINITY, 0.0, -1.5] {
        let out = crop_center_aspect(img.clone(), Some(bad));
        assert_eq!((out.width, out.height), (100, 80));
    }
}

// ------------------------------------------------------------------ Milestone 3: 6 New Stocks Color Science Cross-Checks

fn eval_neutral_lab(film_id: &str, ev: f32) -> [f32; 3] {
    let (_, luts) = film::get_film(film_id).unwrap();
    let e = MID_GREY * 2f32.powf(ev);
    let lin = luts.model.render_scene([e, e, e]);
    srgb_to_lab([linear_to_srgb(lin[0]), linear_to_srgb(lin[1]), linear_to_srgb(lin[2])])
}

fn eval_patch_lab(film_id: &str, srgb8: [u8; 3]) -> [f32; 3] {
    let (_, luts) = film::get_film(film_id).unwrap();
    let cam = [
        srgb_to_linear(srgb8[0] as f32 / 255.0),
        srgb_to_linear(srgb8[1] as f32 / 255.0),
        srgb_to_linear(srgb8[2] as f32 / 255.0),
    ];
    let lin = luts.model.render_scene(cam);
    srgb_to_lab([linear_to_srgb(lin[0]), linear_to_srgb(lin[1]), linear_to_srgb(lin[2])])
}

fn midtone_contrast_l(film_id: &str) -> f32 {
    eval_neutral_lab(film_id, 1.0)[0] - eval_neutral_lab(film_id, -1.0)[0]
}

fn lab_chroma(lab: [f32; 3]) -> f32 {
    (lab[1] * lab[1] + lab[2] * lab[2]).sqrt()
}

/// Measures mean RGB delta (`halo_ring - far_dark_corner`) around a >+2.5 EV specular disk on a dark field.
fn measure_spatial_halation_spill(film_id: &str) -> [f32; 3] {
    let (spec, luts) = film::get_film(film_id).unwrap();
    let (w, h) = (160usize, 160usize);
    let bg_fp = (0.04 * LINEAR_FP_ONE).round() as u16;
    // +4.5 EV specular (0.18 * 2^4.5 = 4.07) well above +2.5 EV halation threshold
    let spec_fp = (4.0 * LINEAR_FP_ONE).round() as u16;
    let mut fp = vec![bg_fp; w * h * 3];
    let cx = (w / 2) as f32;
    let cy = (h / 2) as f32;
    for y in 0..h {
        for x in 0..w {
            let r2 = (x as f32 - cx).powi(2) + (y as f32 - cy).powi(2);
            if r2 <= 8.0 * 8.0 {
                let i = (y * w + x) * 3;
                fp[i..i + 3].copy_from_slice(&[spec_fp, spec_fp, spec_fp]);
            }
        }
    }
    let img = LinearImage::from_fp16(w, h, fp, true);
    let out = render_linear_image(&img, spec, luts, 0.0, 2026);

    let mut ring_sum = [0.0f64; 3];
    let mut ring_n = 0usize;
    let mut bg_sum = [0.0f64; 3];
    let mut bg_n = 0usize;
    for y in 8..(h - 8) {
        for x in 8..(w - 8) {
            let r = ((x as f32 - cx).powi(2) + (y as f32 - cy).powi(2)).sqrt();
            let i = (y * w + x) * 3;
            if (9.5..=14.0).contains(&r) {
                for c in 0..3 {
                    ring_sum[c] += out[i + c] as f64;
                }
                ring_n += 1;
            } else if r >= 48.0 {
                for c in 0..3 {
                    bg_sum[c] += out[i + c] as f64;
                }
                bg_n += 1;
            }
        }
    }
    [
        (ring_sum[0] / ring_n as f64 - bg_sum[0] / bg_n as f64) as f32,
        (ring_sum[1] / ring_n as f64 - bg_sum[1] / bg_n as f64) as f32,
        (ring_sum[2] / ring_n as f64 - bg_sum[2] / bg_n as f64) as f32,
    ]
}

#[test]
fn cinema250d_uses_2383_print_with_warm_highlights_cool_shadows_and_cinema_contrast() {
    let (spec, luts) = film::get_film("cinema250d").unwrap();
    assert_eq!(spec.finish, "print_2383");
    assert_eq!(luts.model.kind, StockKind::ColorNegative);

    let mid = eval_neutral_lab("cinema250d", 0.0);
    assert!(
        lab_chroma(mid) < 8.5,
        "cinema250d mid-grey must stay calibrated neutral, got Lab={mid:?}"
    );

    let c250_contrast = midtone_contrast_l("cinema250d");
    let p400_contrast = midtone_contrast_l("portrait400");
    assert!(
        c250_contrast > p400_contrast + 5.0,
        "2383 print contrast ({c250_contrast:.1}) should exceed Portra 400 ({p400_contrast:.1})"
    );

    let hi = eval_neutral_lab("cinema250d", 2.0);
    let sh = eval_neutral_lab("cinema250d", -2.0);
    assert!(hi[2] > 0.5, "cinema250d +2 EV highlights should shift warm/golden (b* > 0), got Lab={hi:?}");
    assert!(
        sh[2] < -0.5 || sh[1] < -0.5,
        "cinema250d -2 EV shadows should shift cool/teal (b* < 0 or a* < 0), got Lab={sh:?}"
    );
}

#[test]
fn pastel400_models_fourth_layer_soft_contrast_clean_skin_and_cool_mint_greens() {
    let (spec, _) = film::get_film("pastel400").unwrap();
    let red_lobes = &spec.sensitivity.as_ref().unwrap().red;
    assert!(
        red_lobes.iter().any(|l| (500.0..=520.0).contains(&l[0]) && l[2] < 0.0),
        "pastel400 should model 4th-layer negative inhibition lobe on red around 500-520 nm: {red_lobes:?}"
    );

    let pastel_c = midtone_contrast_l("pastel400");
    let sup_c = midtone_contrast_l("superior400");
    assert!(
        pastel_c < sup_c,
        "pastel400 midtone contrast ({pastel_c:.1}) should be softer than superior400 ({sup_c:.1})"
    );

    // ColorChecker Light Skin [194, 150, 130] & Dark Skin [115, 82, 68]: cleaner/less-amber than gold200
    for (label, patch) in [("Light Skin", [194, 150, 130]), ("Dark Skin", [115, 82, 68])] {
        let p_skin = eval_patch_lab("pastel400", patch);
        let g_skin = eval_patch_lab("gold200", patch);
        let portra_skin = eval_patch_lab("portrait400", patch);
        assert!(
            p_skin[2] < g_skin[2],
            "{label}: pastel400 (b*={:.1}) should be less amber/yellow than gold200 (b*={:.1})",
            p_skin[2],
            g_skin[2]
        );
        let dist_portra = ((p_skin[0] - portra_skin[0]).powi(2)
            + (p_skin[1] - portra_skin[1]).powi(2)
            + (p_skin[2] - portra_skin[2]).powi(2))
        .sqrt();
        assert!(
            dist_portra > 0.5,
            "{label}: pastel400 skin rendering should be distinct from portrait400 (ΔE={dist_portra:.2})"
        );
    }

    // ColorChecker Foliage [87, 108, 67] & Bluish Green [103, 189, 170]: cooler/minter vs portrait400
    let p_fol = eval_patch_lab("pastel400", [87, 108, 67]);
    let portra_fol = eval_patch_lab("portrait400", [87, 108, 67]);
    let p_mint = eval_patch_lab("pastel400", [103, 189, 170]);
    let portra_mint = eval_patch_lab("portrait400", [103, 189, 170]);
    assert!(
        p_fol[2] < portra_fol[2] && p_mint[2] < portra_mint[2],
        "pastel400 greens should shift cooler/minter (lower b*) than portrait400: fol {:?} vs {:?}, mint {:?} vs {:?}",
        p_fol,
        portra_fol,
        p_mint,
        portra_mint
    );
}

#[test]
fn chrome64_slide_delivers_deep_blacks_crimson_reds_and_restrained_greens() {
    let (_, luts) = film::get_film("chrome64").unwrap();
    assert_eq!(luts.model.kind, StockKind::Slide);

    let c64_contrast = midtone_contrast_l("chrome64");
    let c100_contrast = midtone_contrast_l("chrome100");
    let p400_contrast = midtone_contrast_l("portrait400");
    assert!(
        c64_contrast > c100_contrast && c64_contrast > p400_contrast,
        "chrome64 contrast ({c64_contrast:.1}) should exceed chrome100 ({c100_contrast:.1}) and portrait400 ({p400_contrast:.1})"
    );

    let c64_hi_sep = eval_neutral_lab("chrome64", 3.5)[0] - eval_neutral_lab("chrome64", 2.0)[0];
    let p400_hi_sep = eval_neutral_lab("portrait400", 3.5)[0] - eval_neutral_lab("portrait400", 2.0)[0];
    assert!(
        c64_hi_sep < p400_hi_sep,
        "chrome64 slide highlight latitude (+2..+3.5 EV ΔL*={c64_hi_sep:.2}) should be tighter than portrait400 ({p400_hi_sep:.2})"
    );

    let c64_blk = eval_neutral_lab("chrome64", -3.0)[0];
    let c100_blk = eval_neutral_lab("chrome100", -3.0)[0];
    assert!(
        c64_blk < c100_blk,
        "chrome64 -3 EV blacks (L*={c64_blk:.2}) should be deeper than chrome100 (L*={c100_blk:.2})"
    );

    // Richer, deeper crimson ColorChecker Red [175, 54, 60] than chrome100
    let c64_red = eval_patch_lab("chrome64", [175, 54, 60]);
    let c100_red = eval_patch_lab("chrome100", [175, 54, 60]);
    assert!(
        c64_red[1] > c100_red[1] && c64_red[0] <= c100_red[0] + 1.0,
        "chrome64 Red should be deeper/more crimson than chrome100: c64={c64_red:?} vs c100={c100_red:?}"
    );

    // Restrained greens vs vista50 (Velvia 50)
    let c64_grn = eval_patch_lab("chrome64", [70, 148, 73]);
    let v50_grn = eval_patch_lab("vista50", [70, 148, 73]);
    assert!(
        lab_chroma(c64_grn) < lab_chroma(v50_grn),
        "chrome64 Green chroma ({:.1}) should be more restrained than vista50 ({:.1})",
        lab_chroma(c64_grn),
        lab_chroma(v50_grn)
    );
}

#[test]
fn cine400d_daylight_latitude_and_spatial_crimson_halation() {
    let mid_400d = eval_neutral_lab("cine400d", 0.0);
    let mid_800t = eval_neutral_lab("cine800t", 0.0);
    assert!(
        mid_400d[2] > mid_800t[2] + 4.0,
        "cine400d (daylight b*={:.1}) should be noticeably warmer at mid-grey than cine800t (tungsten b*={:.1})",
        mid_400d[2],
        mid_800t[2]
    );

    let hi_sep = eval_neutral_lab("cine400d", 3.5)[0] - eval_neutral_lab("cine400d", 2.0)[0];
    assert!(
        hi_sep > 2.0,
        "cine400d should preserve highlight separation between +2.0 and +3.5 EV, got ΔL*={hi_sep:.2}"
    );

    let spill = measure_spatial_halation_spill("cine400d");
    assert!(
        spill[0] > 4.0 && spill[0] > spill[1] && spill[1] > spill[2],
        "cine400d HDR specular must cast red-dominant halation spill (ΔR > ΔG > ΔB), got {spill:?}"
    );
}

#[test]
fn monocine250_silver_monochrome_contrast_and_fine_grain() {
    let (spec250, luts250) = film::get_film("monocine250").unwrap();
    let (spec400, _) = film::get_film("mono400").unwrap();
    assert_eq!(luts250.model.kind, StockKind::BlackWhite);

    for patch in [[175, 54, 60], [70, 148, 73], [56, 61, 150], [122, 122, 121]] {
        let lab = eval_patch_lab("monocine250", patch);
        assert!(
            lab_chroma(lab) < 2.5,
            "monocine250 output must be neutral/silver-warm monochrome (C* < 2.5), got {lab:?}"
        );
    }

    let c250 = midtone_contrast_l("monocine250");
    let c_pan = midtone_contrast_l("monopan400");
    assert!(
        c250 > c_pan,
        "monocine250 midtone contrast ({c250:.1}) should exceed monopan400 ({c_pan:.1})"
    );

    let blk250 = eval_neutral_lab("monocine250", -2.0)[0];
    let blk_pan = eval_neutral_lab("monopan400", -2.0)[0];
    assert!(
        blk250 < blk_pan,
        "monocine250 -2 EV shadows (L*={blk250:.2}) should be deeper than monopan400 (L*={blk_pan:.2})"
    );

    assert!(
        spec250.grain.amount < spec400.grain.amount,
        "monocine250 grain ({:.2}) should be finer than mono400 ({:.2})",
        spec250.grain.amount,
        spec400.grain.amount
    );
}

#[test]
fn ember200_unmasked_contrast_bold_hues_and_spatial_halation() {
    let (spec, _) = film::get_film("ember200").unwrap();
    assert_eq!(spec.dyes.as_ref().unwrap().mask, 0.0, "ember200 must be unmasked (dyes.mask == 0.0)");

    let e_contrast = midtone_contrast_l("ember200");
    let g_contrast = midtone_contrast_l("gold200");
    let u_contrast = midtone_contrast_l("ultra400");
    assert!(
        e_contrast > g_contrast && e_contrast > u_contrast,
        "ember200 contrast ({e_contrast:.1}) should exceed gold200 ({g_contrast:.1}) and ultra400 ({u_contrast:.1})"
    );

    let e_hi_sep = eval_neutral_lab("ember200", 3.5)[0] - eval_neutral_lab("ember200", 2.0)[0];
    let p_hi_sep = eval_neutral_lab("portrait400", 3.5)[0] - eval_neutral_lab("portrait400", 2.0)[0];
    assert!(
        e_hi_sep < p_hi_sep,
        "ember200 highlight shoulder (+2..+3.5 EV ΔL*={e_hi_sep:.2}) should be tighter than portrait400 ({p_hi_sep:.2})"
    );

    // Bold orange-red and emerald-green color response
    let orange = eval_patch_lab("ember200", [214, 126, 44]);
    let green = eval_patch_lab("ember200", [70, 148, 73]);
    assert!(
        orange[1] > 18.0 && orange[2] > 35.0,
        "ember200 ColorChecker Orange should render bold orange-red, got Lab={orange:?}"
    );
    assert!(
        green[1] < -25.0 && lab_chroma(green) > 35.0,
        "ember200 ColorChecker Green should render bold emerald-green, got Lab={green:?}"
    );

    let spill = measure_spatial_halation_spill("ember200");
    assert!(
        spill[0] > 3.0 && spill[0] > spill[1] && spill[1] > spill[2],
        "ember200 HDR specular must cast red-dominant halation spill (ΔR > ΔG > ΔB), got {spill:?}"
    );
}

// ------------------------------------------------------------------ White Balance (Temperature)

#[test]
fn white_balance_zero_and_non_finite_are_bit_identical_to_baseline() {
    let (spec, luts) = film::get_film("portrait400").unwrap();
    let (w, h) = (96usize, 72usize);
    let mut px = vec![0u8; w * h * 3];
    for y in 0..h {
        for x in 0..w {
            let i = (y * w + x) * 3;
            px[i] = ((x * 3 + 17) % 256) as u8;
            px[i + 1] = ((y * 3 + 53) % 256) as u8;
            px[i + 2] = (((x + y) * 2 + 91) % 256) as u8;
        }
    }
    let img = LinearImage::from_srgb8(w, h, px);
    let base = render_linear_image(&img, spec, luts, 0.33, 4242);
    let wb_zero = render_linear_image_with_wb(&img, spec, luts, 0.33, 0.0, 0.0, None, 4242);
    let wb_nan = render_linear_image_with_wb(&img, spec, luts, 0.33, f32::NAN, 0.0, None, 4242);
    let wb_inf = render_linear_image_with_wb(&img, spec, luts, 0.33, f32::INFINITY, 0.0, None, 4242);
    let wb_ninf = render_linear_image_with_wb(&img, spec, luts, 0.33, f32::NEG_INFINITY, 0.0, None, 4242);
    let owned_wb_zero = render_owned_image_with_wb(img, None, spec, luts, 0.33, 0.0, 0.0, None, 4242);

    assert_eq!(base, wb_zero, "edit_wb = 0.0 must be bit-for-bit identical to baseline");
    assert_eq!(base, wb_nan, "NaN edit_wb must sanitize to 0.0 bit-for-bit");
    assert_eq!(base, wb_inf, "+Inf edit_wb must sanitize to 0.0 bit-for-bit");
    assert_eq!(base, wb_ninf, "-Inf edit_wb must sanitize to 0.0 bit-for-bit");
    assert_eq!(base, owned_wb_zero, "owned in-place render with edit_wb = 0.0 must match baseline bit-for-bit");
}

#[test]
fn white_balance_shifts_neutral_grey_temperature_while_preserving_lightness() {
    let (spec, luts) = film::get_film("portrait400").unwrap();
    let (w, h) = (64usize, 64usize);
    let mid_fp = (MID_GREY * LINEAR_FP_ONE).round() as u16;
    let grey = LinearImage::from_fp16(w, h, vec![mid_fp; w * h * 3], true);

    let mean_lab = |rgb: &[u8]| -> [f32; 3] {
        let mut sum = [0.0f64; 3];
        let mut n = 0usize;
        // Sample center region to avoid vignette edge falloff
        for y in (h / 4)..(3 * h / 4) {
            for x in (w / 4)..(3 * w / 4) {
                let i = (y * w + x) * 3;
                sum[0] += rgb[i] as f64 / 255.0;
                sum[1] += rgb[i + 1] as f64 / 255.0;
                sum[2] += rgb[i + 2] as f64 / 255.0;
                n += 1;
            }
        }
        srgb_to_lab([(sum[0] / n as f64) as f32, (sum[1] / n as f64) as f32, (sum[2] / n as f64) as f32])
    };

    let cool = mean_lab(&render_linear_image_with_wb(&grey, spec, luts, 0.0, -70.0, 0.0, None, 101));
    let neutral = mean_lab(&render_linear_image_with_wb(&grey, spec, luts, 0.0, 0.0, 0.0, None, 101));
    let warm = mean_lab(&render_linear_image_with_wb(&grey, spec, luts, 0.0, 70.0, 0.0, None, 101));

    assert!(
        warm[2] > neutral[2] + 8.0,
        "positive WB must warm neutral grey (higher Lab b*): warm={warm:?} vs neutral={neutral:?}"
    );
    assert!(
        cool[2] < neutral[2] - 8.0,
        "negative WB must cool neutral grey (lower Lab b*): cool={cool:?} vs neutral={neutral:?}"
    );
    assert!(
        (warm[0] - neutral[0]).abs() < 3.0 && (cool[0] - neutral[0]).abs() < 3.0,
        "luminance-preserving WB must keep Lab L* stable: cool={cool:?}, neutral={neutral:?}, warm={warm:?}"
    );

    // Also verify EditSession::render_preview exposes edit_wb interactively
    let dir = std::env::temp_dir();
    let neg_path = dir.join("potato_wb_session_test.jpg");
    Encoder::new_file(&neg_path, 98)
        .unwrap()
        .encode(&vec![128u8; 64 * 48 * 3], 64, 48, ColorType::Rgb)
        .unwrap();
    let session = EditSession::open(
        neg_path.to_string_lossy().to_string(),
        None,
        "portrait400".to_string(),
        256,
        None,
        None,
        "none".to_string(),
        0,
        None,
        "quartz".to_string(),
        "amber".to_string(),
    )
    .expect("open session");
    let p_cool = session.render_preview(0.0, -80.0, 0.0);
    let p_zero = session.render_preview(0.0, 0.0, 0.0);
    let p_warm = session.render_preview(0.0, 80.0, 0.0);
    let _ = std::fs::remove_file(&neg_path);

    let mean_rb_diff = |f: &PreviewFrame| -> f32 {
        let pixels = f.rgba_bytes.as_chunks::<4>().0;
        pixels.iter().map(|p| p[0] as f32 - p[2] as f32).sum::<f32>() / pixels.len() as f32
    };
    assert!(
        mean_rb_diff(&p_cool) < mean_rb_diff(&p_zero) && mean_rb_diff(&p_zero) < mean_rb_diff(&p_warm),
        "EditSession preview R-B must grow monotonically with WB: cool={:.1}, zero={:.1}, warm={:.1}",
        mean_rb_diff(&p_cool),
        mean_rb_diff(&p_zero),
        mean_rb_diff(&p_warm)
    );
}

#[test]
fn white_balance_acts_as_optical_color_filter_on_bw_stock() {
    let (spec, luts) = film::get_film("mono400").unwrap();
    let (w, h) = (64usize, 32usize);
    // Left half: saturated red patch; right half: saturated blue patch
    let mut fp = vec![0u16; w * h * 3];
    let red_fp = [
        (0.55 * LINEAR_FP_ONE).round() as u16,
        (0.05 * LINEAR_FP_ONE).round() as u16,
        (0.05 * LINEAR_FP_ONE).round() as u16,
    ];
    let blue_fp = [
        (0.05 * LINEAR_FP_ONE).round() as u16,
        (0.08 * LINEAR_FP_ONE).round() as u16,
        (0.55 * LINEAR_FP_ONE).round() as u16,
    ];
    for y in 0..h {
        for x in 0..w {
            let i = (y * w + x) * 3;
            if x < w / 2 {
                fp[i..i + 3].copy_from_slice(&red_fp);
            } else {
                fp[i..i + 3].copy_from_slice(&blue_fp);
            }
        }
    }
    let img = LinearImage::from_fp16(w, h, fp, true);

    let patch_luma = |rgb: &[u8], x_range: std::ops::Range<usize>| -> f32 {
        let mut sum = 0.0f64;
        let mut n = 0usize;
        for y in 8..(h - 8) {
            for x in x_range.clone() {
                let i = (y * w + x) * 3;
                sum += 0.2126 * rgb[i] as f64 + 0.7152 * rgb[i + 1] as f64 + 0.0722 * rgb[i + 2] as f64;
                n += 1;
            }
        }
        (sum / n as f64) as f32
    };

    let cool = render_linear_image_with_wb(&img, spec, luts, 0.0, -80.0, 0.0, None, 55);
    let base = render_linear_image_with_wb(&img, spec, luts, 0.0, 0.0, 0.0, None, 55);
    let warm = render_linear_image_with_wb(&img, spec, luts, 0.0, 80.0, 0.0, None, 55);

    let red_cool = patch_luma(&cool, 6..26);
    let red_base = patch_luma(&base, 6..26);
    let red_warm = patch_luma(&warm, 6..26);

    let blue_cool = patch_luma(&cool, 38..58);
    let blue_base = patch_luma(&base, 38..58);
    let blue_warm = patch_luma(&warm, 38..58);

    // Warm WB acts like an orange/red optical filter: brightens red, darkens blue
    assert!(
        red_warm > red_base + 5.0 && blue_warm < blue_base - 5.0,
        "warm WB on mono400 should brighten red ({red_base:.1}->{red_warm:.1}) and darken blue ({blue_base:.1}->{blue_warm:.1})"
    );
    // Cool WB acts like a blue optical filter: brightens blue, darkens red
    assert!(
        blue_cool > blue_base + 5.0 && red_cool < red_base - 5.0,
        "cool WB on mono400 should brighten blue ({blue_base:.1}->{blue_cool:.1}) and darken red ({red_base:.1}->{red_cool:.1})"
    );
}

#[test]
fn optical_lens_filter_none_is_exact_identity() {
    let (spec, luts) = film::get_film("portrait400").unwrap();
    let img = LinearImage::from_srgb8(96, 72, vec![128u8; 96 * 72 * 3]);
    let base = render_linear_image(&img, spec, luts, 0.0, 99);
    let none_id = render_linear_image_full(
        &img,
        spec,
        luts,
        0.0,
        0.0,
        0.0,
        None,
        LensFilterSpec::from_raw("none", 3),
        99,
    );
    let zero_grade = render_linear_image_full(
        &img,
        spec,
        luts,
        0.0,
        0.0,
        0.0,
        None,
        LensFilterSpec::from_raw("black_mist", 0),
        99,
    );
    assert_eq!(base, none_id, "LensFilterKind::None must be exact identity");
    assert_eq!(base, zero_grade, "grade 0 must be exact identity");
}

#[test]
fn black_mist_vs_white_mist_blooms_highlights_and_respects_shadow_character() {
    let (spec, luts) = film::get_film("portrait400").unwrap();
    let (w, h) = (160usize, 120usize);
    // Dark background (18) with a bright lamp spot (255) at center (80, 60)
    let mut srgb = vec![18u8; w * h * 3];
    for y in 52..68 {
        for x in 72..88 {
            let i = (y * w + x) * 3;
            srgb[i..i + 3].copy_from_slice(&[255, 250, 240]);
        }
    }
    let img = LinearImage::from_srgb8(w, h, srgb);

    let base = render_linear_image(&img, spec, luts, 0.0, 11);
    let bm = render_linear_image_full(
        &img,
        spec,
        luts,
        0.0,
        0.0,
        0.0,
        None,
        LensFilterSpec { kind: LensFilterKind::BlackMist, grade: 3 },
        11,
    );
    let wm = render_linear_image_full(
        &img,
        spec,
        luts,
        0.0,
        0.0,
        0.0,
        None,
        LensFilterSpec { kind: LensFilterKind::WhiteMist, grade: 3 },
        11,
    );

    let region_luma = |buf: &[u8], xs: std::ops::Range<usize>, ys: std::ops::Range<usize>| -> f32 {
        let mut sum = 0.0f64;
        let mut n = 0usize;
        for y in ys {
            for x in xs.clone() {
                let i = (y * w + x) * 3;
                sum += 0.2126 * buf[i] as f64 + 0.7152 * buf[i + 1] as f64 + 0.0722 * buf[i + 2] as f64;
                n += 1;
            }
        }
        (sum / n as f64) as f32
    };

    // Halo ring right outside the lamp (x=90..98, y=56..64)
    let halo_base = region_luma(&base, 90..98, 56..64);
    let halo_bm = region_luma(&bm, 90..98, 56..64);
    let halo_wm = region_luma(&wm, 90..98, 56..64);
    assert!(
        halo_bm > halo_base + 4.0 && halo_wm > halo_base + 8.0,
        "Mist filters must create visible highlight bloom around lamps: base={halo_base:.1}, bm={halo_bm:.1}, wm={halo_wm:.1}"
    );

    // Far dark corner (x=4..20, y=4..20): White Mist lifts shadow floor more than Black Mist
    let corner_base = region_luma(&base, 4..20, 4..20);
    let corner_bm = region_luma(&bm, 4..20, 4..20);
    let corner_wm = region_luma(&wm, 4..20, 4..20);
    assert!(
        corner_wm > corner_bm + 1.5 && (corner_bm - corner_base).abs() < 4.0,
        "Black Mist should preserve deep shadows while White Mist lifts shadow veil: base={corner_base:.1}, bm={corner_bm:.1}, wm={corner_wm:.1}"
    );
}

#[test]
fn glare_filter_creates_horizontal_anamorphic_streak() {
    let (spec, luts) = film::get_film("portrait400").unwrap();
    let (w, h) = (180usize, 120usize);
    // Dark night scene with a small specular point light at center (90, 60)
    let mut srgb = vec![14u8; w * h * 3];
    for y in 57..63 {
        for x in 87..93 {
            let i = (y * w + x) * 3;
            srgb[i..i + 3].copy_from_slice(&[255, 255, 255]);
        }
    }
    let img = LinearImage::from_srgb8(w, h, srgb);
    let out = render_linear_image_full(
        &img,
        spec,
        luts,
        0.0,
        0.0,
        0.0,
        None,
        LensFilterSpec { kind: LensFilterKind::Glare, grade: 3 },
        21,
    );

    let luma_at = |x: usize, y: usize| -> f32 {
        let i = (y * w + x) * 3;
        0.2126 * out[i] as f32 + 0.7152 * out[i + 1] as f32 + 0.0722 * out[i + 2] as f32
    };

    // Compare horizontal offset (+26px along x) vs equal vertical offset (+26px along y)
    let horiz = (luma_at(90 + 26, 60) + luma_at(90 - 26, 60)) * 0.5;
    let vert = (luma_at(90, 60 + 26) + luma_at(90, 60 - 26)) * 0.5;
    assert!(
        horiz > vert + 6.0,
        "Anamorphic Glare must streak horizontally far more than vertically: horiz={horiz:.1} vs vert={vert:.1}"
    );
}

#[test]
fn atmos_3d_filter_applies_stronger_haze_to_far_background_than_close_foreground() {
    let (spec, luts) = film::get_film("portrait400").unwrap();
    let (w, h) = (128usize, 96usize);
    // Uniform dark-mid scene (50) with left half close foreground (depth=235) and right half far background (depth=15)
    let img = LinearImage::from_srgb8(w, h, vec![50u8; w * h * 3]);
    let mut depth_bytes = vec![0u8; w * h];
    for y in 0..h {
        for x in 0..w {
            depth_bytes[y * w + x] = if x < w / 2 { 235 } else { 15 };
        }
    }
    let raw_depth = RawDepthMap::new(w, h, depth_bytes).unwrap();
    let geom = FlashGeometry::build(&img, false, Some(&raw_depth));

    let out = render_linear_image_full(
        &img,
        spec,
        luts,
        0.0,
        0.0,
        0.0,
        Some(geom),
        LensFilterSpec { kind: LensFilterKind::Atmos, grade: 3 },
        33,
    );

    let mean_luma = |xs: std::ops::Range<usize>| -> f32 {
        let mut sum = 0.0f64;
        let mut n = 0usize;
        for y in 16..(h - 16) {
            for x in xs.clone() {
                let i = (y * w + x) * 3;
                sum += 0.2126 * out[i] as f64 + 0.7152 * out[i + 1] as f64 + 0.0722 * out[i + 2] as f64;
                n += 1;
            }
        }
        (sum / n as f64) as f32
    };

    let fg = mean_luma(12..48);
    let bg = mean_luma(80..116);
    assert!(
        bg > fg + 12.0,
        "Atmos 3D mist must lift far background significantly more than close foreground: fg={fg:.1}, bg={bg:.1}"
    );
}

#[test]
fn edit_session_preserves_lens_filter_across_post_shot_ev_edits() {
    let dir = std::env::temp_dir();
    let neg_path = dir.join("potato_lens_session_test.jpg");
    let (w, h) = (96usize, 72usize);
    let mut src = vec![20u8; w * h * 3];
    for y in 30..42 {
        for x in 42..54 {
            let i = (y * w + x) * 3;
            src[i..i + 3].copy_from_slice(&[255, 255, 255]);
        }
    }
    Encoder::new_file(&neg_path, 96)
        .unwrap()
        .encode(&src, w as u16, h as u16, ColorType::Rgb)
        .unwrap();

    let s_off = EditSession::open(
        neg_path.to_string_lossy().to_string(),
        None,
        "portrait400".to_string(),
        256,
        None,
        None,
        "none".to_string(),
        0,
        None,
        "quartz".to_string(),
        "amber".to_string(),
    )
    .unwrap();
    let s_wm = EditSession::open(
        neg_path.to_string_lossy().to_string(),
        None,
        "portrait400".to_string(),
        256,
        None,
        None,
        "white_mist".to_string(),
        3,
        None,
        "quartz".to_string(),
        "amber".to_string(),
    )
    .unwrap();

    let f_off = s_off.render_preview(0.0, 0.0, 0.0);
    let f_wm = s_wm.render_preview(0.0, 0.0, 0.0);
    let _ = std::fs::remove_file(&neg_path);

    let mean_luma = |f: &PreviewFrame| -> f32 {
        let px = f.rgba_bytes.as_chunks::<4>().0;
        px.iter()
            .map(|p| 0.2126 * p[0] as f32 + 0.7152 * p[1] as f32 + 0.0722 * p[2] as f32)
            .sum::<f32>()
            / px.len() as f32
    };
    assert!(
        mean_luma(&f_wm) > mean_luma(&f_off) + 3.0,
        "EditSession must preserve capture-time White Mist lens filter: off={:.1}, wm={:.1}",
        mean_luma(&f_off),
        mean_luma(&f_wm)
    );
}

#[test]
fn date_stamp_spec_parsing_and_sanitization() {
    assert!(DateStampSpec::from_raw(None, "quartz", "amber").is_none());
    assert!(DateStampSpec::from_raw(Some("   "), "quartz", "amber").is_none());
    assert!(DateStampSpec::from_raw(Some("abc!@#"), "quartz", "amber").is_none());

    let q = DateStampSpec::from_raw(Some("2026/12/29  21:56"), "quartz", "amber").unwrap();
    assert_eq!(q.text, "2026/12/29  21:56");
    assert_eq!(q.style, DateStampStyle::Quartz);
    assert_eq!(q.color, DateStampColor::Amber);

    let p = DateStampSpec::from_raw(Some("2026/12/29  21:56"), "ccd_pixel", "yellow").unwrap();
    assert_eq!(p.style, DateStampStyle::CcdPixel);
    assert_eq!(p.color, DateStampColor::Yellow);

    let w = DateStampSpec::from_raw(Some("2026/12/29  21:56"), "unknown", "white").unwrap();
    assert_eq!(w.style, DateStampStyle::Quartz);
    assert_eq!(w.color, DateStampColor::White);
}

#[test]
fn date_stamp_is_localized_to_bottom_right_and_handles_all_presets_and_orientations() {
    let styles = [DateStampStyle::Quartz, DateStampStyle::CcdPixel];
    let colors = [DateStampColor::Amber, DateStampColor::Yellow, DateStampColor::White];
    let dims = [(800usize, 600usize), (600, 800), (512, 512), (480, 320)];

    for &(w, h) in &dims {
        for &style in &styles {
            for &color in &colors {
                let spec = DateStampSpec {
                    text: "2026/12/29  21:56".to_string(),
                    style,
                    color,
                };
                let mut rgb = vec![24u8; w * h * 3];
                apply_date_stamp_rgb(&mut rgb, w, h, &spec, 42);

                // Top-left quadrant must remain completely untouched
                for y in 0..(h / 2) {
                    for x in 0..(w / 2) {
                        let i = (y * w + x) * 3;
                        assert_eq!(&rgb[i..i + 3], &[24, 24, 24], "top-left pixel mutated for {style:?}/{color:?} at {w}x{h}");
                    }
                }

                // Bottom-right quadrant must have clearly visible warm/bright stamp pixels
                let mut lit_pixels = 0usize;
                for y in (h * 3 / 4)..h {
                    for x in (w / 2)..w {
                        let i = (y * w + x) * 3;
                        if rgb[i] > 120 || rgb[i + 1] > 120 {
                            lit_pixels += 1;
                        }
                    }
                }
                assert!(
                    lit_pixels > 40,
                    "expected visible stamped pixels in bottom-right for {style:?}/{color:?} at {w}x{h}, found {lit_pixels}"
                );
            }
        }
    }
}

#[test]
fn date_stamp_stays_vivid_amber_on_bw_film_and_preserved_in_edit_session() {
    let dir = std::env::temp_dir();
    let neg_path = dir.join("potato_datestamp_bw_neg.jpg");
    let out_path = dir.join("potato_datestamp_bw_out.jpg");
    let thumb_path = dir.join("potato_datestamp_bw_thumb.jpg");

    let (w, h) = (640usize, 480usize);
    Encoder::new_file(&neg_path, 95)
        .unwrap()
        .encode(&vec![32u8; w * h * 3], w as u16, h as u16, ColorType::Rgb)
        .unwrap();

    render(RenderRequest {
        negative_path: neg_path.to_string_lossy().to_string(),
        second_negative_path: None,
        film_id: "mono400".to_string(),
        edit_ev: 0.0,
        edit_wb: 0.0,
        flash_strength: 0.0,
        depth_map_path: None,
        lens_filter_type: "none".to_string(),
        lens_filter_strength: 0,
        output_path: out_path.to_string_lossy().to_string(),
        thumb_path: thumb_path.to_string_lossy().to_string(),
        jpeg_quality: 95,
        max_long_edge: None,
        aspect_ratio: None,
        date_stamp_text: Some("2026/12/29  21:56".to_string()),
        date_stamp_style: "quartz".to_string(),
        date_stamp_color: "amber".to_string(),
    })
    .expect("bw render with amber date stamp");

    // Verify full-res output and EditSession both retain vivid amber (R >> B) over B&W film
    let session = EditSession::open(
        neg_path.to_string_lossy().to_string(),
        None,
        "mono400".to_string(),
        640,
        None,
        None,
        "none".to_string(),
        0,
        Some("2026/12/29  21:56".to_string()),
        "quartz".to_string(),
        "amber".to_string(),
    )
    .expect("open edit session with date stamp");

    let frame_dark = session.render_preview(-1.5, 0.0, 0.0);
    let frame_bright = session.render_preview(1.5, 0.0, 0.0);

    let count_vivid_amber = |f: &PreviewFrame| -> usize {
        let mut n = 0usize;
        for y in (f.height as usize * 3 / 4)..(f.height as usize) {
            for x in (f.width as usize / 2)..(f.width as usize) {
                let i = (y * f.width as usize + x) * 4;
                let r = f.rgba_bytes[i] as i32;
                let g = f.rgba_bytes[i + 1] as i32;
                let b = f.rgba_bytes[i + 2] as i32;
                if r > 170 && (r - b) > 70 && g > 70 {
                    n += 1;
                }
            }
        }
        n
    };

    let n_dark = count_vivid_amber(&frame_dark);
    let n_bright = count_vivid_amber(&frame_bright);
    assert!(n_dark > 80, "expected vivid amber stamp on B&W at -1.5 EV, found {n_dark} px");
    assert!(n_bright > 80, "expected vivid amber stamp on B&W at +1.5 EV, found {n_bright} px");

    // Also verify RGBA helper doesn't modify alpha channel
    let mut rgba = vec![10u8; 256 * 256 * 4];
    for p in rgba.chunks_exact_mut(4) {
        p[3] = 255;
    }
    let spec = DateStampSpec::from_raw(Some("2026/12/29  21:56"), "ccd_pixel", "amber").unwrap();
    apply_date_stamp_rgba(&mut rgba, 256, 256, &spec, 9);
    assert!(rgba.chunks_exact(4).all(|p| p[3] == 255), "alpha channel must remain opaque");

    let _ = std::fs::remove_file(&neg_path);
    let _ = std::fs::remove_file(&out_path);
    let _ = std::fs::remove_file(&thumb_path);
}
