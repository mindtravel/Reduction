[CmdletBinding()]
param(
    [string]$InstallDir = "$env:LOCALAPPDATA\Reduction",
    [string]$DataHome = $env:USERPROFILE,
    [string]$ConfigDir,
    [string]$DataDir,
    [string]$PetDataDir,
    [string]$CodexHome,
    [string]$CodexExe,
    [string]$Git,
    [string]$Browser,
    [string]$ProjectRoot,
    [string]$WslProjectRoot,
    [string]$ModelCatalog,
    [ValidateSet('Enabled','Disabled')][string]$DesktopShortcut,
    [ValidateSet('Enabled','Disabled')][string]$Startup,
    [ValidateSet('Enabled','Disabled')][string]$GlobalKeys,
    [string]$DesktopDirectory,
    [string]$StartupDirectory,
    [ValidateRange(1,65535)][int]$BackendPort,
    [switch]$BackendOnly,
    [switch]$Recover
)
$ErrorActionPreference = 'Stop'
Import-Module Microsoft.PowerShell.Utility -ErrorAction Stop
$payload = Join-Path $PSScriptRoot 'bundle'
. (Join-Path $payload 'windows-release.ps1')
. (Join-Path $payload 'windows-installation.ps1')
$channel = (Read-ReleaseManifest $payload).channel
if (!$PSBoundParameters.ContainsKey('InstallDir') -and $channel -ne 'stable') {
    $InstallDir = Join-Path $env:LOCALAPPDATA "Reduction-$channel"
}
$InstallDir = [IO.Path]::GetFullPath($InstallDir)

function Get-ActivationPets([string]$Path) {
    foreach ($row in @(Get-CimInstance Win32_Process -Filter "Name='ReductionPet.exe'" -ErrorAction Stop)) {
        if ($row.ExecutablePath -and $row.ExecutablePath -ne $Path) { continue }
        if (!$row.ExecutablePath -or !$row.CreationDate) { throw "Cannot verify a desktop pet (PID $($row.ProcessId))." }
        $row
    }
}

$recovery = Join-Path $InstallDir '.activation-recovery'
$launcher = Join-Path $InstallDir 'start-windows.ps1'
$petPath = Join-Path $InstallDir 'ReductionPet.exe'

function Stop-InstalledPet([string]$Path) {
    Stop-VerifiedProcesses { Get-ActivationPets $Path } 'Desktop pet'
}

function Invoke-PublicRelay([string]$Operation, [string]$Folder, $Runtime, [bool]$BackendReady = $false, [string]$RestoreRuntimePath) {
    $state = Join-Path $Folder 'public-relay-state.json'
    if ($Operation -ne 'capture' -and !(Test-Path -LiteralPath $state -PathType Leaf -ErrorAction Stop)) {
        if ($Runtime.RelayCaptured) { throw 'The required public relay recovery receipt is missing.' }
        return
    }
    $hook = Join-Path (Split-Path -Parent $Runtime.Library) 'public-sync/activation.ps1'
    $runtimePath = if ($Operation -eq 'activate') { Join-Path $Folder 'next/installation.json' } elseif ($Operation -eq 'restore' -and $RestoreRuntimePath) { $RestoreRuntimePath } else { Join-Path $InstallDir 'installation.json' }
    & $hook -Operation $Operation -InstallDir $InstallDir -Folder $Folder -BackendPort $Runtime.BackendPort -BackendReady:$BackendReady -RuntimePath $runtimePath
}

function Invoke-LibraryRecovery([string]$Operation, [string]$Folder, $Runtime) {
    $receipt = Join-Path $Folder 'personal-library.json'
    if ($Operation -ne 'prepare' -and ![IO.File]::Exists($receipt)) { return }
    $database = Join-Path $Runtime.DataDir 'personal.sqlite3'
    if ($Operation -eq 'prepare' -and !(Test-Path -LiteralPath $database -ErrorAction Stop)) { return }
    $bundle = Split-Path -Parent $Runtime.Library
    $identity = Read-ReleaseManifest $bundle
    Assert-ReleaseIdentity $Runtime.identity $identity
    if ((Get-FileSha256 (Join-Path $Runtime.Library 'desktop.jar')) -cne $identity.desktopJarSha256) {
        throw 'The personal recovery helper differs from its recorded package.'
    }
    $helper = 'com.mindtravel.reduction.desktop.WindowsLibraryRecovery'
    if ($identity.desktopHostJarSha256) {
        if ((Get-FileSha256 (Join-Path $Runtime.Library 'desktop-host.jar')) -cne $identity.desktopHostJarSha256) {
            throw 'The recovery implementation differs from its recorded application package.'
        }
        $helper = 'com.mindtravel.reduction.app.desktophost.host.LibraryRecovery'
    }
    & $Runtime.Java -cp "$($Runtime.Library)\*" $helper $Operation $database $Folder $Runtime.Session
    if ($LASTEXITCODE -ne 0) { throw "Personal library $Operation failed; existing recovery data was retained." }
}

function Clear-ActivationSnapshot([string]$Folder) {
    # Publish completion by rename. An interruption during garbage collection cannot expose a partial journal.
    $retired = Join-Path $InstallDir ('.activation-finished-' + [guid]::NewGuid().ToString('N'))
    Move-TransactionalPath $Folder { [IO.Directory]::Move($Folder,$retired) }
    try {
        if ([IO.File]::Exists((Join-Path $retired 'personal-library.json'))) {
            $record = Get-Content -LiteralPath (Join-Path $retired 'transaction.json') -Raw -Encoding UTF8 | ConvertFrom-Json
            Invoke-LibraryRecovery 'finish' $retired $record.candidate
        }
        $resolved = (Resolve-Path -LiteralPath $retired).Path
        if ([IO.Path]::GetDirectoryName($resolved) -ne $InstallDir -or [IO.Path]::GetFileName($resolved) -cnotmatch '^\.activation-finished-[a-f0-9]{32}$') { throw 'Invalid retired activation directory.' }
        Remove-Item -LiteralPath $resolved -Recurse -Force
    } catch { Write-Warning "The completed activation snapshot was retained at $retired" }
}

function Invoke-SettingsConversion([string]$Operation, [string]$Folder, $Candidate) {
    $configDir = $Candidate.Runtime.ConfigDir
    if ($Operation -eq 'convert' -and ![IO.File]::Exists((Join-Path $configDir 'settings.json'))) { return }
    if ($Operation -eq 'rollback' -and ![IO.File]::Exists((Join-Path $Folder 'settings-conversion.json'))) { return }
    $identity = Read-ReleaseManifest (Split-Path -Parent $Candidate.Library)
    Assert-ReleaseIdentity $Candidate.Identity $identity
    $migration = if ($identity.desktopHostJarSha256) { 'com.mindtravel.reduction.app.desktophost.host.DesktopSettingsMigration' } else { 'com.mindtravel.reduction.desktop.DesktopSettingsMigration' }
    & $Candidate.Java -cp "$($Candidate.Library)\*" $migration $Operation $configDir $Candidate.DataDir $Folder
    if ($LASTEXITCODE -ne 0) { throw "Device settings $Operation failed. See the activation recovery receipt." }
}

function Write-ActivationRecord([string]$Folder, $Record) {
    $path = Join-Path $Folder 'transaction.json'
    $next = Join-Path $Folder 'transaction.next'
    [IO.File]::WriteAllText($next,($Record | ConvertTo-Json -Depth 6),[Text.Encoding]::UTF8)
    if ([IO.File]::Exists($path)) {
        Move-TransactionalPath $path { [IO.File]::Replace($next,$path,"$path.previous") }
        [IO.File]::Delete("$path.previous")
    }
    else { Move-TransactionalPath $path { [IO.File]::Move($next,$path) } }
}

function Save-ActivationSnapshot($Candidate, $Plan, [int[]]$PreviousPids, [bool]$PetRunning, [string]$LegacyReceiptHash) {
    $stage = Join-Path $InstallDir ('.activation-prepare-' + [guid]::NewGuid().ToString('N'))
    [IO.Directory]::CreateDirectory($stage) | Out-Null
    $files = @{}
    try {
        foreach ($name in $WindowsActivationFiles) {
            $source = Join-Path $InstallDir $name
            try { $entry = Get-Item -LiteralPath $source -Force -ErrorAction Stop }
            catch [System.Management.Automation.ItemNotFoundException] { $entry = $null }
            if ($entry) {
                if ($entry.PSIsContainer -or ($entry.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
                    throw "Unsupported activation file: $source"
                }
                $saved = Join-Path $stage $name
                [IO.File]::Copy($source,$saved)
                $files[$name] = Get-FileSha256 $saved
            } else { $files[$name] = $null }
        }
        Invoke-PublicRelay 'capture' $stage $Candidate
        $Candidate.RelayCaptured = Test-Path -LiteralPath (Join-Path $stage 'public-relay-state.json') -PathType Leaf -ErrorAction Stop
        $nextDir = [IO.Directory]::CreateDirectory((Join-Path $stage 'next')).FullName
        Set-InstalledProgram $nextDir (Split-Path -Parent $Candidate.Library)
        Write-AtomicFile (Join-Path $nextDir 'installation.json') ([Text.Encoding]::UTF8.GetBytes(($Plan.Runtime | ConvertTo-Json -Depth 8)))
        $after = @{}
        foreach ($name in $WindowsActivationFiles) { $after[$name] = Get-FileSha256 (Join-Path $nextDir $name) }
        Save-ShortcutPlan $Plan $stage $InstallDir
        $journal = @{ format=2; installDir=$InstallDir; candidate=$Candidate; files=$files; after=$after; shortcuts=$Plan.Shortcuts;
            previousPids=@($PreviousPids); backendRunning=($PreviousPids.Count -gt 0); petRunning=$PetRunning }
        if ($LegacyReceiptHash) {
            if ((Get-FileSha256 (Join-Path $InstallDir 'windows-runtime.json')) -cne $LegacyReceiptHash) { throw 'Legacy installation receipt changed before activation.' }
            $journal.legacyReceiptHash = $LegacyReceiptHash
        }
        Write-ActivationRecord $stage $journal
        Move-TransactionalPath $stage { [IO.Directory]::Move($stage,$recovery) }
    } finally {
        if ([IO.Directory]::Exists($stage)) { Clear-ActivationSnapshot $stage }
    }
}

function Invoke-ActivationLauncher($Runtime, [bool]$OnlyBackend, [bool]$ShowPanel) {
    . $launcher -InstallDir $InstallDir
    Start-InstalledReduction $InstallDir $Runtime $ShowPanel $OnlyBackend $false $false
}

function Restore-Activation {
    $journal = Get-Content -LiteralPath (Join-Path $recovery 'transaction.json') -Raw -Encoding UTF8 | ConvertFrom-Json
    if ($journal.format -eq 1) { throw 'The earlier installation has an unfinished activation. Recover it with the original package before upgrading.' }
    if ($journal.format -ne 2 -or $journal.installDir.TrimEnd('\') -ne $InstallDir.TrimEnd('\') -or
        !$journal.candidate.Java -or !$journal.candidate.Library -or !$journal.candidate.DataHome -or
        $journal.backendRunning -isnot [bool] -or $journal.petRunning -isnot [bool] -or
        @(Compare-Object @($WindowsActivationFiles) @($journal.files.PSObject.Properties.Name)).Count) {
        throw 'Invalid activation recovery transaction.'
    }
    $bundle = [IO.Path]::GetDirectoryName([IO.Path]::GetFullPath($journal.candidate.Library))
    if ([IO.Path]::GetDirectoryName($bundle) -ne (Join-Path $InstallDir 'bundles') -or
        [IO.Path]::GetFileName($bundle) -cnotmatch '^\d+\.\d+\.\d+-[a-f0-9]{32}$' -or
        $journal.candidate.Library -ne (Join-Path $bundle 'lib') -or
        [IO.Path]::GetFullPath($journal.candidate.Java) -ne (Join-Path $bundle 'java\bin\java.exe')) {
        throw 'The pending candidate is outside its recorded installation.'
    }
    Assert-ReleaseIdentity $journal.candidate.identity (Read-ReleaseManifest $bundle -VerifyFiles)
    foreach ($name in $WindowsActivationFiles) {
        $entry = $journal.files.PSObject.Properties[$name]
        if (!$entry -or ($null -ne $entry.Value -and (Get-FileSha256 (Join-Path $recovery $name)) -cne $entry.Value)) {
            throw "Activation recovery snapshot differs at $name."
        }
    }
    $receiptPath = Join-Path $InstallDir 'installation.json'
    if ([IO.File]::Exists($receiptPath) -and (Get-FileSha256 $receiptPath) -ceq $journal.after.'installation.json') {
        Clear-ActivationSnapshot $recovery
        return
    }
    foreach ($name in $WindowsActivationFiles) {
        $target = Join-Path $InstallDir $name
        $actual = if ([IO.File]::Exists($target)) { Get-FileSha256 $target }
        if ($actual -cne $journal.files.$name -and $actual -cne $journal.after.$name) { throw "Installed file changed during activation: $name" }
    }
    $legacyPath = $null
    $previous = if ($journal.files.'installation.json') {
        Get-Content -LiteralPath (Join-Path $recovery 'installation.json') -Raw -Encoding UTF8 | ConvertFrom-Json
    } elseif ($journal.legacyReceiptHash) {
        $legacyPath = Join-Path $InstallDir 'windows-runtime.json'
        if ((Get-FileSha256 $legacyPath) -cne $journal.legacyReceiptHash) { throw 'Legacy installation receipt changed during activation.' }
        Read-LegacyInstallation $InstallDir
    }
    if ($previous) { $previous | Add-Member -NotePropertyName KnownPids -NotePropertyValue @($journal.previousPids) -Force }
    Invoke-PublicRelay 'pause' $recovery $journal.candidate
    Stop-InstalledPet $petPath
    Stop-ActivationBackend $journal.candidate
    Stop-ActivationBackend $previous
    if ($journal.libraryCheckpoint -and $journal.libraryCheckpoint -ne (Get-FileSha256 (Join-Path $recovery 'personal-library.json'))) {
        throw 'The required personal library recovery receipt changed.'
    }
    if ($journal.settingsCheckpoint -and $journal.settingsCheckpoint -cne (Get-FileSha256 (Join-Path $recovery 'settings-conversion.json'))) {
        throw 'The required settings conversion receipt changed.'
    }
    Invoke-LibraryRecovery 'restore' $recovery $journal.candidate
    Invoke-SettingsConversion 'rollback' $recovery $journal.candidate
    foreach ($name in $WindowsActivationFiles) {
        $target = Join-Path $InstallDir $name
        if ($null -eq $journal.files.PSObject.Properties[$name].Value) {
            [IO.File]::Delete($target)
            continue
        }
        $stage = "$target-$([guid]::NewGuid().ToString('N')).tmp"
        try {
            [IO.File]::Copy((Join-Path $recovery $name),$stage)
            if ([IO.File]::Exists($target)) { Move-TransactionalPath $target { [IO.File]::Replace($stage,$target,"$stage.previous") } }
            else { Move-TransactionalPath $target { [IO.File]::Move($stage,$target) } }
        } finally { [IO.File]::Delete($stage); [IO.File]::Delete("$stage.previous") }
    }
    Set-ShortcutPlan $journal.shortcuts $recovery $true
    $restart = [bool]($previous -and ($journal.backendRunning -or $journal.petRunning))
    if ($restart) {
        if ($journal.legacyReceiptHash) {
            & $launcher -InstallDir $InstallDir -BackendOnly:(!$journal.petRunning) -ActivationOwner
        } else {
            Invoke-ActivationLauncher $previous (!$journal.petRunning) $false
        }
        if (@(Get-ActivationBackends $previous).Count -ne 1) { throw 'The restored backend was not confirmed.' }
    }
    Invoke-PublicRelay 'restore' $recovery $journal.candidate $restart $legacyPath
    Clear-ActivationSnapshot $recovery
}

function Install-ReductionPackage {
    param($InstallOptions)

    if ([IO.Directory]::Exists($recovery)) { Restore-Activation }
    if ($Recover) { return }
    $from = Read-ReleaseManifest $payload
    $bundles = [IO.Directory]::CreateDirectory((Join-Path $InstallDir 'bundles')).FullName
    $installed = Join-Path $bundles $from.releaseId
    if (!(Test-Path -LiteralPath $installed)) {
        $stage = Join-Path $bundles ('.incoming-' + [Guid]::NewGuid().ToString('N'))
        try {
            Copy-Item -LiteralPath $payload -Destination $stage -Recurse
            Assert-ReleaseIdentity $from (Read-ReleaseManifest $stage -VerifyFiles)
            Move-TransactionalPath $stage { [IO.Directory]::Move($stage, $installed) }
        } finally {
            if (Test-Path -LiteralPath $stage) {
                $resolved = (Resolve-Path -LiteralPath $stage).Path
                if ([IO.Path]::GetDirectoryName($resolved) -eq $bundles -and
                    [IO.Path]::GetFileName($resolved) -match '^\.incoming-[a-f0-9]{32}$') {
                    Remove-Item -LiteralPath $resolved -Recurse -Force
                }
            }
        }
    } else {
        Assert-ReleaseIdentity $from (Read-ReleaseManifest $installed)
        Restore-CardRuntime $InstallDir $installed $from $payload
        Assert-ReleaseIdentity $from (Read-ReleaseManifest $installed -VerifyFiles)
    }
    Save-CardRuntimeCache $InstallDir $installed $from

    $config = Join-Path $InstallDir 'installation.json'
    $legacyPath = Join-Path $InstallDir 'windows-runtime.json'
    $legacyHash = $null
    $previous = if (Test-Path -LiteralPath $config) {
        Read-InstallationReceipt $InstallDir
    } elseif (Test-Path -LiteralPath $legacyPath) {
        $legacyHash = Get-FileSha256 $legacyPath
        Read-LegacyInstallation $InstallDir -CheckLauncher
    }
    $plan = New-InstallationPlan $InstallDir $installed $previous $InstallOptions
    $runtime = $plan.Runtime
    $petWasRunning = @(Get-ActivationPets $petPath).Count -gt 0
    $previousPids = @(Get-ActivationBackends $previous | Select-Object -ExpandProperty ProcessId)
    if ($previous) { $previous | Add-Member -NotePropertyName KnownPids -NotePropertyValue $previousPids -Force }
    $candidate = @{ Java=$runtime.Java; Library=$runtime.Library; DataHome=$runtime.DataHome; DataDir=$runtime.DataDir;
        BackendPort=$runtime.BackendPort; LauncherPid=$PID; Session=$runtime.TransactionId; Runtime=$runtime;
        identity=$from }
    Save-ActivationSnapshot $candidate $plan $previousPids $petWasRunning $legacyHash
    try {
        Invoke-PublicRelay 'pause' $recovery $candidate
        Stop-InstalledPet $petPath
        Stop-ActivationBackend $previous
        if (@(Get-ActivationBackends $candidate).Count) { throw 'Candidate still running before the personal checkpoint.' }
        Invoke-LibraryRecovery 'prepare' $recovery $candidate
        $receipt = Join-Path $recovery 'personal-library.json'
        if (Test-Path -LiteralPath $receipt -PathType Leaf -ErrorAction Stop) {
            $record = Get-Content -Raw -Encoding UTF8 -LiteralPath (Join-Path $recovery 'transaction.json') | ConvertFrom-Json
            $record | Add-Member -NotePropertyName libraryCheckpoint -NotePropertyValue (Get-FileSha256 $receipt)
            Write-ActivationRecord $recovery $record
        }
        Invoke-SettingsConversion 'convert' $recovery $candidate
        $journal = Get-Content -Raw -Encoding UTF8 -LiteralPath (Join-Path $recovery 'transaction.json') | ConvertFrom-Json
        $settingsReceipt = Join-Path $recovery 'settings-conversion.json'
        if (Test-Path -LiteralPath $settingsReceipt -PathType Leaf -ErrorAction Stop) {
            $journal | Add-Member -NotePropertyName settingsCheckpoint -NotePropertyValue (Get-FileSha256 $settingsReceipt)
            Write-ActivationRecord $recovery $journal
        }
        foreach ($name in $WindowsActivationFiles | Where-Object { $_ -ne 'installation.json' }) {
            $source = Join-Path $recovery ('next/' + $name)
            if ((Get-FileSha256 $source) -cne $journal.after.$name) { throw "Staged program changed: $name" }
            Write-AtomicFile (Join-Path $InstallDir $name) ([IO.File]::ReadAllBytes($source))
        }
        Set-ShortcutPlan $journal.shortcuts $recovery $false
        Invoke-ActivationLauncher $runtime ([bool]$BackendOnly) $true
        $journal | Add-Member -NotePropertyName phase -NotePropertyValue 'Verifying' -Force
        Write-ActivationRecord $recovery $journal
        if (@(Get-ActivationBackends $candidate).Count -ne 1) { throw 'The activated backend was not confirmed.' }
        Invoke-PublicRelay 'activate' $recovery $candidate $true
        $nextReceipt = Join-Path $recovery 'next/installation.json'
        if ((Get-FileSha256 $nextReceipt) -cne $journal.after.'installation.json') { throw 'Staged installation receipt changed.' }
        Write-AtomicFile $config ([IO.File]::ReadAllBytes($nextReceipt))
        Clear-ActivationSnapshot $recovery
    } catch {
        $failure = $_
        try { Restore-Activation }
        catch { throw "Windows activation failed: $failure. Recovery remains pending at $recovery. Run the installer with -Recover: $_" }
        throw $failure
    }
}

$lock = Get-InstallationLock $InstallDir
$held = $false
try {
    Enter-InstallationLock $lock
    $held = $true
    Install-ReductionPackage $PSBoundParameters
} finally {
    if ($held) { $lock.ReleaseMutex() }
    $lock.Dispose()
}
