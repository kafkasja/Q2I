<#
.SYNOPSIS
    Rescue: undo Q2I's package changes from a PC, without using the headset's UI.

.DESCRIPTION
    Reads Q2I's state files from the headset and puts packages back:

      * snapshot.json (taken before Q2I changed anything): re-enables every package that was
        enabled in the snapshot and is disabled now, and puts back the standby bucket and
        background-run setting of every package Q2I put to sleep.
      * only applied.json: re-enables every package Q2I disabled and wakes every package it
        put to sleep.
      * neither: re-enables the catalog's packages that are disabled (except ones that were
        already disabled on a stock headset), after asking.
      * optimizations.json (if present): puts Meta's App Manager back on the battery-saver
        exemption list if Q2I took it off (experimental "let the headset sleep").
      * updates.json (if present): allows system updates again (stops Q2I's update pause) and
        turns Meta's automatic app updates back on.
      * notifications.json (if present): lets apps whose notifications Q2I blocked notify again,
        with the permission flags they had before.
      * quiet.json (if present): puts Do not disturb back to the level it had before quiet mode
        switched it on for a game (only when it is still on as Q2I set it).
      * dns.json (if present): puts Private DNS (the ad or family filter) back exactly as it
        was before Q2I changed it; a setting that wasn't there is deleted again.
      * power.json (if present): lets the headset sleep again if Q2I kept it awake for downloads,
        turns Wi-Fi and Bluetooth back on if the sleep guard turned them off, switches Android's
        battery saver back on if Q2I switched it off, and stops the sleep guard until Q2I is opened.
      * Shell mode: if it is on, switches it off (disables Q2I's starter component), so Horizon
        Home is the headset's home again. Q2I notices and shows that it was switched off from a PC.

    Never reboots the headset and never touches packages that the snapshot, applied.json
    or the catalog don't mention.

        powershell -ExecutionPolicy Bypass -File q2i-restore.ps1 -DryRun
        powershell -ExecutionPolicy Bypass -File q2i-restore.ps1
        powershell -ExecutionPolicy Bypass -File q2i-restore.ps1 -Uninstall

.PARAMETER Address
    Connect over Wi-Fi to ip[:port] instead of USB.
.PARAMETER Serial
    adb serial of the headset when more than one device is connected.
.PARAMETER AdbPath
    Full path to adb.exe if it isn't on PATH or in the Android SDK.
.PARAMETER Uninstall
    Also uninstall Q2I after restoring.
.PARAMETER DryRun
    Print the commands instead of running them.
.PARAMETER Yes
    Don't ask for confirmation.
.PARAMETER Guided
    For people who double-clicked Q2I-Restore: a menu (undo everything, undo everything and
    uninstall Q2I, only show what would be undone, quit). Q2I-Restore.cmd passes it. The
    "Go ahead?" question still comes before anything changes.
.PARAMETER StateFrom
    Folder with snapshot.json / applied.json / optimizations.json / updates.json / quiet.json / notifications.json / dns.json / power.json saved earlier (every run saves a copy and
    prints where). Use it when Q2I's files on the headset are gone.

.NOTES
    Exit codes: 0 ok, 1 error, 2 not a Quest, 3 cancelled, 4 some commands failed.
#>
[CmdletBinding()]
param(
    [string]$Address,
    [string]$Serial,
    [string]$AdbPath,
    [switch]$Uninstall,
    [switch]$DryRun,
    [switch]$Yes,
    [string]$StateFrom,
    [switch]$Guided
)

$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'q2i-common.ps1')
$script:Q2iDryRun = [bool]$DryRun
$Pkg = $script:Q2iPackage
$StateDir = "/sdcard/Android/data/$Pkg/files/state"

# Packages that are disabled on a stock headset. Never re-enable these from the catalog.
$OriginallyDisabled = @('com.meta.credentialsmanager')

# Standby buckets that "am set-standby-bucket" accepts.
$BucketNames = @{ 10 = 'active'; 20 = 'working_set'; 30 = 'frequent'; 40 = 'rare'; 45 = 'restricted' }

$plan = New-Object System.Collections.ArrayList
function Add-Action([string]$Package, [string]$What, [string]$Command) {
    [void]$plan.Add([pscustomobject]@{ Package = $Package; What = $What; Command = $Command })
}

function Get-RunAnyInBackground([string]$Package) {
    $r = Invoke-AdbShell "cmd appops get $Package RUN_ANY_IN_BACKGROUND" 30
    if ($r.Output -match 'RUN_ANY_IN_BACKGROUND: (\w+)') { return $Matches[1] }
    if ($r.Output -match 'No operations') { return 'default' }
    return $null
}

function Get-StringList($Obj, [string]$Name) {
    if (-not (Test-Has $Obj $Name) -or $null -eq $Obj.$Name) { return @() }
    return @($Obj.$Name | ForEach-Object { [string]$_ } | Where-Object { $_ })
}

# ---------------------------------------------------------------- main

if ($Guided -and -not $DryRun -and -not $Uninstall -and (Test-Interactive)) {
    Write-Host 'Q2I restore' -ForegroundColor Cyan
    Write-Info 'This undoes the changes Q2I made on your Quest 2: it switches Meta apps back on, wakes'
    Write-Info 'sleeping apps, allows system updates again and puts back the other settings Q2I changed.'
    Write-Info 'It shows the list first and asks before it changes anything. It never restarts the headset.'
    Write-Host ''
    Write-Info '1. Undo everything Q2I changed and keep Q2I installed.'
    Write-Info '2. Undo everything Q2I changed, then uninstall Q2I.'
    Write-Info '3. Only show what would be undone (changes nothing).'
    Write-Info '4. Quit.'
    $choice = ''
    while ($choice -notmatch '^[1-4]$') {
        try { $choice = "$(Read-Host 'Type 1, 2, 3 or 4 and press Enter [1]')".Trim() } catch { $choice = '1' }
        if ($choice -eq '') { $choice = '1' }
    }
    switch ($choice) {
        '2' { $Uninstall = [switch]$true }
        '3' { $DryRun = [switch]$true; $script:Q2iDryRun = $true }
        '4' { Write-Host 'Nothing was changed.'; exit 0 }
    }
}

Initialize-Adb $AdbPath
Select-Quest -Address $Address -Serial $Serial

# ---- state files
$snapshot = $null
$applied = $null
$optimizations = $null
$updates = $null
$quiet = $null
$notifications = $null
$dns = $null
$power = $null
$StateFiles = @('snapshot.json', 'applied.json', 'optimizations.json', 'updates.json', 'quiet.json', 'notifications.json', 'dns.json', 'power.json')
if ($StateFrom) {
    Write-Step "Reading saved state from $StateFrom"
    if (-not (Test-Path -LiteralPath $StateFrom -PathType Container)) { Exit-WithError "Folder not found: $StateFrom" }
    foreach ($name in $StateFiles) {
        $local = Join-Path $StateFrom $name
        if (-not (Test-Path -LiteralPath $local -PathType Leaf)) { Write-Info "$name not found"; continue }
        $j = Read-JsonFile $local
        if ($null -eq $j) { continue }
        Write-Ok $name
        switch ($name) {
            'snapshot.json' { $snapshot = $j }
            'applied.json' { $applied = $j }
            'optimizations.json' { $optimizations = $j }
            'updates.json' { $updates = $j }
            'quiet.json' { $quiet = $j }
            'notifications.json' { $notifications = $j }
            'dns.json' { $dns = $j }
            'power.json' { $power = $j }
        }
    }
} else {
    Write-Step "Reading Q2I's state from the headset"
    $localDir = Join-Path ([System.IO.Path]::GetTempPath()) ('q2i-restore-' + (Get-Date -Format 'yyyyMMdd-HHmmss'))
    foreach ($name in $StateFiles) {
        $remote = "$StateDir/$name"
        $exists = Invoke-AdbShell "ls $remote" 30
        if ($exists.ExitCode -ne 0) { Write-Info "$name not found"; continue }
        $null = New-Item -ItemType Directory -Path $localDir -Force
        $local = Join-Path $localDir $name
        $r = Invoke-Adb -Arguments @('pull', $remote, $local) -TimeoutSec 60
        if ($r.ExitCode -ne 0 -or -not (Test-Path -LiteralPath $local)) {
            Write-Warn "Could not copy ${name}: $(Get-FirstLine $r.Output)"
            continue
        }
        $j = Read-JsonFile $local
        if ($null -eq $j) { continue }
        Write-Ok "$name (copy saved to $local)"
        switch ($name) {
            'snapshot.json' { $snapshot = $j }
            'applied.json' { $applied = $j }
            'optimizations.json' { $optimizations = $j }
            'updates.json' { $updates = $j }
            'quiet.json' { $quiet = $j }
            'notifications.json' { $notifications = $j }
            'dns.json' { $dns = $j }
            'power.json' { $power = $j }
        }
    }
}

# ---- current state
Write-Step 'Reading the current package state'
$r = Invoke-AdbShell 'pm list packages --user 0' 60
if ($r.ExitCode -ne 0) { Exit-WithError "Could not list packages: $(Get-FirstLine $r.Output)" }
$installed = @{}
foreach ($l in ($r.Output -split "`n")) { if ($l -match '^package:(\S+)') { $installed[$Matches[1]] = $true } }
$r = Invoke-AdbShell 'pm list packages -d --user 0' 60
if ($r.ExitCode -ne 0) { Exit-WithError "Could not list disabled packages: $(Get-FirstLine $r.Output)" }
$disabled = @{}
foreach ($l in ($r.Output -split "`n")) { if ($l -match '^package:(\S+)') { $disabled[$Matches[1]] = $true } }
Write-Ok "$($installed.Count) packages, $($disabled.Count) disabled"

$appliedDisabled = Get-StringList $applied 'disabled'
$appliedSleeping = Get-StringList $applied 'sleeping'
$mode = $null
$askAlways = $false

if ($null -ne $snapshot -and (Test-Has $snapshot 'packages')) {
    $mode = 'snapshot'
    Write-Info "Using snapshot.json$(if (Test-Has $snapshot 'takenAt') { " from $($snapshot.takenAt)" })"
    $snapPkgs = @{}
    foreach ($p in $snapshot.packages.PSObject.Properties) { $snapPkgs[$p.Name] = $p.Value }

    # Current buckets for every package, in one call.
    $buckets = @{}
    $r = Invoke-AdbShell 'am get-standby-bucket' 60
    foreach ($l in ($r.Output -split "`n")) { if ($l -match '^(\S+): (\d+)$') { $buckets[$Matches[1]] = [int]$Matches[2] } }
    $ignored = @{}
    $r = Invoke-AdbShell 'cmd appops query-op RUN_ANY_IN_BACKGROUND ignore' 60
    foreach ($l in ($r.Output -split "`n")) { if ($l.Trim()) { $ignored[$l.Trim()] = $true } }

    foreach ($name in ($snapPkgs.Keys | Sort-Object)) {
        $s = $snapPkgs[$name]
        if (-not $installed.ContainsKey($name)) { continue }
        $wasEnabled = -not ((Test-Has $s 'enabled') -and $s.enabled -eq $false)
        if ($wasEnabled -and $disabled.ContainsKey($name)) {
            Add-Action $name 'enable' "pm enable --user 0 $name"
        }
        # Only packages that look put to sleep are checked; buckets drift on their own.
        $sleeping = ($appliedSleeping -contains $name) -or $ignored.ContainsKey($name) -or
            ($buckets.ContainsKey($name) -and $buckets[$name] -eq 45)
        if (-not $sleeping) { continue }
        if (Test-Has $s 'bucket') {
            $want = [int]$s.bucket
            if ($want -eq 50) { $want = 40 }      # "never" can't be set; rare is the closest
            if ($BucketNames.ContainsKey($want) -and $buckets.ContainsKey($name) -and $buckets[$name] -ne $want) {
                Add-Action $name "bucket $($buckets[$name]) -> $want" "am set-standby-bucket $name $($BucketNames[$want])"
            }
        }
        if (Test-Has $s 'runAnyInBackground') {
            $want = [string]$s.runAnyInBackground
            # The snapshot is a file on shared storage: only a known mode may reach a device command.
            if ($want -cnotmatch '^(default|allow|ignore|deny|foreground)$') {
                Write-Warn "${name}: ignoring an unknown background setting in snapshot.json"
                continue
            }
            $now = Get-RunAnyInBackground $name
            if ($want -and $now -and $now -ne $want) {
                Add-Action $name "background $now -> $want" "cmd appops set $name RUN_ANY_IN_BACKGROUND $want"
            }
        }
    }
    # Packages Q2I changed that the snapshot doesn't cover.
    foreach ($name in $appliedDisabled) {
        if ($snapPkgs.ContainsKey($name) -or -not $disabled.ContainsKey($name)) { continue }
        Add-Action $name 'enable' "pm enable --user 0 $name"
    }
    foreach ($name in $appliedSleeping) {
        if ($snapPkgs.ContainsKey($name) -or -not $installed.ContainsKey($name)) { continue }
        Add-Action $name 'wake: bucket -> active' "am set-standby-bucket $name active"
        Add-Action $name 'wake: background -> default' "cmd appops set $name RUN_ANY_IN_BACKGROUND default"
    }
} elseif ($null -ne $applied) {
    $mode = 'applied'
    Write-Warn 'No snapshot.json; using applied.json instead.'
    foreach ($name in $appliedDisabled) {
        if ($disabled.ContainsKey($name)) { Add-Action $name 'enable' "pm enable --user 0 $name" }
    }
    foreach ($name in $appliedSleeping) {
        if (-not $installed.ContainsKey($name)) { continue }
        Add-Action $name 'wake: bucket -> active' "am set-standby-bucket $name active"
        Add-Action $name 'wake: background -> default' "cmd appops set $name RUN_ANY_IN_BACKGROUND default"
    }
} else {
    $mode = 'catalog'
    $askAlways = $true
    Write-Warn "No state files from Q2I. Falling back to the catalog: re-enabling catalog packages that are disabled."
    $catalogs = Get-Catalogs
    if ($catalogs.Count -eq 0) { Exit-WithError 'No catalog files found next to this script; nothing to go on.' }
    $osBuild = Get-Prop 'ro.build.display.id'
    $use = Get-MatchingCatalogs $catalogs $osBuild (Get-Prop 'ro.product.device')
    if ($use.Count -eq 0) {
        Write-Warn "No catalog for build $osBuild; using all $($catalogs.Count) catalog file(s)."
        $use = $catalogs
    }
    $ids = @{}
    foreach ($c in $use) { foreach ($p in @($c.packages)) { if (Test-Has $p 'id') { $ids[[string]$p.id] = $true } } }
    foreach ($name in ($ids.Keys | Sort-Object)) {
        if (-not $disabled.ContainsKey($name)) { continue }
        if ($OriginallyDisabled -contains $name) { Write-Info "Leaving $name disabled (disabled on a stock headset)"; continue }
        Add-Action $name 'enable' "pm enable --user 0 $name"
    }
}

# ---- optimizations.json: settings outside packages
# Records are history, newest last; only the latest record of each id counts. Unknown ids
# (a newer Q2I) are ignored.
$optLatest = @{}
if ($null -ne $optimizations -and (Test-Has $optimizations 'records') -and $null -ne $optimizations.records) {
    foreach ($rec in @($optimizations.records)) {
        if ($rec -is [System.Management.Automation.PSCustomObject] -and (Test-Has $rec 'id') -and (Test-Has $rec 'status')) { $optLatest[[string]$rec.id] = $rec }
    }
}
$doze = $optLatest['doze_allowlist_ocms']
if ($null -ne $doze -and [string]$doze.status -eq 'applied') {
    # Fixed package and command: nothing from the file reaches the shell.
    Add-Action 'com.oculus.ocms' 'battery saver: exempt again' 'cmd deviceidle sys-whitelist +com.oculus.ocms'
}
$autoSleep = $optLatest['auto_sleep']
$autoSleepNote = $null
if ($null -ne $autoSleep -and [string]$autoSleep.status -ne 'reverted' -and (Test-Has $autoSleep 'settingBefore') -and
        [string]$autoSleep.settingBefore -match '^\d{1,10}$') {
    $min = [math]::Round([long]$autoSleep.settingBefore / 60000)
    $before = if ($min -ge 60 -and $min % 60 -eq 0) { $h = $min / 60; "$h hour$(if ($h -ne 1) { 's' })" } else { "$min minute$(if ($min -ne 1) { 's' })" }
    $autoSleepNote = "Auto sleep was $before before; set it back in Settings > System > Power if you want."
}

# ---- updates.json: system update pause and Meta's automatic app updates
# Fixed components and commands: nothing from the file reaches the shell.
$OcmsAutoUpdate = @(
    'com.oculus.ocms/.updates.auto.AutoUpdateJobService',
    'com.oculus.ocms/.updates.auto.AutoUpdateWhenChargingJobService',
    'com.oculus.ocms/.updates.auto.AutoUpdateOnScreenOffAlarmReceiver'
)
$updateNotes = $false
if ($null -ne $updates -and $updates -is [System.Management.Automation.PSCustomObject]) {
    $osMode = if ((Test-Has $updates 'osMode') -and $null -ne $updates.osMode) { [string]$updates.osMode } else { 'off' }
    if ($osMode -ceq 'paused' -or $osMode -ceq 'updating') {
        Add-Action $Pkg 'update pause: stop' "cmd appops set $Pkg ACTIVATE_VPN default"
        Add-Action $Pkg 'update pause: stop' "am force-stop $Pkg"
        $updateNotes = $true
    }
    if ((Test-Has $updates 'components') -and $updates.components -is [System.Management.Automation.PSCustomObject]) {
        foreach ($prop in @($updates.components.PSObject.Properties | Sort-Object Name)) {
            $comp = [string]$prop.Name
            if ($OcmsAutoUpdate -cnotcontains $comp) { Write-Warn "Skipping an unknown component in updates.json: $comp"; continue }
            switch -CaseSensitive ([string]$prop.Value) {
                'default' { Add-Action 'com.oculus.ocms' 'app auto-updates: back on' "pm default-state --user 0 $comp" }
                'enabled' { Add-Action 'com.oculus.ocms' 'app auto-updates: back on' "pm enable --user 0 $comp" }
                'disabled' { }
                default { Write-Warn "Skipping ${comp}: unknown original state in updates.json" }
            }
        }
    }
}

# ---- quiet.json: Do not disturb that quiet mode switched on for a game
# Only the four fixed levels reach the shell; anything else in the file is ignored.
$DndLevels = @('off', 'priority', 'alarms', 'none')
$quietNote = $null
if ($null -ne $quiet -and (Test-Has $quiet 'journal') -and $quiet.journal -is [System.Management.Automation.PSCustomObject] -and
        (Test-Has $quiet.journal 'previous') -and $null -ne $quiet.journal.previous) {
    $prev = [string]$quiet.journal.previous
    if ($DndLevels -cnotcontains $prev) {
        Write-Warn 'Ignoring an unknown Do not disturb level in quiet.json'
    } else {
        $zen = Invoke-AdbShell 'settings get global zen_mode' 30
        if ($zen.ExitCode -eq 0 -and ([string]$zen.Output).Trim() -eq '1') {
            Add-Action 'android' "Do not disturb: back to $prev" "cmd notification set_dnd $prev"
        } else {
            $quietNote = 'Do not disturb was changed after Q2I switched it on, so it is left as it is.'
        }
    }
}

# ---- dns.json: Private DNS filter (Settings > Internet)
# Only the three Android modes and a checked server name reach the shell; a missing (null)
# original means the setting wasn't there, so it is deleted.
if ($null -ne $dns -and (Test-Has $dns 'original') -and $dns.original -is [System.Management.Automation.PSCustomObject]) {
    $o = $dns.original
    $dnsMode = if ((Test-Has $o 'mode') -and $null -ne $o.mode) { [string]$o.mode } else { $null }
    $dnsSpec = if ((Test-Has $o 'specifier') -and $null -ne $o.specifier) { [string]$o.specifier } else { $null }
    $dnsOk = ($null -eq $dnsMode -or @('off', 'opportunistic', 'hostname') -ccontains $dnsMode) -and
        ($null -eq $dnsSpec -or ($dnsSpec.Length -le 253 -and $dnsSpec -cmatch '^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}$'))
    if (-not $dnsOk) {
        Write-Warn 'Ignoring an unknown Private DNS setting in dns.json'
    } else {
        if ($null -eq $dnsSpec) { Add-Action 'android' 'Private DNS: server back to not set' 'settings delete global private_dns_specifier' }
        else { Add-Action 'android' "Private DNS: server back to $dnsSpec" "settings put global private_dns_specifier $dnsSpec" }
        if ($null -eq $dnsMode) { Add-Action 'android' 'Private DNS: back to automatic (not set)' 'settings delete global private_dns_mode' }
        else { Add-Action 'android' "Private DNS: back to $dnsMode" "settings put global private_dns_mode $dnsMode" }
    }
}

# ---- notifications.json: apps whose notifications Q2I blocked
# Fixed permission and commands; package names are checked and flags come from a fixed list.
$NotifPerm = 'android.permission.POST_NOTIFICATIONS'
$NotifFlags = @{ 'USER_SET' = 'user-set'; 'USER_FIXED' = 'user-fixed'; 'REVIEW_REQUIRED' = 'review-required'; 'REVOKED_COMPAT' = 'revoked-compat'; 'REVOKE_WHEN_REQUESTED' = 'revoke-when-requested' }
if ($null -ne $notifications -and (Test-Has $notifications 'blocked') -and $notifications.blocked -is [System.Management.Automation.PSCustomObject]) {
    foreach ($prop in @($notifications.blocked.PSObject.Properties | Sort-Object Name)) {
        $p = [string]$prop.Name
        if ($p -cnotmatch '^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$' -or $p.Length -gt 255) { Write-Warn 'Skipping an invalid package name in notifications.json'; continue }
        if (-not $installed.ContainsKey($p)) { Write-Info "${p}: not installed; nothing to put back"; continue }
        $orig = if ($prop.Value -is [System.Management.Automation.PSCustomObject] -and (Test-Has $prop.Value 'original')) { $prop.Value.original } else { $null }
        if ($null -eq $orig -or -not (Test-Has $orig 'granted') -or $orig.granted -ne $true) { Write-Warn "${p}: notifications.json says it wasn't allowed before; left as it is"; continue }
        $set = @()
        $bad = $false
        if (Test-Has $orig 'flags') {
            foreach ($f in @($orig.flags)) {
                $name = [string]$f
                if ($NotifFlags.ContainsKey($name) -and $NotifFlags.Keys -ccontains $name) { $set += $NotifFlags[$name] } else { $bad = $true }
            }
        }
        if ($bad) { Write-Warn "${p}: unknown permission flag in notifications.json; skipped"; continue }
        Add-Action $p 'notifications: allowed again' "pm clear-permission-flags --user 0 $p $NotifPerm user-set user-fixed"
        Add-Action $p 'notifications: allowed again' "pm grant --user 0 $p $NotifPerm"
        if ($set.Count -gt 0) { Add-Action $p 'notifications: original flags' "pm set-permission-flags --user 0 $p $NotifPerm $($set -join ' ')" }
    }
}

# ---- power.json: keep-awake for downloads, the sleep guard, Android's battery saver
# Fixed commands only; the file only decides which of them run.
$powerNote = $null
if ($null -ne $power -and $power -is [System.Management.Automation.PSCustomObject]) {
    $cfg = if (Test-Has $power 'config') { $power.config } else { $null }
    $guardOn = $false
    if ($cfg -is [System.Management.Automation.PSCustomObject]) {
        foreach ($flag in @('wifiOff', 'bluetoothOff', 'autoKeepAwake')) { if ((Test-Has $cfg $flag) -and $cfg.$flag -eq $true) { $guardOn = $true } }
        if ((Test-Has $cfg 'powerOffHours') -and "$($cfg.powerOffHours)" -match '^\d{1,2}$' -and [int]$cfg.powerOffHours -gt 0) { $guardOn = $true }
    }
    if ($guardOn -and $installed.ContainsKey($Pkg)) {
        # Stops the sleep guard (and its alarms) until Q2I is opened again; switch the options off in Q2I.
        Add-Action $Pkg 'sleep guard: stop' "am force-stop $Pkg"
        $powerNote = 'The sleep guard is stopped until you open Q2I. Switch its options off in Q2I > Settings > Sleep and downloads.'
    }
    if ((Test-Has $power 'keepAwake') -and $power.keepAwake -is [System.Management.Automation.PSCustomObject]) {
        Add-Action 'com.oculus.vrpowermanager' 'keep awake: let the headset sleep again' 'am broadcast -a com.oculus.vrpowermanager.automation_disable'
    }
    $sl = if (Test-Has $power 'sleep') { $power.sleep } else { $null }
    if ($sl -is [System.Management.Automation.PSCustomObject]) {
        if ((Test-Has $sl 'bluetoothOffByQ2i') -and $sl.bluetoothOffByQ2i -eq $true) {
            Add-Action 'android' 'Bluetooth: back on' 'cmd bluetooth_manager enable'
        }
        if ((Test-Has $sl 'wifiOffByQ2i') -and $sl.wifiOffByQ2i -eq $true) {
            Add-Action 'android' 'Wi-Fi: back on' 'cmd wifi set-wifi-enabled enabled'
        }
    }
    if ((Test-Has $power 'saver') -and $power.saver -is [System.Management.Automation.PSCustomObject]) {
        $lp = Invoke-AdbShell 'settings get global low_power' 30
        if ($lp.ExitCode -eq 0 -and ([string]$lp.Output).Trim() -ne '1') {
            Add-Action 'android' 'battery saver: back on' 'cmd power set-mode 1'
        }
    }
}

# ---- Shell mode: on while Q2I's starter component is enabled (the manifest leaves it disabled)
# Fixed component and commands; nothing from a file reaches the shell.
$ShellStarter = "$Pkg/dev.q2i.shell.ShellStarterReceiver"
$shellNote = $null
if ($installed.ContainsKey($Pkg)) {
    $q = Invoke-AdbShell "cmd package query-receivers --components -a android.intent.action.BOOT_COMPLETED -p $Pkg" 30
    if ($q.ExitCode -ne 0) {
        # Can't tell: disabling an already disabled component is harmless.
        Add-Action $Pkg 'shell mode: off' "pm disable $ShellStarter"
    } elseif ([string]$q.Output -match 'ShellStarterReceiver') {
        Add-Action $Pkg 'shell mode: off' "pm disable $ShellStarter"
    } else {
        $shellNote = 'Shell mode is already off.'
    }
}

# ---- applied.json props: performance and recording-quality properties Q2I set (debug.oculus.*)
# Cleared now instead of waiting for a restart. Only debug.oculus.* names with plain characters reach the shell.
$propNames = @()
if ($null -ne $applied -and (Test-Has $applied 'props') -and $applied.props -is [System.Management.Automation.PSCustomObject]) {
    foreach ($k in @($applied.props.PSObject.Properties | ForEach-Object { [string]$_.Name } | Sort-Object)) {
        if ($k -cnotmatch '^debug\.oculus\.[A-Za-z0-9_.]+$' -or $k.Length -gt 91) { Write-Warn 'Skipping an unknown property name in applied.json'; continue }
        $propNames += $k
        Add-Action 'android' "property: clear $k" "setprop $k ''"
    }
}

# ---- plan
Write-Step "Plan ($mode)"
if ($plan.Count -eq 0) {
    Write-Ok 'Nothing to restore.'
} else {
    foreach ($a in $plan) { Write-Info ("{0,-48} {1}" -f $a.Package, $a.What) }
}
if ($propNames.Count -gt 0) {
    Write-Info "Performance and recording-quality properties set by Q2I ($($propNames -join ', ')) are cleared; any that can't be cleared reset at the next headset restart."
}
if ($autoSleepNote) { Write-Info $autoSleepNote }
if ($quietNote) { Write-Info $quietNote }
if ($shellNote) { Write-Info $shellNote }
if ($powerNote) { Write-Info $powerNote }
if ($updateNotes) {
    Write-Info 'System updates are allowed again. Q2I asks again the next time you pause them.'
    Write-Info 'Open Q2I once so it runs after restarts again (Android keeps a force-stopped app from starting by itself).'
}
if ($Uninstall) { Write-Info "Then uninstall $Pkg." }

if (($plan.Count -gt 0 -or $Uninstall) -and -not $script:Q2iDryRun -and -not $Yes) {
    $answer = ''
    try { $answer = Read-Host 'Go ahead? [y/N]' } catch { $answer = '' }
    if ($answer -notmatch '^(y|yes)$') { Write-Warn 'Cancelled; nothing was changed.'; exit 3 }
} elseif ($askAlways -and $plan.Count -gt 0 -and $script:Q2iDryRun) {
    Write-Info '(A real run asks for confirmation here.)'
}

# ---- run
$failed = 0
if ($plan.Count -gt 0) {
    Write-Step 'Restoring'
    foreach ($a in $plan) {
        $r = Invoke-AdbChange -Arguments @('shell', $a.Command) -TimeoutSec 60
        if ($r.ExitCode -ne 0 -or $r.Output -match 'Exception|Error:') {
            Write-Fail "$($a.Package): $(Get-FirstLine $r.Output)"
            $failed++
        }
    }
}

if ($Uninstall) {
    Write-Step "Uninstalling $Pkg"
    $path = Invoke-AdbShell "pm path $Pkg" 30
    if ($path.Output -notmatch 'package:') {
        Write-Ok "$Pkg is not installed"
    } else {
        $dp = Invoke-AdbShell 'dumpsys device_policy' 60
        if ($dp.Output -match [regex]::Escape($Pkg)) {
            Write-Warn "$Pkg is a device admin/owner; turn off update control in Q2I first or the uninstall fails."
        }
        $r = Invoke-AdbChange -Arguments @('uninstall', $Pkg) -TimeoutSec 120
        if ($r.ExitCode -ne 0 -or $r.Output -match 'Failure') {
            Write-Fail "Uninstall failed: $(Get-FirstLine $r.Output)"
            $failed++
        } elseif (-not $script:Q2iDryRun) {
            Write-Ok 'Uninstalled'
            Write-Info 'Q2I''s bridge key stays authorised until you revoke USB debugging authorisations'
            Write-Info 'in the headset''s developer settings.'
        }
    }
}

Write-Host ''
if ($script:Q2iDryRun) { Write-Host 'Dry run finished; nothing was changed.' -ForegroundColor Magenta; exit 0 }
if ($failed -gt 0) { Write-Host "Finished with $failed failed command(s)." -ForegroundColor Yellow; exit 4 }
Write-Host 'Restore complete. No restart needed.' -ForegroundColor Green
exit 0
