param(
    [string]$Ip = '192.168.31.117',
    [int]$Port = 8443
)

$ErrorActionPreference = 'Stop'

$proj = Split-Path -Parent $PSScriptRoot

# 直接取 Gradle 的构建产物，而不是 dist 里那份副本。
# 之前这里读的是 dist\LanCast-Receiver.apk，那个文件只有 build-apk.ps1 才会刷新，
# 于是单独跑一次 gradle 再打包，就会把上一次的旧 APK 打进去——文件名写着新版本，
# 内容还是旧的。用户装完看到的界面和改之前一模一样，白白多查一轮。
$built = Join-Path $proj 'app\build\outputs\apk\debug\app-debug.apk'
$apk = if (Test-Path $built) { $built } else { Join-Path $proj 'dist\LanCast-Receiver.apk' }

if (-not (Test-Path $apk)) {
    Write-Host "[LanCast] ERROR: APK not found. Run build-apk.ps1 first." -ForegroundColor Red
    exit 1
}

$stamp = Get-Date -Format 'yyyyMMdd-HHmm'
$usb = Join-Path $proj "dist\USB-$stamp"
New-Item -ItemType Directory -Force -Path $usb | Out-Null

# 从 build.gradle.kts 读版本号，APK 文件名带上版本，
# 避免 U 盘里新旧两个同名文件分不清（之前就因为装了旧包白查一轮）。
$gradleFile = Join-Path $proj 'app\build.gradle.kts'
$ver = 'unknown'
if (Test-Path $gradleFile) {
    $m = Select-String -Path $gradleFile -Pattern 'versionName\s*=\s*"([^"]+)"' | Select-Object -First 1
    if ($m) { $ver = $m.Matches[0].Groups[1].Value }
}
$apkName = "LanCast-Receiver-$ver.apk"

Copy-Item $apk (Join-Path $usb $apkName) -Force

$tplPath = Join-Path $PSScriptRoot 'usb-readme-template.txt'
$tpl = Get-Content $tplPath -Encoding UTF8 -Raw
$txt = $tpl.Replace('{{IP}}', $Ip).Replace('{{PORT}}', [string]$Port).Replace('{{VER}}', $ver).Replace('{{APK}}', $apkName)

$readme = Join-Path $usb ([string][char]0x5B89 + [char]0x88C5 + [char]0x8BF4 + [char]0x660E + '.txt')
[System.IO.File]::WriteAllText($readme, $txt, (New-Object System.Text.UTF8Encoding($false)))

$mb = [math]::Round((Get-Item $apk).Length / 1MB, 1)
$builtAt = (Get-Item $apk).LastWriteTime.ToString('yyyy-MM-dd HH:mm:ss')
Write-Host ""
Write-Host "[LanCast] USB folder ready" -ForegroundColor Green
Write-Host "  Path : $usb"
Write-Host "  Files: $apkName ($mb MB) + readme"
Write-Host "  APK built at: $builtAt" -ForegroundColor DarkGray
Write-Host ""
Write-Host "Next: copy this folder to a FAT32 USB stick, plug into the projector," -ForegroundColor Cyan
Write-Host "      install the APK, then open https://$Ip`:$Port from the PC." -ForegroundColor Cyan
Write-Host ""
