[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Bundle,
    [Parameter(Mandatory)][string]$JavaHome,
    [string]$Java,
    [string]$ShellDirectory
)
$ErrorActionPreference = 'Stop'
$bundlePath = (Resolve-Path -LiteralPath $Bundle).ProviderPath
if ($ShellDirectory) { $shell = (Resolve-Path -LiteralPath $ShellDirectory).ProviderPath } else { $shell = Join-Path $bundlePath 'shell' }
$lib = Join-Path $bundlePath 'lib'
$compiler = Join-Path $JavaHome 'bin/javac.exe'
if (!$Java) { $Java = Join-Path $bundlePath 'java/bin/java.exe' }
foreach ($file in $compiler, $Java, (Join-Path $shell 'ReductionWorkspace.exe'), (Join-Path $lib 'desktop.jar')) {
    if (!(Test-Path -LiteralPath $file -PathType Leaf)) { throw "WORKSPACEHOST01 is missing $file" }
}
$scratch = [IO.Directory]::CreateDirectory((Join-Path $env:TEMP ('host-command-' + [guid]::NewGuid().ToString('N')))).FullName
$classes = [IO.Directory]::CreateDirectory((Join-Path $scratch 'classes')).FullName
$classpath = Join-Path $lib '*'
& $compiler -encoding UTF-8 -cp $classpath -d $classes (Join-Path $PSScriptRoot 'HostCommandContract.java')
if ($LASTEXITCODE) { throw 'WORKSPACEHOST01 compilation failed.' }
function Get-AppContainerWorkspaceProfiles {
    $storage = 'HKCU:\Software\Classes\Local Settings\Software\Microsoft\Windows\CurrentVersion\AppContainer\Storage'
    if (!(Test-Path -LiteralPath $storage)) { return @() }
    return @(Get-ChildItem -LiteralPath $storage |
        Where-Object { $_.PSChildName.ToLowerInvariant().StartsWith('reduction.workspace.') } |
        ForEach-Object { $_.PSChildName })
}
$before = @(Get-AppContainerWorkspaceProfiles)
$saved = @{}
foreach ($name in 'REDUCTION_ROOT','REDUCTION_CONFIG_DIR','REDUCTION_DATA_DIR','REDUCTION_TOOLS_DIR') {
    $saved[$name] = [Environment]::GetEnvironmentVariable($name, 'Process')
}
try {
    $env:REDUCTION_ROOT = $bundlePath
    $env:REDUCTION_CONFIG_DIR = Join-Path $scratch 'config'
    $env:REDUCTION_DATA_DIR = Join-Path $scratch 'data'
    $env:REDUCTION_TOOLS_DIR = Join-Path $scratch 'tools'
    [IO.Directory]::CreateDirectory($env:REDUCTION_CONFIG_DIR) | Out-Null
    [IO.Directory]::CreateDirectory($env:REDUCTION_DATA_DIR) | Out-Null
    [IO.Directory]::CreateDirectory($env:REDUCTION_TOOLS_DIR) | Out-Null
    & $Java '-Dfile.encoding=UTF-8' -cp "$classes;$classpath" HostCommandContract `
        --platform windows --supervisor (Join-Path $shell 'ReductionWorkspace.exe') --root $scratch
    $code = $LASTEXITCODE
} finally {
    foreach ($name in $saved.Keys) { [Environment]::SetEnvironmentVariable($name, $saved[$name], 'Process') }
    $helper = Join-Path $shell 'ReductionWorkspace.exe'
    foreach ($name in @(Get-AppContainerWorkspaceProfiles | Where-Object { $before -notcontains $_ })) {
        $hex = $name.Substring($name.LastIndexOf('.') + 1)
        try {
            $identity = [guid]::ParseExact($hex, 'N')
            & $helper --delete $identity.ToString('D') | Out-Null
            if ($LASTEXITCODE) { throw "the helper exited with $LASTEXITCODE" }
        } catch {
            throw "WORKSPACEHOST01 could not remove the AppContainer profile $name`: $($_.Exception.Message)"
        }
    }
    $after = @(Get-AppContainerWorkspaceProfiles)
    if ($after.Count -ne $before.Count) { throw 'WORKSPACEHOST01 leaked an AppContainer profile.' }
    try { Remove-Item -LiteralPath $scratch -Recurse -Force -ErrorAction Stop } catch { Write-Warning "Host command scratch cleanup failed: $($_.Exception.Message)" }
}
if ($code) { throw 'The host command contract failed.' }
