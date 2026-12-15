# rk3229-caster: run the server in WSL (mirrored networking) instead of Docker Desktop.
# Run from an ADMIN PowerShell:  powershell -ExecutionPolicy Bypass -File .\setup-wsl.ps1
$ErrorActionPreference = "Stop"
$here = $PSScriptRoot

Write-Host "[1/5] stopping the Docker Desktop copy (it can't reach the LAN)"
try { docker compose -f "$here\docker-compose.yml" down 2>$null } catch { }

Write-Host "[2/5] WSL firewall: block by default, open only the caster ports to the home LAN"
$wsl = '{40E0AC32-46A5-438A-A0B2-2B479E8F2E90}'
Set-NetFirewallHyperVVMSetting -Name $wsl -DefaultInboundAction Block
Get-NetFirewallHyperVRule -ErrorAction SilentlyContinue | Where-Object { $_.Name -like 'rk3229-caster-*' } | Remove-NetFirewallHyperVRule
$lan = '192.168.1.0/24'
New-NetFirewallHyperVRule -Name 'rk3229-caster-airplay-tcp' -DisplayName 'rk3229-caster AirPlay TCP' -Direction Inbound -VMCreatorId $wsl -Protocol TCP -LocalPorts 7700-7702 -RemoteAddresses $lan -Action Allow | Out-Null
New-NetFirewallHyperVRule -Name 'rk3229-caster-airplay-udp' -DisplayName 'rk3229-caster AirPlay UDP' -Direction Inbound -VMCreatorId $wsl -Protocol UDP -LocalPorts 7700-7702 -RemoteAddresses $lan -Action Allow | Out-Null
New-NetFirewallHyperVRule -Name 'rk3229-caster-mdns' -DisplayName 'rk3229-caster mDNS discovery' -Direction Inbound -VMCreatorId $wsl -Protocol UDP -LocalPorts 5353 -RemoteAddresses $lan -Action Allow | Out-Null

Write-Host "[3/5] finding the Fedora WSL distro"
$distro = ((wsl -l -q) -replace "`0","" | Where-Object { $_ -match "Fedora" } | Select-Object -First 1).Trim()
if (-not $distro) { throw "No Fedora WSL distro found" }
Write-Host "      using: $distro"
$dir = "/mnt/" + $here.Substring(0,1).ToLower() + ($here.Substring(2) -replace "\\","/")
Write-Host "      folder in WSL: $dir"

Write-Host "[4/5] building + starting the server in $distro (first time takes a few minutes)"
wsl -d $distro -u root -- bash -lc "command -v podman >/dev/null || dnf install -y podman; cd '$dir' && podman build -t rk3229-caster . && (podman rm -f rk3229-caster >/dev/null 2>&1 || true) && podman run -d --name rk3229-caster --network host -v '$dir/logs:/logs:Z' -v '$dir/run.sh:/run.sh:Z' -e BOX_IP=192.168.1.188 -e 'TV_NAME=Underthinker TV' rk3229-caster"

Write-Host "[5/5] auto-start at logon"
$action = New-ScheduledTaskAction -Execute "wsl.exe" -Argument "-d $distro -u root -- podman start rk3229-caster"
$trigger = New-ScheduledTaskTrigger -AtLogOn
Register-ScheduledTask -TaskName "rk3229-caster" -Action $action -Trigger $trigger -Force | Out-Null

Write-Host "done. On your iPhone: Screen Mirroring -> 'Underthinker TV'"
