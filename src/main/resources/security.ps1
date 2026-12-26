# ByteHole - optional Windows security settings for the ByteHole folder.
# Runs as administrator. The state file exists exactly while the rule is in place, and "restore" takes off only what "apply" added.
param(
    [Parameter(Mandatory)][ValidateSet('apply', 'restore')][string]$Mode,
    [Parameter(Mandatory)][ValidateSet('scripts', 'unscanned')][string]$Rule,
    [Parameter(Mandatory)][string]$State,
    [string]$Folder
)
$ErrorActionPreference = 'Stop'

# Exit codes the app explains to the user.
$NotAvailable = 2
$AlreadyManaged = 3
$TestFailed = 4

$Service = 'AppIDSvc'
# Fixed numbers, so these rules can always be told apart from anyone else's.
$RuleIds = @{
    Script = @{ Allow = 'b17e401e-5c21-4b0e-9a51-000000000001'; Deny = 'b17e401e-5c21-4b0e-9a51-000000000002' }
    Msi    = @{ Allow = 'b17e401e-5c21-4b0e-9a51-000000000003'; Deny = 'b17e401e-5c21-4b0e-9a51-000000000004' }
}
$OurIds = $RuleIds.Values | ForEach-Object { $_.Values }

function Save-State([hashtable]$Values) {
    [pscustomobject]$Values | ConvertTo-Json | Set-Content -LiteralPath $State -Encoding UTF8
}

function Read-State {
    if (Test-Path -LiteralPath $State) { return Get-Content -LiteralPath $State -Raw | ConvertFrom-Json }
}

function Get-Policy([switch]$Effective) {
    if ($Effective) { return [xml](Get-AppLockerPolicy -Effective -Xml) }
    return [xml](Get-AppLockerPolicy -Local -Xml)
}

function Get-Collection([xml]$Policy, [string]$Type) {
    $found = $Policy.DocumentElement.SelectSingleNode("RuleCollection[@Type='$Type']")
    if ($null -eq $found) {
        $found = $Policy.CreateElement('RuleCollection')
        $found.SetAttribute('Type', $Type)
        $found.SetAttribute('EnforcementMode', 'NotConfigured')
        [void]$Policy.DocumentElement.AppendChild($found)
    }
    return $found
}

function Get-ForeignRules([xml]$Policy, [string]$Type) {
    return @((Get-Collection $Policy $Type).SelectNodes('*[@Id]') | Where-Object { $OurIds -notcontains $_.Id })
}

function Remove-OurRules([xml]$Policy) {
    foreach ($type in $RuleIds.Keys) {
        $collection = Get-Collection $Policy $type
        $ours = @($collection.SelectNodes('*[@Id]') | Where-Object { $OurIds -contains $_.Id })
        foreach ($rule in $ours) { [void]$collection.RemoveChild($rule) }
        if ($ours.Count -gt 0 -and $collection.SelectNodes('*[@Id]').Count -eq 0) { $collection.SetAttribute('EnforcementMode', 'NotConfigured') }
    }
}

function Add-PathRule([xml]$Policy, $Collection, [string]$Id, [string]$Name, [string]$Action, [string]$Path) {
    $rule = $Policy.CreateElement('FilePathRule')
    $rule.SetAttribute('Id', $Id)
    $rule.SetAttribute('Name', $Name)
    $rule.SetAttribute('Description', 'Added by ByteHole. Turn it off in ByteHole under Settings, Security.')
    $rule.SetAttribute('UserOrGroupSid', 'S-1-1-0')
    $rule.SetAttribute('Action', $Action)
    $conditions = $rule.AppendChild($Policy.CreateElement('Conditions'))
    $condition = $conditions.AppendChild($Policy.CreateElement('FilePathCondition'))
    $condition.SetAttribute('Path', $Path)
    [void]$Collection.AppendChild($rule)
}

function Set-Policy([xml]$Policy) {
    $file = [IO.Path]::GetTempFileName()
    try {
        $Policy.Save($file)
        Set-AppLockerPolicy -XmlPolicy $file
    }
    finally { Remove-Item -LiteralPath $file -ErrorAction SilentlyContinue }
}

# Asks Windows what the policy would do with a script in a folder, before the policy is used.
function Get-Decision([xml]$Policy, [string]$In) {
    $file = [IO.Path]::GetTempFileName()
    $script = Join-Path $In "bytehole-test-$PID.ps1"
    try {
        $Policy.Save($file)
        Set-Content -LiteralPath $script -Value '# test'
        return "$((Test-AppLockerPolicy -XmlPolicy $file -Path $script -User S-1-1-0).PolicyDecision)"
    }
    finally { Remove-Item -LiteralPath $file, $script -ErrorAction SilentlyContinue }
}

function Remove-ScriptRule {
    $policy = Get-Policy
    Remove-OurRules $policy
    Set-Policy $policy
    $before = Read-State
    # Windows may refuse to change this service back. Without rules it does nothing, so that is not a failure.
    if ($null -ne $before -and $before.serviceStart -eq 3) { & sc.exe config $Service start= demand | Out-Null }
}

function Add-ScriptRule {
    if (-not (Get-Command Set-AppLockerPolicy, Test-AppLockerPolicy -ErrorAction SilentlyContinue)) { return $NotAvailable }
    # On a PC with its own rules, letting everything else through would weaken them.
    $effective = Get-Policy -Effective
    $policy = Get-Policy
    foreach ($type in $RuleIds.Keys) {
        if (@(Get-ForeignRules $effective $type).Count -gt 0 -or @(Get-ForeignRules $policy $type).Count -gt 0) { return $AlreadyManaged }
    }
    Remove-OurRules $policy
    foreach ($type in $RuleIds.Keys) {
        $collection = Get-Collection $policy $type
        # Once a kind of file has any rule, Windows blocks whatever no rule allows. This keeps the rest of the PC as it was.
        Add-PathRule $policy $collection $RuleIds[$type].Allow "ByteHole: allow everywhere else ($type)" 'Allow' '*'
        Add-PathRule $policy $collection $RuleIds[$type].Deny "ByteHole: block in the download folder ($type)" 'Deny' "$Folder\*"
        $collection.SetAttribute('EnforcementMode', 'Enabled')
    }
    if ((Get-Decision $policy $env:SystemRoot) -ne 'Allowed' -or (Get-Decision $policy $Folder) -ne 'Denied') { return $TestFailed }

    $before = Read-State
    $start = (Get-ItemProperty -LiteralPath "HKLM:\SYSTEM\CurrentControlSet\Services\$Service").Start
    if ($null -ne $before) { $start = $before.serviceStart }
    Save-State @{ folder = $Folder; serviceStart = $start }
    try {
        & sc.exe config $Service start= auto | Out-Null
        if ($LASTEXITCODE -ne 0) { throw "Windows refused to start $Service by itself, code $LASTEXITCODE" }
        Start-Service -Name $Service
        Set-Policy $policy
    }
    catch {
        $problem = $_
        Remove-ScriptRule
        Remove-Item -LiteralPath $State
        throw $problem
    }
    return 0
}

function Remove-Exclusion {
    $before = Read-State
    # Only what "apply" added: an exclusion the user made stays.
    if ($null -ne $before -and $before.added) { Remove-MpPreference -ExclusionPath "$($before.folder)" }
}

function Add-Exclusion {
    if (-not (Get-Command Add-MpPreference -ErrorAction SilentlyContinue)) { return $NotAvailable }
    Remove-Exclusion
    $added = @((Get-MpPreference).ExclusionPath) -notcontains $Folder
    Save-State @{ folder = $Folder; added = $added }
    try {
        if ($added) { Add-MpPreference -ExclusionPath $Folder }
        # A managed PC can ignore the request without an error.
        if (@((Get-MpPreference).ExclusionPath) -notcontains $Folder) { throw 'Windows did not keep the exclusion' }
    }
    catch {
        Remove-Item -LiteralPath $State
        throw
    }
    return 0
}

try {
    Remove-Item -LiteralPath "$State.log" -ErrorAction SilentlyContinue
    if ($Mode -eq 'apply') {
        $code = $(if ($Rule -eq 'scripts') { Add-ScriptRule } else { Add-Exclusion })
    }
    else {
        if ($Rule -eq 'scripts') { Remove-ScriptRule } else { Remove-Exclusion }
        Remove-Item -LiteralPath $State -ErrorAction SilentlyContinue
        $code = 0
    }
}
catch {
    "$($_.Exception.Message)`n$($_.ScriptStackTrace)" | Set-Content -LiteralPath "$State.log" -Encoding UTF8
    $code = 1
}
exit $code
