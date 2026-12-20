# Potato — High-Resolution Analog Film Camera

**Potato** (`app.potato.camera`) is an Android film camera app built with a **Kotlin + Jetpack Compose + Camera2 + OpenGL ES 3.0** shell and a **multi-core Rust film engine (`potato-core` via UniFFI)**.

Unlike conventional film camera apps that cap resolution or bake irreversible filters, Potato:
1. **Probes your phone's real Camera2 hardware** (logical multi-camera lenses, Android 12+ `ULTRA_HIGH_RESOLUTION_SENSOR` 50MP/200MP full-sensor modes, and Android 14+ 10-bit `ImageFormat.JPEG_R` Ultra HDR gain maps) and shoots at the highest resolution & dynamic range exposed by your device.
2. **Matches the live viewfinder 1:1 to the final photo** by generating two-stage `48×48×48` 3D LUTs + halation/vignette/grain parameters from the same Rust film engine for both the OpenGL ES 3.0 preview shader and the full-resolution CPU render.
3. **Stores non-destructive digital negatives** alongside an edit recipe in Room so you can re-edit **exposure (±2.0 EV tactile wheel in 1/3-stop clicks)** after the shot and overwrite the exported `DCIM/Potato` photo with zero generational quality loss.

## Repository Layout

- `core/potato-core/` — Rust film engine (`v1.0.0`, UniFFI): Ultra HDR gain-map + JPEG decoding, zero-copy 50–200MP in-place strip renderer, tetrahedral two-stage `48³` 3D LUTs, separable-Gaussian halation, vignette, scale-invariant grain, and cached `EditSession` proxy previews.
- `core/potato-cli/` — Desktop CLI (`list`, `render`, `contact-sheet`, `exposure-ladder`, `flash-ladder`, `curves`, `bench`).
- `films/*.toml` — 18 parametric film stock definitions (`Portrait 400`, `Portrait 160`, `Gold 200`, `Ultra 400`, `Vivid 100`, `Chrome 100`, `Vista 50`, `Classic Chrome`, `Superior 400`, `Cine 800T`, `Mono 400`, `Mono Pan 400`, `Cinema 250D`, `Pastel 400`, `Chrome 64`, `Cine 400D`, `Mono Cine 250`, `Ember 200`) and 6 finish profiles in `films/finishes/*.toml` (including `print_2383`).
- `android/` — Android app (`minSdk = 29`, `targetSdk = 35`).
- `scripts/` — Windows PowerShell helpers (`install-toolchain.ps1`, `build-rust.ps1`, `install-phone.ps1`).

## Build & Test Commands

```powershell
# Run Rust unit + stress tests & desktop 12MP/50MP/200MP benchmark
cd d:\Potato\core
cargo test --release -p potato-core
cargo run --release -p potato-cli -- bench

# Build Android Debug & Release APKs (automatically cross-compiles Rust arm64-v8a + UniFFI bindings)
cd d:\Potato\android
.\gradlew.bat assembleDebug assembleRelease testDebugUnitTest

# Install and launch on a USB-connected Android phone
powershell -ExecutionPolicy Bypass -File d:\Potato\scripts\install-phone.ps1
```
