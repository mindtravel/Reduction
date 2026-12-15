[CmdletBinding()]
param([Parameter(Mandatory)][string]$ShellDirectory)
$ErrorActionPreference = 'Stop'
function Assert-CaptureClientReconciliation {
    # The native client cannot be compiled off Windows; this static check pins the reconciliation
    # ordering so a lost command response asks for the receipt and a confirmed failure discards
    # the known capture before local state is cleared. Owner identity stays for lease reuse.
    $native = [IO.File]::ReadAllText((Join-Path $PSScriptRoot '../../../../platform/windows/native/pet-capture.cs'))
    $commandStart = $native.IndexOf('Dictionary<string,object> Command(string action,string id,Dictionary<string,object> fields,out string receipt)')
    if ($commandStart -lt 0) { throw 'CAPTURE01 could not locate the native command sender.' }
    $command = $native.Substring($commandStart)
    $command = $command.Substring(0, $command.IndexOf('Dictionary<string,object> Request('))
    if ($command -notmatch 'catch \(WebException\)' -or $command -notmatch 'GetReceipt' -or $command -notmatch 'receiptFor') {
        throw 'CAPTURE01 an uncertain command must ask for its receipt after both attempts time out.'
    }
    $workStart = $native.IndexOf('void Work()')
    if ($workStart -lt 0) { throw 'CAPTURE01 could not locate the native control loop.' }
    $work = $native.Substring($workStart)
    $work = $work.Substring(0, $work.IndexOf('void Connect()'))
    $discard = $work.IndexOf('Command("Discard"')
    $clear = $work.IndexOf('captureId = null')
    if ($discard -lt 0 -or $clear -lt 0 -or $discard -gt $clear) {
        throw 'CAPTURE01 the failure path must discard the known capture before clearing local state.'
    }
    if ($work -match 'ownerId = epoch = token = null') {
        throw 'CAPTURE01 the failure path must keep the owner identity for lease reuse.'
    }
}
Assert-CaptureClientReconciliation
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
    try { Remove-Item -LiteralPath $work -Recurse -Force -ErrorAction Stop } catch { Write-Warning "Pet capture scratch cleanup failed: $work" }
}
