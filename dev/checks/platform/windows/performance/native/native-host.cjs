// Test-only real MainKt host + OS syscall observation for a browser-owned input episode.
const fs=require('node:fs/promises'), fss=require('node:fs'), path=require('node:path'), net=require('node:net');
const {spawn,execFileSync}=require('node:child_process');
const {once}=require('node:events');
const {setTimeout:delay}=require('node:timers/promises');
const crypto=require('node:crypto');
const repo=path.resolve(__dirname,'../../../../../..');
const os=require('node:os');
const cachedTracerRoot=path.join(os.homedir(),'.cache/reduction-performance-tools/strace-6.19/root');
const executable=name=>{try{return execFileSync('which',[name],{encoding:'utf8'}).trim()}catch{return null}};
const stamp=s=>{const [a,b='']=s.split('.');return BigInt(a)*1000000000n+BigInt(b.padEnd(9,'0').slice(0,9));};

function xhrAttribution(){
  const open=XMLHttpRequest.prototype.open,send=XMLHttpRequest.prototype.send;
  window.__nativePerfRequests=[];
  XMLHttpRequest.prototype.open=function(method,url,async=true,...rest){
    this.__nativePerf={id:crypto.randomUUID(),method,url:String(url),synchronous:async===false};
    return open.call(this,method,url,async,...rest);
  };
  XMLHttpRequest.prototype.send=function(...args){
    const row=this.__nativePerf;
    if(row&&new URL(row.url,location.href).origin===location.origin){
      this.setRequestHeader('X-Native-Perf-Id',row.id);
      row.begin=performance.now();window.__nativePerfRequests.push(row);
    }
    try{return send.apply(this,args);}finally{if(row)row.end=performance.now();}
  };
}

async function openNativeHost({evidence,library=path.join(repo,'platform/windows/build/install/reduction/lib'),javaHome,traceExecutable}){
  const jdk=javaHome||process.env.JAVA_HOME||path.dirname(path.dirname(fss.realpathSync(executable('javac')||'javac')));
  const tracer=traceExecutable||executable('strace')||path.join(cachedTracerRoot,'usr/bin/strace');
  if(process.platform!=='linux')throw new Error('This observer requires the measured Linux strace backend; no unsupported zero fallback');
  evidence=path.resolve(evidence);await fs.mkdir(evidence,{recursive:true});
  if(fss.existsSync(path.join(evidence,'requests.jsonl')))throw new Error('Use a fresh native P12 evidence directory');
  const classes=path.join(evidence,'agent-classes');await fs.mkdir(classes);
  for(const artifact of ['asm','asm-commons']){
    const cache=path.join(os.homedir(),'.gradle/caches/modules-2/files-2.1/org.ow2.asm',artifact,'9.6');
    let selected;
    for(const digest of await fs.readdir(cache)){
      const candidate=path.join(cache,digest,artifact+'-9.6.jar');if(fss.existsSync(candidate)){selected=candidate;break;}
    }
    if(!selected)throw new Error('Missing cached ASM 9.6 dependency '+artifact);
    await fs.copyFile(selected,path.join(evidence,artifact+'.jar'));
  }
  const jars=(await fs.readdir(library)).filter(n=>n.endsWith('.jar')).map(n=>path.join(library,n));
  const agent=path.join(evidence,'http-observer.jar');
  const cp=[path.join(evidence,'asm.jar'),path.join(evidence,'asm-commons.jar'),...jars].join(path.delimiter);
  execFileSync(path.join(jdk,'bin/javac'),['--release','17','-encoding','UTF-8','-cp',cp,'-d',classes,path.join(__dirname,'NativeHttpAgent.java')],{stdio:'pipe'});
  const manifest=path.join(evidence,'MANIFEST.MF');
  await fs.writeFile(manifest,'Manifest-Version: 1.0\nPremain-Class: com.mindtravel.reduction.perftest.NativeHttpAgent\nClass-Path: asm.jar asm-commons.jar\n\n');
  execFileSync(path.join(jdk,'bin/jar'),['cfm',agent,manifest,'-C',classes,'.'],{stdio:'pipe'});
  const inputHashes={};for(const file of [...jars,agent,path.join(__dirname,'NativeHttpAgent.java')])inputHashes[file]=crypto.createHash('sha256').update(await fs.readFile(file)).digest('hex');
  await fs.writeFile(path.join(evidence,'inputs.json'),JSON.stringify(inputHashes,null,2)+'\n');
  const listener=net.createServer().listen(0,'127.0.0.1');await once(listener,'listening');const port=listener.address().port;await new Promise(r=>listener.close(r));
  const base='http://127.0.0.1:'+port,profile=path.join(evidence,'profile');
  await fs.mkdir(profile,{recursive:true});
  const requestLog=path.join(evidence,'requests.jsonl'),trace=path.join(evidence,'syscalls.log');
  const command=[tracer,'--kill-on-exit','-f','-ttt','-yy','-s','1024','-e','trace=fsync,fdatasync','-o',trace,
    path.join(jdk,'bin/java'),'-javaagent:'+agent,'-Dreduction.perf.httpLog='+requestLog,'-Duser.home='+profile,
    '-cp',path.join(library,'*'),'com.mindtravel.reduction.app.desktophost.DesktopEntryKt',String(port)];
  const env=Object.fromEntries(Object.entries(process.env).filter(([k])=>!k.startsWith('REDUCTION_')&&!['DEEPSEEK_API_KEY','JAVA_TOOL_OPTIONS','JDK_JAVA_OPTIONS','_JAVA_OPTIONS'].includes(k)));
  Object.assign(env,{REDUCTION_ROOT:repo,REDUCTION_CONFIG_DIR:path.join(profile,'config'),REDUCTION_DATA_DIR:path.join(profile,'data'),REDUCTION_TOOLS_DIR:path.join(profile,'tools'),LD_LIBRARY_PATH:tracer.startsWith(cachedTracerRoot)?path.join(cachedTracerRoot,'usr/lib/x86_64-linux-gnu'):(env.LD_LIBRARY_PATH||'')});
  const child=spawn(command[0],command.slice(1),{cwd:repo,env,stdio:['ignore','pipe','pipe']});
  let logs='',stderr='';child.stdout.on('data',b=>{logs+=b});child.stderr.on('data',b=>{stderr+=b});
  const exited=new Promise(r=>child.once('close',r));let ready=false,positiveControl=null,hostPid=null;
  async function rows(){return (await fs.readFile(requestLog,'utf8').catch(()=>'' )).split('\n').filter(Boolean).map(JSON.parse);}
  async function calls(){
    const pending=new Map(),result=[];
    for(const line of (await fs.readFile(trace,'utf8').catch(()=>'' )).split('\n')){
      const m=/^\s*(\d+)\s+(\d+\.\d+)\s+(.*)$/.exec(line);if(!m)continue;
      const tid=Number(m[1]),at=stamp(m[2]),text=m[3],start=/^(fsync|fdatasync)\(/.exec(text);
      if(start){const row={tid,at,function:start[1],line},rc=/= (-?\d+)/.exec(text);if(rc){row.return=Number(rc[1]);result.push(row)}else if(text.includes('<unfinished ...>'))pending.set(tid+':'+start[1],row);}
      const end=/^<\.\.\. (fsync|fdatasync) resumed>.*= (-?\d+)/.exec(text);
      if(end){const row=pending.get(tid+':'+end[1]);if(row){row.return=Number(end[2]);result.push(row);pending.delete(tid+':'+end[1]);}}
    }
    return {result,pending};
  }
  async function correlate(ids){
    const until=Date.now()+3000;let observed;
    do{observed=await rows();if(ids.every(id=>observed.some(r=>r.id===id&&r.kind==='exit')))break;await delay(30);}while(Date.now()<until);
    const events=await calls();
    return ids.map(id=>{
      const span=observed.find(r=>r.id===id&&r.kind==='exit');
      if(!span||span.failed)return {id,supported:false,reason:'No completed real native request span'};
      const begin=BigInt(span.beginEpochNs),end=BigInt(span.endEpochNs);
      const matched=events.result.filter(c=>c.tid===span.tid&&c.at>=begin-1000n&&c.at<=end+1000n);
      return {id,supported:true,span,fsyncCalls:matched.length,syscalls:matched.map(({at,...c})=>({...c,epochNs:String(at)}))};
    });
  }
  async function post(method,args){
    const id='control-'+crypto.randomUUID();
    const response=await fetch(base+'/bridge/'+method,{method:'POST',headers:{'X-Reduction':'1','Content-Type':'application/json','X-Native-Perf-Id':id},body:JSON.stringify(args),signal:AbortSignal.timeout(10000)});
    if(response.status!==200)throw new Error('Native control failed HTTP '+response.status);
    return {id,value:(await response.json()).result};
  }
  async function close(){
    if(child.exitCode===null&&child.signalCode===null){child.kill('SIGTERM');const force=setTimeout(()=>child.kill('SIGKILL'),5000);try{await exited}finally{clearTimeout(force)}}else await exited;
    await fs.writeFile(path.join(evidence,'host.stdout.log'),logs);await fs.writeFile(path.join(evidence,'host.stderr.log'),stderr);
    if(hostPid){for(let n=0;n<50&&fss.existsSync('/proc/'+hostPid);n++)await delay(20);if(fss.existsSync('/proc/'+hostPid))throw new Error('Observed native JVM did not exit: '+hostPid);}
    await fs.writeFile(path.join(evidence,'host.json'),JSON.stringify({command,base,profile,hostPid,controllerPid:child.pid,exitCode:child.exitCode,signalCode:child.signalCode,ready,childExited:true,positiveControl},null,2)+'\n');
  }
  try{
    const until=Date.now()+30000;
    while(Date.now()<until){if(child.exitCode!==null)throw new Error(stderr);if(logs.includes('http://localhost:'+port)){const response=await fetch(base).catch(()=>null);if(response?.ok){ready=true;break}}await delay(100)}
    if(!ready)throw new Error('Native host readiness timeout '+stderr);
    const page=await post('chatPageState',[JSON.stringify({pageInstanceId:'native-positive-control',visible:true,subscribed:true})]);
    if(page.value!==true)throw new Error('Native page control rejected');
    const fact={eventId:'p12-'+crypto.randomUUID(),atUtc:new Date().toISOString(),pageInstanceId:'native-positive-control',observerPageInstanceId:'native-positive-control',draftId:'p12-control',revision:'r1',event:'saved',source:'local_save',sha256:'a'.repeat(64),length:64,persisted:true,digestScope:'business_payload'};
    const saved=await post('recordChatDraft',[JSON.stringify(fact)]);if(saved.value!==true)throw new Error('Native draft control rejected');
    const matched=await correlate([saved.id]);positiveControl=matched[0];if(!positiveControl.supported||positiveControl.fsyncCalls<1)throw new Error('Native syscall positive control was not observed');
    hostPid=positiveControl.span.pid;
    await fs.writeFile(path.join(evidence,'positive-control.json'),JSON.stringify(positiveControl,null,2)+'\n');
    return {base,close,positiveControl,evidence,async collect({syncRequestIds,stimulusCount,taskEvidence}){
      if(!Number.isInteger(stimulusCount)||stimulusCount<=0||!taskEvidence)throw new Error('Actual browser task evidence and positive stimulus are required');
      const ids=[...new Set(syncRequestIds)];const matches=await correlate(ids);
      if(matches.some(r=>!r.supported)||stderr.includes('NATIVE_PERF_PROBE_ERROR'))throw new Error('Incomplete native task attribution');
      const count=matches.reduce((n,r)=>n+r.fsyncCalls,0);
      const metric={unit:'count',observationStatus:'observed',sampleCount:1,observedValue:count,evidence:{probeActive:true,nativeObservation:true,taskAttributed:true,stimulusCount,positiveControlCount:1,
        taskEvidence,positiveControl:path.join(evidence,'positive-control.json'),nativeRequests:requestLog,syscallTrace:trace,syncRequestIds:ids,matchedNativeRequests:matches.length,
        attribution:'Exact test header ID links browser synchronous XHR to real Desktop.handle span; syscall Linux TID and epoch time must match. Async requests excluded.'}};
      await fs.writeFile(path.join(evidence,'task-attribution.json'),JSON.stringify({metric,matches},null,2)+'\n');return metric;
    }};
  }catch(error){await close().catch(()=>{});throw error;}
}
module.exports={openNativeHost,xhrAttribution};