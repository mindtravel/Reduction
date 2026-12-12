[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$LibraryPath,
    [Parameter(Mandatory)][string]$OutputDirectory,
    [string]$ShellDirectory,
    [string]$JavaExe,
    [ValidateRange(2,600)][int]$TimeoutSeconds = 150
)
$ErrorActionPreference = 'Stop'
$installed = Join-Path $env:LOCALAPPDATA 'Reduction'
if (!$ShellDirectory) { $ShellDirectory = $installed }
$libraries = (Resolve-Path -LiteralPath $LibraryPath).Path
$shell = (Resolve-Path -LiteralPath $ShellDirectory).Path
if (!$JavaExe) {
    $configurationPath = Join-Path $installed 'windows-runtime.json'
    $candidates = @(
        (Join-Path (Split-Path -Parent $libraries) 'java/bin/java.exe'),
        (Join-Path $shell 'java/bin/java.exe')
    )
    if (Test-Path -LiteralPath $configurationPath) {
        $candidates += (Get-Content -Raw -LiteralPath $configurationPath | ConvertFrom-Json).Java
    }
    if ($env:JAVA_HOME) { $candidates += (Join-Path $env:JAVA_HOME 'bin/java.exe') }
    $candidates += @(Get-Command java.exe -All -ErrorAction SilentlyContinue | ForEach-Object Source)
    $JavaExe = $candidates | Where-Object {
        $_ -and (Test-Path -LiteralPath $_ -PathType Leaf) -and
        (Test-Path -LiteralPath (Join-Path (Split-Path -Parent (Split-Path -Parent $_)) 'lib/jvm.cfg') -PathType Leaf)
    } | Select-Object -First 1
    if (!$JavaExe) { throw 'Supply -JavaExe with a complete Windows Java runtime.' }
}
$java = (Resolve-Path -LiteralPath $JavaExe).Path
$output = [IO.Path]::GetFullPath($OutputDirectory).TrimEnd('\', '/')
if (Test-Path -LiteralPath $output) {
    if (!(Test-Path -LiteralPath $output -PathType Container) -or @(Get-ChildItem -Force -LiteralPath $output).Count) {
        throw 'Choose a new or empty output directory.'
    }
}
$copy = Join-Path $output 'isolated-shell'
$null = New-Item -ItemType Directory -Path $copy -Force
foreach ($name in @('ReductionPet.exe', 'Microsoft.Web.WebView2.Core.dll', 'Microsoft.Web.WebView2.Wpf.dll', 'WebView2Loader.dll', 'reduction.ico')) {
    Copy-Item -LiteralPath (Join-Path $shell $name) -Destination $copy
}
$framework = Join-Path $env:WINDIR 'Microsoft.NET/Framework64/v4.0.30319'
$refs = @('WPF/PresentationFramework.dll', 'WPF/WindowsBase.dll', 'WPF/PresentationCore.dll', 'System.Xaml.dll') |
    ForEach-Object { '/r:' + (Join-Path $framework $_) }
$probe = Join-Path $copy 'SkinLogoPanelProbe.exe'
& (Join-Path $framework 'csc.exe') /nologo /target:exe /platform:x64 "/out:$probe" @refs (Join-Path $PSScriptRoot 'CardPresentationPanelCheck.cs')
if ($LASTEXITCODE -ne 0) { throw 'WPF panel probe compilation failed.' }

function Find-IsolatedProcesses {
    $prefix = [Regex]::Escape($output) + '(?:[\\/]|")'
    $names = @('java.exe', 'javaw.exe', 'node.exe', 'SkinLogoPanelProbe.exe', 'msedgewebview2.exe')
    @(Get-CimInstance Win32_Process | Where-Object {
        $names -contains $_.Name -and ($_.CommandLine -match $prefix -or $_.ExecutablePath -match $prefix)
    })
}
function Save-Json($file, $value) {
    [IO.File]::WriteAllText($file, ($value | ConvertTo-Json -Depth 10) + [Environment]::NewLine,
        (New-Object Text.UTF8Encoding $false))
}
$runner = $null
$code = 1
$timedOut = $false
try {
    $start = New-Object Diagnostics.ProcessStartInfo
    $start.FileName = (Get-Command node.exe -ErrorAction Stop).Source
    $arguments = @((Join-Path $PSScriptRoot 'skin-logo-windows.cjs'), $libraries, (Join-Path $copy 'ReductionPet.exe'), $probe, $output)
    $start.Arguments = ($arguments | ForEach-Object { '"' + $_.TrimEnd('\') + '"' }) -join ' '
    $start.UseShellExecute = $false
    $start.CreateNoWindow = $true
    $start.RedirectStandardOutput = $true
    $start.RedirectStandardError = $true
    $start.EnvironmentVariables['REDUCTION_TEST_JAVA'] = $java
    $runner = [Diagnostics.Process]::Start($start)
    $stdout = $runner.StandardOutput.ReadToEndAsync()
    $stderr = $runner.StandardError.ReadToEndAsync()
    $timedOut = !$runner.WaitForExit($TimeoutSeconds * 1000)
    if (!$timedOut) { $code = $runner.ExitCode }
} finally {
    try {
    if ($runner -and !$runner.HasExited) {
        $runner.Kill()
        $null = $runner.WaitForExit(5000)
    }
    $signaled = @(Find-IsolatedProcesses)
    foreach ($process in $signaled) {
        $stillOwned = @(Find-IsolatedProcesses | Where-Object {
            $_.ProcessId -eq $process.ProcessId -and $_.CreationDate -eq $process.CreationDate
        })
        if ($stillOwned.Count) { Stop-Process -Id $process.ProcessId -Force -ErrorAction SilentlyContinue }
    }
    $deadline = [DateTime]::UtcNow.AddSeconds(8)
    do {
        $remaining = @(Find-IsolatedProcesses)
        if (!$remaining.Count) { break }
        Start-Sleep -Milliseconds 150
    } while ([DateTime]::UtcNow -lt $deadline)
    $portsFile = Join-Path $output 'ports.json'
    $ports = @()
    $listeners = @()
    if (Test-Path -LiteralPath $portsFile) {
        $ports = @(Get-Content -Raw -LiteralPath $portsFile | ConvertFrom-Json | ForEach-Object port | Sort-Object -Unique)
        foreach ($port in $ports) {
            $listeners += @(Get-NetTCPConnection -State Listen -LocalPort $port -ErrorAction SilentlyContinue |
                Select-Object LocalPort, OwningProcess)
        }
    }
    $clean = !$remaining.Count -and !$listeners.Count
    Save-Json (Join-Path $output 'cleanup.json') ([ordered]@{
        timedOut = $timedOut
        forcedOwnedProcessCount = $signaled.Count
        remainingOwnedProcesses = @($remaining | Select-Object Name, ProcessId)
        trackedPorts = $ports
        remainingListeners = $listeners
        clean = $clean
    })
    if ($runner) {
        if ($stdout.IsCompleted) { Write-Output $stdout.Result }
        if ($stderr.IsCompleted -and $stderr.Result) { Write-Output $stderr.Result }
        $runner.Dispose()
    }
    if (!$clean -or $timedOut -or $code -ne 0) {
        $receipt = Join-Path $output 'report.json'
        if (Test-Path -LiteralPath $receipt) {
            $json = Get-Content -Raw -LiteralPath $receipt | ConvertFrom-Json
            if ($json.status -ne 'failed') {
                $json.status = 'failed'
                $json | Add-Member -NotePropertyName error -NotePropertyValue 'Visual run or isolation cleanup did not finish.'
                Save-Json $receipt $json
            }
        }
    }
    } catch { Write-Warning "Windows skin logo cleanup failed: $($_.Exception.Message)" }
}
if (!$clean -or $timedOut -or $code -ne 0) { throw "Windows skin logo failed. Evidence at $output" }
Write-Output 'PASS Windows logo, appearance restart, and isolation cleanup'
