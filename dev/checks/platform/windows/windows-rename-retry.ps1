[CmdletBinding()]
param([string]$ReleaseScript)
# A directory rename can fail for a moment while an indexer, antivirus or just-exited process
# holds a file inside it. This checks the shared retry helper directly: no installer, backend
# or JVM, just temporary folders and file handles.
$ErrorActionPreference = 'Stop'
if (!$ReleaseScript) { $ReleaseScript = Join-Path $PSScriptRoot '../../../../platform/windows/windows-release.ps1' }
$ReleaseScript = (Get-Item -LiteralPath $ReleaseScript).FullName
. $ReleaseScript
$encoding = [Text.UTF8Encoding]::new($false)
$root = [IO.Directory]::CreateDirectory((Join-Path ([IO.Path]::GetTempPath()) ('rd-rename-retry-' + [guid]::NewGuid().ToString('N')))).FullName
$passed = 0
function Pass([string]$Edge, [string]$Text) { $script:passed++; Write-Output "PASS $Edge $Text" }
try {
    # RR01: a file held without delete sharing blocks the move until the retry finds it released.
    $source = [IO.Directory]::CreateDirectory((Join-Path $root 'rr01-source')).FullName
    $target = Join-Path $root 'rr01-target'
    $held = Join-Path $source 'held.bin'
    [IO.File]::WriteAllText($held, 'held', $encoding)
    $handle = [IO.File]::Open($held, [IO.FileMode]::Open, [IO.FileAccess]::Read, [IO.FileShare]::Read)
    $state = @{ attempts = 0 }
    $watch = [Diagnostics.Stopwatch]::StartNew()
    try {
        Move-TransactionalPath $source {
            $state.attempts++
            if ($state.attempts -gt 1) { $handle.Dispose() }
            [IO.Directory]::Move($source, $target)
        }
    } finally { $handle.Dispose() }
    $watch.Stop()
    if ($state.attempts -lt 2) { throw "RR01 the move was not retried after the sharing failure (attempts $($state.attempts))." }
    if (!(Test-Path -LiteralPath (Join-Path $target 'held.bin') -PathType Leaf)) {
        throw 'RR01 the briefly held folder was not moved after the handle was released.'
    }
    Pass 'RR01' ("a file held without delete sharing was moved after $($state.attempts) attempts in $([int]$watch.Elapsed.TotalMilliseconds) ms")

    # RR02: a handle that is never released fails after the bounded wait, naming the path.
    $source = [IO.Directory]::CreateDirectory((Join-Path $root 'rr02-source')).FullName
    $target = Join-Path $root 'rr02-target'
    $held = Join-Path $source 'held.bin'
    [IO.File]::WriteAllText($held, 'held', $encoding)
    $handle = [IO.File]::Open($held, [IO.FileMode]::Open, [IO.FileAccess]::Read, [IO.FileShare]::Read)
    $message = $null
    $watch = [Diagnostics.Stopwatch]::StartNew()
    try {
        try { Move-TransactionalPath $source { [IO.Directory]::Move($source, $target) } }
        catch { $message = [string]$_.Exception.Message }
    } finally { $handle.Dispose() }
    $watch.Stop()
    if (!$message) { throw 'RR02 a handle that was never released did not fail the move.' }
    if (!$message.Contains($source)) { throw "RR02 the failure did not name the held path: $message" }
    if ($watch.Elapsed.TotalSeconds -lt 3) { throw "RR02 stopped retrying after $([int]$watch.Elapsed.TotalMilliseconds) ms, before the bound." }
    Pass 'RR02' ("a never-released handle failed after $([int]$watch.Elapsed.TotalSeconds) s and named the path")

    # RR03: an error that is not sharing/access is reported immediately and is never retried.
    $state = @{ attempts = 0 }
    $message = $null
    $watch = [Diagnostics.Stopwatch]::StartNew()
    try {
        Move-TransactionalPath (Join-Path $root 'rr03-not-a-sharing-error') {
            $state.attempts++
            throw [System.InvalidOperationException]::new('not a sharing failure')
        }
    } catch { $message = [string]$_.Exception.Message }
    $watch.Stop()
    if ($state.attempts -ne 1) { throw "RR03 retried a non-sharing error $($state.attempts) times." }
    if ($message -notlike '*not a sharing failure*') { throw "RR03 lost the original error: $message" }
    if ($watch.Elapsed.TotalSeconds -gt 2) { throw "RR03 waited $([int]$watch.Elapsed.TotalMilliseconds) ms on a non-sharing error." }
    Pass 'RR03' 'a non-sharing error failed once, immediately, without retrying'

    Write-Output "PASS transactional rename retry RR01-RR03 ($passed assertions) without an installer, backend or JVM"
} finally {
    try { Remove-Item -LiteralPath $root -Recurse -Force -ErrorAction Stop }
    catch { Write-Warning "Rename retry fixture cleanup failed: $($_.Exception.Message)" }
}
