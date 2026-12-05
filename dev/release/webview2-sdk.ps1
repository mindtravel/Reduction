# Resolve a download that is pinned by sha256. The cache is content addressed, so a
# warm cache never depends on how the operator typed the build command.
function Get-WebView2CacheDirectory {
    if (!$env:LOCALAPPDATA) { return $null }
    return [IO.Path]::Combine($env:LOCALAPPDATA, 'Reduction-build-cache', 'webview2')
}

function Get-PinnedDownload {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Url,
        [Parameter(Mandatory)][string]$Sha256,
        [Parameter(Mandatory)][string]$Target,
        [string]$CacheDirectory,
        [string]$CacheName,
        [string]$Explicit,
        [scriptblock]$Download
    )
    if ($Explicit) {
        Copy-Item -LiteralPath $Explicit -Destination $Target
        return
    }
    $fileName = if ($CacheName) { $CacheName } else { $Sha256 }
    $cached = if ($CacheDirectory) { Join-Path $CacheDirectory $fileName } else { $null }
    if ($cached -and (Test-Path -LiteralPath $cached -PathType Leaf)) {
        if ((Get-FileHash -Algorithm SHA256 -LiteralPath $cached).Hash -ieq $Sha256) {
            Copy-Item -LiteralPath $cached -Destination $Target
            return
        }
        # A stale or corrupted cache entry must not poison later builds.
        Remove-Item -LiteralPath $cached -Force
    }
    if (!$Download) {
        $Download = { param($url, $out) Invoke-WebRequest -UseBasicParsing -Uri $url -OutFile $out -TimeoutSec 120 }
    }
    $attempts = 3
    for ($attempt = 1; $attempt -le $attempts; $attempt++) {
        try {
            & $Download $Url $Target
            if ((Get-FileHash -Algorithm SHA256 -LiteralPath $Target).Hash -ine $Sha256) {
                throw 'Downloaded file checksum mismatch.'
            }
            if ($CacheDirectory) {
                [void][IO.Directory]::CreateDirectory($CacheDirectory)
                $temporary = Join-Path $CacheDirectory ('.' + $fileName + '.' + [Guid]::NewGuid().ToString('N') + '.tmp')
                try {
                    Copy-Item -LiteralPath $Target -Destination $temporary
                    Move-Item -LiteralPath $temporary -Destination $cached -Force
                } finally {
                    if (Test-Path -LiteralPath $temporary) { Remove-Item -LiteralPath $temporary -Force }
                }
            }
            return
        } catch {
            Remove-Item -LiteralPath $Target -Force -ErrorAction SilentlyContinue
            if ($attempt -eq $attempts) { throw }
            Start-Sleep -Seconds $attempt
        }
    }
}

function Get-WebView2Package {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][string]$Version,
        [Parameter(Mandatory)][string]$Sha256,
        [Parameter(Mandatory)][string]$Target,
        [string]$Explicit,
        [string]$CacheDirectory,
        [scriptblock]$Download
    )
    $cache = if ($CacheDirectory) { $CacheDirectory } else { Get-WebView2CacheDirectory }
    $url = "https://api.nuget.org/v3-flatcontainer/microsoft.web.webview2/$Version/microsoft.web.webview2.$Version.nupkg"
    Get-PinnedDownload -Url $url -Sha256 $Sha256 -Target $Target -Explicit $Explicit `
        -CacheDirectory $cache -CacheName ($Sha256 + '.nupkg') -Download $Download
}
