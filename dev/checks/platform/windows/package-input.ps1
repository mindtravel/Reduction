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
