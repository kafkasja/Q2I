<#
.SYNOPSIS
    One-time PC setup for Q2I on a Meta Quest: installs the app, grants its permissions
    and switches on the local ADB bridge.

.DESCRIPTION
    Run with the headset plugged in over USB (developer mode on):

        powershell -ExecutionPolicy Bypass -File q2i-setup.ps1

    Q2I reconnects by itself after a headset restart. Only after moving the headset to a
    new Wi-Fi network, or if "Allow wireless debugging?" was declined on the headset, plug
    it in and run:

        powershell -ExecutionPolicy Bypass -File q2i-setup.ps1 -ReconnectOnly

    Port 5555 stays open to the local network until the headset restarts. Once Q2I shows
    "Connected", close it (USB only):

        powershell -ExecutionPolicy Bypass -File q2i-setup.ps1 -CloseTcp

.PARAMETER Apk
    APK to install. Default: the release build in the repository, then the debug build,
    then q2i.apk next to this script. Use release builds for everyday use: a debug build
    lets anyone with USB access read Q2I's connection key.
.PARAMETER Address
    Connect over Wi-Fi to ip[:port] instead of USB.
.PARAMETER Serial
    adb serial of the headset when more than one device is connected.
.PARAMETER AdbPath
    Full path to adb.exe if it isn't on PATH or in the Android SDK.
.PARAMETER ReconnectOnly
    Only switch the bridge back on (adb tcpip 5555). Q2I reconnects by itself after a
    restart; this is only needed on a new Wi-Fi network or when wireless debugging was
    declined on the headset.
.PARAMETER CloseTcp
    Only close port 5555 (adb usb) after Q2I has connected. Needs a USB connection.
.PARAMETER DryRun
    Print the commands that would change the headset instead of running them.

.NOTES
    Exit codes: 0 ok, 1 error, 2 not a Quest, 3 install failed, 4 usage access (the one
    required permission) could not be granted, 5 finished but the health check found
    problems. Optional permissions that can't be granted only print a warning.
#>
[CmdletBinding()]
param(
    [string]$Apk,
    [string]$Address,
    [string]$Serial,
    [string]$AdbPath,
    [switch]$ReconnectOnly,
    [switch]$CloseTcp,
    [switch]$DryRun
)

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'q2i-common.ps1')
$script:Q2iDryRun = [bool]$DryRun
$Pkg = $script:Q2iPackage
$BridgePort = 5555

function Get-HeadsetIp {
    $r = Invoke-AdbShell 'ip -4 addr show wlan0' 30
    if ($r.ExitCode -eq 0 -and $r.Output -match 'inet (\d+\.\d+\.\d+\.\d+)/') { return $Matches[1] }
    return $null
}

# adb tcpip makes adbd listen on port 5555 until the next reboot. Q2I connects to it
# on localhost; that is its privileged bridge.
function Enable-Bridge {
    Write-Step "Switching on the bridge (adbd on port $BridgePort)"
    $ip = Get-HeadsetIp
    $r = Invoke-AdbChange -Arguments @('tcpip', "$BridgePort") -TimeoutSec 30
    if ($r.ExitCode -ne 0) {
        Write-Fail "adb tcpip failed: $(Get-FirstLine $r.Output)"
        return $false
    }
    if (-not $script:Q2iDryRun) {
        # adbd restarts; the USB (or Wi-Fi) connection drops for a moment.
        Start-Sleep -Seconds 3
        if ($script:AdbAddress) {
            $null = Invoke-Process $script:Adb @('connect', $script:AdbAddress) 20
        }
        $null = Invoke-Process $script:Adb @('-s', $script:AdbSerial, 'wait-for-device') 45
        $port = Get-Prop 'service.adb.tcp.port'
        if ($port -eq "$BridgePort") { Write-Ok "adbd is listening on port $BridgePort" }
        else { Write-Warn "Could not confirm the port (service.adb.tcp.port='$port')." }
    }
    if ($ip) {
        Write-Ok "Headset IP: $ip"
        Write-Info "From this PC you can also use: adb connect ${ip}:$BridgePort"
    } else {
        Write-Warn 'Could not read the headset IP (is Wi-Fi on?).'
    }
    return $true
}

# ---------------------------------------------------------------- main

Initialize-Adb $AdbPath
Select-Quest -Address $Address -Serial $Serial

if ($CloseTcp) {
    # Over Wi-Fi, "adb usb" would cut the very connection this script uses.
    if ($Address -or $script:AdbSerial -match ':|_adb') {
        Exit-WithError 'Closing port 5555 needs the headset connected over USB. Plug it in and run this again without -Address.'
    }
    Write-Step "Closing port $BridgePort"
    Write-Info 'Q2I keeps working over wireless debugging; its connection drops for a moment and comes back.'
    $r = Invoke-AdbChange -Arguments @('usb') -TimeoutSec 30
    if ($r.ExitCode -ne 0) { Exit-WithError "adb usb failed: $(Get-FirstLine $r.Output)" }
    Write-Host ''
    Write-Host "Done. Port $BridgePort is closed." -ForegroundColor Green
    exit 0
}

if ($ReconnectOnly) {
    if (-not (Enable-Bridge)) { exit 1 }
    Write-Host ''
    Write-Host 'Done. Q2I can use its bridge again.' -ForegroundColor Green
    exit 0
}

# ---- build / catalog
Write-Step 'Checking the OS build'
$osBuild = Get-Prop 'ro.build.display.id'
$device = Get-Prop 'ro.product.device'
$vros = Get-Prop 'ro.vros.build.version'
Write-Ok "Build $osBuild (device $device, vros $vros)"
$catalogOk = $false
$catalogs = Get-Catalogs
if ($catalogs.Count -eq 0) {
    Write-Warn 'No catalog files found next to this script; cannot check build support.'
} else {
    $match = Get-MatchingCatalogs $catalogs $osBuild $device
    if ($match.Count -gt 0) {
        $catalogOk = $true
        Write-Ok "Catalog: $($match[0].File)"
        if ((Test-Has $match[0] 'vrosBuild') -and $vros -and "$($match[0].vrosBuild)" -ne $vros) {
            Write-Warn "The catalog was made on vros $($match[0].vrosBuild); this headset runs vros $vros."
        }
    } else {
        Write-Warn "No catalog for build $osBuild. Q2I will install, but it won't change any packages on this build."
    }
}

# ---- APK
Write-Step 'Installing Q2I'
$repoRoot = Split-Path $PSScriptRoot -Parent
if ($Apk) {
    if (-not (Test-Path -LiteralPath $Apk -PathType Leaf)) { Exit-WithError "APK not found: $Apk" }
    $apkPath = (Resolve-Path -LiteralPath $Apk).Path
} else {
    $apkPath = $null
    foreach ($c in @(
            (Join-Path $repoRoot 'app\build\outputs\apk\release\app-release.apk'),
            (Join-Path $repoRoot 'app\build\outputs\apk\debug\app-debug.apk'),
            (Join-Path $repoRoot 'core\build\outputs\apk\debug\core-debug.apk'),
            (Join-Path $PSScriptRoot 'q2i.apk'))) {
        if (Test-Path -LiteralPath $c -PathType Leaf) { $apkPath = $c; break }
    }
    if (-not $apkPath) {
        Exit-WithError 'No APK found. Download q2i.apk from the release page into this folder, or pass -Apk <path>.' 3
    }
}
Write-Info "APK: $apkPath"
if ($apkPath -match 'debug') {
    Write-Warn 'This is a debug build. Anyone with USB access to the headset can copy Q2I''s connection key from it.'
    Write-Warn 'Use a release build for everyday use.'
}
$r = Invoke-AdbChange -Arguments @('install', '-r', $apkPath) -TimeoutSec 300
if ($r.ExitCode -ne 0 -or ($r.Output -match 'Failure')) {
    $msg = $r.Output -split "`n" | Where-Object { $_ -match 'Failure|error' } | Select-Object -First 1
    if (-not $msg) { $msg = Get-FirstLine $r.Output }
    Write-Fail "Install failed: $msg"
    if ($r.Output -match 'INSTALL_FAILED_UPDATE_INCOMPATIBLE') {
        Write-Info 'A Q2I build signed with a different key is installed. Run q2i-restore -Uninstall first.'
    }
    exit 3
}
if (-not $script:Q2iDryRun) { Write-Ok 'Installed' }

# ---- permissions
Write-Step 'Granting permissions'
$grantFailed = $false
# Only usage access is required. Without an optional one, Q2I still works; Without says what is missing.
$grants = @(
    @{ Cmd = "appops set $Pkg GET_USAGE_STATS allow"; Name = 'Usage access (GET_USAGE_STATS)'; Required = $true
       Without = 'Q2I cannot tell which apps you use.' },
    @{ Cmd = "pm grant $Pkg android.permission.WRITE_SECURE_SETTINGS"; Name = 'Reconnect after restart (WRITE_SECURE_SETTINGS)'; Required = $false
       Without = 'Q2I cannot switch wireless debugging back on after a restart; run this script with -ReconnectOnly after each restart.' },
    @{ Cmd = "pm grant $Pkg android.permission.PACKAGE_USAGE_STATS"; Name = 'Running apps (PACKAGE_USAGE_STATS)'; Required = $false
       Without = 'Health lists running apps only while the system connection is on.' },
    @{ Cmd = "pm grant $Pkg android.permission.DUMP"; Name = 'Diagnostics (DUMP)'; Required = $false
       Without = 'Health reads heat, controllers and the sleep list only while the system connection is on.' },
    @{ Cmd = "pm grant $Pkg android.permission.BATTERY_STATS"; Name = 'Battery statistics (BATTERY_STATS)'; Required = $false
       Without = 'Some battery details need the system connection.' },
    @{ Cmd = "appops set $Pkg MANAGE_EXTERNAL_STORAGE allow"; Name = 'File access (MANAGE_EXTERNAL_STORAGE)'; Required = $false
       Without = 'Health cannot find old recordings, downloads and duplicate APKs to clean up.' },
    @{ Cmd = "pm grant $Pkg android.permission.POST_NOTIFICATIONS"; Name = 'Notifications'; Required = $false
       Without = 'Q2I cannot show notifications.' },
    @{ Cmd = "appops set $Pkg ACTIVATE_VPN allow"; Name = 'VPN permission (system update pause)'; Required = $false
       Without = 'Q2I asks for the update pause permission in the headset when needed.' }
)
foreach ($g in $grants) {
    $r = Invoke-AdbChange -Arguments @('shell', $g.Cmd) -TimeoutSec 30
    if ($r.ExitCode -eq 0 -and $r.Output -notmatch 'Exception|Error|Security') {
        if (-not $script:Q2iDryRun) { Write-Ok $g.Name }
    } elseif ($g.Required) {
        Write-Fail "$($g.Name): $(Get-FirstLine $r.Output)"
        Write-Info $g.Without
        $grantFailed = $true
    } elseif ($r.Output -match 'has not requested permission|Unknown permission') {
        Write-Info "$($g.Name): not used by this build (skipped)"
    } else {
        Write-Warn "$($g.Name): not granted ($(Get-FirstLine $r.Output)). Optional, setup continues."
        Write-Info $g.Without
    }
}
if ($grantFailed) { Exit-WithError 'Usage access could not be granted.' 4 }

# ---- bridge
$bridgeOk = Enable-Bridge
Write-Host ''
Write-Host 'Next, in the headset:' -ForegroundColor Cyan
Write-Info '1. Put the headset on and open Q2I (Library > Unknown Sources).'
Write-Info '2. Q2I connects to its bridge and the headset asks "Allow USB debugging?".'
Write-Info '   Tick "Always allow from this computer" and press Allow. This is Q2I itself asking,'
Write-Info '   so it only appears once.'
Write-Info '3. Q2I reconnects by itself after a headset restart. Only on a new Wi-Fi network, or if'
Write-Info '   "Allow wireless debugging?" was declined, plug in and run: q2i-setup.ps1 -ReconnectOnly'
Write-Info "Port $BridgePort stays open to your local network until the headset restarts. Once Q2I shows"
Write-Info '"Connected", you can close it with the headset on USB: q2i-setup.ps1 -CloseTcp'

# ---- health check
Write-Step 'Health check'
$problems = 0
$path = Invoke-AdbShell "pm path $Pkg" 30
if ($path.ExitCode -eq 0 -and $path.Output -match 'package:') {
    $dump = (Invoke-AdbShell "dumpsys package $Pkg" 60).Output
    $ver = if ($dump -match 'versionName=(\S+)') { $Matches[1] } else { '?' }
    Write-Ok "Q2I installed (version $ver)"

    $ops = (Invoke-AdbShell "appops get $Pkg GET_USAGE_STATS" 30).Output
    if ($ops -match 'GET_USAGE_STATS: allow') { Write-Ok 'Usage access' } else { Write-Fail 'Usage access not granted'; $problems++ }

    # Optional permissions: a missing one is a warning, never a failed setup.
    foreach ($g in $grants | Where-Object { $_.Cmd -match '^pm grant \S+ android\.permission\.(\S+)$' }) {
        $perm = ($g.Cmd -split '\.')[-1]
        if ($dump -match "android\.permission\.${perm}: granted=true") { Write-Ok $g.Name }
        elseif ($dump -match "android\.permission\.${perm}:") { Write-Warn "$($g.Name) not granted. $($g.Without)" }
    }
    $files = (Invoke-AdbShell "appops get $Pkg MANAGE_EXTERNAL_STORAGE" 30).Output
    if ($files -match 'MANAGE_EXTERNAL_STORAGE: allow') { Write-Ok 'File access (MANAGE_EXTERNAL_STORAGE)' }
    else { Write-Warn 'File access not allowed. Health cannot find old recordings, downloads and duplicate APKs to clean up.' }
    $vpn = (Invoke-AdbShell "appops get $Pkg ACTIVATE_VPN" 30).Output
    if ($vpn -match 'ACTIVATE_VPN: allow') { Write-Ok 'Update pause permission' }
    else { Write-Info 'Q2I asks for the update pause permission in the headset when needed' }
} else {
    Write-Fail 'Q2I is not installed'
    $problems++
}

$port = Get-Prop 'service.adb.tcp.port'
if ($port -eq "$BridgePort") { Write-Ok "Bridge port $BridgePort open" }
else { Write-Fail "Bridge port is not open (service.adb.tcp.port='$port')"; $problems++ }

$ip = Get-HeadsetIp
if ($ip) { Write-Ok "Headset IP $ip" } else { Write-Warn 'No Wi-Fi IP' }

if ($catalogOk) { Write-Ok "Build $osBuild is supported" }
else { Write-Warn "Build $osBuild has no catalog; package changes stay off" }

Write-Host ''
if ($script:Q2iDryRun) {
    Write-Host 'Dry run finished; nothing was changed.' -ForegroundColor Magenta
    exit 0
}
if ($problems -gt 0 -or -not $bridgeOk) {
    Write-Host "Setup finished with $problems problem(s)." -ForegroundColor Yellow
    exit 5
}
Write-Host 'Setup complete.' -ForegroundColor Green
exit 0
