# ByteHole - Windows network tuning.
# Runs as administrator. "apply" records the current values first, in a file and in a copy only administrators can
# change. "restore" puts those back, from the copy when the file is gone, and what Windows ships with wherever a value
# is missing or refused, so it always ends with Overdrive off.
param(
    [Parameter(Mandatory)][ValidateSet('apply', 'restore')][string]$Mode,
    [Parameter(Mandatory)][string]$Snapshot,
    [Parameter(Mandatory)][string]$Program,
    [switch]$SkipScan
)
$ErrorActionPreference = 'Stop'

$RuleName = 'ByteHole (incoming peers)'
$OldRuleName = 'Greedy Torrent (incoming peers)'
$HighPerformance = '8c5e7fda-e8bf-4a96-9a85-a6e23a8c635c'
$PowerSaver = 'a1841308-3541-4fab-bc81-f71556f20b4a'
$Balanced = '381b4222-f694-41f0-9685-ff5bb260df2e'
$Guid = '[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}'
$Multimedia = 'HKLM:\SOFTWARE\Microsoft\Windows NT\CurrentVersion\Multimedia\SystemProfile'
# Where the copy of the record is kept: one line of base64, so that no quote or accent in it can go wrong.
$CopyKey = 'HKLM:\SOFTWARE\ByteHole'
$CopyName = 'OverdriveBefore'
$Marker = Join-Path (Split-Path -Parent $Snapshot) 'overdrive-applied'
$WifiGroup = '19cbb8fa-5279-450e-9fac-8a3d5fedd0c1'
$WifiPowerSaving = '12bbebe6-58d6-4636-95bb-3217ef867c1a'
# What Windows ships with.
$DefaultThrottling = '0000000a'

$script:done = @()
$script:failed = @()

# Runs a Windows tool and returns what it printed. Its complaints must not stop the script by themselves: under
# 'Stop', Windows PowerShell turns a tool's error output into an exception, whatever the tool's exit code says.
function Read-Tool([string]$Tool, [string[]]$Arguments) {
    $ErrorActionPreference = 'Continue'
    return (& $Tool @Arguments 2>&1 | Out-String)
}

function Invoke-Tool([string]$Tool, [string[]]$Arguments) {
    Read-Tool $Tool $Arguments | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "$Tool $($Arguments -join ' ') failed with code $LASTEXITCODE" }
}

# Runs one step; a setting this edition of Windows lacks must not stop the others.
function Step([string]$Name, [scriptblock]$Body) {
    try { & $Body; $script:done += $Name } catch { $script:failed += "$Name ($($_.Exception.Message))" }
}

# Puts one setting back: the saved value when there is a usable one, and what Windows ships with when there is not
# or when Windows refuses it.
function Restore-Setting([string]$Name, [scriptblock]$Saved, [scriptblock]$Default) {
    if ($Saved) {
        try { & $Saved; $script:done += $Name; return } catch { }
    }
    try { & $Default; $script:done += "$Name (Windows default)" }
    catch { $script:failed += "$Name ($($_.Exception.Message))" }
}

function Get-WifiPowerSaving([string]$Plan) {
    # The last two hex values are the plugged-in and battery settings, in every display language.
    $values = [regex]::Matches((Read-Tool powercfg @('/query', $Plan, $WifiGroup, $WifiPowerSaving)), '0x[0-9a-fA-F]{8}')
    if ($values.Count -lt 2) { return $null }
    return [Convert]::ToInt32($values[$values.Count - 2].Value, 16)
}

function Set-WifiPowerSaving([string]$Plan, [int]$Level) {
    if ($Level -lt 0 -or $Level -gt 3) { throw "$Level is not a Wi-Fi power saving level" }
    Invoke-Tool powercfg @('/setacvalueindex', $Plan, $WifiGroup, $WifiPowerSaving, "$Level")
    Invoke-Tool powercfg @('/setactive', 'SCHEME_CURRENT')
}

function Get-PowerPlan {
    return [regex]::Match((Read-Tool powercfg @('/getactivescheme')), $Guid).Value
}

# For when the plan from before Overdrive is unknown or gone. Only the plan Overdrive chose is changed: any other one
# is the user's own. Many newer laptops have no Power saver plan, and then Balanced is what Windows ships with.
function Set-FallbackPlan {
    if ((Get-PowerPlan) -ne $HighPerformance) { return }
    try { Invoke-Tool powercfg @('/setactive', $PowerSaver); $script:done += 'Power plan: Power saver' }
    catch { Invoke-Tool powercfg @('/setactive', $Balanced); $script:done += 'Power plan: Balanced' }
}

function Set-Throttling([string]$Hex) {
    Invoke-Tool reg.exe @('add', $Multimedia.Replace('HKLM:', 'HKLM'), '/v', 'NetworkThrottlingIndex', '/t', 'REG_DWORD', '/d', "0x$Hex", '/f')
}

# The current value of something, or nothing when this Windows cannot say.
function Read-Value([scriptblock]$Body) {
    try { return (& $Body) } catch { return $null }
}

function Remove-FirewallRules {
    try { Remove-NetFirewallRule -DisplayName $RuleName, $OldRuleName -ErrorAction SilentlyContinue }
    catch {
        # Without the firewall cmdlets, netsh does the same. It reports a rule that is not there as an error.
        foreach ($name in $RuleName, $OldRuleName) { Read-Tool netsh @('advfirewall', 'firewall', 'delete', 'rule', "name=$name") | Out-Null }
    }
}

# Takes ByteHole off Defender's list of programs whose writes go unscanned.
function Remove-ScanExclusion([string[]]$Paths) {
    foreach ($path in $Paths) {
        try { Remove-MpPreference -ExclusionProcess $path }
        catch {
            $problem = $_
            # With another antivirus in charge Defender answers nothing, and then it holds no exception either.
            $still = $false
            try { $still = @((Get-MpPreference).ExclusionProcess) -contains $path } catch { }
            if ($still) { throw $problem }
        }
    }
}

function Read-Copy {
    $text = Read-Value { (Get-ItemProperty -Path $CopyKey -Name $CopyName -ErrorAction SilentlyContinue).$CopyName }
    if (-not $text) { return $null }
    return [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($text))
}

# The record of the original values: the file, or else the copy, or nothing when neither can be read.
function Read-Record {
    foreach ($source in { Get-Content -LiteralPath $Snapshot -Raw -Encoding UTF8 -ErrorAction Stop }, { Read-Copy }) {
        $record = Read-Value { & $source | ConvertFrom-Json }
        if ($record -is [Management.Automation.PSCustomObject]) { return $record }
    }
    return $null
}

function Save-Record($Record) {
    $json = $Record | ConvertTo-Json
    Set-Content -LiteralPath $Snapshot -Value $json -Encoding UTF8
    # The file alone is enough to go back, so a copy that cannot be made is no reason to stop.
    try {
        if (-not (Test-Path -Path $CopyKey)) { New-Item -Path $CopyKey -Force | Out-Null }
        Set-ItemProperty -Path $CopyKey -Name $CopyName -Value ([Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($json)))
    }
    catch { Write-Output "The copy of the record could not be made: $($_.Exception.Message)" }
}

# Whether an earlier Overdrive was never undone. The values Windows has then are not all the user's own.
function Test-Leftovers {
    if (Test-Path -LiteralPath $Marker) { return $true }
    return $null -ne (Read-Value { Get-NetFirewallRule -DisplayName $RuleName, $OldRuleName -ErrorAction SilentlyContinue })
}

function Test-Unthrottled($Value) { return "$Value" -in '-1', '4294967295' }

# The values Windows has now, minus those an earlier Overdrive left behind.
function New-Record {
    $left = Test-Leftovers
    $tcp = Read-Value { Get-NetTCPSetting -SettingName Internet }
    $power = "$(Read-Value { Get-PowerPlan })"
    $throttling = Read-Value { (Get-ItemProperty -Path $Multimedia -Name NetworkThrottlingIndex -ErrorAction SilentlyContinue).NetworkThrottlingIndex }
    if ($left -and $power -eq $HighPerformance) { $power = '' }
    if ($left -and (Test-Unthrottled $throttling)) { $throttling = 10 }
    # Wi-Fi is changed in the plan Overdrive switches to, which is not the one in use now.
    $wifiPlan = $HighPerformance
    $wifi = Read-Value { Get-WifiPowerSaving $wifiPlan }
    if ($null -eq $wifi) {
        $wifiPlan = Read-Value { Get-PowerPlan }
        $wifi = Read-Value { Get-WifiPowerSaving $wifiPlan }
    }
    # An exception the user made before Overdrive stays theirs.
    $theirs = $SkipScan -and -not $left -and (@(Read-Value { (Get-MpPreference).ExclusionProcess }) -contains $Program)
    return [pscustomobject][ordered]@{
        autoTuning = "$($tcp.AutoTuningLevelLocal)"
        heuristics = "$($tcp.ScalingHeuristics)"
        rss        = "$(Read-Value { (Get-NetOffloadGlobalSetting).ReceiveSideScaling })"
        throttling = $throttling
        wifi       = $wifi
        wifiPlan   = "$wifiPlan"
        power      = $power
        scan       = $(if ($SkipScan -and -not $theirs) { $Program } else { '' })
        program    = $Program
        checked    = $true
    }
}

# Overdrive counts as off once its records are gone. The file is kept beside it, in case someone wants to look.
function Clear-Record {
    if (Test-Path -LiteralPath $Snapshot) {
        $kept = [IO.Path]::ChangeExtension($Snapshot, 'last.json')
        try { Move-Item -LiteralPath $Snapshot -Destination $kept -Force }
        catch { Remove-Item -LiteralPath $Snapshot -Force }
    }
    if (Test-Path -LiteralPath $Marker) { Remove-Item -LiteralPath $Marker -Force }
    if (Read-Value { (Get-ItemProperty -Path $CopyKey -Name $CopyName -ErrorAction SilentlyContinue).$CopyName }) { Remove-ItemProperty -Path $CopyKey -Name $CopyName }
}

function Write-Outcome {
    try {
        [ordered]@{ mode = $Mode; done = $script:done; failed = $script:failed } |
            ConvertTo-Json | Set-Content -LiteralPath "$Snapshot.log" -Encoding UTF8
    }
    catch { Write-Output "The outcome could not be written: $($_.Exception.Message)" }
}

# Whatever goes wrong ends up in the log, which is where the app reads the outcome.
try {
    if ($Mode -eq 'apply') {
        # Never replace an existing record: it holds the user's original values. Only what follows this copy of
        # ByteHole is brought up to date.
        $before = Read-Record
        if ($null -eq $before) { $before = New-Record }
        else {
            $before | Add-Member -NotePropertyName program -NotePropertyValue $Program -Force
            if ($SkipScan -and -not $before.scan) { $before | Add-Member -NotePropertyName scan -NotePropertyValue $Program -Force }
        }
        Save-Record $before
        Step 'Firewall: let peers connect in' {
            Remove-NetFirewallRule -DisplayName $RuleName, $OldRuleName -ErrorAction SilentlyContinue
            New-NetFirewallRule -DisplayName $RuleName -Direction Inbound -Action Allow -Program $Program -Profile Any | Out-Null
        }
        Step 'TCP receive window auto-tuning' {
            Invoke-Tool netsh @('int', 'tcp', 'set', 'global', 'autotuninglevel=normal')
            Invoke-Tool netsh @('int', 'tcp', 'set', 'heuristics', 'disabled')
        }
        Step 'Network load spread over CPU cores' { Invoke-Tool netsh @('int', 'tcp', 'set', 'global', 'rss=enabled') }
        Step 'No packet throttling while media plays' { Set-Throttling 'ffffffff' }
        Step 'High performance power plan' {
            # Some laptops only have the Balanced plan; that is not a failure.
            Read-Tool powercfg @('/setactive', $HighPerformance) | Out-Null
        }
        $wifiPlan = $(if ("$($before.wifiPlan)" -match "^$Guid$") { "$($before.wifiPlan)" } else { 'SCHEME_CURRENT' })
        if ($null -ne (Read-Value { Get-WifiPowerSaving $wifiPlan })) { Step 'Wi-Fi at full power when plugged in' { Set-WifiPowerSaving $wifiPlan 0 } }
        if ($SkipScan) {
            # Only this program's own writes go unscanned. Windows still scans every file when you open it.
            Step 'No antivirus scan while writing' { Add-MpPreference -ExclusionProcess $Program }
        }
    }
    else {
        $before = Read-Record
        $saved = $null -ne $before
        # Older versions could record Overdrive's own values after losing the first record. Both together give that away.
        if ($saved -and -not $before.checked -and "$($before.power)" -eq $HighPerformance -and (Test-Unthrottled $before.throttling)) {
            $before.power = ''
            $before.throttling = 10
        }

        Step 'Firewall' { Remove-FirewallRules }

        # The snapshot sits in a user-writable folder, so only known values are passed on.
        $level = "$($before.autoTuning)"
        Restore-Setting 'TCP auto-tuning' `
            $(if ($level -in 'Disabled', 'HighlyRestricted', 'Restricted', 'Normal', 'Experimental') { { Invoke-Tool netsh @('int', 'tcp', 'set', 'global', "autotuninglevel=$($level.ToLowerInvariant())") } }) `
            { Invoke-Tool netsh @('int', 'tcp', 'set', 'global', 'autotuninglevel=normal') }

        $heuristics = "$($before.heuristics)"
        Restore-Setting 'TCP heuristics' `
            $(if ($heuristics -in 'Enabled', 'Disabled') { { Invoke-Tool netsh @('int', 'tcp', 'set', 'heuristics', $heuristics.ToLowerInvariant()) } }) `
            { Invoke-Tool netsh @('int', 'tcp', 'set', 'heuristics', 'disabled') }

        $rss = "$($before.rss)"
        Restore-Setting 'Receive side scaling' `
            $(if ($rss -in 'Enabled', 'Disabled') { { Invoke-Tool netsh @('int', 'tcp', 'set', 'global', "rss=$($rss.ToLowerInvariant())") } }) `
            { Invoke-Tool netsh @('int', 'tcp', 'set', 'global', 'rss=enabled') }

        Restore-Setting 'Media throttling' `
            $(if ($saved) {
                {
                    if ($null -eq $before.throttling) {
                        Remove-ItemProperty -Path $Multimedia -Name NetworkThrottlingIndex -ErrorAction SilentlyContinue
                    }
                    else {
                        # Windows reports 0xffffffff as -1 or 4294967295 depending on the PowerShell version.
                        Set-Throttling ('{0:x8}' -f ([long]$before.throttling -band 4294967295L))
                    }
                }
            }) `
            { Set-Throttling $DefaultThrottling }

        $plan = "$($before.power)"
        Step 'Power plan' {
            if ($plan -match "^$Guid$") { try { Invoke-Tool powercfg @('/setactive', $plan); return } catch { } }
            Set-FallbackPlan
        }

        # Full power when plugged in is what Windows ships with, so there is nothing to do without a saved value. Older
        # records do not name the plan it belongs to: it was the one in use before.
        $wifiPlan = $(if ("$($before.wifiPlan)" -match "^$Guid$") { "$($before.wifiPlan)" } else { $plan })
        if ($wifiPlan -match "^$Guid$" -and $null -ne $before.wifi -and $null -ne (Read-Value { Get-WifiPowerSaving $wifiPlan })) {
            Restore-Setting 'Wi-Fi power saving' { Set-WifiPowerSaving $wifiPlan ([int]$before.wifi) } { Set-WifiPowerSaving $wifiPlan 0 }
        }

        $unscanned = @(@("$($before.scan)", $Program) | Where-Object { $_ -like '*\javaw.exe' -or $_ -like '*\java.exe' } | Select-Object -Unique)
        if ($unscanned.Count -gt 0 -and ("$($before.scan)" -ne '' -or -not $saved)) {
            Step 'Antivirus scan' { Remove-ScanExclusion $unscanned }
        }

        # Whatever Windows refused above stays as it is. Overdrive is off all the same, so that it can be turned on
        # again instead of being stuck half way.
        try { Clear-Record } catch { $script:failed += "The record of your old settings ($($_.Exception.Message))" }
    }
}
catch { $script:failed += "Everything after that ($($_.Exception.Message))" }
finally { Write-Outcome }

exit ([int]($script:failed.Count -gt 0))
