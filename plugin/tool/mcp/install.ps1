$ErrorActionPreference = 'Stop'
$dest = Join-Path $env:LOCALAPPDATA 'ReductionMCP'
New-Item -ItemType Directory -Force -Path $dest | Out-Null
foreach ($file in 'package.json','package-lock.json','mcp.mjs','xhs.ps1') {
    Copy-Item -LiteralPath (Join-Path $PSScriptRoot $file) -Destination $dest
}
Push-Location $dest
try {
    $node = (Get-Content "$env:LOCALAPPDATA\Reduction-beta\installation.json" -Raw | ConvertFrom-Json).Node
    if (Get-Command npm.cmd -ErrorAction SilentlyContinue) {
        npm.cmd ci --ignore-scripts --no-bin-links --no-fund --no-audit
    } else {
        $npm = (wsl.exe --cd / -e bash -c 'wslpath -w "$(readlink -f /usr/bin/npm)"' 2>$null)
        if (-not $npm -or -not (Test-Path -LiteralPath $npm)) { throw 'Install npm for Windows or WSL' }
        & $node $npm ci --fetch-retries=1 --ignore-scripts --no-bin-links --no-fund --no-audit
    }
    if ($LASTEXITCODE) { throw 'npm ci failed' }

    if (-not (Test-Path demo.on)) { New-Item -ItemType File demo.on | Out-Null }
    & $node .\mcp.mjs demo echo '{"message":"Reduction MCP"}'
    if ($LASTEXITCODE) { throw 'MCP echo failed' }
    Write-Host "Installed in $dest"
} finally { Pop-Location }
