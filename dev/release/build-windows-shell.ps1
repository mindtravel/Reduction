# Build one immutable Windows shell. This command never writes an installation.
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$OutputDirectory,
    [Parameter(Mandatory)][string]$WebView2Package,
    [string]$SourceDirectory = (Join-Path $PSScriptRoot '../../platform/windows'),
    [string]$NativeDirectory
)
$ErrorActionPreference = 'Stop'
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
$exe = Join-Path $output 'ReductionPet.exe'
& (Join-Path $framework 'csc.exe') /nologo /target:winexe /platform:x64 /optimize+ "/out:$exe" "/win32icon:$(Join-Path $output 'reduction.ico')" @references @sources
if ($LASTEXITCODE -ne 0 -or !(Test-Path -LiteralPath $exe -PathType Leaf)) { throw 'Native shell compilation failed.' }
