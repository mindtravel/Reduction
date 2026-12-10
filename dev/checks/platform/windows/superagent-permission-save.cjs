#!/usr/bin/env node
const assert=require('node:assert/strict');
const fs=require('node:fs/promises');
const path=require('node:path');
const http=require('node:http');
const {spawn}=require('node:child_process');
const {once}=require('node:events');
const {createHash,randomBytes}=require('node:crypto');
const {setTimeout:delay}=require('node:timers/promises');
const {DatabaseSync}=require('node:sqlite');
const {repositoryRoot}=require('../../support/repository.cjs');
const isolatedHost=require('../../support/desktop/isolated-host.cjs');
const settingsFixture=require('../../support/desktop/settings-fixture.cjs');
const submitReply=require('../../support/model/submit-reply-packet.cjs');

const repo=repositoryRoot(__filename);
assert(process.argv[2],'Use <new evidence directory>; set REDUCTION_TEST_JAVA and REDUCTION_TEST_LIBRARY');
assert.equal(process.platform,'linux','First version requires Linux/WSL host pidfd evidence; it cannot claim a Windows-host pass');
const output=path.resolve(process.argv[2]);
const library=path.resolve(process.env.REDUCTION_TEST_LIBRARY||path.join(repo,'platform/windows/build/install/reduction/lib'));
const observerSource=path.join(__dirname,'superagent-permission-processes.py');
const protectedProfile=path.join(require('node:os').homedir(),'.local/share/reduction');
assert(output!==protectedProfile&&!output.startsWith(protectedProfile+path.sep));
const nonce='rps_'+randomBytes(8).toString('hex');
const now=()=>({utc:new Date().toISOString(),ns:process.hrtime.bigint().toString()});
const hash=bytes=>createHash('sha256').update(bytes).digest('hex');
const exists=file=>fs.stat(file).then(()=>true,()=>false);
async function waitFor(check,message,timeout=45000){
  const end=Date.now()+timeout;
  while(Date.now()<end){const value=await check();if(value)return value;await delay(50);}
  throw Error('Timed out: '+message);
}
async function count(file){
  try{return(await fs.readFile(file,'utf8')).split('\n').filter(Boolean).length;}
  catch(e){if(e.code==='ENOENT')return 0;throw e;}
}
async function walk(folder){
  const out=[];for(const item of await fs.readdir(folder,{withFileTypes:true}).catch(()=>[])){
    const file=path.join(folder,item.name);
    if(item.isDirectory())out.push(...await walk(file));else if(item.isFile())out.push(file);
  }return out;
}
async function coreSnapshot(profile){
  const files=(await walk(path.join(profile,'data/native-runtime'))).filter(file=>path.basename(file)==='orchestrator.sqlite');
  return files.map(file=>{
    const db=new DatabaseSync(file,{readOnly:true});
    try{return{file,tickets:db.prepare('SELECT value FROM ticket ORDER BY id').all().map(row=>JSON.parse(row.value)),
      triggers:db.prepare('SELECT value FROM trigger ORDER BY id').all().map(row=>JSON.parse(row.value)),
      master:db.prepare("SELECT value FROM kv WHERE key='master-id'").get()?.value};}finally{db.close();}
  });
}
const ticket=(snapshot,id)=>snapshot.flatMap(db=>db.tickets).find(row=>row.id===id);

class ProcessObserver{
  constructor(child,file){
    this.child=child;this.pending=new Map();this.serial=0;this.writes=Promise.resolve();this.errors='';
    this.ready=new Promise((resolve,reject)=>{this.resolveReady=resolve;this.rejectReady=reject;});
    this.closed=new Promise(resolve=>child.once('close',code=>{
      this.rejectReady(Error('Observer exited '+code+': '+this.errors));
      for(const p of this.pending.values())p.reject(Error('Observer exited '+code+': '+this.errors));
      this.pending.clear();resolve(code);
    }));
    child.once('error',e=>this.rejectReady(e));child.stderr.on('data',data=>{this.errors+=data;});
    let buffer='';
    child.stdout.on('data',chunk=>{
      buffer+=chunk;let end;
      while((end=buffer.indexOf('\n'))>=0){
        const line=buffer.slice(0,end);buffer=buffer.slice(end+1);if(!line)continue;
        const row=JSON.parse(line);this.writes=this.writes.then(()=>fs.appendFile(file,line+'\n'));
        if(row.kind==='ready')this.resolveReady(row);
        if(row.kind==='reply'){this.pending.get(row.id)?.resolve(row);this.pending.delete(row.id);}
      }
    });
  }
  static async open(pid,prefix,folder){
    const script=path.join(folder,'process-observer.py');await fs.copyFile(observerSource,script);
    const child=spawn('/usr/bin/python3',['-u',script,String(pid),prefix],{stdio:['pipe','pipe','pipe']});
    const value=new ProcessObserver(child,path.join(folder,'process-events.jsonl'));await value.ready;return value;
  }
  async snapshot(action='snapshot'){
    const id=++this.serial,before=process.hrtime.bigint();
    const result=await new Promise((resolve,reject)=>{
      this.pending.set(id,{resolve,reject});this.child.stdin.write(JSON.stringify({id,action})+'\n');
    });
    assert(BigInt(result.atNs)>=before&&BigInt(result.atNs)<=process.hrtime.bigint(),'Observer clock differs from Node monotonic clock');
    return result;
  }
  async close(){this.child.stdin.end();await this.closed;await this.writes;}
}
function textOf(value){
  if(typeof value==='string')return value;
  return Array.isArray(value)?value.filter(p=>p.type==='text').map(p=>p.text).join('\n'):'';
}
const toolCalls=body=>body.messages.flatMap(m=>m.tool_calls||[]).map(c=>({id:c.id,name:c.function.name,args:JSON.parse(c.function.arguments)}));
const program=body=>body.messages.filter(m=>m.role==='user').flatMap(m=>{try{return[JSON.parse(textOf(m.content))];}catch{return[];}});
class Provider{
  constructor(prefix,folder){this.prefix=prefix;this.folder=folder;this.errors=[];this.writes=Promise.resolve();this.sequence=0;}
  async start(){
    this.server=http.createServer(async(req,res)=>{
      try{
        assert(req.url.endsWith('/chat/completions'));const parts=[];for await(const part of req)parts.push(part);
        const body=JSON.parse(Buffer.concat(parts));const record={at:now(),path:req.url,body};
        this.writes=this.writes.then(()=>fs.appendFile(path.join(this.folder,'model-requests.jsonl'),JSON.stringify(record)+'\n'));
        const delta=this.answer(body);
        res.writeHead(200,{'Content-Type':'text/event-stream'});
        res.write('data: '+JSON.stringify({choices:[{index:0,delta,finish_reason:null}]})+'\n\n');
        res.write('data: '+JSON.stringify({choices:[{index:0,delta:{},finish_reason:delta.tool_calls?'tool_calls':'stop'}]})+'\n\n');
        res.end('data: [DONE]\n\n');
      }catch(error){this.errors.push(error.stack);res.writeHead(500,{'Content-Type':'application/json'}).end(JSON.stringify({error:{message:error.message}}));}
    });
    this.server.listen(0,'127.0.0.1');await once(this.server,'listening');this.url='http://127.0.0.1:'+this.server.address().port+'/v1';
  }
  call(body,name,args){
    assert(body.tools.some(t=>t.function?.name===name),'Actual model request did not declare '+name);
    return{tool_calls:[{index:0,id:'permission-call-'+(++this.sequence),type:'function',function:{name,arguments:JSON.stringify(args)}}]};
  }
  answer(body){
    const calls=toolCalls(body),packets=program(body);
    if(body.model==='permission-front'){
      const index=body.messages.findLastIndex(m=>m.role==='user'&&textOf(m.content).includes('RPS:'+this.prefix+':'));
      assert(index>=0,'Missing actual original');
      const key=textOf(body.messages[index].content).match(new RegExp('RPS:'+this.prefix+':([ab])'))?.[1];assert(key);
      const already=toolCalls({messages:body.messages.slice(index+1)}).some(c=>c.name==='send_request'&&c.args.project===key);
      return already?submitReply.delta('permission-reply-'+(++this.sequence),'原消息已提交给工作区。','原消息已提交。'):this.call(body,'send_request',{project:key,brief:'请把这次原始的隔离执行需求完整交给对应工作区处理。'});
    }
    if(body.model==='permission-main'){
      const ready=packets.findLast(p=>p.kind==='worker_report'&&p.state==='ready');
      if(ready&&!calls.some(c=>c.name==='orchestrator_reply'&&c.args.ticket_id===ready.ticket.ticket_id))
        return this.call(body,'orchestrator_reply',{purpose:'result',ticket_id:ready.ticket.ticket_id,text:'隔离执行已正常结束。'});
      const candidate=packets.findLast(p=>p.kind==='candidate');
      if(candidate&&!calls.some(c=>c.name==='orchestrator_route'&&c.args.decisions?.some(d=>d.trigger_id===candidate.trigger_id)))
        return this.call(body,'orchestrator_route',{decisions:[{kind:'accept',trigger_id:candidate.trigger_id,
          title:'权限保存回归',worktree_name:'permission-run',acknowledgement:'已收到隔离回归请求。'}]});
      return{content:'等待实际执行结果。'};
    }
    assert.equal(body.model,'permission-worker');
    const matches=[...JSON.stringify(body.messages).matchAll(new RegExp('RPS:'+this.prefix+':([ab])','g'))];
    const key=matches.at(-1)?.[1];assert(key,'Worker did not receive original identity');
    const shell=calls.findLast(c=>c.name==='shell');
    if(!shell){
      const marker=this.prefix+'_'+key;
      const python="import pathlib,sys,time\np=pathlib.Path('/workspace'); marker=sys.argv[1]\n"+
        "(p/'started').write_text(marker+'\\n'); i=0\n"+
        "while not (p/'release').exists():\n i+=1\n with (p/'progress').open('a') as f:f.write(str(i)+'\\n')\n time.sleep(.03)\n"+
        "(p/'finished').write_text(marker+'\\n'); print('released '+marker)\n";
      // An explicit argv marker is observable in the host PID namespace. The Shell
      // supervisor writes commands to a script, so its source need not appear in ps.
      const command="exec /usr/bin/python3 -c '"+python.replaceAll("'","'\\''")+"' '"+marker+"'";
      return this.call(body,'shell',{command,timeoutSeconds:120});
    }
    if(!calls.some(c=>c.name==='orchestrator_report')){
      const result=body.messages.findLast(m=>m.role==='tool'&&m.tool_call_id===shell.id);
      let actual;try{actual=JSON.parse(textOf(result?.content));}catch{}
      const ok=actual?.exit===0&&typeof actual.output==='string'&&actual.output.includes('released '+this.prefix+'_'+key);
      return this.call(body,'orchestrator_report',{state:ok?'ready':'failed',summary:ok?actual.output:'实际 Shell 未提供正常退出回执。',...(ok?{deliverables:[]}:{})});
    }
    return{content:'本轮已报告。'};
  }
  async close(){await new Promise(resolve=>this.server.close(resolve));await this.writes;}
}

class Journey{
  constructor(name){this.name=name;this.folder=path.join(output,name);this.profile=path.join(this.folder,'profile');this.prefix=nonce+'_'+name.replaceAll('-','');this.http=[];}
  async start(){
    await fs.mkdir(this.profile,{recursive:true});this.provider=new Provider(this.prefix,this.folder);await this.provider.start();
    for(const key of ['a','b'])await fs.mkdir(path.join(this.profile,'workspaces',key),{recursive:true});
    this.host=await isolatedHost.open(this.profile,path.join(output,'lib'),{...process.env,HOME:this.profile,USERPROFILE:this.profile});
    this.observer=await ProcessObserver.open(this.host.diagnostics().pid,this.prefix,this.folder);
    const original=JSON.parse(await this.host.call('loadSettings',[])),settings=structuredClone(original);
    // modelSettings is a read-only status projection whose revision changes on this initial save.
    delete settings.modelSettings;
    settings.autoSpeak=false;settings.agentDirectories=['a','b'].map(key=>({path:path.join(this.profile,'workspaces',key),writable:true,projectId:key}));
    for(const [role,model]of[['assistant','permission-front'],['orchestrator','permission-main'],['worker','permission-worker']])
      settings.roleModels[role]={...settings.roleModels[role],plugin:'deepseek',deepseek:{baseUrl:this.provider.url,model,key:'isolated-fixture-key'}};
    const setupCalls=[];
    const savedSetup=await settingsFixture.saveSettings(async(method,args)=>{
      const value=await this.host.call(method,args);setupCalls.push({method,args,value});return value;
    },settings);
    await fs.writeFile(path.join(this.folder,'setup-http.json'),JSON.stringify(setupCalls,null,2));
    assert(savedSetup,'Initial production settings save failed');
    const saved=settingsFixture.readSettings(path.join(this.profile,'config'),path.join(this.profile,'data'),{library:path.join(output,'lib')});
    await fs.writeFile(path.join(this.folder,'initial-settings.json'),JSON.stringify(saved,null,2));
  }
  file(key,name){return path.join(this.profile,'workspaces',key,name);}
  async request(route,args,privateRoute=false){
    const began=now(),headers={'X-Reduction':'1','Content-Type':'application/json'};
    if(privateRoute){
      const file=(await fs.readdir(path.join(this.profile,'config'))).find(n=>/^assistant-\d+\.header$/.test(n));assert(file);
      headers.Authorization=(await fs.readFile(path.join(this.profile,'config',file),'utf8')).trim().slice('Authorization: '.length);
    }
    const response=await fetch(this.host.base+route,{method:'POST',headers,body:JSON.stringify(args),signal:AbortSignal.timeout(60000)});
    const raw=await response.text(),received=now();let value;try{value=JSON.parse(raw);}catch{value={raw};}
    const record={route,args,began,received,status:response.status,value};this.http.push(record);return record;
  }
  async scope(key){return(await this.host.post('/chief/workspaces',{})).workspaces.find(row=>row.project===key)?.scope;}
  async run(key){
    assert.equal(await this.host.call('submitText',['@'+key+' RPS:'+this.prefix+':'+key+' 请启动隔离文件循环，等待 release 后报告实际结果。']),true);
    await waitFor(()=>exists(this.file(key,'started')),'real Shell started for '+key);
    const snapshot=await coreSnapshot(this.profile);
    const ids=snapshot.flatMap(db=>db.triggers).filter(t=>t.text.includes('RPS:'+this.prefix+':'+key)).map(t=>t.id);
    const row=snapshot.flatMap(db=>db.tickets.map(t=>({db:db.file,ticket:t}))).find(r=>ids.includes(r.ticket.origin.triggerId));
    assert(row,'No persisted Core Ticket for original');
    const processes=await waitFor(async()=>{const p=await this.observer.snapshot();return p.processes.some(r=>r.tag===key&&r.alive)?p:null;},'host OS identities');
    return{key,id:row.ticket.id,db:row.db,scope:await this.scope(key),snapshot,processes,count:await count(this.file(key,'progress'))};
  }
  async release(key){await fs.writeFile(this.file(key,'release'),'test-owned release\n');}
  async close(){
    const cleanup={};
    try{
      for(const key of ['a','b'])await this.release(key).catch(()=>{});
      if(this.observer)await waitFor(async()=>!(await this.observer.snapshot()).processes.some(p=>p.alive),'owned loops after release',12000).catch(e=>{cleanup.releaseFailure=e.message;});
      if(this.host){cleanup.beforeHost=this.host.diagnostics();await this.host.close();cleanup.afterHost=this.host.diagnostics();}
      if(this.observer){
        cleanup.afterHostProcesses=await this.observer.snapshot();
        if(cleanup.afterHostProcesses.processes.some(p=>p.alive)){
          cleanup.forced=await this.observer.snapshot('kill-owned');
          await waitFor(async()=>!(await this.observer.snapshot()).processes.some(p=>p.alive),'owned cleanup',4000);
        }
      }
    }catch(e){cleanup.failure=e.stack;}
    finally{
      if(this.observer)await this.observer.close().catch(e=>{cleanup.observerFailure=e.message;});
      if(this.provider)await this.provider.close().catch(e=>{cleanup.providerFailure=e.message;});
      await fs.writeFile(path.join(this.folder,'http.json'),JSON.stringify(this.http,null,2));
      await fs.writeFile(path.join(this.folder,'cleanup.json'),JSON.stringify(cleanup,null,2));
    }return cleanup;
  }
}

async function main(){
  assert(!await exists(output),'Evidence directory already exists');await fs.mkdir(path.join(output,'lib'),{recursive:true});
  const jars=(await fs.readdir(library)).filter(n=>n.endsWith('.jar'));assert(jars.includes('desktop.jar'));
  const candidate=[];for(const name of jars){
    const bytes=await fs.readFile(path.join(library,name));await fs.writeFile(path.join(output,'lib',name),bytes);candidate.push({name,sha256:hash(bytes),bytes:bytes.length});
  }
  const fixtureClass=path.join(repo,'dev/checks/integration/desktop-windows/build/classes/kotlin/test/com/mindtravel/reduction/checks/desktopwindows/support/SettingsFixture.class');
  const fixtureHash=hash(await fs.readFile(fixtureClass));
  const report={schema:1,scope:'MainKt, loopback DeepSeek SSE, actual HTTP/SQLite/native Shell; Linux/WSL host only',executionHost:process.platform,
    java:isolatedHost.java,started:now(),candidate,fixtureClass,fixtureHash,sourceHash:hash(await fs.readFile(__filename)),observerHash:hash(await fs.readFile(observerSource)),cases:[]};
  await fs.writeFile(path.join(output,'candidate.json'),JSON.stringify(report,null,2));
  async function scenario(name,work){
    const j=new Journey(name),r={name,events:[],observations:{},failures:[]};report.cases.push(r);
    try{await j.start();await work(j,r);}catch(e){r.setupOrExecutionFailure=e.stack;r.failures.push(e.message);}
    finally{
      r.cleanup=await j.close();if(r.cleanup.failure)r.failures.push('Cleanup unconfirmed');
      r.providerErrors=j.provider?.errors||[];if(r.providerErrors.length)r.failures.push('Provider rejected actual request');
    }
    r.passed=r.failures.length===0;await fs.writeFile(path.join(output,'observed.json'),JSON.stringify(report,null,2));
  }
  function check(r,event,condition,message){r.events.push({event,passed:!!condition});if(!condition)r.failures.push(event+': '+message);}
  await scenario('ui-control',async(j,r)=>{
    const job=await j.run('a'),response=await j.request('/chief/cancel',{project:'a',id:job.id,scope:job.scope});
    const after=await coreSnapshot(j.profile);
    if(response.status===200)await waitFor(async()=>!(await j.observer.snapshot()).processes.some(p=>p.tag==='a'&&p.alive),'cancelled tree',8000).catch(()=>{});
    const processes=await j.observer.snapshot();r.observations={job,response,after,processes};
    check(r,'PC03',response.status===200&&response.value.ok===true&&ticket(after,job.id)?.ended?.by==='human'&&!processes.processes.some(p=>p.tag==='a'&&p.alive),
      'UI cancellation must exist, stop persisted Ticket and release actual resources');
  });
  await scenario('stale-scope',async(j,r)=>{
    const job=await j.run('a');r.observations.job=job;
    for(const [route,event,privateRoute]of[['/chief/cancel','PC01',false],['/assistant/cancel','PC02',true]]){
      const before=await coreSnapshot(j.profile),response=await j.request(route,{project:'a',id:job.id,scope:'stale-'+job.scope},privateRoute);
      const after=await coreSnapshot(j.profile),processes=await j.observer.snapshot();r.observations[event]={before,response,after,processes};
      check(r,event,[400,403,409].includes(response.status)&&JSON.stringify(ticket(before,job.id))===JSON.stringify(ticket(after,job.id))&&processes.processes.some(p=>p.tag==='a'&&p.alive),
        'stale scope must be rejected by an existing route without mutation');
    }
  });
  await scenario('save-independent',async(j,r)=>{
    const a=await j.run('a'),b=await j.run('b'),before=await j.observer.snapshot();
    const original=JSON.parse(await j.host.call('loadSettings',[]));assert(original.settingsContext?.libraryId);
    const proposed=structuredClone(original);proposed.agentDirectories=proposed.agentDirectories.map(row=>row.projectId==='a'?{...row,writable:false}:row);
    r.events.push({event:'PS01',passed:true});
    const response=await j.request('/bridge/saveSettings',[JSON.stringify({original,settings:proposed})]);
    const processesAtReply=await j.observer.snapshot(),aAtReply=await count(j.file('a','progress')),bAtReply=await count(j.file('b','progress'));
    let receipt;try{receipt=JSON.parse(response.value.result);}catch{}
    const persisted=settingsFixture.readSettings(path.join(j.profile,'config'),path.join(j.profile,'data'),{library:path.join(output,'lib')});
    await delay(1200);
    const processesLater=await j.observer.snapshot(),aLater=await count(j.file('a','progress')),bLater=await count(j.file('b','progress'));
    const ownedA=processesAtReply.processes.filter(p=>p.tag==='a'),beforeB=before.processes.filter(p=>p.tag==='b'&&p.alive).map(p=>p.identity);
    const exitsBeforeReceipt=ownedA.length>0&&ownedA.every(p=>!p.alive&&p.exitNs&&BigInt(p.exitNs)<=BigInt(response.received.ns));
    r.observations={a,b,before,original,proposed,response,receipt,persisted,processesAtReply,processesLater,aAtReply,aLater,bAtReply,bLater};
    check(r,'PS02',response.status===200&&receipt?.version===1&&receipt.ok===true&&receipt.settings?.settingsContext?.libraryId===original.settingsContext.libraryId&&
      persisted.agentDirectories.find(row=>row.projectId==='a')?.writable===false&&exitsBeforeReceipt&&aAtReply===aLater,
      'saved success must follow observed native exit, settings readback and no later A writes');
    check(r,'PS03',persisted.agentDirectories.find(row=>row.projectId==='b')?.writable===true&&processesLater.processes.some(p=>p.tag==='b'&&p.alive&&beforeB.includes(p.identity))&&bLater>bAtReply,
      'the same disjoint B execution must remain alive and make progress');
  });
  report.fixtureHashAfter=hash(await fs.readFile(fixtureClass));report.finished=now();
  report.passed=report.fixtureHash===report.fixtureHashAfter&&report.cases.every(c=>c.passed);
  await fs.writeFile(path.join(output,'observed.json'),JSON.stringify(report,null,2));
  console.log(JSON.stringify({passed:report.passed,cases:report.cases.map(c=>({name:c.name,passed:c.passed,failures:c.failures})),evidence:output},null,2));
  if(!report.passed)process.exitCode=1;
}
main().catch(async e=>{console.error(e.stack);if(await exists(output))await fs.writeFile(path.join(output,'fatal.json'),JSON.stringify({error:e.stack,at:now()},null,2));process.exitCode=1;});
