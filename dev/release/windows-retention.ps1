# Only invoked by the sealed release path after phone update placement.
param(
    [Parameter(Mandatory)][ValidateSet('beta','stable')][string]$Channel,
    [Parameter(Mandatory)][string]$Release,
    [Parameter(Mandatory)][string]$Manifest
)
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot '../../platform/windows/windows-release.ps1')

function Assert-PlainPath([string]$Path) {
    if ([IO.File]::GetAttributes($Path) -band [IO.FileAttributes]::ReparsePoint) {
        throw "Linked installation path: $Path"
    }
}

function Remove-RetiredBundle($Record) {
    $id = $Record.releaseId
    $bundle = Join-Path $bundles $id
    $cache = Join-Path $repairs ($id + '-card.zip')
    Assert-PlainPath $bundle
    Assert-PlainPath (Join-Path $bundle 'release-manifest.json')
    Assert-PlainPath (Join-Path $bundle 'release-id.txt')
    $identity = Read-ReleaseManifest $bundle
    if ($identity.channel -cne $Channel -or $identity.releaseId -cne $id -or
        $identity.manifestSha256 -cne $Record.manifestSha256) { throw 'Release identity mismatch' }

    # Do not recurse into links even on Windows PowerShell 5.1. Refuse unknown files.
    $pending = [Collections.Generic.Stack[string]]::new()
    $pending.Push($bundle)
    while ($pending.Count) {
        foreach ($item in Get-ChildItem -LiteralPath $pending.Pop() -Force) {
            if ($item.Attributes -band [IO.FileAttributes]::ReparsePoint) { throw 'Linked package entry' }
            if ($item.PSIsContainer) { $pending.Push($item.FullName) }
        }
    }
    $verified = Read-ReleaseManifest $bundle -VerifyFiles
    if ($verified.manifestSha256 -cne $Record.manifestSha256) { throw 'Changed release manifest' }
    if (Test-Path -LiteralPath $cache) {
        Assert-PlainPath $cache
        $files = @(Get-CardRuntimeFiles $bundle $verified)
        if (!$files.Count -or !(Test-CardRuntimeArchive $cache $files)) { throw 'Invalid repair archive' }
    }
    foreach ($path in @($bundle,$cache)) {
        if ((Test-Path -LiteralPath $path) -and (Resolve-Path -LiteralPath $path).ProviderPath -cne $path) {
            throw 'Unexpected installation path'
        }
    }
    Remove-Item -LiteralPath $bundle -Recurse -Force
    if (Test-Path -LiteralPath $cache) { Remove-Item -LiteralPath $cache -Force }
    Write-Output "Retired Windows bundle $id"
}

$records = [Console]::In.ReadToEnd() | ConvertFrom-Json
$name = if ($Channel -eq 'beta') { 'Reduction-beta' } else { 'Reduction' }
$install = Join-Path $env:LOCALAPPDATA $name
$bundles = Join-Path $install 'bundles'
$repairs = Join-Path $install 'repair-cache'
$lock = Get-InstallationLock $install
$held = $false
try {
    Enter-InstallationLock $lock
    $held = $true
    foreach ($path in @($install,$bundles,$repairs)) { Assert-PlainPath $path }
    if (Test-Path -LiteralPath (Join-Path $install '.activation-recovery')) { return }
    $receipt = Join-Path $install 'installation.json'
    Assert-PlainPath $receipt
    $package = (Get-Content -Raw -Encoding UTF8 -LiteralPath $receipt | ConvertFrom-Json).Package
    if ($package.releaseId -cne $Release -or $package.manifestSha256 -cne $Manifest) { return }
    $known = @{}
    foreach ($row in $records) {
        $id = $row.releaseId
        if ($id -cnotmatch '^\d+\.\d+\.\d+-[a-f0-9]{32}$' -or $row.manifestSha256 -cnotmatch '^[a-f0-9]{64}$' -or
            $known.ContainsKey($id)) { throw 'Invalid Windows retention inventory' }
        if ([IO.Directory]::Exists((Join-Path $bundles $id))) { $known[$id] = $row }
    }
    $current = $known[$Release]
    if (!$current -or $current.code -le 0 -or $current.manifestSha256 -cne $Manifest) { return }
    $previous = $known.Values | Where-Object { $_.code -gt 0 -and $_.code -lt $current.code } |
        Sort-Object code -Descending | Select-Object -First 1
    $running = (Get-CimInstance Win32_Process -Property CommandLine,ExecutablePath |
        ForEach-Object { $_.CommandLine; $_.ExecutablePath }) -join [Environment]::NewLine
    foreach ($record in $known.Values) {
        $id = $record.releaseId
        if ($record.code -ge $current.code -or $id -eq $previous.releaseId -or
            $running.IndexOf($id,[StringComparison]::OrdinalIgnoreCase) -ge 0) { continue }
        try { Remove-RetiredBundle $record }
        catch { Write-Warning "Windows bundle $id retained: $_" }
    }
} finally {
    if ($held) { $lock.ReleaseMutex() }
    $lock.Dispose()
}
