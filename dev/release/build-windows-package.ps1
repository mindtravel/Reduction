<#
.SYNOPSIS
Packages a Windows x64 desktop distribution, including the offline CARD workers.
.PARAMETER CardPython
64-bit CPython 3.11 or later with beautifulsoup4, soupsieve, typing_extensions, Pillow
and pypandoc_binary installed. The packager copies the runtime and these dependencies.
.PARAMETER CardNode
Windows x64 Node 20 or later. The build host also needs npm on Windows or in WSL.
The installed renderer uses the packaged Node and the user's Edge or configured browser.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidatePattern('^\d+\.\d+\.\d+$')][string]$Version,
    [Parameter(Mandatory)][string]$JavaRuntime,
    [ValidateSet('internal','beta','stable')][string]$Channel = 'stable',
    [string]$Distribution,
    [string]$WebView2Package,
    [string]$CardPython = "python.exe",
    [string]$CardNode = "node.exe",
    [string]$OutputDir
)
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../..')).Path
$desktop = Join-Path $root 'platform/windows'
if (!(Test-Path -LiteralPath (Join-Path $desktop 'build.gradle.kts') -PathType Leaf)) {
    $desktop = Join-Path $root 'device/windows'
    if (!(Test-Path -LiteralPath $desktop -PathType Container)) { $desktop = Join-Path $root 'desktop' }
}
if (!$Distribution) { $Distribution = Join-Path $desktop 'build/install/reduction' }
if (!$OutputDir) { $OutputDir = Join-Path $root 'dist' }
$lib = Join-Path $Distribution 'lib'
if (!(Test-Path -LiteralPath (Join-Path $lib 'desktop.jar') -PathType Leaf)) { throw 'Build :platform:windows:installDist first.' }
if (!(Test-Path -LiteralPath (Join-Path $JavaRuntime 'bin/java.exe') -PathType Leaf)) { throw 'Supply a Windows Java 17 runtime.' }
$javaProperties = Get-Content -LiteralPath (Join-Path $JavaRuntime 'release')
if (!($javaProperties -match '^JAVA_VERSION="17\.') -or !($javaProperties -match '^OS_ARCH="(amd64|x86_64)"')) {
    throw 'The package needs a Windows x64 Java 17 runtime.'
}
function Limit-JavaRuntime {
    # The JDK carries build-only jmods, sources and compiler launchers. The installed
    # application needs the runtime image and native libraries, not the toolchain.
    param([Parameter(Mandatory)][string]$Runtime)
    foreach ($directory in @('jmods', 'include')) {
        $path = Join-Path $Runtime $directory
        if (Test-Path -LiteralPath $path) { Remove-Item -LiteralPath $path -Recurse -Force }
    }
    foreach ($name in @('lib/src.zip', 'lib/ct.sym', 'lib/jvm.lib', 'lib/jawt.lib')) {
        $path = Join-Path $Runtime $name
        if (Test-Path -LiteralPath $path) { Remove-Item -LiteralPath $path -Force }
    }
    Get-ChildItem -LiteralPath (Join-Path $Runtime 'bin') -File -Filter '*.exe' |
        Where-Object { $_.Name -notin @('java.exe', 'javaw.exe') } |
        Remove-Item -Force
    foreach ($name in @('bin/java.exe', 'bin/server/jvm.dll', 'lib/modules',
            'conf/security/java.security', 'release')) {
        if (!(Test-Path -LiteralPath (Join-Path $Runtime $name) -PathType Leaf)) {
            throw "The packaged Java runtime is incomplete: $name"
        }
    }
    foreach ($name in @('jmods', 'include', 'lib/src.zip', 'lib/ct.sym')) {
        if (Test-Path -LiteralPath (Join-Path $Runtime $name)) {
            throw "The packaged Java runtime still contains build output: $name"
        }
    }
}

$out = [IO.Directory]::CreateDirectory($OutputDir).FullName
$stage = [IO.Directory]::CreateDirectory((Join-Path $out ('.windows-package-' + [Guid]::NewGuid().ToString('N')))).FullName
try {
    $bundle = [IO.Directory]::CreateDirectory((Join-Path $stage 'bundle')).FullName
    Copy-Item -LiteralPath $lib -Destination $bundle -Recurse
    & $CardPython -X utf8 (Join-Path $PSScriptRoot 'bundle_windows_cards.py') stage $bundle (Get-Command $CardNode -CommandType Application).Source $Distribution
    if ($LASTEXITCODE -ne 0) { throw 'Could not assemble the Windows card runtime.' }
    Copy-Item -LiteralPath $JavaRuntime -Destination (Join-Path $bundle 'java') -Recurse
    Limit-JavaRuntime -Runtime (Join-Path $bundle 'java')
    $inputs = Join-Path $stage '.build-inputs'
    $layout = Get-Content -LiteralPath (Join-Path $inputs 'source-layout.json') -Raw | ConvertFrom-Json
    $expectedWindows = switch ($layout.sourceLayout) {
        'standard-v1' { 'platform/windows' }
        'grouped-v1' { 'device/windows' }
        'legacy-v1' { 'desktop' }
        default { throw 'Unsupported frozen Windows source layout.' }
    }
    $expectedNative = if ($layout.sourceLayout -eq 'standard-v1') { "$expectedWindows/native" } else { $expectedWindows }
    if ($layout.schema -ne 1 -or $layout.windows -cne $expectedWindows -or $layout.native -cne $expectedNative) {
        throw 'Invalid staged Windows source layout.'
    }
    $windowsInputs = Join-Path $inputs $expectedWindows
    $nativeInputs = Join-Path $inputs $expectedNative
    $sdk = Join-Path $inputs 'webview2.nupkg'
    $sdkVersion, $sdkHash = (Get-Content -LiteralPath (Join-Path $windowsInputs 'webview2-sdk.lock') -Raw).Trim() -split '\s+'
    . (Join-Path $PSScriptRoot 'webview2-sdk.ps1')
    Get-WebView2Package -Version $sdkVersion -Sha256 $sdkHash -Target $sdk -Explicit $WebView2Package
    if ((Get-FileHash -Algorithm SHA256 -LiteralPath $sdk).Hash -ine $sdkHash) { throw 'WebView2 SDK checksum mismatch.' }
    & (Join-Path $inputs 'dev/release/build-windows-shell.ps1') -SourceDirectory $windowsInputs -NativeDirectory $nativeInputs -WebView2Package $sdk -OutputDirectory (Join-Path $bundle 'shell')
    if ([IO.Path]::GetDirectoryName([IO.Path]::GetFullPath($inputs)) -ne $stage) { throw 'Invalid build input directory.' }
    Remove-Item -LiteralPath $inputs -Recurse -Force
    [IO.File]::WriteAllText((Join-Path $bundle 'release-id.txt'), "$Version-$([Guid]::NewGuid().ToString('N'))")
    & $CardPython -X utf8 (Join-Path $PSScriptRoot 'bundle_windows_cards.py') seal $bundle $Channel
    if ($LASTEXITCODE -ne 0) { throw 'Could not seal the Windows package manifest.' }
    @(
        '@echo off'
        'setlocal'
        'set "PSModulePath="'
        '"%SystemRoot%\System32\WindowsPowerShell\v1.0\powershell.exe" -NoProfile -ExecutionPolicy Bypass -File "%~dp0install-package.ps1" %*'
        'if errorlevel 1 (pause & exit /b 1)'
    ) | Set-Content -LiteralPath (Join-Path $stage 'Install Reduction.cmd') -Encoding ascii
    Add-Type -AssemblyName System.IO.Compression
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $archive = Join-Path $out "Reduction-Windows-x64-v$Version.zip"
    $temp = "$stage.zip"
    # Windows PowerShell 5's CreateFromDirectory stores backslashes in ZIP names.
    $zip = [IO.Compression.ZipFile]::Open($temp, [IO.Compression.ZipArchiveMode]::Create)
    try {
        foreach ($item in Get-ChildItem -LiteralPath $stage -Recurse -Force) {
            $entry = $item.FullName.Substring($stage.Length + 1).Replace('\','/')
            if (!$item.PSIsContainer) {
                [void][IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $item.FullName, $entry, [IO.Compression.CompressionLevel]::Optimal)
            } elseif ([IO.Directory]::GetFileSystemEntries($item.FullName).Length -eq 0) {
                [void]$zip.CreateEntry($entry + '/')
            }
        }
    } finally { $zip.Dispose() }
    if ([IO.File]::Exists($archive)) { throw "Output already exists. Choose a new version or output directory." }
    [IO.File]::Move($temp, $archive)
    Get-FileHash -LiteralPath $archive
} finally {
    if ($temp -and (Test-Path -LiteralPath $temp)) { Remove-Item -LiteralPath $temp }
    $resolved = (Resolve-Path -LiteralPath $stage).Path
    if ([IO.Path]::GetDirectoryName($resolved) -eq $out -and
        [IO.Path]::GetFileName($resolved) -match '^\.windows-package-[a-f0-9]{32}$') {
        Remove-Item -LiteralPath $resolved -Recurse -Force
    }
}
