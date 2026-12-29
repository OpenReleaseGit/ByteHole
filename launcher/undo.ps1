# ByteHole - takes back everything the app changed in Windows, behind one administrator prompt.
# The uninstaller runs it before it deletes anything. Each part leaves its record in the data folder until it is undone,
# which is how the uninstaller knows what is still in place.
param(
    [Parameter(Mandatory)][string]$Data,
    [Parameter(Mandatory)][string]$Program
)
$ErrorActionPreference = 'Continue'

$overdrive = Join-Path $Data 'windows-before.json'
# Overdrive can still be in place after its record is lost. Its other traces are a marker, a copy of the record and its
# firewall rule. Without any of them these settings are the user's own, and stay.
$tuned = (Test-Path -LiteralPath $overdrive) -or (Test-Path -LiteralPath (Join-Path $Data 'overdrive-applied')) -or
    $null -ne (Get-ItemProperty -Path 'HKLM:\SOFTWARE\ByteHole' -Name OverdriveBefore -ErrorAction SilentlyContinue)
if (-not $tuned) {
    try { $tuned = $null -ne (Get-NetFirewallRule -DisplayName 'ByteHole (incoming peers)', 'Greedy Torrent (incoming peers)' -ErrorAction SilentlyContinue) } catch { }
}
if ($tuned) {
    try { & (Join-Path $PSScriptRoot 'overdrive.ps1') -Mode restore -Snapshot $overdrive -Program $Program } catch { }
}

foreach ($rule in 'scripts', 'unscanned') {
    $state = Join-Path $Data "security-$rule.json"
    if (Test-Path -LiteralPath $state) {
        try { & (Join-Path $PSScriptRoot 'security.ps1') -Mode restore -Rule $rule -State $state } catch { }
    }
}

# Normally done already without this prompt. What is left are folders this user may not change.
$list = Join-Path $Data 'blocked-folders.txt'
if (Test-Path -LiteralPath $list) {
    $left = @(Get-Content -LiteralPath $list -Encoding UTF8 | Where-Object { $_ -and (Test-Path -LiteralPath $_) } | Where-Object {
        & icacls.exe $_ /remove:d '*S-1-1-0' /q | Out-Null
        $LASTEXITCODE -ne 0
    })
    if ($left.Count -eq 0) { Remove-Item -LiteralPath $list }
}
