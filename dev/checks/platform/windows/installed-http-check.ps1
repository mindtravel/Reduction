[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Distribution,
    [Parameter(Mandatory)][string]$Manifest,
    [Parameter(Mandatory)][string]$Evidence,
    [Parameter(Mandatory)][string]$Java,
    [Parameter(Mandatory)][string]$Root,
    [Parameter(Mandatory)][string]$WebAssets
)
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
Add-Type -AssemblyName System.Net.Http | Out-Null

# Prove an installed desktop distribution without a browser: start the packaged host
# on its own loopback port with Windows Java, fetch what the page fetches, and call
# the bridge in the same order. The Linux side computes the expected asset digests
# and the frozen desktop JAR digest into the manifest; this script refuses to pass
# if the served bytes differ.

$reportPath = Join-Path $Evidence 'report.json'
$hostProcess = $null
$hostPid = $null
$client = $null
$scratch = $null
$profile = $null
$ready = $false
$exitCode = 0
$base = $null

$scenario = [ordered]@{
    id = 'installed-http'
    status = 'running'
    steps = @()
    assets = [ordered]@{}
    settings = [ordered]@{}
    card = [ordered]@{}
    history = [ordered]@{}
    reload = [ordered]@{}
    host = [ordered]@{ pid = $null; ready = $false }
    shutdown = [ordered]@{ pid = $null; state = 'not-started' }
    scratchRemoved = $false
}
$report = [ordered]@{
    schema = 3
    status = 'running'
    startedAt = (Get-Date).ToUniversalTime().ToString('o')
    host = 'isolated-desktop-http'
    negativeControl = $null
    desktopJarSha256 = $null
    assetManifestSha256 = $null
    scenarios = @($scenario)
}

function Write-Report {
    $report.finishedAt = (Get-Date).ToUniversalTime().ToString('o')
    $json = ConvertTo-Json -InputObject $report -Depth 20
    [IO.File]::WriteAllText($reportPath, $json + "`n", [Text.UTF8Encoding]::new($false))
}

function Add-Step([string]$Label, [scriptblock]$Body) {
    $watch = [Diagnostics.Stopwatch]::StartNew()
    try {
        & $Body
        $scenario.steps = @($scenario.steps) + ([ordered]@{
            label = $Label; status = 'passed'; durationMs = $watch.ElapsedMilliseconds })
    } catch {
        $scenario.steps = @($scenario.steps) + ([ordered]@{
            label = $Label; status = 'failed'; durationMs = $watch.ElapsedMilliseconds
            error = $_.Exception.Message })
        throw
    }
}

function Assert-True([bool]$Condition, [string]$Message) {
    if (-not $Condition) { throw $Message }
}

function Read-Shared([string]$Path) {
    if (-not (Test-Path -LiteralPath $Path)) { return '' }
    try {
        $stream = [IO.File]::Open($Path, [IO.FileMode]::Open, [IO.FileAccess]::Read, [IO.FileShare]::ReadWrite)
        try {
            $reader = [IO.StreamReader]::new($stream, [Text.Encoding]::UTF8)
            try { return $reader.ReadToEnd() } finally { $reader.Dispose() }
        } finally {
            $stream.Dispose()
        }
    } catch {
        return ''
    }
}

function Get-StringSha([string]$Text) {
    $sha = [Security.Cryptography.SHA256]::Create()
    try {
        $hash = $sha.ComputeHash([Text.Encoding]::UTF8.GetBytes($Text))
    } finally {
        $sha.Dispose()
    }
    return ([BitConverter]::ToString($hash)).Replace('-', '').ToLowerInvariant()
}

function Get-NormalizedSha([byte[]]$Bytes) {
    $text = [Text.Encoding]::UTF8.GetString($Bytes)
    return Get-StringSha $text.Replace("`r`n", "`n")
}

function StringArgs([string]$Value) {
    return '[' + (ConvertTo-Json -InputObject $Value -Compress) + ']'
}

function Invoke-Bridge([string]$Method, [string]$ArgsJson, [bool]$Authorized) {
    $request = [Net.Http.HttpRequestMessage]::new([Net.Http.HttpMethod]::Post, "$base/bridge/$Method")
    $request.Content = [Net.Http.StringContent]::new($ArgsJson, [Text.Encoding]::UTF8, 'application/json')
    if ($Authorized) { [void]$request.Headers.Add('X-Reduction', '1') }
    try {
        $response = $client.SendAsync($request).GetAwaiter().GetResult()
        $bytes = $response.Content.ReadAsByteArrayAsync().GetAwaiter().GetResult()
        $status = [int]$response.StatusCode
        $text = [Text.Encoding]::UTF8.GetString($bytes)
    } finally {
        $request.Dispose()
        if ($response) { $response.Dispose() }
    }
    return [pscustomobject]@{ status = $status; text = $text }
}

function Invoke-BridgeResult([string]$Method, [string]$ArgsJson) {
    $response = Invoke-Bridge $Method $ArgsJson $true
    if ($response.status -ne 200) {
        throw "$Method returned HTTP $($response.status): $($response.text)"
    }
    $parsed = ConvertFrom-Json -InputObject $response.text
    return $parsed.result
}

function Get-Bytes([string]$Path) {
    $response = $client.GetAsync($base + $Path).GetAwaiter().GetResult()
    try {
        $bytes = $response.Content.ReadAsByteArrayAsync().GetAwaiter().GetResult()
        $status = [int]$response.StatusCode
    } finally {
        $response.Dispose()
    }
    if ($status -ne 200) { throw "$Path returned HTTP $status" }
    return ,$bytes
}

function History-Key($Rows) {
    return (ConvertTo-Json -InputObject @($Rows) -Compress -Depth 20)
}

function Stop-OwnedHost {
    if (-not $hostPid) { return [ordered]@{ pid = $null; state = 'not-started' } }
    $process = Get-CimInstance Win32_Process -Filter "ProcessId=$hostPid" -ErrorAction SilentlyContinue
    if (-not $process) { return [ordered]@{ pid = $hostPid; state = 'gone' } }
    # A reused PID that no longer carries this profile is not ours; leave it alone.
    if (-not ($process.CommandLine -and $process.CommandLine.Contains($profile))) {
        return [ordered]@{ pid = $hostPid; state = 'left-running' }
    }
    # A child can exit while taskkill walks the tree. Preserve its diagnostics without
    # letting PowerShell turn stderr into a terminating error before Write-Report.
    try {
        $stop = Start-Process -FilePath (Join-Path $env:SystemRoot 'System32/taskkill.exe') `
            -ArgumentList "/PID $hostPid /T /F" -WindowStyle Hidden -PassThru `
            -RedirectStandardError (Join-Path $Evidence 'shutdown.stderr.log')
        $null = $stop.Handle
        try {
            if (!$stop.WaitForExit(10000)) { $stop.Kill() }
        } finally { $stop.Dispose() }
    } catch {
        Write-Warning "Unable to stop isolated host: $_"
    }
    if ($hostProcess.WaitForExit(10000)) { return [ordered]@{ pid = $hostPid; state = 'gone' } }
    return [ordered]@{ pid = $hostPid; state = 'alive' }
}

function Remove-Scratch {
    if (-not $scratch) { return $false }
    for ($attempt = 0; $attempt -lt 20; $attempt++) {
        try {
            Remove-Item -LiteralPath $scratch -Recurse -Force -ErrorAction Stop
            return -not (Test-Path -LiteralPath $scratch)
        } catch {
            Start-Sleep -Milliseconds 250
        }
    }
    return -not (Test-Path -LiteralPath $scratch)
}

try {
    $manifestData = ConvertFrom-Json -InputObject ([IO.File]::ReadAllText($Manifest, [Text.Encoding]::UTF8))
    $expectedAssets = [ordered]@{}
    foreach ($property in $manifestData.assets.PSObject.Properties) {
        $expectedAssets[$property.Name] = ([string]$property.Value).ToLowerInvariant()
    }
    $expectedManifestSha = ([string]$manifestData.assetManifestSha256).ToLowerInvariant()
    $expectedJarSha = ([string]$manifestData.desktopJarSha256).ToLowerInvariant()
    Assert-True ($expectedAssets.Count -gt 0) 'The asset manifest is empty'
    Assert-True ($expectedManifestSha.Length -eq 64) 'The asset manifest digest is missing'
    Assert-True ($expectedJarSha.Length -eq 64) 'The frozen desktop JAR digest is missing'

    $cache = Join-Path ([Environment]::GetFolderPath('UserProfile')) '.cache'
    [IO.Directory]::CreateDirectory($cache) | Out-Null
    $scratch = Join-Path $cache ('rh-' + [Guid]::NewGuid().ToString('N').Substring(0, 8))
    [IO.Directory]::CreateDirectory($scratch) | Out-Null
    $profile = Join-Path $scratch 'profile'
    $config = Join-Path $profile 'config'
    $data = Join-Path $profile 'data'
    foreach ($directory in @($profile, $config, $data)) {
        [IO.Directory]::CreateDirectory($directory) | Out-Null
    }
    $library = Join-Path $scratch 'lib'
    Copy-Item -LiteralPath (Join-Path $Distribution 'lib') -Destination $library -Recurse -Force

    $jar = Join-Path $library 'desktop.jar'
    Assert-True (Test-Path -LiteralPath $jar) 'The distribution has no desktop.jar'
    $jarSha = (Get-FileHash -LiteralPath $jar -Algorithm SHA256).Hash.ToLowerInvariant()
    Assert-True ($jarSha -eq $expectedJarSha) 'The distribution desktop.jar differs from the frozen JAR'
    $report.desktopJarSha256 = $jarSha
    $report.assetManifestSha256 = $expectedManifestSha

    $listener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, 0)
    $listener.Start()
    $port = [int]$listener.LocalEndpoint.Port
    $listener.Stop()
    $base = "http://127.0.0.1:$port"

    $env:DEEPSEEK_API_KEY = ''
    $env:HOME = $profile
    $env:USERPROFILE = $profile
    $env:APPDATA = $profile
    $env:LOCALAPPDATA = $profile
    $env:REDUCTION_ROOT = $Root
    $env:REDUCTION_CONFIG_DIR = $config
    $env:REDUCTION_DATA_DIR = $data
    $env:REDUCTION_WEB_ASSETS = $WebAssets
    $env:TEMP = $scratch
    $env:TMP = $scratch
    $javaBin = Split-Path -Parent $Java
    if ($javaBin) { $env:JAVA_HOME = Split-Path -Parent $javaBin }

    $stdout = Join-Path $scratch 'host.stdout.log'
    $stderr = Join-Path $scratch 'host.stderr.log'
    $arguments = @(
        "-Duser.home=`"$profile`"",
        '-cp',
        "`"$library\*`"",
        'com.mindtravel.reduction.app.desktophost.DesktopEntryKt',
        [string]$port
    )
    $hostProcess = Start-Process -FilePath $Java -ArgumentList $arguments -WorkingDirectory $scratch `
        -WindowStyle Hidden -PassThru -RedirectStandardOutput $stdout -RedirectStandardError $stderr
    $hostPid = [int]$hostProcess.Id
    $null = $hostProcess.Handle
    $scenario.host.pid = $hostPid

    Add-Step 'wait for the packaged host to serve its loopback port' {
        $deadline = (Get-Date).AddSeconds(90)
        while ((Get-Date) -lt $deadline) {
            $hostProcess.Refresh()
            if ($hostProcess.HasExited) {
                throw "Host exited before startup: $(Read-Shared $stdout) $(Read-Shared $stderr)"
            }
            if ((Read-Shared $stdout).Contains("http://localhost:$port")) { break }
            Start-Sleep -Milliseconds 100
        }
        $hostProcess.Refresh()
        Assert-True (-not $hostProcess.HasExited -and
            (Read-Shared $stdout).Contains("http://localhost:$port")) 'Host startup timed out'
        $ready = $true
        $scenario.host.ready = $true
    }

    $handler = [Net.Http.HttpClientHandler]::new()
    $client = [Net.Http.HttpClient]::new($handler)
    $client.Timeout = [TimeSpan]::FromSeconds(15)

    Add-Step 'refuse bridge orders that do not carry the page header' {
        $unauthorized = Invoke-Bridge 'loadHistory' '[]' $false
        Assert-True ($unauthorized.status -eq 403) "Unauthorized bridge call returned HTTP $($unauthorized.status)"
    }

    Add-Step 'serve every UI asset with the checkout bytes' {
        foreach ($name in $expectedAssets.Keys) {
            $bytes = Get-Bytes ('/' + $name)
            $served = Get-NormalizedSha $bytes
            Assert-True ($served -eq $expectedAssets[$name]) "Served UI differs from checkout: $name"
            $scenario.assets[$name] = $served
        }
    }

    $settingsJson = [string](Invoke-BridgeResult 'loadSettings' '[]')
    $settings = ConvertFrom-Json -InputObject $settingsJson
    Assert-True ($null -ne $settings.roleModels) 'Settings do not carry role models'

    Add-Step 'save and reload settings through the page bridge' {
        $scenario.settings.autoSpeakBefore = [bool]$settings.autoSpeak
        $proposed = $settings.PSObject.Copy()
        $proposed.autoSpeak = $false
        $payload = ConvertTo-Json -InputObject ([ordered]@{ original = $settings; settings = $proposed }) -Depth 100 -Compress
        $receipt = ConvertFrom-Json -InputObject ([string](Invoke-BridgeResult 'saveSettings' (StringArgs $payload)))
        Assert-True ($receipt.ok -eq $true) ('Settings save failed: ' + $payload)
        $reloaded = ConvertFrom-Json -InputObject ([string](Invoke-BridgeResult 'loadSettings' '[]'))
        Assert-True ($reloaded.autoSpeak -eq $false) 'Saved settings did not survive a reload'
        $scenario.settings.autoSpeakAfter = [bool]$reloaded.autoSpeak
        $scenario.settings.saved = $true
    }

    $historyBefore = ConvertFrom-Json -InputObject ([string](Invoke-BridgeResult 'loadHistory' '[]'))
    if ($null -eq $historyBefore) { $historyBefore = @() }
    $scenario.history.before = @($historyBefore)
    $scenario.history.ids = @($historyBefore | ForEach-Object { [string]$_.id })

    $sample = [Guid]::NewGuid().ToString('N').Substring(0, 8)
    $path = 'regression/path-sample-' + $sample
    $seededText = 'first body ' + $sample
    $seededContent = '<!doctype html><html><body><p>' + $seededText + '</p></body></html>'
    $scope = [string](Invoke-BridgeResult 'cardWriteScope' '[]')
    $create = [ordered]@{
        scope = $scope
        operationId = [Guid]::NewGuid().ToString()
        action = 'create'
        path = $path
        content = $seededContent
        purpose = 'regression'
    }
    $created = ConvertFrom-Json -InputObject ([string](Invoke-BridgeResult 'submitCardWrite' (StringArgs (ConvertTo-Json -InputObject $create -Compress))))
    $cardId = [string]$created.cardId
    $document = [string](Invoke-BridgeResult 'readCard' (StringArgs $cardId))
    $scenario.card.cardId = $cardId
    $scenario.card.createdStatus = [string]$created.status
    $scenario.card.path = [string]$created.path
    $scenario.card.seededText = $seededText
    $scenario.card.documentSha256 = Get-StringSha $document

    Add-Step 'create a card and read back the same host record' {
        Assert-True ($created.status -eq 'created') "Card create returned $($created.status)"
        Assert-True ($cardId.Length -gt 0) 'Card create returned no identity'
        Assert-True (([string](Invoke-BridgeResult 'resolveCardLink' (StringArgs $path))) -eq $cardId) 'New card link does not resolve to its identity'
        Assert-True ($document.Contains($seededText)) 'Read card does not contain the seeded text'
        $listed = ConvertFrom-Json -InputObject ([string](Invoke-BridgeResult 'listCards' '[]'))
        $row = @($listed | Where-Object { $_.id -eq $cardId })
        Assert-True ($row.Count -eq 1) 'The created card is missing from the directory'
        Assert-True ([string]$row[0].name -eq $path) ('The directory path differs from the created card: ' + [string]$row[0].name)
    }

    $snapshot = ConvertFrom-Json -InputObject ([string](Invoke-BridgeResult 'cardEditorSnapshot' (StringArgs $cardId)))
    Assert-True ([string]$snapshot.cardId -eq $cardId) 'The editor snapshot names another card'
    $editedText = 'edited body ' + $sample
    $editedContent = '<!doctype html><html><body><p>' + $editedText + '</p></body></html>'
    $save = [ordered]@{
        scope = [string]$snapshot.scope
        operationId = [Guid]::NewGuid().ToString()
        action = 'save'
        cardId = $cardId
        revision = [string]$snapshot.revision
        content = $editedContent
        purpose = 'regression'
        path = $path
    }
    $saved = ConvertFrom-Json -InputObject ([string](Invoke-BridgeResult 'submitCardWrite' (StringArgs (ConvertTo-Json -InputObject $save -Compress))))
    $editedDocument = [string](Invoke-BridgeResult 'readCard' (StringArgs $cardId))
    $scenario.card.savedStatus = [string]$saved.status
    $scenario.card.editedText = $editedText
    $scenario.card.editedDocumentSha256 = Get-StringSha $editedDocument
    $scenario.card.resolvedId = [string](Invoke-BridgeResult 'resolveCardLink' (StringArgs $path))

    Add-Step 'edit the card and keep the same identity and link' {
        Assert-True ($saved.status -eq 'saved') "Card edit returned $($saved.status)"
        Assert-True ($editedDocument.Contains($editedText)) 'Read card does not contain the edited text'
        Assert-True (-not $editedDocument.Contains($seededText)) 'Read card still contains the replaced text'
        Assert-True ($scenario.card.resolvedId -eq $cardId) 'The edited card link does not resolve to its identity'
        $listed = ConvertFrom-Json -InputObject ([string](Invoke-BridgeResult 'listCards' '[]'))
        $row = @($listed | Where-Object { $_.id -eq $cardId })
        Assert-True ($row.Count -eq 1) 'The edited card is missing from the directory'
        Assert-True ([string]$row[0].name -eq $path) 'The edited directory path changed'
        Assert-True (-not ($editedDocument.Contains('first body'))) 'The edited card kept its old text'
        $scenario.card.listed = $true
    }

    Add-Step 'reload by fetching the page and history again' {
        $after = ConvertFrom-Json -InputObject ([string](Invoke-BridgeResult 'loadHistory' '[]'))
        if ($null -eq $after) { $after = @() }
        $scenario.history.after = @($after)
        Assert-True ((History-Key $scenario.history.after) -eq (History-Key $historyBefore)) 'History changed after a card write'
        $index = Get-NormalizedSha (Get-Bytes '/')
        Assert-True ($index -eq $expectedAssets['index.html']) 'The reloaded page asset differs from the manifest'
        $scenario.reload.indexSha256 = $index
        $reloadedDocument = [string](Invoke-BridgeResult 'readCard' (StringArgs $cardId))
        Assert-True ($reloadedDocument -eq $editedDocument) 'Reloaded card body differs from the edited card'
        $reloadedList = ConvertFrom-Json -InputObject ([string](Invoke-BridgeResult 'listCards' '[]'))
        $reloadedRow = @($reloadedList | Where-Object { $_.id -eq $cardId })
        Assert-True ($reloadedRow.Count -eq 1 -and [string]$reloadedRow[0].name -eq $path) 'Reloaded card identity or path differs'
        $reload = ConvertFrom-Json -InputObject ([string](Invoke-BridgeResult 'loadHistory' '[]'))
        if ($null -eq $reload) { $reload = @() }
        $scenario.history.reload = @($reload)
        Assert-True ((History-Key $scenario.history.reload) -eq (History-Key $historyBefore)) 'Reloaded history differs from the first load'
        Assert-True ((@($scenario.history.reload | ForEach-Object { [string]$_.id })).Count -eq $scenario.history.ids.Count) 'Reloaded history has another message count'
        $scenario.reload.historySame = $true
    }

    $scenario.status = 'passed'
    $report.status = 'passed'
} catch {
    $scenario.status = 'failed'
    $report.status = 'failed'
    $report.error = $_.Exception.Message
    $report.errorStack = $_.ScriptStackTrace
    $exitCode = 1
} finally {
    if ($client) { $client.Dispose() }
    $scenario.shutdown = Stop-OwnedHost
    if ($scenario.shutdown.state -ne 'gone' -and $scenario.shutdown.state -ne 'not-started') {
        if ($report.status -eq 'passed') {
            $report.status = 'failed'
            $report.error = 'The packaged host did not stop: ' + $scenario.shutdown.state
            $exitCode = 1
        }
    }
    if ($null -ne $stdout) {
        foreach ($logFile in @($stdout, $stderr)) {
            if ($logFile) {
                $content = Read-Shared $logFile
                if ($content) {
                    $name = Split-Path -Leaf $logFile
                    [IO.File]::WriteAllText((Join-Path $Evidence ('installed-http-' + $name)),
                        $content, [Text.UTF8Encoding]::new($false))
                }
            }
        }
    }
    if ($scenario.shutdown.state -eq 'gone') {
        $scenario.scratchRemoved = Remove-Scratch
    }
    Write-Report
}

exit $exitCode
