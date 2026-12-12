[CmdletBinding()]
param([string]$Distribution='Ubuntu', [string]$Branch='main', [switch]$Remove)
$ErrorActionPreference='Stop'
$script=Join-Path $PSScriptRoot 'install_internal_timer.py'
$wsl=Join-Path $env:SystemRoot 'System32/wsl.exe'
$path=(& $wsl -d $Distribution --exec wslpath -u $script | Out-String).Trim()
if ($LASTEXITCODE -ne 0 -or !$path.StartsWith('/')) {throw 'Cannot resolve the installer inside WSL.'}
$timerArgs=@('-d',$Distribution,'--exec','python3','-B',$path,'--branch',$Branch)
if ($Remove) {$timerArgs+='--remove'}
& $wsl @timerArgs
if ($LASTEXITCODE -ne 0) {throw "Internal timer installation failed ($LASTEXITCODE)."}

