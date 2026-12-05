[CmdletBinding()]
param([string]$RelaySource)
# Which bundle the relay owner uses while an upgrade is half way: the new owner script is in
# place, the staged receipt names the new release, and installation.json still names the
# previous one, whose bundle has no entry-points.json. Beta 1.0.161 failed exactly here.
#
# This checks the decision, so it needs no installer, backend, JVM or scheduled task: a few
# small files stand in for two bundles and the functions are called directly.
$ErrorActionPreference='Stop'
if(!$RelaySource){$RelaySource=Join-Path $PSScriptRoot '../../../../platform/windows/public-sync'}
$RelaySource=(Get-Item -LiteralPath $RelaySource).FullName
$encoding=[Text.UTF8Encoding]::new($false)
$root=[IO.Directory]::CreateDirectory((Join-Path ([IO.Path]::GetTempPath()) ('rd-relay-upgrade-'+[guid]::NewGuid().ToString('N')))).FullName
$passed=0
function Pass([string]$Edge,[string]$Text){$script:passed++;Write-Output "PASS $Edge $Text"}
function Expect-Failure([string]$Edge,[scriptblock]$Action,[string]$Pattern,[string]$Text){
    $message=$null
    try{& $Action|Out-Null}catch{$message=[string]$_.Exception.Message}
    if($null -eq $message){throw "$Edge expected a failure: $Text"}
    if($message -notmatch $Pattern){throw "$Edge failed for another reason: $message"}
    Pass $Edge $Text
}
function New-Bundle([string]$Name,[bool]$DeclaresEntryPoints){
    $bundle=[IO.Directory]::CreateDirectory((Join-Path $root ('bundles/'+$Name))).FullName
    foreach($folder in 'java/bin','lib','relay/lib'){[IO.Directory]::CreateDirectory((Join-Path $bundle $folder))|Out-Null}
    foreach($file in 'java/bin/java.exe','java/bin/javaw.exe'){[IO.File]::WriteAllText((Join-Path $bundle $file),'not a program',$encoding)}
    if($DeclaresEntryPoints){
        $entry=@{schema=1;relaySupervisor=@{mainClass='fixture.RelayMain';jar='relay.jar';lib='relay/lib'}}
        [IO.File]::WriteAllText((Join-Path $bundle 'entry-points.json'),($entry|ConvertTo-Json),$encoding)
    }
    return $bundle
}
function Write-Receipt([string]$Path,[string]$Bundle){
    [IO.Directory]::CreateDirectory((Split-Path -Parent $Path))|Out-Null
    $receipt=@{Java=(Join-Path $Bundle 'java\bin\java.exe');Library=(Join-Path $Bundle 'lib')}
    [IO.File]::WriteAllText($Path,($receipt|ConvertTo-Json),$encoding)
}
try {
    $install=[IO.Directory]::CreateDirectory((Join-Path $root 'install')).FullName
    $relayDir=[IO.Directory]::CreateDirectory((Join-Path $install 'public-sync')).FullName
    $previous=New-Bundle 'previous' $false
    $candidate=New-Bundle 'candidate' $true
    $installed=Join-Path $install 'installation.json'
    $staged=Join-Path $install '.activation-recovery/next/installation.json'
    Write-Receipt $installed $previous
    Write-Receipt $staged $candidate
    $owner=Join-Path $relayDir 'owner.ps1'
    [IO.File]::Copy((Join-Path $RelaySource 'owner.ps1'),$owner)
    $ownerFile=Join-Path $relayDir 'owner.json'
    $token=[guid]::NewGuid().ToString('N')
    # The state a paused, previously running relay leaves behind; its recorded runtime is the
    # installed receipt, which is what used to send every operation to the previous bundle.
    $state=@{schema=1;desired='Running';pause=$token;completedPause='';runtime=$installed}
    [IO.File]::WriteAllText($ownerFile,($state|ConvertTo-Json),$encoding)
    $before=[IO.File]::ReadAllBytes($ownerFile)
    $java=@(Get-Process -Name java,javaw -ErrorAction SilentlyContinue|ForEach-Object Id)

    # RU01: reading state needs no bundle, so the previous release's layout cannot matter.
    $seen=& $owner -Operation Inspect -InstallDir $install
    if($seen.desired -cne 'Running' -or $seen.pause -cne $token -or $seen.taskState -cne 'Absent'){
        throw ('RU01 Inspect misread the persisted state: '+($seen|ConvertTo-Json -Compress))
    }
    if(Compare-Object $before ([IO.File]::ReadAllBytes($ownerFile))){throw 'RU01 Inspect changed the owner file.'}
    if(@(Get-Process -Name java,javaw -ErrorAction SilentlyContinue|Where-Object{$_.Id -notin $java}).Count){
        throw 'RU01 Inspect started a JVM.'
    }
    Pass 'RU01' 'Inspect reads the persisted state while installation.json names a bundle without entry-points.json'

    [IO.File]::Delete($ownerFile)
    $absent=& $owner -Operation Inspect -InstallDir $install
    if($absent.desired -cne 'Stopped' -or $absent.pause -or $absent.runtime){throw 'RU01 a never configured relay is not Stopped.'}
    [IO.File]::WriteAllBytes($ownerFile,$before)
    Pass 'RU01' 'Inspect reports Stopped when the relay was never enabled'

    # RU02: the transaction's own calls name the release being activated. Every call the
    # candidate's hook makes into the owner either only reads state or carries -RuntimePath.
    $hook=[IO.File]::ReadAllText((Join-Path $RelaySource 'activation.ps1'))
    $calls=@([regex]::Matches($hook,'(?m)^.*&\s*\$owner\s+-Operation\s+(\w+).*$'))
    if($calls.Count -lt 5){throw 'RU02 found too few owner calls in activation.ps1; the pattern no longer matches.'}
    foreach($call in $calls){
        $operation=$call.Groups[1].Value
        # Pause runs before activation copies the candidate owner in: it is still the previous
        # release's script pausing its own supervisor.
        if($operation -in 'Inspect','Pause'){continue}
        if($call.Value -notmatch '-RuntimePath\s'){throw "RU02 activation.ps1 calls $operation without naming a release: $($call.Value.Trim())"}
    }
    Pass 'RU02' ("the installation hook names a release in all $($calls.Count) owner calls that drive the supervisor")

    # RU03: the bundle that is named is the bundle that is used.
    . $owner -InstallDir $install -RuntimePath $staged -Operation Resume
    $paths=Get-RelayRuntimePaths
    if($paths.Java -cne (Join-Path $candidate 'java\bin\java.exe') -or
       $paths.Classpath -cne ((Join-Path $candidate 'relay\lib')+'\*') -or $paths.MainClass -cne 'fixture.RelayMain'){
        throw ('RU03 resolved another bundle: '+($paths|ConvertTo-Json -Compress))
    }
    $action=Get-RelayTaskAction
    if($action.Command -cne (Join-Path $candidate 'java\bin\javaw.exe') -or
       !$action.Arguments.EndsWith(' --install-dir "'+$install+'"',[StringComparison]::Ordinal)){
        throw ('RU03 the scheduled action is not the candidate supervisor: '+($action|ConvertTo-Json -Compress))
    }
    Pass 'RU03' 'a named receipt resolves the candidate bundle Java, class path and scheduled action'

    # RU04: outside a transaction the installed release is used; here that is the previous
    # bundle, and the error names it instead of guessing an entry point for it.
    . $owner -InstallDir $install -Operation Start
    Expect-Failure 'RU04' {Get-RelayRuntimePaths} 'does not declare its entry points' 'a bundle without entry-points.json is named in the error, never guessed'

    # RU05: ownership of the scheduled task does not depend on any bundle still existing.
    . $owner -InstallDir $install -Operation Inspect
    function Get-ScheduledTask {
        [pscustomobject]@{State='Ready';Principal=[pscustomobject]@{UserId=$sid};Actions=@($script:taskAction)}
    }
    $gone=Join-Path $root 'bundles/removed/java/bin/javaw.exe'
    $script:taskAction=[pscustomobject]@{Execute=$gone;Arguments=('-cp "x\*" any.Main --install-dir "'+$install+'"')}
    if(!(Get-RelayTask)){throw 'RU05 a supervisor task from a removed bundle was not recognised.'}
    $script:taskAction=[pscustomobject]@{Execute=$powershell;Arguments=$legacyTaskArguments}
    if(!(Get-RelayTask)){throw 'RU05 the previous PowerShell supervisor task was not recognised.'}
    Pass 'RU05' 'the task of a removed bundle and the previous PowerShell task are both recognised as ours'
    $script:taskAction=[pscustomobject]@{Execute=$gone;Arguments='-cp "x\*" any.Main --install-dir "C:\another\installation"'}
    Expect-Failure 'RU05' {Get-RelayTask} 'belongs to another owner' 'a JVM task for another installation is refused'
    $script:taskAction=[pscustomobject]@{Execute='C:\Windows\System32\cmd.exe';Arguments=('/c x --install-dir "'+$install+'"')}
    Expect-Failure 'RU05' {Get-RelayTask} 'belongs to another owner' 'a task running another program is refused'

    Write-Output "PASS relay upgrade decisions RU01-RU05 ($passed assertions) without an installer, backend or JVM"
} finally {
    Remove-Item -LiteralPath $root -Recurse -Force -ErrorAction SilentlyContinue
}
