[CmdletBinding()]
param([string]$InstallDir="$env:LOCALAPPDATA\Reduction",
      [ValidateSet('Start','Stop','Pause','Resume','Runtime','Inspect','Remove')][string]$Operation='Inspect',
      [string]$RuntimePath,[string]$PauseToken)
$ErrorActionPreference='Stop'
$InstallDir=[IO.Path]::GetFullPath($InstallDir).TrimEnd('\')
if ($InstallDir -match '["\r\n]') {throw 'Invalid relay installation path.'}
for($entry=Get-Item -LiteralPath $InstallDir;$entry;$entry=$entry.Parent){
    if($entry.Attributes -band [IO.FileAttributes]::ReparsePoint){throw 'Linked relay installation paths are unsupported.'}
}
$relayDir=Join-Path $InstallDir 'public-sync'
$ownerFile=Join-Path $relayDir 'owner.json'
$sid=[Security.Principal.WindowsIdentity]::GetCurrent().User.Value
$sha=[Security.Cryptography.SHA256]::Create()
try {$identity=[BitConverter]::ToString($sha.ComputeHash([Text.Encoding]::UTF8.GetBytes($sid+"`n"+$InstallDir.ToUpperInvariant()))).Replace('-','').ToLowerInvariant()}
finally {$sha.Dispose()}
$taskName='Reduction-PublicPhoneSync-'+$identity
$stateMutexName='Local\'+$taskName+'-State'
$workerMutexName='Local\'+$taskName+'-Worker'
$workerStopName='Local\'+$taskName+'-Stop'
$workerScript=Join-Path $relayDir 'supervise.ps1'
$powershell=Join-Path $env:SystemRoot 'System32\WindowsPowerShell\v1.0\powershell.exe'
$legacyTaskArguments='-NoProfile -NonInteractive -ExecutionPolicy RemoteSigned -File "'+$workerScript+'" -InstallDir "'+$InstallDir+'"'
function Get-RelayRuntimePaths {
    # This script ships in a bundle beside the supervisor it drives. Run from there it uses
    # that bundle, whatever the receipt says: half way through an upgrade or a rollback the
    # receipt names another release. The copy in the installation directory has no bundle
    # around it and uses the release its receipt names.
    $own=Split-Path -Parent $PSScriptRoot
    $java=$null;$library=$null
    if((Test-Path -LiteralPath (Join-Path $own 'entry-points.json') -PathType Leaf) -and
       (Test-Path -LiteralPath (Join-Path $own 'java\bin\java.exe') -PathType Leaf)){
        $java=Join-Path $own 'java\bin\java.exe';$library=Join-Path $own 'lib'
    } else {
        $runtimeFile=if($RuntimePath){$RuntimePath}else{Join-Path $InstallDir 'installation.json'}
        if(Test-Path -LiteralPath $runtimeFile -PathType Leaf){
            $runtime=Get-Content -LiteralPath $runtimeFile -Raw -Encoding UTF8|ConvertFrom-Json
            if($runtime.PSObject.Properties['Java'] -and $runtime.Java){$java=[string]$runtime.Java}
            if($runtime.PSObject.Properties['Library'] -and $runtime.Library){$library=[string]$runtime.Library}
        }
    }
    $classpath=$null;$mainClass=$null
    if($library){
        $bundle=Split-Path -Parent $library.TrimEnd('\')
        $entryPointsPath=Join-Path $bundle 'entry-points.json'
        if(!(Test-Path -LiteralPath $entryPointsPath -PathType Leaf)){
            throw "The installed bundle does not declare its entry points: $entryPointsPath"
        }
        try {$entryPoints=Get-Content -LiteralPath $entryPointsPath -Raw -Encoding UTF8|ConvertFrom-Json}
        catch {throw "Cannot read the installed entry points file: $entryPointsPath"}
        if($entryPoints.schema -ne 1 -or !$entryPoints.relaySupervisor -or
           !$entryPoints.relaySupervisor.mainClass -or !$entryPoints.relaySupervisor.lib){
            throw "The installed entry points file does not name the relay supervisor: $entryPointsPath"
        }
        $relayLibrary=[string]$entryPoints.relaySupervisor.lib
        if(![IO.Path]::IsPathRooted($relayLibrary)){$relayLibrary=Join-Path $bundle $relayLibrary}
        $classpath=$relayLibrary.TrimEnd('\')+'\*'
        $mainClass=[string]$entryPoints.relaySupervisor.mainClass
    }
    if(!$java){$java=$env:REDUCTION_RELAY_JAVA}
    if(!$classpath){$classpath=$env:REDUCTION_RELAY_CLASSPATH}
    if(!$mainClass){$mainClass=$env:REDUCTION_RELAY_MAIN_CLASS}
    if(!$java -or !$classpath -or !$mainClass){throw 'Relay supervisor runtime is unavailable.'}
    return [pscustomobject]@{Java=$java;Classpath=$classpath;MainClass=$mainClass}
}
function ConvertTo-RelayArgument([string]$Value) {
    if($Value.Length -gt 0 -and $Value -notmatch '[\s"]'){return $Value}
    $builder=[Text.StringBuilder]::new()
    [void]$builder.Append('"')
    $slashes=0
    foreach($character in $Value.ToCharArray()){
        if($character -eq [char]'\'){$slashes++;continue}
        if($character -eq [char]'"'){
            [void]$builder.Append([char]'\',2*$slashes+1)
            [void]$builder.Append('"')
        } else {
            [void]$builder.Append([char]'\',$slashes)
            [void]$builder.Append($character)
        }
        $slashes=0
    }
    [void]$builder.Append([char]'\',2*$slashes)
    [void]$builder.Append('"')
    return $builder.ToString()
}
# Runs one program to its end and returns what it wrote. Both streams are drained while it
# runs: reading one to its end first leaves the other's pipe full, and a child that fails with
# a long error then waits on us while we wait on it. A limit of 0 means no limit.
function Invoke-RelayProcess([string]$FileName,[string]$ArgumentLine,[int]$LimitMilliseconds=0) {
    $start=[Diagnostics.ProcessStartInfo]::new()
    $start.FileName=$FileName
    $start.Arguments=$ArgumentLine
    $start.UseShellExecute=$false
    $start.CreateNoWindow=$true
    $start.WorkingDirectory=$InstallDir
    $start.RedirectStandardOutput=$true
    $start.RedirectStandardError=$true
    $start.StandardOutputEncoding=[Text.Encoding]::UTF8
    $start.StandardErrorEncoding=[Text.Encoding]::UTF8
    $process=$null
    try {
        $process=[Diagnostics.Process]::Start($start)
        $output=$process.StandardOutput.ReadToEndAsync()
        $errors=$process.StandardError.ReadToEndAsync()
        if($LimitMilliseconds -gt 0 -and !$process.WaitForExit($LimitMilliseconds)){
            try{$process.Kill()}catch{}
            throw ('Relay supervisor did not finish within '+[int]($LimitMilliseconds/1000)+' seconds.')
        }
        $process.WaitForExit()
        return [pscustomobject]@{ExitCode=$process.ExitCode;Output=$output.GetAwaiter().GetResult();Errors=$errors.GetAwaiter().GetResult()}
    } finally {if($process){$process.Dispose()}}
}
function Invoke-RelaySupervisor([string[]]$Arguments) {
    $runtime=Get-RelayRuntimePaths
    $command=@('-Dfile.encoding=UTF-8','-Dsun.stdout.encoding=UTF-8','-Dsun.stderr.encoding=UTF-8',
        '-cp',$runtime.Classpath,$runtime.MainClass,'--install-dir',$InstallDir)+@($Arguments)
    # An operation answers in seconds; without arguments this is the supervisor itself, which runs until stopped.
    $limit=if($Arguments.Count){120000}else{0}
    $ran=Invoke-RelayProcess $runtime.Java (($command|ForEach-Object {ConvertTo-RelayArgument ([string]$_)}) -join ' ') $limit
    $exitCode=$ran.ExitCode;$stdout=$ran.Output;$stderr=$ran.Errors
    if($exitCode -eq 2){
        $reason=$null
        try {$reason=($stdout|ConvertFrom-Json).reason}catch{}
        if($reason){throw [string]$reason}
    }
    if($exitCode -ne 0){
        $lines=@($stderr -split "`r?`n"|Where-Object {$_ -ne ''})
        if($lines.Count){throw [string]$lines[$lines.Count-1]}
        throw ('Relay supervisor failed with exit code '+$exitCode+'.')
    }
    return $stdout
}
function Get-RelayTaskAction {
    $runtime=Get-RelayRuntimePaths
    $javaw=Join-Path (Split-Path -Parent $runtime.Java) 'javaw.exe'
    $command=if(Test-Path -LiteralPath $javaw -PathType Leaf){$javaw}else{$runtime.Java}
    $arguments='-cp "'+$runtime.Classpath+'" '+$runtime.MainClass+' --install-dir "'+$InstallDir+'"'
    return [pscustomobject]@{Command=$command;Arguments=$arguments}
}
function Get-RelayTask {
    $task=Get-ScheduledTask -TaskName $taskName -ErrorAction SilentlyContinue
    if($task){
        $actions=@($task.Actions)
        $user=$task.Principal.UserId
        $userSid=try {([Security.Principal.NTAccount]::new($user)).Translate([Security.Principal.SecurityIdentifier]).Value}catch{$user}
        if($actions.Count -ne 1 -or $userSid -cne $sid){throw 'Relay scheduled task belongs to another owner.'}
        $action=$actions[0]
        # The task name carries this owner's identity and the principal is this user. A
        # supervisor task is a JVM run for this installation; which bundle it runs from is not
        # part of ownership, because that bundle can be the previous release's.
        $isCurrent=((Split-Path -Leaf ([string]$action.Execute)) -in @('java.exe','javaw.exe')) -and
            ([string]$action.Arguments).EndsWith(' --install-dir "'+$InstallDir+'"',[StringComparison]::Ordinal)
        # The shipped task used to run supervise.ps1 under powershell.exe.
        $isLegacy=($action.Execute -ieq $powershell -and $action.Arguments -ceq $legacyTaskArguments)
        if(!$isCurrent -and !$isLegacy){throw 'Relay scheduled task belongs to another owner.'}
    }
    return $task
}
function Ensure-RelayTask {
    $task=Get-RelayTask
    if($task){
        $expected=Get-RelayTaskAction
        $action=@($task.Actions)[0]
        if($action.Execute -ieq $expected.Command -and $action.Arguments -ceq $expected.Arguments){return}
        # Only the exact old supervise.ps1 action reaches this point; replace it in place.
        Unregister-ScheduledTask -TaskName $taskName -Confirm:$false
    }
    $action=Get-RelayTaskAction
    $escape={param($v)[Security.SecurityElement]::Escape($v)}
    $start=[DateTime]::Now.AddMinutes(1).ToString('yyyy-MM-ddTHH:mm:ss')
    $xml=@"
<?xml version="1.0" encoding="UTF-16"?>
<Task version="1.2" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
 <RegistrationInfo><Description>Reduction phone relay $identity</Description></RegistrationInfo>
 <Triggers><LogonTrigger><Enabled>true</Enabled><UserId>$sid</UserId></LogonTrigger><TimeTrigger><Repetition><Interval>PT1M</Interval><StopAtDurationEnd>false</StopAtDurationEnd></Repetition><StartBoundary>$start</StartBoundary><Enabled>true</Enabled></TimeTrigger></Triggers>
 <Principals><Principal id="Owner"><UserId>$sid</UserId><LogonType>InteractiveToken</LogonType><RunLevel>LeastPrivilege</RunLevel></Principal></Principals>
 <Settings><MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy><DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries><StopIfGoingOnBatteries>false</StopIfGoingOnBatteries><AllowHardTerminate>true</AllowHardTerminate><StartWhenAvailable>true</StartWhenAvailable><Enabled>false</Enabled><ExecutionTimeLimit>PT0S</ExecutionTimeLimit><RestartOnFailure><Interval>PT1M</Interval><Count>3</Count></RestartOnFailure><Hidden>true</Hidden></Settings>
 <Actions Context="Owner"><Exec><Command>$(& $escape $action.Command)</Command><Arguments>$(& $escape $action.Arguments)</Arguments></Exec></Actions>
</Task>
"@
    Register-ScheduledTask -TaskName $taskName -Xml $xml -Force | Out-Null
    $null=Get-RelayTask
}
function Stop-RelayWorker {
    $task=Get-RelayTask
    if($task){Disable-ScheduledTask -TaskName $taskName|Out-Null}
    # A pre-supervisor worker only understands its named event and mutex; keep both so an
    # upgrade can stop it after the supervisor operation already wrote the new intent.
    try {$signal=[Threading.EventWaitHandle]::OpenExisting($workerStopName)}catch [Threading.WaitHandleCannotBeOpenedException]{$signal=$null}
    if($signal){try{$null=$signal.Set()}finally{$signal.Dispose()}}
    $guard=[Threading.Mutex]::new($false,$workerMutexName)
    try {
        # HTTP requests have a 60-second deadline; keep the worker's job alive until drained.
        try{$held=$guard.WaitOne(75000)}catch [Threading.AbandonedMutexException]{$held=$true}
        if(!$held){throw 'Relay supervisor exit is unconfirmed.'}
        $guard.ReleaseMutex()
    } finally {$guard.Dispose()}
    if($task -and (Get-RelayTask).State -eq 'Running'){Stop-ScheduledTask -TaskName $taskName}
}
function Start-RelayWorker {
    Ensure-RelayTask
    Enable-ScheduledTask -TaskName $taskName|Out-Null
    Start-ScheduledTask -TaskName $taskName
}
# The supervisor shares identity/state definitions; only this entry point mutates desired state.
if($MyInvocation.InvocationName -eq '.'){return}
$guard=[Threading.Mutex]::new($false,$stateMutexName);$held=$false
try {
    try{$held=$guard.WaitOne(90000)}catch [Threading.AbandonedMutexException]{$held=$true}
    if(!$held){throw 'Relay owner state is busy.'}
    if($Operation -eq 'Inspect'){
        $task=Get-RelayTask
        $state=Invoke-RelaySupervisor @('--operation','Inspect')|ConvertFrom-Json
        $runtime=if(Test-Path -LiteralPath $ownerFile){[string]$state.runtime}else{''}
        [pscustomobject]@{identity=$identity;taskName=$taskName;desired=[string]$state.desired;pause=[string]$state.pause;runtime=$runtime;taskState=if($task){[string]$task.State}else{'Absent'}}
        return
    }
    $arguments=@('--operation',$Operation)
    if($Operation -in @('Pause','Resume')){$arguments+=@('--pause-token',[string]$PauseToken)}
    if($RuntimePath){$arguments+=@('--runtime-path',[IO.Path]::GetFullPath($RuntimePath))}
    $result=Invoke-RelaySupervisor $arguments
    switch($Operation){
        Start {Start-RelayWorker}
        Stop {Stop-RelayWorker}
        Pause {Stop-RelayWorker}
        Resume {
            $state=$result|ConvertFrom-Json
            if($state.desired -ceq 'Running'){Start-RelayWorker}else{Stop-RelayWorker}
        }
        Runtime {}
        Remove {
            Stop-RelayWorker
            if(Get-RelayTask){Unregister-ScheduledTask -TaskName $taskName -Confirm:$false}
        }
    }
} finally {if($held){$guard.ReleaseMutex()};$guard.Dispose()}
