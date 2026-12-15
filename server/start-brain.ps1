# rk3229-caster brain: Play-on-TV service in WSL. Run from an ADMIN PowerShell:
#   powershell -ExecutionPolicy Bypass -File .\start-brain.ps1
$ErrorActionPreference = "Stop"
$here = $PSScriptRoot
$wsl = '{40E0AC32-46A5-438A-A0B2-2B479E8F2E90}'
$lan = '192.168.1.0/24'

Write-Host "[1/4] firewall: allow the TV box + phone to reach the brain (TCP 8090, home LAN only)"
Get-NetFirewallHyperVRule -ErrorAction SilentlyContinue | Where-Object { $_.Name -eq 'rk3229-brain' } | Remove-NetFirewallHyperVRule
New-NetFirewallHyperVRule -Name 'rk3229-brain' -DisplayName 'rk3229-caster brain (Play on TV)' -Direction Inbound -VMCreatorId $wsl -Protocol TCP -LocalPorts 8090 -RemoteAddresses $lan -Action Allow | Out-Null

$distro = ((wsl -l -q) -replace "`0","" | Where-Object { $_ -match "Fedora" } | Select-Object -First 1).Trim()
$dir = "/mnt/" + $here.Substring(0,1).ToLower() + ($here.Substring(2) -replace "\\","/")
Write-Host "      distro: $distro   folder: $dir"

Write-Host "[2/4] retiring the old PC AirPlay server (the box does AirPlay itself now)"
wsl -d $distro -u root -- bash -lc "podman rm -f rk3229-caster >/dev/null 2>&1 || true"
Unregister-ScheduledTask -TaskName "rk3229-caster" -Confirm:$false -ErrorAction SilentlyContinue

Write-Host "[3/4] building + starting the brain (first build takes a few minutes)"
wsl -d $distro -u root -- bash -lc "cd '$dir' && podman build -t rk3229-brain -f Dockerfile.brain . && (podman rm -f rk3229-brain >/dev/null 2>&1 || true) && podman run -d --name rk3229-brain --network host -v '$dir/brain.py:/brain.py:Z' -e BOX_IP=192.168.1.188 -e PC_IP=192.168.1.5 rk3229-brain"

Write-Host "[4/4] auto-start at logon"
$action = New-ScheduledTaskAction -Execute "wsl.exe" -Argument "-d $distro -u root -- podman start rk3229-brain"
Register-ScheduledTask -TaskName "rk3229-brain" -Action $action -Trigger (New-ScheduledTaskTrigger -AtLogOn) -Force | Out-Null

Write-Host "done. Test: open http://192.168.1.5:8090/play?url=https://www.youtube.com/watch?v=aqz-KE-bpKQ"
