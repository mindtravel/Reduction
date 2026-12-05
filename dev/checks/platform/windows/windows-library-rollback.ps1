[CmdletBinding()]
param([Parameter(Mandatory)][string]$PreviousPackage, [Parameter(Mandatory)][string]$Package, [string]$InstallerSource, [string]$ExtractedPackage)
$ErrorActionPreference = 'Stop'
$root = [IO.Directory]::CreateDirectory((Join-Path $env:TEMP ('rl-' + [guid]::NewGuid().ToString('N').Substring(0,8)))).FullName
Write-Output "Personal library contract fixture: $root"
$old = Join-Path $root 'old'
$next = Join-Path $root 'new'
$install = Join-Path $root 'install'
$fixtureHome = [IO.Directory]::CreateDirectory((Join-Path $root 'home')).FullName
$data = [IO.Directory]::CreateDirectory((Join-Path $root 'data')).FullName
$config = Join-Path $root 'config'
$db = Join-Path $data 'personal.sqlite3'
$pending = Join-Path $install '.activation-recovery'
$launcher = Join-Path $install 'start-windows.ps1'
Add-Type -AssemblyName System.IO.Compression.FileSystem
$previousZip = (Resolve-Path -LiteralPath $PreviousPackage).ProviderPath
$nextZip = (Resolve-Path -LiteralPath $Package).ProviderPath
$sharedArchive = $previousZip -eq $nextZip -and !$InstallerSource
if ($ExtractedPackage -and !$sharedArchive) { throw 'Shared input requires the same immutable package without overrides.' }
. (Join-Path $PSScriptRoot 'package-input.ps1')
$old = Open-ContractPackage $previousZip $old $ExtractedPackage
if ($sharedArchive) { $next = $old }
# The same immutable candidate is installed twice; only its installed copies and data are mutated.
if (!$sharedArchive) { [IO.Compression.ZipFile]::ExtractToDirectory($nextZip,$next) }
if ($InstallerSource) { Copy-Item -LiteralPath $InstallerSource -Destination (Join-Path $next 'install-package.ps1') -Force }
$oldManifest = Get-Content -Raw -Encoding UTF8 -LiteralPath (Join-Path $old 'bundle/release-manifest.json') | ConvertFrom-Json
$newManifest = Get-Content -Raw -Encoding UTF8 -LiteralPath (Join-Path $next 'bundle/release-manifest.json') | ConvertFrom-Json
if ($oldManifest.schema -ne 2 -or $newManifest.schema -ne 2 -or $newManifest.personalLibraryRecovery -ne 1) { throw 'Supply two schema-2 Windows packages with current-schema library recovery.' }
$python = Join-Path $old 'bundle/card-runtime/python/python.exe'
$probe = Join-Path $root 'read.py'
$source = @'
import base64, hashlib, json, sqlite3, sys
from pathlib import Path
with sqlite3.connect(Path(sys.argv[1]).as_uri()+"?mode=ro",uri=True) as db:
    assert db.execute("pragma integrity_check").fetchone() == ("ok",)
    cid = sys.argv[2]
    body = "".join(row[0] for row in db.execute("select body from content_parts where kind='card' and id=? order by part",(cid,)))
    refs = []
    for aid, name, expected in db.execute("select id,filename,hash from attachments where owner_kind='card' and owner_id=? order by position",(cid,)):
        digest = hashlib.sha256()
        length = 0
        for (part,) in db.execute("select encoded from original_parts where hash=? order by part",(expected,)):
            content = base64.b64decode(part,validate=True)
            length += len(content)
            digest.update(content)
        assert digest.hexdigest() == expected and db.execute("select size from originals where hash=?",(expected,)).fetchone() == (length,)
        refs.append(dict(id=aid,name=name,sha=expected,size=length))
    print(json.dumps(dict(schema=db.execute("pragma user_version").fetchone()[0],library=db.execute("select id from personal_library").fetchone()[0],body=body,refs=refs)))
'@
[IO.File]::WriteAllText($probe,$source,[Text.UTF8Encoding]::new($false))
function Read-Library([string]$Database, [string]$Id) {
    $result = & $python -I -B -X utf8 $probe $Database $Id
    if ($LASTEXITCODE -ne 0) { throw 'Could not verify the synthetic cards and original bytes.' }
    $result | ConvertFrom-Json
}
$free = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback,0)
$free.Start()
$port = $free.LocalEndpoint.Port
$free.Stop()
$url = "http://127.0.0.1:$port"
$options = @{InstallDir=$install; DataHome=$fixtureHome; DataDir=$data; ConfigDir=$config; BackendPort=$port; BackendOnly=$true;DesktopShortcut='Disabled';Startup='Disabled';GlobalKeys='Disabled'}
function Call-Card([string]$Method,[object[]]$Values) {
    $payload = [Text.Encoding]::UTF8.GetBytes((ConvertTo-Json -InputObject $Values -Depth 4 -Compress))
    (Invoke-RestMethod -Method Post -Uri "$url/bridge/$Method" -Headers @{'X-Reduction'='1'} -ContentType 'application/json' -Body $payload -TimeoutSec 15).result
}
function Test-SourceReceiptProtocol {
    # A same-package rollback run must exercise the current writer, including the initial seed.
    if ($previousZip -eq $nextZip) { return $true }
    $sourceJar = [IO.Compression.ZipFile]::OpenRead((Join-Path $old 'bundle/lib/desktop.jar'))
    try {
        $entry = $sourceJar.GetEntry('js/core/bridge-contract.js')
        if (!$entry) { return $false }
        $reader = [IO.StreamReader]::new($entry.Open())
        try { return $reader.ReadToEnd() -match '(?m)^\s*submitCardWrite\s*:' } finally { $reader.Dispose() }
    } finally { $sourceJar.Dispose() }
}
function Get-CardId {
    $items = (Call-Card 'listCards' @()) | ConvertFrom-Json
    $found = @($items | Where-Object name -eq 'rollback/fixture')
    if ($found.Count -ne 1) { throw 'The stable synthetic card is missing.' }
    $found[0].id
}
function Bytes-Hash([byte[]]$Bytes) {
    $sha = [Security.Cryptography.SHA256]::Create()
    try { [BitConverter]::ToString($sha.ComputeHash($Bytes)).Replace('-','').ToLowerInvariant() } finally { $sha.Dispose() }
}
function Assert-Original([int]$Version) {
    $live = Read-Library $db $id
    if ($live.schema -ne $Version -or $live.library -ne $baseline.library -or (Get-CardId) -ne $id -or
        (Call-Card 'readCard' @($id)) -notlike '*original-body*' -or @($live.refs).Count -ne 1 -or
        $live.refs[0].id -ne $baseline.refs[0].id -or $live.refs[0].sha -ne $expectedSha) { throw 'Original IDs, document or attachment mount changed.' }
    $client = [Net.WebClient]::new()
    try { $downloaded = $client.DownloadData("$url/card-media/file/" + $live.refs[0].id) } finally { $client.Dispose() }
    if ((Bytes-Hash $downloaded) -ne $expectedSha) { throw 'The restored application could not read the original attachment.' }
}
try {
    & (Join-Path $old 'install-package.ps1') @options
    if (Test-SourceReceiptProtocol) {
        $write = @{ action='create'; path='rollback/fixture'; purpose='test'; content='original-body'; scope=(Call-Card 'cardWriteScope' @()); operationId=([guid]::NewGuid()).ToString() }
        $receipt = (Call-Card 'submitCardWrite' @((ConvertTo-Json -InputObject $write -Compress))) | ConvertFrom-Json
        if ($receipt.status -ne 'created' -or $receipt.cardId -cne (Get-CardId)) { throw 'The synthetic card was not created by the source package.' }
    } else {
        # Only a distinct historical archive whose bundled contract predates write receipts uses this seed.
        if (!(Call-Card 'saveCard' @('rollback/fixture','test','original-body'))) { throw 'The historical source card was not saved.' }
    }
    $id = Get-CardId
    $original = [byte[]]::new(98311)
    [Random]::new(6).NextBytes($original)
    $expectedSha = Bytes-Hash $original
    if (!(Call-Card 'attachCardFile' @($id,'old.bin',[Convert]::ToBase64String($original)))) { throw 'Original attachment failed.' }
    $baseline = Read-Library $db $id
    Assert-Original 3
    $fault = @{hit=$false}
    $savedProof = Join-Path $root 'known-good-before.sqlite3'
    $savedReceipt = Join-Path $root 'known-good-receipt.json'
    $installer = Join-Path $next 'install-package.ps1'
    & {
        function Get-CimInstance {
            [CmdletBinding()]
            param([Parameter(Position=0)][string]$ClassName,[string]$Filter)
            if (!$fault.hit -and $Filter -eq "Name='java.exe'" -and (Test-Path -LiteralPath (Join-Path $pending 'personal-library.json'))) {
                $active = Get-Content -Raw -LiteralPath (Join-Path $pending 'transaction.json') | ConvertFrom-Json
                if ($active.phase -eq 'Verifying') {
                    $running = Invoke-RestMethod -Uri "$url/runtime-identity.json" -TimeoutSec 5
                    if ($running.releaseId -ne $newManifest.releaseId) { throw 'Unexpected candidate identity.' }
                    $fault.hit = $true
                    Assert-Original 3
                    $receipt = Get-Content -Raw -LiteralPath (Join-Path $pending 'personal-library.json') | ConvertFrom-Json
                    $fault.copies = $receipt.copies
                    $before = Join-Path $receipt.copies 'before.sqlite3'
                    $saved = Read-Library $before $id
                    if ($saved.schema -ne 3 -or $saved.refs[0].sha -ne $expectedSha) { throw 'Missing verified current-schema snapshot.' }
                    $snapshot = (Call-Card 'cardEditorSnapshot' @($id)) | ConvertFrom-Json
                    $write = @{ action='save'; cardId=$id; content='forward-only-body'; purpose='test'; scope=$snapshot.scope; revision=$snapshot.revision; operationId=([guid]::NewGuid()).ToString() }
                    $receipt = (Call-Card 'submitCardWrite' @((ConvertTo-Json -InputObject $write -Compress))) | ConvertFrom-Json
                    if ($receipt.status -ne 'saved' -or
                        !(Call-Card 'attachCardFile' @($id,'new.bin',[Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes('forward-original'))))) {
                        throw 'Candidate edits failed.'
                    }
                    $fault.after = Read-Library $db $id
                    Copy-Item -LiteralPath $before -Destination $savedProof
                    Move-Item -LiteralPath (Join-Path $pending 'personal-library.json') -Destination $savedReceipt
                    [IO.File]::WriteAllBytes($before,[byte[]]@(1,2,3))
                    throw 'Fixture: activation interrupted after candidate writes'
                }
            }
            CimCmdlets\Get-CimInstance @PSBoundParameters
        }
        $blocked = $false
        try { & $installer @options }
        catch { if ("$_" -notlike '*Recovery remains pending*') { throw }; $blocked = $true }
        if (!$blocked -or !$fault.hit) { throw 'A damaged original checkpoint was accepted.' }
    }
    $stillLive = Read-Library $db $id
    if ($stillLive.schema -ne 3 -or $stillLive.body -notlike '*forward-only-body*' -or @($stillLive.refs).Count -ne 2) { throw 'Unverified restore destroyed candidate edits.' }
    Move-Item -LiteralPath $savedReceipt -Destination (Join-Path $pending 'personal-library.json')
    $refused = $false
    try { & $installer -InstallDir $install -Recover }
    catch { if ("$_" -notlike '*personal library restore failed*') { throw }; $refused = $true }
    if (!$refused -or (Read-Library $db $id).schema -ne 3) { throw 'A corrupt original snapshot changed the candidate data.' }
    Copy-Item -LiteralPath $savedProof -Destination (Join-Path $fault.copies 'before.sqlite3') -Force
    & $installer -InstallDir $install -Recover
    if ((Invoke-RestMethod -Uri "$url/runtime-identity.json").releaseId -ne $oldManifest.releaseId) { throw 'The previous backend was not restored.' }
    Assert-Original 3
    $record = Get-Content -Raw -LiteralPath (Join-Path $fault.copies 'candidate.json') | ConvertFrom-Json
    $retained = Read-Library (Join-Path $fault.copies $record.file) $id
    if ($retained.schema -ne 3 -or $retained.library -ne $baseline.library -or $retained.body -ne $fault.after.body -or
        @($retained.refs).Count -ne 2 -or $retained.refs[1].id -ne $fault.after.refs[1].id -or
        $retained.refs[1].sha -ne (Bytes-Hash ([Text.Encoding]::UTF8.GetBytes('forward-original')))) { throw 'Candidate generation was lost.' }
    & $installer @options
    if ((Invoke-RestMethod -Uri "$url/runtime-identity.json").releaseId -ne $newManifest.releaseId) { throw 'The successful upgrade did not start the candidate.' }
    Assert-Original 3
    $kept = @(Get-ChildItem -LiteralPath (Join-Path $data 'personal-library-recovery') -Directory)
    if ($kept.Count -ne 1 -or $kept[0].FullName -ne $fault.copies) { throw 'A successful upgrade leaked its temporary original checkpoint.' }
    Write-Output 'PASS current-schema rollback, stable card and attachment IDs and 98311 original bytes; failed candidate edits retained and successful activation preserved the library'
} catch {
    $failure = $_
    throw
} finally {
    try { if (Test-Path -LiteralPath $launcher) { & $launcher -InstallDir $install -Stop } }
    catch { Write-Warning "Personal library fixture cleanup failed: $($_.Exception.Message)" }
    Write-PendingRecovery $install $failure
}
