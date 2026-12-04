[CmdletBinding()]
param([string]$InstallDir="$env:LOCALAPPDATA\Reduction",[string]$RuntimePath,[switch]$Stop)
$ErrorActionPreference='Stop'
$owner=Join-Path $PSScriptRoot 'owner.ps1'
if($Stop){& $owner -InstallDir $InstallDir -Operation Stop;return}
# Old registered tasks and old callers still invoke this entry point. Keep it a forwarder.
. $owner -InstallDir $InstallDir -RuntimePath $RuntimePath
$null=Invoke-RelaySupervisor @()
