param(
    [string]$Ip = '192.168.31.117',
    [switch]$SkipCert
)

$ErrorActionPreference = 'Stop'

$proj = Split-Path -Parent $PSScriptRoot
$tc   = Join-Path $proj '.toolchain'
$gradle = Join-Path $tc 'gradle-8.7\bin\gradle.bat'

if (-not (Test-Path $gradle)) {
    Write-Host "[LanCast] Toolchain missing, running setup (first run downloads about 400 MB)..." -ForegroundColor Yellow
    & (Join-Path $PSScriptRoot 'setup-toolchain.ps1')
}
if (-not (Test-Path $gradle)) {
    Write-Host "[LanCast] ERROR: Gradle still missing." -ForegroundColor Red
    exit 1
}

if (-not $SkipCert) {
    & (Join-Path $PSScriptRoot 'gen-cert.ps1') -Ip $Ip
}

Push-Location $proj
try {
    & $gradle assembleDebug --no-daemon --console=plain
    $code = $LASTEXITCODE
} finally {
    Pop-Location
}

if ($code -ne 0) {
    Write-Host "[LanCast] BUILD FAILED (exit $code)" -ForegroundColor Red
    exit $code
}

$apk = Join-Path $proj 'app\build\outputs\apk\debug\app-debug.apk'
if (-not (Test-Path $apk)) {
    Write-Host "[LanCast] ERROR: APK not produced." -ForegroundColor Red
    exit 1
}

$dist = Join-Path $proj 'dist'
New-Item -ItemType Directory -Force -Path $dist | Out-Null
$out = Join-Path $dist 'LanCast-Receiver.apk'
Copy-Item $apk $out -Force

$mb = [math]::Round((Get-Item $out).Length / 1MB, 1)
Write-Host "[LanCast] APK ready: $out ($mb MB)" -ForegroundColor Green
