@echo off
setlocal
set "REDUCTION_REPLAY_NUMBER=%~1"
powershell.exe -NoProfile -Command "$ErrorActionPreference='Stop'; [Console]::OutputEncoding=New-Object Text.UTF8Encoding($false); $n=[int]$env:REDUCTION_REPLAY_NUMBER; $c=Get-Content -LiteralPath (Join-Path $env:LOCALAPPDATA 'Reduction/installation.json') -Raw | ConvertFrom-Json; if ($c.ConfigDir) { $env:REDUCTION_CONFIG_DIR=$c.ConfigDir }; if ($c.DataDir) { $env:REDUCTION_DATA_DIR=$c.DataDir }; & $c.Java '-Dfile.encoding=UTF-8' ('-Duser.home='+$c.DataHome) -cp (Join-Path $c.Library '*') com.mindtravel.reduction.app.desktophost.replay.ReplayTaskKt $n; exit $LASTEXITCODE"
