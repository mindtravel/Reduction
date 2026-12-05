[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$PreviousPackage,
    [string]$Package,
    [string]$BetaPackage,
    [string]$ScratchRoot = 'D:/Reduction-review',
    [switch]$PrepareOnly
)
$ErrorActionPreference = 'Stop'
if (!$PrepareOnly -and !$Package) { throw 'Supply the sealed upgrade candidate.' }
$scratch = (Resolve-Path -LiteralPath $ScratchRoot).ProviderPath
$root = [IO.Directory]::CreateDirectory((Join-Path $scratch ('settings-upgrade-' + [guid]::NewGuid().ToString('N').Substring(0,8)))).FullName
Write-Output "Settings upgrade fixture: $root"
$install = Join-Path $root 'install'
$homeDir = [IO.Directory]::CreateDirectory((Join-Path $root 'home')).FullName
$dataDir = [IO.Directory]::CreateDirectory((Join-Path $root 'data')).FullName
$configDir = [IO.Directory]::CreateDirectory((Join-Path $root 'config')).FullName
$desktopDir = [IO.Directory]::CreateDirectory((Join-Path $root 'desktop')).FullName
$startupDir = [IO.Directory]::CreateDirectory((Join-Path $root 'startup')).FullName
$workA = [IO.Directory]::CreateDirectory((Join-Path $root 'project-a')).FullName
$workB = [IO.Directory]::CreateDirectory((Join-Path $root 'project-b')).FullName
$pending = Join-Path $install '.activation-recovery'
$launcher = Join-Path $install 'start-windows.ps1'
$legacyRuntime = Join-Path $install 'windows-runtime.json'
$installationReceipt = Join-Path $install 'installation.json'
$legacySettings = Join-Path $configDir 'settings.json'
$keyFile = Join-Path $configDir 'settings-key.v1'
$database = Join-Path $dataDir 'personal.sqlite3'
$receiptPath = Join-Path $root 'settings-upgrade-receipt.json'
$receipt = [ordered]@{state='running';started=(Get-Date -Format o);scope='synthetic settings, data and private shortcuts through sealed Windows package installers';checks=[ordered]@{}}
function Record([string]$Name, $Details = $true) {
    $receipt.checks[$Name] = $Details
    [IO.File]::WriteAllText($receiptPath,($receipt | ConvertTo-Json -Depth 9),[Text.UTF8Encoding]::new($false))
}
function Read-Json([string]$File) { Get-Content -Raw -LiteralPath $File -Encoding UTF8 | ConvertFrom-Json }
function Hash-File([string]$File) { (Get-FileHash -Algorithm SHA256 -LiteralPath $File).Hash.ToLowerInvariant() }
function Assert-True([bool]$Passed,[string]$Label) { if (!$Passed) { throw "Failed check: $Label" } }
function New-TestKey { 'reduction-settings-fixture-' + [guid]::NewGuid().ToString('N') }
function Capture-Files([string[]]$Paths) {
    $fingerprints = @{}
    foreach ($p in $Paths) { $fingerprints[$p] = @{hash=(Hash-File $p);acl=(Get-Acl -LiteralPath $p).Sddl} }
    return $fingerprints
}
function Assert-Files($Fingerprints) {
    foreach ($p in $Fingerprints.Keys) {
        Assert-True ((Hash-File $p) -eq $Fingerprints[$p].hash) ('unchanged file ' + [IO.Path]::GetFileName($p))
        Assert-True ((Get-Acl -LiteralPath $p).Sddl -eq $Fingerprints[$p].acl) ('unchanged ACL ' + [IO.Path]::GetFileName($p))
    }
}
function Create-TestLink([string]$Name,[bool]$Panel) {
    $directory = if ($Panel) { $desktopDir } else { $startupDir }
    $file = Join-Path $directory $Name
    $link = (New-Object -ComObject WScript.Shell).CreateShortcut($file)
    $link.TargetPath = Join-Path $env:WINDIR 'System32/wscript.exe'
    $link.Arguments = '"' + (Join-Path $install 'Reduction.vbs') + '"' + $(if ($Panel) {' panel'} else {''})
    $link.WorkingDirectory = $install
    $link.IconLocation = Join-Path $install 'reduction.ico'
    $link.Description = 'Synthetic shortcut restored through settings upgrade'
    $link.Save()
    return $file
}
$listener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback,0)
$listener.Start()
$port = $listener.LocalEndpoint.Port
$listener.Stop()
$url = "http://127.0.0.1:$port"
function Call-Bridge([string]$Method,[object[]]$Arguments) {
    $bytes = [Text.Encoding]::UTF8.GetBytes((ConvertTo-Json -InputObject $Arguments -Depth 18 -Compress))
    (Invoke-RestMethod -Uri "$url/bridge/$Method" -Method Post -Headers @{'X-Reduction'='1'} -Body $bytes -ContentType 'application/json' -TimeoutSec 15).result
}
function Load-Settings { (Call-Bridge 'loadSettings' @()) | ConvertFrom-Json }
function Save-Settings($Original,$Settings,[bool]$Legacy) {
    $form = if ($Legacy) { $Settings } else { @{original=$Original;settings=$Settings} }
    Assert-True (Call-Bridge 'saveSettings' @((ConvertTo-Json -InputObject $form -Depth 15 -Compress))) 'settings bridge accepted fixture'
}
function Assert-Settings($Actual,$Expected,[bool]$Legacy = $false) {
    foreach ($property in 'apiKey','assistantName','wakePhrase','voice','autoSpeak','calculatorEnabled','webSearchEnabled','opencodeEnabled','opencodeWriteEnabled','headsetMicEnabled','bargeInEnabled') {
        Assert-True ($Actual.$property -ceq $Expected.$property) ('preserved settings field ' + $property)
    }
    if ($Legacy) { Assert-True ($Actual.pcProject -ceq $Expected.pcProject) 'legacy runtime retains original project setting' }
    else { Assert-True (!($Actual.PSObject.Properties.Name -contains 'pcProject')) 'upgraded runtime omits retired default project setting' }
    Assert-True (@($Actual.agentDirectories).Count -eq 2) 'agent directory count'
    for ($i=0; $i -lt 2; $i++) {
        foreach ($field in 'projectId','path','writable') {
            Assert-True ($Actual.agentDirectories[$i].$field -ceq $Expected.agentDirectories[$i].$field) ('agent directory ' + $i + ' ' + $field)
        }
    }
    foreach ($role in 'assistant','chief','staff') {
        Assert-True ($Actual.roleModels.$role.plugin -ceq $Expected.roleModels.$role.plugin) ('profile ' + $role)
        foreach ($field in 'key','model','baseUrl') {
            Assert-True ($Actual.roleModels.$role.deepseek.$field -ceq $Expected.roleModels.$role.deepseek.$field) ('role setting ' + $role + '/' + $field)
        }
    }
}
function Assert-Serving([string]$Release,[string]$Jar) {
    $actual = Invoke-RestMethod -Uri "$url/runtime-identity.json" -TimeoutSec 8
    Assert-True ($actual.releaseId -ceq $Release -and $actual.desktopJarSha256 -ceq $Jar) 'actual serving release and JAR'
}
function Inspect-Database([string]$File,$SecretValues) {
    $json = ConvertTo-Json -InputObject @($SecretValues) -Compress
    $info = $json | & $python -I -B -X utf8 $probe $File
    if ($LASTEXITCODE -ne 0) { throw 'Could not validate the synthetic SQLite database.' }
    return $info | ConvertFrom-Json
}
function Copy-Library([string]$From,[string]$To) {
    & $python -I -B -X utf8 $probe $From $To
    if ($LASTEXITCODE -ne 0) { throw 'Could not clone the isolated SQLite library.' }
}
. (Join-Path $PSScriptRoot 'package-input.ps1')
$previousZip = (Resolve-Path -LiteralPath $PreviousPackage).ProviderPath
$old = Open-ContractPackage $previousZip (Join-Path $root 'old')
$oldManifest = Read-Json (Join-Path $old 'bundle/release-manifest.json')
Assert-True ($oldManifest.releaseId -like '1.0.129-*') 'actual installed 1.0.129 baseline'
$oldJar = $oldManifest.files.'lib/desktop.jar'
$receipt.previous = [ordered]@{releaseId=$oldManifest.releaseId;zipSha256=(Hash-File $previousZip);jarSha256=$oldJar}
$python = Join-Path $old 'bundle/card-runtime/python/python.exe'
$probe = Join-Path $root 'probe_db.py'
[IO.File]::WriteAllText($probe,@'
import json, sqlite3, sys
from pathlib import Path
p = Path(sys.argv[1])
if len(sys.argv) == 3:
    with sqlite3.connect(p.as_uri() + '?mode=ro', uri=True) as db, sqlite3.connect(sys.argv[2]) as target:
        db.backup(target)
    raise SystemExit(0)
needles = [v.encode() for v in json.load(sys.stdin)]
with sqlite3.connect(p.as_uri() + '?mode=ro', uri=True) as db:
    assert db.execute('pragma integrity_check').fetchone() == ('ok',)
    library = db.execute('select id from personal_library').fetchone()[0]
    device = db.execute("select count(*) from content_parts where kind='device' and id='settings.device.v1'").fetchone()[0]
    portable = db.execute("select count(*) from content_parts where kind='setting' and id='preferences'").fetchone()[0]
    card = db.execute("select count(*) from records where kind='card' and deleted=0").fetchone()[0]
files = [q for q in (p, Path(str(p)+'-wal')) if q.is_file()]
plaintext = any(any(needle in q.read_bytes() for needle in needles) for q in files)
print(json.dumps(dict(library=library,device=device,portable=portable,cards=card,plaintext=plaintext)))
'@,[Text.UTF8Encoding]::new($false))
$legacyOptions = @{InstallDir=$install;DataHome=$homeDir;ConfigDir=$configDir;DataDir=$dataDir;BackendPort=$port;BackendOnly=$true}
try {
    & (Join-Path $old 'install-package.ps1') @legacyOptions
    Assert-Serving $oldManifest.releaseId $oldJar
    Assert-True ((Test-Path -LiteralPath $legacyRuntime) -and !(Test-Path -LiteralPath $installationReceipt)) 'original runtime metadata format'
    $original = Load-Settings
    $settings = $original | ConvertTo-Json -Depth 15 | ConvertFrom-Json
    $settings.apiKey = New-TestKey
    $secrets = @($settings.apiKey)
    $settings.assistantName = 'QA settings from 129'
    $settings.wakePhrase = 'Hello QA Migration'
    $settings.voice = 'tide'
    $settings.autoSpeak = !$original.autoSpeak
    $settings.calculatorEnabled = !$original.calculatorEnabled
    $settings.webSearchEnabled = !$original.webSearchEnabled
    $settings.headsetMicEnabled = !$original.headsetMicEnabled
    $settings.bargeInEnabled = !$original.bargeInEnabled
    $settings.opencodeEnabled = $true
    $settings.opencodeWriteEnabled = $true
    $settings.pcProject = 'qa-legacy-project'
    $settings.agentDirectories = @(@{projectId='qa-read';path=$workA;writable=$false},@{projectId='qa-write';path=$workB;writable=$true})
    foreach ($role in 'assistant','chief','staff') {
        $p = $settings.roleModels.$role
        $p.plugin = 'deepseek'
        $p.deepseek.key = New-TestKey
        $p.deepseek.model = 'qa-settings-' + $role
        $p.deepseek.baseUrl = "https://$role.settings-fixture.invalid/v1"
        $secrets += $p.deepseek.key
    }
    Save-Settings $original $settings $true
    $baseline = Load-Settings
    Assert-Settings $baseline $settings $true
    Assert-True (Call-Bridge 'saveCard' @('settings-upgrade/fixture','settings upgrade','synthetic card retained through upgrade')) 'source card available'
    $oldDb = Inspect-Database $database $secrets
    Assert-True ($oldDb.device -eq 0 -and $oldDb.cards -eq 1 -and !$oldDb.plaintext) 'baseline legacy preferences and library'
    $links = @((Create-TestLink 'Reduction.lnk' $true),(Create-TestLink 'Reduction.lnk' $false))
    $legacyOriginal = Capture-Files @($legacySettings,$legacyRuntime)
    $previousProgram = Capture-Files @((Join-Path $install 'Reduction.vbs'),$launcher,(Join-Path $install 'ReductionPet.exe'))
    $shortcutOriginal = Capture-Files $links
    Record 'sealed129SettingsSavedAndReadBack' $true
    Record 'legacyRuntimeAndPrivateShortcuts' $true
    if ($PrepareOnly) {
        $receipt.state='prepared'; $receipt.finished=Get-Date -Format o; Record 'baselineOnly' $true
        return
    }
    $nextZip = (Resolve-Path -LiteralPath $Package).ProviderPath
    $next = Open-ContractPackage $nextZip (Join-Path $root 'candidate')
    $nextManifest = Read-Json (Join-Path $next 'bundle/release-manifest.json')
    $nextJar = $nextManifest.files.'lib/desktop.jar'
    $receipt.candidate = [ordered]@{releaseId=$nextManifest.releaseId;zipSha256=(Hash-File $nextZip);jarSha256=$nextJar}
    Assert-True ($nextManifest.releaseId -ne $oldManifest.releaseId) 'different candidate release'
    Assert-True (!$nextManifest.channel -or $nextManifest.channel -eq 'stable') 'stable profile and candidate channel agree'
    $candidate = Join-Path $next 'install-package.ps1'
    $options = @{InstallDir=$install;BackendOnly=$true;DesktopDirectory=$desktopDir;StartupDirectory=$startupDir;GlobalKeys='Disabled'}
    $badConfig = [IO.Directory]::CreateDirectory((Join-Path $root 'invalid-config')).FullName
    $badData = [IO.Directory]::CreateDirectory((Join-Path $root 'invalid-data')).FullName
    $badJournal = [IO.Directory]::CreateDirectory((Join-Path $root 'invalid-journal')).FullName
    $badFile = Join-Path $badConfig 'settings.json'
    [IO.File]::WriteAllText($badFile,'{"apiKey":12,"opencodeEnabled":true}',[Text.UTF8Encoding]::new($false))
    $badSignature = Capture-Files @($badFile)
    $badDb = Join-Path $badData 'personal.sqlite3'
    Copy-Library $database $badDb
    $nextJava = Join-Path $next 'bundle/java/bin/java.exe'
    $migrationClass = 'com.mindtravel.reduction.desktop.DesktopSettingsMigration'
    $classPath = Join-Path $next 'bundle/lib/*'
    & $nextJava -cp $classPath com.mindtravel.reduction.desktop.WindowsLibraryRecovery prepare $badDb $badJournal ([guid]::NewGuid().ToString())
    Assert-True ($LASTEXITCODE -eq 0 -and (Test-Path -LiteralPath (Join-Path $badJournal 'personal-library.json'))) 'invalid-source test has a verified personal checkpoint'
    $diagnostic = & $nextJava -cp $classPath $migrationClass convert $badConfig $badData $badJournal 2>&1
    Assert-True ($LASTEXITCODE -eq 1 -and ($diagnostic -join ' ') -notmatch 'ClassNotFoundException|Could not find or load main class') 'invalid legacy settings rejected by the installer migration program'
    Assert-Files $badSignature
    $invalidDb = Inspect-Database $badDb $secrets
    Assert-True ($invalidDb.library -eq $oldDb.library -and $invalidDb.device -eq 0 -and !$invalidDb.plaintext -and !(Test-Path -LiteralPath (Join-Path $badConfig 'settings-key.v1'))) 'failed conversion left no device settings/key and preserved the old file'
    Record 'invalidLegacyFileRejectedWithoutConversionSideEffects' $true
    if ($BetaPackage) {
        $betaZip = (Resolve-Path -LiteralPath $BetaPackage).ProviderPath
        $beta = Open-ContractPackage $betaZip (Join-Path $root 'beta-package')
        $betaManifest = Read-Json (Join-Path $beta 'bundle/release-manifest.json')
        $betaJar = $betaManifest.files.'lib/desktop.jar'
        Assert-True ($betaManifest.channel -ceq 'beta' -and $betaManifest.sourceVersion -ceq $nextManifest.sourceVersion -and $betaJar -ceq $nextJar) 'beta and private stable package use identical frozen source and JAR'
        $receipt.beta = [ordered]@{releaseId=$betaManifest.releaseId;zipSha256=(Hash-File $betaZip);jarSha256=$betaJar}
        $betaInstaller = Join-Path $beta 'install-package.ps1'
        $excluded = $false
        try { & $betaInstaller @options }
        catch {
            if ($_.Exception.Message -notlike '*different release channel*') { throw }
            $excluded = $true
        }
        Assert-True $excluded 'beta refused ownership of the original stable installation'
        Assert-Serving $oldManifest.releaseId $oldJar
        Assert-Settings (Load-Settings) $baseline $true
        Assert-Files $legacyOriginal
        Assert-Files $previousProgram
        Assert-Files $shortcutOriginal
        Assert-True (!(Test-Path -LiteralPath $pending) -and !(Test-Path -LiteralPath $installationReceipt) -and !(Test-Path -LiteralPath $keyFile)) 'beta channel refusal did not activate or convert the old profile'
        Record 'betaRefusedInPlaceStableUpgrade' $true
        $betaHome = [IO.Directory]::CreateDirectory((Join-Path $root 'beta-home')).FullName
        $betaConfig = [IO.Directory]::CreateDirectory((Join-Path $root 'beta-config')).FullName
        $betaData = [IO.Directory]::CreateDirectory((Join-Path $root 'beta-data')).FullName
        $betaDb = Join-Path $betaData 'personal.sqlite3'
        $betaOldFile = Join-Path $betaConfig 'settings.json'
        $betaInstall = Join-Path $root 'beta-install'
        [IO.File]::Copy($legacySettings,$betaOldFile)
        $betaLegacy = Capture-Files @($betaOldFile)
        Copy-Library $database $betaDb
        $betaSocket = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback,0)
        $betaSocket.Start()
        $betaPort = $betaSocket.LocalEndpoint.Port
        $betaSocket.Stop()
        $betaOptions = @{InstallDir=$betaInstall;DataHome=$betaHome;ConfigDir=$betaConfig;DataDir=$betaData;BackendPort=$betaPort;
            BackendOnly=$true;DesktopDirectory=$desktopDir;StartupDirectory=$startupDir;DesktopShortcut='Disabled';Startup='Disabled';GlobalKeys='Disabled'}
        try {
            & $betaInstaller @betaOptions
            & {
                $url = "http://127.0.0.1:$betaPort"
                Assert-Serving $betaManifest.releaseId $betaJar
                Assert-Settings (Load-Settings) $baseline
            }
            Assert-Serving $oldManifest.releaseId $oldJar
            Assert-Files $legacyOriginal
            Assert-Files $betaLegacy
            $betaStored = Inspect-Database $betaDb $secrets
            Assert-True ($betaStored.library -eq $oldDb.library -and $betaStored.device -gt 0 -and !$betaStored.plaintext) 'beta isolated copy imported intact settings'
            Record 'separatelyInstalledBetaImportedACopyAndLeftStableServing' $true
        } finally {
            try {
                $betaLauncher = Join-Path $betaInstall 'start-windows.ps1'
                if (Test-Path -LiteralPath $betaLauncher) { & $betaLauncher -InstallDir $betaInstall -Stop }
            } catch { Write-Warning "Settings beta launcher cleanup failed: $($_.Exception.Message)" }
        }
    }
    $fault = @{hit=$false}
    & {
        function Get-CimInstance {
            [CmdletBinding()]
            param([Parameter(Position=0)][string]$ClassName,[string]$Filter)
            if (!$fault.hit -and $Filter -eq "Name='java.exe'" -and (Test-Path -LiteralPath (Join-Path $pending 'transaction.json'))) {
                $journal = Read-Json (Join-Path $pending 'transaction.json')
                if ($journal.phase -eq 'Verifying') {
                    $fault.hit = $true
                    Assert-Serving $nextManifest.releaseId $nextJar
                    Assert-Settings (Load-Settings) $baseline
                    Assert-Files $legacyOriginal
                    $device = Inspect-Database $database $secrets
                    Assert-True ($device.library -eq $oldDb.library -and $device.device -gt 0 -and $device.portable -gt 0 -and !$device.plaintext) 'new encrypted device and portable preferences before rollback'
                    Assert-True ([IO.File]::ReadAllText($keyFile).StartsWith('dpapi:')) 'DPAPI wrapping key'
                    $fault.keyHash = Hash-File $keyFile
                    $fault.copies = (Read-Json (Join-Path $pending 'personal-library.json')).copies
                    throw 'Fixture settings rollback after successful conversion'
                }
            }
            CimCmdlets\Get-CimInstance @PSBoundParameters
        }
        $rolledBack = $false
        try { & $candidate @options }
        catch {
            if ($_.Exception.Message -notlike '*Fixture settings rollback after successful conversion*') { throw }
            $rolledBack = $true
        }
        Assert-True ($fault.hit -and $rolledBack) 'genuine candidate startup and failure injection'
    }
    Assert-Serving $oldManifest.releaseId $oldJar
    Assert-Settings (Load-Settings) $baseline $true
    Assert-Files $legacyOriginal
    Assert-Files $previousProgram
    Assert-Files $shortcutOriginal
    Assert-True (!(Test-Path -LiteralPath $pending) -and !(Test-Path -LiteralPath $installationReceipt) -and !(Test-Path -LiteralPath $keyFile)) 'rollback original installation and owned migration-key cleanup'
    $resumedDb = Inspect-Database $database $secrets
    Assert-True ($resumedDb.library -eq $oldDb.library -and $resumedDb.cards -eq 1 -and $resumedDb.device -eq 0 -and !$resumedDb.plaintext) 'original SQLite restored'
    $archive = (Resolve-Path -LiteralPath $fault.copies).ProviderPath
    Assert-True ($archive.StartsWith((Join-Path $dataDir 'personal-library-recovery') + [IO.Path]::DirectorySeparatorChar,[StringComparison]::OrdinalIgnoreCase)) 'failed candidate archive is under the isolated profile'
    $failedGenerations = @(Get-ChildItem -LiteralPath $archive -File -Filter 'candidate-*.sqlite3')
    Assert-True ($failedGenerations.Count -ge 1 -and (Hash-File (Join-Path $archive 'settings-key.v1')) -eq $fault.keyHash) 'matching DPAPI-wrapped key retained with failed candidate generation'
    $retainedDb = Inspect-Database $failedGenerations[0].FullName $secrets
    Assert-True ($retainedDb.device -gt 0 -and !$retainedDb.plaintext) 'retained failed candidate credentials remain encrypted'
    Record 'failedActivationRestored129RuntimeSettingsProgramShortcutsAndLibrary' $true
    & $candidate @options
    Assert-Serving $nextManifest.releaseId $nextJar
    Assert-Settings (Load-Settings) $baseline
    Assert-Files $legacyOriginal
    Assert-Files $shortcutOriginal
    $installed = Read-Json $installationReceipt
    Assert-True ($installed.ConfigDir -ieq $configDir -and $installed.DataDir -ieq $dataDir -and $installed.DataHome -ieq $homeDir -and $installed.BackendPort -eq $port) 'legacy settings, home, data paths and backend port retained'
    Assert-True ($installed.DesktopShortcut -and $installed.Startup) 'valid existing desktop and startup shortcuts adopted'
    $convertedDb = Inspect-Database $database $secrets
    Assert-True ($convertedDb.library -eq $oldDb.library -and $convertedDb.cards -eq 1 -and $convertedDb.device -gt 0 -and $convertedDb.portable -gt 0 -and !$convertedDb.plaintext) 'encrypted settings and portable choices are live'
    Assert-True ([IO.File]::ReadAllText($keyFile).StartsWith('dpapi:')) 'DPAPI wrapper on successful conversion'
    Record 'retryPerformedSuccessfulInPlaceUpgradeWithEncryptedSettings' $true
    $keyFingerprint = Hash-File $keyFile
    $newOriginal = Load-Settings
    $revised = $newOriginal | ConvertTo-Json -Depth 15 | ConvertFrom-Json
    $revised.assistantName = 'QA settings after conversion'
    Save-Settings $newOriginal $revised $false
    Assert-Settings (Load-Settings) $revised
    & $candidate @options
    Assert-Serving $nextManifest.releaseId $nextJar
    Assert-Settings (Load-Settings) $revised
    Assert-Files $legacyOriginal
    Assert-Files $shortcutOriginal
    Assert-True ((Hash-File $keyFile) -eq $keyFingerprint -and !(Test-Path -LiteralPath $pending)) 'retry preserves DPAPI key and newer preferences'
    $repeatDb = Inspect-Database $database $secrets
    Assert-True ($repeatDb.library -eq $oldDb.library -and !$repeatDb.plaintext) 'no plaintext synthetic credentials after repeated installation'
    $receipt.state='passed'; $receipt.finished=Get-Date -Format o; Record 'repeatActivationDoesNotReimportLegacySettings' $true
    Write-Output 'PASS sealed 1.0.129 settings, in-place activation rollback, encrypted retry, private shortcut preservation and repeat upgrade'
} catch {
    $failure = $_
    $receipt.state='failed'; $receipt.finished=Get-Date -Format o; Record 'errorClass' $_.Exception.GetType().Name
    throw
} finally {
    try { if (Test-Path -LiteralPath $launcher) { & $launcher -InstallDir $install -Stop } }
    catch { Write-Warning "Settings upgrade launcher cleanup failed: $($_.Exception.Message)" }
    Write-PendingRecovery $install $failure
}
