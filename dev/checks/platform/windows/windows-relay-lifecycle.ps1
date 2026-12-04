[CmdletBinding()]
param([Parameter(Mandatory)][string]$Python,[Parameter(Mandatory)][string]$EvidenceDir,[string]$RelaySource,[string]$RelayJava,[string]$RelayLibrary,[string]$RelayMainClass,[switch]$LegacyRed)
$ErrorActionPreference='Stop'
if (!$RelaySource) { $RelaySource=Join-Path $PSScriptRoot '../../../../platform/windows/public-sync' }
$RelaySource=(Get-Item -LiteralPath $RelaySource).FullName
$EvidenceDir=[IO.Directory]::CreateDirectory($EvidenceDir).FullName
if (@(Get-ChildItem -LiteralPath $EvidenceDir -Force).Count) { throw 'Use an empty evidence directory.' }
$root=[IO.Directory]::CreateDirectory((Join-Path $env:TEMP ('rd-relay-life-'+[guid]::NewGuid().ToString('N')))).FullName
$ps=Join-Path $env:SystemRoot 'System32/WindowsPowerShell/v1.0/powershell.exe'
$encoding=[Text.UTF8Encoding]::new($false)
$traces=[Collections.Generic.List[object]]::new();$fixtures=@();$status='failed';$failure=$null
$foreign=@();$samples=@();$bPid=$null;$readyA=0;$readyC=0;$readyD=0;$windowStart=0;$windowEnd=0;$cleanupErrors=@()
function Port { $s=[Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback,0);try{$s.Start();[int]$s.LocalEndpoint.Port}finally{$s.Stop()} }
function Await([scriptblock]$Test,[string]$Label,[int]$Seconds=35) {
    $end=[DateTime]::UtcNow.AddSeconds($Seconds)
    do {if (& $Test) { return };Start-Sleep -Milliseconds 250} while([DateTime]::UtcNow -lt $end)
    throw "RL lifecycle: $Label"
}
function MatchRelaySupervisor($row,$f) {
    if($row.ProcessId -eq $PID){return $false}
    if($row.Name -in @('powershell.exe','pwsh.exe')){
        return $row.CommandLine -like ('*'+$f.supervisor+'*') -and $row.CommandLine -like ('*'+$f.install+'*')
    }
    if($row.Name -in @('java.exe','javaw.exe')){
        return $row.CommandLine -like ('*'+$RelayMainClass+'*') -and
            $row.CommandLine -match ('--install-dir\s+"?'+[regex]::Escape($f.install)+'"?(?=\s|$)')
    }
    return $false
}
function Processes($f) {
    @(Get-CimInstance Win32_Process -Filter "Name='powershell.exe' OR Name='pwsh.exe' OR Name='java.exe' OR Name='javaw.exe'" | Where-Object {
        MatchRelaySupervisor $_ $f
    })
}
function Listener($f) { @(Get-NetTCPConnection -State Listen -LocalPort $f.port -ErrorAction SilentlyContinue | Where-Object LocalAddress -eq '127.0.0.1') }
function SupervisorPid($f) { $p=@(Processes $f);if($p.Count -ne 1){return $null};[int]$p[0].ProcessId }
function ListenerPid($f) { $l=@(Listener $f);if($l.Count -ne 1){return $null};[int]$l[0].OwningProcess }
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
    $f.trace += @{event=$Event;state=$State;at=[DateTime]::UtcNow.ToString('o');monotonicMs=[int]$script:watch.Elapsed.TotalMilliseconds;supervisors=@(Processes $f|ForEach-Object ProcessId);listeners=@(Listener $f|ForEach-Object OwningProcess)}
    Write-Output "PASS $Event $State"
}
function OwnerInspect($f) {
    $args=@{InstallDir=$f.install;Operation='Inspect'}
    return (& $f.owner @args | Select-Object -First 1)
}
function ProcessSnapshot {
    $started=[int]$script:watch.Elapsed.TotalMilliseconds
    $rows=@(Get-CimInstance Win32_Process -Filter "Name='powershell.exe' OR Name='pwsh.exe' OR Name='java.exe' OR Name='javaw.exe' OR Name='ssh.exe'" -ErrorAction Stop)
    $ended=[int]$script:watch.Elapsed.TotalMilliseconds
    @{startedAtMs=$started;endedAtMs=$ended;durationMs=$ended-$started;rows=$rows}
}
function ListenerSnapshot {
    $started=[int]$script:watch.Elapsed.TotalMilliseconds
    $rows=@(Get-NetTCPConnection -State Listen -ErrorAction Stop | Where-Object LocalAddress -eq '127.0.0.1')
    $ended=[int]$script:watch.Elapsed.TotalMilliseconds
    @{startedAtMs=$started;endedAtMs=$ended;durationMs=$ended-$started;rows=$rows}
}
function MatchSupervisors($snapshot,$f) {
    @($snapshot.rows | Where-Object {
        MatchRelaySupervisor $_ $f
    })
}
function MatchListeners($snapshot,$f) {
    @($snapshot.rows | Where-Object {$_.LocalPort -eq $f.port})
}
function MatchSsh($snapshot,$f) {
    @($snapshot.rows | Where-Object {
        $_.Name -ieq 'ssh.exe' -and $_.CommandLine -like ('*'+$f.install+'*')
    })
}
function ReadySnapshot($f,$processes,$listeners) {
    if(@(MatchSupervisors $processes $f).Count -ne 1 -or @(MatchListeners $listeners $f).Count -ne 1){return $false}
    try {return (Invoke-RestMethod -Uri ('http://127.0.0.1:'+$f.port+'/personal/health') -Headers @{'X-Reduction'='1';Authorization=('Bearer '+$f.token)} -TimeoutSec 2).protocol -ceq 'personal-library-v3'} catch{return $false}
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
    $runtime=@{Python=$Python;Library=(Join-Path $install 'lib')}
    if($RelayJava){$runtime.Java=$RelayJava}
    if($RelayLibrary -and $RelayMainClass){
        $entryPoints=@{schema=1;relaySupervisor=@{mainClass=$RelayMainClass;lib=$RelayLibrary}}
        [IO.File]::WriteAllText((Join-Path $install 'entry-points.json'),($entryPoints|ConvertTo-Json),$encoding)
    }
    [IO.File]::WriteAllText((Join-Path $install 'installation.json'),($runtime|ConvertTo-Json),$encoding)
    $backendScript=(Get-Item (Join-Path $PSScriptRoot 'windows-relay-backend.py')).FullName
    $backend=Start-Process -FilePath $Python -ArgumentList ('-B -I "'+$backendScript+'" '+$backendPort+' "'+$install+'"') -WindowStyle Hidden -PassThru
    $peerScript=(Get-Item (Join-Path $PSScriptRoot 'windows-relay-ssh-peer.py')).FullName
    $peer=Start-Process -FilePath $Python -ArgumentList ('-B -I "'+$peerScript+'" '+$peerPort+' "'+$install+'"') -WindowStyle Hidden -PassThru
    @{install=$install;owner=(Join-Path $dir 'owner.ps1');supervisor=(Join-Path $dir 'supervise.ps1');backend=$backend;peer=$peer;backendPid=$backend.Id;peerPid=$peer.Id;port=$port;token=$token;trace=@()}
}
$a=$null;$b=$null;$c=$null;$d=$null
try {
    $script:watch=[Diagnostics.Stopwatch]::StartNew()
    $a=Fixture 'one';$fixtures+=,$a
    if($LegacyRed){
        # Preserve the frozen beta154 behavior: direct supervisor start, no owner task registration.
        $legacy=[IO.File]::ReadAllText($a.supervisor).Replace('Reduction-PublicPhoneSync','Reduction-PublicPhoneSync-Red-'+[guid]::NewGuid().ToString('N'))
        [IO.File]::WriteAllText($a.supervisor,$legacy,$encoding)
        $p=Start-Process -FilePath $ps -ArgumentList ('-NoProfile -ExecutionPolicy Bypass -File "'+$a.supervisor+'" -InstallDir "'+$a.install+'"') -WindowStyle Hidden -PassThru
        Await {Ready $a} 'RL01 legacy supervisor did not start'
        Record RL01 Running $a
        $old=$p.Id;$p.Kill();$p.WaitForExit();$p.Dispose()
        Await { $script:legacyPid=SupervisorPid $a; (Ready $a) -and $null -ne $script:legacyPid -and $script:legacyPid -ne $old } 'RL02 expected a new supervisor after abnormal exit; none recovered' 75
        throw 'Legacy baseline unexpectedly recovered.'
    }
    $b=Fixture 'two';$fixtures+=,$b
    $c=Fixture 'three';$fixtures+=,$c
    $d=Fixture 'four';$fixtures+=,$d
    foreach($f in $fixtures){Owner $f Start}
    foreach($f in $fixtures){Await {Ready $f} ('RL01 fixture ready '+$f.install)}
    Await { $script:bPid=SupervisorPid $b; $null -ne $script:bPid } 'RL01 fixture B supervisor missing'
    $bPid=$script:bPid
    Record RL01 Running $a
    Record RL01 Running $c
    Record RL01 Running $d
    Await { $script:oldPid=SupervisorPid $a; $null -ne $script:oldPid } 'RL02 supervisor identity missing'
    Await { $script:oldListener=ListenerPid $a; $null -ne $script:oldListener } 'RL02 listener identity missing'
    Stop-Process -Id $script:oldPid -Force
    Await { $script:newPid=SupervisorPid $a; (Ready $a) -and $null -ne $script:newPid -and $script:newPid -ne $script:oldPid } 'RL02 scheduled owner did not recover supervisor' 95
    Await { -not (Get-Process -Id $script:oldListener -ErrorAction SilentlyContinue) } 'RL02 old child survived supervisor death' 10
    Record RL02 Running $a
    Await { $script:oldListener=ListenerPid $a; $null -ne $script:oldListener } 'RL03 listener identity missing'
    Stop-Process -Id $script:oldListener -Force
    Await { $script:newListener=ListenerPid $a; (Ready $a) -and $null -ne $script:newListener -and $script:newListener -ne $script:oldListener } 'RL03 listener did not recover'
    Record RL03 Running $a
    function Tunnel($f){$supervisors=@(Processes $f);if($supervisors.Count -ne 1){return @()};@(Get-CimInstance Win32_Process -Filter "Name='ssh.exe' AND ParentProcessId=$($supervisors[0].ProcessId)")}
    function TunnelPid($f){$children=@(Tunnel $f);if($children.Count -ne 1){return $null};[int]$children[0].ProcessId}
    Await {$script:oldSsh=TunnelPid $a;$null -ne $script:oldSsh} 'RL03 real SSH child did not start'
    # The ssh child can exit by itself between the observation above and this kill (seen in a
    # release run: NoProcessFoundForGivenId). That is the event this step provokes anyway: the
    # child is gone and the supervisor must start a different one. Termination is not instant,
    # so the exit is awaited; a child that outlives that wait is still a failure.
    Stop-Process -Id $script:oldSsh -Force -ErrorAction SilentlyContinue
    Await { -not (Get-Process -Id $script:oldSsh -ErrorAction SilentlyContinue) } 'RL03 the old SSH child survived termination' 10
    Await {$script:newSsh=TunnelPid $a;(Ready $a) -and $null -ne $script:newSsh -and $script:newSsh -ne $script:oldSsh} 'RL03 real SSH child did not recover'
    Record RL03 Running $a
    $same=SupervisorPid $a
    if($null -eq $same){throw 'RL04 supervisor missing'}
    Owner $a Start;Owner $a Start
    $afterStart=SupervisorPid $a
    if($null -eq $afterStart -or $afterStart -ne $same){throw 'RL04 duplicate supervisor'}
    Record RL04 Running $a

    $aPause=[guid]::NewGuid().ToString('N');Owner $a Pause $aPause
    Await {!@(Processes $a).Count -and !@(Listener $a).Count} 'RL06 pause did not stop processes'
    Record RL06 Paused $a
    $before=(Get-FileHash (Join-Path $a.install 'public-sync/owner.json')).Hash
    $foreign=@()
    foreach($op in 'Resume','Pause','Start'){
        $refused=$false
        try {Owner $a $op ([guid]::NewGuid().ToString('N'))}catch{$refused=$true}
        $same=(Get-FileHash (Join-Path $a.install 'public-sync/owner.json')).Hash -ceq $before
        if(!$refused -or !$same -or @(Processes $a).Count -or @(Listener $a).Count){throw 'RL06 a foreign transaction changed the pause'}
        $foreign += @{operation=$op;refused=$refused;ownerStateUnchanged=$same}
    }
    if($foreign.Count -ne 3){throw 'RL06 foreign-token controls missing'}
    $cPause=[guid]::NewGuid().ToString('N');Owner $c Pause $cPause
    Await {!@(Processes $c).Count -and !@(Listener $c).Count} 'shared RL06 C pause did not stop processes'
    Record RL06 Paused $c
    Owner $c Stop;Owner $c Resume $cPause
    Await {!@(Processes $c).Count -and !@(Listener $c).Count} 'shared RL08 old resume revived C'
    Record RL08 Stopped $c
    $readyC=$script:watch.Elapsed.TotalSeconds
    Owner $d Stop
    Await {!@(Processes $d).Count -and !@(Listener $d).Count} 'shared RL05 D stop did not stop processes'
    Record RL05 Stopped $d
    $readyD=$script:watch.Elapsed.TotalSeconds
    $readyA=$script:watch.Elapsed.TotalSeconds
    $readyAt=$readyA
    $windowStart=$readyAt
    $windowStartMs=[int]($windowStart*1000)
    $windowEndMs=$windowStartMs+65000
    $sampleIntervalMs=5000
    $nextTickMs=$windowStartMs+$sampleIntervalMs
    $ownerEvidence=@()
    foreach($spec in @(@{name='A';fixture=$a;index=0;token=$aPause},@{name='B';fixture=$b;index=-1;token=''},@{name='C';fixture=$c;index=1;token=''},@{name='D';fixture=$d;index=2;token=''})){
        $v=OwnerInspect $spec.fixture
        $ownerEvidence += @{name=$spec.name;install=$spec.fixture.install;traceIndex=$spec.index;
            taskName=$v.taskName;identity=$v.identity;taskState=$v.taskState;desired=$v.desired;pause=$v.pause;
            pauseToken=$spec.token;observedAtMs=[int]$script:watch.Elapsed.TotalMilliseconds}
    }
    $samples=@()
    while($true){
        $nowMs=[int]$script:watch.Elapsed.TotalMilliseconds
        if($nowMs -lt $nextTickMs){Start-Sleep -Milliseconds ([int]($nextTickMs-$nowMs))}
        $observationStartMs=[int]$script:watch.Elapsed.TotalMilliseconds
        $processes=ProcessSnapshot
        $listeners=ListenerSnapshot
        $aSupervisors=@(MatchSupervisors $processes $a);$aListeners=@(MatchListeners $listeners $a);$aSsh=@(MatchSsh $processes $a)
        $cSupervisors=@(MatchSupervisors $processes $c);$cListeners=@(MatchListeners $listeners $c);$cSsh=@(MatchSsh $processes $c)
        $dSupervisors=@(MatchSupervisors $processes $d);$dListeners=@(MatchListeners $listeners $d);$dSsh=@(MatchSsh $processes $d)
        $bSupervisors=@(MatchSupervisors $processes $b);$bListeners=@(MatchListeners $listeners $b);$bSsh=@(MatchSsh $processes $b)
        $healthStartMs=[int]$script:watch.Elapsed.TotalMilliseconds
        $bHealthy=(ReadySnapshot $b $processes $listeners)
        $healthEndMs=[int]$script:watch.Elapsed.TotalMilliseconds
        $bPidNow=if($bSupervisors.Count -eq 1){[int]$bSupervisors[0].ProcessId}else{0}
        $aOk=(!$aSupervisors.Count -and !$aListeners.Count -and !$aSsh.Count)
        $cOk=(!$cSupervisors.Count -and !$cListeners.Count -and !$cSsh.Count)
        $dOk=(!$dSupervisors.Count -and !$dListeners.Count -and !$dSsh.Count)
        $bOk=($bHealthy -and $bPidNow -eq $bPid -and $bListeners.Count -eq 1)
        $atMs=[int]$script:watch.Elapsed.TotalMilliseconds
        $samples += @{atMs=$atMs;observationStartMs=$observationStartMs;observationEndMs=$atMs;
            cimMs=$processes.durationMs;tcpMs=$listeners.durationMs;healthMs=$healthEndMs-$healthStartMs;
            aStopped=$aOk;cStopped=$cOk;dStopped=$dOk;bHealthy=$bOk;bPid=$bPidNow;
            aSupervisors=@($aSupervisors|ForEach-Object ProcessId);aListeners=@($aListeners|ForEach-Object OwningProcess);aSsh=@($aSsh|ForEach-Object ProcessId);
            cSupervisors=@($cSupervisors|ForEach-Object ProcessId);cListeners=@($cListeners|ForEach-Object OwningProcess);cSsh=@($cSsh|ForEach-Object ProcessId);
            dSupervisors=@($dSupervisors|ForEach-Object ProcessId);dListeners=@($dListeners|ForEach-Object OwningProcess);dSsh=@($dSsh|ForEach-Object ProcessId);
            bSupervisors=@($bSupervisors|ForEach-Object ProcessId);bListeners=@($bListeners|ForEach-Object OwningProcess);bSsh=@($bSsh|ForEach-Object ProcessId)}
        if(!$aOk -or !$cOk -or !$dOk -or !$bOk){throw 'shared window observed a revived owner or unhealthy control'}
        if($atMs -ge $windowEndMs){break}
        $nextTickMs += $sampleIntervalMs
        if($nextTickMs -gt $windowEndMs){$nextTickMs=$windowEndMs}
    }
    $windowEnd=$script:watch.Elapsed.TotalSeconds
    if(($windowEnd-$windowStart) -lt 65){throw 'shared window shorter than 65 seconds'}
    Record RL09 Stopped $c
    Record RL09 Stopped $d

    Owner $a Resume $aPause;Await {Ready $a} 'RL07 resume did not start original service';Record RL07 Running $a
    Owner $c Start;Await {Ready $c} 'C explicit restart failed';Record RL01 Running $c
    Owner $a Stop;Record RL05 Stopped $a
    Owner $c Stop;Record RL05 Stopped $c
    if(@(Processes $a).Count -or @(Listener $a).Count){throw 'RL05/RL09 stopped A restarted'}
    if(@(Processes $c).Count -or @(Listener $c).Count){throw 'RL05/RL09 stopped C restarted'}
    $finalBPid=SupervisorPid $b
    if(!(Ready $b) -or $null -eq $finalBPid -or $finalBPid -ne $bPid){throw 'Independent installation was disturbed'}
    $status='passed'

} catch {$failure=$_.Exception.Message;throw} finally {
    $taskNames=@{}
    foreach($entry in $ownerEvidence){ if($entry.install){$taskNames[$entry.install]=$entry.taskName} }
    $fixtureCleanup=@()
    foreach($f in $fixtures){
        if(!$f){continue}
        $ferrors=@();$taskName=$null;$taskRemoved=$null
        try{
            if(!$LegacyRed -and (Test-Path $f.owner)){
                if($taskNames.ContainsKey($f.install)){$taskName=$taskNames[$f.install]}
                if(!$taskName){try{$taskName=(OwnerInspect $f).taskName}catch{$ferrors+="task identity: $($_.Exception.Message)"}}
                if($taskName){
                    Owner $f Remove
                    Start-Sleep -Milliseconds 100
                    $taskRemoved=-not [bool](Get-ScheduledTask -TaskName $taskName -ErrorAction SilentlyContinue)
                } else {$ferrors+='task identity missing during cleanup'}
            }
            foreach($p in (Processes $f)){Stop-Process -Id $p.ProcessId -Force -ErrorAction SilentlyContinue}
            foreach($p in (Listener $f)){Stop-Process -Id $p.OwningProcess -Force -ErrorAction SilentlyContinue}
            if(!$f.backend.HasExited){$f.backend.Kill();$f.backend.WaitForExit()};$f.backend.Dispose()
            if(!$f.peer.HasExited){$f.peer.Kill();$f.peer.WaitForExit()};$f.peer.Dispose()
        }catch{$ferrors += "$($f.install): $($_.Exception.Message)"}
        $fixtureCleanup += @{install=$f.install;taskName=$taskName;taskRemoved=$taskRemoved;errors=$ferrors}
    }
    Start-Sleep -Milliseconds 300
    $cleanupProcesses=ProcessSnapshot
    $cleanupListeners=ListenerSnapshot
    $cleanup=@{passed=$false;fixtures=@();leftovers=@();errors=@()}
    foreach($item in $fixtureCleanup){
        $f=$fixtures | Where-Object {$_.install -eq $item.install} | Select-Object -First 1
        $supervisors=@(MatchSupervisors $cleanupProcesses $f);$listeners=@(MatchListeners $cleanupListeners $f);$ssh=@(MatchSsh $cleanupProcesses $f)
        $left=@()
        if($supervisors.Count){$left+='supervisor'}
        if($listeners.Count){$left+='listener'}
        if($ssh.Count){$left+='ssh'}
        if(Get-Process -Id $f.backendPid -ErrorAction SilentlyContinue){$left+='backend'}
        if(Get-Process -Id $f.peerPid -ErrorAction SilentlyContinue){$left+='peer'}
        if($item.taskRemoved -eq $false){$left+='task'}
        if(!$LegacyRed -and $item.taskRemoved -ne $true){$item.errors += 'scheduled task removal not proven'}
        $cleanup.fixtures += @{install=$item.install;taskName=$item.taskName;taskRemoved=$item.taskRemoved;
            leftovers=$left;errors=@($item.errors);supervisors=@($supervisors|ForEach-Object ProcessId);
            listeners=@($listeners|ForEach-Object OwningProcess);ssh=@($ssh|ForEach-Object ProcessId);
            backendPid=$f.backendPid;peerPid=$f.peerPid}
        $cleanup.leftovers += $left
        $cleanup.errors += @($item.errors)
    }
    if(@($cleanup.leftovers).Count -eq 0 -and @($cleanup.errors).Count -eq 0){$cleanup.passed=$true} else {$status='failed'; if(!$failure){$failure='cleanup_leftovers'}}
    $allTraces=[Collections.Generic.List[object]]::new()
    foreach($f in @($a,$c,$d)){ if($f){ [void]$allTraces.Add([object[]]@($f.trace)) } }
    $owners=@($ownerEvidence | Where-Object {$_.name -ne 'B'})
    if(!$owners.Count){
        if($a){$owners+=@{name='A';install=$a.install;traceIndex=0}}
        if($c){$owners+=@{name='C';install=$c.install;traceIndex=1}}
        if($d){$owners+=@{name='D';install=$d.install;traceIndex=2}}
    }
    $controlEvidence=$ownerEvidence | Where-Object {$_.name -eq 'B'} | Select-Object -First 1
    $gaps=@();$collections=@()
    for($i=0;$i -lt $samples.Count;$i++){
        $collections += ([int]$samples[$i].cimMs+[int]$samples[$i].tcpMs+[int]$samples[$i].healthMs)
        if($i){$gaps += [int]($samples[$i].atMs-$samples[$i-1].atMs)}
    }
    $maxGap=if($gaps.Count){($gaps|Measure-Object -Maximum).Maximum}else{0}
    $maxCollection=if($collections.Count){($collections|Measure-Object -Maximum).Maximum}else{0}
    $window=@{startMs=[int]($windowStart*1000);endMs=[int]($windowEnd*1000);pausedToken=$aPause;
      stableSeconds=@{A=[Math]::Round($windowEnd-$readyA,3);C=[Math]::Round($windowEnd-$readyC,3);D=[Math]::Round($windowEnd-$readyD,3)};
      samples=$samples;control=@{name='B';install=$(if($b){$b.install}else{$null});pid=$bPid;
        taskName=$controlEvidence.taskName;identity=$controlEvidence.identity;taskState=$controlEvidence.taskState;desired=$controlEvidence.desired};
      observationBudget=@{intervalMs=$sampleIntervalMs;sampleCount=$samples.Count;maxGapMs=$maxGap;
        maxCollectionMs=$maxCollection;cimCallsPerTick=1;tcpCallsPerTick=1;healthCallsPerTick=1}}
    @{schema=3;status=$status;failure=$failure;legacyRed=[bool]$LegacyRed;fixture=$root;
      trace=@($a.trace);traces=$allTraces;owners=$owners;window=$window;foreignTokens=$foreign;cleanup=$cleanup} |
      ConvertTo-Json -Depth 14 | Set-Content -LiteralPath (Join-Path $EvidenceDir 'report.json') -Encoding utf8
}
