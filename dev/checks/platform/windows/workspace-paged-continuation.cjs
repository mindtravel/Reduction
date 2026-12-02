const savedApi = require('../../support/desktop/saved-api-fixture.cjs');
// Real model HTTP, desktop host, tool effects and ticket ledger; no cumulative quota fixture.
const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const http = require('node:http');
const os = require('node:os');
const path = require('node:path');
const {randomUUID,createHash} = require('node:crypto');
const {once} = require('node:events');
const {setTimeout: delay} = require('node:timers/promises');
const {pathToFileURL} = require('node:url');
const {open} = require('../../support/desktop/isolated-host.cjs');
const {saveSettings} = require('../../support/desktop/settings-fixture.cjs');

const pageMarker = 'FROZEN_MATERIAL_PAGE_73';
const delivery = 'Delivered from actual fixture receipts.';
const uncertainCommand = 'printf "SIDE_EFFECT_73\\n" >> uncertain-effect.txt; exit 23';
function message(text) { return {type:'message',content:[{type:'output_text',text}]}; }
function call(input,name,args,id,index) {
  const declared=(input.tools||[]).find(tool=>tool.name===name);
  if (declared?.parameters?.properties?.summary) args={summary:'Synthetic fixture operation',...args};
  return {type:'function_call',name,arguments:JSON.stringify(args),call_id:id};
}
function users(input) {
  return input.input.filter(row=>row.role==='user').map(row=>(row.content||[]).map(part=>part.text||'').join('')).join('\n');
}
function context(input) {
  for(const row of input.input.filter(row=>row.role==='user')) {
    try { const value=JSON.parse((row.content||[]).map(part=>part.text||'').join('')); if(value.controlProtocol)return value; } catch {}
  }
  throw Error('Chief did not receive a structured supervision context');
}
async function findFiles(root,name) {
  const result=[];
  for(const entry of await fs.readdir(root,{withFileTypes:true})) {
    const file=path.join(root,entry.name);
    if(entry.isDirectory()) result.push(...await findFiles(file,name));
    else if(entry.name===name)result.push(file);
  }
  return result;
}

async function run() {
  const {DatabaseSync}=require('node:sqlite');
  const {readDocumentedMachine}=await import('../../support/model/documented-machine.mjs');
  const contract=await readDocumentedMachine(new URL('../../../../docs/plugin/harness/harness-loop-contract.md',pathToFileURL(__filename)),{
    section:'Chief 控制继续与结束',labels:{
      HC01:'接收已授权请求',HC02:'超过旧工具轮数仍接收下一批',HC03:'超过旧读取额度仍返回真实页',
      HC04:'重复失败交Chief后明确继续或调整',HC05:'Chief 根据回执选择提交结束',
      HC06:'用户停止或执行授权撤销',HC07:'传输失败结束当前请求',HC08:'非法工具批次在执行前拒绝',
      HC09:'Chief 选择暂停并保留回执',HC10:'Chief 选择停止并确认执行结束',HC11:'Chief 根据交付缺口决定续办'
    }});
  const tempRoot=await fs.realpath(os.tmpdir());
  const profile=await fs.mkdtemp(path.join(tempRoot,'reduction-continuation-'));
  const workspace=path.join(profile,'alpha');
  const observations=[];
  let host,db,settings,attempt,fixtureError;
  function step(event,state) {
    attempt.trace.push({event,state});
    contract.machine.verifyTrace(attempt.trace);
  }
  function worker(input) {
    const names=(input.tools||[]).map(tool=>tool.name);
    if(!names.includes('calculator'))return message('Synthetic notification received.');
    if(!attempt.started){
      attempt.started=true;step('HC01','Running');
      if(attempt.kind==='productive') {
        const payloads=input.input.filter(row=>row.role==='user').flatMap(row=>{
          try{return [JSON.parse((row.content||[]).map(part=>part.text||'').join(''))];}catch{return [];}
        });
        const current=payloads.find(value=>Array.isArray(value.readState));
        assert(current,'Missing actual material-state projection');
        const sizes=new Map();
        const visit=value=>{
          if(!value||typeof value!=='object')return;
          if(typeof value.ref==='string'&&Number.isInteger(value.chars))sizes.set(value.ref,value.chars);
          for(const child of Object.values(value))visit(child);
        };
        visit(current);
        const refs=current.readState.map(row=>row.ref);
        for(const ref of refs)assert(sizes.has(ref),'No independent size for declared material '+ref);
        attempt.originalReadAllowance=4+2*refs.reduce((sum,ref)=>sum+Math.ceil(sizes.get(ref)/4000),0);
        attempt.readTarget=attempt.originalReadAllowance+2;
      }
    }
    if(attempt.ended)throw Error('A tool-capable request arrived after the explicit stop');
    const text=users(input);
    const receipts=input.input.filter(row=>row.type==='function_call_output');
    if(receipts.length>24&&!attempt.beyond){attempt.beyond=true;step('HC02','Running');}
    while(attempt.acknowledged<attempt.actions.length) {
      const action=attempt.actions[attempt.acknowledged++];
      assert(['continue','adjust'].includes(action.action),'Worker continued after pause/stop');
      assert(text.includes(action.guidance),'Chief guidance did not reach the same node continuation');
      step(action.trigger==='repeated_failure'?'HC04':'HC11','Running');
    }
    if(attempt.kind==='protocol'){
      attempt.sentInvalidBatch=true;
      return Array.from({length:33},(_,i)=>call(input,'calculator',{expression:'1+1'},'oversize-'+i));
    }
    if(attempt.kind==='transport')return null;
    if(attempt.kind==='repair') {
      if(!attempt.actions.length)return message('The requested artifact is still missing.');
      if(!attempt.wrote){attempt.wrote=true;return call(input,'shell',{command:'printf "REPAIR_BYTES_73\\n" > required-result.txt'},'repair-write');}
      return message(delivery);
    }
    if(['continue','pause','stop','uncertain'].includes(attempt.kind)) {
      if(attempt.kind==='uncertain'&&!attempt.initialEffect) {
        attempt.initialEffect=true;
        return call(input,'shell',{command:uncertainCommand},'uncertain-first');
      }
      const rounds=attempt.kind==='continue'?2:1;
      if(attempt.actions.length<rounds) {
        const boundary=(attempt.actions.length+1)*3;
        assert(attempt.failed<boundary,'Missing Chief supervision before another worker request');
        attempt.failed++;
        return call(input,'calculator',{expression:'('},'failed-'+attempt.failed);
      }
      if(attempt.kind==='uncertain') {
        if(!attempt.repeatedEffect) {
          attempt.repeatedEffect=true;
          return call(input,'shell',{command:uncertainCommand},'uncertain-repeat');
        }
        const refusal=receipts.find(row=>row.call_id==='uncertain-repeat');
        assert(refusal?.output.includes('该操作已发起'),'The repeated write was not refused with its actual receipt');
        attempt.reconcileReceipt=refusal.output;
        return message('The existing-operation receipt refused replay; the original effect remains unchanged.');
      }
      assert.equal(attempt.kind,'continue');
      if(attempt.after++<2)return call(input,'calculator',{expression:'30+7'},'after-chief-'+attempt.after);
      return message(delivery);
    }
    if(attempt.before<(attempt.kind==='productive'?30:40)) {
      attempt.before++;
      return call(input,'calculator',{expression:attempt.before+'+101'},'pre-'+attempt.before);
    }
    if(['user-cancel','revoke'].includes(attempt.kind))return 'WAIT';
    if(attempt.pageRequests<attempt.readTarget) {
      if(attempt.pageRequests)assert(text.includes(pageMarker),'Actual frozen page was lost');
      if(attempt.pageRequests>attempt.originalReadAllowance&&!attempt.readBeyond){attempt.readBeyond=true;step('HC03','Running');}
      attempt.pageRequests++;
      return message(JSON.stringify({_read:'file/0',offset:4000}));
    }
    assert(text.includes(pageMarker));
    if(attempt.after<10) {
      attempt.after++;
      return call(input,'calculator',{expression:attempt.after+'+201'},'post-'+attempt.after);
    }
    assert(receipts.some(row=>row.call_id==='pre-30')&&receipts.some(row=>row.call_id==='post-10'));
    return message(delivery);
  }
  function supervise(input) {
    const value=context(input);
    let results=value.observedResults;
    if(typeof results==='object'&&results.ref) {
      const id='supervision-read-'+attempt.actions.length;
      const receipt=input.input.find(row=>row.type==='function_call_output'&&row.call_id===id);
      if(!receipt)return call(input,'read_material',{ref:results.ref,offset:0},id);
      const page=JSON.parse(receipt.output).page;
      assert(page?.text,'Chief material read did not return the actual failure evidence');
      results=page.text;
    }
    const actual=JSON.parse(results);
    if(value.trigger==='repeated_failure') {
      assert(actual.length>=3);
      assert(actual.every(row=>row.callId&&row.tool&&typeof row.result==='string'&&row.result.length));
      assert.equal(new Set(actual.map(row=>row.callId)).size,actual.length);
      if(attempt.kind==='uncertain')assert(actual.some(row=>row.tool==='shell'&&row.arguments.command===uncertainCommand));
    } else {
      assert(value.node.staffResult||value.deliveryProgress.missing.length);
    }
    let action;
    if(attempt.kind==='continue')action=attempt.actions.length===0?'continue':'adjust';
    else if(attempt.kind==='uncertain')action=attempt.actions.length===0?'continue':'stop';
    else if(attempt.kind==='repair')action='adjust';
    else action=attempt.kind==='stop'?'stop':'pause';
    const decision={action,reason:'CHIEF_DECISION_73_'+action,
      guidance:['continue','adjust'].includes(action)?'CHIEF_GUIDANCE_73_'+attempt.actions.length:''};
    attempt.actions.push({...decision,trigger:value.trigger,observed:actual,observedWire:results,nodeAttempt:value.node.attempts});
    if(['pause','stop'].includes(action))attempt.ended=true;
    return call(input,'supervise_node',decision,'supervision-'+attempt.actions.length);
  }
  const api=http.createServer(async(req,res)=>{
    try {
      assert.equal(req.url,'/v1/responses');
      const parts=[];for await(const part of req)parts.push(part);
      const input=JSON.parse(Buffer.concat(parts));
      if(input.dots_release_tool_lease){res.writeHead(200,{'Content-Type':'application/json'}).end('{}');return;}
      const names=(input.tools||[]).map(tool=>tool.name);
      let output;
      if(names.includes('supervise_node'))output=supervise(input);
      else if(names.includes('submit_plan')) {
        output=call(input,'submit_plan',{nodes:[{title:'Synthetic continuation',task:'Use the supplied evidence and follow Chief guidance.',
          actor:attempt.kind==='productive'?'chief':'staff',
          deliverables:[attempt.kind==='repair'?{kind:'file',subject:'required-result.txt'}:{kind:'text',subject:'Measured result'}]}]},'plan');
      } else if(names.includes('submit_report')) {
        attempt.reports++;
        output=call(input,'submit_report',{report:'Chief accepted the actual fixture evidence.',summary:'Verified fixture.'},'report-'+attempt.reports);
      } else output=worker(input);
      if(output==='WAIT') {
        attempt.pending=true;
        res.on('close',()=>{attempt.disconnected=true;});
        res.writeHead(200,{'Content-Type':'text/event-stream'});res.flushHeaders();
        return;
      }
      if(output===null) {
        attempt.transportFailed=true;
        res.writeHead(400,{'Content-Type':'application/json'}).end(JSON.stringify({error:{message:'TRANSPORT_FAILURE_73',type:'invalid_request_error'}}));
        return;
      }
      const response={output:Array.isArray(output)?output:[output],metadata:input.metadata};
      res.writeHead(200,{'Content-Type':'text/event-stream'}).end('data: '+JSON.stringify({type:'response.completed',response})+'\n\n');
    } catch(error){fixtureError??=error;if(!res.destroyed)res.writeHead(500).end('{}');}
  });
  async function waitFor(check,label) {
    const deadline=Date.now()+45000;
    while(Date.now()<deadline){if(fixtureError)throw fixtureError;const value=await check();if(value)return value;await delay(50);}
    throw Error('Timed out: '+label);
  }
  async function readLedger(read,label) {
    return (await waitFor(()=>{
      try{return {value:read()};}catch(error){if(error.errcode===5)return null;throw error;}
    },label)).value;
  }
  async function verify(kind) {
    console.log('CASE '+kind);
    attempt={kind,before:0,after:0,failed:0,pageRequests:0,actions:[],acknowledged:0,reports:0,trace:[]};
    const id=(await host.post('/assistant/submit',{project:'alpha',goal:'Synthetic continuation '+kind+' '+randomUUID(),files:['sample.md'],request:randomUUID()})).id;
    attempt.ticketId=id;
    if(['user-cancel','revoke'].includes(kind)) {
      await waitFor(()=>attempt.pending,'held model request after forty actual tools');
      if(kind==='user-cancel')await host.post('/assistant/cancel',{project:'alpha',id});
      else {settings.agentDirectories=[];assert(await saveSettings(host.call.bind(host),settings));}
      await waitFor(()=>attempt.disconnected,'actual model connection cancellation');
    }
    if(!db){db=new DatabaseSync(path.join(profile,'data','workspace-chiefs','tickets.sqlite3'),{readOnly:true});db.exec('PRAGMA busy_timeout=0');}
    const read=()=>{try{return JSON.parse(db.prepare('SELECT body FROM ticket WHERE id=?').get(id).body);}catch(error){if(error.errcode===5)return null;throw error;}};
    const ticket=await waitFor(()=>{
      const value=read();
      if(!value||!['done','paused','cancelled','failed'].includes(value.status))return null;
      if(value.status==='cancelled'&&value.cancellation?.stopped!==true)return null;
      return value;
    },'terminal ticket '+kind);
    const calls=await readLedger(()=>db.prepare('SELECT id,node,attempt,name,status,coalesce(error,\'\') AS error FROM workspace_call WHERE ticket=? ORDER BY rowid').all(id),'tool ledger read');
    const node=ticket.nodes[0];
    assert.equal(await readLedger(()=>db.prepare('SELECT count(*) AS n FROM workspace_call WHERE ticket=? AND status=\'running\'').get(id).n,'running-call read'),0);
    const count=calls.length;await delay(100);
    assert.equal(await readLedger(()=>db.prepare('SELECT count(*) AS n FROM workspace_call WHERE ticket=?').get(id).n,'final effect count'),count,'Effects continued after the chosen stop');
    for(const item of node.supervisions||[]) {
      assert(item.callIds.every(callId=>calls.some(row=>row.id===callId)));
      assert(item.callDigest&&item.decision.action);
      const expected=attempt.actions[(node.supervisions||[]).indexOf(item)];
      assert.equal(item.decision.action,expected.action);
      assert(!Object.hasOwn(item,'observedResults'),'Private tool bodies leaked into the public ticket');
      assert.deepEqual(item.observedCallIds,expected.observed.map(row=>row.callId));
      assert.equal(item.observedResultDigest,createHash('sha256').update(expected.observedWire).digest('hex'));
    }
    if(kind==='productive') {
      assert.equal(ticket.status,'done');assert.equal(calls.length,40);assert(calls.every(row=>row.status==='ok'));
      assert.equal(attempt.before,30);assert.equal(attempt.after,10);assert(attempt.originalReadAllowance>=4);assert.equal(attempt.pageRequests,attempt.originalReadAllowance+2);
      assert.equal(node.stopReason,'returned');assert.equal(node.textDelivery,delivery);
      step('HC05','Completed');
    } else if(kind==='continue') {
      assert.equal(ticket.status,'done');assert.equal(calls.filter(row=>row.status==='failed').length,6);
      assert.equal(calls.filter(row=>row.status==='ok').length,2);
      assert.deepEqual(attempt.actions.map(row=>row.action),['continue','adjust']);
      assert.equal(node.supervisions.length,2);step('HC05','Completed');
    } else if(kind==='repair') {
      assert.equal(ticket.status,'done');assert.equal(node.attempts,3);
      assert.equal(node.supervisions[0].decision.action,'adjust');
      const files=await findFiles(profile,'required-result.txt');assert(files.length);
      assert.equal(await fs.readFile(files[0],'utf8'),'REPAIR_BYTES_73\n');
      assert.equal(calls.filter(row=>row.name==='shell'&&row.status==='ok').length,1);step('HC05','Completed');
    } else if(kind==='uncertain') {
      assert.equal(ticket.status,'done');
      assert.deepEqual(attempt.actions.map(row=>row.action),['continue']);
      assert(attempt.reconcileReceipt);
      assert(calls.some(row=>row.name==='shell'&&row.error==='reconcile_write'));
      const files=await findFiles(profile,'uncertain-effect.txt');assert(files.length,'Initial uncertain effect did not occur');
      assert.equal(await fs.readFile(files[0],'utf8'),'SIDE_EFFECT_73\n','Chief continuation replayed an uncertain effect');
      step('HC05','Completed');
    } else if(kind==='pause') {
      assert.equal(ticket.status,'paused');assert.equal(calls.length,3);step('HC09','Paused');
    } else if(kind==='stop') {
      assert.equal(ticket.status,'cancelled');assert.equal(ticket.cancellation.stopped,true);assert.equal(calls.length,3);step('HC10','Stopped');
    } else if(['user-cancel','revoke'].includes(kind)) {
      assert.equal(ticket.status,'cancelled');assert.equal(ticket.cancellation.stopped,true);
      assert.equal(calls.length,40);assert.equal(attempt.disconnected,true);step('HC06','Cancelled');
    } else {
      assert.equal(ticket.status,'paused');assert.equal(calls.length,0);
      assert.equal(node.supervisions[0].decision.action,'pause');
      if(kind==='transport')assert(node.staffResult.blocker.includes('TRANSPORT_FAILURE_73'));
      step(kind==='protocol'?'HC08':'HC07','Failed');
    }
    observations.push({kind,source:'actual HTTP model, desktop host and read-only SQLite',ticketId:id,
      status:ticket.status,attempts:node.attempts,calls,supervisions:node.supervisions||[],trace:attempt.trace,
      before:attempt.before,after:attempt.after,materialReads:attempt.pageRequests,originalReadAllowance:attempt.originalReadAllowance,actions:attempt.actions,
      cancellation:ticket.cancellation||null});
  }
  try {
    await fs.mkdir(workspace);await fs.writeFile(path.join(workspace,'sample.md'),'x'.repeat(4670)+pageMarker+'y'.repeat(4200));
    api.listen(0,'127.0.0.1');await once(api,'listening');
    const env=Object.fromEntries(Object.entries(process.env).filter(([name])=>!name.startsWith('REDUCTION_')));
    env.REDUCTION_TOOLS_DIR=path.join(profile,'tools');
    host=await open(profile,undefined,env);
    await savedApi.saveLocalApi(host.post.bind(host),'dot','http://127.0.0.1:'+api.address().port+'/v1/responses');
    settings=JSON.parse(await host.call('loadSettings',[]));
    settings.autoSpeak=false;settings.calculatorEnabled=true;settings.opencodeEnabled=true;
    settings.agentDirectories=[{projectId:'alpha',path:workspace,writable:false}];
    for(const row of Object.values(settings.roleModels))row.plugin='dot-astra';
    assert(await saveSettings(host.call.bind(host),settings));
    for(const kind of ['productive','continue','pause','stop','repair','uncertain','protocol','transport','user-cancel','revoke'])await verify(kind);
    const covered=contract.machine.verifyCoverage(observations.map(row=>row.trace));
    const wrong=structuredClone(observations[0].trace);wrong.at(-1).state='Running';
    assert.throws(()=>contract.machine.verifyTrace(wrong),/HC05/);
    const result={status:'passed',covered,negativeControls:1,observations};
    if(process.env.REDUCTION_CONTINUATION_EVIDENCE)await fs.writeFile(process.env.REDUCTION_CONTINUATION_EVIDENCE,JSON.stringify(result,null,2));
    console.log('PASS unlimited productive tools/materials, actual Chief continue/adjust/pause/stop, cancellation/revocation and uncertain-effect isolation');
    console.log('CONTINUATION_RECEIPT '+JSON.stringify(result));
  } catch(error) {
    let ledger;
    try {if(db&&attempt?.ticketId)ledger=JSON.parse(db.prepare('SELECT body FROM ticket WHERE id=?').get(attempt.ticketId).body);}catch(observe){ledger={observationError:String(observe)};}
    if(process.env.REDUCTION_CONTINUATION_EVIDENCE)await fs.writeFile(process.env.REDUCTION_CONTINUATION_EVIDENCE,JSON.stringify({status:'failed',error:String(error),attempt,ledger,observations},null,2));
    throw error;
  } finally {
    db?.close();
    try {await host?.close();} finally {
      api.closeAllConnections();await new Promise(resolve=>api.close(resolve));
      const target=await fs.realpath(profile);
      if(path.dirname(target)===tempRoot&&path.basename(target).startsWith('reduction-continuation-'))
        await fs.rm(target,{recursive:true,force:true,maxRetries:4,retryDelay:200});
    }
  }
}
if(require.main===module)run().catch(error=>{console.error(error);process.exitCode=1;});
module.exports=run;
