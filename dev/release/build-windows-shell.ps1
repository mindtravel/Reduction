# Build one immutable Windows shell. This command never writes an installation.
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$OutputDirectory,
    [Parameter(Mandatory)][string]$WebView2Package,
    [string]$SourceDirectory,
    [string]$NativeDirectory,
    [string]$WorkspaceDependencyCache
)
$ErrorActionPreference = 'Stop'
if (!$SourceDirectory) { $SourceDirectory = Join-Path $PSScriptRoot '../../platform/windows' }
$source = (Resolve-Path -LiteralPath $SourceDirectory).ProviderPath
if (!$NativeDirectory) {
    $NativeDirectory = if (Test-Path -LiteralPath (Join-Path $source 'native') -PathType Container) { Join-Path $source 'native' } else { $source }
}
$native = (Resolve-Path -LiteralPath $NativeDirectory).ProviderPath
$output = [IO.Directory]::CreateDirectory($OutputDirectory).FullName
if (@(Get-ChildItem -LiteralPath $output -Force).Count) { throw 'The shell output directory must be empty.' }
$pin = (Get-Content -Raw -LiteralPath (Join-Path $source 'webview2-sdk.lock')).Trim() -split '\s+'
if ($pin.Length -ne 2 -or $pin[1] -cnotmatch '^[a-f0-9]{64}$' -or
    (Get-FileHash -Algorithm SHA256 -LiteralPath $WebView2Package).Hash -ine $pin[1]) {
    throw 'WebView2 SDK checksum mismatch.'
}
Add-Type -AssemblyName System.IO.Compression.FileSystem
$archive = [IO.Compression.ZipFile]::OpenRead((Resolve-Path -LiteralPath $WebView2Package).ProviderPath)
try {
    foreach ($name in @('lib/net462/Microsoft.Web.WebView2.Core.dll', 'lib/net462/Microsoft.Web.WebView2.Wpf.dll', 'runtimes/win-x64/native/WebView2Loader.dll')) {
        $entry = $archive.GetEntry($name)
        if (!$entry) { throw "Missing WebView2 SDK entry: $name" }
        [IO.Compression.ZipFileExtensions]::ExtractToFile($entry, (Join-Path $output ([IO.Path]::GetFileName($name))))
    }
} finally { $archive.Dispose() }
foreach ($name in @('reduction.ico', 'gaze-native.json', 'gaze-provider.py', 'install-gaze-plugins.ps1')) {
    Copy-Item -LiteralPath (Join-Path $source $name) -Destination $output
}
$framework = Join-Path $env:WINDIR 'Microsoft.NET/Framework64/v4.0.30319'
$references = @('WPF/PresentationCore.dll','WPF/PresentationFramework.dll','WPF/WindowsBase.dll',
    'System.Xaml.dll','System.Web.Extensions.dll','System.Drawing.dll','System.Windows.Forms.dll') |
    ForEach-Object { '/r:' + (Join-Path $framework $_) }
# The window reader uses the text recognition that ships with Windows; its metadata is part of every installation.
$references += @('System.Runtime.dll','System.Runtime.WindowsRuntime.dll') | ForEach-Object { '/r:' + (Join-Path $framework $_) }
$references += @('Foundation','Graphics','Media','Storage','Globalization') |
    ForEach-Object { '/r:' + (Join-Path $env:WINDIR "System32/WinMetadata/Windows.$_.winmd") }
$references += @('Microsoft.Web.WebView2.Core.dll','Microsoft.Web.WebView2.Wpf.dll') |
    ForEach-Object { '/r:' + (Join-Path $output $_) }
$sources = @('pet.cs','pet-face.cs','pet-reply.cs','pet-panel.cs','pet-capture.cs','pet-gestures.cs','pet-gaze.cs','pet-annotation.cs','pet-annotation-media.cs','pet-m6-input.cs','pet-window-text.cs') | ForEach-Object { Join-Path $native $_ }
$defaults = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../../runtime/api/resources/desktop-defaults.json')).ProviderPath
$exe = Join-Path $output 'ReductionPet.exe'
& (Join-Path $framework 'csc.exe') /nologo /target:winexe /platform:x64 /optimize+ "/out:$exe" "/resource:$defaults,Reduction.desktop-defaults.json" "/win32icon:$(Join-Path $output 'reduction.ico')" @references @sources
if ($LASTEXITCODE -ne 0 -or !(Test-Path -LiteralPath $exe -PathType Leaf)) { throw 'Native shell compilation failed.' }

$supervisor = Join-Path $output 'ReductionWorkspace.exe'
& (Join-Path $framework 'csc.exe') /nologo /target:exe /platform:x64 /optimize+ "/out:$supervisor" "/r:$(Join-Path $framework 'System.Web.Extensions.dll')" "/r:$(Join-Path $framework 'System.Core.dll')" "/r:$(Join-Path $framework 'System.IO.Pipes.dll')" (Join-Path $native 'workspace-command.cs')
if ($LASTEXITCODE -ne 0 -or !(Test-Path -LiteralPath $supervisor -PathType Leaf)) { throw 'Native workspace supervisor compilation failed.' }

# A pinned local copy keeps packaging independent of the upstream download site.
# Every file is still checked against the lock below, whichever source it came from.
if (!$WorkspaceDependencyCache) { $WorkspaceDependencyCache = $env:REDUCTION_WINDOWS_SHELL_CACHE }
. (Join-Path $PSScriptRoot 'webview2-sdk.ps1')
$contentCache = if ($WorkspaceDependencyCache) { $WorkspaceDependencyCache }
    elseif ($env:LOCALAPPDATA) { [IO.Path]::Combine($env:LOCALAPPDATA, 'Reduction-build-cache', 'workspace-shell') }
    else { $null }
$dependencies = Get-Content -Raw -LiteralPath (Join-Path $source 'workspace-shell.lock') | ConvertFrom-Json
foreach ($dependency in $dependencies) {
    $target = Join-Path $output $dependency.Name
    if ($dependency.Name -eq 'curl/curl.exe') {
        $zip = Join-Path $output 'curl.zip'
        Get-PinnedDownload -Url $dependency.url -Sha256 $dependency.sha256 -Target $zip `
            -CacheDirectory $contentCache -CacheName $dependency.file
        $archive = [IO.Compression.ZipFile]::OpenRead($zip)
        try {
            $base = [IO.Path]::GetFileNameWithoutExtension($dependency.file)
            $dir = [IO.Directory]::CreateDirectory((Split-Path -Parent $target)).FullName
            [IO.Compression.ZipFileExtensions]::ExtractToFile($archive.GetEntry("$base/bin/curl.exe"), $target)
            foreach ($entry in $archive.Entries) {
                if ($entry.FullName -match '^[^/]+/((?:dep/[a-zA-Z0-9_-]+/)?(?:LICENSE|COPYING)\.txt)$') {
                    [IO.Compression.ZipFileExtensions]::ExtractToFile($entry, (Join-Path $dir ($Matches[1] -replace '/', '-')))
                }
            }
        } finally {
            $archive.Dispose()
            Remove-Item -LiteralPath $zip
        }
        if ((Get-FileHash -LiteralPath $target).Hash -ine $dependency.binarySha256) { throw 'Invalid curl binary' }
        continue
    }
    $provided = if ($WorkspaceDependencyCache) { Join-Path $WorkspaceDependencyCache $dependency.File } else { $null }
    if ($provided -and (Test-Path -LiteralPath $provided -PathType Leaf)) {
        if ((Get-FileHash -Algorithm SHA256 -LiteralPath $provided).Hash -ieq $dependency.sha256) {
            Copy-Item -LiteralPath $provided -Destination $target
            if ((Get-FileHash -LiteralPath $target).Hash -ine $dependency.sha256) { throw "Windows workspace dependency checksum mismatch: $($dependency.File)" }
            continue
        }
        Remove-Item -LiteralPath $provided -Force
    }
    Get-PinnedDownload -Url ('https://frippery.org/files/busybox/' + $dependency.File) `
        -Sha256 $dependency.sha256 -Target $target -CacheDirectory $contentCache `
        -CacheName ($dependency.sha256 + '.bin')
    if ((Get-FileHash -LiteralPath $target).Hash -ine $dependency.sha256) { throw "Windows workspace dependency checksum mismatch: $($dependency.File)" }
}

# MinGit is the workspace's Git runtime. It follows the same pinned-cache rule as
# BusyBox: one release asset, verified by its published SHA-256, never fetched by the
# installer or the running app.
$gitDependencies = @((Get-Content -Raw -LiteralPath (Join-Path $source 'git-shell.lock') | ConvertFrom-Json) |
    ForEach-Object { $_ })
if ($gitDependencies.Count -ne 1) { throw 'The Git runtime lock must name exactly one archive.' }
$git = $gitDependencies[0]
$gitArchive = Join-Path ([IO.Path]::GetTempPath()) ('reduction-mingit-' + [Guid]::NewGuid().ToString('N') + '.zip')
try {
    $provided = if ($WorkspaceDependencyCache) { Join-Path $WorkspaceDependencyCache $git.file } else { $null }
    if ($provided -and (Test-Path -LiteralPath $provided -PathType Leaf)) {
        if ((Get-FileHash -Algorithm SHA256 -LiteralPath $provided).Hash -ieq $git.sha256) {
            Copy-Item -LiteralPath $provided -Destination $gitArchive
        } else {
            Remove-Item -LiteralPath $provided -Force
        }
    }
    if (!(Test-Path -LiteralPath $gitArchive -PathType Leaf)) {
        Get-PinnedDownload -Url $git.url -Sha256 $git.sha256 -Target $gitArchive `
            -CacheDirectory $contentCache -CacheName ($git.sha256 + '.zip')
    }
    if ((Get-FileHash -Algorithm SHA256 -LiteralPath $gitArchive).Hash -ine $git.sha256) {
        throw "Windows workspace Git checksum mismatch: $($git.file)"
    }
    $gitTarget = Join-Path $output 'git'
    [IO.Directory]::CreateDirectory($gitTarget) | Out-Null
    [IO.Compression.ZipFile]::ExtractToDirectory($gitArchive, $gitTarget)
} finally {
    if (Test-Path -LiteralPath $gitArchive -PathType Leaf) { Remove-Item -LiteralPath $gitArchive -Force }
}
if ([IO.Path]::IsPathRooted($git.entry) -or $git.entry -match '(^|[\\/])\.\.([\\/]|$)') {
    throw "Pinned MinGit entry is not safely relative: $($git.entry)"
}
$gitEntry = Join-Path $gitTarget $git.entry
if (!(Test-Path -LiteralPath $gitEntry -PathType Leaf)) { throw "Pinned MinGit lacks its entry point: $($git.entry)" }
$gitPaths = @(Get-ChildItem -LiteralPath $gitTarget -Recurse -File -Force |
    ForEach-Object { $_.FullName.Substring($gitTarget.Length + 1).Replace('\','/') })
if ($gitPaths.Count -ne [int]$git.fileCount) { throw "Pinned MinGit file count changed: $($gitPaths.Count)" }
$longest = ($gitPaths | Sort-Object Length -Descending | Select-Object -First 1)
if ($longest.Length -ne ([string]$git.longestPath).Length) { throw "Pinned MinGit longest path changed: $longest" }

# The launcher reads this manifest instead of repeating the pinned archive layout,
# so packaging stays the one place that knows where MinGit puts its executable.
$gitEntryHash = (Get-FileHash -Algorithm SHA256 -LiteralPath $gitEntry).Hash.ToLowerInvariant()
$gitManifest = [ordered]@{
    schema = 1
    version = [string]$git.version
    release = [string]$git.release
    entry = [string]$git.entry
    sha256 = $gitEntryHash
    archiveSha256 = [string]$git.sha256
}
$gitManifestPath = Join-Path $gitTarget 'manifest.json'
if (Test-Path -LiteralPath $gitManifestPath) { throw "Pinned MinGit unexpectedly ships $gitManifestPath" }
[IO.File]::WriteAllText($gitManifestPath, (($gitManifest | ConvertTo-Json -Compress) + "`n"),
    (New-Object System.Text.UTF8Encoding -ArgumentList $false))
$written = Get-Content -Raw -LiteralPath $gitManifestPath | ConvertFrom-Json
if ($written.entry -cne [string]$git.entry -or $written.sha256 -ine $gitEntryHash -or
    $written.archiveSha256 -ine [string]$git.sha256) {
    throw "Pinned MinGit manifest does not match the extracted runtime: $gitManifestPath"
}
