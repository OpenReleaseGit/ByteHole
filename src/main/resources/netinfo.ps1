# ByteHole - reports which network adapter carries internet traffic, as name=value lines. Changes nothing.
$ErrorActionPreference = 'SilentlyContinue'
$route = Get-NetRoute -DestinationPrefix '0.0.0.0/0' |
    Sort-Object { $_.RouteMetric + (Get-NetIPInterface -InterfaceIndex $_.ifIndex -AddressFamily IPv4).InterfaceMetric } |
    Select-Object -First 1
$adapters = Get-NetAdapter -IncludeHidden
$a = $adapters | Where-Object ifIndex -eq $route.ifIndex | Select-Object -First 1
"name=$($a.Name)"
"description=$($a.InterfaceDescription)"
"media=$($a.PhysicalMediaType)"
"type=$($a.InterfaceType)"
"speed=$($a.ReceiveLinkSpeed)"
"gateway=$($route.NextHop)"
"port=$([bool](Get-NetAdapter -Physical | Where-Object PhysicalMediaType -eq '802.3'))"
"tunnel=$([bool]($adapters | Where-Object { $_.Status -eq 'Up' -and $_.InterfaceDescription -match 'WireGuard|Wintun|TAP-|OpenVPN|NordLynx|VPN|Tunnel' }))"
if ($a.PhysicalMediaType -match '802\.11' -or $a.InterfaceType -eq 71) {
    # Labels in this output are translated, so only the values are matched.
    $wifi = netsh wlan show interfaces | Out-String
    "signal=$([regex]::Match($wifi, '(\d+)\s*%').Groups[1].Value)"
    "radio=$([regex]::Match($wifi, '802\.11\w+').Value)"
    "band=$([regex]::Match($wifi, '(2[.,]4|5|6)\s*GHz').Groups[1].Value)"
}
