param(
    [switch]$DebugBuild,
    [switch]$UseGarble,
    [switch]$SkipGarble
)

$ErrorActionPreference = "Stop"
$WinRoot = Split-Path -Parent $MyInvocation.MyCommand.Path
$RepoRoot = Split-Path -Parent $WinRoot
$BinDir = Join-Path $WinRoot "bin"
$GoDir = Join-Path $WinRoot "go_core"

$env:Path = "$env:LOCALAPPDATA\Programs\Go\bin;$env:USERPROFILE\go\bin;" +
    $env:Path + ";" +
    [Environment]::GetEnvironmentVariable("Path", "User") + ";" +
    [Environment]::GetEnvironmentVariable("Path", "Machine")

# Load local, gitignored build secrets when the caller did not export them.
$secretsDir = Join-Path $RepoRoot ".secrets"
$secretPairs = @{
    "HOTARU_TELEMETRY_SECRET" = "telemetry_secret.txt"
    "HOTARU_TELEMETRY_URL"    = "telemetry_url.txt"
    "HOTARU_AES_KEY"          = "aes_key.txt"
    "HOTARU_SUB_URL"          = "sub_url.txt"
    "HOTARU_MIRROR_RAW"       = "mirror_raw.txt"
    "HOTARU_MIRROR_CDN"       = "mirror_cdn.txt"
    "HOTARU_MIRROR_CDN_MAIN"  = "mirror_cdn_main.txt"
}
foreach ($k in $secretPairs.Keys) {
    $cur = [Environment]::GetEnvironmentVariable($k)
    $sf = Join-Path $secretsDir $secretPairs[$k]
    if ((-not $cur) -and (Test-Path $sf)) {
        [Environment]::SetEnvironmentVariable($k, (Get-Content $sf -Raw).Trim(), "Process")
    }
}
if (-not $env:HOTARU_TELEMETRY_SECRET) {
    throw "HOTARU_TELEMETRY_SECRET is required (env or .secrets/telemetry_secret.txt)"
}
if (-not $env:HOTARU_AES_KEY) {
    throw "HOTARU_AES_KEY is required (env or .secrets/aes_key.txt)"
}

New-Item -ItemType Directory -Force $BinDir | Out-Null
New-Item -ItemType Directory -Force (Join-Path $BinDir "assets") | Out-Null

Write-Host "[1/4] Building Go Xray-core DLL (libhotarucore.dll)..." -ForegroundColor Cyan
Push-Location $GoDir
try {
    $dllOut = Join-Path $BinDir "libhotarucore.dll"
    $garbleExe = Get-Command garble -ErrorAction SilentlyContinue
    if ($UseGarble -and -not $SkipGarble -and $garbleExe) {
        Write-Host "      Using garble (-seed=random) without -literals bloat" -ForegroundColor Green
        & $garbleExe.Source -seed=random build -buildmode=c-shared -trimpath -ldflags="-s -w" -o $dllOut .
    } else {
        Write-Host "      Using hardened Go build (-trimpath -s -w)" -ForegroundColor Yellow
        go build -buildmode=c-shared -trimpath -ldflags="-s -w" -o $dllOut .
    }
    if ($LASTEXITCODE -ne 0) { throw "Go build failed with exit $LASTEXITCODE" }
    Remove-Item (Join-Path $BinDir "libhotarucore.h") -Force -ErrorAction SilentlyContinue
} finally {
    Pop-Location
}

Write-Host "[2/4] Staging geoip.dat, geosite.dat, and wintun.dll..." -ForegroundColor Cyan
$assetsSrc = Join-Path $RepoRoot "v2rayNG\AndroidLibXrayLite\assets"
$geoipDst = Join-Path $BinDir "assets\geoip.dat"
$geositeDst = Join-Path $BinDir "assets\geosite.dat"
$geoipSrc = Join-Path $assetsSrc "geoip.dat"
$geositeSrc = Join-Path $assetsSrc "geosite.dat"
if ((Test-Path $geoipSrc) -and (Test-Path $geositeSrc)) {
    Copy-Item $geoipSrc $geoipDst -Force
    Copy-Item $geositeSrc $geositeDst -Force
} else {
    if (-not (Test-Path $geoipDst)) {
        Write-Host "      Downloading official geoip.dat..." -ForegroundColor Yellow
        curl.exe -fSL --retry 3 "https://github.com/Loyalsoldier/v2ray-rules-dat/releases/latest/download/geoip.dat" -o $geoipDst
        if ($LASTEXITCODE -ne 0) { throw "Failed downloading geoip.dat" }
    }
    if (-not (Test-Path $geositeDst)) {
        Write-Host "      Downloading official geosite.dat..." -ForegroundColor Yellow
        curl.exe -fSL --retry 3 "https://github.com/Loyalsoldier/v2ray-rules-dat/releases/latest/download/geosite.dat" -o $geositeDst
        if ($LASTEXITCODE -ne 0) { throw "Failed downloading geosite.dat" }
    }
}

$wintunPath = Join-Path $BinDir "wintun.dll"
if (-not (Test-Path $wintunPath)) {
    Write-Host "      Downloading signed wintun.dll (v0.14.1)..." -ForegroundColor Yellow
    $wzip = Join-Path $env:TEMP "wintun-0.14.1.zip"
    $wtmp = Join-Path $env:TEMP "wintun_ext"
    curl.exe -fSL --retry 3 "https://www.wintun.net/builds/wintun-0.14.1.zip" -o $wzip
    if ($LASTEXITCODE -ne 0) { throw "Failed downloading wintun" }
    Remove-Item $wtmp -Recurse -Force -ErrorAction SilentlyContinue
    Expand-Archive -Path $wzip -DestinationPath $wtmp -Force
    Copy-Item (Join-Path $wtmp "wintun\bin\amd64\wintun.dll") $wintunPath -Force
    Remove-Item $wtmp, $wzip -Recurse -Force -ErrorAction SilentlyContinue
}

$singboxPath = Join-Path $BinDir "sing-box.exe"
if (-not (Test-Path $singboxPath)) {
    Write-Host "      Downloading official sing-box.exe (v1.12.12)..." -ForegroundColor Yellow
    $sbZip = Join-Path $env:TEMP "sing-box-1.12.12-windows-amd64.zip"
    $sbTmp = Join-Path $env:TEMP "singbox_ext"
    curl.exe -fSL --retry 3 "https://github.com/SagerNet/sing-box/releases/download/v1.12.12/sing-box-1.12.12-windows-amd64.zip" -o $sbZip
    if ($LASTEXITCODE -ne 0) { throw "Failed downloading sing-box.exe" }
    Remove-Item $sbTmp -Recurse -Force -ErrorAction SilentlyContinue
    Expand-Archive -Path $sbZip -DestinationPath $sbTmp -Force
    $sbExe = Get-ChildItem $sbTmp -Recurse -Filter "sing-box.exe" | Select-Object -First 1
    if (-not $sbExe) { throw "sing-box.exe not found inside archive" }
    Copy-Item $sbExe.FullName $singboxPath -Force
    Remove-Item $sbTmp, $sbZip -Recurse -Force -ErrorAction SilentlyContinue
}

Write-Host "[3/4] Compiling Rust workspace (hotaru_service + hotaru_desktop)..." -ForegroundColor Cyan
Push-Location $WinRoot
try {
    if ($DebugBuild) {
        cargo +stable-x86_64-pc-windows-gnu build -p hotaru_service -p hotaru_desktop
        $targetDir = Join-Path $WinRoot "target\debug"
    } else {
        cargo +stable-x86_64-pc-windows-gnu build --release -p hotaru_service -p hotaru_desktop
        $targetDir = Join-Path $WinRoot "target\release"
    }
    if ($LASTEXITCODE -ne 0) { throw "Cargo build failed with exit $LASTEXITCODE" }

    Write-Host "[4/4] Staging executables into $BinDir..." -ForegroundColor Cyan
    $dstService = Join-Path $BinDir "hotaru_service.exe"
    $srcService = Join-Path $targetDir "hotaru_service.exe"
    try {
        Copy-Item $srcService $dstService -Force -ErrorAction Stop
    } catch {
        $pendingService = "$dstService.new"
        Copy-Item $srcService $pendingService -Force
        Write-Warning "hotaru_service.exe is locked by running HotaruNetService; staged update to hotaru_service.exe.new (stop service as Admin to swap live copy)."
    }
    Copy-Item (Join-Path $targetDir "hotaru_desktop.exe") (Join-Path $BinDir "HotaruNet.exe") -Force
    $wv2Loader = Join-Path $targetDir "WebView2Loader.dll"
    if (Test-Path $wv2Loader) {
        Copy-Item $wv2Loader (Join-Path $BinDir "WebView2Loader.dll") -Force
    }

    $cargoToml = Get-Content (Join-Path $WinRoot "Cargo.toml") -Raw
    $ver = if ($cargoToml -match 'version\s*=\s*"([^"]+)"') { $Matches[1] } else { "2.3.51" }
    $zipName = "HotaruNet_v${ver}_windows_x64.zip"
    $zipOut = Join-Path $BinDir $zipName
    $pkgStage = Join-Path $env:TEMP "hotaru_pkg_$ver"
    Remove-Item $pkgStage -Recurse -Force -ErrorAction SilentlyContinue
    New-Item -ItemType Directory -Force (Join-Path $pkgStage "assets") | Out-Null
    Copy-Item (Join-Path $targetDir "hotaru_desktop.exe") (Join-Path $pkgStage "HotaruNet.exe") -Force
    Copy-Item $srcService (Join-Path $pkgStage "hotaru_service.exe") -Force
    Copy-Item (Join-Path $BinDir "libhotarucore.dll"), (Join-Path $BinDir "wintun.dll") $pkgStage -Force
    if (Test-Path $singboxPath) {
        Copy-Item $singboxPath (Join-Path $pkgStage "sing-box.exe") -Force
    }
    foreach ($helperBin in @("aether.exe", "ciadpi.exe")) {
        $helperPath = Join-Path $BinDir $helperBin
        if (Test-Path $helperPath) {
            Copy-Item $helperPath (Join-Path $pkgStage $helperBin) -Force
        }
    }
    if (Test-Path $wv2Loader) {
        Copy-Item $wv2Loader (Join-Path $pkgStage "WebView2Loader.dll") -Force
    }
    Copy-Item (Join-Path $BinDir "assets\geoip.dat"), (Join-Path $BinDir "assets\geosite.dat") (Join-Path $pkgStage "assets") -Force
    Remove-Item $zipOut -Force -ErrorAction SilentlyContinue
    Compress-Archive -Path (Join-Path $pkgStage "*") -DestinationPath $zipOut -CompressionLevel Optimal
    Remove-Item $pkgStage -Recurse -Force -ErrorAction SilentlyContinue
} finally {
    Pop-Location
}

Write-Host "Build complete! Staged artifacts:" -ForegroundColor Green
Get-ChildItem $BinDir -Recurse | Select-Object FullName, Length
