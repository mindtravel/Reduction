[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Root,
    [Parameter(Mandatory)][string]$Checks,
    [Parameter(Mandatory)][string]$Distribution,
    [Parameter(Mandatory)][string]$JavaHome,
    [string]$CardPython,
    [string]$CardNode,
    [string]$WebView2Package,
    [string]$WorkspaceCache
)
$ErrorActionPreference = 'Stop'
$resolvedRoot = (Resolve-Path -LiteralPath $Root).ProviderPath
$resolvedDistribution = (Resolve-Path -LiteralPath $Distribution).ProviderPath
$resolvedJavaHome = (Resolve-Path -LiteralPath $JavaHome).ProviderPath
$selected = @($Checks -split ',' | Where-Object { $_ })
if ($selected.Count -eq 0) { throw 'No early Windows check selected.' }
foreach ($id in $selected) {
    if (@('CARD01','GESTURE01','CAPTURE01','INSTALL01','WORKSPACEHOST01','REPLY01') -notcontains $id) {
        throw "Check $id cannot run before packaging."
    }
}
$recordPath = Join-Path $env:LOCALAPPDATA 'Reduction/windows-runtime.json'
$runtime = $null
if (Test-Path -LiteralPath $recordPath -PathType Leaf) {
    try { $runtime = Get-Content -Raw -Encoding UTF8 -LiteralPath $recordPath | ConvertFrom-Json } catch { $runtime = $null }
}
if (!$CardPython) {
    if ($env:REDUCTION_WINDOWS_CARD_PYTHON) { $CardPython = $env:REDUCTION_WINDOWS_CARD_PYTHON }
    elseif ($runtime -and $runtime.Python) { $CardPython = [string]$runtime.Python }
    else { $CardPython = 'python.exe' }
}
if (!$CardNode) {
    if ($env:REDUCTION_WINDOWS_CARD_NODE) { $CardNode = $env:REDUCTION_WINDOWS_CARD_NODE }
    elseif ($runtime -and $runtime.Node) { $CardNode = [string]$runtime.Node }
    else { $CardNode = 'node.exe' }
}
if (!$WorkspaceCache -and $env:REDUCTION_WINDOWS_SHELL_CACHE) { $WorkspaceCache = $env:REDUCTION_WINDOWS_SHELL_CACHE }
$java = Join-Path $resolvedJavaHome 'bin/java.exe'
if (!(Test-Path -LiteralPath $java -PathType Leaf)) { throw "Missing Windows Java: $java" }
$needsShell = @($selected | Where-Object { @('CAPTURE01','WORKSPACEHOST01','REPLY01') -contains $_ }).Count -gt 0
$needsCard = $selected -contains 'CARD01'
$work = [IO.Directory]::CreateDirectory((Join-Path ([IO.Path]::GetTempPath()) ('rd-early-' + [guid]::NewGuid().ToString('N').Substring(0,16)))).FullName
$tmp = [IO.Directory]::CreateDirectory((Join-Path $work 'tmp')).FullName
$savedTemp = $env:TEMP
$savedTmp = $env:TMP
$hostProcess = $null
$hostPid = $null
$acceptLock = $null
$acceptHeld = $false
try {
    $env:TEMP = $tmp
    $env:TMP = $tmp
    $shell = $null
    $sdk = $null
    if ($needsShell) {
        . (Join-Path $resolvedRoot 'dev/release/webview2-sdk.ps1')
        $pin = (Get-Content -Raw -LiteralPath (Join-Path $resolvedRoot 'platform/windows/webview2-sdk.lock')).Trim() -split '\s+'
        $sdk = Join-Path $work 'webview2.nupkg'
        $explicit = if ($WebView2Package) { $WebView2Package } elseif ($env:REDUCTION_WINDOWS_WEBVIEW2_PACKAGE) { $env:REDUCTION_WINDOWS_WEBVIEW2_PACKAGE } else { '' }
        if ($explicit) {
            Get-WebView2Package -Version $pin[0] -Sha256 $pin[1] -Target $sdk -Explicit $explicit
        } else {
            Get-WebView2Package -Version $pin[0] -Sha256 $pin[1] -Target $sdk
        }
        $shell = [IO.Directory]::CreateDirectory((Join-Path $work 'shell')).FullName
        $shellArguments = @{
            SourceDirectory = (Join-Path $resolvedRoot 'platform/windows')
            NativeDirectory = (Join-Path $resolvedRoot 'platform/windows/native')
            WebView2Package = $sdk
            OutputDirectory = $shell
        }
        if ($WorkspaceCache) { $shellArguments.WorkspaceDependencyCache = $WorkspaceCache }
        & (Join-Path $resolvedRoot 'dev/release/build-windows-shell.ps1') @shellArguments
    }
    $cardBundle = $null
    if ($needsCard) {
        $cardRoot = [IO.Directory]::CreateDirectory((Join-Path $work 'card')).FullName
        $cardBundle = [IO.Directory]::CreateDirectory((Join-Path $cardRoot 'bundle')).FullName
        Copy-Item -Path (Join-Path $resolvedDistribution 'lib') -Destination $cardBundle -Recurse
        & $CardPython -X utf8 (Join-Path $resolvedRoot 'dev/release/bundle_windows_cards.py') stage $cardBundle $CardNode $resolvedDistribution
        if ($LASTEXITCODE) { throw 'CARD runtime staging failed.' }
    }
    $owner = [Security.Principal.WindowsIdentity]::GetCurrent().User.Value
    $acceptLock = [Threading.Mutex]::new($false, "Local\ReductionWindowsAcceptance-$owner")
    try { $acceptHeld = $acceptLock.WaitOne([TimeSpan]::FromMinutes(60)) } catch [Threading.AbandonedMutexException] { $acceptHeld = $true }
    if (!$acceptHeld) { throw 'Timed out waiting for the Windows release verifier.' }
    foreach ($id in $selected) {
        $evidence = [IO.Directory]::CreateDirectory((Join-Path (Join-Path $work 'evidence') $id)).FullName
        Write-Output ("early-check: start " + $id)
        switch ($id) {
            'GESTURE01' {
                & (Join-Path $PSScriptRoot 'pet-gestures.ps1') -SourceRoot $resolvedRoot -EvidenceDir $evidence
            }
            'CAPTURE01' {
                & (Join-Path $PSScriptRoot 'pet-capture.ps1') -ShellDirectory $shell
            }
            'INSTALL01' {
                & (Join-Path $PSScriptRoot 'install-contracts.ps1') -RepositoryRoot $resolvedRoot
            }
            'CARD01' {
                & (Join-Path $PSScriptRoot 'card-export-matrix.ps1') -Bundle $cardBundle -EvidenceDir $evidence -JavaHome $resolvedJavaHome -Java $java
            }
            'WORKSPACEHOST01' {
                $hostBundle = [IO.Directory]::CreateDirectory((Join-Path $work 'host-bundle')).FullName
                $runtimeRoot = [IO.Directory]::CreateDirectory((Join-Path $work 'card-runtime')).FullName
                function New-EarlyJunction([string]$Link, [string]$Target) {
                    if (Test-Path -LiteralPath $Link) { return }
                    & (Join-Path $env:SystemRoot 'System32/cmd.exe') /d /s /c ('mklink /J "' + $Link + '" "' + $Target + '"') | Out-Null
                    if (!(Test-Path -LiteralPath $Link)) { throw "Could not link $Link to $Target" }
                }
                Copy-Item -Path (Join-Path $resolvedDistribution 'lib') -Destination $hostBundle -Recurse
                $pythonDir = Split-Path -Parent $CardPython
                $venvRoot = Split-Path -Parent $pythonDir
                $venvConfig = Join-Path $venvRoot 'pyvenv.cfg'
                if (Test-Path -LiteralPath $venvConfig -PathType Leaf) {
                    $homeLine = @(Get-Content -LiteralPath $venvConfig | Where-Object { $_ -match '^home\s*=' })[0]
                    if ($homeLine) {
                        $homeDir = ($homeLine -replace '^home\s*=\s*', '').Trim()
                        if (Test-Path -LiteralPath (Join-Path $homeDir 'python.exe') -PathType Leaf) { $pythonDir = $homeDir }
                    }
                }
                $nodeDir = Split-Path -Parent $CardNode
                if (!(Test-Path -LiteralPath (Join-Path $nodeDir 'node.exe') -PathType Leaf)) {
                    $parentNode = Split-Path -Parent $nodeDir
                    if (Test-Path -LiteralPath (Join-Path $parentNode 'node.exe') -PathType Leaf) { $nodeDir = $parentNode }
                }
                New-EarlyJunction (Join-Path $runtimeRoot 'python') $pythonDir
                New-EarlyJunction (Join-Path $runtimeRoot 'node') $nodeDir
                & (Join-Path $PSScriptRoot 'host-command-contract.ps1') -Bundle $hostBundle -JavaHome $resolvedJavaHome -Java $java -ShellDirectory $shell
            }
            'REPLY01' {
                $profile = [IO.Directory]::CreateDirectory((Join-Path $work 'reply-profile')).FullName
                $homePath = [IO.Directory]::CreateDirectory((Join-Path $profile 'home')).FullName
                $config = [IO.Directory]::CreateDirectory((Join-Path $profile 'config')).FullName
                $data = [IO.Directory]::CreateDirectory((Join-Path $profile 'data')).FullName
                $free = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, 0)
                $free.Start(); $port = $free.LocalEndpoint.Port; $free.Stop()
                $entryPoints = Get-Content -Raw -Encoding UTF8 -LiteralPath (Join-Path $resolvedDistribution 'entry-points.json') | ConvertFrom-Json
                $mainClass = [string]$entryPoints.desktop.mainClass
                if (!$mainClass) { throw 'The distribution does not name its desktop entry class.' }
                $replyDistribution = [IO.Directory]::CreateDirectory((Join-Path $work 'reply-distribution')).FullName
                Copy-Item -Path (Join-Path $resolvedDistribution 'lib') -Destination $replyDistribution -Recurse
                Copy-Item -LiteralPath (Join-Path $resolvedDistribution 'entry-points.json') -Destination $replyDistribution
                $library = Join-Path $replyDistribution 'lib'
                $stdout = Join-Path $work 'host.stdout.log'
                $stderr = Join-Path $work 'host.stderr.log'
                $saved = @{}
                foreach ($name in 'HOME','USERPROFILE','APPDATA','LOCALAPPDATA','REDUCTION_ROOT','REDUCTION_CONFIG_DIR','REDUCTION_DATA_DIR','REDUCTION_WEB_ASSETS','JAVA_HOME','DEEPSEEK_API_KEY') {
                    $saved[$name] = [Environment]::GetEnvironmentVariable($name, 'Process')
                }
                try {
                    $env:HOME = $profile
                    $env:USERPROFILE = $profile
                    $env:APPDATA = $profile
                    $env:LOCALAPPDATA = $profile
                    $env:REDUCTION_ROOT = $replyDistribution
                    $env:REDUCTION_CONFIG_DIR = $config
                    $env:REDUCTION_DATA_DIR = $data
                    $env:REDUCTION_WEB_ASSETS = ''
                    $env:JAVA_HOME = $resolvedJavaHome
                    $env:DEEPSEEK_API_KEY = ''
                    $arguments = @("-Duser.home=`"$profile`"", '-cp', "`"$library\*`"", $mainClass, [string]$port)
                    $hostProcess = Start-Process -FilePath $java -ArgumentList $arguments -WorkingDirectory $work -WindowStyle Hidden -PassThru -RedirectStandardOutput $stdout -RedirectStandardError $stderr
                    $hostPid = [int]$hostProcess.Id
                    $null = $hostProcess.Handle
                    $deadline = (Get-Date).AddSeconds(90)
                    $ready = $false
                    while ((Get-Date) -lt $deadline) {
                        $hostProcess.Refresh()
                        if ($hostProcess.HasExited) {
                            $detail = ''
                            if (Test-Path -LiteralPath $stdout) { $detail += (Get-Content -Raw -LiteralPath $stdout -ErrorAction SilentlyContinue) }
                            if (Test-Path -LiteralPath $stderr) { $detail += (Get-Content -Raw -LiteralPath $stderr -ErrorAction SilentlyContinue) }
                            throw "Distribution host exited before startup: $detail"
                        }
                        $text = if (Test-Path -LiteralPath $stdout) { Get-Content -Raw -LiteralPath $stdout -ErrorAction SilentlyContinue } else { '' }
                        if ($text -and ($text.Contains("http://localhost:$port") -or $text.Contains("http://127.0.0.1:$port"))) { $ready = $true; break }
                        Start-Sleep -Milliseconds 100
                    }
                    if (!$ready) { throw 'Distribution host startup timed out.' }
                    & (Join-Path $PSScriptRoot 'pet-reply-probe.ps1') -ShellDirectory $shell -Service ('http://127.0.0.1:' + $port) -Profile (Join-Path $profile 'reply') -EvidenceDir $evidence
                    & $CardNode (Join-Path $PSScriptRoot 'pet-speech.mjs') (Join-Path $profile 'reply/reply.out.log')
                    if ($LASTEXITCODE) { throw 'Windows speech transition trace failed.' }
                    & $CardNode (Join-Path $PSScriptRoot 'pet-reply-display.mjs') (Join-Path $profile 'reply/reply.out.log')
                    if ($LASTEXITCODE) { throw 'Windows reply display transition trace failed.' }
                } finally {
                    if ($hostPid) {
                        $hostRunning = $true
                        if ($hostProcess) { try { $hostProcess.Refresh(); $hostRunning = !$hostProcess.HasExited } catch { } }
                        if ($hostRunning) {
                            try {
                                & (Join-Path $env:SystemRoot 'System32/taskkill.exe') /PID $hostPid /T /F 2>&1 | Out-Null
                            } catch { Write-Warning "Distribution host cleanup failed: $($_.Exception.Message)" }
                        }
                        if ($hostProcess) {
                            try { $null = $hostProcess.WaitForExit(10000) } catch { }
                            try { $hostProcess.Dispose() } catch { }
                        }
                        $hostProcess = $null; $hostPid = $null
                    }
                    foreach ($name in $saved.Keys) { [Environment]::SetEnvironmentVariable($name, $saved[$name], 'Process') }
                }
            }
        }
        Write-Output ("early-check: passed " + $id)
    }
} finally {
    if ($acceptHeld) { $acceptLock.ReleaseMutex() }
    if ($acceptLock) { $acceptLock.Dispose() }
    if ($hostPid) {
        $hostRunning = $true
        if ($hostProcess) { try { $hostProcess.Refresh(); $hostRunning = !$hostProcess.HasExited } catch { } }
        if ($hostRunning) {
            try { & (Join-Path $env:SystemRoot 'System32/taskkill.exe') /PID $hostPid /T /F 2>&1 | Out-Null } catch { }
        }
        if ($hostProcess) {
            try { $null = $hostProcess.WaitForExit(10000) } catch { }
            try { $hostProcess.Dispose() } catch { }
        }
    }
    $env:TEMP = $savedTemp
    $env:TMP = $savedTmp
    if (Test-Path -LiteralPath $work) {
        for ($attempt = 0; $attempt -lt 20; $attempt++) {
            try { Remove-Item -LiteralPath $work -Recurse -Force -ErrorAction Stop; break }
            catch { if ($attempt -eq 19) { Write-Warning "Early check scratch cleanup failed: $work ($($_.Exception.Message))" } else { Start-Sleep -Milliseconds 250 } }
        }
    }
}
