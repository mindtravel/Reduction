[CmdletBinding()]
param([Parameter(Mandatory)][string]$Python,[string]$RelaySource,[string]$PreviousInstaller,[string]$CandidateInstaller,[string]$PreviousSupervisor,[string]$RelayJava,[string]$RelayLibrary,[string]$RelayMainClass)
$ErrorActionPreference='Stop'
. (Join-Path $PSScriptRoot 'package-input.ps1')
if (!$RelaySource) { $RelaySource=Join-Path $PSScriptRoot '../../../../platform/windows/public-sync' }
$RelaySource=(Get-Item -LiteralPath $RelaySource).FullName
$module=Join-Path $RelaySource 'activation.ps1'
$root=[IO.Directory]::CreateDirectory((Join-Path $env:TEMP ('rd-relay-'+[guid]::NewGuid().ToString('N')))).FullName
$install=[IO.Directory]::CreateDirectory((Join-Path $root 'install')).FullName
$dir=[IO.Directory]::CreateDirectory((Join-Path $install 'public-sync')).FullName
[IO.File]::WriteAllText((Join-Path $install 'isolated-fixture'),'disposable')
$config=Join-Path $install 'public-sync.json'
$adapter=Join-Path $dir 'serve.py'
$supervisor=Join-Path $dir 'supervise.ps1'
$version=Join-Path $install 'version'
$pending=Join-Path $install '.activation-recovery'
$encoding=New-Object Text.UTF8Encoding $false
if ([bool]$PreviousInstaller -ne [bool]$CandidateInstaller) { throw 'Both package installers are required for an upgrade test.' }
function FileHash([string]$p) { (Get-FileHash -LiteralPath $p).Hash }
function Port {
    $p=[Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback,0)
    try { $p.Start(); return [int]$p.LocalEndpoint.Port } finally { $p.Stop() }
}
function Await([scriptblock]$Check,[string]$Label) {
    $end=[DateTime]::UtcNow.AddSeconds(35)
    do { try { if (& $Check) { return } } catch { }; Start-Sleep -Milliseconds 200 } while ([DateTime]::UtcNow -lt $end)
    throw "Timed out waiting for $Label."
}
function Step([string]$Action,[string]$Folder=$pending,[switch]$Ready) {
    & $module -Operation $Action -InstallDir $install -Folder $Folder -BackendPort $backendPort -BackendReady:$Ready
}
function New-Receipt {
    $stage=[IO.Directory]::CreateDirectory((Join-Path $install ('.activation-prepare-'+[guid]::NewGuid().ToString('N')))).FullName
    Step capture $stage
    [IO.Directory]::Move($stage,$pending)
}
function Retire {
    $retired=Join-Path $install ('.activation-finished-'+[guid]::NewGuid().ToString('N'))
    [IO.Directory]::Move($pending,$retired)
    Step finish $retired
    [IO.Directory]::Delete($retired)
}
function Request([string]$Path,$Body=$null) {
    $params=@{Uri=("http://127.0.0.1:"+$port+$Path);Headers=@{Authorization='Bearer '+$token;'X-Reduction'='1'};TimeoutSec=5}
    if($Body){$params.Method='Post';$params.ContentType='application/json';$params.Body=($Body|ConvertTo-Json -Compress)}
    Invoke-RestMethod @params
}
$port=Port
do { $backendPort=Port } while ($backendPort -eq $port)
$backend=$null
$watch=$null
$foreign=$null
try {
    New-Receipt
    foreach($action in 'pause','activate','restore'){ Step $action }
    if((Get-ChildItem -LiteralPath $pending -Force | Measure-Object).Count){throw 'Unconfigured relay acquired state.'}
    Retire
    if ($CandidateInstaller) {
        $PreviousInstaller=(Get-Item -LiteralPath $PreviousInstaller).FullName
        $CandidateInstaller=(Get-Item -LiteralPath $CandidateInstaller).FullName
        $priorManifest=Get-Content -Raw -Encoding UTF8 -LiteralPath (Join-Path (Split-Path $PreviousInstaller) 'bundle/release-manifest.json') | ConvertFrom-Json
        $nextManifest=Get-Content -Raw -Encoding UTF8 -LiteralPath (Join-Path (Split-Path $CandidateInstaller) 'bundle/release-manifest.json') | ConvertFrom-Json
        if ($priorManifest.schema -ne 2 -or $nextManifest.schema -ne 2 -or $nextManifest.publicRelayRecovery -ne 1) { throw 'Supply two current Windows package installers with relay recovery.' }
        $userData=[IO.Directory]::CreateDirectory((Join-Path $root 'profile')).FullName
        & $PreviousInstaller -InstallDir $install -DataHome $userData -BackendPort $backendPort -BackendOnly -DesktopShortcut Disabled -Startup Disabled -GlobalKeys Disabled
    }
    $token=[guid]::NewGuid().ToString('N')+[guid]::NewGuid().ToString('N')
    $tokenFile=Join-Path $install 'fixture-token'
    $identity=Join-Path $install 'fixture-identity'
    $pins=Join-Path $install 'fixture-hosts'
    [IO.File]::WriteAllText($tokenFile,$token,$encoding)
    [IO.File]::WriteAllText($identity,'synthetic identity only',$encoding)
    [IO.File]::WriteAllText($pins,'synthetic pinned host only',$encoding)
    $cfg=@{Host='unreachable.invalid';Port=22;LocalPort=$port;BackendPort=$backendPort;InterfaceAlias='fixture';
           IdentityFile=$identity;KnownHostsFile=$pins;TokenFile=$tokenFile}
    [IO.File]::WriteAllText($config,($cfg|ConvertTo-Json),$encoding)
    $image=(& $Python -B -I -c 'import sys; print(sys._base_executable)').Trim()
    [IO.File]::WriteAllText((Join-Path $install 'fixture-python'),$image,$encoding)
    if (!$CandidateInstaller) {
        $runtime=@{Python=$image;Library=(Join-Path $install 'lib')}
        if($RelayJava){$runtime.Java=$RelayJava}
        if($RelayLibrary -and $RelayMainClass){
            $entryPoints=@{schema=1;relaySupervisor=@{mainClass=$RelayMainClass;lib=$RelayLibrary}}
            [IO.File]::WriteAllText((Join-Path $install 'entry-points.json'),($entryPoints|ConvertTo-Json),$encoding)
        }
        [IO.File]::WriteAllText((Join-Path $install 'installation.json'),($runtime|ConvertTo-Json),$encoding)
    }
    $preexisting=(Get-Content -LiteralPath (Join-Path $RelaySource 'serve.py') -Raw -Encoding UTF8).Replace('personal-library-v3','personal-library-v2')
    [IO.File]::WriteAllText($adapter,$preexisting,$encoding)
    # Use the shipped scheduler owner and supervisor; no replacement watcher.
    $lifecycle=Join-Path $dir 'owner.ps1'
    if($PreviousSupervisor){
        $prior=[IO.File]::ReadAllText((Get-Item -LiteralPath $PreviousSupervisor).FullName)
        $prior=$prior.Replace('Reduction-PublicPhoneSync','Reduction-PublicPhoneSync-Upgrade-'+[guid]::NewGuid().ToString('N'))
        [IO.File]::WriteAllText($supervisor,$prior,$encoding)
    }else{
        Copy-Item -LiteralPath (Join-Path $RelaySource 'supervise.ps1') -Destination $supervisor
        Copy-Item -LiteralPath (Join-Path $RelaySource 'owner.ps1') -Destination $lifecycle
    }
    $hashes=@{}
    foreach($f in $config,$tokenFile,$identity,$pins){$hashes[$f]=FileHash $f}
    $supervisorDigest=FileHash $supervisor
    $oldDigest=FileHash $adapter
    $newDigest=FileHash (Join-Path $RelaySource 'serve.py')
    [IO.File]::WriteAllText($version,'personal-library-v2',$encoding)
    $backendScript=(Get-Item -LiteralPath (Join-Path $PSScriptRoot 'windows-relay-backend.py')).FullName
    if (!$CandidateInstaller) { $backend=Start-Process -FilePath $image -ArgumentList ('-B -I "'+$backendScript+'" '+$backendPort+' "'+$install+'"') -WindowStyle Hidden -PassThru }
    $ps=Join-Path $env:SystemRoot 'System32/WindowsPowerShell/v1.0/powershell.exe'
    if($PreviousSupervisor){$null=Start-Process -FilePath $ps -ArgumentList ('-NoProfile -ExecutionPolicy Bypass -File "'+$supervisor+'" -InstallDir "'+$install+'"') -WindowStyle Hidden -PassThru}
    else{& $lifecycle -Operation Start -InstallDir $install}
    $watch=$true
    Await { (Request '/personal/health').protocol -ceq 'personal-library-v2' } 'legacy local relay'
    if ($CandidateInstaller) {
        $fault=@{hit=$false}
        & {
            function Get-CimInstance {
                [CmdletBinding()] param([Parameter(Position=0)][string]$ClassName,[string]$Filter)
                if (!$fault.hit -and $Filter -eq "Name='java.exe'" -and (Test-Path -LiteralPath (Join-Path $pending 'public-relay-state.json'))) {
                    $identity=try { Invoke-RestMethod -Uri "http://127.0.0.1:$backendPort/runtime-identity.json" -TimeoutSec 1 } catch { $null }
                    if ($identity.releaseId -eq $nextManifest.releaseId) {
                        $fault.hit=$true
                        throw 'Fixture: fail once after the candidate started.'
                    }
                }
                CimCmdlets\Get-CimInstance @PSBoundParameters
            }
            $failed=$false
            try { & $CandidateInstaller -InstallDir $install -DataHome $userData -BackendPort $backendPort -BackendOnly -DesktopShortcut Disabled -Startup Disabled -GlobalKeys Disabled }
            catch { if (!$fault.hit) { throw }; $failed=$true }
            if (!$failed) { throw 'The packaged installer did not encounter its test failure.' }
        }
        $identity=Invoke-RestMethod -Uri "http://127.0.0.1:$backendPort/runtime-identity.json" -TimeoutSec 5
        if ($identity.releaseId -cne $priorManifest.releaseId -or (Test-Path -LiteralPath $pending) -or
            (FileHash $adapter) -cne $oldDigest -or (Request '/personal/health').protocol -cne 'personal-library-v2') {
            throw 'The package rollback did not restore the original active relay and backend.'
        }
        & $CandidateInstaller -InstallDir $install -DataHome $userData -BackendPort $backendPort -BackendOnly -DesktopShortcut Disabled -Startup Disabled -GlobalKeys Disabled
        $identity=Invoke-RestMethod -Uri "http://127.0.0.1:$backendPort/runtime-identity.json" -TimeoutSec 5
        if ($identity.releaseId -cne $nextManifest.releaseId -or (FileHash $adapter) -cne $newDigest -or
            (Request '/personal/health').protocol -cne 'personal-library-v3') { throw 'Packaged relay cutover failed.' }
        foreach($f in $hashes.Keys){if((FileHash $f) -cne $hashes[$f]){throw 'The packaged upgrade changed relay configuration or credentials.'}}
        $installedRuntime=Get-Content -Raw -Encoding UTF8 -LiteralPath (Join-Path $install 'installation.json') | ConvertFrom-Json
        $installedBundle=Split-Path -Parent $installedRuntime.Library
        . (Join-Path $installedBundle 'windows-release.ps1')
        Assert-ReleaseIdentity $identity (Read-ReleaseManifest $installedBundle -VerifyFiles)
        Write-Output ("PASS actual installed B payload stayed sealed after configured relay startup and health: "+$installedBundle)
        Write-Output 'PASS real package .125 relay rollback and verified v3 upgrade with identical supervisor, credentials and ports'
        return
    }
    New-Receipt
    Step pause
    $pausedDigest=FileHash $adapter
    if($pausedDigest -in @($oldDigest,$newDigest)){throw 'Adapter was not quiesced.'}
    [IO.File]::WriteAllText($version,'personal-library-v3',$encoding)
    Step activate -Ready
    if((FileHash $adapter) -cne $newDigest -or (Request '/personal/health').protocol -cne 'personal-library-v3'){throw 'New adapter did not serve v3.'}
    $packet=@{protocol='personal-original-v1';nonce=[Convert]::ToBase64String((New-Object byte[] 12));body=[Convert]::ToBase64String((New-Object byte[] 16))}
    $result=Request '/personal/parts' $packet
    if($result.protocol -cne $packet.protocol -or (Get-Content -LiteralPath (Join-Path $install 'last-route') -Raw) -cne '/personal/parts'){throw 'New original-part route did not reach the original backend.'}
    # The incoming socket disappears with the listener. Its outbound curl can still own a backend write.
    # Interrupt the first pause and prove a retry drains the orphan using the durable parent receipt.
    Add-Type -AssemblyName System.Net.Http
    $http=[Net.Http.HttpClient]::new()
    $http.DefaultRequestHeaders.Add('X-Reduction','1')
    $http.DefaultRequestHeaders.Authorization=[Net.Http.Headers.AuthenticationHeaderValue]::new('Bearer',$token)
    $content=[Net.Http.StringContent]::new(($packet|ConvertTo-Json -Compress),[Text.Encoding]::UTF8,'application/json')
    $pauser=$null; $listenerHandle=$null; $curlHandle=$null
    $release=Join-Path $install 'finish-request'
    try {
        [IO.File]::WriteAllText((Join-Path $install 'hold-request'),'hold')
        $incoming=$http.PostAsync("http://127.0.0.1:$port/personal/parts",$content)
        Await { Test-Path -LiteralPath (Join-Path $install 'request-started') } 'held outbound request'
        $owner=(Get-NetTCPConnection -State Listen -LocalPort $port | Select-Object -First 1).OwningProcess
        $listenerHandle=Get-Process -Id $owner; $null=$listenerHandle.Handle
        $outbound=@(Get-CimInstance Win32_Process -Filter "ParentProcessId=$owner AND Name='curl.exe'")
        if ($outbound.Count -ne 1) { throw 'Expected a dedicated outbound request.' }
        $curlHandle=Get-Process -Id $outbound[0].ProcessId; $null=$curlHandle.Handle
        $argsForPause='-NoProfile -NonInteractive -ExecutionPolicy Bypass -File "'+$module+'" -Operation pause -InstallDir "'+$install+'" -Folder "'+$pending+'" -BackendPort '+$backendPort
        $pauseError=Join-Path $root 'pause.err.log'
        $pauser=Start-Process -FilePath $ps -ArgumentList $argsForPause -WindowStyle Hidden -PassThru -RedirectStandardError $pauseError
        $null=$pauser.Handle
        Await {$pauser.HasExited -or $listenerHandle.HasExited} 'old listener exit'
        if($pauser.HasExited -and $pauser.ExitCode -ne 0){throw ('Pause failed: '+[IO.File]::ReadAllText($pauseError))}
        if ($pauser.HasExited -or $curlHandle.HasExited) { throw 'The first pause failed to own its outstanding request.' }
        $pauser.Kill(); $pauser.WaitForExit(); $pauser.Dispose(); $pauser=$null
        $record=Join-Path $pending 'public-relay-state.json'
        $written=(Get-Item -LiteralPath $record).LastWriteTimeUtc
        $pauser=Start-Process -FilePath $ps -ArgumentList $argsForPause -WindowStyle Hidden -PassThru -RedirectStandardError $pauseError
        $null=$pauser.Handle
        Await { (Get-Item -LiteralPath $record).LastWriteTimeUtc -gt $written } 'retry process receipt'
        if ($pauser.WaitForExit(1200) -or $curlHandle.HasExited) { throw 'A retried pause forgot the original outbound request.' }
        [IO.File]::WriteAllText($release,'finish')
        if (!$pauser.WaitForExit(15000) -or $pauser.ExitCode -ne 0 -or !$curlHandle.HasExited) { throw ('Retried relay pause did not verify outbound exit. Pause exited='+$pauser.HasExited+' code='+$(if($pauser.HasExited){$pauser.ExitCode}else{'pending'})+' curl exited='+$curlHandle.HasExited+'; '+[IO.File]::ReadAllText($pauseError)) }
    } finally {
        [IO.File]::WriteAllText($release,'finish')
        if($pauser){if(!$pauser.HasExited){$null=$pauser.WaitForExit(15000)};$pauser.Dispose()}
        if($listenerHandle){$listenerHandle.Dispose()}; if($curlHandle){$curlHandle.Dispose()}
        $content.Dispose(); $http.Dispose()
    }
    Write-Output 'PASS interrupted relay quiescence retained the original outbound request until its exit on retry'
    [IO.File]::WriteAllText($version,'personal-library-v2',$encoding)
    Step restore -Ready
    if((FileHash $adapter) -cne $oldDigest -or (FileHash $supervisor) -cne $supervisorDigest -or (Request '/personal/health').protocol -cne 'personal-library-v2'){throw 'Previous adapter/owner was not restored.'}
    foreach($f in $hashes.Keys){if((FileHash $f) -cne $hashes[$f]){throw 'Relay binding or credential changed.'}}
    Retire
    if(Test-Path -LiteralPath $lifecycle){& $lifecycle -Operation Stop -InstallDir $install}else{& $supervisor -InstallDir $install -Stop}
    New-Receipt
    Step pause
    Step activate
    if(Get-NetTCPConnection -State Listen -LocalPort $port -ErrorAction SilentlyContinue){throw 'Stopped relay was started.'}
    Step pause
    Step restore
    Retire
    $foreign=[Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback,$port)
    $foreign.Start()
    $stage=[IO.Directory]::CreateDirectory((Join-Path $install ('.activation-prepare-'+[guid]::NewGuid().ToString('N')))).FullName
    $refused=$false
    try {Step capture $stage} catch {if("$($_.Exception.Message)" -notmatch 'different process'){throw};$refused=$true}
    if(!$refused -or !$foreign.Server.IsBound -or (FileHash $adapter) -cne $oldDigest){throw 'Unrelated listener was disturbed.'}
    Write-Output 'PASS configured relay v2 to v3 health and original parts, quiescence and exact rollback, unchanged bindings, stopped/unconfigured and foreign listener isolation'
} catch {
    $failure = $_
    throw
} finally {
    if($CandidateInstaller -and (Test-Path -LiteralPath $pending -PathType Container) -and (Test-Path -LiteralPath (Join-Path $pending 'transaction.json'))){
        try { & $CandidateInstaller -InstallDir $install -Recover }
        catch { Write-Warning "Relay recovery cleanup failed: $($_.Exception.Message)" }
    }
    if($foreign){try{$foreign.Stop()}catch{Write-Warning "Relay listener cleanup failed: $($_.Exception.Message)"}}
    if($watch){
        try {
            if(Test-Path -LiteralPath $lifecycle){& $lifecycle -Operation Remove -InstallDir $install}else{& $supervisor -InstallDir $install -Stop}
        } catch { Write-Warning "Relay supervisor cleanup failed: $($_.Exception.Message)" }
    }
    if($backend){
        try { if(!$backend.HasExited){$backend.Kill();$backend.WaitForExit()};$backend.Dispose() }
        catch { Write-Warning "Relay backend cleanup failed: $($_.Exception.Message)" }
    }
    if($CandidateInstaller -and (Test-Path -LiteralPath (Join-Path $install 'start-windows.ps1'))){
        try { & (Join-Path $install 'start-windows.ps1') -InstallDir $install -Stop }
        catch { Write-Warning "Relay launcher cleanup failed: $($_.Exception.Message)" }
    }
    try {
        $absolute=(Get-Item -LiteralPath $root).FullName
        if([IO.Path]::GetDirectoryName($absolute) -eq (Get-Item -LiteralPath $env:TEMP).FullName -and [IO.Path]::GetFileName($absolute) -match '^rd-relay-[a-f0-9]{32}$'){
            Remove-Item -LiteralPath $absolute -Recurse -Force
        }
    } catch { Write-Warning "Relay fixture cleanup failed: $($_.Exception.Message)" }
    Write-PendingRecovery $install $failure
}
