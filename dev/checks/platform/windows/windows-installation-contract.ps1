# Exercise the production plan and file operations in an isolated installation.
$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../../../..')).ProviderPath
. (Join-Path $repo 'platform/windows/windows-release.ps1')
. (Join-Path $repo 'platform/windows/windows-installation.ps1')
$fixture = [IO.Directory]::CreateDirectory((Join-Path ([IO.Path]::GetTempPath()) ('reduction-install-check-' + [guid]::NewGuid()))).FullName
try {
    $install = [IO.Directory]::CreateDirectory((Join-Path $fixture 'install')).FullName
    $bundle = [IO.Directory]::CreateDirectory((Join-Path $fixture 'bundle')).FullName
    $stage = [IO.Directory]::CreateDirectory((Join-Path $fixture 'stage')).FullName
    foreach ($directory in 'shell','lib','java/bin','card-runtime/python','card-runtime/node') { [IO.Directory]::CreateDirectory((Join-Path $bundle $directory)) | Out-Null }
    foreach ($name in $WindowsShellFiles) { [IO.File]::WriteAllText((Join-Path $bundle ('shell/' + $name)), 'MZfixture') }
    foreach ($name in 'start-windows.ps1','windows-release.ps1','windows-installation.ps1') { [IO.File]::Copy((Join-Path $repo ('platform/windows/' + $name)), (Join-Path $bundle $name)) }
    foreach ($name in 'lib/desktop.jar','java/bin/java.exe','card-runtime/python/python.exe','card-runtime/node/node.exe') { [IO.File]::WriteAllText((Join-Path $bundle $name), 'fixture') }
    foreach ($name in 'shell/git/cmd/git.exe','shell/git/ucrt64/bin/git.exe','shell/git/LICENSE.txt') {
        [IO.Directory]::CreateDirectory((Split-Path -Parent (Join-Path $bundle $name))) | Out-Null
        [IO.File]::WriteAllText((Join-Path $bundle $name), 'MZfixture')
    }
    $releaseId = '1.0.0-' + [guid]::NewGuid().ToString('N')
    [IO.File]::WriteAllText((Join-Path $bundle 'release-id.txt'), $releaseId)
    $hashes = @{}
    foreach ($file in Get-ChildItem -LiteralPath $bundle -Recurse -File) { $hashes[$file.FullName.Substring($bundle.Length + 1).Replace('\','/')] = Get-FileSha256 $file.FullName }
    [IO.File]::WriteAllText((Join-Path $bundle 'release-manifest.json'), (@{schema=2;releaseId=$releaseId;sourceVersion=('a'*64);personalLibraryRecovery=1;publicRelayRecovery=1;files=$hashes}|ConvertTo-Json -Depth 8))
    $options = @{DataHome=$fixture;DesktopDirectory=([IO.Directory]::CreateDirectory((Join-Path $fixture 'Desktop')).FullName);
        StartupDirectory=([IO.Directory]::CreateDirectory((Join-Path $fixture 'Startup')).FullName);GlobalKeys='Disabled'}
    $plan = New-InstallationPlan $install $bundle $null $options
    # The installed launcher looks for Git beside its supervisor, inside the retained bundle.
    $installedShell = Join-Path (Split-Path -Parent $plan.Runtime.Library) 'shell'
    if (!(Test-Path -LiteralPath (Join-Path $installedShell 'git/cmd/git.exe') -PathType Leaf)) {
        throw 'The installation plan lost the shipped Git runtime.'
    }
    $overlap = $options.Clone(); $overlap.DataDir = Join-Path $fixture 'overlap'; $overlap.ConfigDir = Join-Path $overlap.DataDir 'config'
    try { New-InstallationPlan $install $bundle $null $overlap | Out-Null; throw 'Overlapping profile accepted.' }
    catch { if ($_.Exception.Message -notlike '*need separate directories*') { throw } }
    if (Test-Path -LiteralPath $overlap.DataDir) { throw 'Rejected plan wrote user data.' }
    if (!$plan.Runtime.DesktopShortcut -or !$plan.Runtime.Startup -or $plan.Runtime.GlobalKeys) { throw 'Wrong first-install choices.' }
    Save-ShortcutPlan $plan $stage $install
    Set-InstalledProgram $install $bundle
    Set-ShortcutPlan $plan.Shortcuts $stage $false
    Write-AtomicFile (Join-Path $install 'installation.json') ([Text.Encoding]::UTF8.GetBytes(($plan.Runtime|ConvertTo-Json -Depth 8)))
    $receipt = Read-InstallationReceipt $install
    Assert-InstalledFiles $install $receipt
    Save-CardRuntimeCache $install $bundle $receipt.Package
    $cardRuntime = Join-Path $bundle 'card-runtime'
    $originalRuntime = Join-Path $fixture 'original-card-runtime'
    [IO.Directory]::Move($cardRuntime, $originalRuntime)
    Assert-InstalledFiles $install $receipt
    Assert-ReleaseIdentity $receipt.Package (Read-ReleaseManifest $bundle -VerifyFiles)
    [IO.File]::Delete((Join-Path $cardRuntime 'node/node.exe'))
    Assert-InstalledFiles $install $receipt
    Assert-ReleaseIdentity $receipt.Package (Read-ReleaseManifest $bundle -VerifyFiles)

    $archive = [IO.Compression.ZipFile]::Open((Get-CardRuntimeCache $install $receipt.Package), [IO.Compression.ZipArchiveMode]::Update)
    try {
        $entry = $archive.Entries | Where-Object { $_.FullName.Replace('\','/') -ceq 'python/python.exe' }
        $entry.Delete()
        $entry = $archive.CreateEntry('python/python.exe')
        $writer = New-Object IO.StreamWriter($entry.Open())
        try { $writer.Write('invalid repair bytes') } finally { $writer.Dispose() }
    } finally { $archive.Dispose() }
    $node = Join-Path $cardRuntime 'node/node.exe'
    $nodeHash = Get-FileSha256 $node
    $missingPython = Join-Path $cardRuntime 'python/python.exe'
    [IO.File]::Delete($missingPython)
    try { Assert-InstalledFiles $install $receipt; throw 'Damaged CARD runtime cache accepted.' }
    catch { if ($_.Exception.Message -notlike '*CARD runtime file differs from its release*') { throw } }
    if ([IO.File]::Exists($missingPython) -or (Get-FileSha256 $node) -cne $nodeHash) {
        throw 'Rejected CARD runtime repair changed the installed files.'
    }
    [IO.File]::Copy((Join-Path $originalRuntime 'python/python.exe'), $missingPython)
    Save-CardRuntimeCache $install $bundle $receipt.Package
    Write-Output 'PASS automatic CARD runtime rebuild, partial recovery and damaged archive rejection'
    $startup = Join-Path $options.StartupDirectory 'Reduction.lnk'
    $desktop = Join-Path $options.DesktopDirectory 'Reduction.lnk'
    $before = Get-FileSha256 $desktop
    [IO.File]::Delete($startup)
    $upgrade = New-InstallationPlan $install $bundle $receipt $options
    if ($upgrade.Runtime.Startup -or !$upgrade.Runtime.DesktopShortcut -or $upgrade.Runtime.InstallationId -ne $receipt.InstallationId) { throw 'Upgrade overrode the deleted startup entry or identity.' }
    $options.DesktopShortcut = 'Disabled'
    $changed = New-InstallationPlan $install $bundle $receipt $options
    $nextStage = [IO.Directory]::CreateDirectory((Join-Path $fixture 'next-stage')).FullName
    Save-ShortcutPlan $changed $nextStage $install
    Set-ShortcutPlan $changed.Shortcuts $nextStage $false
    if (Test-Path -LiteralPath $desktop) { throw 'Explicit disable did not remove the owned shortcut.' }
    Set-ShortcutPlan $changed.Shortcuts $nextStage $true
    if ((Get-FileSha256 $desktop) -cne $before) { throw 'Rollback did not restore exact shortcut bytes.' }
    [IO.File]::WriteAllText((Join-Path $install 'ReductionPet.exe'), 'bad')
    try { Assert-InstalledFiles $install $receipt; throw 'Corrupted shell accepted.' }
    catch { if ($_.Exception.Message -notlike '*differs from its release*') { throw } }
    Set-InstalledProgram $install $bundle
    Assert-InstalledFiles $install $receipt
    $shell = New-Object -ComObject WScript.Shell
    $foreign = $shell.CreateShortcut($startup); $foreign.TargetPath = Join-Path $env:WINDIR 'System32/notepad.exe'; $foreign.Save()
    try { New-InstallationPlan $install $bundle $receipt $options | Out-Null; throw 'Foreign shortcut accepted.' }
    catch { if ($_.Exception.Message -notlike '*belongs to another target*') { throw } }
    Write-Output 'PASS first installation, shortcut identity, preserved disable, exact rollback, package-bound repair and foreign shortcut rejection'

    # RP02 focused behavior: a verified same-identity cache is reused, source mismatch cannot
    # replace it, and Restore only consumes an exact, safe member set.
    $cache = Get-CardRuntimeCache $install $receipt.Package
    $sentinel = [DateTime]::SpecifyKind([DateTime]'2001-02-03T04:05:06',[DateTimeKind]::Utc)
    [IO.File]::SetLastWriteTimeUtc($cache,$sentinel)
    $cacheHash = Get-FileSha256 $cache
    Save-CardRuntimeCache $install $bundle $receipt.Package
    if ((Get-FileSha256 $cache) -cne $cacheHash -or [IO.File]::GetLastWriteTimeUtc($cache) -ne $sentinel) {
        throw 'A verified same-identity repair cache was rewritten.'
    }
    $goodMtime = [IO.File]::GetLastWriteTimeUtc($cache)
    $python = Join-Path $bundle 'card-runtime/python/python.exe'
    $pythonBytes = [IO.File]::ReadAllBytes($python)
    $node = Join-Path $bundle 'card-runtime/node/node.exe'
    $nodeBytes = [IO.File]::ReadAllBytes($node)
    $extraSource = Join-Path $bundle 'card-runtime/extra.dat'
    try {
        foreach ($kind in 'changed','missing','extra') {
            switch ($kind) {
                changed { [IO.File]::WriteAllBytes($python,[Text.Encoding]::UTF8.GetBytes('changed source')) }
                missing { [IO.File]::Delete($node) }
                extra { [IO.File]::WriteAllBytes($extraSource,[byte[]]@(8,9,10)) }
            }
            $sourceRejected = $false
            try { Read-ReleaseManifest $bundle -VerifyFiles | Out-Null } catch { $sourceRejected = $true }
            if (!$sourceRejected) { throw "Source $kind was not rejected by the full validator." }
            $saveRejected = $false
            try { Save-CardRuntimeCache $install $bundle $receipt.Package } catch { $saveRejected = $true }
            if (!$saveRejected -or (Get-FileSha256 $cache) -cne $cacheHash -or [IO.File]::GetLastWriteTimeUtc($cache) -ne $goodMtime) {
                throw "Save $kind source mismatch did not preserve the old good cache."
            }
            [IO.File]::WriteAllBytes($python,$pythonBytes)
            if (![IO.File]::Exists($node)) { [IO.File]::WriteAllBytes($node,$nodeBytes) }
            if ([IO.File]::Exists($extraSource)) { [IO.File]::Delete($extraSource) }
        }
    } finally {
        try {
            [IO.File]::WriteAllBytes($python,$pythonBytes)
            if (![IO.File]::Exists($node)) { [IO.File]::WriteAllBytes($node,$nodeBytes) }
            if ([IO.File]::Exists($extraSource)) { [IO.File]::Delete($extraSource) }
        } catch { Write-Warning "CARD runtime source restore failed: $($_.Exception.Message)" }
    }
    $focus = [IO.Directory]::CreateDirectory((Join-Path $fixture 'focus')).FullName
    $focusBundle = Join-Path $focus 'bundle'
    Copy-Item -LiteralPath $bundle -Destination $focusBundle -Recurse
    $focusInstall = [IO.Directory]::CreateDirectory((Join-Path $focus 'install')).FullName
    $focusIdentity = Read-ReleaseManifest $focusBundle -VerifyFiles
    Save-CardRuntimeCache $focusInstall $focusBundle $focusIdentity
    $focusCache = Get-CardRuntimeCache $focusInstall $focusIdentity
    $focusRuntime = Join-Path $focusBundle 'card-runtime'
    $heldRuntime = Join-Path $focus 'held-runtime'
    function Write-FocusZip([string]$Kind) {
        $names = @($hashes.Keys | Where-Object { $_ -clike 'card-runtime/*' } |
            ForEach-Object { $_.Substring('card-runtime/'.Length) } | Sort-Object)
        $temp = Join-Path $focus ('bad-' + [guid]::NewGuid().ToString('N') + '.zip')
        $zip = [IO.Compression.ZipFile]::Open($temp,[IO.Compression.ZipArchiveMode]::Create)
        try {
            foreach ($name in $names) {
                $entry = $zip.CreateEntry($name,[IO.Compression.CompressionLevel]::NoCompression)
                $stream = $entry.Open()
                try { $bytes=[IO.File]::ReadAllBytes((Join-Path $focusRuntime $name)); $stream.Write($bytes,0,$bytes.Length) }
                finally { $stream.Dispose() }
            }
            $bad = switch ($Kind) { extra { 'unexpected.dat' }; traversal { '../outside-runtime.dat' } }
            if ($bad) {
                $entry = $zip.CreateEntry($bad,[IO.Compression.CompressionLevel]::NoCompression)
                $stream = $entry.Open()
                try { $bytes=[Text.Encoding]::UTF8.GetBytes('synthetic bad extra member'); $stream.Write($bytes,0,$bytes.Length) }
                finally { $stream.Dispose() }
            }
        } finally { $zip.Dispose() }
        [IO.File]::Copy($temp,$focusCache,$true)
        Remove-Item -LiteralPath $temp -Force
    }
    foreach ($kind in 'extra','traversal') {
        Save-CardRuntimeCache $focusInstall $focusBundle $focusIdentity
        Write-FocusZip $kind
        [IO.Directory]::Move($focusRuntime,$heldRuntime)
        try {
            $restoreRejected = $false
            try { Restore-CardRuntime $focusInstall $focusBundle $focusIdentity } catch { $restoreRejected = $true }
            if (!$restoreRejected) { throw "Restore accepted a $kind repair archive." }
        } finally {
            try {
                if ([IO.Directory]::Exists($heldRuntime)) {
                    if ([IO.Directory]::Exists($focusRuntime)) { Remove-Item -LiteralPath $focusRuntime -Recurse -Force }
                    [IO.Directory]::Move($heldRuntime,$focusRuntime)
                }
            } catch { Write-Warning "CARD runtime fixture restore failed: $($_.Exception.Message)" }
        }
    }
    Write-Output 'PASS verified same-identity cache reuse, source mismatch preservation and exact safe repair member sets'

    $manifestPath = Join-Path $bundle 'release-manifest.json'
    $manifest = Get-Content -LiteralPath $manifestPath -Raw | ConvertFrom-Json
    foreach ($channel in 'internal','beta') {
        $manifest | Add-Member -Force NoteProperty channel $channel
        [IO.File]::WriteAllText($manifestPath, ($manifest | ConvertTo-Json -Depth 8))
        $channelInstall = [IO.Directory]::CreateDirectory((Join-Path $fixture "Reduction-$channel")).FullName
        $channelOptions = @{DesktopDirectory=$options.DesktopDirectory;StartupDirectory=$options.StartupDirectory}
        $channelPlan = New-InstallationPlan $channelInstall $bundle $null $channelOptions
        $runtime = $channelPlan.Runtime
        $stored = ConvertFrom-Json (ConvertTo-Json -InputObject @($channelPlan.Shortcuts) -Depth 6)
        if (@($stored | Where-Object { $null -ne $_.Before }).Count) { throw 'Absent shortcuts need a JSON null in the recovery journal.' }
        $legacy = $stored | Where-Object Kind -eq 'Startup'
        $legacy.Before = [pscustomobject]@{}
        Set-ShortcutPlan @($legacy) $stage $true
        if ($runtime.DataHome -ne "$channelInstall-profile" -or $runtime.BackendPort -ne @{internal=18782;beta=18781}[$channel] -or
            $runtime.Startup -or $runtime.GlobalKeys -or !$runtime.DesktopShortcut -or
            @($channelPlan.Shortcuts | Where-Object { [IO.Path]::GetFileName($_.Path) -ne "Reduction ($channel).lnk" }).Count) {
            throw "Wrong first-install defaults for $channel."
        }
        try { New-InstallationPlan $install $bundle $receipt $options | Out-Null; throw 'Cross-channel update accepted.' }
        catch { if ($_.Exception.Message -notlike '*different release channel*') { throw } }
    }
    Write-Output 'PASS internal and beta use separate libraries, backend ports and shortcuts'
} finally {
    $resolved = (Resolve-Path -LiteralPath $fixture).Path
    if ([IO.Path]::GetDirectoryName($resolved) -ne [IO.Path]::GetTempPath().TrimEnd('\') -or [IO.Path]::GetFileName($resolved) -notmatch '^reduction-install-check-[a-f0-9-]{36}$') { throw 'Unexpected fixture path.' }
    try { Remove-Item -LiteralPath $resolved -Recurse -Force }
    catch { Write-Warning "Installation fixture cleanup failed: $($_.Exception.Message)" }
}
