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
    $gesture = Join-Path $evidence 'PetGesturesCheck.exe'
    & (Join-Path $framework 'csc.exe') /nologo "/out:$gesture" (Join-Path $repo 'platform/windows/native/pet-gestures.cs') (Join-Path $PSScriptRoot 'PetGesturesCheck.cs')
    if ($LASTEXITCODE) { throw 'Gesture contract compilation failed.' }
    & $gesture
    if ($LASTEXITCODE) { throw 'Gesture contract failed.' }
}

function Assert-CaptureClientReconciliation {
    # The native client cannot be compiled off Windows; this static check pins the reconciliation
    # ordering so a lost command response asks for the receipt and a confirmed failure discards
    # the known capture before local state is cleared. Owner identity stays for lease reuse.
    $native = [IO.File]::ReadAllText((Join-Path $repo 'platform/windows/native/pet-capture.cs'))
    $commandStart = $native.IndexOf('Dictionary<string,object> Command(string action,string id,Dictionary<string,object> fields,out string receipt)')
    if ($commandStart -lt 0) { throw 'CAPTURE01 could not locate the native command sender.' }
    $command = $native.Substring($commandStart)
    $command = $command.Substring(0, $command.IndexOf('Dictionary<string,object> Request('))
    if ($command -notmatch 'catch \(WebException\)' -or $command -notmatch 'GetReceipt' -or $command -notmatch 'receiptFor') {
        throw 'CAPTURE01 an uncertain command must ask for its receipt after both attempts time out.'
    }
    $workStart = $native.IndexOf('void Work()')
    if ($workStart -lt 0) { throw 'CAPTURE01 could not locate the native control loop.' }
    $work = $native.Substring($workStart)
    $work = $work.Substring(0, $work.IndexOf('void Connect()'))
    $discard = $work.IndexOf('Command("Discard"')
    $clear = $work.IndexOf('captureId = null')
    if ($discard -lt 0 -or $clear -lt 0 -or $discard -gt $clear) {
        throw 'CAPTURE01 the failure path must discard the known capture before clearing local state.'
    }
    if ($work -match 'ownerId = epoch = token = null') {
        throw 'CAPTURE01 the failure path must keep the owner identity for lease reuse.'
    }
}

function Invoke-CaptureCheck {
    Assert-CaptureClientReconciliation
    & (Join-Path $PSScriptRoot 'pet-capture.ps1') -ShellDirectory (Join-Path $bundle 'shell')
}

function Invoke-InstallCheck {
    # Seconds, no installer: the recovery decisions before the real installation below.
    & (Join-Path $PSScriptRoot 'windows-activation-decisions.ps1')
    & (Join-Path $PSScriptRoot 'windows-rename-retry.ps1') -ReleaseScript (Join-Path $repo 'platform/windows/windows-release.ps1')
    & (Join-Path $PSScriptRoot 'windows-launch-detach.ps1') -ReleaseScript (Join-Path $repo 'platform/windows/windows-release.ps1')
    & (Join-Path $PSScriptRoot 'windows-installation-contract.ps1')
}

function Invoke-RelayCheck {
    # Decisions only: which release the owner acts for while an upgrade is half way, and which
    # source address the supervisor uses. The lifecycle itself is tested with the supervisor.
    $relayJava=Join-Path $bundle 'java/bin/java.exe'
    $entryPoints=Get-Content -LiteralPath (Join-Path $bundle 'entry-points.json') -Raw -Encoding UTF8 | ConvertFrom-Json
    $relayMainClass=[string]$entryPoints.relaySupervisor.mainClass
    $relayLibrary=Join-Path $bundle ([string]$entryPoints.relaySupervisor.lib)
    & (Join-Path $PSScriptRoot 'windows-relay-upgrade-contract.ps1') -RelaySource (Join-Path $bundle 'public-sync')
    & (Join-Path $PSScriptRoot 'windows-relay-source-address.ps1') -Java $relayJava -Library $relayLibrary -RelayMainClass $relayMainClass
}

function Invoke-ShellCheck {
    $shell = Join-Path $bundle 'shell'
    # A person can authorize a whole profile, so the packaged launcher must keep its
    # private staging outside every mount even when the profile contains the system
    # temp and application data directories.
    $python = Join-Path $bundle 'card-runtime/python/python.exe'
    # The package now owns Git. The contracts must pass with this runtime even when
    # PATH has no Git and REDUCTION_GIT is unset, which is the machine-without-Git case.
    $gitManifestPath = Join-Path $shell 'git/manifest.json'
    if (!(Test-Path -LiteralPath $gitManifestPath -PathType Leaf)) {
        throw 'SHELL01 requires the packaged Git manifest under shell/git.'
    }
    $gitManifest = Get-Content -Raw -LiteralPath $gitManifestPath | ConvertFrom-Json
    $git = Join-Path $shell ('git/' + [string]$gitManifest.entry)
    if (!(Test-Path -LiteralPath $git -PathType Leaf)) {
        throw 'SHELL01 requires the Git entry named by the packaged manifest.'
    }
    & $python -I -B (Join-Path $PSScriptRoot 'native-workspace-command.py') `
        --shell $shell --git $git `
        NativeWorkspaceContract.test_settings_change_revokes_without_a_command
    if ($LASTEXITCODE) { throw 'Workspace ACL revocation contract failed.' }
    & $python -I -B (Join-Path $PSScriptRoot 'native-workspace-command.py') `
        --shell $shell --git $git `
        NativeWorkspaceContract.test_bundled_git_is_the_runtime_without_path_or_override
    if ($LASTEXITCODE) { throw 'Packaged Git runtime contract failed.' }
    & (Join-Path $PSScriptRoot 'pet-tray.ps1') -ShellDirectory $shell
}

function Get-AppContainerWorkspaceProfiles {
    $storage = 'HKCU:\Software\Classes\Local Settings\Software\Microsoft\Windows\CurrentVersion\AppContainer\Storage'
    if (!(Test-Path -LiteralPath $storage)) { return @() }
    return @(Get-ChildItem -LiteralPath $storage |
        Where-Object { $_.PSChildName.ToLowerInvariant().StartsWith('reduction.workspace.') } |
        ForEach-Object { $_.PSChildName })
}

function Invoke-HostCommandCheck {
    # The check runs the real host Shell tool, which starts the real packaged sandbox. It covers
    # success, a non-zero exit code, the timeout, cancellation and a checkout-shaped folder on
    # one code path; a CRLF-only protocol difference fails here instead of in the app.
    $shell = Join-Path $bundle 'shell'
    $python = Join-Path $bundle 'card-runtime/python/python.exe'
    $lib = Join-Path $bundle 'lib'
    $compiler = Join-Path $JavaHome 'bin/javac.exe'
    $java = Join-Path $bundle 'java/bin/java.exe'
    foreach ($file in $compiler, $java, (Join-Path $shell 'ReductionWorkspace.exe'), (Join-Path $lib 'desktop.jar')) {
        if (!(Test-Path -LiteralPath $file -PathType Leaf)) { throw "WORKSPACEHOST01 is missing $file" }
    }
    $scratch = [IO.Directory]::CreateDirectory((Join-Path $env:TEMP ('host-command-' + [guid]::NewGuid().ToString('N')))).FullName
    $classes = [IO.Directory]::CreateDirectory((Join-Path $scratch 'classes')).FullName
    $classpath = Join-Path $lib '*'
    & $compiler -encoding UTF-8 -cp $classpath -d $classes (Join-Path $PSScriptRoot 'HostCommandContract.java')
    if ($LASTEXITCODE) { throw 'WORKSPACEHOST01 compilation failed.' }
    $before = @(Get-AppContainerWorkspaceProfiles)
    $saved = @{}
    foreach ($name in 'REDUCTION_ROOT','REDUCTION_CONFIG_DIR','REDUCTION_DATA_DIR','REDUCTION_TOOLS_DIR') {
        $saved[$name] = [Environment]::GetEnvironmentVariable($name, 'Process')
    }
    try {
        $env:REDUCTION_ROOT = $bundle
        $env:REDUCTION_CONFIG_DIR = Join-Path $scratch 'config'
        $env:REDUCTION_DATA_DIR = Join-Path $scratch 'data'
        $env:REDUCTION_TOOLS_DIR = Join-Path $scratch 'tools'
        [IO.Directory]::CreateDirectory($env:REDUCTION_CONFIG_DIR) | Out-Null
        [IO.Directory]::CreateDirectory($env:REDUCTION_DATA_DIR) | Out-Null
        [IO.Directory]::CreateDirectory($env:REDUCTION_TOOLS_DIR) | Out-Null
        & $java '-Dfile.encoding=UTF-8' -cp "$classes;$classpath" HostCommandContract `
            --platform windows --python $python --supervisor (Join-Path $shell 'ReductionWorkspace.exe') --root $scratch
        $code = $LASTEXITCODE
    } finally {
        foreach ($name in $saved.Keys) { [Environment]::SetEnvironmentVariable($name, $saved[$name], 'Process') }
        $helper = Join-Path $shell 'ReductionWorkspace.exe'
        foreach ($name in @(Get-AppContainerWorkspaceProfiles | Where-Object { $before -notcontains $_ })) {
            $hex = $name.Substring($name.LastIndexOf('.') + 1)
            try {
                $identity = [guid]::ParseExact($hex, 'N')
                & $helper --delete $identity.ToString('D') | Out-Null
                if ($LASTEXITCODE) { throw "the helper exited with $LASTEXITCODE" }
            } catch {
                throw "WORKSPACEHOST01 could not remove the AppContainer profile $name`: $($_.Exception.Message)"
            }
        }
        $after = @(Get-AppContainerWorkspaceProfiles)
        if ($after.Count -ne $before.Count) { throw 'WORKSPACEHOST01 leaked an AppContainer profile.' }
    }
    if ($code) { throw 'The host command contract failed.' }
}

function Invoke-ReplyCheck {
    $profile = [IO.Directory]::CreateDirectory((Join-Path ([IO.Path]::GetTempPath()) ('reply-' + [guid]::NewGuid().ToString('N').Substring(0,12)))).FullName
    $install = Join-Path $profile 'install'
    $homePath = [IO.Directory]::CreateDirectory((Join-Path $profile 'home')).FullName
    $free = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback,0)
    $free.Start(); $port = $free.LocalEndpoint.Port; $free.Stop()
    $launcher = Join-Path $install 'start-windows.ps1'
    $probe = $null
    try {
        & (Join-Path $archive 'install-package.ps1') -InstallDir $install -DataHome $homePath -BackendPort $port -BackendOnly -DesktopShortcut Disabled -Startup Disabled -GlobalKeys Disabled
        $references = @('WPF/PresentationCore.dll','WPF/PresentationFramework.dll','WPF/WindowsBase.dll','System.Xaml.dll','System.Web.Extensions.dll','System.Drawing.dll') |
            ForEach-Object { '/r:' + (Join-Path $framework $_) }
        $references += @('WPF/UIAutomationClient.dll','WPF/UIAutomationTypes.dll') | ForEach-Object { '/r:' + (Join-Path $framework $_) }
        $references += @('Microsoft.Web.WebView2.Core.dll','Microsoft.Web.WebView2.Wpf.dll') | ForEach-Object { '/r:' + (Join-Path $install $_) }
        $reply = Join-Path $install 'PetReplyCheck.exe'
        & (Join-Path $framework 'csc.exe') /nologo /target:exe /platform:x64 "/out:$reply" @references (Join-Path $PSScriptRoot 'PetReplyCheck.cs')
        if ($LASTEXITCODE) { throw 'Reply contract compilation failed.' }
        $probe = Start-Process -FilePath $reply -ArgumentList ('"' + (Join-Path $install 'ReductionPet.exe') + '" "http://127.0.0.1:' + $port + '"') -WindowStyle Hidden -PassThru -RedirectStandardOutput (Join-Path $profile 'reply.out.log') -RedirectStandardError (Join-Path $profile 'reply.err.log')
        if (!$probe.WaitForExit(45000)) { $probe.Kill(); $probe.WaitForExit(); throw 'Reply contract timed out.' }
        Get-Content -LiteralPath (Join-Path $profile 'reply.out.log')
        if ($probe.ExitCode) { Get-Content -LiteralPath (Join-Path $profile 'reply.err.log'); throw 'Reply contract failed.' }
    } catch {
        $failure = $_
        throw
    } finally {
        if ($probe) {
            try { $probe.Dispose() }
            catch { Write-Warning "Reply probe cleanup failed: $($_.Exception.Message)" }
        }
        try { if (Test-Path -LiteralPath $launcher) { & $launcher -InstallDir $install -Stop } }
        catch { Write-Warning "Reply launcher cleanup failed: $($_.Exception.Message)" }
        foreach ($name in 'reply.out.log','reply.err.log') {
            $path = Join-Path $profile $name
            try {
                if (Test-Path -LiteralPath $path -PathType Leaf) { Copy-Item -LiteralPath $path -Destination (Join-Path $evidence $name) -Force }
            } catch { Write-Warning "Reply log cleanup failed: $($_.Exception.Message)" }
        }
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
        # Each independent check process takes the acceptance mutex itself.
        $owner = [Security.Principal.WindowsIdentity]::GetCurrent().User.Value
        $checkLock = [Threading.Mutex]::new($false, "Local\ReductionWindowsAcceptance-$owner")
        try { $checkHeld = $checkLock.WaitOne([TimeSpan]::FromMinutes(60)) } catch [Threading.AbandonedMutexException] { $checkHeld = $true }
        if (!$checkHeld) { throw 'Timed out waiting for the Windows release verifier.' }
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
