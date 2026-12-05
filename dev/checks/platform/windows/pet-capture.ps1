[CmdletBinding()]
param([Parameter(Mandatory)][string]$ShellDirectory)
$ErrorActionPreference = 'Stop'
$source = (Resolve-Path -LiteralPath $ShellDirectory).Path
$work = Join-Path ([IO.Path]::GetTempPath()) ('reduction-capture-check-' + [guid]::NewGuid())
$null = New-Item -ItemType Directory -Path $work
Copy-Item -LiteralPath (Join-Path $source 'ReductionPet.exe') -Destination $work
$framework = Join-Path $env:WINDIR 'Microsoft.NET/Framework64/v4.0.30319'
$probe = Join-Path $work 'PetCaptureCheck.exe'
& (Join-Path $framework 'csc.exe') /nologo /target:exe /platform:x64 "/out:$probe" ('/r:' + (Join-Path $framework 'System.Web.Extensions.dll')) (Join-Path $PSScriptRoot 'PetCaptureCheck.cs')
if ($LASTEXITCODE -ne 0) { throw 'Native capture check compilation failed' }
$start = New-Object Diagnostics.ProcessStartInfo
$start.FileName = $probe
$start.Arguments = '"' + (Join-Path $work 'ReductionPet.exe') + '"'
$start.UseShellExecute = $false
$start.CreateNoWindow = $true
$start.RedirectStandardOutput = $true
$start.RedirectStandardError = $true
$process = [Diagnostics.Process]::Start($start)
try {
    $output = $process.StandardOutput.ReadToEndAsync()
    $errors = $process.StandardError.ReadToEndAsync()
    if (!$process.WaitForExit(45000)) { $process.Kill(); throw "Native capture check timed out: $work" }
    Write-Output $output.Result
    if ($errors.Result) { Write-Output $errors.Result }
    if ($process.ExitCode -ne 0) { throw "Native capture check failed: $work" }
    Write-Output ('Shell SHA-256: ' + (Get-FileHash -LiteralPath (Join-Path $work 'ReductionPet.exe')).Hash)
} finally {
    try {
        if (!$process.HasExited) { $process.Kill(); $null = $process.WaitForExit(5000) }
        $process.Dispose()
    } catch { Write-Warning "Pet capture process cleanup failed: $($_.Exception.Message)" }
}
