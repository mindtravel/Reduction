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
$source = (Resolve-Path -LiteralPath $SourceDirectory).Path
if (!$NativeDirectory) {
    $NativeDirectory = if (Test-Path -LiteralPath (Join-Path $source 'native') -PathType Container) { Join-Path $source 'native' } else { $source }
}
$native = (Resolve-Path -LiteralPath $NativeDirectory).Path
$output = [IO.Directory]::CreateDirectory($OutputDirectory).FullName
if (@(Get-ChildItem -LiteralPath $output -Force).Count) { throw 'The shell output directory must be empty.' }
$pin = (Get-Content -Raw -LiteralPath (Join-Path $source 'webview2-sdk.lock')).Trim() -split '\s+'
if ($pin.Length -ne 2 -or $pin[1] -cnotmatch '^[a-f0-9]{64}$' -or
    (Get-FileHash -Algorithm SHA256 -LiteralPath $WebView2Package).Hash -ine $pin[1]) {
    throw 'WebView2 SDK checksum mismatch.'
}
Add-Type -AssemblyName System.IO.Compression.FileSystem
$archive = [IO.Compression.ZipFile]::OpenRead((Resolve-Path -LiteralPath $WebView2Package).Path)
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
$references += @('Microsoft.Web.WebView2.Core.dll','Microsoft.Web.WebView2.Wpf.dll') |
    ForEach-Object { '/r:' + (Join-Path $output $_) }
$sources = @('pet.cs','pet-capture.cs','pet-gestures.cs','pet-gaze.cs','pet-annotation.cs','pet-annotation-media.cs','pet-m6-input.cs') | ForEach-Object { Join-Path $native $_ }
$defaults = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../../runtime/api/resources/desktop-defaults.json')).Path
$exe = Join-Path $output 'ReductionPet.exe'
& (Join-Path $framework 'csc.exe') /nologo /target:winexe /platform:x64 /optimize+ "/out:$exe" "/resource:$defaults,Reduction.desktop-defaults.json" "/win32icon:$(Join-Path $output 'reduction.ico')" @references @sources
if ($LASTEXITCODE -ne 0 -or !(Test-Path -LiteralPath $exe -PathType Leaf)) { throw 'Native shell compilation failed.' }

$supervisor = Join-Path $output 'ReductionWorkspace.exe'
& (Join-Path $framework 'csc.exe') /nologo /target:exe /platform:x64 /optimize+ "/out:$supervisor" "/r:$(Join-Path $framework 'System.Web.Extensions.dll')" (Join-Path $native 'workspace-command.cs')
if ($LASTEXITCODE -ne 0 -or !(Test-Path -LiteralPath $supervisor -PathType Leaf)) { throw 'Native workspace supervisor compilation failed.' }

foreach ($file in @('workspace_command.py', 'workspace_stage.py', 'workspace_paths.py')) {
    Copy-Item -LiteralPath (Join-Path $native $file) -Destination $output
}
# A pinned local copy keeps packaging independent of the upstream download site.
# Every file is still checked against the lock below, whichever source it came from.
if (!$WorkspaceDependencyCache) { $WorkspaceDependencyCache = $env:REDUCTION_WINDOWS_SHELL_CACHE }
$dependencies = Get-Content -Raw -LiteralPath (Join-Path $source 'workspace-shell.lock') | ConvertFrom-Json
. (Join-Path $PSScriptRoot 'webview2-sdk.ps1')
$contentCache = if ($WorkspaceDependencyCache) { $WorkspaceDependencyCache }
    elseif ($env:LOCALAPPDATA) { [IO.Path]::Combine($env:LOCALAPPDATA, 'Reduction-build-cache', 'workspace-shell') }
    else { $null }
foreach ($dependency in $dependencies) {
    $target = Join-Path $output $dependency.Name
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
