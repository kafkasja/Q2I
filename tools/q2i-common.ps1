# Helpers shared by q2i-setup.ps1 and q2i-restore.ps1. Dot-source it; don't run it directly.
# Compatible with Windows PowerShell 5.1 and PowerShell 7.

Set-StrictMode -Version 2.0

$script:Q2iPackage = 'dev.q2i'
$script:Adb = $null
$script:AdbSerial = $null
$script:AdbAddress = $null
$script:Q2iDryRun = $false

# adb output that means "the connection dropped", as opposed to "the command failed".
# Only these are retried; a real command failure (unknown package, permission not
# declared, ...) is returned straight away.
$script:TransportError = 'no devices/emulators found|device offline|device ''[^'']*'' not found|' +
    'device not found|error: closed|protocol fault|connection reset|failed to connect|' +
    'cannot connect|broken pipe|transport endpoint|device still (connecting|authorizing)|' +
    'unauthorized|connection refused|failed to get feature set|adb: error: failed to read'

# ---------------------------------------------------------------- output

# Steps are numbered ("Step 3 of 7: ...") when a script sets $script:StepTotal.
$script:StepNo = 0
$script:StepTotal = 0
function Write-Step([string]$Message) {
    Write-Host ''
    if ($script:StepTotal -gt 0) {
        $script:StepNo++
        if ($script:StepNo -gt $script:StepTotal) { $script:StepTotal = $script:StepNo }
        Write-Host "Step $($script:StepNo) of $($script:StepTotal): $Message" -ForegroundColor Cyan
    } else {
        Write-Host "==> $Message" -ForegroundColor Cyan
    }
}
function Write-Ok([string]$Message)   { Write-Host "  [ok]   $Message" -ForegroundColor Green }
function Write-Warn([string]$Message) { Write-Host "  [warn] $Message" -ForegroundColor Yellow }
function Write-Fail([string]$Message) { Write-Host "  [fail] $Message" -ForegroundColor Red }
function Write-Info([string]$Message) { Write-Host "         $Message" }
function Write-Dry([string]$Message)  { Write-Host "  [dry-run] $Message" -ForegroundColor Magenta }

function Exit-WithError([string]$Message, [int]$Code = 1) {
    Write-Fail $Message
    exit $Code
}

# True when someone can answer questions (not piped, not run by another program).
function Test-Interactive {
    try { return [Environment]::UserInteractive -and -not [Console]::IsInputRedirected } catch { return $false }
}

# Asks a yes/no question. Enter alone gives $Default. Without a console, returns $Default.
function Read-YesNo([string]$Question, [bool]$Default = $true) {
    if (-not (Test-Interactive)) { return $Default }
    $hint = if ($Default) { '[Y/n]' } else { '[y/N]' }
    try { $a = Read-Host "$Question $hint" } catch { return $Default }
    if ([string]::IsNullOrWhiteSpace($a)) { return $Default }
    return ($a.Trim() -match '^(y|yes)$')
}

# ---------------------------------------------------------------- processes

# Quote one argument for a Windows command line (MSVCRT rules).
function ConvertTo-WinArg([string]$Value) {
    if ($Value.Length -gt 0 -and $Value -notmatch '[\s"]') { return $Value }
    $sb = New-Object System.Text.StringBuilder
    [void]$sb.Append('"')
    $slashes = 0
    foreach ($c in $Value.ToCharArray()) {
        if ($c -eq '\') { $slashes++; continue }
        if ($c -eq '"') {
            [void]$sb.Append('\' * ($slashes * 2 + 1))
            [void]$sb.Append('"')
            $slashes = 0
            continue
        }
        if ($slashes -gt 0) { [void]$sb.Append('\' * $slashes); $slashes = 0 }
        [void]$sb.Append($c)
    }
    [void]$sb.Append('\' * ($slashes * 2))
    [void]$sb.Append('"')
    return $sb.ToString()
}

# Runs a program, captures stdout+stderr, enforces a timeout. Never throws on a
# non-zero exit code (PowerShell 5.1 turns native stderr into errors otherwise).
function Invoke-Process([string]$File, [string[]]$Arguments, [int]$TimeoutSec = 120) {
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = $File
    $psi.Arguments = (@($Arguments | ForEach-Object { ConvertTo-WinArg $_ }) -join ' ')
    $psi.UseShellExecute = $false
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    $psi.CreateNoWindow = $true
    try {
        $p = [System.Diagnostics.Process]::Start($psi)
    } catch {
        return [pscustomobject]@{ ExitCode = 127; Output = "could not start ${File}: $($_.Exception.Message)"; TimedOut = $false }
    }
    $outTask = $p.StandardOutput.ReadToEndAsync()
    $errTask = $p.StandardError.ReadToEndAsync()
    if (-not $p.WaitForExit($TimeoutSec * 1000)) {
        try { $p.Kill() } catch { }
        return [pscustomobject]@{ ExitCode = 124; Output = "timed out after $TimeoutSec s"; TimedOut = $true }
    }
    $p.WaitForExit()
    $text = ($outTask.Result + $errTask.Result) -replace "`r", ''
    return [pscustomobject]@{ ExitCode = $p.ExitCode; Output = $text.Trim(); TimedOut = $false }
}

# ---------------------------------------------------------------- adb discovery

function Find-Adb([string]$Override) {
    if ($Override) {
        if (Test-Path -LiteralPath $Override -PathType Leaf) { return (Resolve-Path -LiteralPath $Override).Path }
        Exit-WithError "adb not found at '$Override'."
    }
    $cmd = Get-Command adb -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($cmd) { return $cmd.Source }
    $candidates = @()
    foreach ($root in @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT)) {
        if ($root) { $candidates += (Join-Path $root 'platform-tools\adb.exe') }
    }
    if ($env:LOCALAPPDATA) { $candidates += (Join-Path $env:LOCALAPPDATA 'Android\Sdk\platform-tools\adb.exe') }
    if ($env:USERPROFILE) {
        $candidates += (Join-Path $env:USERPROFILE 'platform-tools\adb.exe')
        $candidates += (Join-Path $env:USERPROFILE 'Downloads\platform-tools\adb.exe')
    }
    # Where Install-PlatformTools puts it: next to these scripts.
    $candidates += (Join-Path $PSScriptRoot 'platform-tools\adb.exe')
    foreach ($c in $candidates) {
        if (Test-Path -LiteralPath $c -PathType Leaf) { return $c }
    }
    return $null
}

# Downloads Google's official platform-tools into a "platform-tools" folder next to these
# scripts. Nothing is installed system-wide and no admin rights are needed. Returns the
# path of adb.exe, or $null.
function Install-PlatformTools {
    $url = 'https://dl.google.com/android/repository/platform-tools-latest-windows.zip'
    $target = Join-Path $PSScriptRoot 'platform-tools'
    $work = Join-Path $PSScriptRoot ('platform-tools-download-' + [guid]::NewGuid().ToString('N').Substring(0, 8))
    $zip = Join-Path $work 'platform-tools.zip'
    $oldProgress = $ProgressPreference
    try {
        $null = New-Item -ItemType Directory -Path $work -Force
        Write-Info "Downloading $url ..."
        # Windows PowerShell 5.1 may default to old TLS versions.
        try { [Net.ServicePointManager]::SecurityProtocol = [Net.ServicePointManager]::SecurityProtocol -bor [Net.SecurityProtocolType]::Tls12 } catch { }
        $ProgressPreference = 'SilentlyContinue'   # the progress bar makes the download much slower in 5.1
        Invoke-WebRequest -Uri $url -OutFile $zip -UseBasicParsing
        Write-Info 'Unpacking ...'
        Expand-Archive -LiteralPath $zip -DestinationPath $work -Force
        $adb = Join-Path $work 'platform-tools\adb.exe'
        if (-not (Test-Path -LiteralPath $adb -PathType Leaf)) { throw 'the download does not contain platform-tools\adb.exe' }
        $v = Invoke-Process $adb @('version') 30
        if ($v.ExitCode -ne 0 -or $v.Output -notmatch 'Android Debug Bridge') { throw "adb does not run: $(Get-FirstLine $v.Output)" }
        if (Test-Path -LiteralPath $target) { Remove-Item -LiteralPath $target -Recurse -Force }
        Move-Item -LiteralPath (Join-Path $work 'platform-tools') -Destination $target
        return (Join-Path $target 'adb.exe')
    } catch {
        Write-Fail "Could not get adb: $($_.Exception.Message)"
        Write-Info 'Check the internet connection and try again.'
        return $null
    } finally {
        $ProgressPreference = $oldProgress
        if (Test-Path -LiteralPath $work) { Remove-Item -LiteralPath $work -Recurse -Force -ErrorAction SilentlyContinue }
    }
}

function Initialize-Adb([string]$Override) {
    Write-Step 'Finding adb (the tool that talks to the headset)'
    $script:Adb = Find-Adb $Override
    if (-not $script:Adb) {
        Write-Warn 'adb is not on this computer yet.'
        Write-Info 'adb is a free tool from Google (Android SDK Platform-Tools). This script can download it'
        Write-Info "(about 8 MB) into a folder next to it: $(Join-Path $PSScriptRoot 'platform-tools')"
        Write-Info 'Nothing is installed on the computer and no administrator rights are needed.'
        if ((Test-Interactive) -and (Read-YesNo 'Download it now?' $true)) {
            $script:Adb = Install-PlatformTools
        }
    }
    if (-not $script:Adb) {
        Write-Fail 'adb was not found.'
        Write-Info 'Run this again and answer Y to download it, or get it yourself:'
        Write-Info '  https://developer.android.com/tools/releases/platform-tools'
        Write-Info 'Unzip it, then either add the folder to PATH or pass -AdbPath <folder>\adb.exe.'
        exit 1
    }
    $v = Invoke-Process $script:Adb @('version') 30
    $first = ($v.Output -split "`n")[0]
    Write-Ok "$($script:Adb) ($first)"
    # Start the server up front so it doesn't inherit our redirected output handles later.
    $null = Start-Process -FilePath $script:Adb -ArgumentList 'start-server' -NoNewWindow -Wait -PassThru
}

# ---------------------------------------------------------------- adb calls

function Get-FirstLine([string]$Text) {
    $line = ($Text -split "`n" | Where-Object { $_.Trim() } | Select-Object -First 1)
    if ($line) { return $line.Trim() }
    return ''
}

# Reconnect after a dropped connection. Used between retries.
function Restore-AdbConnection {
    if ($script:AdbAddress) {
        $null = Invoke-Process $script:Adb @('connect', $script:AdbAddress) 20
    }
    $args2 = @()
    if ($script:AdbSerial) { $args2 += @('-s', $script:AdbSerial) }
    $args2 += 'wait-for-device'
    $null = Invoke-Process $script:Adb $args2 30
}

# Runs adb against the selected device with up to $Tries attempts. Retries only on
# connection errors; re-runs wait-for-device between attempts.
function Invoke-Adb {
    param(
        [Parameter(Mandatory = $true)][string[]]$Arguments,
        [int]$TimeoutSec = 120,
        [int]$Tries = 3
    )
    $full = @()
    if ($script:AdbSerial) { $full += @('-s', $script:AdbSerial) }
    $full += $Arguments
    $r = $null
    for ($i = 1; $i -le $Tries; $i++) {
        $r = Invoke-Process $script:Adb $full $TimeoutSec
        if ($r.ExitCode -eq 0) { return $r }
        $transport = $r.TimedOut -or ($r.Output -match $script:TransportError)
        if (-not $transport -or $i -eq $Tries) { return $r }
        Write-Warn "adb lost the headset ($(Get-FirstLine $r.Output)); retry $i of $($Tries - 1)..."
        Start-Sleep -Seconds (2 * $i)
        Restore-AdbConnection
    }
    return $r
}

function Invoke-AdbShell([string]$Command, [int]$TimeoutSec = 120) {
    return Invoke-Adb -Arguments @('shell', $Command) -TimeoutSec $TimeoutSec
}

# Same as Invoke-Adb, but for commands that change the headset: prints the command and,
# in dry-run mode, does not run it.
function Invoke-AdbChange {
    param(
        [Parameter(Mandatory = $true)][string[]]$Arguments,
        [int]$TimeoutSec = 120
    )
    $shown = 'adb ' + (@($Arguments | ForEach-Object { if ($_ -match '\s') { "'$_'" } else { $_ } }) -join ' ')
    if ($script:Q2iDryRun) {
        Write-Dry $shown
        return [pscustomobject]@{ ExitCode = 0; Output = ''; TimedOut = $false }
    }
    Write-Info $shown
    return Invoke-Adb -Arguments $Arguments -TimeoutSec $TimeoutSec
}

function Get-Prop([string]$Name) {
    $r = Invoke-AdbShell "getprop $Name" 30
    if ($r.ExitCode -ne 0) { return '' }
    return $r.Output.Trim()
}

# ---------------------------------------------------------------- device selection

# Lists adb devices: Serial, State (device, unauthorized, offline, no permissions, ...) and
# Model (from "adb devices -l"; empty when unknown).
function Get-AdbDevices {
    $r = Invoke-Process $script:Adb @('devices', '-l') 30
    $list = @()
    foreach ($line in ($r.Output -split "`n")) {
        if ($line -match '^(\S+)\s+(no permissions|device|offline|unauthorized|authorizing|connecting|recovery|sideload|bootloader|rescue|host)\b(.*)$') {
            $serial = $Matches[1]; $state = $Matches[2]; $rest = $Matches[3]
            $model = if ($rest -match 'model:(\S+)') { $Matches[1] } else { '' }
            $list += [pscustomobject]@{ Serial = $serial; State = $state; Model = $model }
        }
    }
    return , $list
}

function Test-QuestModel([string]$Model) { return $Model -match 'Quest|hollywood|eureka|seacliff|monterey|panther' }

# What Windows itself sees on USB from Meta (vendor id 2833), so "no headset" can be told
# apart from "headset plugged in but developer mode is off". Returns none, noadb, driver,
# adb, or unknown (not Windows, or the query failed).
function Get-UsbQuestState {
    if ($env:OS -ne 'Windows_NT') { return 'unknown' }
    try {
        $devs = @(Get-CimInstance Win32_PnPEntity -Filter "DeviceID LIKE 'USB\\VID_2833%'" -ErrorAction Stop)
    } catch { return 'unknown' }
    if ($devs.Count -eq 0) { return 'none' }
    if (@($devs | Where-Object { $_.ConfigManagerErrorCode -ne 0 }).Count -gt 0) { return 'driver' }
    if (@($devs | Where-Object { $_.Name -match 'ADB' }).Count -eq 0) { return 'noadb' }
    return 'adb'
}

function Write-NoHeadsetHelp([string]$Usb) {
    if ($Usb -eq 'noadb') {
        Write-Warn 'This computer can see the Quest, but the headset does not allow a debugging connection.'
        Write-Info 'That almost always means developer mode is off. Switch it on in the Meta Horizon phone app:'
        Write-Info '  headset icon > your Quest 2 > Headset settings > Developer mode > on.'
        Write-Info 'Then restart the headset, and unplug and plug the cable back in.'
        return
    }
    if ($Usb -eq 'driver') {
        Write-Warn 'Windows sees the Quest but has a problem with its driver.'
        Write-Info 'Unplug the cable, wait 5 seconds and plug it into a different USB port.'
        Write-Info 'If that does not help, see "Windows does not find the headset" in the README.'
        return
    }
    Write-Info 'No headset found yet. Please check:'
    Write-Info '  1. The headset is on and awake: press its power button, then look inside; the screen should be lit.'
    Write-Info '  2. The USB-C cable is plugged into the headset and directly into this computer (not a USB hub).'
    Write-Info '  3. The cable carries data. Some cables can only charge. The cable that came with the Quest 2 works.'
    Write-Info '     If nothing happens, try another cable or another USB port.'
    Write-Info '  4. Developer mode is on (Meta Horizon phone app > headset icon > Headset settings > Developer mode).'
}

# Waits for exactly one headset and selects it. -Address connects over Wi-Fi first.
function Select-Quest([string]$Address, [string]$Serial, [int]$TimeoutSec = 180) {
    Write-Step 'Connecting to the headset'
    if ($Address) {
        if ($Address -notmatch ':\d+$') { $Address = "${Address}:5555" }
        $script:AdbAddress = $Address
        $Serial = $Address
    }
    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    $nextNote = (Get-Date).AddSeconds(30)
    $hinted = @{}
    $firstPass = $true
    while ($true) {
        if ($script:AdbAddress) {
            $c = Invoke-Process $script:Adb @('connect', $script:AdbAddress) 20
            if ($c.Output -match 'failed|cannot|unable' -and -not $hinted.ContainsKey('connect')) {
                Write-Warn "Could not connect to $($script:AdbAddress): $(Get-FirstLine $c.Output)"
                Write-Info 'Check the IP address and that the headset is awake and on the same network.'
                Write-Info 'After a headset restart, Wi-Fi debugging is off until you run setup over USB (-ReconnectOnly).'
                $hinted['connect'] = $true
            }
        }
        $devices = Get-AdbDevices
        if ($Serial) {
            $match = @($devices | Where-Object { $_.Serial -eq $Serial })
            if ($match.Count -gt 0 -and $match[0].State -eq 'device') { $script:AdbSerial = $Serial; break }
        } else {
            $ready = @($devices | Where-Object { $_.State -eq 'device' })
            # Another Android device (a phone, an emulator) doesn't count when a Quest is there too.
            $quests = @($ready | Where-Object { Test-QuestModel $_.Model })
            if ($quests.Count -ge 1 -and $quests.Count -lt $ready.Count) { $ready = $quests }
            if ($ready.Count -eq 1) { $script:AdbSerial = $ready[0].Serial; break }
            if ($ready.Count -gt 1) {
                $picked = Resolve-SameHeadset $ready
                if ($picked) { $script:AdbSerial = $picked; break }
                Write-Fail 'More than one headset or phone is connected to this computer:'
                foreach ($d in $ready) { Write-Info "$($d.Serial)  $($d.Model)" }
                Write-Info 'Unplug everything except the Quest 2 you want to set up, then run this again.'
                Write-Info '(Advanced: pick one with -Serial <serial> or -Address <ip:port>.)'
                exit 1
            }
        }
        foreach ($d in $devices) {
            if ($d.State -eq 'unauthorized' -and -not $hinted.ContainsKey('unauth')) {
                Write-Warn 'The headset is asking for your permission.'
                Write-Info 'Put the headset on. You should see "Allow USB debugging?".'
                Write-Info 'Tick "Always allow from this computer", then press Allow.'
                Write-Info 'No popup? Unplug the cable, plug it back in and look again.'
                $hinted['unauth'] = $true
            }
            if ($d.State -eq 'offline' -and -not $hinted.ContainsKey('offline')) {
                Write-Warn 'The headset is connected but not answering yet.'
                Write-Info 'Unplug the cable, wait 5 seconds and plug it back in. If that does not help, restart the headset.'
                $hinted['offline'] = $true
            }
            if ($d.State -eq 'no permissions' -and -not $hinted.ContainsKey('perm')) {
                Write-Warn 'This computer does not let adb use the USB connection (Linux: missing udev rules).'
                Write-Info 'Install your system''s "android-udev-rules" or "android-sdk-platform-tools-common" package,'
                Write-Info 'then unplug the headset and plug it back in.'
                $hinted['perm'] = $true
            }
        }
        if (@($devices).Count -eq 0 -and -not $firstPass) {
            $usb = Get-UsbQuestState
            if (-not $hinted.ContainsKey("plug-$usb")) {
                Write-NoHeadsetHelp $usb
                $hinted["plug-$usb"] = $true
            }
        }
        $firstPass = $false
        if ((Get-Date) -gt $deadline) {
            if ((Test-Interactive) -and (Read-YesNo 'Still no headset. Keep waiting?' $true)) {
                $deadline = (Get-Date).AddSeconds($TimeoutSec)
                $nextNote = (Get-Date).AddSeconds(30)
                $hinted = @{}
            } else {
                Exit-WithError "No headset found within $TimeoutSec seconds."
            }
        } elseif ((Get-Date) -gt $nextNote) {
            Write-Info 'Still waiting for the headset... (press Ctrl+C to stop)'
            $nextNote = (Get-Date).AddSeconds(30)
        }
        Start-Sleep -Seconds 2
    }

    $manufacturer = Get-Prop 'ro.product.manufacturer'
    $model = Get-Prop 'ro.product.model'
    if ($model -notmatch 'Quest' -and $manufacturer -notmatch '^(Oculus|Meta)') {
        Exit-WithError "This is not a Meta Quest ($manufacturer $model, serial $($script:AdbSerial))." 2
    }
    Write-Ok "$manufacturer $model ($($script:AdbSerial))"
}

# Several adb entries can be the same headset (USB plus Wi-Fi). Prefer USB in that case.
function Resolve-SameHeadset($Ready) {
    $ids = @{}
    foreach ($d in $Ready) {
        $r = Invoke-Process $script:Adb @('-s', $d.Serial, 'shell', 'getprop ro.serialno') 20
        if ($r.ExitCode -ne 0 -or -not $r.Output) { return $null }
        $ids[$r.Output.Trim()] = $true
    }
    if ($ids.Count -ne 1) { return $null }
    $usb = @($Ready | Where-Object { $_.Serial -notmatch ':\d+$' })
    if ($usb.Count -gt 0) { return $usb[0].Serial }
    return $Ready[0].Serial
}

# ---------------------------------------------------------------- catalog

function Find-CatalogDir {
    foreach ($c in @((Join-Path $PSScriptRoot '..\catalog'), (Join-Path $PSScriptRoot 'catalog'))) {
        if (Test-Path -LiteralPath $c -PathType Container) { return (Resolve-Path -LiteralPath $c).Path }
    }
    return $null
}

function Read-JsonFile([string]$Path) {
    try {
        return (Get-Content -LiteralPath $Path -Raw -Encoding UTF8 | ConvertFrom-Json)
    } catch {
        Write-Warn "Could not parse $(Split-Path $Path -Leaf): $($_.Exception.Message)"
        return $null
    }
}

# All catalog files as objects (with a File property added).
function Get-Catalogs {
    $dir = Find-CatalogDir
    $list = @()
    if (-not $dir) { return , $list }
    foreach ($f in @(Get-ChildItem -LiteralPath $dir -Filter '*.json' -File)) {
        $j = Read-JsonFile $f.FullName
        if ($j -and ($j.PSObject.Properties.Name -contains 'packages')) {
            $j | Add-Member -NotePropertyName File -NotePropertyValue $f.Name -Force
            $list += $j
        }
    }
    return , $list
}

function Test-Has([object]$Obj, [string]$Name) {
    return ($null -ne $Obj) -and ($Obj.PSObject.Properties.Name -contains $Name)
}

# Catalogs whose osBuild matches the headset's build.
function Get-MatchingCatalogs($Catalogs, [string]$OsBuild, [string]$Device) {
    $m = @()
    foreach ($c in $Catalogs) {
        if (-not (Test-Has $c 'osBuild') -or $c.osBuild -ne $OsBuild) { continue }
        if ((Test-Has $c 'device') -and $Device -and $c.device -ne $Device) { continue }
        $m += $c
    }
    return , $m
}
