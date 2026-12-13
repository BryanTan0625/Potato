$ErrorActionPreference = 'Stop'
# Builds and installs the debug APK onto a connected USB-debugging Android phone.
$root = Split-Path $PSScriptRoot -Parent
$jdk = Get-ChildItem "C:\Program Files\Microsoft" -Directory -Filter "jdk-17*" | Select-Object -First 1 -ExpandProperty FullName
$env:JAVA_HOME = $jdk
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
$adb = "$env:ANDROID_HOME\platform-tools\adb.exe"

Push-Location (Join-Path $root 'android')
try {
    .\gradlew.bat installDebug
    if ($LASTEXITCODE -ne 0) { throw "installDebug failed" }
    & $adb shell am start -n app.potato.camera/.MainActivity
}
finally {
    Pop-Location
}
