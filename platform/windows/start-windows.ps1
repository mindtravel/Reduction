[CmdletBinding()]
param(
    [string]$InstallDir = $PSScriptRoot,
    [switch]$Panel,
    [switch]$BackendOnly,
    [switch]$CheckSandbox,
    [switch]$Stop
)
$ErrorActionPreference = 'Stop'
function Resolve-ReductionCodex([string]$Configured) {
    if ($Configured -and (Test-Path -LiteralPath $Configured -PathType Leaf)) { return $Configured }
    # Codex updates rotate the version directory. Only follow a managed installation.
    $root = Join-Path $env:LOCALAPPDATA 'OpenAI\Codex\bin'
    if ($Configured -and !$Configured.StartsWith($root + '\', [StringComparison]::OrdinalIgnoreCase)) { return }
    if (!(Test-Path -LiteralPath $root -PathType Container)) { return }
    $files = Get-ChildItem -Path (Join-Path $root '*\codex.exe') -File -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTimeUtc -Descending
    foreach ($file in $files) {
        $signature = Get-AuthenticodeSignature -LiteralPath $file.FullName
        if ($signature.Status -eq 'Valid' -and $signature.SignerCertificate.Subject -match '^CN="OpenAI OpCo, LLC",') {
            return $file.FullName
        }
    }
}
function Start-InstalledReduction {
    param([string]$InstallDir, $config, [bool]$Panel, [bool]$BackendOnly, [bool]$CheckSandbox, [bool]$Stop)
    $Port = [int]$config.BackendPort
    $runtimeEnvironment = @{REDUCTION_WINDOWS_PACKAGE_ID = $config.Package.releaseId}
    $variables = @{ConfigDir='REDUCTION_CONFIG_DIR';DataDir='REDUCTION_DATA_DIR';CodexHome='REDUCTION_CODEX_HOME';
        ModelCatalog='REDUCTION_MODEL_CATALOG';ProjectRoot='REDUCTION_ROOT'}
    foreach ($field in $variables.Keys) {
        if ($config.$field) { $runtimeEnvironment[$variables[$field]] = $config.$field }
    }
    if (!$Stop) {
        $codex = Resolve-ReductionCodex $config.CodexExe
        if ($codex) { $runtimeEnvironment.REDUCTION_CODEX_EXE = $codex }
    }
    function Read-RuntimeValue([string]$Name) {
        if ($runtimeEnvironment.ContainsKey($Name)) { return $runtimeEnvironment[$Name] }
        [Environment]::GetEnvironmentVariable($Name)
    }
    $runtimeData = Read-RuntimeValue REDUCTION_DATA_DIR
    if (!$runtimeData) { $runtimeData = Join-Path $config.DataHome '.local/share/reduction' }
    if (!(Read-RuntimeValue REDUCTION_CODEX_HOME)) { $runtimeEnvironment.REDUCTION_CODEX_HOME = Join-Path $runtimeData 'native-codex-home' }
    function Invoke-InRuntimeEnvironment([scriptblock]$Action) {
        $saved = @{}
        try {
            foreach ($name in $runtimeEnvironment.Keys) {
                $saved[$name] = [Environment]::GetEnvironmentVariable($name)
                [Environment]::SetEnvironmentVariable($name, $runtimeEnvironment[$name])
            }
            & $Action
        } finally {
            foreach ($name in $saved.Keys) { [Environment]::SetEnvironmentVariable($name,$saved[$name]) }
        }
    }
    if ($CheckSandbox) {
        $sandboxDir = Read-RuntimeValue REDUCTION_CODEX_HOME
        [IO.Directory]::CreateDirectory($sandboxDir) | Out-Null
        $command = Read-RuntimeValue REDUCTION_CODEX_EXE
        if (!$command) { $command = (Get-Command codex.exe -ErrorAction Stop).Source }
        $probe = New-Object Diagnostics.ProcessStartInfo
        $probe.FileName = $command
        $probe.UseShellExecute = $false
        foreach ($name in $runtimeEnvironment.Keys) { $probe.EnvironmentVariables[$name] = $runtimeEnvironment[$name] }
        $probe.EnvironmentVariables['CODEX_HOME'] = $sandboxDir
        $probe.WorkingDirectory = if ($config.ProjectRoot) { $config.ProjectRoot } else { $InstallDir }
        $probe.Arguments = 'sandbox -c windows.sandbox=elevated -c sandbox_mode=read-only -- whoami.exe'
        $child = [Diagnostics.Process]::Start($probe)
        $child.WaitForExit()
        if ($child.ExitCode -ne 0) { throw "Sandbox check failed ($($child.ExitCode)): $sandboxDir" }
        Write-Output "Sandbox ready: $sandboxDir"
        return
    }
    if ($config.Git) { $runtimeEnvironment.REDUCTION_GIT = (Get-Item -LiteralPath $config.Git).FullName }
    if ($config.Python) { $runtimeEnvironment.REDUCTION_PYTHON = $config.Python }
    if ($config.Node) { $runtimeEnvironment.REDUCTION_NODE = $config.Node }
    if ($config.Browser) { $runtimeEnvironment.CHROME_PATH = $config.Browser }
    $java = (Get-Item -LiteralPath $config.Java).FullName
    $lib = (Get-Item -LiteralPath $config.Library).FullName
    $runtimeEnvironment.REDUCTION_WORKSPACE_HELPER = Join-Path (Split-Path -Parent $lib) 'shell/ReductionWorkspace.exe'
    $dataHome = (Get-Item -LiteralPath $config.DataHome).FullName
    if (!$Stop) {
        if ($java -ne (Join-Path (Split-Path -Parent $lib) 'java/bin/java.exe')) { throw 'Java belongs to another release.' }
        Assert-InstalledFiles $InstallDir $config
    }
    if ($runtimeData -notmatch '^(?:[A-Za-z]:[\\/]|[\\/]{2}[^\\/]+[\\/][^\\/]+)') {
        throw 'REDUCTION_DATA_DIR requires an absolute path.'
    }
    $stateDir = Join-Path ([IO.Path]::GetFullPath($runtimeData)) 'logs/backend'
    $configRoot = Read-RuntimeValue REDUCTION_CONFIG_DIR
    if (!$configRoot) { $configRoot = Join-Path $dataHome '.config/reduction' }
    function Test-ProfileLocations {
        $program = Read-RuntimeValue REDUCTION_ROOT
        if (!$program) { $program = $InstallDir }
        $locations = foreach ($path in @($program, $runtimeData, $configRoot)) {
            if ($path -notmatch '^(?:[A-Za-z]:[\\/]|[\\/]{2}[^\\/]+[\\/][^\\/]+)') { throw 'Profile directories must be absolute.' }
            [IO.Path]::GetFullPath($path).TrimEnd([char[]]'\/') + '\'
        }
        for ($i=0; $i -lt $locations.Count; $i++) {
            for ($j=0; $j -lt $locations.Count; $j++) {
                if ($i -ne $j -and $locations[$i].StartsWith($locations[$j],[StringComparison]::OrdinalIgnoreCase)) {
                    throw 'Program resources, settings and user data need separate directories.'
                }
            }
        }
    }
    function Find-Backend {
        $listener = Get-NetTCPConnection -State Listen -LocalPort $Port -ErrorAction SilentlyContinue |
            Where-Object LocalAddress -in @([Net.IPAddress]::Loopback.ToString(),[Net.IPAddress]::Any.ToString(),[Net.IPAddress]::IPv6Any.ToString(),[Net.IPAddress]::IPv6Loopback.ToString()) | Select-Object -First 1
        if (!$listener) { return }
        $server = @(Get-ActivationBackends $config | Where-Object ProcessId -eq $listener.OwningProcess)
        if ($server.Count -ne 1) { throw "Port $Port is already in use by a different backend (PID $($listener.OwningProcess))." }
        $server
    }
    $lock = New-Object Threading.Mutex($false, "Local\ReductionNativeBackend-$Port")
    $held = $false
    $startedBackend = $null
    try {
        try { $held = $lock.WaitOne(60000) } catch [Threading.AbandonedMutexException] { $held = $true }
        if (!$held) { throw 'Timed out waiting for the desktop launcher.' }
        $server = Find-Backend
        if ($Stop) {
            Stop-ReductionInstallation $InstallDir $config -AllowLegacy
            return
        }
        if (!$server) {
            $entryPointsPath = Join-Path (Split-Path -Parent $lib) 'entry-points.json'
            if (!(Test-Path -LiteralPath $entryPointsPath -PathType Leaf)) {
                throw "The installed bundle does not declare its entry points: $entryPointsPath"
            }
            try { $entryPoints = Get-Content -LiteralPath $entryPointsPath -Raw -Encoding UTF8 | ConvertFrom-Json }
            catch { throw "Cannot read the installed entry points file: $entryPointsPath" }
            if ($entryPoints.schema -ne 1 -or !$entryPoints.desktop -or !$entryPoints.desktop.mainClass) {
                throw "The installed entry points file does not name the desktop program: $entryPointsPath"
            }
            $class = [string]$entryPoints.desktop.mainClass
            Test-ProfileLocations
            [IO.Directory]::CreateDirectory($stateDir) | Out-Null
            $arguments = @(('"-Duser.home=' + $dataHome + '"'), '-cp', ('"' + $lib + '\*"'), $class, "$Port", '--phone-endpoint')
            $stamp = [DateTime]::UtcNow.ToString('yyyyMMdd-HHmmss-fff')
            $errFile = Join-Path $stateDir "$stamp.err.log"
            $startedBackend = $process = Invoke-InRuntimeEnvironment { Start-ReductionProcess -FilePath $java -Arguments ($arguments -join ' ') -WorkingDirectory $InstallDir -StandardOutput (Join-Path $stateDir "$stamp.out.log") -StandardError $errFile }
            for ($attempt = 0; $attempt -lt 40; $attempt++) {
                if ($process.HasExited) {
                    $detail = if (Test-Path -LiteralPath $errFile) { (Get-Content -LiteralPath $errFile -Raw -Encoding UTF8).Trim() } else { '' }
                    # 2 is the desktop's stable "data directory already in use" exit code.
                    # Show the backend's own UTF-8 message without matching localized text.
                    if ($process.ExitCode -eq 2) {
                        if (!$detail) { $detail = 'Reduction is already running.' }
                        throw $detail
                    }
                    throw "Windows backend exited ($($process.ExitCode)). See $errFile"
                }
                $server = Find-Backend
                if ($server) { break }
                Start-Sleep -Milliseconds 250
            }
            if (!$server) { Stop-ReductionProcess $process; throw "Backend startup timed out. See $errFile" }
        }
        $runtimeDataFull = [IO.Path]::GetFullPath($runtimeData)
        $launcherState = Read-LauncherState $runtimeDataFull
        if (!$launcherState) { $launcherState = [pscustomobject]@{} }
        $backendProcess = Get-Process -Id $server.ProcessId -ErrorAction Stop
        try {
            $backendStarted = Get-ProcessStartText $backendProcess
            $launcherState | Add-Member -NotePropertyName schema -NotePropertyValue 1 -Force
            $launcherState | Add-Member -NotePropertyName backendPid -NotePropertyValue ([int]$server.ProcessId) -Force
            $launcherState | Add-Member -NotePropertyName backendStarted -NotePropertyValue $backendStarted -Force
            $launcherState | Add-Member -NotePropertyName port -NotePropertyValue $Port -Force
        } finally { $backendProcess.Dispose() }
        Add-Type -AssemblyName System.IO.Compression.FileSystem
        $archive = [IO.Compression.ZipFile]::OpenRead((Join-Path $lib 'api.jar'))
        try {
            $reader = [IO.StreamReader]::new($archive.GetEntry('desktop-defaults.json').Open())
            try { $defaults = $reader.ReadToEnd() | ConvertFrom-Json } finally { $reader.Dispose() }
        } finally { $archive.Dispose() }
        $origin = [UriBuilder]::new('http', [string]$defaults.bindHost, $Port).Uri
        $page = Invoke-WebRequest -UseBasicParsing -Uri ([Uri]::new($origin, 'index.html')) -TimeoutSec 10
        if ($page.StatusCode -ne 200 -or !$page.Content.Contains('settingsSheet')) { throw 'Reduction page did not load.' }
        if ($config.Package) {
            $identity = Invoke-RestMethod -Uri ([Uri]::new($origin, 'runtime-identity.json')) -TimeoutSec 10
            Assert-ReleaseIdentity $config.Package $identity
        }
        if (!$BackendOnly) {
            $panelOrigin = [UriBuilder]::new('http', [string]$defaults.pcHost, $Port).Uri.GetLeftPart([UriPartial]::Authority)
            $argsForPet = @('--url', $panelOrigin, '--installation-id', $config.InstallationId, '--pet-data', ('"' + $config.PetDataDir + '"'), '--global-keys', [string][int]$config.GlobalKeys)
            if ($Panel) { $argsForPet += '--panel','1' }
            $petPath = Join-Path $InstallDir 'ReductionPet.exe'
            $alreadyOpen = Get-Process -Name ReductionPet -ErrorAction SilentlyContinue |
                Where-Object Path -eq $petPath | Select-Object -First 1
            $existingPetStart = if ($alreadyOpen) { try { Get-ProcessStartText $alreadyOpen } catch { '' } } else { '' }
            $existingPetId = if ($alreadyOpen) { $alreadyOpen.Id } else { 0 }
            $pet = Invoke-InRuntimeEnvironment {
                Start-ReductionProcess -FilePath $petPath -Arguments ($argsForPet -join ' ') -WorkingDirectory $InstallDir
            }
            $null = $pet.Handle
            if (!$alreadyOpen -and $pet.WaitForExit(1500)) {
                throw "Desktop shell exited ($($pet.ExitCode)) during startup."
            }
            if ($alreadyOpen) {
                $petProcess = $null
                if ($launcherState.petPid) { $petProcess = Get-RecordedProcess $launcherState.petPid ([string]$launcherState.petStarted) }
                if (!$petProcess) { $petProcess = Get-RecordedProcess $existingPetId $existingPetStart }
            } else {
                $petProcess = Get-Process -Id $pet.Id -ErrorAction Stop
                $existingPetStart = Get-ProcessStartText $petProcess
                $existingPetId = $pet.Id
            }
            try {
                if ($petProcess) {
                    $launcherState | Add-Member -NotePropertyName petPid -NotePropertyValue ([int]$existingPetId) -Force
                    $launcherState | Add-Member -NotePropertyName petStarted -NotePropertyValue $existingPetStart -Force
                }
            } finally { if ($petProcess) { $petProcess.Dispose() } }
            if ($alreadyOpen) { $alreadyOpen.Dispose() }
        }
        Write-LauncherState $runtimeDataFull $launcherState
        Write-Output "Windows backend PID $($server.ProcessId) ready on $Port"
    } catch {
        if ($startedBackend -and !$startedBackend.HasExited) {
            Stop-ReductionProcess $startedBackend
        }
        if ($startedBackend) {
            try { Remove-Item -LiteralPath (Get-LauncherStatePath ([IO.Path]::GetFullPath($runtimeData))) -Force -ErrorAction SilentlyContinue } catch { }
        }
        throw
    } finally {
        if ($held) { $lock.ReleaseMutex() }
        $lock.Dispose()
    }
}

. (Join-Path $PSScriptRoot 'windows-release.ps1')
if ($MyInvocation.InvocationName -ne '.') {
    $activationLock = Get-InstallationLock $InstallDir
    $held = $false
    try {
        Enter-InstallationLock $activationLock
        $held = $true
        if ([IO.Directory]::Exists((Join-Path $InstallDir '.activation-recovery'))) { throw 'An installation is pending recovery. Run the package installer with -Recover.' }
        $config = Read-InstallationReceipt $InstallDir
        Start-InstalledReduction $InstallDir $config ([bool]$Panel) ([bool]$BackendOnly) ([bool]$CheckSandbox) ([bool]$Stop)
    } finally { if ($held) { $activationLock.ReleaseMutex() }; $activationLock.Dispose() }
}
