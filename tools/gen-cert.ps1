param(
    [string]$Ip = '192.168.31.117'
)

$ErrorActionPreference = 'Stop'

$proj = Split-Path -Parent $PSScriptRoot
$raw  = Join-Path $proj 'app\src\main\res\raw'
New-Item -ItemType Directory -Force -Path $raw | Out-Null

$p12 = Join-Path $raw 'lancast.p12'

$keytool = $null
$cmd = Get-Command keytool -ErrorAction SilentlyContinue
if ($cmd) { $keytool = $cmd.Source }
if (-not $keytool -and $env:JAVA_HOME) {
    $guess = Join-Path $env:JAVA_HOME 'bin\keytool.exe'
    if (Test-Path $guess) { $keytool = $guess }
}
if (-not $keytool) {
    Write-Host "[LanCast] ERROR: keytool not found. Install a JDK first." -ForegroundColor Red
    exit 1
}

if (Test-Path $p12) { Remove-Item $p12 -Force }

# PowerShell 5.1 会把原生命令写到 stderr 的正常进度信息当成异常抛出（NativeCommandError），
# 所以调用期间临时把 ErrorActionPreference 降为 Continue，并且只按退出码判断成败。
$prevEap = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
$ktOut = & $keytool -genkeypair -v -keystore $p12 -storetype PKCS12 -alias lancast `
    -keyalg RSA -keysize 2048 -validity 3650 `
    -storepass lancast -keypass lancast `
    -dname "CN=LanCast Receiver, O=LanCast, C=CN" `
    -ext "SAN=IP:$Ip,IP:127.0.0.1,DNS:localhost" `
    "-J-Dkeystore.pkcs12.keyProtectionAlgorithm=PBEWithSHA1AndDESede" `
    "-J-Dkeystore.pkcs12.certProtectionAlgorithm=PBEWithSHA1AndDESede" 2>&1
$ktCode = $LASTEXITCODE
$ErrorActionPreference = $prevEap

# 上面两个 -J 参数不是可有可无：JDK 18 起 keytool 默认用 PBES2 + AES-256 + HmacSHA256
# 加密 PKCS12，而 Android 自带的安全提供者对这个组合的支持视版本而定，读不出来就会直接
# 回退到 HTTP，getDisplayMedia 随之不可用。强制 DESede(3DES) 的 PBE 是为了兼容旧设备。
# 另外它们必须加引号，否则 PowerShell 会把 "-J-Dkeystore" 当成自己的参数拆掉。

if ($ktCode -ne 0) {
    Write-Host "[LanCast] ERROR: keytool failed (exit $ktCode)." -ForegroundColor Red
    $ktOut | Select-Object -Last 5 | ForEach-Object { Write-Host $_ -ForegroundColor DarkRed }
    exit 1
}

if (-not (Test-Path $p12)) {
    Write-Host "[LanCast] ERROR: certificate generation failed." -ForegroundColor Red
    exit 1
}

Write-Host "[LanCast] Certificate written: $p12" -ForegroundColor Green
Write-Host "[LanCast] SAN includes IP:$Ip  -- regenerate if the projector IP changes." -ForegroundColor DarkGray
