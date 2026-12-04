[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$Package,
    [Parameter(Mandatory)][string]$EvidenceDir,
    [string]$ExtractedPackage,
    [string]$JavaHome = $env:REDUCTION_WINDOWS_JAVA_HOME,
    [ValidateSet('Package','Interactive','All')][string]$Suite = 'All'
)
$ErrorActionPreference = 'Stop'
if (!$JavaHome) { $JavaHome = $env:JAVA_HOME }
$Package = (Resolve-Path -LiteralPath $Package).Path
$evidence = [IO.Directory]::CreateDirectory($EvidenceDir).FullName
$archive = Join-Path $evidence ('candidate-' + [guid]::NewGuid().ToString('N'))
Add-Type -AssemblyName System.IO.Compression.FileSystem
. (Join-Path $PSScriptRoot 'package-input.ps1')
$archive = Open-ContractPackage $Package $archive $ExtractedPackage
$bundle = Join-Path $archive 'bundle'
. (Join-Path $bundle 'windows-release.ps1')
$identity = Read-ReleaseManifest $bundle -VerifyFiles
$checks = @()
$repo = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../../../..')).ProviderPath
$framework = Join-Path $env:WINDIR 'Microsoft.NET/Framework64/v4.0.30319'
if ($Suite -in @('Package','All')) {
    & (Join-Path $PSScriptRoot 'card-export-matrix.ps1') -Bundle $bundle -EvidenceDir (Join-Path $evidence 'card-exports') -JavaHome $JavaHome
    $gesture = Join-Path $evidence 'PetGesturesCheck.exe'
    & (Join-Path $framework 'csc.exe') /nologo "/out:$gesture" (Join-Path $repo 'platform/windows/native/pet-gestures.cs') (Join-Path $PSScriptRoot 'PetGesturesCheck.cs')
    if ($LASTEXITCODE) { throw 'Gesture contract compilation failed.' }
    & $gesture
    if ($LASTEXITCODE) { throw 'Gesture contract failed.' }
    & (Join-Path $PSScriptRoot 'pet-capture.ps1') -ShellDirectory (Join-Path $bundle 'shell')
    & (Join-Path $PSScriptRoot 'windows-installation-contract.ps1')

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
    & (Join-Path $PSScriptRoot 'windows-library-rollback.ps1') -PreviousPackage $Package -Package $Package -ExtractedPackage $archive
    if ($Suite -eq 'Package' -and !$ExtractedPackage) {
        $resolvedArchive = (Resolve-Path -LiteralPath $archive).Path
        if ([IO.Path]::GetDirectoryName($resolvedArchive) -ne $evidence -or
            [IO.Path]::GetFileName($resolvedArchive) -cnotmatch '^candidate-[a-f0-9]{32}$') {
            throw 'Unexpected Windows contract package extraction directory.'
        }
        Remove-Item -LiteralPath $resolvedArchive -Recurse -Force
    }
    $checks += 'BUILD01','INSTALL01','INSTALL02','LIBRARY01','GESTURE01','CAPTURE01','CARD01'
}
if ($Suite -in @('Interactive','All')) {
    $session = (Get-Process -Id $PID).SessionId
    if (!(Get-Process -Name explorer -ErrorAction SilentlyContinue | Where-Object SessionId -eq $session)) { throw 'Interactive Windows contracts require Explorer in this isolated session.' }
    # Scheduled relay ownership belongs to the logged-in user. Use unique disposable
    # installation identities and the sealed package's real owner/supervisor scripts.
    $relayPython=Join-Path $bundle 'card-runtime/python/python.exe'
    $relaySource=Join-Path $bundle 'public-sync'
    $relayEvidence=Join-Path $evidence 'relay-lifecycle'
    & (Join-Path $PSScriptRoot 'windows-relay-lifecycle.ps1') -Python $relayPython -RelaySource $relaySource -EvidenceDir $relayEvidence
    & (Join-Path $bundle 'card-runtime/node/node.exe') (Join-Path $PSScriptRoot 'relay-lifecycle.mjs') (Join-Path $relayEvidence 'report.json')
    if($LASTEXITCODE -ne 0){throw 'Relay lifecycle observations did not satisfy the documented state machine.'}
    & (Join-Path $PSScriptRoot 'windows-relay-contract.ps1') -Python $relayPython -RelaySource $relaySource
    $checks += 'RELAY01'
    & (Join-Path $PSScriptRoot 'pet-tray.ps1') -ShellDirectory (Join-Path $bundle 'shell')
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
    } finally {
        if ($probe) { $probe.Dispose() }
        if (Test-Path -LiteralPath $launcher) { & $launcher -InstallDir $install -Stop }
        foreach ($name in 'reply.out.log','reply.err.log') {
            $path = Join-Path $profile $name
            if (Test-Path -LiteralPath $path -PathType Leaf) { Copy-Item -LiteralPath $path -Destination (Join-Path $evidence $name) -Force }
        }
    }
    $checks += 'SHELL01','REPLY01'
}
$receipt = [ordered]@{schema=1;suite=$Suite;packageSha256=(Get-FileSha256 $Package);releaseId=$identity.releaseId;
    manifestSha256=$identity.manifestSha256;sourceVersion=$identity.sourceVersion;checks=$checks;completedUtc=[DateTime]::UtcNow.ToString('o')}
[IO.File]::WriteAllText((Join-Path $evidence ($Suite.ToLowerInvariant() + '.json')), ($receipt | ConvertTo-Json -Depth 5))
Write-Output ('PASS ' + $Suite + ' candidate ' + $receipt.packageSha256)
