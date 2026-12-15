[CmdletBinding()]
param([string]$RepositoryRoot)
$ErrorActionPreference = 'Stop'
if (!$RepositoryRoot) { $RepositoryRoot = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../../../..')).Path }
$releaseScript = Join-Path $RepositoryRoot 'platform/windows/windows-release.ps1'
& (Join-Path $PSScriptRoot 'windows-activation-decisions.ps1')
& (Join-Path $PSScriptRoot 'windows-rename-retry.ps1') -ReleaseScript $releaseScript
& (Join-Path $PSScriptRoot 'windows-launch-detach.ps1') -ReleaseScript $releaseScript
& (Join-Path $PSScriptRoot 'windows-installation-contract.ps1')
