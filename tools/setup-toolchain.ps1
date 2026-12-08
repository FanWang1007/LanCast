param()

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'

$proj = Split-Path -Parent $PSScriptRoot
$tc   = Join-Path $proj '.toolchain'
$sdk  = Join-Path $tc 'android-sdk'
$gradleHome = Join-Path $tc 'gradle-8.7'

function Say($m)  { Write-Host "[LanCast] $m" -ForegroundColor Cyan }
function Warn($m) { Write-Host "[LanCast] $m" -ForegroundColor Yellow }
function Fail($m) { Write-Host "[LanCast] ERROR: $m" -ForegroundColor Red; exit 1 }

function Get-Json4096 {
    param([string]$Url, [string]$OutFile, [string]$What)
    try {
        Say "Downloading $What"
        Invoke-WebRequest -Uri $Url -OutFile $OutFile -UseBasicParsing -TimeoutSec 600
    } catch {
        Fail @"
Download failed: $What
  url : $Url
  why : $($_.Exception.Message)

Do one of these and re-run:
  1. Check your network / proxy (the machine may need a proxy to reach Google).
  2. Install Android Studio (it ships the SDK), then re-run this script -
     an existing SDK is detected and reused, no download needed.
  3. Manually download the zip, put it under .toolchain\ and unzip it.
"@
    }
}

# ---------- JDK ----------
if (-not (Get-Command java -ErrorAction SilentlyContinue)) {
    Fail "JDK not found. Install JDK 17 or 21 first (https://adoptium.net)."
}
$jv = (& java -version 2>&1 | Select-Object -First 1)
Say "Java: $jv"

if (-not $env:JAVA_HOME) {
    Warn "JAVA_HOME is not set. Gradle may still work, but set it if the build complains."
}

New-Item -ItemType Directory -Force -Path $tc | Out-Null

# ---------- Gradle ----------
$gradle = Join-Path $gradleHome 'bin\gradle.bat'
if (Test-Path $gradle) {
    Say "Gradle already present: $gradleHome"
} else {
    $sys = Get-Command gradle -ErrorAction SilentlyContinue
    if ($sys) {
        Say "Using system Gradle: $($sys.Source)"
        $gradleHome = Split-Path -Parent (Split-Path -Parent $sys.Source)
        $gradle = $sys.Source
    } else {
        $zip = Join-Path $tc 'gradle.zip'
        Get-Json4096 -Url 'https://services.gradle.org/distributions/gradle-8.7-bin.zip' -OutFile $zip -What 'Gradle 8.7 (about 130 MB)'
        Say "Extracting Gradle"
        Expand-Archive -Path $zip -DestinationPath $tc -Force
        Remove-Item $zip -Force
        if (-not (Test-Path $gradle)) { Fail "Gradle extraction failed." }
    }
}

# ---------- Android SDK ----------
function Find-ExistingSdk {
    $cands = @()
    if ($env:ANDROID_HOME)     { $cands += $env:ANDROID_HOME }
    if ($env:ANDROID_SDK_ROOT) { $cands += $env:ANDROID_SDK_ROOT }
    if ($env:LOCALAPPDATA)     { $cands += (Join-Path $env:LOCALAPPDATA 'Android\Sdk') }
    $cands += 'C:\Android\Sdk'
    foreach ($c in $cands) {
        if (-not $c) { continue }
        if (Test-Path (Join-Path $c 'platforms')) { return $c }
    }
    return $null
}

$existing = Find-ExistingSdk
if ($existing) {
    $sdk = $existing
    Say "Reusing existing Android SDK: $sdk"
} else {
    $sdkmgr = Join-Path $sdk 'cmdline-tools\latest\bin\sdkmanager.bat'
    if (-not (Test-Path $sdkmgr)) {
        $zip = Join-Path $tc 'cmdtools.zip'
        Get-Json4096 -Url 'https://dl.google.com/android/repository/commandlinetools-win-11076708_latest.zip' -OutFile $zip -What 'Android command line tools (about 130 MB)'
        Say "Extracting command line tools"
        Expand-Archive -Path $zip -DestinationPath (Join-Path $tc 'cmdtools') -Force
        New-Item -ItemType Directory -Force -Path (Join-Path $sdk 'cmdline-tools') | Out-Null
        Move-Item -Path (Join-Path $tc 'cmdtools\cmdline-tools') -Destination (Join-Path $sdk 'cmdline-tools\latest') -Force
        Remove-Item (Join-Path $tc 'cmdtools') -Recurse -Force
        Remove-Item $zip -Force
    }

    Say "Accepting SDK licenses"
    $yes = ("y`n" * 40)
    $yes | & $sdkmgr "--sdk_root=$sdk" --licenses | Out-Null

    Say "Installing platform-tools / platforms;android-34 / build-tools;34.0.0"
    & $sdkmgr "--sdk_root=$sdk" "platform-tools" "platforms;android-34" "build-tools;34.0.0"
}

# ---------- local.properties ----------
$escapedSdk = $sdk -replace '\\', '\\'
$lp = Join-Path $proj 'local.properties'
"sdk.dir=$escapedSdk" | Set-Content -Encoding ASCII $lp
Say "Wrote local.properties -> $escapedSdk"

$has34 = Test-Path (Join-Path $sdk 'platforms\android-34')
if (-not $has34) {
    Warn "platforms\android-34 not found. Gradle will try to auto-download it (licenses must be accepted)."
}

Say "Toolchain ready."
Write-Host "  gradle : $gradle"
Write-Host "  sdk    : $sdk"
