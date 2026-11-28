[CmdletBinding()]
param([string]$InstallDir="$env:LOCALAPPDATA\Reduction",[string]$RuntimePath,[switch]$Stop)
$ErrorActionPreference='Stop'
$owner=Join-Path $PSScriptRoot 'owner.ps1'
if($Stop){& $owner -InstallDir $InstallDir -Operation Stop;return}
. $owner -InstallDir $InstallDir
$guard=[Threading.Mutex]::new($false,$workerMutexName);$held=$false
$listener=$null;$tunnel=$null;$signal=$null;$job=[IntPtr]::Zero
function Expected-Running {
    $wanted=Read-RelayOwner
    return $wanted -and $wanted.desired -ceq 'Running' -and !$wanted.pause
}
function Stop-Child($Child){if($Child){try{if(!$Child.HasExited){$Child.Kill();$Child.WaitForExit()}}finally{$Child.Dispose()}}}
# A supervisor crash closes the job handle and releases only its own process tree.
# Planned stops drain relay requests before disposing that handle.
Add-Type -TypeDefinition @'
using System;
using System.ComponentModel;
using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Text;
public static class ReductionRelayJob {
 [StructLayout(LayoutKind.Sequential)] struct Basic { public long ProcessTime,JobTime; public uint Flags; public UIntPtr Min,Max; public uint Active; public UIntPtr Affinity; public uint Priority,Scheduling; }
 [StructLayout(LayoutKind.Sequential)] struct Io { public ulong a,b,c,d,e,f; }
 [StructLayout(LayoutKind.Sequential)] struct Limits { public Basic Basic; public Io Io; public UIntPtr ProcessMemory,JobMemory,PeakProcess,PeakJob; }
 [DllImport("kernel32.dll",CharSet=CharSet.Unicode,SetLastError=true)] static extern IntPtr CreateJobObject(IntPtr attributes,string name);
 [DllImport("kernel32.dll",SetLastError=true)] static extern bool SetInformationJobObject(IntPtr job,int type,IntPtr value,uint length);
 [DllImport("kernel32.dll",SetLastError=true)] static extern bool AssignProcessToJobObject(IntPtr job,IntPtr process);
 [DllImport("kernel32.dll")] public static extern bool CloseHandle(IntPtr value);
 [StructLayout(LayoutKind.Sequential)] struct Security { public int Length; public IntPtr Descriptor; public int Inherit; }
 [StructLayout(LayoutKind.Sequential,CharSet=CharSet.Unicode)] struct Startup { public int Size; public string Reserved,Desktop,Title; public int X,Y,Width,Height,CharsX,CharsY,Fill,Flags; public short Show,ReservedBytes; public IntPtr ReservedData,Input,Output,Error; }
 [StructLayout(LayoutKind.Sequential)] struct Created { public IntPtr Process,Thread; public int Pid,Tid; }
 [DllImport("kernel32.dll",CharSet=CharSet.Unicode,SetLastError=true)] static extern IntPtr CreateFile(string name,uint access,uint share,ref Security security,uint creation,uint flags,IntPtr template);
 [DllImport("kernel32.dll",CharSet=CharSet.Unicode,SetLastError=true)] static extern bool CreateProcess(string image,StringBuilder command,IntPtr processSecurity,IntPtr threadSecurity,bool inherit,uint flags,IntPtr environment,string directory,ref Startup startup,out Created created);
 [DllImport("kernel32.dll",SetLastError=true)] static extern uint ResumeThread(IntPtr thread);
 [DllImport("kernel32.dll")] static extern bool TerminateProcess(IntPtr process,uint code);
 public static IntPtr Create(){var job=CreateJobObject(IntPtr.Zero,null);if(job==IntPtr.Zero)throw new Win32Exception();var value=new Limits();value.Basic.Flags=0x2000;int size=Marshal.SizeOf(value);var memory=Marshal.AllocHGlobal(size);try{Marshal.StructureToPtr(value,memory,false);if(!SetInformationJobObject(job,9,memory,(uint)size))throw new Win32Exception();return job;}catch{CloseHandle(job);throw;}finally{Marshal.FreeHGlobal(memory);}}
 public static void Attach(IntPtr job,IntPtr process){if(!AssignProcessToJobObject(job,process))throw new Win32Exception();}
 public static Process Start(IntPtr job,string image,string arguments,string errorFile){
  var security=new Security{Length=Marshal.SizeOf(typeof(Security)),Inherit=1};
  var input=CreateFile("NUL",0x80000000,3,ref security,3,0,IntPtr.Zero);
  var output=CreateFile("NUL",0x40000000,3,ref security,3,0,IntPtr.Zero);
  var error=CreateFile(String.IsNullOrEmpty(errorFile)?"NUL":errorFile,0x40000000,3,ref security,String.IsNullOrEmpty(errorFile)?3u:2u,0,IntPtr.Zero);
  var created=new Created();Process result=null;
  try{
   if(input==new IntPtr(-1)||output==new IntPtr(-1)||error==new IntPtr(-1))throw new Win32Exception();
   var startup=new Startup{Size=Marshal.SizeOf(typeof(Startup)),Flags=0x101,Show=0,Input=input,Output=output,Error=error};
   if(!CreateProcess(image,new StringBuilder("\""+image+"\" "+arguments),IntPtr.Zero,IntPtr.Zero,true,0x08000004,IntPtr.Zero,null,ref startup,out created))throw new Win32Exception();
   Attach(job,created.Process); // No child instruction runs outside the supervisor's job.
   result=Process.GetProcessById(created.Pid);var retained=result.Handle;
   if(ResumeThread(created.Thread)==UInt32.MaxValue)throw new Win32Exception();
   return result;
  }catch{if(created.Process!=IntPtr.Zero)TerminateProcess(created.Process,1);if(result!=null)result.Dispose();throw;}
  finally{foreach(var handle in new[]{created.Thread,created.Process,input,output,error})if(handle!=IntPtr.Zero&&handle!=new IntPtr(-1))CloseHandle(handle);}
 }
}
'@
function Start-Owned([string]$Image,[string[]]$Arguments,[string]$ErrorFile='') {
    return [ReductionRelayJob]::Start($job,$Image,($Arguments -join ' '),$ErrorFile)
}
function Drain-Requests([int]$Parent,[long]$Born){
    $until=[DateTime]::UtcNow.AddSeconds(68)
    do {
        $calls=@(Get-CimInstance Win32_Process -Filter "ParentProcessId=$Parent AND Name='curl.exe'" | Where-Object {
            $_.CreationDate.ToUniversalTime().Ticks -ge $Born -and $_.ExecutablePath -ieq $curl -and
            $_.CommandLine -match ('http://127\.0\.0\.1:'+$config.BackendPort+'/(?:personal|control)/')
        })
        if(!$calls.Count){return}
        if([DateTime]::UtcNow -ge $until){throw 'Relay outbound request exit is unconfirmed.'}
        Start-Sleep -Milliseconds 200
    }while($true)
}
try {
    try{$held=$guard.WaitOne(0)}catch [Threading.AbandonedMutexException]{$held=$true}
    if(!$held -or !(Expected-Running)){return}
    $signal=[Threading.EventWaitHandle]::new($false,[Threading.EventResetMode]::ManualReset,$workerStopName)
    $null=$signal.Reset()
    if(!(Expected-Running)){return}
    $config=Get-Content -LiteralPath (Join-Path $InstallDir 'public-sync.json') -Raw|ConvertFrom-Json
    $wanted=Read-RelayOwner
    if(!$RuntimePath){$RuntimePath=$wanted.runtime}
    $runtime=Get-Content -LiteralPath $RuntimePath -Raw|ConvertFrom-Json
    $python=(& $runtime.Python -B -I -c 'import sys; print(sys._base_executable)').Trim()
    if($LASTEXITCODE -ne 0 -or !(Test-Path -LiteralPath $python -PathType Leaf)){throw 'Python runtime is unavailable.'}
    $relay=Join-Path $InstallDir 'public-sync\serve.py'
    $curl=Join-Path $env:SystemRoot 'System32\curl.exe'
    $ssh=Join-Path $env:SystemRoot 'System32\OpenSSH\ssh.exe'
    $errFile=Join-Path $InstallDir 'public-sync\transport.err.log'
    $job=[ReductionRelayJob]::Create()
    while(!$signal.WaitOne(0) -and (Expected-Running)){
        if(!$listener -or $listener.HasExited){
            Stop-Child $listener
            $listener=Start-Owned $python @('-B','-u',('"'+$relay+'"'),'--curl',('"'+$curl+'"'),'--listen-port',[string]$config.LocalPort,'--windows-port',[string]$config.BackendPort,'--token-file',('"'+$config.TokenFile+'"'))
        }
        $bound=Get-NetTCPConnection -State Listen -LocalPort $config.LocalPort -ErrorAction SilentlyContinue|Where-Object {$_.LocalAddress -eq '127.0.0.1' -and $_.OwningProcess -eq $listener.Id}
        if(!$bound){$null=$signal.WaitOne(1000);continue}
        $source=Get-NetIPAddress -AddressFamily IPv4 -InterfaceAlias $config.InterfaceAlias -ErrorAction SilentlyContinue|Where-Object AddressState -eq Preferred|Select-Object -First 1 -ExpandProperty IPAddress
        if(!$source){$null=$signal.WaitOne(1000);continue}
        $forward='127.0.0.1:18782:127.0.0.1:'+$config.LocalPort
        $tunnel=Start-Owned $ssh @('-F','NUL','-N','-T','-b',$source,'-p',[string]$config.Port,'-i',('"'+$config.IdentityFile+'"'),'-R',$forward,'-o','BatchMode=yes','-o','IdentitiesOnly=yes','-o','StrictHostKeyChecking=yes','-o',('"UserKnownHostsFile='+$config.KnownHostsFile+'"'),'-o','ExitOnForwardFailure=yes','-o','ConnectTimeout=8','-o','ServerAliveInterval=15','-o','ServerAliveCountMax=3',('reduction-sync@'+$config.Host)) $errFile
        while(!$tunnel.HasExited -and !$listener.HasExited -and !$signal.WaitOne(1000) -and (Expected-Running)){}
        Stop-Child $tunnel;$tunnel=$null
        $null=$signal.WaitOne(1000)
    }
} finally {
    Stop-Child $tunnel
    try {
        if($listener){$parent=$listener.Id;$born=$listener.StartTime.ToUniversalTime().Ticks;Stop-Child $listener;Drain-Requests $parent $born}
    } finally {
        if($job -ne [IntPtr]::Zero){$null=[ReductionRelayJob]::CloseHandle($job)}
        if($signal){$signal.Dispose()}
        if($held){$guard.ReleaseMutex()};$guard.Dispose()
    }
}

