$ErrorActionPreference = 'Stop'
# Reproducible toolchain installer for Potato (Windows)

Write-Host "1. Installing Microsoft OpenJDK 17..."
winget install --id Microsoft.OpenJDK.17 -e --accept-source-agreements

$sdk = "$env:LOCALAPPDATA\Android\Sdk"
if (-not (Test-Path "$sdk\cmdline-tools\latest\bin\android.exe")) {
    Write-Host "2. Downloading Android Command-Line Tools..."
    New-Item -ItemType Directory -Force "$sdk\cmdline-tools" | Out-Null
    $zip = "$env:TEMP\cmdline-tools.zip"
    Invoke-WebRequest -UseBasicParsing "https://dl.google.com/android/repository/commandlinetools-win-17093898_latest.zip" -OutFile $zip
    Expand-Archive $zip -DestinationPath "$sdk\cmdline-tools\tmp" -Force
    Move-Item "$sdk\cmdline-tools\tmp\cmdline-tools" "$sdk\cmdline-tools\latest" -Force
    Remove-Item -Recurse -Force "$sdk\cmdline-tools\tmp"
}

if (-not $env:JAVA_HOME -or -not (Test-Path (Join-Path $env:JAVA_HOME 'bin\java.exe'))) {
    $jdk = Get-ChildItem "C:\Program Files\Microsoft" -Directory -Filter "jdk-17*" -ErrorAction SilentlyContinue | Select-Object -First 1 -ExpandProperty FullName
    if (-not $jdk) { throw "JAVA_HOME is not set and Microsoft OpenJDK 17 was not found." }
    $env:JAVA_HOME = $jdk
}

Write-Host "3. Installing Android SDK 35, Build-Tools 35, Platform-Tools, and NDK 27..."
& "$sdk\cmdline-tools\latest\bin\android.exe" --no-metrics sdk install "platform-tools" "platforms;android-35" "build-tools;35.0.0" "ndk;27.2.12479018"

Write-Host "4. Installing Rust Android targets & cargo-ndk..."
rustup target add aarch64-linux-android x86_64-linux-android
cargo install cargo-ndk --locked

Write-Host "Toolchain ready!"
