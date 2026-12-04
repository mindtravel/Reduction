// Node 22+, Python 3 and Android platform-tools. Only a disposable debug emulator is accepted.
import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {execFile,spawn} from 'node:child_process';
import {createReadStream} from 'node:fs';
import fs from 'node:fs/promises';
import {tmpdir} from 'node:os';
import path from 'node:path';
import {pipeline} from 'node:stream/promises';
import {setTimeout as sleep} from 'node:timers/promises';
import {fileURLToPath} from 'node:url';
import {parseArgs,promisify} from 'node:util';
import {evaluate,markdown,repetitions,scenarios} from './budgets.mjs';

const {values:{serial,avd,apk,output,adb='adb'}}=parseArgs({options:Object.fromEntries(
  ['serial','avd','apk','output','adb'].map(key=>[key,{type:'string'}]))});
assert(/^emulator-\d+$/.test(serial)&&avd&&apk&&output,'Supply --serial emulator-N --avd NAME --apk PATH --output NEW_DIRECTORY');
const pkg='com.mindtravel.deepseekassistant.debug';
const run=promisify(execFile);
const rpc=async(...args)=>(await run(adb,['-s',serial,...args],{timeout:90000,maxBuffer:16*1024*1024})).stdout.trim();
const fixture=fileURLToPath(new URL('./fixture.py',import.meta.url));
const report={status:'running',samples:[]};
await fs.mkdir(output,{recursive:true});
assert.equal((await fs.readdir(output)).length,0,'Use a new evidence directory');
const scratch=await fs.mkdtemp(path.join(tmpdir(),'reduction-startup-'));
async function save(){
  await fs.writeFile(path.join(output,'startup.json'),JSON.stringify(report,null,2)+'\n');
  await fs.writeFile(path.join(output,'summary.md'),markdown(report));
}
async function until(action,ms=30000){
  const end=performance.now()+ms;
  let last;
  do {try{const value=await action();if(value)return value;}catch(error){last=error;}
    await sleep(75);
  }while(performance.now()<end);
  throw new Error('Timed out waiting for Android startup observation',{cause:last});
}
async function prepare(scenario,index){
  await rpc('shell','am','force-stop',pkg);
  await rpc('shell','run-as',pkg,'mkdir','-p','files','cache');
  if((await rpc('shell','run-as',pkg,'ls','files')).split(/\s+/).includes('diagnostics'))
    await rpc('shell','run-as',pkg,'mv','files/diagnostics',remoteScratch+'/sample-'+index);
  if(scenario==='clean')return;
  const child=spawn(adb,['-s',serial,'exec-in','run-as',pkg,'tar','xf','-','-C','files'],{stdio:['pipe','ignore','inherit']});
  const exit=new Promise((resolve,reject)=>{child.once('error',reject);child.once('close',resolve);});
  await pipeline(createReadStream(path.join(scratch,scenario+'.tar')),child.stdin);
  assert.equal(await exit,0,'Could not install synthetic history');
}
async function clickSettings(pid){
  const port=await rpc('forward','tcp:0','localabstract:webview_devtools_remote_'+pid);
  let socket;
  try{
    const url=await until(async()=>{
      const res=await fetch('http://127.0.0.1:'+port+'/json/list',{signal:AbortSignal.timeout(750)});
      return (await res.json()).find(t=>t.type==='page'&&t.url.includes('/assets/index.html'))?.webSocketDebuggerUrl;
    });
    const ws=new URL(url);ws.host='127.0.0.1:'+port;
    socket=new WebSocket(ws);
    await new Promise((resolve,reject)=>{socket.onopen=resolve;socket.onerror=reject;});
    let seq=0;const pending=new Map();
    socket.onmessage=({data})=>{const msg=JSON.parse(data);pending.get(msg.id)?.(msg);pending.delete(msg.id);};
    const command=async(method,params)=>{
      const id=++seq;
      const reply=await new Promise((resolve,reject)=>{
        const timer=setTimeout(()=>{pending.delete(id);reject(new Error('WebView did not answer '+method));},3000);
        pending.set(id,msg=>{clearTimeout(timer);resolve(msg);});
        socket.send(JSON.stringify({id,method,params}));
      });
      assert(!reply.error&&!reply.result?.exceptionDetails,'WebView failed '+method);return reply.result;
    };
    const value=async expression=>(await command('Runtime.evaluate',{expression,returnByValue:true})).result.value;
    const point=await until(()=>value(`(()=>{
      const sheet=document.querySelector('#settingsSheet');
      if (!sheet || document.querySelector('#splash')?.getClientRects().length) return null;
      const open=!sheet.classList.contains('hidden');
      const b=document.querySelector(open?'#closeSettings':'#settingsBtn');
      if (!b || b.disabled) return null;
      const rect=b.getBoundingClientRect(), x=rect.x+rect.width/2, y=rect.y+rect.height/2;
      return b.contains(document.elementFromPoint(x,y))?{x,y,open}:null;
    })()`));
    for(const type of ['mousePressed','mouseReleased'])
      await command('Input.dispatchMouseEvent',{type,x:point.x,y:point.y,button:'left',clickCount:1});
    await until(()=>value("document.querySelector('#settingsSheet').classList.contains('hidden')==="+point.open));
    return point.open?'closeSettings':'openSettings';
  }finally{socket?.close();await rpc('forward','--remove','tcp:'+port);}
}
async function sample(scenario,index){
  await prepare(scenario,index);
  const start=performance.now();
  let launchError;
  const launched=rpc('shell','am','start','-W','-n',pkg+'/com.mindtravel.reduction.platform.android.ui.activity.MainActivity',
    '--ez','com.mindtravel.reduction.OPEN_FULL_APP','true').catch(error=>{launchError=error;});
  const pid=await until(()=>rpc('shell','pidof',pkg));
  const action=await clickSettings(pid);
  const settingsClickMs=Math.round(performance.now()-start);
  assert.equal(await rpc('shell','pidof',pkg),pid,'Debug process changed during startup');
  const activity=await launched;
  if(launchError)throw launchError;
  assert.match(activity,/Status:\s*ok/);
  assert.match(activity,/LaunchState:\s*COLD/);
  const ttidMs=Number(activity.match(/TotalTime:\s*(\d+)/)?.[1]);
  const log=()=>rpc('logcat','-b','main','-d','--pid='+pid,'-s','ReductionStartup:I','*:S');
  const lines=await until(async()=>{const s=await log();return s.includes('diagnosticHistory ms=')&&s;},90000);
  const phases=Object.fromEntries([...lines.matchAll(/ReductionStartup:\s+(\w+) ms=(\d+)/g)].map(m=>[m[1],Number(m[2])]));
  for(const name of ['AppCore','diagnostics','personalLibrary','settings','WebView','AppGraph','bridge','onStartup','diagnosticHistory'])
    assert(Number.isFinite(phases[name]),'Missing startup phase '+name);
  let integrity;
  if(scenario!=='clean'){
    await rpc('shell','am','force-stop',pkg);
    const bytes=(await run(adb,['-s',serial,'exec-out','run-as',pkg,'tar','cf','-','files/diagnostics/v2'],
      {encoding:'buffer',maxBuffer:48*1024*1024,timeout:60000})).stdout;
    const archive=path.join(scratch,'readback.tar');await fs.writeFile(archive,bytes);
    integrity=JSON.parse((await run('python3',[fixture,'verify',scratch,scenario,archive])).stdout);
  }
  return {scenario,pid,action,ttidMs,settingsClickMs,phases,integrity};
}
const remoteScratch='cache/startup-benchmark-'+Date.now();
let ownsDiagnostics=false;
let savedOriginal=false;
try{
  assert.equal((await rpc('emu','avd','name')).split('\n')[0].trim(),avd);
  assert.equal(await rpc('shell','getprop','ro.kernel.qemu'),'1');
  const apiLevel=await rpc('shell','getprop','ro.build.version.sdk');
  assert.equal(apiLevel,'35','Budgets are for the API 35 emulator');
  const apkSha256=createHash('sha256').update(await fs.readFile(apk)).digest('hex');
  const base=(await rpc('shell','pm','path',pkg)).split('\n').find(p=>p.endsWith('/base.apk'))?.replace(/^package:/,'');
  assert(base && (await rpc('shell','sha256sum',base)).split(/\s+/)[0]===apkSha256,'Install the supplied debug APK on the disposable AVD first');
  report.environment={serial,avd,apiLevel,apkSha256,model:await rpc('shell','getprop','ro.product.model'),
    fingerprint:await rpc('shell','getprop','ro.build.fingerprint'),webview:(await rpc('shell','dumpsys','webviewupdate')).split('\n').find(l=>l.includes('Current WebView package'))?.trim(),
    guestCpuCount:await rpc('shell','getconf','_NPROCESSORS_ONLN'),screen:await rpc('shell','wm','size'),density:await rpc('shell','wm','density'),
    workload:{traces:78,segmentsPerTrace:5,eventsPerSegment:4}};
  await run('python3',[fixture,'seed',scratch]);
  await rpc('shell','am','force-stop',pkg);
  await rpc('shell','run-as',pkg,'mkdir','-p','cache','files');
  await rpc('shell','run-as',pkg,'mkdir',remoteScratch);
  if((await rpc('shell','run-as',pkg,'ls','files')).split(/\s+/).includes('diagnostics')){
    await rpc('shell','run-as',pkg,'mv','files/diagnostics',remoteScratch+'/original');
    savedOriginal=true;
  }
  ownsDiagnostics=true;
  for(let i=0;i<repetitions;i++)for(const scenario of scenarios){
    report.samples.push(await sample(scenario,report.samples.length));
    await save();
  }
  Object.assign(report,evaluate(report.samples));
  assert.equal(report.failures.length,0,report.failures.join('\n'));
  report.status='passed';
}catch(error){report.status='failed';report.error=error.message;process.exitCode=1;}
finally{
  if(ownsDiagnostics)try {
    await rpc('shell','am','force-stop',pkg);
    if((await rpc('shell','run-as',pkg,'ls','files')).split(/\s+/).includes('diagnostics'))
      await rpc('shell','run-as',pkg,'mv','files/diagnostics',remoteScratch+'/last');
    if(savedOriginal)await rpc('shell','run-as',pkg,'mv',remoteScratch+'/original','files/diagnostics');
    await rpc('shell','run-as',pkg,'rm','-r',remoteScratch);
  }catch(error){report.status='failed';report.error='Fixture cleanup: '+error.message;process.exitCode=1;}
  await save();console.log(markdown(report));await fs.rm(scratch,{recursive:true,force:true});
}

