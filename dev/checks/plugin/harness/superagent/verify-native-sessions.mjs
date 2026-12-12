import assert from 'node:assert/strict';
import {readFile,writeFile,mkdir} from 'node:fs/promises';
import path from 'node:path';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';
const [directory,output]=process.argv.slice(2);
assert(directory&&output,'Use <nativeSessionEvidence directory> <output.json>');
const labels={NS01:'唤醒',NS02:'读取',NS03:'轮次结束',NS04:'请求失败',NS05:'恢复历史',NS06:'请求取消',NS07:'已退出',NS08:'关闭失败',NS09:'取消后关闭失败',NS10:'再次关闭失败',NS11:'确认清理'};
const {machine}=await readDocumentedMachine(new URL('../../../../../docs/plugin/harness/agent-company/superagent-sessions.md',import.meta.url),{section:'会话执行状态',labels});
function validate(trace){
 for(const step of trace){
  const p=step.proof;assert(p,'Missing native observation');
  if(step.event==='NS01'||step.event==='NS05')assert.equal(p.running??p.modelEntered,true);
  if(step.event==='NS02'){assert(Array.isArray(p.adopted)&&p.adopted.length>0);assert(Array.isArray(p.storedHistoryIds));assert(p.adopted.every(id=>p.storedHistoryIds.includes(id)))}
  if(step.event==='NS03'||step.event==='NS07'){assert.equal(p.running,false);assert(p.modelCloses>0)}
  if(p.quietRouting){
   assert.equal(step.event,'NS03');assert.equal(p.quietRouting.confirmed,true);
   assert.equal(p.quietRouting.modelRequests,2);assert.equal(p.quietRouting.releaseReceipts,1);
   assert.equal(p.quietRouting.toolResults,1);assert.equal(p.quietRouting.turnStatus,'completed');
  }
  if(step.event==='NS04')assert.equal(typeof p.failure,'string');
  if(step.event==='NS06'){
   if(p.resourceAlive!==undefined){assert.equal(p.resourceAlive,true);assert.equal(p.idleDone,false)}
   else {assert.equal(p.stillRunning,true);assert.equal(p.cancelObserved,true)}
  }
  if(['NS08','NS09','NS10'].includes(step.event)){assert.equal(p.resourceAlive,true);assert.equal(p.idleDone,false)}
  if(step.event==='NS11'){assert.equal(p.resourceAlive,false);assert.equal(p.idleDone,true);assert.equal(p.modelCalls,1)}
 }
 machine.verifyTrace(trace);
}
const cases=['normal','resume','cancel','cleanup-close','cleanup-cancel','quiet-route'];
const traces=await Promise.all(cases.map(async name=>JSON.parse(await readFile(path.join(directory,name+'.json'),'utf8')).trace));
traces.forEach(validate);machine.verifyCoverage(traces);
const premature=structuredClone(traces[3]);premature.find(x=>x.event==='NS08').state='Idle';assert.throws(()=>validate(premature));
const alive=structuredClone(traces[4]);alive.find(x=>x.event==='NS11').proof.resourceAlive=true;assert.throws(()=>validate(alive));
const missing=structuredClone(traces[3]);delete missing.find(x=>x.event==='NS08').proof.idleDone;assert.throws(()=>validate(missing));
const uncancelled=structuredClone(traces[2]);delete uncancelled.find(x=>x.event==='NS06').proof.cancelObserved;assert.throws(()=>validate(uncancelled));
const unreleased=structuredClone(traces[5]);unreleased.find(x=>x.event==='NS03').proof.quietRouting.releaseReceipts=0;assert.throws(()=>validate(unreleased));
await mkdir(path.dirname(output),{recursive:true});
await writeFile(output,JSON.stringify({passed:true,cases,edges:Object.keys(labels),prematureIdleRejected:true,liveResourceCompletionRejected:true,missingCleanupObservationRejected:true,missingCancellationRejected:true,unreleasedQuietTurnRejected:true},null,2));
console.log('PASS NS01–NS11: actual inbox, model, cleanup and cancellation observations');

