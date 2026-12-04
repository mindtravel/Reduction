[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$ShellDirectory,
    [ValidateSet('All','Lifecycle','InitializingQuit')][string]$Scenario = 'All'
)
$ErrorActionPreference = 'Stop'
if ($env:CI -ne 'true') {
    Write-Output 'SKIP: the pet tray check shows a real pet window and notification-area icon on a live Explorer desktop; run on CI with CI=true.'
    return
}
$source = (Resolve-Path -LiteralPath $ShellDirectory).Path
$checkDir = Join-Path ([IO.Path]::GetTempPath()) ('reduction-tray-check-' + [guid]::NewGuid())
$null = New-Item -ItemType Directory -Path $checkDir
$process = $null
try {
    foreach ($name in @('ReductionPet.exe', 'reduction.ico', 'Microsoft.Web.WebView2.Core.dll', 'Microsoft.Web.WebView2.Wpf.dll', 'WebView2Loader.dll')) {
        Copy-Item -LiteralPath (Join-Path $source $name) -Destination $checkDir
    }
    $framework = Join-Path $env:WINDIR 'Microsoft.NET/Framework64/v4.0.30319'
    $references = @('WPF/PresentationCore.dll', 'WPF/PresentationFramework.dll', 'WPF/WindowsBase.dll', 'System.Xaml.dll', 'System.Web.Extensions.dll', 'System.Drawing.dll', 'System.Windows.Forms.dll') |
        ForEach-Object { '/r:' + (Join-Path $framework $_) }
    $probe = Join-Path $checkDir 'PetTrayCheck.exe'
    & (Join-Path $framework 'csc.exe') /nologo /target:exe /platform:x64 "/out:$probe" @references (Join-Path $PSScriptRoot 'PetTrayCheck.cs')
    if ($LASTEXITCODE -ne 0) { throw 'Tray check compilation failed' }
    $cases = if ($Scenario -eq 'All') { @('Lifecycle','InitializingQuit') } else { @($Scenario) }
    foreach ($case in $cases) {
        $start = New-Object Diagnostics.ProcessStartInfo
        $start.FileName = $probe
        $start.Arguments = '"' + (Join-Path $checkDir 'ReductionPet.exe') + '"'
        if ($case -eq 'InitializingQuit') { $start.Arguments += ' --initializing-quit' }
        $start.WorkingDirectory = $checkDir
        $start.UseShellExecute = $false
        $start.CreateNoWindow = $true
        $start.RedirectStandardOutput = $true
        $start.RedirectStandardError = $true
        $start.EnvironmentVariables['REDUCTION_DATA_DIR'] = Join-Path $checkDir ('data-' + $case)
        $start.EnvironmentVariables['REDUCTION_CONFIG_DIR'] = Join-Path $checkDir ('config-' + $case)
        $process = [Diagnostics.Process]::Start($start)
        $output = $process.StandardOutput.ReadToEndAsync()
        $errors = $process.StandardError.ReadToEndAsync()
        if (!$process.WaitForExit(35000)) {
            $process.Kill(); $null = $process.WaitForExit(5000)
            Write-Output $output.Result
            Write-Output $errors.Result
            throw "Tray $case startup/exit check exceeded 35 seconds; evidence retained at $checkDir"
        }
        Write-Output $output.Result
        if ($errors.Result) { Write-Output $errors.Result }
        if ($process.ExitCode -ne 0) { throw "Tray $case check failed ($($process.ExitCode)); evidence retained at $checkDir" }
        $process.Dispose(); $process = $null
    }
    Write-Output ('PASS process exited cleanly; shell SHA-256 ' + (Get-FileHash -LiteralPath (Join-Path $checkDir 'ReductionPet.exe')).Hash)
    Write-Output ('Isolated evidence: ' + $checkDir)
} finally {
    if ($process -and !$process.HasExited) { $process.Kill(); $null = $process.WaitForExit(5000) }
    if ($process) { $process.Dispose() }
}
