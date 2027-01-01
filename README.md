<p align="center">
  <img src="docs/logo.png" alt="Potato app logo" width="112" />
</p>

<h1 align="center">Potato</h1>

<p align="center">
  <strong>A high-resolution analog film camera for Android — powered by physical emulsion science in Rust.</strong>
</p>

Most mobile film camera apps cap output resolution, bake destructive LUT overlays into compressed images, and lock you out of editing once the shutter fires. **Potato** (`app.potato.camera`) takes the opposite approach: it probes your phone's real Camera2 hardware, shoots at full sensor resolution (including 10-bit Ultra HDR gain maps where supported), models film chemistry in scene-linear light inside a multi-core **Rust** engine (`potato-core`), and preserves non-destructive digital negatives so you can refine exposure and white balance after the shot—with **1:1 parity** between the live OpenGL viewfinder and 12–200 MP exports.

---

## Why Potato?

- **Uncompromised Hardware Resolution** — Probes logical multi-camera lenses, Android 12+ `ULTRA_HIGH_RESOLUTION_SENSOR` full-sensor streams (50–200 MP at 1×), and Android 14+ 10-bit `JPEG_R` Ultra HDR gain maps, with selectable **Max / High (~12 MP) / Standard (~5 MP)** quality tiers.
- **True Physical Film Simulation** — Models spectral sensitivities, DIR interimage couplers, characteristic H&D curves, Selwyn density-dependent grain, base-reflection halation, and dye-absorption scanner/print finishes—not simple RGB color overlays.
- **1:1 Live Viewfinder Parity** — Both the OpenGL ES 3.0 preview shader and the multi-core Rust strip renderer execute the exact same two-stage `48³` tetrahedral 3D LUTs and optical parameters.
- **Non-Destructive Digital Negatives** — Keeps original captures, depth maps, and edit recipes locally in Room so you can adjust **Exposure (±2.0 EV)** and **White Balance (±100)** after shooting and re-render full-resolution exports to `DCIM/Potato` with zero generational loss.

---

## Features

### Camera & Viewfinder
- **Front & Rear Camera Switching** — Swipe vertically (up or down) with one finger on the live viewfinder to switch between rear and selfie cameras with a GPU-accelerated 3D flip and frosted blur transition.
- **Capture Modes** — Switch cleanly between **Normal**, **Double Exposure** (accumulates two frames physically in scene-linear light with a live translucent alignment ghost), and **Live Photo** (rolling 1.5 s pre/post capture muxed as standard Android Motion Photo V2).
- **Multi-Format Film Framing** — Orientation-aware `1:1 (6×6)`, `7:6 (6×7)`, `5:4 (4×5)`, `4:3 (645, default)`, and `3:2 (35mm)` aspect ratios with live preview crop, pixel-aligned 3×3 grid, and tap-to-focus metering.
- **Optical Lens Filters** — Physical screw-on glass effects simulated in scene-linear light with 3 strength grades each: **Black Mist** (`1/8 · 1/4 · 1/2`), **White Mist** (`1/8 · 1/4 · 1/2`), **Glare** (`1/4 · 1/2 · 1`), and **Atmos 3D** (depth-aware atmospheric haze powered by on-device MiDaS depth).
- **3D Depth-Aware Xenon Film Flash** — Combines hardware `Off / Auto / On` AE precapture flash with offline **MiDaS v2.1 Small** monocular depth estimation (refined by a Box Guided Filter) to render physical inverse-square (`1/d²`) falloff, depth-gated off-axis shadows, 5600 K Xenon foreground vs. cool ambient color split, and flash-boosted halation.
- **Vintage CCD & Quartz Date Stamp** — Optional `YYYY/MM/DD  HH:MM` imprint in **Quartz 7-Segment** (glowing LED with film bloom) or **CCD Pixel** (2000s dot-matrix) across **Amber-Orange**, **Vintage Yellow**, and **Classic White**.

### Tactile Analog Experience
- **One-Handed Controls** — Minimal triggers for **Mode**, **Lens Filter**, **Timer** (`0–10 s` with countdown badge), **EV** (`±2.0 EV` in 1/3-stop detents), **Zoom**, and **Ratio**—supporting tactile wheel scrubbing and double-tap reset.
- **35mm Film Box Picker** — Flat 6:4 film-box packaging artwork across all 18 emulsions; tap for a translucent 3×3 grid overlay or hold and drag to scrub stocks live.
- **Mechanical Shutter Acoustics & Haptics** — 7 synthesized mechanical shutter DSP profiles with matched haptic waveforms: *Potato Classic*, *Leica M6*, *Nikon FM2*, *Contax T2*, *Hasselblad 500C/M*, *Pentax 67*, and *Polaroid SX-70*.
- **In-Place Rotation & Themes** — Smooth in-place landscape UI rotation across camera, gallery, and viewer; **Darkroom Dark**, **Minimal Light**, and **System** themes; plus a built-in Camera2 hardware capability inspector.

### Gallery & Darkroom Editing
- **Hold-to-Edit Exposure & White Balance** — Press and hold in the photo viewer to reveal an orientation-aware axis-locked frosted dial: drag vertically for **Exposure (`±2.0 EV`)** or horizontally for **White Balance (`±100`)** with magnetic zero detents and live `EditSession` proxy previews. Releasing auto-renders full resolution in the background.
- **Inspection & Batch Tools** — Pinch/pan/double-tap zoom, Motion Photo playback, capture timestamp & optional reverse-geocoded GPS place names, and multi-select batch sharing or deletion.

---

## Interface & Controls Guide

Potato is designed for fast, distraction-free one-handed shooting—the live viewfinder stays fixed in place while controls float cleanly over its bottom edge.

```text
┌───────────────────────────────────────────────┐
│  Flash (Off/Auto/On)                Settings  │  Top Bar
├───────────────────────────────────────────────┤
│                                               │
│                Live Viewfinder                │  Tap: focus & meter
│         (Real-time 1:1 Film Preview)          │  Pinch: zoom across lenses
│                                               │  Swipe up/down: flip camera
│         [ Floating Control Overlay ]          │
├───────────────────────────────────────────────┤
│  Mode · Timer · EV · Zoom · Ratio · Lens      │  Tap · Hold & drag · Double-tap
├───────────────────────────────────────────────┤
│    [ Gallery ]   ( Shutter )   [ Film Box ]   │  Bottom Deck
└───────────────────────────────────────────────┘
```

### Camera Screen
- **Top Bar**: Toggle hardware flash (**Off / Auto / On**, automatically hidden on front cameras without flash) on the left; open **Settings** (theme, image quality, Xenon flash strength, shutter sound presets, date stamp style & color, 3×3 grid, GPS tagging, and live Camera2 hardware specs) on the right.
- **Live Viewfinder**:
  - **Tap** anywhere to focus and spot-meter (or close an open control drawer).
  - **Pinch** with two fingers to zoom smoothly across physical lenses.
  - **Swipe up or down** with one finger to flip between rear and front cameras.
- **Control Row** (**Mode · Timer · EV · Zoom · Ratio · Lens Filter**):
  - **Tap** a pill to open its floating wheel or strip over the viewfinder.
  - **Hold & drag** horizontally right on a pill to scrub values live with one thumb.
  - **Double-tap** any pill to reset it straight back to its default.
- **Bottom Deck**:
  - **Bottom-Left (Gallery)**: Shows your latest developed frame with a brief developing fade after each shot.
  - **Center (Shutter)**: Fires the shutter (or cancels an active self-timer countdown).
  - **Bottom-Right (35mm Film Box)**: **Tap** for a translucent 3×3 grid of all 18 film stocks, or **hold & drag** to scrub through stocks live.

### Gallery & Photo Viewer
- **Gallery**: Tap any photo to inspect it, or **long-press** to multi-select for batch sharing or deletion.
- **Photo Viewer**:
  - **Swipe left/right** to browse; **pinch, pan, or double-tap** to inspect full-resolution detail.
  - **Press and hold** anywhere on the photo to enter non-destructive darkroom editing: **drag vertically** to adjust **Exposure (`±2.0 EV`)** or **drag horizontally** to adjust **White Balance (`±100`)**. Release to auto-render and update the full-resolution photo in `DCIM/Potato`.
  - **Motion Photos**: Tap the **LIVE** badge to replay the captured clip.

---

## Film Catalog (18 Emulsions & 6 Lab Finishes)

All 18 film stocks in [`films/`](films/) and 6 output finishes in [`films/finishes/`](films/finishes/) (`frontier`, `noritsu`, `endura`, `print_2383`, `lightbox`, `bw_print`) are parameterized from published manufacturer sensitometry. See [`docs/film-data-sources.md`](docs/film-data-sources.md) for datasheet references.

| Stock | ID | ISO | Category | Character |
|---|---|---:|---|---|
| **Portrait 400** | `portrait400` | 400 | Color Negative | Warm natural skin, soft contrast, wide highlight latitude |
| **Portrait 160** | `portrait160` | 160 | Color Negative | Ultra-fine grain, neutral-warm pastel palette, smooth roll-off |
| **Gold 200** | `gold200` | 200 | Color Negative | Golden warmth, nostalgic amber highlights, rich everyday color |
| **Ultra 400** | `ultra400` | 400 | Color Negative | Punchy consumer negative, warm skin, vibrant blues and reds |
| **Vivid 100** | `vivid100` | 100 | Color Negative | Micro-fine grain, saturated reds, crisp deep skies |
| **Classic Chrome** | `classic_chrome` | 160 | Color Negative | Documentary editorial palette, muted saturation, cool greens |
| **Superior 400** | `superior400` | 400 | Color Negative | Cool emerald greens, lively street contrast, ISO 400 grain |
| **Pastel 400** | `pastel400` | 400 | Color Negative | Airy pastel highlights, clean skin separation, cool mint greens |
| **Ember 200** | `ember200` | 200 | Color Negative | Unmasked clear-base C-41, bold contrast, strong red-orange halation |
| **Cine 800T** | `cine800t` | 800 | Cinema | 3200 K tungsten motion-picture stock with glowing red halation |
| **Cine 400D** | `cine400d` | 400 | Cinema | 5500 K daylight rem-jet-removed cinema negative with crimson halation |
| **Cinema 250D** | `cinema250d` | 250 | Cinema | Daylight negative optically printed onto 2383 (warm highlights, teal shadows) |
| **Chrome 100** | `chrome100` | 100 | Slide (E-6) | Neutral greys, faithful reversal color, deep D-max |
| **Vista 50** | `vista50` | 50 | Slide (E-6) | Steep reversal contrast, lush greens, deep saturated blues |
| **Chrome 64** | `chrome64` | 64 | Slide (K-14) | Deep crimson reds, restrained greens, inky blacks |
| **Mono 400** | `mono400` | 400 | Black & White | Classic gritty monochrome with punchy midtones and firm toe |
| **Mono Pan 400** | `monopan400` | 400 | Black & White | Smooth panchromatic B&W with wide midtone and shadow latitude |
| **Mono Cine 250** | `monocine250` | 250 | Black & White | Silver-screen cinema monochrome with dramatic contrast and fine grain |

---

## Architecture & Pipeline

Potato splits responsibilities cleanly between a native Android camera shell and a cross-platform Rust imaging core:

```text
Camera2 Capture (JPEG / Ultra HDR JPEG_R)
  └─► Phone ISP De-processing ──► Scene-Linear Light (optional Linear Double Exposure)
        ├─► Optical Lens Filters (Black Mist / White Mist / Glare / Atmos 3D)
        ├─► 3D Depth-Aware Xenon Flash (offline MiDaS v2.1 Small + Guided Filter)
        ├─► Exposure-Domain Optics (Vignette & Base-Reflection Halation)
        ├─► Stage-1 48³ Tetrahedral LUT (Spectral Sensitivity · DIR Couplers · H&D Curves)
        ├─► Density-Space Selwyn Film Grain
        ├─► Stage-2 48³ Tetrahedral LUT (Dye Spectra · Coupler Masking · Lab Finish)
        └─► Optional CCD / Quartz Date Stamp ──► Full-Res JPEG + Motion Photo V2
```

### Repository Layout

| Path | Description |
|---|---|
| `core/potato-core/` | Multi-core Rust film engine (`v1.0.0`, UniFFI): Ultra HDR / JPEG decode, 50–200 MP strip renderer, two-stage `48³` tetrahedral LUTs, optical lens filters, 3D Xenon flash, date stamps, and `EditSession` proxy previews. |
| `core/potato-cli/` | Desktop CLI (`v0.2.0`) for batch rendering, contact sheets, EV/flash ladders, curve inspection, and 12–200 MP benchmarks. |
| `core/uniffi-bindgen/` | Local UniFFI Kotlin binding generator invoked automatically during Android builds. |
| `films/` | 18 parametric film emulsion TOMLs and 6 lab finish profiles (`films/finishes/`). |
| `android/` | Android app (`app.potato.camera`): Kotlin, Jetpack Compose, Camera2, OpenGL ES 3.0, Room, DataStore, LiteRT, Motion Photo V2 muxer, and JVM unit tests. |
| `docs/` | Sensitometry references and emulsion data sources ([`docs/film-data-sources.md`](docs/film-data-sources.md)). |
| `scripts/` | Windows PowerShell automation for toolchain setup, Rust NDK builds, MiDaS model fetching, and USB phone installation. |

---

## Download & Install

Download the latest prebuilt APK from the repository's **[Releases](https://github.com/BryanTan0625/Potato/releases)** page and install it on any **Android 10+ (API 29+)** device (`arm64-v8a` / `x86_64`).

---

## Technical Specifications

| Component | Details |
|---|---|
| **Package / Version** | `app.potato.camera` · `v1.0.0` (`versionCode = 4`) |
| **Rust Core / CLI** | `potato-core v1.0.0` · `potato-cli v0.2.0` · `UniFFI 0.28` (Rust 2021) |
| **Android Platform** | `minSdk 29` (Android 10) · `targetSdk 35` · `compileSdk 35` · NDK `27.2.12479018` |
| **Supported ABIs** | `arm64-v8a`, `x86_64` |
| **Build Stack** | JDK 17 · Gradle `8.11.1` · AGP `8.7.3` · Kotlin `2.1.0` · KSP `2.1.0-1.0.29` |
| **UI & Persistence** | Jetpack Compose BOM `2024.12.01` · Material 3 · Room `2.6.1` · DataStore `1.1.7` |
| **On-Device Depth ML** | Google AI Edge LiteRT `2.0.3` · MiDaS v2.1 Small FP16 (`256×256`, SHA-256 verified) |

---

## License

Copyright © 2026 BryanTan0625.

Potato is free software licensed under the **GNU General Public License v3.0 (GPL-3.0)**. See [`LICENSE`](LICENSE) for the full terms.
