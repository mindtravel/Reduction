[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Package,
    [Parameter(Mandatory)][string]$EvidenceDir,
    [string]$ExtractedPackage,
    [string]$JavaHome = $env:REDUCTION_WINDOWS_JAVA_HOME,
    [ValidateSet('Package','Interactive','All')][string]$Suite = 'All',
    [ValidateSet('CARD01','GESTURE01','CAPTURE01','INSTALL01','BUILD01','LIBRARY01','RELAY01','SHELL01','REPLY01')][string]$Check
)
$ErrorActionPreference = 'Stop'
if (!$JavaHome) { $JavaHome = $env:JAVA_HOME }
$Package = (Resolve-Path -LiteralPath $Package).Path
$evidence = [IO.Directory]::CreateDirectory($EvidenceDir).FullName
$archive = Join-Path $evidence ('candidate-' + [guid]::NewGuid().ToString('N'))
Add-Type -AssemblyName System.IO.Compression.FileSystem
. (Join-Path $PSScriptRoot 'package-input.ps1')
$checks = @()
$repo = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../../../..')).ProviderPath
$framework = Join-Path $env:WINDIR 'Microsoft.NET/Framework64/v4.0.30319'

$commonScripts = @((Join-Path $PSScriptRoot 'windows-contracts.ps1'), (Join-Path $PSScriptRoot 'package-input.ps1'))
$checkScripts = @{
    CARD01 = $commonScripts + @((Join-Path $PSScriptRoot 'card-export-matrix.ps1'), (Join-Path $PSScriptRoot 'card-original-paths.py'), (Join-Path $PSScriptRoot 'CardPackageCheck.java'))
    GESTURE01 = $commonScripts + @((Join-Path $PSScriptRoot 'PetGesturesCheck.cs'), (Join-Path $repo 'platform/windows/native/pet-gestures.cs'))
    CAPTURE01 = $commonScripts + @((Join-Path $PSScriptRoot 'pet-capture.ps1'), (Join-Path $PSScriptRoot 'PetCaptureCheck.cs'))
    INSTALL01 = $commonScripts + @((Join-Path $PSScriptRoot 'windows-rename-retry.ps1'), (Join-Path $PSScriptRoot 'windows-installation-contract.ps1'), (Join-Path $PSScriptRoot 'windows-activation-decisions.ps1'), (Join-Path $repo 'platform/windows/windows-release.ps1'), (Join-Path $repo 'platform/windows/windows-installation.ps1'))
    BUILD01 = $commonScripts + @((Join-Path $PSScriptRoot 'windows-package-contract.ps1'))
    LIBRARY01 = $commonScripts + @((Join-Path $PSScriptRoot 'windows-library-rollback.ps1'))
    RELAY01 = $commonScripts + @((Join-Path $PSScriptRoot 'windows-relay-source-address.ps1'), (Join-Path $PSScriptRoot 'windows-relay-upgrade-contract.ps1'), (Join-Path $PSScriptRoot 'windows-relay-lifecycle.ps1'), (Join-Path $PSScriptRoot 'relay-lifecycle.mjs'), (Join-Path $PSScriptRoot 'windows-relay-contract.ps1'), (Join-Path $PSScriptRoot 'windows-relay-backend.py'), (Join-Path $PSScriptRoot 'windows-relay-ssh-peer.py')) + @(Get-ChildItem -LiteralPath (Join-Path $repo 'platform/windows/public-sync') -Filter '*.ps1' | ForEach-Object FullName) + @(Get-ChildItem -LiteralPath (Join-Path $repo 'platform/relay-supervisor/src') -Filter '*.kt' | ForEach-Object FullName)
    SHELL01 = $commonScripts + @((Join-Path $PSScriptRoot 'pet-tray.ps1'), (Join-Path $PSScriptRoot 'PetTrayCheck.cs'))
    REPLY01 = $commonScripts + @((Join-Path $PSScriptRoot 'PetReplyCheck.cs'))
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

function Invoke-CaptureCheck {
    & (Join-Path $PSScriptRoot 'pet-capture.ps1') -ShellDirectory (Join-Path $bundle 'shell')
}

function Invoke-InstallCheck {
    # Seconds, no installer: the recovery decisions before the real installation below.
    & (Join-Path $PSScriptRoot 'windows-activation-decisions.ps1')
    & (Join-Path $PSScriptRoot 'windows-rename-retry.ps1') -ReleaseScript (Join-Path $repo 'platform/windows/windows-release.ps1')
    & (Join-Path $PSScriptRoot 'windows-installation-contract.ps1')
}

function Invoke-BuildCheck {
    # Share the immutable input, but retire each independent installed copy before the next contract.
    $packageScratch = Join-Path $evidence ('rd-pkg-' + [guid]::NewGuid().ToString('N').Substring(0,12))
    & (Join-Path $PSScriptRoot 'windows-package-contract.ps1') -Package $Package -FixtureDirectory $packageScratch -ExtractedPackage $archive
    $resolvedScratch = (Resolve-Path -LiteralPath $packageScratch).Path
    if ([IO.Path]::GetDirectoryName($resolvedScratch) -ne $evidence -or
        [IO.Path]::GetFileName($resolvedScratch) -cnotmatch '^rd-pkg-[a-f0-9]{12}$') {
        throw 'Unexpected Windows package contract scratch directory.'
    }
    # Library snapshot fixtures exceed MAX_PATH; delete through the extended-length form so failures still throw.
    [IO.Directory]::Delete('\\?\' + $resolvedScratch, $true)
}

function Invoke-LibraryCheck {
    & (Join-Path $PSScriptRoot 'windows-library-rollback.ps1') -PreviousPackage $Package -Package $Package -ExtractedPackage $archive
}

function Invoke-RelayCheck {
    # Scheduled relay ownership belongs to the logged-in user. Use unique disposable
    # installation identities and the sealed package's real owner/supervisor scripts.
    $relayPython=Join-Path $bundle 'card-runtime/python/python.exe'
    $relayJava=Join-Path $bundle 'java/bin/java.exe'
    $entryPoints=Get-Content -LiteralPath (Join-Path $bundle 'entry-points.json') -Raw -Encoding UTF8 | ConvertFrom-Json
    $relayMainClass=[string]$entryPoints.relaySupervisor.mainClass
    $relayLibrary=Join-Path $bundle ([string]$entryPoints.relaySupervisor.lib)
    $relaySource=Join-Path $bundle 'public-sync'
    $relayEvidence=Join-Path $evidence 'relay-lifecycle'
    # Seconds, no processes: which release the owner acts for while an upgrade is half way.
    & (Join-Path $PSScriptRoot 'windows-relay-upgrade-contract.ps1') -RelaySource $relaySource
    & (Join-Path $PSScriptRoot 'windows-relay-source-address.ps1') -Java $relayJava -Library $relayLibrary -RelayMainClass $relayMainClass
    & (Join-Path $PSScriptRoot 'windows-relay-lifecycle.ps1') -Python $relayPython -RelaySource $relaySource -RelayJava $relayJava -RelayLibrary $relayLibrary -RelayMainClass $relayMainClass -EvidenceDir $relayEvidence
    & (Join-Path $bundle 'card-runtime/node/node.exe') (Join-Path $PSScriptRoot 'relay-lifecycle.mjs') (Join-Path $relayEvidence 'report.json')
    if($LASTEXITCODE -ne 0){throw 'Relay lifecycle observations did not satisfy the documented state machine.'}
    & (Join-Path $PSScriptRoot 'windows-relay-contract.ps1') -Python $relayPython -RelaySource $relaySource -RelayJava $relayJava -RelayLibrary $relayLibrary -RelayMainClass $relayMainClass
}

function Invoke-ShellCheck {
    & (Join-Path $PSScriptRoot 'pet-tray.ps1') -ShellDirectory (Join-Path $bundle 'shell')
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
    switch ($Id) {
        'CARD01' { Invoke-CardCheck }
        'GESTURE01' { Invoke-GestureCheck }
        'CAPTURE01' { Invoke-CaptureCheck }
        'INSTALL01' { Invoke-InstallCheck }
        'BUILD01' { Invoke-BuildCheck }
        'LIBRARY01' { Invoke-LibraryCheck }
        'RELAY01' { Invoke-RelayCheck }
        'SHELL01' { Invoke-ShellCheck }
        'REPLY01' { Invoke-ReplyCheck }
        default { throw "Unknown Windows check: $Id" }
    }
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
            Invoke-CardCheck
            Invoke-GestureCheck
            Invoke-CaptureCheck
            Invoke-InstallCheck
            Invoke-BuildCheck
            Invoke-LibraryCheck
            if ($Suite -eq 'Package' -and !$ExtractedPackage) {
                $resolvedArchive = (Resolve-Path -LiteralPath $archive).Path
                if ([IO.Path]::GetDirectoryName($resolvedArchive) -ne $evidence -or
                    [IO.Path]::GetFileName($resolvedArchive) -cnotmatch '^candidate-[a-f0-9]{32}$') {
                    throw 'Unexpected Windows contract package extraction directory.'
                }
                Remove-Item -LiteralPath $resolvedArchive -Recurse -Force
            }
            $checks += 'BUILD01','INSTALL01','LIBRARY01','GESTURE01','CAPTURE01','CARD01'
        }
        if ($Suite -in @('Interactive','All')) {
            $session = (Get-Process -Id $PID).SessionId
            if (!(Get-Process -Name explorer -ErrorAction SilentlyContinue | Where-Object SessionId -eq $session)) { throw 'Interactive Windows contracts require Explorer in this isolated session.' }
            Invoke-RelayCheck
            $checks += 'RELAY01'
            Invoke-ShellCheck
            Invoke-ReplyCheck
            $checks += 'SHELL01','REPLY01'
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
