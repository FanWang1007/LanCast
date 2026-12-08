param(
    [string]$Ip = '192.168.31.117',
    [int]$Port = 8443,
    [switch]$SkipBuild
)

$ErrorActionPreference = 'Stop'

Write-Host ""
Write-Host "LanCast one-click packaging" -ForegroundColor Cyan
Write-Host "  target : https://$Ip`:$Port"
Write-Host "  project: $(Split-Path -Parent $PSScriptRoot)"
Write-Host ""

if (-not $SkipBuild) {
    & (Join-Path $PSScriptRoot 'build-apk.ps1') -Ip $Ip
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}

& (Join-Path $PSScriptRoot 'make-usb.ps1') -Ip $Ip -Port $Port
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Write-Host "[LanCast] Done. Copy the USB-* folder to a FAT32 stick." -ForegroundColor Green
