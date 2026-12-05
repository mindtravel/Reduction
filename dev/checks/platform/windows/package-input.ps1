function Write-PendingRecovery([string]$InstallDir, $Failure) {
    # Show the step that was running when an installation was left pending, without dumping the
    # whole journal or letting a read failure replace the error that stopped the contract.
    if (!$Failure) { return }
    $path = Join-Path $InstallDir '.activation-recovery/transaction.json'
    if (![IO.File]::Exists($path)) { return }
    $phase = $null
    $message = [string]$Failure
    try {
        $journal = Get-Content -Raw -Encoding UTF8 -LiteralPath $path | ConvertFrom-Json
        if ($journal.PSObject.Properties['phase']) { $phase = $journal.phase }
        if ($journal.PSObject.Properties['failure']) { $message = [string]$journal.failure }
    } catch { Write-Warning "Pending activation recovery transaction could not be read: $($_.Exception.Message)" }
    Write-Output ('Pending activation recovery: ' + ([ordered]@{ phase = $phase; failure = $message } | ConvertTo-Json -Compress))
}

function Open-ContractPackage([string]$Package, [string]$Destination, [string]$SharedPackage) {
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    if (!$SharedPackage) {
        [IO.Compression.ZipFile]::ExtractToDirectory($Package, $Destination)
        return $Destination
    }
    $shared = (Resolve-Path -LiteralPath $SharedPackage).ProviderPath
    $zip = [IO.Compression.ZipFile]::OpenRead($Package)
    $sha = [Security.Cryptography.SHA256]::Create()
    try {
        foreach ($name in 'bundle/release-manifest.json','install-package.ps1') {
            $entry = $zip.GetEntry($name)
            if (!$entry) { throw "Candidate ZIP is missing $name" }
            $stream = $entry.Open()
            try { $expected = [BitConverter]::ToString($sha.ComputeHash($stream)).Replace('-','') }
            finally { $stream.Dispose() }
            if ((Get-FileHash -LiteralPath (Join-Path $shared $name)).Hash -cne $expected) { throw "Shared package differs from its ZIP: $name" }
        }
    } finally { $sha.Dispose(); $zip.Dispose() }
    return $shared
}
