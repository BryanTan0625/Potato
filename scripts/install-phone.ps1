$ErrorActionPreference = 'Stop'
# Builds and installs the debug APK onto a connected USB-debugging Android phone.
$root = Split-Path $PSScriptRoot -Parent
if (-not $env:JAVA_HOME -or -not (Test-Path (Join-Path $env:JAVA_HOME 'bin\java.exe'))) {
    $jdk = Get-ChildItem "C:\Program Files\Microsoft" -Directory -Filter "jdk-17*" -ErrorAction SilentlyContinue | Select-Object -First 1 -ExpandProperty FullName
    if (-not $jdk) { throw "JAVA_HOME is not set and Microsoft OpenJDK 17 was not found." }
    $env:JAVA_HOME = $jdk
}
if (-not $env:ANDROID_HOME -or -not (Test-Path $env:ANDROID_HOME)) {
    $env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
}
$adb = Join-Path $env:ANDROID_HOME 'platform-tools\adb.exe'
if (-not (Test-Path $adb)) { throw "adb.exe not found at $adb" }

Push-Location (Join-Path $root 'android')
try {
    .\gradlew.bat installDebug
    if ($LASTEXITCODE -ne 0) { throw "installDebug failed" }
    & $adb shell am start -n app.potato.camera/.MainActivity
    if ($LASTEXITCODE -ne 0) { throw "adb am start failed (exit $LASTEXITCODE)" }
}
finally {
    Pop-Location
}
