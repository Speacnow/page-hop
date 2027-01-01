param(
    [ValidateSet('auto', 'emulator', 'device')]
    [string]$Target = 'auto',
    [switch]$NoBuild,
    [switch]$Window,
    [switch]$Clean,
    [string]$Serial = '',
    [string]$Avd = 'PageFlow_API34',
    [string]$Shot = '',
    [int]$Settle = 3,
    [string]$Shell = '',
    [switch]$Ui,
    [switch]$Log,
    [switch]$KeepSnapshot
)

# One-call dev loop: ensure device -> build -> install -> launch -> screenshot -> logcat.
# Target auto   : reuse a running emulator, otherwise boot the AVD headless (kept running after).
# Target device : the physical phone (wireless); uses install.ps1 so vivo/iQOO dialogs get tapped.
# Example: .\dev.ps1 -Target emulator -Settle 4
#          .\dev.ps1 -Target device -Shell "input tap 540 1600"
#          .\dev.ps1 -NoBuild -Shell "input keyevent 4" -Ui

$ErrorActionPreference = 'Continue'
$root = Split-Path -Parent $PSScriptRoot

$sdk = $env:ANDROID_HOME
if (-not $sdk) { $sdk = $env:ANDROID_SDK_ROOT }
if (-not $sdk) { $sdk = Join-Path $env:LOCALAPPDATA 'Android\Sdk' }
$adb = Join-Path $sdk 'platform-tools\adb.exe'
$emu = Join-Path $sdk 'emulator\emulator.exe'
$apk = Join-Path $root 'app\build\outputs\apk\debug\app-debug.apk'
$pkg = 'com.pagehop.reader'
$act = "$pkg/.LauncherActivity"
$shots = Join-Path $root 'shots'
if (-not (Test-Path $shots)) { New-Item -ItemType Directory -Path $shots | Out-Null }
if (-not (Test-Path $adb)) { Write-Host "adb not found: $adb" -ForegroundColor Red; exit 1 }

function Get-Online {
    $lines = & $adb devices 2>$null
    $out = @()
    foreach ($l in $lines) {
        if ($l -match '^\s*(\S+)\s+device\s*$') { $out += $Matches[1] }
    }
    return $out
}

function Get-EmulatorSerial {
    $e = (Get-Online) | Where-Object { $_ -like 'emulator-*' } | Select-Object -First 1
    if ($e) { return $e }
    return $null
}

function Get-DeviceSerial {
    $all = (Get-Online) | Where-Object { $_ -notlike 'emulator-*' }
    if (-not $all) { return $null }
    # Prefer a LAN address over the Tailscale CGNAT fallback (100.64/10 relays via DERP, ~0.3MB/s).
    $lan = @($all | Where-Object { $_ -match '^(192\.168\.|10\.|172\.(1[6-9]|2[0-9]|3[01])\.)' })
    if ($lan.Count -gt 0) { return $lan[0] }
    return $all[0]
}

function Ensure-Emulator([string]$name) {
    $existing = Get-EmulatorSerial
    if ($existing) { Write-Host "[emu] reuse $existing" -ForegroundColor DarkGray; return $existing }
    if (-not (Test-Path $emu)) { throw "emulator.exe not found: $emu" }
    $avds = @(& $emu -list-avds 2>$null)
    if ($avds -notcontains $name) { throw "AVD '$name' not found; available: $($avds -join ', ')" }

    $sw = [Diagnostics.Stopwatch]::StartNew()
    $emuArgs = @('-avd', $name, '-no-boot-anim', '-netdelay', 'none', '-netspeed', 'full',
        '-gpu', 'swiftshader_indirect')
    if (-not $Window) { $emuArgs += '-no-window' }
    if (-not $KeepSnapshot) { $emuArgs += '-no-snapshot-save' }
    Write-Host "[emu] booting $name (headless=$(-not $Window))" -ForegroundColor Cyan
    Start-Process -FilePath $emu -ArgumentList $emuArgs -WindowStyle Hidden | Out-Null

    $deadline = (Get-Date).AddSeconds(180)
    while ((Get-Date) -lt $deadline) {
        Start-Sleep -Milliseconds 1500
        $s = Get-EmulatorSerial
        if ($s) {
            $b = (& $adb -s $s shell getprop sys.boot_completed 2>$null) -join ''
            if ($b.Trim() -eq '1') {
                $sw.Stop()
                Write-Host ("[emu] booted in {0:N1}s -> {1}" -f $sw.Elapsed.TotalSeconds, $s) -ForegroundColor Green
                return $s
            }
        }
    }
    throw "emulator boot timed out after 180s"
}

function Resolve-Target {
    if ($Serial) { return $Serial }
    if ($Target -eq 'emulator') { return Ensure-Emulator $Avd }
    if ($Target -eq 'device') {
        $d = Get-DeviceSerial
        if ($d) { return $d }
        throw "no physical device online (adb devices); reconnect wireless debugging first"
    }
    # auto: prefer a live emulator, else boot one
    $e = Get-EmulatorSerial
    if ($e) { return $e }
    return Ensure-Emulator $Avd
}

function Run-Adb([string]$serial, [string[]]$adbArgs) {
    return & $adb -s $serial @adbArgs 2>&1
}

try {
    $serial = Resolve-Target
} catch {
    Write-Host "FAIL target: $_" -ForegroundColor Red
    exit 2
}
Write-Host "[dev] serial=$serial" -ForegroundColor Cyan

# ---- build -------------------------------------------------------------
$buildMs = 0
if (-not $NoBuild) {
    $bw = [Diagnostics.Stopwatch]::StartNew()
    Write-Host "[build] assembleDebug ..." -ForegroundColor Cyan
    & (Join-Path $root 'gradlew.bat') -p $root assembleDebug --console=plain 2>&1 | Select-Object -Last 6
    $bw.Stop()
    $buildMs = [int]$bw.Elapsed.TotalMilliseconds
    if ($LASTEXITCODE -ne 0) { Write-Host "FAIL build (exit $LASTEXITCODE)" -ForegroundColor Red; exit 3 }
}
if (-not (Test-Path $apk)) { Write-Host "FAIL apk missing: $apk" -ForegroundColor Red; exit 4 }

# ---- install -----------------------------------------------------------
$iw = [Diagnostics.Stopwatch]::StartNew()
if ($Target -eq 'device' -or $serial -notlike 'emulator-*') {
    & powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $PSScriptRoot 'install.ps1') -Apk $apk -Serial $serial
    $installOk = ($LASTEXITCODE -eq 0)
} else {
    $out = Run-Adb $serial @('install', '-r', '-d', '-t', $apk)
    $installOk = ($out -join ' ') -match 'Success'
}
$iw.Stop()
$installMs = [int]$iw.Elapsed.TotalMilliseconds
if (-not $installOk) { Write-Host "FAIL install" -ForegroundColor Red; ($out | Select-Object -Last 5) | Write-Host; exit 5 }

# ---- launch ------------------------------------------------------------
$null = Run-Adb $serial @('shell', 'input', 'keyevent', 'KEYCODE_WAKEUP')
$null = Run-Adb $serial @('shell', 'wm', 'dismiss-keyguard')
if ($Clean) { $null = Run-Adb $serial @('shell', 'pm', 'clear', $pkg) }
$null = Run-Adb $serial @('shell', 'am', 'force-stop', $pkg)
$startOut = Run-Adb $serial @('shell', 'am', 'start', '-W', '-n', $act)
$total = '?'
foreach ($line in $startOut) { if ($line -match 'TotalTime:\s*(\d+)') { $total = $Matches[1] + 'ms' } }
if ($Settle -gt 0) { Start-Sleep -Seconds $Settle }

# ---- optional interaction ---------------------------------------------
if ($Shell) {
    foreach ($cmd in ($Shell -split '\s*;\s*')) {
        if ($cmd.Trim()) {
            Write-Host "[step] $cmd" -ForegroundColor DarkGray
            $null = Run-Adb $serial @('shell', $cmd)
        }
    }
    if ($Settle -gt 0) { Start-Sleep -Seconds ([Math]::Max(1, [int]($Settle / 2))) }
}

# ---- ui dump -----------------------------------------------------------
if ($Ui) {
    $null = Run-Adb $serial @('shell', 'uiautomator', 'dump', '/sdcard/ui.xml')
    $uiOut = Join-Path $shots 'ui.xml'
    $null = Run-Adb $serial @('exec-out', 'cat', '/sdcard/ui.xml')
    & $adb -s $serial exec-out cat /sdcard/ui.xml 2>$null | Set-Content -Path $uiOut -Encoding UTF8
    Write-Host "[ui] $uiOut" -ForegroundColor DarkGray
}

# ---- screenshot (binary safe through cmd redirection) -----------------
if (-not $Shot) { $Shot = 'dev-' + (Get-Date -Format 'HHmmss') }
if (-not $Shot.EndsWith('.png')) { $Shot += '.png' }
$shotPath = if ([System.IO.Path]::IsPathRooted($Shot)) { $Shot } else { Join-Path $shots $Shot }
$cmdLine = '"' + $adb + '" -s ' + $serial + ' exec-out screencap -p > "' + $shotPath + '"'
$null = & cmd.exe /c $cmdLine
if (-not (Test-Path $shotPath) -or (Get-Item $shotPath).Length -lt 1024) {
    Write-Host "WARN screenshot empty: $shotPath" -ForegroundColor Yellow
}

# ---- logcat ------------------------------------------------------------
$errs = @()
$logOut = Run-Adb $serial @('logcat', '-d', '-v', 'time', '-t', '400')
foreach ($l in $logOut) {
    if ($l -match 'FATAL EXCEPTION|AndroidRuntime.*(E |Exception)|E AndroidRuntime') { $errs += $l }
}
if ($errs.Count -gt 0) {
    Write-Host "[logcat] $($errs.Count) error line(s):" -ForegroundColor Yellow
    $errs | Select-Object -Last 8 | ForEach-Object { Write-Host "  $_" -ForegroundColor Yellow }
}
if ($Log) {
    Write-Host "== logcat tail (Ctrl+C to stop) ==" -ForegroundColor Cyan
    & $adb -s $serial logcat -v time AndroidRuntime:E ActivityManager:E System.err:W
}

$sizeKb = if (Test-Path $shotPath) { [int]((Get-Item $shotPath).Length / 1KB) } else { 0 }
Write-Host ("OK serial={0} build={1:N1}s install={2:N1}s start={3} shot={4} ({5}KB) errors={6}" -f `
        $serial, ($buildMs / 1000), ($installMs / 1000), $total, $shotPath, $sizeKb, $errs.Count) -ForegroundColor Green
Write-Host $shotPath
exit 0
