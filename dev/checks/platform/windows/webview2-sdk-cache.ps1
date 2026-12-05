[CmdletBinding()]
param([string]$WebView2Script)
# The WebView2 SDK is a pinned download on every Windows package build. This checks the
# resolver in webview2-sdk.ps1 directly: an explicit file, a warm cache, a cold download,
# a poisoned cache and bounded retries. No network, installer or JVM is involved.
$ErrorActionPreference = 'Stop'
if (!$WebView2Script) { $WebView2Script = Join-Path $PSScriptRoot '../../../release/webview2-sdk.ps1' }
. (Get-Item -LiteralPath $WebView2Script).FullName
$root = [IO.Directory]::CreateDirectory((Join-Path ([IO.Path]::GetTempPath()) ('rd-webview2-cache-' + [guid]::NewGuid().ToString('N')))).FullName
$passed = 0
function Pass([string]$Edge, [string]$Text) { $script:passed++; Write-Output "PASS $Edge $Text" }
function HashOf([string]$Path) { (Get-FileHash -Algorithm SHA256 -LiteralPath $Path).Hash.ToLowerInvariant() }
try {
    $payload = [Text.Encoding]::UTF8.GetBytes('fixture WebView2 nupkg bytes')
    $sha256 = [Security.Cryptography.SHA256]::Create()
    try { $hash = [BitConverter]::ToString($sha256.ComputeHash($payload)).Replace('-', '').ToLowerInvariant() }
    finally { $sha256.Dispose() }
    $source = Join-Path $root 'pinned.nupkg'
    [IO.File]::WriteAllBytes($source, $payload)
    $never = { param($url, $out) throw 'the download must not run' }

    # WV01: an explicit package wins, even when the cache would have been usable.
    $cache = Join-Path $root 'cache01'
    [void][IO.Directory]::CreateDirectory($cache)
    [IO.File]::WriteAllText((Join-Path $cache ($hash + '.nupkg')), 'cache must be ignored')
    $target = Join-Path $root 'target01.nupkg'
    Get-WebView2Package -Version '1.0.0' -Sha256 $hash -Target $target -Explicit $source -CacheDirectory $cache -Download $never
    if ((HashOf $target) -ne $hash) { throw 'WV01 the explicit package was not copied.' }
    Pass 'WV01' 'an explicit package was used without reading the cache or downloading'

    # WV02: a cache hit with the pinned hash is reused without a download.
    $cache = Join-Path $root 'cache02'
    [void][IO.Directory]::CreateDirectory($cache)
    Copy-Item -LiteralPath $source -Destination (Join-Path $cache ($hash + '.nupkg'))
    $target = Join-Path $root 'target02.nupkg'
    Get-WebView2Package -Version '1.0.0' -Sha256 $hash -Target $target -CacheDirectory $cache -Download $never
    if ((HashOf $target) -ne $hash) { throw 'WV02 the cached package was not copied.' }
    Pass 'WV02' 'a cached package with the pinned hash was reused without a download'

    # WV03: a cold cache downloads once, verifies and stores the file atomically.
    $cache = Join-Path $root 'cache03'
    $target = Join-Path $root 'target03.nupkg'
    $state = @{ calls = 0 }
    $download = { param($url, $out) $state.calls++; Copy-Item -LiteralPath $source -Destination $out }
    Get-WebView2Package -Version '1.0.0' -Sha256 $hash -Target $target -CacheDirectory $cache -Download $download
    if ($state.calls -ne 1) { throw "WV03 downloaded $($state.calls) times instead of once." }
    if ((HashOf $target) -ne $hash) { throw 'WV03 the downloaded package did not match the pin.' }
    $cached = Join-Path $cache ($hash + '.nupkg')
    if (!(Test-Path -LiteralPath $cached -PathType Leaf)) { throw 'WV03 the verified download was not cached.' }
    if ((HashOf $cached) -ne $hash) { throw 'WV03 the cached file has the wrong hash.' }
    if (@(Get-ChildItem -LiteralPath $cache -Filter '*.tmp').Count) { throw 'WV03 a temporary cache file was left behind.' }
    Pass 'WV03' 'a cold cache downloaded once, verified the hash and stored the nupkg'

    # WV04: a cached file with the wrong hash is deleted and downloaded again.
    $cache = Join-Path $root 'cache04'
    [void][IO.Directory]::CreateDirectory($cache)
    [IO.File]::WriteAllText((Join-Path $cache ($hash + '.nupkg')), 'poisoned cache')
    $target = Join-Path $root 'target04.nupkg'
    $state = @{ calls = 0 }
    $download = { param($url, $out) $state.calls++; Copy-Item -LiteralPath $source -Destination $out }
    Get-WebView2Package -Version '1.0.0' -Sha256 $hash -Target $target -CacheDirectory $cache -Download $download
    if ($state.calls -ne 1) { throw "WV04 did not re-download after a bad cache entry ($($state.calls) calls)." }
    if ((HashOf (Join-Path $cache ($hash + '.nupkg'))) -ne $hash) { throw 'WV04 the poisoned cache entry survived.' }
    Pass 'WV04' 'a cached file with the wrong hash was deleted and downloaded again'

    # WV05: a transient download failure is retried a bounded number of times.
    $cache = Join-Path $root 'cache05'
    $target = Join-Path $root 'target05.nupkg'
    $state = @{ calls = 0 }
    $flaky = { param($url, $out) $state.calls++; if ($state.calls -lt 3) { throw 'transient download failure' }; Copy-Item -LiteralPath $source -Destination $out }
    Get-WebView2Package -Version '1.0.0' -Sha256 $hash -Target $target -CacheDirectory $cache -Download $flaky
    if ($state.calls -ne 3) { throw "WV05 made $($state.calls) attempts instead of 3." }
    if ((HashOf $target) -ne $hash) { throw 'WV05 the retried download did not match the pin.' }
    Pass 'WV05' "a transient failure succeeded on attempt $($state.calls)"

    # WV06: retries are bounded and the failed target is not left behind.
    $cache = Join-Path $root 'cache06'
    $target = Join-Path $root 'target06.nupkg'
    $state = @{ calls = 0 }
    $broken = { param($url, $out) $state.calls++; throw 'download stays broken' }
    $message = $null
    try { Get-WebView2Package -Version '1.0.0' -Sha256 $hash -Target $target -CacheDirectory $cache -Download $broken }
    catch { $message = [string]$_.Exception.Message }
    if (!$message) { throw 'WV06 a broken download did not fail the resolver.' }
    if ($state.calls -ne 3) { throw "WV06 made $($state.calls) attempts instead of the bounded 3." }
    if (Test-Path -LiteralPath $target) { throw 'WV06 a failed download left its target file behind.' }
    Pass 'WV06' 'a broken download stopped after 3 attempts and left no target file'

    Write-Output "PASS WebView2 SDK cache WV01-WV06 ($passed assertions) without a network call, installer or JVM"
} finally {
    try { Remove-Item -LiteralPath $root -Recurse -Force -ErrorAction Stop }
    catch { Write-Warning "WebView2 cache fixture cleanup failed: $($_.Exception.Message)" }
}
