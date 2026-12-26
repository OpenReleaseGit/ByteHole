# ByteHole - Windows network tuning.
# Runs as administrator. "apply" records the current values first; "restore" puts exactly those back.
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
$Guid = '[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}'
$Multimedia = 'HKLM:\SOFTWARE\Microsoft\Windows NT\CurrentVersion\Multimedia\SystemProfile'
$WifiGroup = '19cbb8fa-5279-450e-9fac-8a3d5fedd0c1'
$WifiPowerSaving = '12bbebe6-58d6-4636-95bb-3217ef867c1a'

function Invoke-Tool([string]$Tool, [string[]]$Arguments) {
    & $Tool @Arguments | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "$Tool $($Arguments -join ' ') failed with code $LASTEXITCODE" }
}

# Runs one step; a setting this edition of Windows lacks must not stop the others.
function Step([string]$Name, [scriptblock]$Body) {
    try { & $Body; $script:done += $Name } catch { $script:failed += "$Name ($($_.Exception.Message))" }
}

function Get-WifiPowerSaving {
    # The last two hex values are the plugged-in and battery settings, in every display language.
    $values = [regex]::Matches((& powercfg /query SCHEME_CURRENT $WifiGroup $WifiPowerSaving | Out-String), '0x[0-9a-fA-F]{8}')
    if ($values.Count -lt 2) { return $null }
    return [Convert]::ToInt32($values[$values.Count - 2].Value, 16)
}

function Set-WifiPowerSaving([int]$Level) {
    Invoke-Tool powercfg @('/setacvalueindex', 'SCHEME_CURRENT', $WifiGroup, $WifiPowerSaving, "$Level")
    Invoke-Tool powercfg @('/setactive', 'SCHEME_CURRENT')
}

function Set-Throttling([string]$Hex) {
    Invoke-Tool reg.exe @('add', $Multimedia.Replace('HKLM:', 'HKLM'), '/v', 'NetworkThrottlingIndex', '/t', 'REG_DWORD', '/d', "0x$Hex", '/f')
}

$script:done = @()
$script:failed = @()

# Whatever goes wrong ends up in the log, which is where the app reads the outcome.
try {
if ($Mode -eq 'apply') {
    # Never overwrite an existing snapshot: it holds the user's original values.
    if (-not (Test-Path -LiteralPath $Snapshot)) {
        $tcp = Get-NetTCPSetting -SettingName Internet
        $before = [ordered]@{
            autoTuning = "$($tcp.AutoTuningLevelLocal)"
            heuristics = "$($tcp.ScalingHeuristics)"
            rss        = "$((Get-NetOffloadGlobalSetting).ReceiveSideScaling)"
            throttling = (Get-ItemProperty -Path $Multimedia -Name NetworkThrottlingIndex -ErrorAction SilentlyContinue).NetworkThrottlingIndex
            wifi       = Get-WifiPowerSaving
            power      = [regex]::Match((& powercfg /getactivescheme | Out-String), $Guid).Value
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
    Step 'No packet throttling while media plays' {
        Set-Throttling 'ffffffff'
    }
    Step 'High performance power plan' {
        # Some laptops only have the Balanced plan; that is not a failure.
        & powercfg /setactive $HighPerformance 2>$null | Out-Null
    }
    if ($null -ne (Get-WifiPowerSaving)) { Step 'Wi-Fi at full power when plugged in' { Set-WifiPowerSaving 0 } }
    if ($SkipScan) {
        # Only this program's own writes go unscanned. Windows still scans every file when you open it.
        Step 'No antivirus scan while writing' { Add-MpPreference -ExclusionProcess $Program }
    }
}
else {
    $before = Get-Content -LiteralPath $Snapshot -Raw | ConvertFrom-Json
    Step 'Firewall' { Remove-NetFirewallRule -DisplayName $RuleName, $OldRuleName -ErrorAction SilentlyContinue }
    # The snapshot sits in a user-writable folder, so only known values are passed on.
    if ($before.autoTuning -in 'Disabled', 'HighlyRestricted', 'Restricted', 'Normal', 'Experimental') {
        Step 'TCP auto-tuning' { Invoke-Tool netsh @('int', 'tcp', 'set', 'global', "autotuninglevel=$($before.autoTuning.ToLowerInvariant())") }
    }
    if ($before.heuristics -in 'Enabled', 'Disabled') {
        Step 'TCP heuristics' { Invoke-Tool netsh @('int', 'tcp', 'set', 'heuristics', $before.heuristics.ToLowerInvariant()) }
    }
    if ($before.rss -in 'Enabled', 'Disabled') {
        Step 'Receive side scaling' { Invoke-Tool netsh @('int', 'tcp', 'set', 'global', "rss=$($before.rss.ToLowerInvariant())") }
    }
    Step 'Media throttling' {
        if ($null -eq $before.throttling) {
            Remove-ItemProperty -Path $Multimedia -Name NetworkThrottlingIndex -ErrorAction SilentlyContinue
        }
        else {
            # Windows reports 0xffffffff as -1 or 4294967295 depending on the PowerShell version.
            Set-Throttling ('{0:x8}' -f ([long]$before.throttling -band 4294967295L))
        }
    }
    if ("$($before.power)" -match "^$Guid$") { Step 'Power plan' { Invoke-Tool powercfg @('/setactive', "$($before.power)") } }
    if ($null -ne $before.wifi) { Step 'Wi-Fi power saving' { Set-WifiPowerSaving ([int]$before.wifi) } }
    if ("$($before.scan)" -like '*\javaw.exe') { Step 'Antivirus scan' { Remove-MpPreference -ExclusionProcess "$($before.scan)" } }
    if ($script:failed.Count -eq 0) { Remove-Item -LiteralPath $Snapshot }
}
}
catch { $script:failed += "Everything after that ($($_.Exception.Message))" }

[ordered]@{ mode = $Mode; done = $script:done; failed = $script:failed } |
    ConvertTo-Json | Set-Content -LiteralPath "$Snapshot.log" -Encoding UTF8
exit ([int]($script:failed.Count -gt 0))
