//! Desktop CLI for inspecting Potato film stocks, rendering photos,
//! generating 12-film contact sheets, and benchmarking 12MP/50MP render speeds.

use std::env;
use std::time::Instant;

use potato_core::color::{srgb_to_linear, LINEAR_FP_ONE};
use potato_core::film::{get_film, list_films};
use potato_core::negative::{decode_negative_bytes, LinearImage};
use potato_core::pipeline::{encode_jpeg_file, render_linear_image};
use potato_core::{render, RenderRequest};

fn main() {
    let args: Vec<String> = env::args().skip(1).collect();
    if args.is_empty() {
        print_usage();
        return;
    }

    match args[0].as_str() {
        "list" => {
            for f in list_films() {
                println!("{:<15} | {:<15} | ISO {:<4} | {:<14} | {}", f.id, f.name, f.iso, f.kind, f.description);
            }
        }
        "render" => cmd_render(&args[1..]),
        "contact-sheet" => cmd_contact_sheet(&args[1..]),
        "bench" => cmd_bench(),
        _ => print_usage(),
    }
}

fn print_usage() {
    eprintln!(
        "Usage:
  potato-cli list
  potato-cli render <input.jpg> --film <id> [--ev <stops>] -o <output.jpg>
  potato-cli contact-sheet [<input.jpg>] -o <sheet.jpg>
  potato-cli bench"
    );
}

fn cmd_render(args: &[String]) {
    if args.is_empty() {
        print_usage();
        std::process::exit(1);
    }
    let input = args[0].clone();
    let mut film_id = "portrait400".to_string();
    let mut ev = 0.0f32;
    let mut output = "out.jpg".to_string();

    let mut i = 1;
    while i < args.len() {
        match args[i].as_str() {
            "--film" if i + 1 < args.len() => {
                film_id = args[i + 1].clone();
                i += 2;
            }
            "--ev" if i + 1 < args.len() => {
                ev = args[i + 1].parse().expect("Invalid --ev");
                i += 2;
            }
            "-o" | "--out" if i + 1 < args.len() => {
                output = args[i + 1].clone();
                i += 2;
            }
            _ => i += 1,
        }
    }

    let res = render(RenderRequest {
        negative_path: input,
        film_id: film_id.clone(),
        edit_ev: ev,
        output_path: output.clone(),
        thumb_path: String::new(),
        jpeg_quality: 95,
        max_long_edge: None,
    })
    .expect("Render failed");

    println!(
        "Rendered {}x{} ({}) with {} (EV {:+.2}) -> {} in {} ms",
        res.width,
        res.height,
        if res.is_ultra_hdr_source { "Ultra HDR" } else { "JPEG" },
        film_id,
        ev,
        output,
        res.elapsed_ms
    );
}

fn cmd_contact_sheet(args: &[String]) {
    let mut input: Option<String> = None;
    let mut output = "contact_sheet.jpg".to_string();

    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "-o" | "--out" if i + 1 < args.len() => {
                output = args[i + 1].clone();
                i += 2;
            }
            s if !s.starts_with('-') => {
                input = Some(s.to_string());
                i += 1;
            }
            _ => i += 1,
        }
    }

    let tile_neg = if let Some(path) = input {
        let bytes = std::fs::read(&path).expect("Failed to read input JPEG");
        decode_negative_bytes(&bytes, Some(640)).expect("Failed to decode input JPEG")
    } else {
        synthesize_reference_scene(560, 420)
    };

    let cols = 4usize;
    let rows = 3usize;
    let pad = 16usize;
    let label_h = 28usize;
    let tw = tile_neg.width;
    let th = tile_neg.height;

    let sheet_w = cols * tw + (cols + 1) * pad;
    let sheet_h = rows * (th + label_h) + (rows + 1) * pad;
    let mut sheet = vec![14u8; sheet_w * sheet_h * 3]; // dark #0E0E0E background

    for (idx, info) in list_films().iter().enumerate().take(cols * rows) {
        let (spec, lut) = get_film(&info.id).unwrap();
        let tile_rgb = render_linear_image(&tile_neg, spec, lut, 0.0, 2026);

        let col = idx % cols;
        let row = idx / cols;
        let ox = pad + col * (tw + pad);
        let oy = pad + row * (th + label_h + pad);

        for y in 0..th {
            let dst_off = ((oy + y) * sheet_w + ox) * 3;
            let src_off = y * tw * 3;
            sheet[dst_off..dst_off + tw * 3].copy_from_slice(&tile_rgb[src_off..src_off + tw * 3]);
        }

        // Draw film accent swatch + bitmap title below the tile
        let accent = parse_hex_color(&info.accent_hex);
        for y in 0..14 {
            for x in 0..14 {
                let d = ((oy + th + 7 + y) * sheet_w + (ox + x)) * 3;
                sheet[d..d + 3].copy_from_slice(&accent);
            }
        }
        draw_text(&mut sheet, sheet_w, ox + 22, oy + th + 9, &info.name.to_uppercase(), [237, 230, 218]);
    }

    encode_jpeg_file(&output, sheet_w, sheet_h, &sheet, 94).expect("Failed to write contact sheet");
    println!("Wrote 12-film contact sheet ({}x{}) -> {}", sheet_w, sheet_h, output);
}

fn cmd_bench() {
    let (spec, lut) = get_film("cine800t").unwrap();
    for (name, w, h) in [
        ("12 MP (4000x3000)", 4000usize, 3000usize),
        ("50 MP (8192x6144)", 8192usize, 6144usize),
        ("200 MP (16384x12288)", 16384usize, 12288usize),
    ] {
        let neg = LinearImage::from_srgb8(w, h, vec![128u8; w * h * 3]);
        let t0 = Instant::now();
        let out = potato_core::pipeline::render_owned_image(neg, spec, lut, 0.33, 42);
        let elapsed = t0.elapsed();
        std::hint::black_box(out.len());
        println!("{name} zero-copy in-place (Cine 800T w/ halation + grain + vignette): {:.2?}", elapsed);
    }
}

/// Generates a rich synthetic daylight + tungsten scene with sky, foliage, skin-tone portrait sphere,
/// bright specular streetlamps (to showcase halation!), and a greyscale + Macbeth color strip.
fn synthesize_reference_scene(w: usize, h: usize) -> LinearImage {
    let mut pixels = vec![0u16; w * h * 3];
    let to_fp = |srgb: [f32; 3]| -> [u16; 3] {
        [
            (srgb_to_linear(srgb[0]) * LINEAR_FP_ONE + 0.5).clamp(0.0, 65535.0) as u16,
            (srgb_to_linear(srgb[1]) * LINEAR_FP_ONE + 0.5).clamp(0.0, 65535.0) as u16,
            (srgb_to_linear(srgb[2]) * LINEAR_FP_ONE + 0.5).clamp(0.0, 65535.0) as u16,
        ]
    };

    let patches: [[f32; 3]; 8] = [
        [0.76, 0.54, 0.43], // warm skin
        [0.86, 0.67, 0.56], // light skin
        [0.36, 0.48, 0.26], // foliage green
        [0.35, 0.55, 0.78], // sky blue
        [0.78, 0.22, 0.20], // red
        [0.90, 0.74, 0.18], // gold yellow
        [0.18, 0.55, 0.58], // teal
        [0.52, 0.34, 0.62], // violet
    ];

    for y in 0..h {
        let ny = y as f32 / h as f32;
        for x in 0..w {
            let nx = x as f32 / w as f32;
            let mut srgb = if ny < 0.46 {
                // Sky gradient
                let t = ny / 0.46;
                [0.30 + 0.42 * t, 0.52 + 0.30 * t, 0.85 + 0.10 * t]
            } else if ny < 0.78 {
                // Rolling hills foliage + warm sunset horizon light
                let t = (ny - 0.46) / 0.32;
                let hill = (nx * 6.0).sin() * 0.04;
                if ny < 0.50 + hill {
                    [0.92, 0.76, 0.54]
                } else {
                    [0.20 + 0.16 * (1.0 - t), 0.38 + 0.14 * (1.0 - t), 0.18 + 0.06 * t]
                }
            } else if ny < 0.90 {
                // Color checker patches
                let p = ((nx * patches.len() as f32) as usize).min(patches.len() - 1);
                patches[p]
            } else {
                // Continuous 0..1 greyscale ramp
                [nx, nx, nx]
            };

            // Warm skin-toned lit sphere in center-left
            let sx = (nx - 0.34) * (w as f32 / h as f32);
            let sy = ny - 0.46;
            let r2 = sx * sx + sy * sy;
            if r2 < 0.036 {
                let nz = (0.036 - r2).sqrt() / 0.19;
                let light = (-sx * 2.4 - sy * 2.2 + nz * 0.85).clamp(0.08, 1.0);
                srgb = [
                    (0.87 * light + 0.05).min(1.0),
                    (0.64 * light + 0.04).min(1.0),
                    (0.51 * light + 0.04).min(1.0),
                ];
            }

            let mut fp = to_fp(srgb);

            // Bright HDR-like tungsten streetlamps on right to visibly trigger halation
            for (lx, ly, rad) in [(0.76f32, 0.26f32, 0.024f32), (0.86, 0.34, 0.017)] {
                let dx = (nx - lx) * (w as f32 / h as f32);
                let dy = ny - ly;
                let d = (dx * dx + dy * dy).sqrt();
                if d < rad {
                    // Super-bright core (2.2x linear)
                    fp = [
                        (2.2 * LINEAR_FP_ONE) as u16,
                        (2.0 * LINEAR_FP_ONE) as u16,
                        (1.7 * LINEAR_FP_ONE) as u16,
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
        'K' => [0b10001, 0b10010, 0b10100, 0b11000, 0b10100, 0b10010, 0b10001],
        'L' => [0b10000, 0b10000, 0b10000, 0b10000, 0b10000, 0b10000, 0b11111],
        'M' => [0b10001, 0b11011, 0b10101, 0b10101, 0b10001, 0b10001, 0b10001],
        'N' => [0b10001, 0b11001, 0b10101, 0b10011, 0b10001, 0b10001, 0b10001],
        'O' => [0b01110, 0b10001, 0b10001, 0b10001, 0b10001, 0b10001, 0b01110],
        'P' => [0b11110, 0b10001, 0b10001, 0b11110, 0b10000, 0b10000, 0b10000],
        'R' => [0b11110, 0b10001, 0b10001, 0b11110, 0b10100, 0b10010, 0b10001],
        'S' => [0b01111, 0b10000, 0b10000, 0b01110, 0b00001, 0b00001, 0b11110],
        'T' => [0b11111, 0b00100, 0b00100, 0b00100, 0b00100, 0b00100, 0b00100],
        'U' => [0b10001, 0b10001, 0b10001, 0b10001, 0b10001, 0b10001, 0b01110],
        'V' => [0b10001, 0b10001, 0b10001, 0b10001, 0b10001, 0b01010, 0b00100],
        '0' => [0b01110, 0b10011, 0b10101, 0b10101, 0b11001, 0b10001, 0b01110],
        '1' => [0b00100, 0b01100, 0b00100, 0b00100, 0b00100, 0b00100, 0b01110],
        '2' => [0b01110, 0b10001, 0b00001, 0b00110, 0b01000, 0b10000, 0b11111],
        '4' => [0b00010, 0b00110, 0b01010, 0b10010, 0b11111, 0b00010, 0b00010],
        '5' => [0b11111, 0b10000, 0b11110, 0b00001, 0b00001, 0b10001, 0b01110],
        '6' => [0b01110, 0b10000, 0b11110, 0b10001, 0b10001, 0b10001, 0b01110],
        '8' => [0b01110, 0b10001, 0b10001, 0b01110, 0b10001, 0b10001, 0b01110],
        _ => [0; 7],
    }
}
