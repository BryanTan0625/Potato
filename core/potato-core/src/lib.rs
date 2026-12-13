//! Potato film engine (`potato-core`).
//!
//! Exposes the film catalog, 33^3 OpenGL preview LUTs, exposure math,
//! Ultra HDR / JPEG negative decoding, interactive `EditSession`, and zero-copy 50-200MP rendering via UniFFI.

uniffi::setup_scaffolding!();

pub mod color;
pub mod exposure;
pub mod film;
pub mod negative;
pub mod pipeline;

pub use film::{FilmInfo, PreviewLut};
pub use pipeline::{EditSession, PreviewFrame, RenderOutput, RenderRequest};

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum PotatoError {
    #[error("Unknown film id: {0}")]
    InvalidFilm(String),
    #[error("I/O error: {0}")]
    Io(String),
    #[error("Decode error: {0}")]
    Decode(String),
    #[error("Encode error: {0}")]
    Encode(String),
}

#[uniffi::export]
pub fn core_version() -> String {
    env!("CARGO_PKG_VERSION").to_string()
}

#[uniffi::export]
pub fn ev_to_ae_index(ev: f32, step: f32, min_index: i32, max_index: i32) -> i32 {
    exposure::ev_to_ae_index(ev, step, min_index, max_index)
}

#[uniffi::export]
pub fn snap_ev(ev: f32, step: f32) -> f32 {
    exposure::snap_ev(ev, step)
}

#[uniffi::export]
pub fn list_films() -> Vec<FilmInfo> {
    film::list_films()
}

#[uniffi::export]
pub fn film_preview_lut(film_id: String) -> Result<PreviewLut, PotatoError> {
    film::get_preview_lut(&film_id).ok_or(PotatoError::InvalidFilm(film_id))
}

#[uniffi::export]
pub fn render(req: RenderRequest) -> Result<RenderOutput, PotatoError> {
    pipeline::render_file(&req)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::color::{hdr_rolloff, linear_to_srgb, srgb_to_linear, LINEAR_FP_ONE};
    use crate::film::{FilmSpec, Lut3DFloat, LUT_DIM};
    use crate::negative::{decode_negative_bytes, resize_linear, LinearImage};
    use crate::pipeline::{render_linear_image, render_owned_image};
    use jpeg_encoder::{ColorType, Encoder};

    #[test]
    fn all_twelve_films_load_and_generate_valid_luts() {
        let films = list_films();
        assert_eq!(films.len(), 12);
        for f in &films {
            let preview = film_preview_lut(f.id.clone()).expect("preview lut");
            assert_eq!(preview.size as usize, LUT_DIM);
            assert_eq!(preview.rgba_bytes.len(), LUT_DIM * LUT_DIM * LUT_DIM * 4);
        }
    }

    #[test]
    fn identity_lut_roundtrips_within_delta_1() {
        let id_lut = Lut3DFloat::identity();
        let neutral_spec = FilmSpec {
            id: "identity".into(),
            name: "Identity".into(),
            iso: 100,
            kind: "test".into(),
            accent_hex: "#FFFFFF".into(),
            description: String::new(),
            tone: Default::default(),
            color: Default::default(),
            grain: Default::default(),
            halation: Default::default(),
            vignette: Default::default(),
        };

        let w = 16;
        let h = 16;
        let mut pixels = Vec::with_capacity(w * h * 3);
        let mut expected = Vec::with_capacity(w * h * 3);
        for y in 0..h {
            for x in 0..w {
                let sr = (x * 11) as u8;
                let sg = (y * 11) as u8;
                let sb = ((x + y) * 6) as u8;
                expected.extend_from_slice(&[sr, sg, sb]);
                pixels.push((srgb_to_linear(sr as f32 / 255.0) * LINEAR_FP_ONE + 0.5) as u16);
                pixels.push((srgb_to_linear(sg as f32 / 255.0) * LINEAR_FP_ONE + 0.5) as u16);
                pixels.push((srgb_to_linear(sb as f32 / 255.0) * LINEAR_FP_ONE + 0.5) as u16);
            }
        }
        let img = LinearImage::from_fp16(w, h, pixels, false);
        let rendered = render_linear_image(&img, &neutral_spec, &id_lut, 0.0, 42);
        for (a, b) in rendered.iter().zip(expected.iter()) {
            assert!((*a as i32 - *b as i32).abs() <= 1, "mismatch {a} vs {b}");
        }
    }

    #[test]
    fn inplace_srgb8_render_matches_non_consuming_render_bit_for_bit() {
        let (spec, lut) = film::get_film("cine800t").unwrap();
        let w = 200usize;
        let h = 150usize;
        let mut srgb = Vec::with_capacity(w * h * 3);
        for i in 0..(w * h) {
            srgb.push(((i * 7) % 256) as u8);
            srgb.push(((i * 13) % 256) as u8);
            srgb.push(((i * 23) % 256) as u8);
        }
        let img = LinearImage::from_srgb8(w, h, srgb);
        let expected = render_linear_image(&img, spec, lut, 0.66, 12345);
        let inplace = render_owned_image(img, spec, lut, 0.66, 12345);
        assert_eq!(expected, inplace);
    }

    #[test]
    fn rolloff_is_monotonic_and_bounded() {
        let mut prev = -1.0f32;
        for i in 0..=800 {
            let x = i as f32 * 0.01;
            let y = hdr_rolloff(x);
            assert!(y > prev, "not monotonic at {x}: {y} <= {prev}");
            assert!((0.0..=1.0).contains(&y), "out of [0,1] at {x}: {y}");
            prev = y;
        }
    }

    #[test]
    fn preview_lut_matches_pipeline_lut_nodes() {
        for f in list_films() {
            let (_, lut_f32) = film::get_film(&f.id).unwrap();
            let preview = film_preview_lut(f.id.clone()).unwrap();
            for (i, node) in lut_f32.nodes.iter().enumerate() {
                let er = (linear_to_srgb(node[0]) * 255.0 + 0.5).clamp(0.0, 255.0) as i32;
                let eg = (linear_to_srgb(node[1]) * 255.0 + 0.5).clamp(0.0, 255.0) as i32;
                let eb = (linear_to_srgb(node[2]) * 255.0 + 0.5).clamp(0.0, 255.0) as i32;
                assert_eq!(preview.rgba_bytes[i * 4] as i32, er);
                assert_eq!(preview.rgba_bytes[i * 4 + 1] as i32, eg);
                assert_eq!(preview.rgba_bytes[i * 4 + 2] as i32, eb);
            }
        }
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
    fn grain_statistics_are_scale_invariant_across_resolutions() {
        let (spec, lut) = film::get_film("mono400").unwrap();
        let mid_fp = (0.22 * LINEAR_FP_ONE) as u16;

        let low = LinearImage::from_fp16(300, 200, vec![mid_fp; 300 * 200 * 3], false);
        let high = LinearImage::from_fp16(900, 600, vec![mid_fp; 900 * 600 * 3], false);

        let low_rgb = render_linear_image(&low, spec, lut, 0.0, 777);
        let high_rgb = render_linear_image(&high, spec, lut, 0.0, 777);

        let high_lin = LinearImage::from_fp16(
            900,
            600,
            high_rgb.iter().map(|&v| v as u16 * 32).collect(),
            false,
        );
        let high_down = resize_linear(&high_lin, 300, 200);

        let std_dev = |vals: &[f32]| -> f32 {
            let mean = vals.iter().sum::<f32>() / vals.len() as f32;
            let var = vals.iter().map(|v| (v - mean).powi(2)).sum::<f32>() / vals.len() as f32;
            var.sqrt()
        };

        let low_luma: Vec<f32> = low_rgb.as_chunks::<3>().0.iter().map(|p| p[0] as f32).collect();
        let high_luma: Vec<f32> = (0..(300 * 200))
            .map(|i| high_down.read_linear_rgb(i)[0] * LINEAR_FP_ONE / 32.0)
            .collect();

        let sd_low = std_dev(&low_luma);
        let sd_high = std_dev(&high_luma);
        assert!(sd_low > 2.0, "grain should be visible: sd_low={sd_low}");
        let ratio = sd_high / sd_low;
        assert!(
            (0.70..=1.30).contains(&ratio),
            "grain amplitude should match across resolutions after downscale: low={sd_low:.2}, high={sd_high:.2}"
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
            "portrait400".to_string(),
            512,
        )
        .expect("open edit session");

        let dark = session.render_preview(-1.33);
        let zero = session.render_preview(0.0);
        let bright = session.render_preview(1.33);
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
                film_id: film.id.clone(),
                edit_ev: ev,
                output_path: out_path.to_string_lossy().to_string(),
                thumb_path: thumb_path.to_string_lossy().to_string(),
                jpeg_quality: 95,
                max_long_edge: None,
            })
            .expect("consecutive render failed");
            assert_eq!(res.width, w as u32);
            assert_eq!(res.height, h as u32);
        }

        let _ = std::fs::remove_file(&neg_path);
        let _ = std::fs::remove_file(&out_path);
        let _ = std::fs::remove_file(&thumb_path);
    }
}
