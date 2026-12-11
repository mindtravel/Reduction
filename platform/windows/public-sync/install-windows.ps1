[CmdletBinding()]
param(
    [string]$InstallDir="$env:LOCALAPPDATA\Reduction",
    [Parameter(Mandatory=$true)][string]$HostName,
    [Parameter(Mandatory=$true)][string]$IdentityFile,
    [Parameter(Mandatory=$true)][string]$KnownHostsFile,
    [Parameter(Mandatory=$true)][string]$TokenFile,
    [Parameter(Mandatory=$true)][string]$InterfaceAlias,
    [ValidateRange(1,65535)][int]$Port=22,
    [ValidateRange(1,65535)][int]$LocalPort=18781,
    [ValidateRange(1,65535)][int]$BackendPort=8780
)
$ErrorActionPreference='Stop'
$runtimePath=Join-Path $InstallDir 'installation.json'
if (!(Test-Path -LiteralPath $runtimePath -PathType Leaf)) { throw 'Install the Windows desktop backend first.' }
if (!$PSBoundParameters.ContainsKey('BackendPort')) {
    $runtime=Get-Content -LiteralPath $runtimePath -Raw|ConvertFrom-Json
    if ($runtime.PSObject.Properties['BackendPort']) {
        $configuredPort=$runtime.BackendPort
        if (($configuredPort -isnot [int] -and $configuredPort -isnot [long]) -or $configuredPort -lt 1 -or $configuredPort -gt 65535) {
            throw 'Invalid BackendPort in installation.json.'
        }
        $BackendPort=[int]$configuredPort
    }
}
if ($HostName -notmatch '^[A-Za-z0-9][A-Za-z0-9.-]*$' -or $LocalPort -eq $BackendPort) { throw 'Invalid relay configuration.' }
$dir=Join-Path $InstallDir 'public-sync'
$null=[IO.Directory]::CreateDirectory($dir)
$config=@{Host=$HostName; Port=$Port; LocalPort=$LocalPort; BackendPort=$BackendPort; InterfaceAlias=$InterfaceAlias;
          IdentityFile=(Get-Item -LiteralPath $IdentityFile).FullName; TokenFile=(Get-Item -LiteralPath $TokenFile).FullName; KnownHostsFile=(Get-Item -LiteralPath $KnownHostsFile).FullName}
$installedOwner=Join-Path $dir 'owner.ps1'
if(Test-Path -LiteralPath $installedOwner){ & $installedOwner -Operation Stop -InstallDir $InstallDir }
elseif(Test-Path -LiteralPath (Join-Path $dir 'supervise.ps1')) {
    # Migrate the old unscheduled owner using its exact installation path. Its global
    # stop event may belong to another installation, so never signal that event here.
    $legacy=Join-Path $dir 'supervise.ps1';$serve=Join-Path $dir 'serve.py'
    $rows=@(Get-CimInstance Win32_Process | Where-Object {
        ($_.Name -in @('powershell.exe','pwsh.exe') -and $_.CommandLine -match ('-File\s+"?'+[regex]::Escape($legacy)+'"?(?=\s|$)') -and
         $_.CommandLine -match ('-InstallDir\s+"?'+[regex]::Escape($InstallDir)+'"?(?=\s|$)')) -or
        ($_.Name -in @('python.exe','pythonw.exe') -and $_.CommandLine -match ('(?:^|\s)"?'+[regex]::Escape($serve)+'"?(?=\s|$)'))
    })
    foreach($row in $rows){
        $again=Get-CimInstance Win32_Process -Filter "ProcessId=$($row.ProcessId)"
        if($again -and $again.CreationDate -eq $row.CreationDate -and $again.CommandLine -ceq $row.CommandLine){
            $p=Get-Process -Id $row.ProcessId;$p.Kill();if(!$p.WaitForExit(15000)){throw 'Legacy relay did not stop.'};$p.Dispose()
        }
    }
    $until=[DateTime]::UtcNow.AddSeconds(68)
    do {
        $children=@(foreach($row in $rows|Where-Object Name -in @('python.exe','pythonw.exe')){
            Get-CimInstance Win32_Process -Filter "ParentProcessId=$($row.ProcessId) AND Name='curl.exe'" | Where-Object {$_.CreationDate -ge $row.CreationDate}
        })
        if(!$children.Count){break}
        if([DateTime]::UtcNow -ge $until){throw 'Legacy relay outbound request is still active.'}
        Start-Sleep -Milliseconds 200
    }while($true)
}
$config | ConvertTo-Json | Set-Content -LiteralPath (Join-Path $InstallDir 'public-sync.json') -Encoding UTF8
Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'serve.py') -Destination (Join-Path $dir 'serve.py') -Force
Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'supervise.ps1') -Destination (Join-Path $dir 'supervise.ps1') -Force
Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'owner.ps1') -Destination $installedOwner -Force
# Retain the existing launcher as an explicit enable entry; Task Scheduler owns login/recovery.
$vbs=Join-Path $dir 'launch.vbs'
@(
    'Set shell = CreateObject("WScript.Shell")'
    'Set fs = CreateObject("Scripting.FileSystemObject")'
    'dir = fs.GetParentFolderName(WScript.ScriptFullName)'
    'app = fs.GetParentFolderName(dir)'
    'cmd = "powershell.exe -NoProfile -NonInteractive -ExecutionPolicy RemoteSigned -File """ & dir & "\owner.ps1"" -Operation Start -InstallDir """ & app & """"'
    'shell.Run cmd, 0, False'
) | Set-Content -LiteralPath $vbs -Encoding ASCII
$run='HKCU:\Software\Microsoft\Windows\CurrentVersion\Run'
$old=(Get-ItemProperty -LiteralPath $run -Name ReductionPublicPhoneSync -ErrorAction SilentlyContinue).ReductionPublicPhoneSync
if($old -ceq ('wscript.exe "'+$vbs+'"')){Remove-ItemProperty -LiteralPath $run -Name ReductionPublicPhoneSync}
& $installedOwner -Operation Start -InstallDir $InstallDir -RuntimePath $runtimePath

