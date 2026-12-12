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
    $bundleOwner=Join-Path ([IO.Directory]::CreateDirectory((Join-Path $candidate 'public-sync')).FullName) 'owner.ps1'
    [IO.File]::Copy((Join-Path $RelaySource 'owner.ps1'),$bundleOwner)
    $owner=Join-Path $relayDir 'owner.ps1'
    [IO.File]::Copy((Join-Path $RelaySource 'owner.ps1'),$owner)
    function Assert-Candidate($Paths,[string]$Edge){
        if($Paths.Java -cne (Join-Path $candidate 'java\bin\java.exe') -or
           $Paths.Classpath -cne ((Join-Path $candidate 'relay\lib')+'\*') -or $Paths.MainClass -cne 'fixture.RelayMain'){
            throw ("$Edge resolved another bundle: "+($Paths|ConvertTo-Json -Compress))
        }
    }

    # RU01: run from its bundle, the owner uses that bundle for every operation, while
    # installation.json still names a release without entry-points.json.
    foreach($operation in 'Inspect','Stop','Pause','Remove','Start','Resume','Runtime'){
        . $bundleOwner -InstallDir $install -Operation $operation
        Assert-Candidate (Get-RelayRuntimePaths) "RU01 $operation"
    }
    $action=Get-RelayTaskAction
    if($action.Command -cne (Join-Path $candidate 'java\bin\javaw.exe') -or
       !$action.Arguments.EndsWith(' --install-dir "'+$install+'"',[StringComparison]::Ordinal)){
        throw ('RU01 the scheduled action is not the candidate supervisor: '+($action|ConvertTo-Json -Compress))
    }
    Pass 'RU01' 'the bundle owner uses its own bundle for all seven operations while installation.json names the previous release'

    # RU02: the installation hook drives the relay through its own bundle's owner. The installed
    # copy is called only to hand the relay back after a rollback restored the previous release.
    $hook=[IO.File]::ReadAllText((Join-Path $RelaySource 'activation.ps1'))
    $direct=@([regex]::Matches($hook,'(?m)^.*&\s*\$owner\s+-Operation.*$'))
    if($direct.Count){throw ('RU02 activation.ps1 calls the installed owner directly: '+$direct[0].Value.Trim())}
    $driven=@([regex]::Matches($hook,'&\s*\$(bundleOwner|actor)\s+-Operation\s+(\w+)'))
    if($driven.Count -lt 8){throw 'RU02 found too few owner calls in activation.ps1; the pattern no longer matches.'}
    if($hook -notmatch [regex]::Escape("`$actor=if(`$Operation -eq 'activate'){`$bundleOwner}else{`$owner}")){
        throw 'RU02 the hand-back to the installed owner is no longer limited to restore.'
    }
    Pass 'RU02' ("the hook makes all $($driven.Count) owner calls through its own bundle, except the hand-back after a rollback")

    # RU03: the installed copy has no bundle around it; it uses the named receipt, else the installed one.
    . $owner -InstallDir $install -RuntimePath $staged -Operation Resume
    Assert-Candidate (Get-RelayRuntimePaths) 'RU03'
    Pass 'RU03' 'the installed copy resolves the receipt it is given'

    # RU04: pointed at a release without a supervisor of this kind, it names the file instead of guessing.
    . $owner -InstallDir $install -Operation Start
    Expect-Failure 'RU04' {Get-RelayRuntimePaths} 'does not declare its entry points' 'a bundle without entry-points.json is named in the error, never guessed'

    # RU05: ownership of the scheduled task does not depend on any bundle still existing.
    . $bundleOwner -InstallDir $install -Operation Inspect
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

    # RU06: a supervisor that fails with a long error cannot hang the installation. 200 000
    # characters overflow the error pipe several times; reading one stream to its end first never returns.
    $loud='-NoProfile -NonInteractive -Command "[Console]::Error.Write([string]::new([char]120,200000));[Console]::Out.Write(''said'');exit 7"'
    $watch=[Diagnostics.Stopwatch]::StartNew()
    $ran=Invoke-RelayProcess $powershell $loud 60000
    if($ran.ExitCode -ne 7 -or $ran.Output -cne 'said' -or $ran.Errors.Length -ne 200000){
        throw ('RU06 lost output: exit '+$ran.ExitCode+', '+$ran.Output.Length+' out, '+$ran.Errors.Length+' err')
    }
    Pass 'RU06' ('a failing program with 200 000 characters of error output returns in '+[int]$watch.Elapsed.TotalSeconds+' s with both streams complete')
    Expect-Failure 'RU06' {Invoke-RelayProcess $powershell '-NoProfile -NonInteractive -Command "Start-Sleep 30"' 1500} 'did not finish within' 'a program that never answers is stopped at the limit'

    Write-Output "PASS relay upgrade decisions RU01-RU06 ($passed assertions) without an installer, backend or JVM"
} finally {
    try { Remove-Item -LiteralPath $root -Recurse -Force -ErrorAction Stop }
    catch { Write-Warning "Relay upgrade fixture cleanup failed: $($_.Exception.Message)" }
}
