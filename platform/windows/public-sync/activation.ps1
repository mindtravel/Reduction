# Relay configuration belongs to this installation. Upgrade its owner with the adapter; preserve keys and tunnel settings.
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidateSet('capture','pause','activate','restore','finish')][string]$Operation,
    [Parameter(Mandatory)][string]$InstallDir,
    [Parameter(Mandatory)][string]$Folder,
    [Parameter(Mandatory)][ValidateRange(1,65535)][int]$BackendPort,
    [string]$RuntimePath,
    [switch]$BackendReady
)
$ErrorActionPreference = 'Stop'
. (Join-Path (Split-Path -Parent $PSScriptRoot) 'windows-release.ps1')
$InstallDir = [IO.Path]::GetFullPath($InstallDir).TrimEnd('\')
$Folder = [IO.Path]::GetFullPath($Folder).TrimEnd('\')
if ([IO.Path]::GetDirectoryName($Folder) -ine $InstallDir -or
    [IO.Path]::GetFileName($Folder) -notmatch '^\.activation-(?:recovery|(?:prepare|finished)-[a-f0-9]{32})$') {
    throw 'Invalid relay recovery directory.'
}
if (!$RuntimePath) { $RuntimePath = Join-Path $InstallDir 'installation.json' }
$receipt = Join-Path $Folder 'public-relay-state.json'
$backup = Join-Path $Folder 'public-relay.previous.py'
$configFile = Join-Path $InstallDir 'public-sync.json'
$relayDir = Join-Path $InstallDir 'public-sync'
$adapter = Join-Path $relayDir 'serve.py'
$supervisor = Join-Path $relayDir 'supervise.ps1'
$owner = Join-Path $relayDir 'owner.ps1'
# This hook runs from a bundle and drives the relay with that bundle's own owner script, so the
# supervisor it uses is always its own release. The installed copy is only called to hand the
# relay back to the release a rollback restored.
$bundleOwner = Join-Path $PSScriptRoot 'owner.ps1'
$previousSupervisor = Join-Path $Folder 'public-relay.previous-supervise.ps1'
$previousOwner = Join-Path $Folder 'public-relay.previous-owner.ps1'
$paused = [Text.Encoding]::ASCII.GetBytes("# Paused during a Reduction package transaction.`nraise SystemExit(0)`n")

function Test-PlainPath([string]$Path,[bool]$Directory) {
    try { $entry = Get-Item -LiteralPath $Path -Force -ErrorAction Stop }
    catch [System.Management.Automation.ItemNotFoundException] { return $false }
    if ($entry.PSIsContainer -ne $Directory -or ($entry.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
        throw 'A relay transaction path has an unexpected type.'
    }
    return $true
}
function FileHash([string]$Path) { return (Get-FileHash -LiteralPath $Path -Algorithm SHA256).Hash.ToLowerInvariant() }
function BytesHash([byte[]]$Bytes) {
    $sha=[Security.Cryptography.SHA256]::Create()
    try { return [BitConverter]::ToString($sha.ComputeHash($Bytes)).Replace('-','').ToLowerInvariant() }
    finally { $sha.Dispose() }
}
function Runs-Adapter([string]$Line) {
    return $Line -match ('^\s*(?:"[^"]+"|[^\s"]+)\s+(?:-(?:u|I|B)\s+)*"?'+[regex]::Escape($adapter)+'"?(?=\s|$)')
}
function IsOption([string]$Line,[string]$Name,[string]$Value) {
    return $Line -match ('(?:^|\s)'+[regex]::Escape($Name)+'\s+"?'+[regex]::Escape($Value)+'"?(?=\s|$)')
}
function Get-RelayListeners {
    Get-CimInstance Win32_Process -Filter "Name='python.exe' OR Name='pythonw.exe'" -ErrorAction Stop | Where-Object {
        (Runs-Adapter $_.CommandLine) -and (IsOption $_.CommandLine '--listen-port' "$($cfg.LocalPort)") -and
        (IsOption $_.CommandLine '--windows-port' "$($cfg.BackendPort)") -and (IsOption $_.CommandLine '--token-file' $cfg.TokenFile)
    }
}
function Get-RelaySupervisors {
    Get-CimInstance Win32_Process -Filter "Name='powershell.exe' OR Name='pwsh.exe'" -ErrorAction Stop | Where-Object {
        (IsOption $_.CommandLine '-File' $supervisor) -and (IsOption $_.CommandLine '-InstallDir' $InstallDir)
    }
}
function Get-BoundOwners {
    Get-NetTCPConnection -State Listen -ErrorAction Stop | Where-Object {
        $_.LocalPort -eq $cfg.LocalPort -and $_.LocalAddress -in @('127.0.0.1','0.0.0.0','::')
    } | ForEach-Object { $_.OwningProcess }
}
function Stop-RecordedProcess($Row) {
    $current = Get-CimInstance Win32_Process -Filter "ProcessId=$($Row.ProcessId)" -ErrorAction Stop
    if (!$current -or $current.CreationDate -ne $Row.CreationDate) { return }
    if (!$Row.ExecutablePath -or !$Row.CommandLine -or $current.ExecutablePath -ine $Row.ExecutablePath -or
        $current.CommandLine -cne $Row.CommandLine) { throw 'Relay process ownership could not be confirmed.' }
    try { $process=[Diagnostics.Process]::GetProcessById($Row.ProcessId) }
    catch [ArgumentException] { return }
    try {
        $null=$process.Handle
        $again=Get-CimInstance Win32_Process -Filter "ProcessId=$($Row.ProcessId)" -ErrorAction Stop
        if (!$again -or $again.CreationDate -ne $Row.CreationDate -or $process.HasExited) { return }
        if ($again.CommandLine -cne $Row.CommandLine -or $again.ExecutablePath -ine $Row.ExecutablePath) { throw 'Relay process identity changed.' }
        $process.Kill()
        if (!$process.WaitForExit(15000)) { throw 'Relay process exit could not be confirmed.' }
    } catch {
        $now=Get-CimInstance Win32_Process -Filter "ProcessId=$($Row.ProcessId)" -ErrorAction Stop
        if ($now -and $now.CreationDate -eq $Row.CreationDate) { throw 'Relay process stop could not be confirmed.' }
    } finally { $process.Dispose() }
}
function Set-RelayFile([string]$Target,[byte[]]$Bytes) {
    $tmp=Join-Path $relayDir ('.activation-'+[guid]::NewGuid().ToString('N')+'.tmp')
    try {
        [IO.File]::WriteAllBytes($tmp,$Bytes)
        if (Test-PlainPath $Target $false) { [IO.File]::Replace($tmp,$Target,"$tmp.previous") }
        else { [IO.File]::Move($tmp,$Target) }
    } finally { [IO.File]::Delete($tmp); [IO.File]::Delete("$tmp.previous") }
}
function Set-Adapter([byte[]]$Bytes) { Set-RelayFile $adapter $Bytes }
function Stop-RelayGeneration([switch]$RecordOnly) {
    # New processes can only load the pause stub. A handle and a second inventory check protect against PID reuse.
    $parents=@(Get-RelayListeners)
    $records=@($state.parents)
    foreach ($parent in $parents) {
        $ticks=$parent.CreationDate.ToUniversalTime().Ticks.ToString()
        if (!@($records | Where-Object { $_.id -eq $parent.ProcessId -and $_.born -eq $ticks }).Count) {
            $records+=@{id=[int]$parent.ProcessId;born=$ticks}
        }
    }
    # A retry can still drain outbound requests if the owner exited before the installer did.
    $state.parents=@($records)
    $tmp=Join-Path $Folder ('.relay-state-'+[guid]::NewGuid().ToString('N')+'.tmp')
    try {
        [IO.File]::WriteAllText($tmp,($state|ConvertTo-Json -Depth 5),[Text.Encoding]::UTF8)
        [IO.File]::Replace($tmp,$receipt,"$tmp.previous")
    } finally { [IO.File]::Delete($tmp); [IO.File]::Delete("$tmp.previous") }
    if($RecordOnly){return}
    foreach ($parent in $parents) { Stop-RecordedProcess $parent }
    $until=[DateTime]::UtcNow.AddSeconds(68)
    do {
        $active=$false
        foreach ($record in $records) {
            if (($record.id -isnot [int] -and $record.id -isnot [long]) -or $record.id -le 0 -or
                $record.id -gt [int]::MaxValue -or $record.born -notmatch '^\d{1,19}$') { throw 'Invalid relay process receipt.' }
            $children=@(Get-CimInstance Win32_Process -Filter "ParentProcessId=$($record.id) AND Name='curl.exe'" -ErrorAction Stop)
            foreach ($child in $children) {
                if ($child.CreationDate.ToUniversalTime().Ticks -ge [long]$record.born -and
                    $child.ExecutablePath -ieq (Join-Path $env:SystemRoot 'System32\curl.exe') -and
                    $child.CommandLine -match ('http://127\.0\.0\.1:'+ $cfg.BackendPort +'/(?:personal|control)/')) { $active=$true }
            }
        }
        if (!$active) { break }
        if ([DateTime]::UtcNow -ge $until) { throw 'Prior loopback relay request is still running.' }
        Start-Sleep -Milliseconds 200
    } while ($true)
    $owners=@(Get-BoundOwners)
    if ($owners.Count) { throw 'Configured relay port is still owned; no foreign listener was stopped.' }
}
function Get-Health($Owners) {
    # Identify the server side of this particular loopback connection before sending the existing bearer credential.
    $client=[Net.Sockets.TcpClient]::new()
    try {
        $client.Connect([Net.IPAddress]::Loopback,[int]$cfg.LocalPort)
        $peerPort=$client.Client.LocalEndPoint.Port
        $conn=@(Get-NetTCPConnection -State Established -LocalAddress '127.0.0.1' -LocalPort $cfg.LocalPort -RemotePort $peerPort -ErrorAction Stop)
        if ($conn.Count -ne 1 -or $conn[0].OwningProcess -notin $Owners) { throw 'Relay connection ownership changed.' }
        $key=[IO.File]::ReadAllText($cfg.TokenFile).Trim()
        if ($key -cnotmatch '^[!-~]{32,4096}$') { throw 'Invalid configured relay credential.' }
        $stream=$client.GetStream(); $stream.ReadTimeout=4000; $stream.WriteTimeout=4000
        $req=[Text.Encoding]::ASCII.GetBytes("GET /personal/health HTTP/1.0`r`nHost: 127.0.0.1`r`nX-Reduction: 1`r`nAuthorization: Bearer $key`r`nConnection: close`r`n`r`n")
        $stream.Write($req,0,$req.Length)
        $reader=[IO.StreamReader]::new($stream)
        try { $text=$reader.ReadToEnd() } finally { $reader.Dispose() }
        $parts=$text -split "`r`n`r`n",2
        if ($parts.Count -ne 2 -or $parts[0] -notmatch '^HTTP/1\.[01] 200\s') { throw 'Relay health request failed.' }
        return ($parts[1] | ConvertFrom-Json)
    } finally { $client.Dispose() }
}
function Start-PreviousMode {
    if ($state.format -eq 2 -and (Test-PlainPath $owner $false)) {
        $actor=if($Operation -eq 'activate'){$bundleOwner}else{$owner}
        $current=& $actor -Operation Inspect -InstallDir $InstallDir
        if($current.pause -or $current.desired -eq 'Running') {
            & $actor -Operation Resume -InstallDir $InstallDir -PauseToken $state.pauseToken -RuntimePath $RuntimePath
        } elseif($state.managedBefore -eq $false -and ($state.supervised -or $state.serving) -and $Operation -eq 'activate') {
            & $actor -Operation Start -InstallDir $InstallDir -RuntimePath $RuntimePath
        } else { & $actor -Operation Runtime -InstallDir $InstallDir -RuntimePath $RuntimePath }
        $current=& $actor -Operation Inspect -InstallDir $InstallDir
        if($current.desired -eq 'Stopped'){return}
    } elseif (!$state.supervised -and !$state.serving) { return }
    elseif ($state.supervised -and !(Get-RelaySupervisors)) {
        $ps=Join-Path $env:SystemRoot 'System32\WindowsPowerShell\v1.0\powershell.exe'
        $arguments = '-NoProfile -NonInteractive -ExecutionPolicy RemoteSigned -File "'+$supervisor+'" -InstallDir "'+$InstallDir+'"'
        if ((Get-Command $supervisor -ErrorAction Stop).Parameters.ContainsKey('RuntimePath')) {
            $arguments += ' -RuntimePath "'+$RuntimePath+'"'
        } elseif (!(Test-PlainPath (Join-Path $InstallDir 'windows-runtime.json') $false)) {
            throw 'The installed relay supervisor needs its legacy runtime receipt.'
        }
        Start-ReductionProcess -FilePath $ps -Arguments $arguments
    } elseif (!$state.supervised -and !(Get-RelayListeners)) {
        $runtime=Get-Content -LiteralPath $RuntimePath -Raw -Encoding UTF8 | ConvertFrom-Json
        $python=$runtime.Python
        if (!$python) { $python=Join-Path (Split-Path $runtime.Library) 'card-runtime\python\python.exe' }
        $image=(& $python -B -I -c 'import sys;print(sys._base_executable)').Trim()
        if ($LASTEXITCODE -ne 0 -or !(Test-Path -LiteralPath $image -PathType Leaf)) { throw 'Configured relay interpreter is unavailable.' }
        $curl=Join-Path $env:SystemRoot 'System32\curl.exe'
        $arguments='-B -u "'+$adapter+'" --curl "'+$curl+'" --listen-port '+$cfg.LocalPort+' --windows-port '+$cfg.BackendPort+' --token-file "'+$cfg.TokenFile+'"'
        Start-ReductionProcess -FilePath $image -Arguments $arguments
    }
    if (!$state.serving -and $Operation -eq 'restore') { return }
    $until=[DateTime]::UtcNow.AddSeconds(35)
    do {
        $listeners=@(Get-RelayListeners | ForEach-Object { $_.ProcessId })
        $owners=@(Get-BoundOwners)
        if ($owners.Count -eq 1 -and $owners[0] -in $listeners) {
            if (!$BackendReady) { return }
            try {
                $direct=Invoke-RestMethod -Uri ("http://127.0.0.1:"+$cfg.BackendPort+"/personal/health") -Headers @{'X-Reduction'='1'} -TimeoutSec 4
                $via=Get-Health $listeners
                if ($direct.library -and $via.library -ceq $direct.library -and $via.protocol -ceq $direct.protocol -and
                    ($Operation -ne 'activate' -or $via.protocol -ceq 'personal-library-v3')) { return }
            } catch { } # Never print the pairing material, token or its transport options.
        }
        Start-Sleep -Milliseconds 250
    } while ([DateTime]::UtcNow -lt $until)
    throw 'The configured relay did not confirm the expected local backend.'
}

if (!(Test-PlainPath $Folder $true)) { throw 'Relay activation journal directory is unavailable.' }
if ($Operation -eq 'finish') {
    if(Test-PlainPath $owner $false){& $bundleOwner -Operation Runtime -InstallDir $InstallDir -RuntimePath (Join-Path $InstallDir 'installation.json')}
    if (Test-PlainPath $receipt $false) { [IO.File]::Delete($receipt) }
    if (Test-PlainPath $backup $false) { [IO.File]::Delete($backup) }
    foreach($file in $previousSupervisor,$previousOwner){if(Test-PlainPath $file $false){[IO.File]::Delete($file)}}
    return
}
if ($Operation -ne 'capture' -and !(Test-PlainPath $receipt $false)) { return }
if (!(Test-PlainPath $configFile $false)) {
    if ($Operation -eq 'capture') { return }
    throw 'The configured relay disappeared during recovery.'
}
if (!(Test-PlainPath $relayDir $true)) { throw 'The configured relay directory is unavailable.' }
$cfg=Get-Content -LiteralPath $configFile -Raw -Encoding UTF8 | ConvertFrom-Json
foreach ($port in $cfg.LocalPort,$cfg.BackendPort) {
    if (($port -isnot [int] -and $port -isnot [long]) -or $port -lt 1 -or $port -gt 65535) { throw 'Invalid configured relay port.' }
}
if (!$cfg.TokenFile -or ![IO.Path]::IsPathRooted($cfg.TokenFile) -or $cfg.LocalPort -eq $cfg.BackendPort) { throw 'Invalid configured relay binding.' }
if ($Operation -eq 'capture') {
    if ($cfg.BackendPort -ne $BackendPort) { throw 'The requested backend port differs from the configured relay binding.' }
    if (!(Test-PlainPath $adapter $false) -or !(Test-PlainPath $supervisor $false)) { throw 'The configured relay installation is incomplete.' }
    $listeners=@(Get-RelayListeners | ForEach-Object { $_.ProcessId })
    $owners=@(Get-BoundOwners)
    if (@($owners | Where-Object { $_ -notin $listeners }).Count) { throw 'Configured relay port is owned by a different process.' }
    [IO.File]::Copy($adapter,$backup)
    [IO.File]::Copy($supervisor,$previousSupervisor)
    $managed=Test-PlainPath $owner $false
    if($managed){[IO.File]::Copy($owner,$previousOwner)}
    $state=@{format=2;configSha256=(FileHash $configFile);previousSha256=(FileHash $backup);candidateSha256=(FileHash (Join-Path $PSScriptRoot 'serve.py'));
             pauseToken=[guid]::NewGuid().ToString('N');managedBefore=$managed;previousSupervisorSha256=(FileHash $previousSupervisor);
             previousOwnerSha256=$(if($managed){FileHash $previousOwner}else{''});candidateOwnerSha256=(FileHash (Join-Path $PSScriptRoot 'owner.ps1'));candidateSupervisorSha256=(FileHash (Join-Path $PSScriptRoot 'supervise.ps1'));
             serving=($owners.Count -gt 0);supervised=(@(Get-RelaySupervisors).Count -gt 0);parents=@()}
    [IO.File]::WriteAllText($receipt,($state|ConvertTo-Json),[Text.Encoding]::UTF8)
    return
}
$state=Get-Content -LiteralPath $receipt -Raw -Encoding UTF8 | ConvertFrom-Json
if ($state.format -notin @(1,2) -or !$state.PSObject.Properties['parents'] -or $state.serving -isnot [bool] -or $state.supervised -isnot [bool] -or
    $state.configSha256 -cne (FileHash $configFile) -or !(Test-PlainPath $backup $false) -or
    $state.previousSha256 -cne (FileHash $backup) -or $state.candidateSha256 -cne (FileHash (Join-Path $PSScriptRoot 'serve.py'))) {
    throw 'The relay configuration or recovery snapshot has changed.'
}
if($state.format -eq 2){
    if($state.pauseToken -cnotmatch '^[a-f0-9]{32}$' -or $state.managedBefore -isnot [bool] -or
       $state.previousSupervisorSha256 -cne (FileHash $previousSupervisor) -or
       $state.candidateSupervisorSha256 -cne (FileHash (Join-Path $PSScriptRoot 'supervise.ps1')) -or
       $state.candidateOwnerSha256 -cne (FileHash (Join-Path $PSScriptRoot 'owner.ps1')) -or
       ($state.managedBefore -and $state.previousOwnerSha256 -cne (FileHash $previousOwner))){throw 'Relay owner recovery files changed.'}
    if((FileHash $supervisor) -cnotin @($state.previousSupervisorSha256,$state.candidateSupervisorSha256) -or
       ((Test-PlainPath $owner $false) -and (FileHash $owner) -cnotin @($state.previousOwnerSha256,$state.candidateOwnerSha256))){throw 'Installed relay owner changed outside this transaction.'}
}
if (!(Test-PlainPath $adapter $false) -or (FileHash $adapter) -cnotin @($state.previousSha256,$state.candidateSha256,(BytesHash $paused))) {
    throw 'The installed relay changed outside this transaction.'
}
if ($Operation -eq 'pause') {
    Stop-RelayGeneration -RecordOnly
    if($state.format -eq 2 -and (Test-PlainPath $owner $false)){
        & $bundleOwner -Operation Pause -InstallDir $InstallDir -PauseToken $state.pauseToken
    }
    Set-Adapter $paused
    Stop-RelayGeneration
    if($state.format -eq 2){foreach($process in @(Get-RelaySupervisors)){Stop-RecordedProcess $process}}
    return
}
if($state.format -eq 2){
    if($Operation -eq 'activate'){
        Set-RelayFile $supervisor ([IO.File]::ReadAllBytes((Join-Path $PSScriptRoot 'supervise.ps1')))
        Set-RelayFile $owner ([IO.File]::ReadAllBytes((Join-Path $PSScriptRoot 'owner.ps1')))
    } else {
        if(!$state.managedBefore -and (Test-PlainPath $owner $false)){
            & $bundleOwner -Operation Remove -InstallDir $InstallDir
            [IO.File]::Delete($owner)
        }
        Set-RelayFile $supervisor ([IO.File]::ReadAllBytes($previousSupervisor))
        if($state.managedBefore){Set-RelayFile $owner ([IO.File]::ReadAllBytes($previousOwner))}
    }
}
if ($Operation -eq 'activate') { Set-Adapter ([IO.File]::ReadAllBytes((Join-Path $PSScriptRoot 'serve.py'))) }
else { Set-Adapter ([IO.File]::ReadAllBytes($backup)) }
Start-PreviousMode
