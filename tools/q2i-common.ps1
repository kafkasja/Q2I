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

function Write-Step([string]$Message) { Write-Host ''; Write-Host "==> $Message" -ForegroundColor Cyan }
function Write-Ok([string]$Message)   { Write-Host "  [ok]   $Message" -ForegroundColor Green }
function Write-Warn([string]$Message) { Write-Host "  [warn] $Message" -ForegroundColor Yellow }
function Write-Fail([string]$Message) { Write-Host "  [fail] $Message" -ForegroundColor Red }
function Write-Info([string]$Message) { Write-Host "         $Message" }
function Write-Dry([string]$Message)  { Write-Host "  [dry-run] $Message" -ForegroundColor Magenta }

function Exit-WithError([string]$Message, [int]$Code = 1) {
    Write-Fail $Message
    exit $Code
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
    foreach ($c in $candidates) {
        if (Test-Path -LiteralPath $c -PathType Leaf) { return $c }
    }
    return $null
}

function Initialize-Adb([string]$Override) {
    Write-Step 'Looking for adb'
    $script:Adb = Find-Adb $Override
    if (-not $script:Adb) {
        Write-Fail 'adb was not found.'
        Write-Info 'Install the Android SDK Platform-Tools and run this script again:'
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

function Get-AdbDevices {
    $r = Invoke-Process $script:Adb @('devices') 30
    $list = @()
    foreach ($line in ($r.Output -split "`n")) {
        if ($line -match '^(\S+)\s+(device|offline|unauthorized|authorizing|connecting|no permissions.*|recovery|sideload|bootloader)\s*$') {
            $list += [pscustomobject]@{ Serial = $Matches[1]; State = $Matches[2] }
        }
    }
    return , $list
}

# Waits for exactly one headset and selects it. -Address connects over Wi-Fi first.
function Select-Quest([string]$Address, [string]$Serial, [int]$TimeoutSec = 180) {
    Write-Step 'Waiting for the headset'
    if ($Address) {
        if ($Address -notmatch ':\d+$') { $Address = "${Address}:5555" }
        $script:AdbAddress = $Address
        $Serial = $Address
    }
    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    $hinted = @{}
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
            if ($ready.Count -eq 1) { $script:AdbSerial = $ready[0].Serial; break }
            if ($ready.Count -gt 1) {
                $picked = Resolve-SameHeadset $ready
                if ($picked) { $script:AdbSerial = $picked; break }
                Write-Fail 'More than one device is connected:'
                foreach ($d in $ready) { Write-Info $d.Serial }
                Write-Info 'Unplug the others, or pick one with -Serial <serial> or -Address <ip:port>.'
                exit 1
            }
        }
        foreach ($d in $devices) {
            if ($d.State -eq 'unauthorized' -and -not $hinted.ContainsKey('unauth')) {
                Write-Warn 'The headset is waiting for you to allow USB debugging.'
                Write-Info 'Put the headset on, tick "Always allow from this computer" and press Allow.'
                $hinted['unauth'] = $true
            }
            if ($d.State -like 'no permissions*' -and -not $hinted.ContainsKey('perm')) {
                Write-Warn 'adb has no permission to use the USB device (Linux udev rules).'
                $hinted['perm'] = $true
            }
        }
        if (-not $hinted.ContainsKey('plug') -and @($devices).Count -eq 0) {
            Write-Info 'Plug the headset in with a USB cable that carries data, and turn it on.'
            Write-Info 'Developer mode must be enabled in the Meta Horizon phone app.'
            $hinted['plug'] = $true
        }
        if ((Get-Date) -gt $deadline) { Exit-WithError "No headset found within $TimeoutSec seconds." }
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
