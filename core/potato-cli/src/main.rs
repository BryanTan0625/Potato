//! Desktop CLI for inspecting Potato film stocks, rendering photos,
//! generating multi-film contact sheets (with ColorChecker 24), rendering EV exposure ladders,
//! dumping characteristic H&D curves, and benchmarking 12MP/50MP/200MP render speeds.

use std::env;
use std::time::Instant;

use potato_core::color::{linear_to_srgb, srgb_to_linear, LINEAR_FP_ONE};
use potato_core::emulsion::MID_GREY;
use potato_core::film::{get_film, list_films};
use potato_core::flash::{FlashGeometry, RawDepthMap};
use potato_core::negative::{decode_negative_bytes, resize_linear, LinearImage};
use potato_core::pipeline::{encode_jpeg_file, render_linear_image, render_linear_image_with_flash};
use potato_core::{render, RenderRequest};

fn main() {
    let args: Vec<String> = env::args().skip(1).collect();
    if args.is_empty() {
        print_usage();
        std::process::exit(1);
    }

    let result = match args[0].as_str() {
        "-h" | "--help" => {
            print_usage();
            Ok(())
        }
        "list" => {
            for f in list_films() {
                println!(
                    "{:<15} | {:<15} | ISO {:<4} | {:<14} | {}",
                    f.id, f.name, f.iso, f.kind, f.description
                );
            }
            Ok(())
        }
        "render" => cmd_render(&args[1..]),
        "contact-sheet" => cmd_contact_sheet(&args[1..]),
        "exposure-ladder" => cmd_exposure_ladder(&args[1..]),
        "flash-ladder" => cmd_flash_ladder(&args[1..]),
        "curves" => cmd_curves(&args[1..]),
        "bench" => {
            cmd_bench();
            Ok(())
        }
        other => Err(format!("Unknown subcommand: {other}")),
    };

    if let Err(err) = result {
        eprintln!("Error: {err}");
        print_usage();
        std::process::exit(1);
    }
}

fn print_usage() {
    eprintln!(
        "Usage:
  potato-cli list
  potato-cli render <input.jpg> --film <id> [--ev <stops>] [--wb <-100..100>] [--flash <0..1>] [--depth <file.bin>] [--lens-filter <none|black_mist|white_mist|glare|atmos>] [--lens-strength <1|2|3>] [--ratio <a:b>] [--date-stamp <text>] [--date-style <quartz|ccd_pixel>] [--date-color <amber|yellow|white>] -o <output.jpg>
  potato-cli contact-sheet [<input.jpg>] [--chart] -o <sheet.jpg>
  potato-cli exposure-ladder <film_id> [<input.jpg>] -o <ladder.jpg>
  potato-cli flash-ladder <film_id> [<input.jpg>] [--depth <file.bin>] -o <ladder.jpg>
  potato-cli curves <film_id>
  potato-cli bench"
    );
}

fn parse_finite_arg(flag: &str, raw: &str) -> Result<f32, String> {
    let v: f32 = raw.parse().map_err(|_| format!("Invalid {flag} value: '{raw}'"))?;
    if !v.is_finite() {
        return Err(format!("Non-finite {flag} value: '{raw}'"));
    }
    Ok(v)
}

fn parse_ratio_arg(raw: &str) -> Result<f32, String> {
    if let Some((a, b)) = raw.split_once(':') {
        let fa: f32 = a.parse().map_err(|_| format!("Invalid --ratio value: '{raw}'"))?;
        let fb: f32 = b.parse().map_err(|_| format!("Invalid --ratio value: '{raw}'"))?;
        if !fa.is_finite() || !fb.is_finite() || fa <= 0.0 || fb <= 0.0 {
            return Err(format!("Invalid --ratio value: '{raw}' (both sides must be finite and > 0)"));
        }
        Ok(fa.max(fb) / fa.min(fb))
    } else {
        let v: f32 = raw.parse().map_err(|_| format!("Invalid --ratio value: '{raw}'"))?;
        if !v.is_finite() || v <= 0.0 {
            return Err(format!("Invalid --ratio value: '{raw}' (must be finite and > 0)"));
        }
        Ok(v.max(1.0 / v))
    }
}

fn next_value<'a>(args: &'a [String], i: usize, flag: &str) -> Result<&'a str, String> {
    args.get(i + 1)
        .map(String::as_str)
        .ok_or_else(|| format!("Missing value for {flag}"))
}

fn cmd_render(args: &[String]) -> Result<(), String> {
    if args.is_empty() || args[0] == "-h" || args[0] == "--help" {
        return Err("Missing input JPEG path for render".to_string());
    }
    let input = args[0].clone();
    let mut film_id = "portrait400".to_string();
    let mut ev = 0.0f32;
    let mut wb = 0.0f32;
    let mut flash = 0.0f32;
    let mut depth: Option<String> = None;
    let mut lens_filter = "none".to_string();
    let mut lens_strength: Option<u8> = None;
    let mut aspect_ratio: Option<f32> = None;
    let mut date_stamp_text: Option<String> = None;
    let mut date_stamp_style = "quartz".to_string();
    let mut date_stamp_color = "amber".to_string();
    let mut output = "out.jpg".to_string();

    let mut i = 1;
    while i < args.len() {
        match args[i].as_str() {
            "--film" => {
                film_id = next_value(args, i, "--film")?.to_string();
                i += 2;
            }
            "--ev" => {
                ev = parse_finite_arg("--ev", next_value(args, i, "--ev")?)?;
                i += 2;
            }
            "--wb" => {
                wb = parse_finite_arg("--wb", next_value(args, i, "--wb")?)?;
                i += 2;
            }
            "--flash" => {
                flash = parse_finite_arg("--flash", next_value(args, i, "--flash")?)?;
                i += 2;
            }
            "--depth" => {
                depth = Some(next_value(args, i, "--depth")?.to_string());
                i += 2;
            }
            "--lens-filter" => {
                lens_filter = next_value(args, i, "--lens-filter")?.to_string();
                i += 2;
            }
            "--lens-strength" => {
                let raw = next_value(args, i, "--lens-strength")?;
                let parsed: u8 = raw
                    .parse()
                    .map_err(|_| format!("Invalid --lens-strength value: '{raw}' (expected 0..3)"))?;
                if parsed > 3 {
                    return Err(format!("Invalid --lens-strength value: '{raw}' (expected 0..3)"));
                }
                lens_strength = Some(parsed);
                i += 2;
            }
            "--ratio" => {
                aspect_ratio = Some(parse_ratio_arg(next_value(args, i, "--ratio")?)?);
                i += 2;
            }
            "--date-stamp" => {
                date_stamp_text = Some(next_value(args, i, "--date-stamp")?.to_string());
                i += 2;
            }
            "--date-style" => {
                date_stamp_style = next_value(args, i, "--date-style")?.to_string();
                i += 2;
            }
            "--date-color" => {
                date_stamp_color = next_value(args, i, "--date-color")?.to_string();
                i += 2;
            }
            "-o" | "--out" => {
                output = next_value(args, i, &args[i])?.to_string();
                i += 2;
            }
            other => return Err(format!("Unknown flag or unexpected argument: '{other}'")),
        }
    }

    let resolved_lens_strength = match lens_strength {
        Some(s) => s,
        None if lens_filter != "none" => 2,
        None => 0,
    };

    let res = render(RenderRequest {
        negative_path: input,
        second_negative_path: None,
        film_id: film_id.clone(),
        edit_ev: ev,
        edit_wb: wb,
        flash_strength: flash,
        depth_map_path: depth,
        lens_filter_type: lens_filter.clone(),
        lens_filter_strength: resolved_lens_strength,
        output_path: output.clone(),
        thumb_path: String::new(),
        jpeg_quality: 95,
        max_long_edge: None,
        aspect_ratio,
        date_stamp_text,
        date_stamp_style,
        date_stamp_color,
    })
    .map_err(|e| format!("Render failed: {e}"))?;

    println!(
        "Rendered {}x{} ({}) with {} (EV {:+.2}, WB {:+.0}, Flash {:.0}%, Lens {}:{}) -> {} in {} ms",
        res.width,
        res.height,
        if res.is_ultra_hdr_source { "Ultra HDR" } else { "JPEG" },
        film_id,
        ev,
        wb.clamp(-100.0, 100.0),
        flash.clamp(0.0, 1.0) * 100.0,
        lens_filter,
        resolved_lens_strength,
        output,
        res.elapsed_ms
    );
    Ok(())
}

fn cmd_contact_sheet(args: &[String]) -> Result<(), String> {
    let mut input: Option<String> = None;
    let mut output = "contact_sheet.jpg".to_string();
    let mut chart_only = false;

    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "-h" | "--help" => {
                print_usage();
                return Ok(());
            }
            "-o" | "--out" => {
                output = next_value(args, i, &args[i])?.to_string();
                i += 2;
            }
            "--chart" => {
                chart_only = true;
                i += 1;
            }
            s if !s.starts_with('-') && input.is_none() => {
                input = Some(s.to_string());
                i += 1;
            }
            other => return Err(format!("Unknown flag or unexpected argument: '{other}'")),
        }
    }

    let tile_neg = if let Some(path) = input {
        let bytes = std::fs::read(&path).map_err(|e| format!("Failed to read {path}: {e}"))?;
        decode_negative_bytes(&bytes, Some(640)).map_err(|e| format!("Failed to decode {path}: {e}"))?
    } else if chart_only {
        synthesize_colorchecker(560, 420)
    } else {
        synthesize_reference_scene(560, 420)
    };

    let films = list_films();
    let cols = 4usize;
    let rows = films.len().div_ceil(cols).max(1);
    let pad = 16usize;
    let label_h = 28usize;
    let tw = tile_neg.width;
    let th = tile_neg.height;

    let sheet_w = cols * tw + (cols + 1) * pad;
    let sheet_h = rows * (th + label_h) + (rows + 1) * pad;
    let mut sheet = vec![14u8; sheet_w * sheet_h * 3];

    for (idx, info) in films.iter().enumerate() {
        let (spec, luts) = get_film(&info.id).unwrap();
        let tile_rgb = render_linear_image(&tile_neg, spec, luts, 0.0, 2026);

        let col = idx % cols;
        let row = idx / cols;
        let ox = pad + col * (tw + pad);
        let oy = pad + row * (th + label_h + pad);

        for y in 0..th {
            let dst_off = ((oy + y) * sheet_w + ox) * 3;
            let src_off = y * tw * 3;
            sheet[dst_off..dst_off + tw * 3].copy_from_slice(&tile_rgb[src_off..src_off + tw * 3]);
        }

        let accent = parse_hex_color(&info.accent_hex);
        for y in 0..14 {
            for x in 0..14 {
                let d = ((oy + th + 7 + y) * sheet_w + (ox + x)) * 3;
                sheet[d..d + 3].copy_from_slice(&accent);
            }
        }
        draw_text(&mut sheet, sheet_w, ox + 22, oy + th + 9, &info.name.to_uppercase(), [237, 230, 218]);
    }

    encode_jpeg_file(&output, sheet_w, sheet_h, &sheet, 94)
        .map_err(|e| format!("Failed to write contact sheet {output}: {e}"))?;
    println!("Wrote {}-film contact sheet ({}x{}) -> {}", films.len(), sheet_w, sheet_h, output);
    Ok(())
}

fn cmd_exposure_ladder(args: &[String]) -> Result<(), String> {
    if args.is_empty() {
        return Err("Missing <film_id> for exposure-ladder".to_string());
    }
    if args[0] == "-h" || args[0] == "--help" {
        print_usage();
        return Ok(());
    }
    let film_id = args[0].clone();
    let mut input: Option<String> = None;
    let mut output = format!("ladder_{film_id}.jpg");

    let mut i = 1;
    while i < args.len() {
        match args[i].as_str() {
            "-h" | "--help" => {
                print_usage();
                return Ok(());
            }
            "-o" | "--out" => {
                output = next_value(args, i, &args[i])?.to_string();
                i += 2;
            }
            s if !s.starts_with('-') && input.is_none() => {
                input = Some(s.to_string());
                i += 1;
            }
            other => return Err(format!("Unknown flag or unexpected argument: '{other}'")),
        }
    }

    let (spec, luts) = get_film(&film_id).ok_or_else(|| format!("Unknown film: {film_id}"))?;
    let tile_neg = if let Some(path) = input {
        let bytes = std::fs::read(&path).map_err(|e| format!("Failed to read {path}: {e}"))?;
        decode_negative_bytes(&bytes, Some(360)).map_err(|e| format!("Failed to decode {path}: {e}"))?
    } else {
        synthesize_reference_scene(320, 240)
    };

    let evs = [-3.0f32, -2.0, -1.0, 0.0, 1.0, 2.0, 3.0];
    let pad = 12usize;
    let label_h = 26usize;
    let tw = tile_neg.width;
    let th = tile_neg.height;
    let sheet_w = evs.len() * tw + (evs.len() + 1) * pad;
    let sheet_h = th + label_h + pad * 2;
    let mut sheet = vec![14u8; sheet_w * sheet_h * 3];

    for (idx, &ev) in evs.iter().enumerate() {
        let tile_rgb = render_linear_image(&tile_neg, spec, luts, ev, 2026);
        let ox = pad + idx * (tw + pad);
        let oy = pad;
        for y in 0..th {
            let dst_off = ((oy + y) * sheet_w + ox) * 3;
            let src_off = y * tw * 3;
            sheet[dst_off..dst_off + tw * 3].copy_from_slice(&tile_rgb[src_off..src_off + tw * 3]);
        }
        let label = format!("{} EV {:+.0}", spec.name.to_uppercase(), ev);
        draw_text(&mut sheet, sheet_w, ox, oy + th + 8, &label, [237, 230, 218]);
    }

    encode_jpeg_file(&output, sheet_w, sheet_h, &sheet, 94)
        .map_err(|e| format!("Failed to write ladder {output}: {e}"))?;
    println!("Wrote 7-stop exposure ladder ({}x{}) -> {}", sheet_w, sheet_h, output);
    Ok(())
}

fn cmd_flash_ladder(args: &[String]) -> Result<(), String> {
    if args.is_empty() {
        return Err("Missing <film_id> for flash-ladder".to_string());
    }
    if args[0] == "-h" || args[0] == "--help" {
        print_usage();
        return Ok(());
    }
    let film_id = args[0].clone();
    let mut input: Option<String> = None;
    let mut depth_path: Option<String> = None;
    let mut output = format!("flash_ladder_{film_id}.jpg");

    let mut i = 1;
    while i < args.len() {
        match args[i].as_str() {
            "-h" | "--help" => {
                print_usage();
                return Ok(());
            }
            "-o" | "--out" => {
                output = next_value(args, i, &args[i])?.to_string();
                i += 2;
            }
            "--depth" => {
                depth_path = Some(next_value(args, i, "--depth")?.to_string());
                i += 2;
            }
            s if !s.starts_with('-') && input.is_none() => {
                input = Some(s.to_string());
                i += 1;
            }
            other => return Err(format!("Unknown flag or unexpected argument: '{other}'")),
        }
    }

    let (spec, luts) = get_film(&film_id).ok_or_else(|| format!("Unknown film: {film_id}"))?;
    let tile_neg = if let Some(path) = input {
        let bytes = std::fs::read(&path).map_err(|e| format!("Failed to read {path}: {e}"))?;
        decode_negative_bytes(&bytes, Some(400)).map_err(|e| format!("Failed to decode {path}: {e}"))?
    } else {
        synthesize_reference_scene(360, 270)
    };

    let raw_depth = match depth_path.as_deref() {
        Some(p) => Some(RawDepthMap::load_file(p).map_err(|e| format!("Failed to load depth map {p}: {e}"))?),
        None => None,
    };
    let small = resize_linear(&tile_neg, tile_neg.width, tile_neg.height);
    let geom = FlashGeometry::build(&small, tile_neg.is_ultra_hdr, raw_depth.as_ref());

    let levels = [0.0f32, 0.25, 0.50, 0.75, 1.00];
    let pad = 12usize;
    let label_h = 26usize;
    let tw = tile_neg.width;
    let th = tile_neg.height;
    let sheet_w = levels.len() * tw + (levels.len() + 1) * pad;
    let sheet_h = th + label_h + pad * 2;
    let mut sheet = vec![14u8; sheet_w * sheet_h * 3];

    for (idx, &fl) in levels.iter().enumerate() {
        let tile_rgb = render_linear_image_with_flash(&tile_neg, spec, luts, 0.0, fl, Some(geom.clone()), 2026);
        let ox = pad + idx * (tw + pad);
        let oy = pad;
        for y in 0..th {
            let dst_off = ((oy + y) * sheet_w + ox) * 3;
            let src_off = y * tw * 3;
            sheet[dst_off..dst_off + tw * 3].copy_from_slice(&tile_rgb[src_off..src_off + tw * 3]);
        }
        let label = format!("FLASH {:03.0}", fl * 100.0);
        draw_text(&mut sheet, sheet_w, ox, oy + th + 8, &label, [237, 230, 218]);
    }

    encode_jpeg_file(&output, sheet_w, sheet_h, &sheet, 94)
        .map_err(|e| format!("Failed to write flash ladder {output}: {e}"))?;
    println!("Wrote 5-step Xenon flash ladder ({}x{}) -> {}", sheet_w, sheet_h, output);
    Ok(())
}

fn cmd_curves(args: &[String]) -> Result<(), String> {
    if args.is_empty() {
        return Err("Missing <film_id> for curves".to_string());
    }
    let film_id = &args[0];
    let (spec, luts) = get_film(film_id).ok_or_else(|| format!("Unknown film: {film_id}"))?;
    println!("# {} ({})", spec.name, spec.reference);
    println!("ev,log10_h,d_cyan,d_magenta,d_yellow,srgb_r,srgb_g,srgb_b");
    for step in -10..=10 {
        let ev = step as f32 * 0.5;
        let log10_h = ev * std::f32::consts::LOG10_2;
        let e = MID_GREY * 2f32.powf(ev);
        let d = luts.model.negative_densities_lin([e, e, e]);
        let rgb = luts.model.finish_rgb(d);
        println!(
            "{:+.1},{:+.3},{:.4},{:.4},{:.4},{:.4},{:.4},{:.4}",
            ev,
            log10_h,
            d[0],
            d[1],
            d[2],
            linear_to_srgb(rgb[0]),
            linear_to_srgb(rgb[1]),
            linear_to_srgb(rgb[2]),
        );
    }
    Ok(())
}

fn cmd_bench() {
    let (spec, luts) = get_film("cine800t").unwrap();
    for (name, w, h) in [
        ("12 MP (4000x3000)", 4000usize, 3000usize),
        ("50 MP (8192x6144)", 8192usize, 6144usize),
        ("200 MP (16384x12288)", 16384usize, 12288usize),
    ] {
        let neg = LinearImage::from_srgb8(w, h, vec![128u8; w * h * 3]);
        let t0 = Instant::now();
        let out = potato_core::pipeline::render_owned_image(neg, spec, luts, 0.33, 42);
        let elapsed = t0.elapsed();
        std::hint::black_box(out.len());
        println!("{name} zero-copy in-place (Cine 800T w/ halation + grain + vignette): {:.2?}", elapsed);

        let neg_fl = LinearImage::from_srgb8(w, h, vec![128u8; w * h * 3]);
        let t1 = Instant::now();
        let out_fl =
            potato_core::pipeline::render_owned_image_with_flash(neg_fl, None, spec, luts, 0.33, 0.70, None, 42);
        let elapsed_fl = t1.elapsed();
        std::hint::black_box(out_fl.len());
        println!("{name} zero-copy in-place (+ 3D Xenon Flash 70%): {:.2?}", elapsed_fl);
    }
}

/// Published sRGB values (D65) for the 24-patch X-Rite / Macbeth ColorChecker Classic.
const COLORCHECKER_24: [[u8; 3]; 24] = [
    // Row 1: natural tones
    [115, 82, 68],   // Dark Skin
    [194, 150, 130], // Light Skin
    [98, 122, 157],  // Blue Sky
    [87, 108, 67],   // Foliage
    [133, 128, 177], // Blue Flower
    [103, 189, 170], // Bluish Green
    // Row 2: chromatic
    [214, 126, 44],  // Orange
    [80, 91, 166],   // Purplish Blue
    [193, 90, 99],   // Moderate Red
    [94, 60, 108],   // Purple
    [157, 188, 64],  // Yellow Green
    [224, 163, 46],  // Orange Yellow
    // Row 3: primaries
    [56, 61, 150],   // Blue
    [70, 148, 73],   // Green
    [175, 54, 60],   // Red
    [231, 199, 31],  // Yellow
    [187, 86, 149],  // Magenta
    [8, 133, 161],   // Cyan
    // Row 4: neutral grey scale
    [243, 243, 242], // White 9.5
    [200, 200, 200], // Neutral 8
    [160, 160, 160], // Neutral 6.5
    [122, 122, 121], // Neutral 5 (~18% grey)
    [85, 85, 85],    // Neutral 3.5
    [52, 52, 52],    // Black 2
];

/// Pure 24-patch ColorChecker Classic chart in scene-linear FP16 (Ultra HDR flag set so
/// de-processing does not re-expand diffuse chart reflectances).
fn synthesize_colorchecker(w: usize, h: usize) -> LinearImage {
    let mut pixels = vec![0u16; w * h * 3];
    let bg = (srgb_to_linear(0.12) * LINEAR_FP_ONE + 0.5) as u16;
    let margin_x = w / 20;
    let margin_y = h / 20;
    let grid_w = w - 2 * margin_x;
    let grid_h = h - 2 * margin_y;
    let cell_w = grid_w / 6;
    let cell_h = grid_h / 4;
    let gap = (cell_w / 10).max(4);

    for y in 0..h {
        for x in 0..w {
            let mut fp = [bg, bg, bg];
            if x >= margin_x && x < margin_x + cell_w * 6 && y >= margin_y && y < margin_y + cell_h * 4 {
                let lx = x - margin_x;
                let ly = y - margin_y;
                let col = lx / cell_w;
                let row = ly / cell_h;
                let ix = lx % cell_w;
                let iy = ly % cell_h;
                if ix >= gap && ix + gap < cell_w && iy >= gap && iy + gap < cell_h {
                    let p = COLORCHECKER_24[row * 6 + col];
                    fp = [
                        (srgb_to_linear(p[0] as f32 / 255.0) * LINEAR_FP_ONE + 0.5) as u16,
                        (srgb_to_linear(p[1] as f32 / 255.0) * LINEAR_FP_ONE + 0.5) as u16,
                        (srgb_to_linear(p[2] as f32 / 255.0) * LINEAR_FP_ONE + 0.5) as u16,
                    ];
                }
            }
            let idx = (y * w + x) * 3;
            pixels[idx..idx + 3].copy_from_slice(&fp);
        }
    }
    LinearImage::from_fp16(w, h, pixels, true)
}

/// Generates a rich synthetic daylight + tungsten scene with sky, foliage, skin-tone portrait sphere,
/// bright HDR streetlamps (to showcase physical halation), a ColorChecker 24 strip, and a greyscale ramp.
fn synthesize_reference_scene(w: usize, h: usize) -> LinearImage {
    let mut pixels = vec![0u16; w * h * 3];
    let to_fp = |srgb: [f32; 3]| -> [u16; 3] {
        [
            (srgb_to_linear(srgb[0]) * LINEAR_FP_ONE + 0.5).clamp(0.0, 65535.0) as u16,
            (srgb_to_linear(srgb[1]) * LINEAR_FP_ONE + 0.5).clamp(0.0, 65535.0) as u16,
            (srgb_to_linear(srgb[2]) * LINEAR_FP_ONE + 0.5).clamp(0.0, 65535.0) as u16,
        ]
    };

    for y in 0..h {
        let ny = y as f32 / h as f32;
        for x in 0..w {
            let nx = x as f32 / w as f32;
            let mut srgb = if ny < 0.42 {
                // Sky gradient
                let t = ny / 0.42;
                [0.26 + 0.44 * t, 0.48 + 0.34 * t, 0.84 + 0.12 * t]
            } else if ny < 0.70 {
                // Rolling hills foliage + warm sunset horizon
                let t = (ny - 0.42) / 0.28;
                let hill = (nx * 6.0).sin() * 0.035;
                if ny < 0.46 + hill {
                    [0.92, 0.76, 0.54]
                } else {
                    [0.20 + 0.16 * (1.0 - t), 0.38 + 0.14 * (1.0 - t), 0.18 + 0.06 * t]
                }
            } else if ny < 0.90 {
                // Compact 12x2 ColorChecker 24 grid
                let row = if ny < 0.80 { 0usize } else { 1usize };
                let col = ((nx * 12.0) as usize).min(11);
                let p = COLORCHECKER_24[row * 12 + col];
                [p[0] as f32 / 255.0, p[1] as f32 / 255.0, p[2] as f32 / 255.0]
            } else {
                // Continuous 0..1 perceptual greyscale ramp
                [nx, nx, nx]
            };

            // Warm skin-toned lit sphere in center-left
            let sx = (nx - 0.34) * (w as f32 / h as f32);
            let sy = ny - 0.40;
            let r2 = sx * sx + sy * sy;
            if r2 < 0.034 {
                let nz = (0.034 - r2).sqrt() / 0.184;
                let light = (-sx * 2.4 - sy * 2.2 + nz * 0.85).clamp(0.08, 1.0);
                srgb = [
                    (0.84 * light + 0.04).min(1.0),
                    (0.62 * light + 0.03).min(1.0),
                    (0.50 * light + 0.03).min(1.0),
                ];
            }

            let mut fp = to_fp(srgb);

            // Bright HDR tungsten streetlamps on right to showcase physical halation
            for (lx, ly, rad) in [(0.76f32, 0.24f32, 0.024f32), (0.86, 0.32, 0.017)] {
                let dx = (nx - lx) * (w as f32 / h as f32);
                let dy = ny - ly;
                let d = (dx * dx + dy * dy).sqrt();
                if d < rad {
                    fp = [
                        (3.8 * LINEAR_FP_ONE) as u16,
                        (3.2 * LINEAR_FP_ONE) as u16,
                        (2.4 * LINEAR_FP_ONE) as u16,
                    ];
                }
            }

            let idx = (y * w + x) * 3;
            pixels[idx..idx + 3].copy_from_slice(&fp);
        }
    }

    LinearImage::from_fp16(w, h, pixels, true)
}

fn parse_hex_color(hex: &str) -> [u8; 3] {
    let s = hex.trim_start_matches('#');
    if s.len() >= 6 {
        let r = u8::from_str_radix(&s[0..2], 16).unwrap_or(232);
        let g = u8::from_str_radix(&s[2..4], 16).unwrap_or(163);
        let b = u8::from_str_radix(&s[4..6], 16).unwrap_or(61);
        [r, g, b]
    } else {
        [232, 163, 61]
    }
}

/// Minimal 5x7 pixel font renderer for contact-sheet film titles.
fn draw_text(buf: &mut [u8], stride_w: usize, x0: usize, y0: usize, text: &str, color: [u8; 3]) {
    let mut cx = x0;
    for ch in text.chars() {
        let glyph = glyph_5x7(ch);
        for (row, &bits) in glyph.iter().enumerate() {
            for col in 0..5 {
                if (bits >> (4 - col)) & 1 == 1 {
                    for sy in 0..2 {
                        for sx in 0..2 {
                            let px = cx + col * 2 + sx;
                            let py = y0 + row * 2 + sy;
                            let idx = (py * stride_w + px) * 3;
                            if idx + 3 <= buf.len() {
                                buf[idx..idx + 3].copy_from_slice(&color);
                            }
                        }
                    }
                }
            }
        }
        cx += 12;
    }
}

fn glyph_5x7(c: char) -> [u8; 7] {
    match c {
        'A' => [0b01110, 0b10001, 0b10001, 0b11111, 0b10001, 0b10001, 0b10001],
        'B' => [0b11110, 0b10001, 0b10001, 0b11110, 0b10001, 0b10001, 0b11110],
        'C' => [0b01110, 0b10001, 0b10000, 0b10000, 0b10000, 0b10001, 0b01110],
        'D' => [0b11100, 0b10010, 0b10001, 0b10001, 0b10001, 0b10010, 0b11100],
        'E' => [0b11111, 0b10000, 0b10000, 0b11110, 0b10000, 0b10000, 0b11111],
        'F' => [0b11111, 0b10000, 0b10000, 0b11110, 0b10000, 0b10000, 0b10000],
        'G' => [0b01110, 0b10001, 0b10000, 0b10111, 0b10001, 0b10001, 0b01110],
        'H' => [0b10001, 0b10001, 0b10001, 0b11111, 0b10001, 0b10001, 0b10001],
        'I' => [0b01110, 0b00100, 0b00100, 0b00100, 0b00100, 0b00100, 0b01110],
        'J' => [0b00111, 0b00010, 0b00010, 0b00010, 0b10010, 0b10010, 0b01100],
        'K' => [0b10001, 0b10010, 0b10100, 0b11000, 0b10100, 0b10010, 0b10001],
        'L' => [0b10000, 0b10000, 0b10000, 0b10000, 0b10000, 0b10000, 0b11111],
        'M' => [0b10001, 0b11011, 0b10101, 0b10101, 0b10001, 0b10001, 0b10001],
        'N' => [0b10001, 0b11001, 0b10101, 0b10011, 0b10001, 0b10001, 0b10001],
        'O' => [0b01110, 0b10001, 0b10001, 0b10001, 0b10001, 0b10001, 0b01110],
        'P' => [0b11110, 0b10001, 0b10001, 0b11110, 0b10000, 0b10000, 0b10000],
        'Q' => [0b01110, 0b10001, 0b10001, 0b10001, 0b10101, 0b10010, 0b01101],
        'R' => [0b11110, 0b10001, 0b10001, 0b11110, 0b10100, 0b10010, 0b10001],
        'S' => [0b01111, 0b10000, 0b10000, 0b01110, 0b00001, 0b00001, 0b11110],
        'T' => [0b11111, 0b00100, 0b00100, 0b00100, 0b00100, 0b00100, 0b00100],
        'U' => [0b10001, 0b10001, 0b10001, 0b10001, 0b10001, 0b10001, 0b01110],
        'V' => [0b10001, 0b10001, 0b10001, 0b10001, 0b10001, 0b01010, 0b00100],
        'W' => [0b10001, 0b10001, 0b10001, 0b10101, 0b10101, 0b11011, 0b10001],
        'X' => [0b10001, 0b10001, 0b01010, 0b00100, 0b01010, 0b10001, 0b10001],
        'Y' => [0b10001, 0b10001, 0b01010, 0b00100, 0b00100, 0b00100, 0b00100],
        'Z' => [0b11111, 0b00001, 0b00010, 0b00100, 0b01000, 0b10000, 0b11111],
        '.' => [0b00000, 0b00000, 0b00000, 0b00000, 0b00000, 0b01100, 0b01100],
        ':' => [0b00000, 0b01100, 0b01100, 0b00000, 0b01100, 0b01100, 0b00000],
        '0' => [0b01110, 0b10011, 0b10101, 0b10101, 0b11001, 0b10001, 0b01110],
        '1' => [0b00100, 0b01100, 0b00100, 0b00100, 0b00100, 0b00100, 0b01110],
        '2' => [0b01110, 0b10001, 0b00001, 0b00110, 0b01000, 0b10000, 0b11111],
        '3' => [0b11110, 0b00001, 0b00001, 0b01110, 0b00001, 0b00001, 0b11110],
        '4' => [0b00010, 0b00110, 0b01010, 0b10010, 0b11111, 0b00010, 0b00010],
        '5' => [0b11111, 0b10000, 0b11110, 0b00001, 0b00001, 0b10001, 0b01110],
        '6' => [0b01110, 0b10000, 0b11110, 0b10001, 0b10001, 0b10001, 0b01110],
        '7' => [0b11111, 0b00001, 0b00010, 0b00100, 0b01000, 0b01000, 0b01000],
        '8' => [0b01110, 0b10001, 0b10001, 0b01110, 0b10001, 0b10001, 0b01110],
        '9' => [0b01110, 0b10001, 0b10001, 0b01111, 0b00001, 0b00001, 0b01110],
        '+' => [0b00000, 0b00100, 0b00100, 0b11111, 0b00100, 0b00100, 0b00000],
        '-' => [0b00000, 0b00000, 0b00000, 0b11111, 0b00000, 0b00000, 0b00000],
        _ => [0; 7],
    }
}
