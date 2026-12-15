[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Package,
    [Parameter(Mandatory)][string]$EvidenceDir,
    [string]$ExtractedPackage,
    [string]$JavaHome = $env:REDUCTION_WINDOWS_JAVA_HOME,
    [ValidateSet('Package','Interactive','All')][string]$Suite = 'All',
    [string]$Check
)
$ErrorActionPreference = 'Stop'
if (!$JavaHome) { $JavaHome = $env:JAVA_HOME }

# checks.json is the one list of checks, scripts and dispatch functions for both this runner
# and dev/release/windows_checks.py; order in the file is the run order.
function Get-WindowsCheckDefinitions {
    $file = Join-Path $PSScriptRoot 'checks.json'
    return (Get-Content -LiteralPath $file -Raw -Encoding UTF8 | ConvertFrom-Json)
}

function Get-WindowsCheckScripts([string]$SourceRoot) {
    $scripts = @{}
    foreach ($definition in (Get-WindowsCheckDefinitions)) {
        $files = [System.Collections.Generic.List[string]]::new()
        foreach ($entry in @($definition.scripts)) {
            $pattern = Join-Path $SourceRoot $entry
            $matches = @(Get-ChildItem -Path $pattern -File -ErrorAction SilentlyContinue)
            if ($matches.Count -eq 0) { $matches = @($pattern) }
            foreach ($match in $matches) {
                $path = if ($match -is [IO.FileInfo]) { $match.FullName } else { [string]$match }
                if (!$files.Contains($path)) { $files.Add($path) }
            }
        }
        $scripts[$definition.id] = $files.ToArray()
    }
    return $scripts
}

function Get-ScriptsSha256([string[]]$Files) {
    $sha = [Security.Cryptography.SHA256]::Create()
    $stream = [IO.MemoryStream]::new()
    try {
        $sorted = [string[]]$Files.Clone()
        $names = [string[]]@($sorted | ForEach-Object { [IO.Path]::GetFileName($_) })
        [Array]::Sort($names, $sorted, [StringComparer]::Ordinal)
        foreach ($file in $sorted) {
            $bytes = [IO.File]::ReadAllBytes($file)
            $stream.Write($bytes, 0, $bytes.Length)
        }
        return [BitConverter]::ToString($sha.ComputeHash($stream.ToArray())).Replace('-','').ToLowerInvariant()
    } finally {
        $stream.Dispose()
        $sha.Dispose()
    }
}

# A digest-parity test copies this file and checks.json somewhere PowerShell can dot-source,
# then calls the helpers above. Stop before touching a candidate in that case.
if ($MyInvocation.InvocationName -eq '.') { return }

$repo = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../../../..')).ProviderPath
$checkDefinitions = @(Get-WindowsCheckDefinitions)
$checkOrder = @($checkDefinitions | ForEach-Object { $_.id })
$checkFunctions = @{}
foreach ($definition in $checkDefinitions) {
    $checkFunctions[$definition.id] = $definition.function
}
if ($Check -and $checkOrder -notcontains $Check) {
    throw "Unknown Windows check id: $Check. Valid ids: $($checkOrder -join ', ')"
}
$checkScripts = Get-WindowsCheckScripts $repo
$Package = (Resolve-Path -LiteralPath $Package).Path
$evidence = [IO.Directory]::CreateDirectory($EvidenceDir).FullName
$archive = Join-Path $evidence ('candidate-' + [guid]::NewGuid().ToString('N'))
Add-Type -AssemblyName System.IO.Compression.FileSystem
. (Join-Path $PSScriptRoot 'package-input.ps1')
$checks = @()
$framework = Join-Path $env:WINDIR 'Microsoft.NET/Framework64/v4.0.30319'

function Write-CheckReceipt([string]$Id) {
    $digest = Get-ScriptsSha256 $checkScripts[$Id]
    $dir = Join-Path $evidence 'checks'
    [IO.Directory]::CreateDirectory($dir) | Out-Null
    $receipt = [ordered]@{schema=1;check=$Id;packageSha256=(Get-FileSha256 $Package);releaseId=$identity.releaseId;
        manifestSha256=$identity.manifestSha256;sourceVersion=$identity.sourceVersion;scriptsSha256=$digest;
        completedUtc=[DateTime]::UtcNow.ToString('o')}
    [IO.File]::WriteAllText((Join-Path $dir ($Id + '.json')), ($receipt | ConvertTo-Json -Depth 5))
}

function Invoke-CardCheck {
    & (Join-Path $PSScriptRoot 'card-export-matrix.ps1') -Bundle $bundle -EvidenceDir (Join-Path $evidence 'card-exports') -JavaHome $JavaHome
}

function Invoke-GestureCheck {
    & (Join-Path $PSScriptRoot 'pet-gestures.ps1') -SourceRoot $repo -EvidenceDir $evidence
}

function Invoke-CaptureCheck {
    & (Join-Path $PSScriptRoot 'pet-capture.ps1') -ShellDirectory (Join-Path $bundle 'shell')
}

function Invoke-InstallCheck {
    # Seconds, no installer: the recovery decisions before the real installation below.
    & (Join-Path $PSScriptRoot 'install-contracts.ps1') -RepositoryRoot $repo
}

function Invoke-ShellCheck {
    $shell = Join-Path $bundle 'shell'
    $python = Join-Path $bundle 'card-runtime/python/python.exe'
    # The package owns Git; the helper resolves it from the manifest, not from PATH.
    $gitManifestPath = Join-Path $shell 'git/manifest.json'
    if (!(Test-Path -LiteralPath $gitManifestPath -PathType Leaf)) {
        throw 'SHELL01 requires the packaged Git manifest under shell/git.'
    }
    $gitManifest = Get-Content -Raw -LiteralPath $gitManifestPath | ConvertFrom-Json
    $git = Join-Path $shell ('git/' + [string]$gitManifest.entry)
    if (!(Test-Path -LiteralPath $git -PathType Leaf)) {
        throw 'SHELL01 requires the Git entry named by the packaged manifest.'
    }
    & $python -I -B (Join-Path $PSScriptRoot 'native-workspace-command.py') --shell $shell --git $git
    if ($LASTEXITCODE) { throw 'Workspace restricted-token contract failed.' }
    & (Join-Path $PSScriptRoot 'pet-tray.ps1') -ShellDirectory $shell
}

function Invoke-HostCommandCheck {
    & (Join-Path $PSScriptRoot 'host-command-contract.ps1') -Bundle $bundle -JavaHome $JavaHome
}

function Invoke-ReplyCheck {
    $profile = [IO.Directory]::CreateDirectory((Join-Path ([IO.Path]::GetTempPath()) ('reply-' + [guid]::NewGuid().ToString('N').Substring(0,12)))).FullName
    $install = Join-Path $profile 'install'
    $homePath = [IO.Directory]::CreateDirectory((Join-Path $profile 'home')).FullName
    $free = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback,0)
    $free.Start(); $port = $free.LocalEndpoint.Port; $free.Stop()
    $launcher = Join-Path $install 'start-windows.ps1'
    try {
        & (Join-Path $archive 'install-package.ps1') -InstallDir $install -DataHome $homePath -BackendPort $port -BackendOnly -DesktopShortcut Disabled -Startup Disabled -GlobalKeys Disabled
        & (Join-Path $PSScriptRoot 'pet-reply-probe.ps1') -ShellDirectory $install -Service ('http://127.0.0.1:' + $port) -Profile $profile -EvidenceDir $evidence
            $node = Join-Path $bundle 'card-runtime/node/node.exe'
        if (!(Test-Path -LiteralPath $node -PathType Leaf)) { throw 'REPLY01 requires the packaged Node runtime.' }
        & $node (Join-Path $PSScriptRoot 'pet-speech.mjs') (Join-Path $profile 'reply.out.log')
        if ($LASTEXITCODE) { throw 'Windows speech transition trace failed.' }
        & $node (Join-Path $PSScriptRoot 'pet-reply-display.mjs') (Join-Path $profile 'reply.out.log')
        if ($LASTEXITCODE) { throw 'Windows reply display transition trace failed.' }
    } catch {
        $failure = $_
        throw
    } finally {
        try { if (Test-Path -LiteralPath $launcher) { & $launcher -InstallDir $install -Stop } }
        catch { Write-Warning "Reply launcher cleanup failed: $($_.Exception.Message)" }
        Write-PendingRecovery $install $failure
    }
}

function Invoke-SingleCheck([string]$Id) {
    if (!$checkFunctions.ContainsKey($Id)) { throw "Unknown Windows check: $Id" }
    $name = [string]$checkFunctions[$Id]
    $command = Get-Command -Name $name -CommandType Function -ErrorAction SilentlyContinue
    if (!$command) { throw "Unknown Windows check function: $name" }
    & $command
}

$checkLock = $null
$checkHeld = $false
try {
    if ($Check) {
        $definition = @($checkDefinitions | Where-Object id -eq $Check)[0]
        $exclusive = !$definition.PSObject.Properties['exclusive'] -or [bool]$definition.exclusive
        if ($exclusive) {
            # Checks that touch the user's desktop, Explorer, hotkeys or shared
            # AppContainer state take the one acceptance mutex themselves.
            $owner = [Security.Principal.WindowsIdentity]::GetCurrent().User.Value
            $checkLock = [Threading.Mutex]::new($false, "Local\ReductionWindowsAcceptance-$owner")
            try { $checkHeld = $checkLock.WaitOne([TimeSpan]::FromMinutes(60)) } catch [Threading.AbandonedMutexException] { $checkHeld = $true }
            if (!$checkHeld) { throw 'Timed out waiting for the Windows release verifier.' }
        }
        $checkTemp = Join-Path $evidence 'tmp'
        [IO.Directory]::CreateDirectory($checkTemp) | Out-Null
        $env:TEMP = $checkTemp
        $env:TMP = $checkTemp
    }
    $archive = Open-ContractPackage $Package $archive $ExtractedPackage
    $bundle = Join-Path $archive 'bundle'
    . (Join-Path $bundle 'windows-release.ps1')
    $identity = Read-ReleaseManifest $bundle -VerifyFiles
    if ($Check) {
        Invoke-SingleCheck $Check
        Write-CheckReceipt $Check
        Write-Output ('PASS ' + $Check + ' candidate ' + (Get-FileSha256 $Package))
    } else {
        if ($Suite -in @('Package','All')) {
            $packageChecks = @($checkDefinitions | Where-Object suite -eq 'Package')
            foreach ($definition in $packageChecks) { Invoke-SingleCheck $definition.id }
            if ($Suite -eq 'Package' -and !$ExtractedPackage) {
                $resolvedArchive = (Resolve-Path -LiteralPath $archive).Path
                if ([IO.Path]::GetDirectoryName($resolvedArchive) -ne $evidence -or
                    [IO.Path]::GetFileName($resolvedArchive) -cnotmatch '^candidate-[a-f0-9]{32}$') {
                    throw 'Unexpected Windows contract package extraction directory.'
                }
                Remove-Item -LiteralPath $resolvedArchive -Recurse -Force
            }
            $checks += @($packageChecks | ForEach-Object { $_.id })
        }
        if ($Suite -in @('Interactive','All')) {
            $session = (Get-Process -Id $PID).SessionId
            if (!(Get-Process -Name explorer -ErrorAction SilentlyContinue | Where-Object SessionId -eq $session)) { throw 'Interactive Windows contracts require Explorer in this isolated session.' }
            $interactiveChecks = @($checkDefinitions | Where-Object suite -eq 'Interactive')
            foreach ($definition in $interactiveChecks) { Invoke-SingleCheck $definition.id }
            $checks += @($interactiveChecks | ForEach-Object { $_.id })
        }
        $receipt = [ordered]@{schema=1;suite=$Suite;packageSha256=(Get-FileSha256 $Package);releaseId=$identity.releaseId;
            manifestSha256=$identity.manifestSha256;sourceVersion=$identity.sourceVersion;checks=$checks;completedUtc=[DateTime]::UtcNow.ToString('o')}
        [IO.File]::WriteAllText((Join-Path $evidence ($Suite.ToLowerInvariant() + '.json')), ($receipt | ConvertTo-Json -Depth 5))
        Write-Output ('PASS ' + $Suite + ' candidate ' + $receipt.packageSha256)
    }
} finally {
    if ($checkHeld) { $checkLock.ReleaseMutex() }
    if ($checkLock) { $checkLock.Dispose() }
}
