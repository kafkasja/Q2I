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
.PARAMETER Guided
    For people who double-clicked Q2I-Setup: a short introduction, and if Q2I is already
    installed, a menu (set up again, reconnect only, close the port, quit). Q2I-Setup.cmd
    passes it.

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
    [switch]$DryRun,
    [switch]$Guided
)

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'q2i-common.ps1')
$script:Q2iDryRun = [bool]$DryRun
$Pkg = $script:Q2iPackage
$BridgePort = 5555
$script:StepTotal = if ($ReconnectOnly -or $CloseTcp) { 3 } else { 7 }

function Get-HeadsetIp {
    $r = Invoke-AdbShell 'ip -4 addr show wlan0' 30
    if ($r.ExitCode -eq 0 -and $r.Output -match 'inet (\d+\.\d+\.\d+\.\d+)/') { return $Matches[1] }
    return $null
}

# adb tcpip makes adbd listen on port 5555 until the next reboot. Q2I connects to it
# on localhost; that is its privileged bridge.
function Enable-Bridge {
    Write-Step "Switching on Q2I's system connection (adbd on port $BridgePort)"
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

# The APK to install when -Apk isn't given: a release build in the repository, then the
# APK of a release download (Q2I.apk or Q2I-<version>.apk, next to the tools folder or in
# it; the newest if there are several), then a debug build.
function Find-Q2iApk([string]$RepoRoot) {
    $release = Join-Path $RepoRoot 'app\build\outputs\apk\release\app-release.apk'
    if (Test-Path -LiteralPath $release -PathType Leaf) { return $release }
    $found = @()
    foreach ($dir in @($RepoRoot, $PSScriptRoot)) {
        $found += @(Get-ChildItem -LiteralPath $dir -Filter 'q2i*.apk' -File -ErrorAction SilentlyContinue)
    }
    if ($found.Count -gt 0) { return ($found | Sort-Object LastWriteTime -Descending | Select-Object -First 1).FullName }
    foreach ($c in @(
            (Join-Path $RepoRoot 'app\build\outputs\apk\debug\app-debug.apk'),
            (Join-Path $RepoRoot 'core\build\outputs\apk\debug\core-debug.apk'))) {
        if (Test-Path -LiteralPath $c -PathType Leaf) { return $c }
    }
    return $null
}

# Guided mode with Q2I already installed: what to do. Returns full, reconnect, close or quit.
function Read-SetupChoice {
    Write-Host ''
    Write-Host 'Q2I is already on this headset. What do you want to do?' -ForegroundColor Cyan
    Write-Info '1. Set up Q2I again (also installs a newer Q2I.apk from this folder). Pick this if unsure.'
    Write-Info '2. Reconnect only. Use this after moving the headset to a new Wi-Fi network,'
    Write-Info '   or when Q2I still says "Not connected" after you pressed Reconnect in Q2I.'
    Write-Info '3. Close the open network port (only after Q2I shows "Connected"; needs the USB cable).'
    Write-Info '4. Quit without changing anything.'
    while ($true) {
        try { $a = Read-Host 'Type 1, 2, 3 or 4 and press Enter [1]' } catch { return 'full' }
        switch ("$a".Trim()) {
            '' { return 'full' }
            '1' { return 'full' }
            '2' { return 'reconnect' }
            '3' { return 'close' }
            '4' { return 'quit' }
        }
    }
}

function Write-HeadsetNextSteps {
    Write-Host ''
    Write-Host 'Now, in the headset:' -ForegroundColor Cyan
    Write-Info '1. You can unplug the cable. Put the headset on.'
    Write-Info '2. Open the App Library (the grid of dots on the menu bar). In the menu at the top right'
    Write-Info '   that says "All", choose "Unknown Sources". Open Q2I.'
    Write-Info '3. The headset asks "Allow USB debugging?". This is Q2I connecting to the headset itself.'
    Write-Info '   Tick "Always allow from this computer" and press Allow. It only asks once.'
    Write-Info '4. If it asks "Allow wireless debugging on this network?", tick "Always allow on this network"'
    Write-Info '   and press Allow. That lets Q2I reconnect by itself after a restart.'
    Write-Info '5. Q2I shows a short introduction. Pick a profile, or change nothing.'
    Write-Info 'You only need this computer again if you move the headset to a new Wi-Fi network and'
    Write-Info 'Q2I cannot reconnect: then run Q2I-Setup again and choose "Reconnect only".'
}

# ---------------------------------------------------------------- main

if ($Guided) {
    Write-Host 'Q2I setup' -ForegroundColor Cyan
    Write-Info 'This puts Q2I on your Quest 2 and gives it the permissions it needs. It takes a few minutes.'
    Write-Info 'Keep the headset switched on and plugged in until this window says it is done.'
    if ($DryRun) { Write-Info 'Dry run: nothing on the headset is changed.' }
}

Initialize-Adb $AdbPath
Select-Quest -Address $Address -Serial $Serial

if ($Guided -and -not $ReconnectOnly -and -not $CloseTcp -and (Test-Interactive)) {
    $have = Invoke-AdbShell "pm path $Pkg" 30
    if ($have.ExitCode -eq 0 -and $have.Output -match 'package:') {
        switch (Read-SetupChoice) {
            'reconnect' { $ReconnectOnly = [switch]$true; $script:StepTotal = 3 }
            'close' { $CloseTcp = [switch]$true; $script:StepTotal = 3 }
            'quit' { Write-Host 'Nothing was changed.'; exit 0 }
        }
    }
}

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
Write-Step "Checking the headset's software"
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
Write-Step 'Installing Q2I (this can take a minute)'
$repoRoot = Split-Path $PSScriptRoot -Parent
if ($Apk) {
    if (-not (Test-Path -LiteralPath $Apk -PathType Leaf)) { Exit-WithError "APK not found: $Apk" }
    $apkPath = (Resolve-Path -LiteralPath $Apk).Path
} else {
    $apkPath = Find-Q2iApk $repoRoot
    if (-not $apkPath) {
        Write-Fail 'Q2I.apk was not found.'
        Write-Info 'It belongs in the folder that holds this "tools" folder, as in the Q2I download.'
        Write-Info 'Download the Q2I zip from the Releases page again and extract all of it (right-click > Extract All).'
        Write-Info '(Advanced: pass -Apk <path>.)'
        exit 3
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
Write-Step 'Giving Q2I its permissions'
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

# ---- health check
Write-Step 'Final check'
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
    Write-HeadsetNextSteps
    exit 0
}
if ($problems -gt 0 -or -not $bridgeOk) {
    Write-Host "Setup finished with $problems problem(s)." -ForegroundColor Yellow
    Write-Info 'Look for [fail] lines above. Unplug the cable, plug it back in and run Q2I-Setup again.'
    Write-Info 'If it fails again, see Troubleshooting in the README.'
    exit 5
}
Write-Host 'Setup complete.' -ForegroundColor Green
Write-HeadsetNextSteps
Write-Info "(Advanced: port $BridgePort stays open on your local network until the headset restarts. Once Q2I"
Write-Info ' shows "Connected", you can close it: run Q2I-Setup again and choose 3, or q2i-setup.ps1 -CloseTcp.)'
exit 0
