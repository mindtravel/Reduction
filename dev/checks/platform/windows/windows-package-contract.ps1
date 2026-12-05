[CmdletBinding()]
param([Parameter(Mandatory)][string]$Package, [string]$InstallerSource, [string]$FixtureDirectory, [string]$ExtractedPackage)

$ErrorActionPreference = 'Stop'
$Package = (Resolve-Path -LiteralPath $Package).Path
if (!$FixtureDirectory) {
    $FixtureDirectory = Join-Path $env:TEMP ('rd-pkg-' + [Guid]::NewGuid().ToString('N').Substring(0,12))
}
if (Test-Path -LiteralPath $FixtureDirectory) { throw 'The Windows package fixture directory already exists.' }
$root = [IO.Directory]::CreateDirectory($FixtureDirectory).FullName
if ((Get-Item -LiteralPath $root).Attributes -band [IO.FileAttributes]::ReparsePoint -or
    @(Get-ChildItem -LiteralPath $root -Force).Count) { throw 'The Windows package fixture directory must be empty.' }
Write-Output "Package contract fixture: $root"
$archive = Join-Path $root 'archive'
$install = Join-Path $root 'install'
$profile = [IO.Directory]::CreateDirectory((Join-Path $root 'profile')).FullName
$occupied = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, 0)
$available = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, 0)
$savedLocal = $env:LOCALAPPDATA
$launcher = Join-Path $install 'start-windows.ps1'
. (Join-Path $PSScriptRoot 'package-input.ps1')
try {
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    if ($ExtractedPackage -and $InstallerSource) { throw 'Cannot modify a shared package with an installer override.' }
    $archive = Open-ContractPackage $Package $archive $ExtractedPackage
    $bundle = Join-Path $archive 'bundle'
    . (Join-Path $bundle 'windows-release.ps1')
    $identity = Read-ReleaseManifest $bundle -VerifyFiles
    $firstInstall = @{InstallDir=$install; DataHome=$profile}
    if ($identity.channel -in @('internal','beta')) {
        $env:LOCALAPPDATA = $root
        $install = Join-Path $root ('Reduction-' + $identity.channel)
        $firstInstall = @{}
    }
    $launcher = Join-Path $install 'start-windows.ps1'
    $installer = Join-Path $archive 'install-package.ps1'
    if ($InstallerSource) {
        # The installer is outside the sealed bundle. Exercise the worktree installer with authentic runtime bytes.
        Copy-Item -LiteralPath $InstallerSource -Destination $installer -Force
    }
    $occupied.Start()
    $available.Start()
    $firstPort = $available.LocalEndpoint.Port
    $available.Stop()
    & $installer @firstInstall -BackendPort $firstPort -BackendOnly -DesktopShortcut Disabled -Startup Disabled -GlobalKeys Disabled
    if ($identity.channel -in @('internal','beta')) {
        $runtime = Read-InstallationReceipt $install
        if ($runtime.DataHome -ne "$install-profile" -or $runtime.DataDir -ne [IO.Path]::GetFullPath((Join-Path "$install-profile" '.local/share/reduction')) -or
            [IO.Directory]::Exists((Join-Path $root 'Reduction'))) { throw 'The channel installer shared the stable installation or library.' }
        # Explicit retry options must continue using the same fixture profile.
        $profile = $runtime.DataHome
    }
    $url = "http://127.0.0.1:$firstPort/runtime-identity.json"
    Assert-ReleaseIdentity $identity (Invoke-RestMethod -Uri $url -TimeoutSec 5)

    if (!(Get-Command Restore-CardRuntime -ErrorAction SilentlyContinue)) {
        throw 'The current release is missing the Restore-CardRuntime capability.'
    }
    $installedRuntime = Read-InstallationReceipt $install
    $nodeExecutable = Join-Path (Split-Path -Parent $installedRuntime.Library) 'card-runtime/node/node.exe'
    $nodeHash = Get-FileSha256 $nodeExecutable
    [IO.File]::Delete($nodeExecutable)
    & $launcher -InstallDir $install -BackendOnly
    if ((Get-FileSha256 $nodeExecutable) -cne $nodeHash) { throw 'Startup did not rebuild the sealed CARD runtime.' }
    Assert-ReleaseIdentity $identity (Invoke-RestMethod -Uri $url -TimeoutSec 5)
    Write-Output 'PASS installed launcher rebuilt a missing CARD executable'

    $origin = "http://127.0.0.1:$firstPort"
    $opaque = @{ Origin = 'null' }
    $wasm = "$origin/gaze-webgazer/vendor/mediapipe/face_mesh/face_mesh_solution_wasm_bin.wasm"
    $asset = Invoke-WebRequest -UseBasicParsing -Uri $wasm -Headers $opaque -TimeoutSec 5
    if ($asset.StatusCode -ne 200 -or $asset.Headers['Access-Control-Allow-Origin'] -ne '*') {
        throw 'The sandboxed WebGazer frame could not load the bundled model.'
    }
    $denied = $false
    try { Invoke-WebRequest -UseBasicParsing -Uri "$origin/desktop.js" -Headers $opaque -TimeoutSec 5 | Out-Null }
    catch { $denied = [int]$_.Exception.Response.StatusCode -eq 403 }
    if (!$denied) { throw 'The opaque frame can read beyond the WebGazer vendor assets.' }
    Write-Output 'PASS packaged WebGazer resource isolation'

    # The first installation has already compiled and launched. Give the existing
    # launcher a harmless local marker so a failed switch must restore real bytes.
    $shortcut = Join-Path $install 'Reduction.vbs'
    Add-Content -LiteralPath $shortcut -Value "' Keep this marker across failed activation"
    $before = @{}
    foreach ($name in $WindowsActivationFiles) {
        $path = Join-Path $install $name
        $before[$name] = if (Test-Path -LiteralPath $path -PathType Leaf) { Get-FileSha256 $path }
    }
    $errorSeen = $false
    try {
        & $installer -InstallDir $install -DataHome $profile -BackendPort $occupied.LocalEndpoint.Port -BackendOnly -DesktopShortcut Disabled -Startup Disabled -GlobalKeys Disabled
    } catch {
        if ("$_" -notlike '*different backend*') { throw }
        $errorSeen = $true
    }
    if (!$errorSeen) { throw 'A port owned by another process accepted the attempt.' }
    foreach ($name in $WindowsActivationFiles) {
        $path = Join-Path $install $name
        $digest = if (Test-Path -LiteralPath $path -PathType Leaf) { Get-FileSha256 $path }
        if ($before[$name] -cne $digest) { throw "Rollback failed to restore $name." }
    }
    Assert-ReleaseIdentity $identity (Invoke-RestMethod -Uri $url -TimeoutSec 5)
    Write-Output 'PASS packaged Windows runtime identity and rollback after launch failure'

    if (!(Get-Command $installer).Parameters.ContainsKey('Recover')) {
        throw 'The current release is missing the Recover parameter.'
    }
    $available.Start()
    $candidatePort = $available.LocalEndpoint.Port
    $available.Stop()
    $candidateUrl = "http://127.0.0.1:$candidatePort/runtime-identity.json"
    $pending = Join-Path $install '.activation-recovery'
    $configFile = Join-Path $install 'installation.json'
    & {
        # The candidate really starts and serves its identity. The process inventory is unavailable
        # at commit and rollback, so the installer cannot confirm its stop.
        function Get-CimInstance {
            [CmdletBinding()]
            param([Parameter(Position=0)][string]$ClassName,[string]$Filter)
            if ($Filter -eq "Name='java.exe'" -and (Test-Path -LiteralPath (Join-Path $pending 'transaction.json')) -and
                (Get-Content -LiteralPath (Join-Path $pending 'transaction.json') -Raw | ConvertFrom-Json).phase -eq 'Verifying') {
                throw 'Fixture: backend process inventory unavailable'
            }
            CimCmdlets\Get-CimInstance @PSBoundParameters
        }
        $blocked = $false
        try { & $installer -InstallDir $install -DataHome $profile -BackendPort $candidatePort -BackendOnly -DesktopShortcut Disabled -Startup Disabled -GlobalKeys Disabled }
        catch { if ("$_" -notlike '*Recovery remains pending*') { throw }; $blocked = $true }
        if (!$blocked -or !(Test-Path -LiteralPath (Join-Path $pending 'transaction.json'))) { throw 'Missing pending activation.' }
        Assert-ReleaseIdentity $identity (Invoke-RestMethod -Uri $candidateUrl -TimeoutSec 5)
        $activeDigest = Get-FileSha256 $configFile
        if ($activeDigest -ne $before['installation.json'] -or (Get-FileSha256 (Join-Path $pending 'installation.json')) -ne $before['installation.json']) {
            throw 'An unconfirmed stop committed the candidate receipt or changed its rollback copy.'
        }
        $again = $false
        try { & $installer -InstallDir $install -Recover }
        catch { if ("$_" -notlike '*inventory unavailable*') { throw }; $again = $true }
        if (!$again -or (Get-FileSha256 $configFile) -ne $activeDigest) { throw 'An unconfirmed retry modified the activation.' }
    }
    $candidate = (Get-NetTCPConnection -State Listen -LocalPort $candidatePort).OwningProcess | Select-Object -First 1
    $handle = Get-Process -Id $candidate
    $null = $handle.Handle
    try {
        $gate = if ($InstallerSource) { Join-Path (Split-Path -Parent (Resolve-Path -LiteralPath $InstallerSource).Path) 'start-windows.ps1' } else { $launcher }
        $blocked = $false
        try { & $gate -InstallDir $install -BackendOnly }
        catch { if ("$_" -notlike '*pending recovery*') { throw }; $blocked = $true }
        if (!$blocked) { throw 'A normal launcher entered the pending activation.' }
        & $installer -InstallDir $install -Recover
        if (!$handle.HasExited -or (Test-Path -LiteralPath $pending)) { throw 'Recovery did not stop the candidate and retire its journal.' }
    } finally { $handle.Dispose() }
    foreach ($name in $WindowsActivationFiles) {
        $path = Join-Path $install $name
        $digest = if (Test-Path -LiteralPath $path -PathType Leaf) { Get-FileSha256 $path }
        if ($before[$name] -cne $digest) { throw "Recovery failed to restore $name." }
    }
    Assert-ReleaseIdentity $identity (Invoke-RestMethod -Uri $url -TimeoutSec 5)
    & $installer -InstallDir $install -Recover
    Write-Output 'PASS live candidate and journal retained while stop was unconfirmed; verified exit, byte restoration and previous backend restart on retry'

    & $launcher -InstallDir $install -Stop
    $foreignOld = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback,$firstPort)
    try {
        $foreignOld.Start()
        $errorSeen = $false
        try { & $installer -InstallDir $install -DataHome $profile -BackendPort $occupied.LocalEndpoint.Port -BackendOnly -DesktopShortcut Disabled -Startup Disabled -GlobalKeys Disabled }
        catch {
            if ("$_" -notlike '*different backend*' -or "$_" -like '*Recovery remains pending*') { throw }
            $errorSeen = $true
        }
        if (!$errorSeen -or (Test-Path -LiteralPath $pending) -or
            (Get-NetTCPConnection -State Listen -LocalPort $firstPort).OwningProcess -notcontains $PID) {
            throw 'The previous backend was stopped before this switch; its port now belongs to the fixture.'
        }
    } finally {
        try { $foreignOld.Stop() }
        catch { Write-Warning "Package contract foreign listener cleanup failed: $($_.Exception.Message)" }
    }
    Write-Output 'PASS stopped original remains stopped and its unrelated port owner survives rollback'
} catch {
    $failure = $_
    throw
} finally {
    $env:LOCALAPPDATA = $savedLocal
    foreach ($listener in @($available, $occupied)) {
        try { $listener.Stop() }
        catch { Write-Warning "Package contract listener cleanup failed: $($_.Exception.Message)" }
    }
    if ((Test-Path -LiteralPath (Join-Path $install '.activation-recovery')) -and (Test-Path -LiteralPath $installer)) {
        try { & $installer -InstallDir $install -Recover }
        catch { Write-Warning "Package contract recovery cleanup failed: $($_.Exception.Message)" }
    }
    try { if (Test-Path -LiteralPath $launcher) { & $launcher -InstallDir $install -Stop } }
    catch { Write-Warning "Package contract launcher cleanup failed: $($_.Exception.Message)" }
    Write-PendingRecovery $install $failure
}
