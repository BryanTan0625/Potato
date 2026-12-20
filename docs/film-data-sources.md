# Potato Film Emulsion Data & Color Science Notes

All 18 built-in film stocks in `films/*.toml` and the 6 finish profiles in `films/finishes/*.toml` are modelled physically from published manufacturer sensitometry rather than hand-painted RGB overlays.

## Pipeline overview

1. **Phone de-processing (`color.rs`):** Inverts a generic smartphone display highlight roll-off (`DEPROC_KNEE = 0.55` → `DEPROC_WHITE = 4.0`) and removes the ISP saturation boost (`0.88x`) so the film sees approximate scene-linear light. Ultra HDR (`JPEG_R`) negatives already carry real highlight headroom and skip the tone expansion.
2. **Exposure-domain optics (`pipeline.rs`, `FilmPreviewRenderer.kt`):** EV offset, aspect-normalised lens vignette, and physical base-reflection halation act on scene exposure *before* the emulsion curves.
3. **Stage-1 LUT (`48³`, RGBA16F / f32 tetrahedral):** Maps log2 per-channel scene exposure (`−11 … +6` stops relative to 18% grey) through:
   - Smooth, colorimetrically exact camera-RGB → reflectance spectrum basis (380–730 nm, 5 nm grid),
   - Taking illuminant × layer spectral sensitivities (`sensitivity` / `panchromatic`),
   - DIR-coupler interimage inhibition (`interimage.matrix`),
   - Per-layer smooth characteristic H&D curves (`curves` / `neutral_curve`),
   producing normalised cyan, magenta, and yellow dye densities.
4. **Density-space film grain:** Independent per-layer stochastic fields + a shared coarse clump component, scaled by Selwyn granularity (`σ_D ∝ √D`) and per-layer crystal sizes (coarsest in the blue-sensitive / yellow-dye layer), injected *between* the two LUTs so grain is shaped by the print/scan curve and dye crosstalk.
5. **Stage-2 LUT (`48³`, RGBA16F / f32 tetrahedral):** Converts normalised densities through spectral dye absorption (including unwanted side absorptions and orange coloured-coupler masking for C-41 negatives, or ISO Equivalent Neutral Density normalisation for E-6/K-14 slides, RA-4 paper, and 2383 cinema print) and the stock's finish (`frontier`, `noritsu`, `endura`, `print_2383`, `lightbox`, `bw_print`) directly to perceptual display sRGB.

## Reference datasheets & stock mapping

| Potato ID | Display Name | Reference Emulsion | Manufacturer Publication | Finish | Key Physical Traits Modelled |
|---|---|---|---|---|---|
| `portrait400` | Portrait 400 | Kodak Professional Portra 400 | Kodak E-4050 | `frontier` | Broad overlapping T-grain sensitivities, low matched gammas (~0.59), long highlight shoulder, moderate DIR |
| `portrait160` | Portrait 160 | Kodak Professional Portra 160 | Kodak E-4051 | `frontier` | Ultra-fine grain, lowest C-41 gamma (~0.56), gentle pastel roll-off |
| `gold200` | Gold 200 | Kodak Gold 200 | Kodak E-7022 | `frontier` | Broad consumer sensitivities (warm yellow-leaning foliage), lower blue-layer gamma for golden highlight crossover |
| `ultra400` | Ultra 400 | Kodak UltraMax 400 | Kodak E-7023 | `frontier` | Higher consumer gamma (~0.68), stronger DIR separation, punchier ISO 400 grain |
| `vivid100` | Vivid 100 | Kodak Professional Ektar 100 | Kodak E-4046 | `frontier` | Narrow well-separated records, highest C-41 gamma (~0.73) & strong DIR couplers, micro-fine grain |
| `chrome100` | Chrome 100 | Fujifilm Fujichrome Provia 100F (RDP III) | Fujifilm AF3-036E | `lightbox` | Reversal E-6 (END-normalised unmasked dyes), ~1.38 gamma, deep D-max (3.4), crisp neutral balance |
| `vista50` | Vista 50 | Fujifilm Fujichrome Velvia 50 (RVP 50) | Fujifilm AF3-0221E | `lightbox` | Narrow records with short red peak, steep reversal gamma (~1.56), strongest DIR interimage saturation, tight slide latitude |
| `classic_chrome` | Classic Chrome | Fujicolor Pro 160NS (editorial finish) | Fujifilm AF3-0185E | `noritsu` | Fuji 4th cyan-sensitive layer inhibition lobe on red record, firm Noritsu curve, restrained saturation |
| `superior400` | Superior 400 | Fujicolor Superia X-TRA 400 | Fujifilm AF3-0208E | `frontier` | Fuji 4th colour layer (cool emerald greens), lively ISO 400 street contrast & grain |
| `cine800t` | Cine 800T | CineStill 800T (Kodak Vision3 500T 5219) | Kodak H-1-5219t | `frontier` | 3200 K tungsten balance under mixed ambient light, low cinema gamma, strong base-reflection red halation (rem-jet removed) |
| `mono400` | Mono 400 | Kodak Tri-X 400 (D-76) | Kodak F-4017 | `bw_print` | Panchromatic with extended red response, firm toe, punchy silver-print midtone contrast & gritty grain |
| `monopan400` | Mono Pan 400 | Ilford HP5 Plus 400 (ID-11) | Ilford HP5 Plus Technical Info | `bw_print` | Smooth panchromatic curve, lower negative gamma (~0.58), wide open midtone & shadow latitude |
| `cinema250d` | Cinema 250D | Kodak Vision3 250D (5207) printed onto Kodak 2383 | Kodak H-1-5207 & Kodak 2383 (ECP-2D) | `print_2383` | Daylight T-grain cinema negative optically printed onto steep 2383 print stock (~3.25 gamma, 3.45 D-max) for warm highlights & cool teal shadows |
| `pastel400` | Pastel 400 | Fujicolor Pro 400H | Fujifilm AF3-0181E | `frontier` | Fuji 4th cyan-sensitive colour layer inhibiting red, soft C-41 gammas (~0.56–0.60), airy pastel highlights & cool mint greens |
| `chrome64` | Chrome 64 | Kodak Kodachrome 64 (KR 64) | Kodak K-14 / KR 64 Technical Data | `lightbox` | K-14 reversal contrast (~1.48 gamma, 3.60 D-max), extended long-red peak for deep crimson reds, restrained greens & inky blacks |
| `cine400d` | Cine 400D | CineStill 400D (Kodak Vision3 250D 5207, rem-jet removed) | Kodak H-1-5207 / CineStill 400D | `frontier` | 5500 K daylight cinema negative with rem-jet removed, wide highlight latitude & crimson base-reflection halation |
| `monocine250` | Mono Cine 250 | Kodak Eastman Double-X 5222 (D-96) | Kodak H-1-5222 | `bw_print` | Panchromatic cinema B&W (~0.68 D-96 control gamma, firm toe), dramatic silver-screen contrast & fine motion-picture grain |
| `ember200` | Ember 200 | Harman Phoenix 200 | Harman Phoenix 200 Technical Data | `frontier` | Unmasked clear-base C-41 (`mask = 0`), sharp 548 nm / 665 nm spectral peaks with ~570 nm gap, steep contrast & strong red-orange halation |

## Verification tools

Run from `d:\Potato\core`:

```powershell
cargo test --release -p potato-core
cargo run --release -p potato-cli -- list
cargo run --release -p potato-cli -- render input.jpg --film portrait400 -o out.jpg
cargo run --release -p potato-cli -- contact-sheet -o sheet.jpg
cargo run --release -p potato-cli -- contact-sheet --chart -o colorchecker.jpg
cargo run --release -p potato-cli -- exposure-ladder portrait400 -o ladder_portra400.jpg
cargo run --release -p potato-cli -- flash-ladder portrait400 -o flash_ladder_portra400.jpg
cargo run --release -p potato-cli -- curves portrait400
cargo run --release -p potato-cli -- bench
```
