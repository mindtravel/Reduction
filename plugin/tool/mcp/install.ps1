param(
    [Parameter(Mandatory=$true)][string]$HomeDir,
    [Parameter(Mandatory=$true)][string]$AccountsRoot,
    [Parameter(Mandatory=$true)][string]$AccountFolders,
    [Parameter(Mandatory=$true)][string]$ProbePath,
    [Parameter(Mandatory=$true)][string]$ProbeValue,
    [Parameter(Mandatory=$true)][string]$ManifestPath,
    [string]$Node = ''
)
$ErrorActionPreference = 'Stop'
function Fail([string]$Code, [string]$Url = '') {
    $reply = [ordered]@{ ok = $false; code = $Code }
    if ($Url) { $reply.url = $Url }
    Write-Output ($reply | ConvertTo-Json -Compress)
    exit 1
}
try {
    $nodeExe = $null
    if ($Node -and (Test-Path -LiteralPath $Node -PathType Leaf)) { $nodeExe = $Node }
    else {
        $found = Get-Command node.exe -ErrorAction SilentlyContinue
        if ($found) { $nodeExe = $found.Source }
    }
    if (-not $nodeExe) { Fail 'node_required' 'https://nodejs.org/en/download' }
    $npm = Join-Path (Split-Path -Parent $nodeExe) 'npm.cmd'
    if (-not (Test-Path -LiteralPath $npm -PathType Leaf)) {
        $found = Get-Command npm.cmd -ErrorAction SilentlyContinue
        if ($found) { $npm = $found.Source }
    }
    if (-not (Test-Path -LiteralPath $npm -PathType Leaf)) { Fail 'node_required' 'https://nodejs.org/en/download' }

    $accounts = Join-Path $PSScriptRoot 'accounts.ps1'
    & $accounts -Root $AccountsRoot -Folders ($AccountFolders -split ',') -ProbePath $ProbePath -ProbeValue $ProbeValue
    if ($LASTEXITCODE -and $LASTEXITCODE -ne 0) { Fail 'install_failed' }

    $env:PATH = (Split-Path -Parent $nodeExe) + ';' + $env:PATH
    Push-Location $HomeDir
    $previous = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        & $npm ci --ignore-scripts --no-bin-links --no-fund --no-audit 2>&1 | ForEach-Object { [Console]::Error.WriteLine($_) }
        $code = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $previous
        Pop-Location
    }
    if ($code -ne 0) { Fail 'install_failed' }

    $manifest = Get-Content -Raw -Encoding UTF8 -LiteralPath $ManifestPath | ConvertFrom-Json
    foreach ($asset in @($manifest.assets)) {
        if (!$asset) { continue }
        $target = [string]$asset.path
        $expected = [string]$asset.sha256
        if ((Test-Path -LiteralPath $target -PathType Leaf) -and
            ((Get-FileHash -LiteralPath $target -Algorithm SHA256).Hash.ToLowerInvariant() -eq $expected)) { continue }
        $parent = Split-Path -Parent $target
        New-Item -ItemType Directory -Force -Path $parent | Out-Null
        $download = $target + '.download'
        try {
            Invoke-WebRequest -Uri ([string]$asset.url) -OutFile $download -UseBasicParsing
            if ((Get-FileHash -LiteralPath $download -Algorithm SHA256).Hash.ToLowerInvariant() -ne $expected) {
                throw 'Invalid SHA256'
            }
            Move-Item -LiteralPath $download -Destination $target -Force
        } catch {
            Remove-Item -LiteralPath $download -Force -ErrorAction SilentlyContinue
            Fail 'download_failed'
        }
    }
    Write-Output '{"ok":true,"state":"installed"}'
    exit 0
} catch {
    Fail 'install_failed'
}
