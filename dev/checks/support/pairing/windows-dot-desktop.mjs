import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import path from 'node:path';
import net from 'node:net';
import {fileURLToPath} from 'node:url';
import {spawn,execFileSync} from 'node:child_process';
import {setTimeout as delay} from 'node:timers/promises';

// A disposable Windows JVM uses the new JAR and Windows' real loopback Dot service.
// WSL NAT has a different loopback, so only this fixture port is bridged over interop pipes.
export async function windowsDotDesktop({lab, root, hubPort, libraryOnly=false}) {
  const shell = (script) => execFileSync('powershell.exe',['-NoProfile','-NonInteractive','-EncodedCommand',
    Buffer.from("$ProgressPreference='SilentlyContinue'\n"+script,'utf16le').toString('base64')],{encoding:'utf8'}).trim();
  const convert = (mode,p) => execFileSync('wslpath',[mode,p],{encoding:'utf8'}).trim();
  const temporary=convert('-u',shell('[IO.Path]::GetTempPath()'));
  const folder=await fs.mkdtemp(path.join(temporary,'reduction-dot-test-'));
  const win=convert('-w',folder);
  const quote=s=>"'"+s.replaceAll("'","''")+"'";
  const sockets=new Set();
  let server, pid, winPort, proxyPid, proxyPort;
  const stopOwned=(id,name)=>{
    if(!id) return;
    shell(`$p=Get-CimInstance Win32_Process -Filter "ProcessId=${id}"; if($p){if($p.Name -ne '${name}' -or !$p.CommandLine.Contains(${quote(win)})){throw 'Fixture process identity changed'}; Stop-Process -Id ${id} -Force -ErrorAction Stop; Wait-Process -Id ${id} -ErrorAction SilentlyContinue}; exit 0`);
  };
  const close=async()=>{
    for(const socket of sockets) socket.destroy();
    if(server?.listening) await new Promise(resolve=>server.close(resolve));
    stopOwned(pid,'java.exe');
    stopOwned(proxyPid,'node.exe');
    for (const name of ['desktop.log','desktop.err','dot-events.jsonl']) {
      await fs.copyFile(path.join(folder,name),path.join(lab,name)).catch(error=>{if(error.code!=='ENOENT')throw error;});
    }
    assert.equal(path.dirname(await fs.realpath(folder)),await fs.realpath(temporary));
    assert(path.basename(folder).startsWith('reduction-dot-test-'));
    await fs.rm(folder,{recursive:true});
  };
  try {
    const library=convert('-w',await fs.realpath(path.join(lab,'lib')));
    shell(`$ErrorActionPreference='Stop'; Copy-Item -LiteralPath ${quote(library)} -Destination (Join-Path ${quote(win)} 'lib') -Recurse`);
    if(!libraryOnly) {
      await fs.copyFile(new URL('./live-dot-forward.cjs',import.meta.url),path.join(folder,'live-dot-forward.cjs'));
      const nodeScript=`
        $ErrorActionPreference='Stop'
        $runtime=Get-Content -LiteralPath (Join-Path $env:LOCALAPPDATA 'Reduction/installation.json') -Raw | ConvertFrom-Json
        $base=${quote(win)}
        $p=Start-Process -FilePath $runtime.Node -WorkingDirectory $base -WindowStyle Hidden -PassThru -ArgumentList ('"'+$base+'\\live-dot-forward.cjs" "'+$base+'"')
        [Console]::Write($p.Id)
      `;
      proxyPid=Number(shell(nodeScript));
      assert(Number.isInteger(proxyPid) && proxyPid>0);
      for(let attempt=0;attempt<100 && !proxyPort;attempt++){
        let ready;
        try { ready=JSON.parse(await fs.readFile(path.join(folder,'dot-port.json'),'utf8')); } catch {}
        if(ready){assert.equal(ready.pid,proxyPid);proxyPort=ready.port;}
        else await delay(100);
      }
      assert(proxyPort>1024 && proxyPort!==8788);
    }
    const launchJvm=async()=>{
      await fs.rm(path.join(folder,'ready.json'),{force:true});
      const script=`
        $ErrorActionPreference='Stop'
        $runtime=Get-Content -LiteralPath (Join-Path $env:LOCALAPPDATA 'Reduction/installation.json') -Raw | ConvertFrom-Json
        Get-ChildItem Env:REDUCTION_* | Remove-Item
        $base=${quote(win)}
        $env:REDUCTION_ROOT=${quote(convert('-w',root))}
        $env:REDUCTION_DATA_DIR=Join-Path $base 'data'
        $env:REDUCTION_CONFIG_DIR=Join-Path $base 'config'
        $env:REDUCTION_DOT_RESPONSES_URL='http://127.0.0.1:${libraryOnly?1:proxyPort}/v1/responses'
        $portTest=[Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback,${hubPort})
        $portTest.Start()
        $port=$portTest.LocalEndpoint.Port
        $portTest.Stop()
        $p=Start-Process -FilePath $runtime.Java -WorkingDirectory $base -WindowStyle Hidden -PassThru -ArgumentList ('${libraryOnly?'-Xmx256m ':''}"-Duser.home='+$base+'" -cp "'+$base+'\\lib\\*" com.mindtravel.reduction.desktop.MainKt '+$port) -RedirectStandardOutput (Join-Path $base 'desktop.log') -RedirectStandardError (Join-Path $base 'desktop.err')
        [IO.File]::WriteAllText((Join-Path $base 'ready.json'),([pscustomobject]@{pid=$p.Id;port=$port} | ConvertTo-Json -Compress))
      `;
      const launcher=spawn('powershell.exe',['-NoProfile','-NonInteractive','-EncodedCommand',
        Buffer.from(script,'utf16le').toString('base64')],{stdio:'ignore'});
      let ready;
      for(let attempt=0;attempt<100 && !ready;attempt++){
        try {ready=JSON.parse(await fs.readFile(path.join(folder,'ready.json'),'utf8'));} catch {}
        if(!ready){assert(launcher.exitCode==null || launcher.exitCode===0,'Isolated Windows JVM launch failed');await delay(200);}
      }
      assert(ready,'Isolated Windows JVM launch timed out');
      ({pid,port:winPort}=ready);
      assert(Number.isInteger(pid) && winPort>1024 && ![8780,8781,8788].includes(winPort));
    };
    await launchJvm();
    server=net.createServer(socket=>{
      const bridge='const s=require("net").connect('+winPort+',"127.0.0.1");process.stdin.pipe(s).pipe(process.stdout);s.on("error",()=>process.exit(1));s.on("close",()=>process.stdin.destroy())';
      const child=spawn('node.exe',['-e',bridge],{stdio:['pipe','pipe','ignore']});
      sockets.add(socket);
      socket.on('error',()=>socket.destroy());
      for(const stream of [child.stdin,child.stdout]) stream.on('error',()=>socket.destroy());
      socket.pipe(child.stdin);child.stdout.pipe(socket);
      socket.on('close',()=>{sockets.delete(socket);child.kill();});
      child.on('error',()=>socket.destroy());
      child.on('close',code=>{if(code)socket.destroy();});
    });
    await new Promise((resolve,reject)=>{server.once('error',reject);server.listen(hubPort,'127.0.0.1',resolve);});
    return {
      close,
      running() {
        return shell(`$p=Get-CimInstance Win32_Process -Filter "ProcessId=${pid}"; [Console]::Write([bool]($p -and $p.Name -eq 'java.exe' -and $p.CommandLine.Contains(${quote(win)})))`)==='True';
      },
      async restart() {
        for(const socket of sockets) socket.destroy();
        stopOwned(pid,'java.exe');
        pid=null;
        await launchJvm();
      },
      largeLibraryState() {
        const python=convert('-u',shell("(Get-Content -Raw (Join-Path $env:LOCALAPPDATA 'Reduction/installation.json') | ConvertFrom-Json).Python"));
        const script=convert('-w',fileURLToPath(new URL('./large-library-state.py',import.meta.url)));
        return JSON.parse(execFileSync(python,['-B',script,convert('-w',path.join(folder,'data','personal.sqlite3'))],{encoding:'utf8'}));
      },
      async createWorkspace(name) {
        assert(/^[a-z0-9-]+$/.test(name));
        const dir=path.join(folder,name);
        await fs.mkdir(dir);
        return convert('-w',dir);
      },
      async armAnswerCut() { await fs.writeFile(path.join(folder,'hold-first-answer'),''); },
      async answerHeld() { return fs.stat(path.join(folder,'first-answer-held')).then(()=>true,()=>false); },
      async events() {
        const log=await fs.readFile(path.join(folder,'dot-events.jsonl'),'utf8').catch(error=>{
          if(error.code==='ENOENT') return '';
          throw error;
        });
        return log.split('\n').filter(Boolean).map(line=>JSON.parse(line));
      }
    };
  } catch(error){await close();throw error;}
}
