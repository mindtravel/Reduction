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
$taskArguments='-NoProfile -NonInteractive -ExecutionPolicy RemoteSigned -File "'+$workerScript+'" -InstallDir "'+$InstallDir+'"'
function Read-RelayOwner {
    if(!(Test-Path -LiteralPath $ownerFile)){return $null}
    $item=Get-Item -LiteralPath $ownerFile
    if($item.PSIsContainer -or ($item.Attributes -band [IO.FileAttributes]::ReparsePoint)){throw 'Invalid relay owner file.'}
    $value=Get-Content -LiteralPath $ownerFile -Raw -Encoding UTF8|ConvertFrom-Json
    if($value.schema -ne 1 -or $value.identity -cne $identity -or $value.desired -cnotin @('Running','Stopped') -or
       ($value.pause -and $value.pause -cnotmatch '^[a-f0-9]{32}$') -or ![IO.Path]::IsPathRooted($value.runtime)) {throw 'Invalid relay owner state.'}
    return $value
}
function Write-RelayOwner($Value) {
    $temp=$ownerFile+'.'+[guid]::NewGuid().ToString('N')+'.tmp'
    try {
        [IO.File]::WriteAllText($temp,($Value|ConvertTo-Json),[Text.UTF8Encoding]::new($false))
        if(Test-Path -LiteralPath $ownerFile){[IO.File]::Replace($temp,$ownerFile,$temp+'.previous')}else{[IO.File]::Move($temp,$ownerFile)}
    } finally {[IO.File]::Delete($temp);[IO.File]::Delete($temp+'.previous')}
}
function Get-RelayTask {
    $task=Get-ScheduledTask -TaskName $taskName -ErrorAction SilentlyContinue
    if($task){
        $actions=@($task.Actions)
        $user=$task.Principal.UserId
        $userSid=try {([Security.Principal.NTAccount]::new($user)).Translate([Security.Principal.SecurityIdentifier]).Value}catch{$user}
        if($actions.Count -ne 1 -or $actions[0].Execute -ine $powershell -or $actions[0].Arguments -cne $taskArguments -or $userSid -cne $sid){throw 'Relay scheduled task belongs to another owner.'}
    }
    return $task
}
function Ensure-RelayTask {
    if(Get-RelayTask){return}
    $escape={param($v)[Security.SecurityElement]::Escape($v)}
    $start=[DateTime]::Now.AddMinutes(1).ToString('yyyy-MM-ddTHH:mm:ss')
    $xml=@"
<?xml version="1.0" encoding="UTF-16"?>
<Task version="1.2" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
 <RegistrationInfo><Description>Reduction phone relay $identity</Description></RegistrationInfo>
 <Triggers><LogonTrigger><Enabled>true</Enabled><UserId>$sid</UserId></LogonTrigger><TimeTrigger><Repetition><Interval>PT1M</Interval><StopAtDurationEnd>false</StopAtDurationEnd></Repetition><StartBoundary>$start</StartBoundary><Enabled>true</Enabled></TimeTrigger></Triggers>
 <Principals><Principal id="Owner"><UserId>$sid</UserId><LogonType>InteractiveToken</LogonType><RunLevel>LeastPrivilege</RunLevel></Principal></Principals>
 <Settings><MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy><DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries><StopIfGoingOnBatteries>false</StopIfGoingOnBatteries><AllowHardTerminate>true</AllowHardTerminate><StartWhenAvailable>true</StartWhenAvailable><Enabled>false</Enabled><Hidden>true</Hidden><ExecutionTimeLimit>PT0S</ExecutionTimeLimit><RestartOnFailure><Interval>PT1M</Interval><Count>3</Count></RestartOnFailure></Settings>
 <Actions Context="Owner"><Exec><Command>$(& $escape $powershell)</Command><Arguments>$(& $escape $taskArguments)</Arguments></Exec></Actions>
</Task>
"@
    Register-ScheduledTask -TaskName $taskName -Xml $xml -Force | Out-Null
    $null=Get-RelayTask
}
function Stop-RelayWorker {
    $task=Get-RelayTask
    if($task){Disable-ScheduledTask -TaskName $taskName|Out-Null}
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
    $state=Read-RelayOwner
    if($Operation -eq 'Inspect'){
        $task=Get-RelayTask
        [pscustomobject]@{identity=$identity;taskName=$taskName;desired=if($state){$state.desired}else{'Stopped'};pause=if($state){$state.pause}else{''};runtime=if($state){$state.runtime}else{''};taskState=if($task){[string]$task.State}else{'Absent'}}
        return
    }
    if(!$state){$state=[pscustomobject]@{schema=1;identity=$identity;desired='Stopped';pause='';completedPause='';runtime=(Join-Path $InstallDir 'installation.json')}}
    if(!$state.PSObject.Properties['completedPause']){$state|Add-Member -NotePropertyName completedPause -NotePropertyValue ''}
    if($RuntimePath){$state.runtime=[IO.Path]::GetFullPath($RuntimePath)}
    switch($Operation){
        Start {
            if($state.pause){throw 'The relay is paused by an installation transaction.'}
            $state.desired='Running';Write-RelayOwner $state;Start-RelayWorker
        }
        Stop {$state.desired='Stopped';Write-RelayOwner $state;Stop-RelayWorker}
        Pause {
            if($PauseToken -cnotmatch '^[a-f0-9]{32}$' -or ($state.pause -and $state.pause -cne $PauseToken)){throw 'Relay pause belongs to another transaction.'}
            $state.pause=$PauseToken;Write-RelayOwner $state;Stop-RelayWorker
        }
        Resume {
            if($PauseToken -cnotmatch '^[a-f0-9]{32}$' -or ($state.pause -cne $PauseToken -and ($state.pause -or $state.completedPause -cne $PauseToken))){throw 'Relay resume does not own this pause.'}
            $state.pause='';$state.completedPause=$PauseToken;Write-RelayOwner $state
            if($state.desired -ceq 'Running'){Start-RelayWorker}else{Stop-RelayWorker}
        }
        Runtime {Write-RelayOwner $state}
        Remove {
            $state.desired='Stopped';$state.pause='';$state.completedPause='';Write-RelayOwner $state;Stop-RelayWorker
            if(Get-RelayTask){Unregister-ScheduledTask -TaskName $taskName -Confirm:$false}
        }
    }
} finally {if($held){$guard.ReleaseMutex()};$guard.Dispose()}
