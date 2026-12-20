# Downloads the offline MiDaS v2.1 Small (FP16, 256x256, NHWC) LiteRT depth model
# used by Potato's 3D Depth-Aware Xenon Film Flash engine.
param(
    [switch]$Force
)

$ErrorActionPreference = "Stop"

$repoRoot = Split-Path -Parent $PSScriptRoot
$modelsDir = Join-Path $repoRoot "android\app\src\main\assets\models"
$destFile = Join-Path $modelsDir "midas_small_256_fp16.tflite"
$url = "https://huggingface.co/litert-community/MiDaS-small/resolve/main/midas_small_256_fp16.tflite"
$expectedMinBytes = 30000000
$expectedSha256 = "bec9bce704789e504ec306196fcb0aabe90fd25c2b9d7db382339741950890ca"

New-Item -ItemType Directory -Force -Path $modelsDir | Out-Null

if ((Test-Path $destFile) -and (-not $Force)) {
    $len = (Get-Item $destFile).Length
    if ($len -ge $expectedMinBytes) {
        $existingHash = (Get-FileHash -Algorithm SHA256 $destFile).Hash.ToLower()
        if ($existingHash -eq $expectedSha256) {
            Write-Host "MiDaS depth model already present and verified ($len bytes): $destFile"
            exit 0
        }
        Write-Warning "Existing MiDaS model checksum mismatch ($existingHash); re-downloading..."
    }
}

Write-Host "Downloading MiDaS v2.1 Small (FP16, ~33 MB) from HuggingFace litert-community..."
$tmpFile = "$destFile.tmp"
try {
    Invoke-WebRequest -Uri $url -OutFile $tmpFile -MaximumRedirection 5 -UseBasicParsing
    $len = (Get-Item $tmpFile).Length
    if ($len -lt $expectedMinBytes) {
        throw "Downloaded model is unexpectedly small ($len bytes)"
    }
    $hash = (Get-FileHash -Algorithm SHA256 $tmpFile).Hash.ToLower()
    if ($hash -ne $expectedSha256) {
        throw "Downloaded MiDaS model SHA-256 mismatch: expected $expectedSha256, got $hash"
    }
    Move-Item -Force $tmpFile $destFile
    Write-Host "Saved $destFile ($len bytes, sha256=$hash)"
} catch {
    if (Test-Path $tmpFile) { Remove-Item -Force $tmpFile }
    throw
}
