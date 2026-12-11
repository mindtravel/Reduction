# Stop-start hand-off for a desktop package transaction.
#
# The relay is one SSH tunnel. An upgrade therefore only needs the simplest hand-off:
# remember whether it was running, stop it, let the installer replace the files, then start
# it again if it was running. There is no pause token, no listener child and no drain wait.
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidateSet('capture','pause','activate','restore','finish')][string]$Operation,
    [Parameter(Mandatory)][string]$InstallDir,
    [Parameter(Mandatory)][string]$Folder,
    [Parameter(Mandatory)][ValidateRange(1,65535)][int]$BackendPort,
    [string]$RuntimePath,
    [switch]$BackendReady
)
$ErrorActionPreference = 'Stop'
$InstallDir = [IO.Path]::GetFullPath($InstallDir).TrimEnd('\')
$Folder = [IO.Path]::GetFullPath($Folder).TrimEnd('\')
if ([IO.Path]::GetDirectoryName($Folder) -ine $InstallDir -or
    [IO.Path]::GetFileName($Folder) -notmatch '^\.activation-(?:recovery|(?:prepare|finished)-[a-f0-9]{32})$') {
    throw 'Invalid relay recovery directory.'
}
$relayDir = Join-Path $InstallDir 'public-sync'
$receipt = Join-Path $Folder 'public-relay-state.json'
$previousSupervisor = Join-Path $Folder 'public-relay.previous-supervise.ps1'
$previousOwner = Join-Path $Folder 'public-relay.previous-owner.ps1'
$installedSupervisor = Join-Path $relayDir 'supervise.ps1'
$installedOwner = Join-Path $relayDir 'owner.ps1'
$bundleOwner = Join-Path $PSScriptRoot 'owner.ps1'

function Read-State {
    if (!(Test-Path -LiteralPath $receipt -PathType Leaf)) { return $null }
    return Get-Content -LiteralPath $receipt -Raw -Encoding UTF8 | ConvertFrom-Json
}
function Write-State($State) {
    [IO.Directory]::CreateDirectory($Folder) | Out-Null
    [IO.File]::WriteAllText($receipt, ($State | ConvertTo-Json), [Text.Encoding]::UTF8)
}
function Test-WasRunning {
    if (!(Test-Path -LiteralPath $installedOwner -PathType Leaf)) { return $false }
    try {
        $state = & $installedOwner -Operation Inspect -InstallDir $InstallDir
        return [string]$state.desired -ceq 'Running'
    } catch { return $false }
}
function Start-IfWasRunning($State) {
    if (!$State -or !$State.wasRunning) { return }
    & $bundleOwner -Operation Start -InstallDir $InstallDir
}

if ($Operation -eq 'finish') {
    if (Test-Path -LiteralPath $receipt -PathType Leaf) { [IO.File]::Delete($receipt) }
    foreach ($file in $previousSupervisor, $previousOwner) {
        if (Test-Path -LiteralPath $file -PathType Leaf) { [IO.File]::Delete($file) }
    }
    return
}

$configFile = Join-Path $InstallDir 'public-sync.json'
if (!(Test-Path -LiteralPath $configFile -PathType Leaf)) {
    if ($Operation -eq 'capture') { return }
    throw 'The configured relay disappeared during recovery.'
}
$state = Read-State

if ($Operation -eq 'capture') {
    if (!(Test-Path -LiteralPath $installedSupervisor -PathType Leaf) -or
        !(Test-Path -LiteralPath $installedOwner -PathType Leaf)) {
        throw 'The configured relay installation is incomplete.'
    }
    [IO.File]::Copy($installedSupervisor, $previousSupervisor)
    [IO.File]::Copy($installedOwner, $previousOwner)
    Write-State ([pscustomobject]@{
        schema = 1
        wasRunning = Test-WasRunning
    })
    return
}

if ($Operation -eq 'pause') {
    if (!$state) {
        $state = [pscustomobject]@{ schema = 1; wasRunning = Test-WasRunning }
        Write-State $state
    }
    # Stop before the installer replaces any file. Intent is restored by Start afterwards.
    if (Test-Path -LiteralPath $installedOwner -PathType Leaf) {
        & $installedOwner -Operation Stop -InstallDir $InstallDir
    }
    return
}

if (!(Test-Path -LiteralPath $receipt -PathType Leaf)) { return }

if ($Operation -eq 'activate') {
    Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'supervise.ps1') -Destination $installedSupervisor -Force
    Copy-Item -LiteralPath $bundleOwner -Destination $installedOwner -Force
    Start-IfWasRunning $state
    return
}

if ($Operation -eq 'restore') {
    if (Test-Path -LiteralPath $previousSupervisor -PathType Leaf) {
        Copy-Item -LiteralPath $previousSupervisor -Destination $installedSupervisor -Force
    }
    if (Test-Path -LiteralPath $previousOwner -PathType Leaf) {
        Copy-Item -LiteralPath $previousOwner -Destination $installedOwner -Force
    }
    Start-IfWasRunning $state
    return
}

throw 'Unknown relay activation operation.'
