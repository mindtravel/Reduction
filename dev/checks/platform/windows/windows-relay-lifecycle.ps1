[CmdletBinding()]
param([Parameter(Mandatory)][string]$Python,[Parameter(Mandatory)][string]$EvidenceDir,[string]$RelaySource,[switch]$LegacyRed)
$ErrorActionPreference='Stop'
if (!$RelaySource) { $RelaySource=Join-Path $PSScriptRoot '../../../../device/windows/public-sync' }
$RelaySource=(Get-Item -LiteralPath $RelaySource).FullName
$EvidenceDir=[IO.Directory]::CreateDirectory($EvidenceDir).FullName
if (@(Get-ChildItem -LiteralPath $EvidenceDir -Force).Count) { throw 'Use an empty evidence directory.' }
$root=[IO.Directory]::CreateDirectory((Join-Path $env:TEMP ('rd-relay-life-'+[guid]::NewGuid().ToString('N')))).FullName
$ps=Join-Path $env:SystemRoot 'System32/WindowsPowerShell/v1.0/powershell.exe'
$encoding=[Text.UTF8Encoding]::new($false)
$traces=[Collections.Generic.List[object]]::new();$fixtures=@();$status='failed';$failure=$null
function Port { $s=[Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback,0);try{$s.Start();[int]$s.LocalEndpoint.Port}finally{$s.Stop()} }
function Await([scriptblock]$Test,[string]$Label,[int]$Seconds=35) {
    $end=[DateTime]::UtcNow.AddSeconds($Seconds)
    do {if (& $Test) { return };Start-Sleep -Milliseconds 250} while([DateTime]::UtcNow -lt $end)
    throw "RL lifecycle: $Label"
}
function Processes($f) {
    @(Get-CimInstance Win32_Process -Filter "Name='powershell.exe' OR Name='pwsh.exe'" | Where-Object {
        $_.CommandLine -like ('*'+$f.supervisor+'*') -and $_.CommandLine -like ('*'+$f.install+'*') -and $_.ProcessId -ne $PID
    })
}
function Listener($f) { @(Get-NetTCPConnection -State Listen -LocalPort $f.port -ErrorAction SilentlyContinue | Where-Object LocalAddress -eq '127.0.0.1') }
function Ready($f) {
    if(@(Processes $f).Count -ne 1 -or @(Listener $f).Count -ne 1){return $false}
    try {return (Invoke-RestMethod -Uri ('http://127.0.0.1:'+$f.port+'/personal/health') -Headers @{'X-Reduction'='1';Authorization=('Bearer '+$f.token)} -TimeoutSec 2).protocol -ceq 'personal-library-v3'} catch{return $false}
}
function Owner($f,[string]$Operation,[string]$Token='') {
    $args=@{InstallDir=$f.install;Operation=$Operation}
    if($Token){$args.PauseToken=$Token}
    & $f.owner @args | Out-Null
}
function Record([string]$Event,[string]$State,$f) {
    $traces.Add(@{event=$Event;state=$State;at=[DateTime]::UtcNow.ToString('o');supervisors=@(Processes $f|ForEach-Object ProcessId);listeners=@(Listener $f|ForEach-Object OwningProcess)})
    Write-Output "PASS $Event $State"
}
function Fixture([string]$Name) {
    $install=[IO.Directory]::CreateDirectory((Join-Path $root $Name)).FullName
    $dir=[IO.Directory]::CreateDirectory((Join-Path $install 'public-sync')).FullName
    foreach($name in 'serve.py','supervise.ps1','owner.ps1'){if(Test-Path (Join-Path $RelaySource $name)){Copy-Item -LiteralPath (Join-Path $RelaySource $name) -Destination $dir}}
    [IO.File]::WriteAllText((Join-Path $install 'isolated-fixture'),'test',$encoding)
    [IO.File]::WriteAllText((Join-Path $install 'version'),'personal-library-v3',$encoding)
    $token=[guid]::NewGuid().ToString('N')+[guid]::NewGuid().ToString('N')
    $tokenFile=Join-Path $install 'token';[IO.File]::WriteAllText($tokenFile,$token,$encoding)
    $port=Port;$backendPort=Port;$peerPort=Port
    $loopback=Get-NetIPAddress -IPAddress '127.0.0.1' -AddressFamily IPv4|Select-Object -First 1
    $cfg=@{Host='127.0.0.1';Port=$peerPort;LocalPort=$port;BackendPort=$backendPort;InterfaceAlias=$loopback.InterfaceAlias;IdentityFile=(Join-Path $install 'identity');KnownHostsFile=(Join-Path $install 'known-hosts');TokenFile=$tokenFile}
    [IO.File]::WriteAllText((Join-Path $install 'public-sync.json'),($cfg|ConvertTo-Json),$encoding)
    [IO.File]::WriteAllText((Join-Path $install 'installation.json'),(@{Python=$Python}|ConvertTo-Json),$encoding)
    $backendScript=(Get-Item (Join-Path $PSScriptRoot 'windows-relay-backend.py')).FullName
    $backend=Start-Process -FilePath $Python -ArgumentList ('-B -I "'+$backendScript+'" '+$backendPort+' "'+$install+'"') -WindowStyle Hidden -PassThru
    $peerScript=(Get-Item (Join-Path $PSScriptRoot 'windows-relay-ssh-peer.py')).FullName
    $peer=Start-Process -FilePath $Python -ArgumentList ('-B -I "'+$peerScript+'" '+$peerPort+' "'+$install+'"') -WindowStyle Hidden -PassThru
    @{install=$install;owner=(Join-Path $dir 'owner.ps1');supervisor=(Join-Path $dir 'supervise.ps1');backend=$backend;peer=$peer;port=$port;token=$token}
}
try {
    $a=Fixture 'one';$fixtures+=,$a
    if($LegacyRed){
        # The old shared object names cannot safely coexist with the user's service.
        # Scope only those two names in this disposable copy; process supervision is unchanged.
        $legacy=[IO.File]::ReadAllText($a.supervisor).Replace('Reduction-PublicPhoneSync','Reduction-PublicPhoneSync-Red-'+[guid]::NewGuid().ToString('N'))
        [IO.File]::WriteAllText($a.supervisor,$legacy,$encoding)
        $p=Start-Process -FilePath $ps -ArgumentList ('-NoProfile -ExecutionPolicy Bypass -File "'+$a.supervisor+'" -InstallDir "'+$a.install+'"') -WindowStyle Hidden -PassThru
        Await {Ready $a} 'RL01 legacy supervisor did not start'
        Record RL01 Running $a
        $old=$p.Id;$p.Kill();$p.WaitForExit();$p.Dispose()
        Await { (Ready $a) -and (Processes $a)[0].ProcessId -ne $old } 'RL02 expected a new supervisor after abnormal exit; none recovered' 75
        throw 'Legacy baseline unexpectedly recovered.'
    }
    $b=Fixture 'two';$fixtures+=,$b
    Owner $a Start;Owner $b Start
    Await {Ready $a} 'RL01 first installation ready';Await {Ready $b} 'RL01 independent installation ready'
    $bPid=(Processes $b)[0].ProcessId
    Record RL01 Running $a
    $old=(Processes $a)[0].ProcessId;$oldListener=(Listener $a)[0].OwningProcess
    Stop-Process -Id $old -Force
    Await { (Ready $a) -and (Processes $a)[0].ProcessId -ne $old } 'RL02 scheduled owner did not recover supervisor' 95
    if(Get-Process -Id $oldListener -ErrorAction SilentlyContinue){throw 'RL02 old child survived supervisor death'}
    Record RL02 Running $a
    $old=(Listener $a)[0].OwningProcess;Stop-Process -Id $old -Force
    Await { (Ready $a) -and (Listener $a)[0].OwningProcess -ne $old } 'RL03 listener did not recover'
    Record RL03 Running $a
    function Tunnel($f){$supervisorPid=(Processes $f)[0].ProcessId;@(Get-CimInstance Win32_Process -Filter "Name='ssh.exe' AND ParentProcessId=$supervisorPid")}
    Await {@(Tunnel $a).Count -eq 1} 'RL03 real SSH child did not start'
    $old=(Tunnel $a)[0].ProcessId;Stop-Process -Id $old -Force
    Await {(Ready $a) -and @(Tunnel $a).Count -eq 1 -and (Tunnel $a)[0].ProcessId -ne $old} 'RL03 real SSH child did not recover'
    Record RL03 Running $a
    $same=(Processes $a)[0].ProcessId;Owner $a Start;Owner $a Start
    if(@(Processes $a).Count -ne 1 -or (Processes $a)[0].ProcessId -ne $same){throw 'RL04 duplicate supervisor'}
    Record RL04 Running $a
    $pause=[guid]::NewGuid().ToString('N');Owner $a Pause $pause
    Await {!@(Processes $a).Count -and !@(Listener $a).Count} 'RL06 pause did not stop processes'
    Record RL06 Paused $a
    $before=(Get-FileHash (Join-Path $a.install 'public-sync/owner.json')).Hash
    foreach($op in 'Resume','Pause','Start'){
        $refused=$false
        try {Owner $a $op ([guid]::NewGuid().ToString('N'))}catch{$refused=$true}
        if(!$refused -or (Get-FileHash (Join-Path $a.install 'public-sync/owner.json')).Hash -cne $before){throw 'RL06 a foreign transaction or Start changed the pause'}
    }
    Start-Sleep -Seconds 65
    if(@(Processes $a).Count -or @(Listener $a).Count){throw 'RL06 paused service restarted'}
    Owner $a Resume $pause;Await {Ready $a} 'RL07 resume did not start original service';Record RL07 Running $a
    $pause=[guid]::NewGuid().ToString('N');Owner $a Pause $pause;Record RL06 Paused $a
    Owner $a Stop;Owner $a Resume $pause;Record RL08 Stopped $a
    Start-Sleep -Seconds 65
    if(@(Processes $a).Count -or @(Listener $a).Count){throw 'RL08/RL09 user stop was overwritten by resume'}
    Record RL09 Stopped $a
    Owner $a Start;Await {Ready $a} 'RL01 explicit restart failed';Record RL01 Running $a
    Owner $a Stop;Record RL05 Stopped $a
    Start-Sleep -Seconds 65
    if(@(Processes $a).Count -or @(Listener $a).Count){throw 'RL05/RL09 stopped service restarted'}
    Record RL09 Stopped $a
    if(!(Ready $b) -or (Processes $b)[0].ProcessId -ne $bPid){throw 'Independent installation was disturbed'}
    $status='passed'
} catch {$failure=$_.Exception.Message;throw} finally {
    foreach($f in $fixtures){
        if(!$LegacyRed -and (Test-Path $f.owner)){Owner $f Remove}
        foreach($p in (Processes $f)){Stop-Process -Id $p.ProcessId -Force -ErrorAction SilentlyContinue}
        foreach($p in (Listener $f)){Stop-Process -Id $p.OwningProcess -Force -ErrorAction SilentlyContinue}
        if(!$f.backend.HasExited){$f.backend.Kill();$f.backend.WaitForExit()};$f.backend.Dispose()
        if(!$f.peer.HasExited){$f.peer.Kill();$f.peer.WaitForExit()};$f.peer.Dispose()
    }
    @{status=$status;failure=$failure;legacyRed=[bool]$LegacyRed;fixture=$root;trace=@($traces)} | ConvertTo-Json -Depth 6 | Set-Content -LiteralPath (Join-Path $EvidenceDir 'report.json') -Encoding utf8
}
