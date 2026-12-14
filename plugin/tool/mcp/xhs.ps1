param([ValidateSet('install','login','run','start')] [string]$Action = 'install')
$ErrorActionPreference = 'Stop'
$homeDir = Join-Path $env:LOCALAPPDATA 'ReductionMCP'
$folder = Join-Path $homeDir 'xhs'
$marker = Join-Path $homeDir 'xhs.on'
$packages = @{
    'xiaohongshu-mcp-windows-amd64.exe'   = 'b687e45f5368c419b8657f93e3247bbec49cd6b11a71c6629b128365f53e54b2'
    'xiaohongshu-login-windows-amd64.exe' = 'd1038eca3624c9b308dc65eb25ccba5c047d7346613a54c52463e61dcd4f13a1'
}
New-Item -ItemType Directory -Force -Path $folder | Out-Null
Push-Location $folder
try {
    foreach ($file in $packages.Keys) {
        if ($Action -eq 'install' -and -not (Test-Path -LiteralPath $file)) {
            $url = "https://github.com/xpzouying/xiaohongshu-mcp/releases/download/v2.8.0/$file"
            Invoke-WebRequest -Uri $url -OutFile "$file.download"
            if ((Get-FileHash "$file.download").Hash -ne $packages[$file]) { throw "Invalid SHA256 for $file" }
            Move-Item -LiteralPath "$file.download" -Destination $file
        }
        if ((Get-FileHash -LiteralPath $file).Hash -ne $packages[$file]) { throw "Invalid SHA256 for $file" }
    }
    if ($Action -in 'login','start') {
        & .\xiaohongshu-login-windows-amd64.exe
        if ($LASTEXITCODE) { throw 'XHS login failed' }
    }
    if ($Action -in 'run','start') {
        $old = $env:AUTH_TOKEN
        $token = [guid]::NewGuid().ToString('N')
        New-Item -ItemType File -Path $marker -Value $token | Out-Null
        try {
            $env:AUTH_TOKEN = $token
            & .\xiaohongshu-mcp-windows-amd64.exe -port 127.0.0.1:18060
        } finally {
            $env:AUTH_TOKEN = $old
            if ((Get-Content -LiteralPath $marker -Raw -ErrorAction SilentlyContinue) -eq $token) {
                Remove-Item -LiteralPath $marker
            }
        }
    }
    if ($Action -ne 'install' -and $LASTEXITCODE) { throw "XHS $Action failed" }
} finally { Pop-Location }
