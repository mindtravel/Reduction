[CmdletBinding()]
param([string]$ReleaseScript)
# The installer runs with its output connected to a pipe. Any long-lived program it starts
# must not inherit that pipe: the caller only sees end-of-file when every holder closes it.
# This checks the shared launch helper directly: a stand-in long-running process instead of
# the backend, pet shell or relay, and no installer, JVM or real installation.
$ErrorActionPreference = 'Stop'
if (!$ReleaseScript) { $ReleaseScript = Join-Path $PSScriptRoot '../../../../platform/windows/windows-release.ps1' }
$ReleaseScript = (Get-Item -LiteralPath $ReleaseScript).FullName
. $ReleaseScript
$powershell = Join-Path $env:SystemRoot 'System32\WindowsPowerShell\v1.0\powershell.exe'
$encoding = [Text.UTF8Encoding]::new($false)
$root = [IO.Directory]::CreateDirectory((Join-Path ([IO.Path]::GetTempPath()) ('rd-launch-detach-' + [guid]::NewGuid().ToString('N')))).FullName
$passed = 0
function Pass([string]$Edge, [string]$Text) { $script:passed++; Write-Output "PASS $Edge $Text" }

function Get-StandInProcess([string]$ScriptPath) {
    for ($attempt = 0; $attempt -lt 30; $attempt++) {
        $rows = @(Get-CimInstance Win32_Process -Filter "Name='powershell.exe'" -ErrorAction Stop |
            Where-Object { $_.ProcessId -ne $PID -and $_.CommandLine -and $_.CommandLine.Contains($ScriptPath) })
        if ($rows.Count) { return $rows[0] }
        Start-Sleep -Milliseconds 100
    }
    return $null
}

function Stop-Launch([string]$ScriptPath, [string]$Directory) {
    foreach ($row in @(Get-CimInstance Win32_Process -Filter "Name='powershell.exe'" -ErrorAction SilentlyContinue |
            Where-Object { $_.ProcessId -ne $PID -and $_.CommandLine -and $_.CommandLine.Contains($ScriptPath) })) {
        try { Stop-Process -Id $row.ProcessId -Force -ErrorAction Stop } catch { }
    }
    $pidFile = Join-Path $Directory 'launched.pid'
    if (Test-Path -LiteralPath $pidFile -PathType Leaf) {
        $launched = (Get-Content -LiteralPath $pidFile -Raw).Trim()
        if ($launched -match '^\d+$') {
            $previous = $ErrorActionPreference
            try {
                $ErrorActionPreference = 'SilentlyContinue'
                & (Join-Path $env:SystemRoot 'System32\taskkill.exe') /PID $launched /T /F 2>&1 | Out-Null
            } finally { $ErrorActionPreference = $previous }
        }
    }
}

function Test-LaunchDetach([string]$Edge, [string]$Mode) {
    $directory = [IO.Directory]::CreateDirectory((Join-Path $root $Edge)).FullName
    $standIn = Join-Path $directory 'stand-in.ps1'
    $harness = Join-Path $directory 'harness.ps1'
    [IO.File]::WriteAllText($standIn, "Start-Sleep -Seconds 60`n", $encoding)
    # The harness calls the production helper with the stand-in and then exits. Its own stdout
    # is the pipe the check reads, exactly like a caller that waits on the installer.
    $harnessSource = @'
$ErrorActionPreference = 'Stop'
. $env:RD_LAUNCH_RELEASE
$common = @{
    FilePath = Join-Path $env:SystemRoot 'System32\WindowsPowerShell\v1.0\powershell.exe'
    Arguments = '-NoProfile -ExecutionPolicy Bypass -File "' + $env:RD_LAUNCH_STANDIN + '"'
    WorkingDirectory = $env:RD_LAUNCH_DIR
}
if ($env:RD_LAUNCH_MODE -eq 'logs') {
    $common.StandardOutput = Join-Path $env:RD_LAUNCH_DIR 'stand-in.out.log'
    $common.StandardError = Join-Path $env:RD_LAUNCH_DIR 'stand-in.err.log'
}
$launched = Start-ReductionProcess @common
[IO.File]::WriteAllText((Join-Path $env:RD_LAUNCH_DIR 'launched.pid'), [string]$launched.Id)
Write-Output 'launched'
'@
    [IO.File]::WriteAllText($harness, $harnessSource, $encoding)
    $start = [Diagnostics.ProcessStartInfo]::new()
    $start.FileName = $powershell
    $start.Arguments = '-NoProfile -ExecutionPolicy Bypass -File "' + $harness + '"'
    $start.UseShellExecute = $false
    $start.CreateNoWindow = $true
    $start.RedirectStandardOutput = $true
    $start.RedirectStandardError = $true
    $start.EnvironmentVariables['RD_LAUNCH_RELEASE'] = $ReleaseScript
    $start.EnvironmentVariables['RD_LAUNCH_STANDIN'] = $standIn
    $start.EnvironmentVariables['RD_LAUNCH_DIR'] = $directory
    $start.EnvironmentVariables['RD_LAUNCH_MODE'] = $Mode
    $process = $null
    try {
        $watch = [Diagnostics.Stopwatch]::StartNew()
        $process = [Diagnostics.Process]::Start($start)
        $output = $process.StandardOutput.ReadToEndAsync()
        $errors = $process.StandardError.ReadToEndAsync()
        $closed = $output.Wait(8000)
        $watch.Stop()
        $standInRow = Get-StandInProcess $standIn
        if (!$closed) {
            $seconds = [int]$watch.Elapsed.TotalSeconds
            throw "$Edge the caller's pipe was still open after $seconds s; the long-lived child holds it."
        }
        if ($watch.Elapsed.TotalSeconds -gt 5) {
            throw "$Edge the caller's pipe closed only after $([int]$watch.Elapsed.TotalSeconds) s."
        }
        if (!$standInRow) {
            throw "$Edge the stand-in process was not alive when the caller reached end-of-file."
        }
        if (!$process.WaitForExit(5000)) {
            throw "$Edge the launcher process did not return."
        }
        Pass $Edge ("$Mode launch let the caller's pipe close in $([int]$watch.Elapsed.TotalMilliseconds) ms while the stand-in was alive")
    } finally {
        Stop-Launch $standIn $directory
        if ($process) {
            if (!$process.HasExited) { try { $process.Kill() } catch { } }
            try { $null = $output.GetAwaiter().GetResult(); $null = $errors.GetAwaiter().GetResult() } catch { }
            $process.Dispose()
        }
    }
}

try {
    # LD01: the backend is launched with its output redirected to log files.
    Test-LaunchDetach 'LD01' 'logs'
    # LD02: the pet shell and relay listener are launched without redirection.
    Test-LaunchDetach 'LD02' 'plain'
    Write-Output "PASS installed launch detachment LD01-LD02 ($passed assertions) without an installer, backend or JVM"
} finally {
    try { Remove-Item -LiteralPath $root -Recurse -Force -ErrorAction Stop }
    catch { Write-Warning "Launch detachment fixture cleanup failed: $($_.Exception.Message)" }
}
