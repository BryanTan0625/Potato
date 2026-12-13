$ErrorActionPreference = 'Stop'
# Builds potato-core for Android (arm64-v8a + x86_64) and generates Android-safe Kotlin bindings.
$root = Split-Path $PSScriptRoot -Parent
$ndkVersion = '27.2.12479018'
if (-not $env:ANDROID_NDK_HOME) {
    $sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }
    $env:ANDROID_NDK_HOME = Join-Path $sdk "ndk\$ndkVersion"
}
if (-not (Test-Path $env:ANDROID_NDK_HOME)) { throw "Android NDK not found at $env:ANDROID_NDK_HOME" }

$jniOut = Join-Path $root 'android\app\build\generated\jniLibs'
$kotlinOut = Join-Path $root 'android\app\build\generated\uniffi\kotlin'

Push-Location (Join-Path $root 'core')
try {
    cargo ndk -t arm64-v8a -t x86_64 -P 29 -o $jniOut build --release -p potato-core
    if ($LASTEXITCODE -ne 0) { throw "cargo ndk build failed" }

    $lib = 'target\aarch64-linux-android\release\libpotato_core.so'
    cargo run --quiet --release -p uniffi-bindgen -- generate --library $lib --config potato-core\uniffi.toml --language kotlin --out-dir $kotlinOut --no-format
    if ($LASTEXITCODE -ne 0) { throw "uniffi-bindgen failed" }
}
finally {
    Pop-Location
}
