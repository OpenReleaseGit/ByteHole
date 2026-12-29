# ByteHole - Windows network tuning.
# Runs as administrator. "apply" records the current values first. "restore" puts those back, and what Windows ships
# with wherever a saved value is missing or refused, so it always ends with Overdrive off. "reset" needs no record at
# all: it sets everything Overdrive touches to what Windows ships with.
param(
    [Parameter(Mandatory)][ValidateSet('apply', 'restore', 'reset')][string]$Mode,
    [Parameter(Mandatory)][string]$Snapshot,
    [Parameter(Mandatory)][string]$Program,
    [switch]$SkipScan
)
$ErrorActionPreference = 'Stop'

$RuleName = 'ByteHole (incoming peers)'
$OldRuleName = 'Greedy Torrent (incoming peers)'
$HighPerformance = '8c5e7fda-e8bf-4a96-9a85-a6e23a8c635c'
$Balanced = '381b4222-f694-41f0-9685-ff5bb260df2e'
$Guid = '[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}'
$Multimedia = 'HKLM:\SOFTWARE\Microsoft\Windows NT\CurrentVersion\Multimedia\SystemProfile'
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

function Get-WifiPowerSaving {
    # The last two hex values are the plugged-in and battery settings, in every display language.
    $values = [regex]::Matches((Read-Tool powercfg @('/query', 'SCHEME_CURRENT', $WifiGroup, $WifiPowerSaving)), '0x[0-9a-fA-F]{8}')
    if ($values.Count -lt 2) { return $null }
    return [Convert]::ToInt32($values[$values.Count - 2].Value, 16)
}

function Set-WifiPowerSaving([int]$Level) {
    Invoke-Tool powercfg @('/setacvalueindex', 'SCHEME_CURRENT', $WifiGroup, $WifiPowerSaving, "$Level")
    Invoke-Tool powercfg @('/setactive', 'SCHEME_CURRENT')
}

function Get-PowerPlan {
    return [regex]::Match((Read-Tool powercfg @('/getactivescheme')), $Guid).Value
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

# The record of the original values, or nothing when it is missing or unreadable.
function Read-Snapshot {
    try {
        if (-not (Test-Path -LiteralPath $Snapshot)) { return $null }
        return (Get-Content -LiteralPath $Snapshot -Raw | ConvertFrom-Json)
    }
    catch { return $null }
}

# Overdrive counts as off once its record is gone. The last one is kept beside it, in case someone wants to look.
function Clear-Snapshot {
    if (-not (Test-Path -LiteralPath $Snapshot)) { return }
    $kept = [IO.Path]::ChangeExtension($Snapshot, 'last.json')
    try { Move-Item -LiteralPath $Snapshot -Destination $kept -Force }
    catch { Remove-Item -LiteralPath $Snapshot -Force }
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
        # Never overwrite an existing snapshot: it holds the user's original values.
        if (-not (Test-Path -LiteralPath $Snapshot)) {
            $tcp = Read-Value { Get-NetTCPSetting -SettingName Internet }
            $before = [ordered]@{
                autoTuning = "$($tcp.AutoTuningLevelLocal)"
                heuristics = "$($tcp.ScalingHeuristics)"
                rss        = "$(Read-Value { (Get-NetOffloadGlobalSetting).ReceiveSideScaling })"
                throttling = Read-Value { (Get-ItemProperty -Path $Multimedia -Name NetworkThrottlingIndex -ErrorAction SilentlyContinue).NetworkThrottlingIndex }
                wifi       = Read-Value { Get-WifiPowerSaving }
                power      = "$(Read-Value { Get-PowerPlan })"
                scan       = $(if ($SkipScan) { $Program } else { '' })
                program    = $Program
            }
            $before | ConvertTo-Json | Set-Content -LiteralPath $Snapshot -Encoding UTF8
        }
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
        if ($null -ne (Read-Value { Get-WifiPowerSaving })) { Step 'Wi-Fi at full power when plugged in' { Set-WifiPowerSaving 0 } }
        if ($SkipScan) {
            # Only this program's own writes go unscanned. Windows still scans every file when you open it.
            Step 'No antivirus scan while writing' { Add-MpPreference -ExclusionProcess $Program }
        }
    }
    else {
        # "reset" ignores the record on purpose: it is for when the record is what cannot be trusted.
        $before = $(if ($Mode -eq 'restore') { Read-Snapshot } else { $null })
        $saved = $null -ne $before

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

        # Without a plan to go back to, only the plan Overdrive chose is changed: any other one is the user's own.
        $plan = "$($before.power)"
        Restore-Setting 'Power plan' `
            $(if ($plan -match "^$Guid$") { { Invoke-Tool powercfg @('/setactive', $plan) } }) `
            { if ((Get-PowerPlan) -eq $HighPerformance) { Invoke-Tool powercfg @('/setactive', $Balanced) } }

        # Full power when plugged in is what Windows ships with, so there is nothing to do without a saved value.
        if ($saved -and $null -ne $before.wifi -and $null -ne (Read-Value { Get-WifiPowerSaving })) {
            Restore-Setting 'Wi-Fi power saving' { Set-WifiPowerSaving ([int]$before.wifi) } { Set-WifiPowerSaving 0 }
        }

        $unscanned = @(@("$($before.scan)", $Program) | Where-Object { $_ -like '*\javaw.exe' -or $_ -like '*\java.exe' } | Select-Object -Unique)
        if ($unscanned.Count -gt 0 -and ("$($before.scan)" -ne '' -or -not $saved)) {
            Step 'Antivirus scan' { Remove-ScanExclusion $unscanned }
        }

        # Whatever Windows refused above stays as it is. Overdrive is off all the same, so that it can be turned on
        # again, or Windows reset, instead of being stuck half way.
        try { Clear-Snapshot } catch { $script:failed += "The record of your old settings ($($_.Exception.Message))" }
    }
}
catch { $script:failed += "Everything after that ($($_.Exception.Message))" }
finally { Write-Outcome }

exit ([int]($script:failed.Count -gt 0))
