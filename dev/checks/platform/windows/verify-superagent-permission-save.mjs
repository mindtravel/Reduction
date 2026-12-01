import assert from 'node:assert/strict';
import {readFile,writeFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const [file,output]=process.argv.slice(2);
assert(file&&output,'Use <observed.json> <report.json>');
const observed=JSON.parse(await readFile(file,'utf8'));
const document=new URL('../../../../docs/platform/windows/superagent-permission-save.md',import.meta.url);
const control=await readDocumentedMachine(document,{section:'控制入口',labels:{
  PC01:'UI 拒绝旧 scope',PC02:'私有入口拒绝旧 scope',PC03:'UI 使用当前 scope 取消'}});
const saving=await readDocumentedMachine(document,{section:'权限保存',labels:{
  PS01:'请求收窄 A 写权限',PS02:'原进程退出早于保存成功',PS03:'不相交 B 保持运行'}});
const ticket=(snapshot,id)=>snapshot.flatMap(db=>db.tickets).find(row=>row.id===id);
const scenario=(data,name)=>{const found=data.cases.find(c=>c.name===name);assert(found,'Missing '+name);return found;};
function running(job){
  assert(job.id&&job.scope&&job.count>0,'Missing real running Ticket/files');
  assert(ticket(job.snapshot,job.id),'Missing independently read persisted Ticket');
  assert(job.processes.processes.some(p=>p.tag===job.key&&p.alive&&p.pid>0&&p.start&&p.identity===p.pid+':'+p.start),'Missing host PID/start-time identity');
}
function check(data,event){
  if(event==='PC03'){
    const p=scenario(data,'ui-control').observations;running(p.job);
    assert.equal(p.response.route,'/chief/cancel');assert.equal(p.response.args.scope,p.job.scope);
    assert.equal(p.response.status,200,'Current UI cancellation route is unavailable');assert.equal(p.response.value.ok,true);
    assert.equal(ticket(p.after,p.job.id).ended.by,'human');
    assert(!p.processes.processes.some(r=>r.tag==='a'&&r.alive),'Cancellation returned with an owned process alive');
    return{event,state:'Stopped'};
  }
  if(event==='PC01'||event==='PC02'){
    const c=scenario(data,'stale-scope'),p=c.observations[event],job=c.observations.job;running(job);
    assert.equal(p.response.route,event==='PC01'?'/chief/cancel':'/assistant/cancel');
    assert.notEqual(p.response.args.scope,job.scope);
    assert([400,403,409].includes(p.response.status),'A stale scope must be rejected by an existing route; 404 is not proof');
    assert.deepEqual(ticket(p.after,job.id),ticket(p.before,job.id),'Stale scope changed the persisted Ticket');
    assert(p.processes.processes.some(r=>r.tag==='a'&&r.alive),'Stale scope stopped current work');
    return{event,state:'Refused'};
  }
  const p=scenario(data,'save-independent').observations;running(p.a);running(p.b);
  if(event==='PS01'){
    assert.equal(p.response.route,'/bridge/saveSettings');
    const submitted=JSON.parse(p.response.args[0]);
    assert.deepEqual(submitted.original,p.original);assert.deepEqual(submitted.settings,p.proposed);
    assert(p.original.settingsContext.libraryId);assert.equal(p.original.agentDirectories.find(d=>d.projectId==='a').writable,true);
    assert.equal(p.proposed.agentDirectories.find(d=>d.projectId==='a').writable,false);
    return{event,state:'Saving'};
  }
  if(event==='PS02'){
    assert.equal(p.response.status,200);assert.equal(p.receipt.ok,true);assert.equal(p.receipt.version,1);
    assert.deepEqual(JSON.parse(p.response.value.result),p.receipt);
    assert.equal(p.receipt.settings.settingsContext.libraryId,p.original.settingsContext.libraryId);
    assert.equal(p.persisted.agentDirectories.find(d=>d.projectId==='a').writable,false);
    const owned=p.processesAtReply.processes.filter(r=>r.tag==='a');assert(owned.length>0);
    for(const process of owned){
      assert.equal(process.alive,false,'An A resource was still alive after settings success');
      assert(process.exitNs&&BigInt(process.exitNs)<=BigInt(p.response.received.ns),'Native exit was not observed before settings success');
    }
    assert.equal(p.aAtReply,p.aLater,'A wrote after settings success');
    return{event,state:'Saved'};
  }
  assert.equal(event,'PS03');
  assert.equal(p.persisted.agentDirectories.find(d=>d.projectId==='b').writable,true);
  const ids=p.before.processes.filter(r=>r.tag==='b'&&r.alive).map(r=>r.identity);
  assert(p.processesLater.processes.some(r=>r.tag==='b'&&r.alive&&ids.includes(r.identity)),'Original disjoint B execution stopped');
  assert(p.bLater>p.bAtReply,'B made no continued file progress');
  return{event,state:'Independent'};
}
const result={passed:false,executionHost:observed.executionHost,edges:[],failures:[],negativeControls:[]};
try{
  assert.equal(observed.executionHost,'linux');assert.equal(observed.fixtureHash,observed.fixtureHashAfter);
  assert(observed.candidate.some(j=>j.name==='desktop.jar'&&/^[a-f0-9]{64}$/.test(j.sha256)));
}catch(error){result.failures.push({boundary:'candidate',message:error.message});}
for(const event of ['PC01','PC02','PC03','PS01','PS02','PS03']){
  try{result.edges.push(check(observed,event));}
  catch(error){result.failures.push({event,location:(event.startsWith('PC')?control:saving).location(event),message:error.message});}
}
for(const c of observed.cases){
  if(c.setupOrExecutionFailure)result.failures.push({scenario:c.name,message:c.setupOrExecutionFailure});
  if(c.cleanup?.failure||c.cleanup?.observerFailure||c.cleanup?.providerFailure)result.failures.push({scenario:c.name,message:'Cleanup was not confirmed'});
  if(c.providerErrors?.length)result.failures.push({scenario:c.name,message:'Fixture provider rejected the actual model request'});
}
for(const [name,event,mutate]of[
    ['missing-ui-route','PC03',d=>{scenario(d,'ui-control').observations.response.status=404;}],
    ['stale-control-accepted','PC02',d=>{scenario(d,'stale-scope').observations.PC02.response.status=200;}],
    ['saved-before-native-exit','PS02',d=>{scenario(d,'save-independent').observations.processesAtReply.processes.find(p=>p.tag==='a').exitNs=(BigInt(scenario(d,'save-independent').observations.response.received.ns)+1n).toString();}],
    ['late-write','PS02',d=>{scenario(d,'save-independent').observations.aLater++;}],
    ['stopped-disjoint-workspace','PS03',d=>{scenario(d,'save-independent').observations.processesLater.processes.filter(p=>p.tag==='b').forEach(p=>{p.alive=false;});}],
  ]){
    // Only a positive observation can establish that its corrupted counterpart
    // is rejected for the intended reason. Other edges remain explicitly pending.
    if(!result.edges.some(edge=>edge.event===event))continue;
    const changed=structuredClone(observed);mutate(changed);
    assert.throws(()=>check(changed,event),name);result.negativeControls.push(name);
}
if(!result.failures.length){
  control.machine.verifyCoverage(result.edges.filter(e=>e.event.startsWith('PC')).map(e=>[e]));
  saving.machine.verifyCoverage([result.edges.filter(e=>e.event.startsWith('PS'))]);
  result.passed=true;
}else result.negativeControlsPending='Negative controls for failing positive edges remain unverified.';
await writeFile(output,JSON.stringify(result,null,2));
console.log(JSON.stringify(result,null,2));if(!result.passed)process.exitCode=1;
