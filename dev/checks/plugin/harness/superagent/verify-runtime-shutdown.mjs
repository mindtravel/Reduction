import assert from 'node:assert/strict';
import {readFile,writeFile,mkdir} from 'node:fs/promises';
import path from 'node:path';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';
const [directory,output]=process.argv.slice(2);
assert(directory&&output,'Use <workspaceRuntimeEvidence directory> <output.json>');
const labels={RT01:'启动就绪',RT02:'配置未就绪',RT03:'初始化失败',RT04:'停止',RT05:'停止',RT06:'资源退出',RT07:'退出未确认'};
const {machine}=await readDocumentedMachine(new URL('../../../../../docs/plugin/harness/agent-company/superagent-runtime.md',import.meta.url),{section:'工作区关闭屏障',labels});
const cases=['completed','paused','initialization-failed','shutdown-failed','disposer-retry'];
const traces=await Promise.all(cases.map(async name=>JSON.parse(await readFile(path.join(directory,name+'.json'),'utf8')).trace));
function validate(trace){
 for(const step of trace){
  const p=step.proof;assert(p,'Missing Runtime resource observation');
  assert.equal(typeof p.lockAvailable,'boolean');
  if(step.state==='Closed')assert.equal(p.lockAvailable,true);else assert.equal(p.lockAvailable,false);
  if(step.event==='RT07')assert.equal(p.stopFailed,true);
  if(step.resourceAlive!==undefined){
   assert.equal(step.resourceAlive,step.state!=='Closed');
   if(step.event==='RT07')assert.equal(step.databaseReadable,true);
  }
 }
 machine.verifyTrace(trace);
}
traces.forEach(validate);machine.verifyCoverage(traces);
const lock=JSON.parse(await readFile(path.join(directory,'unconfirmed-child-lock.json'),'utf8'));
function validateLock(p){
 assert.equal(p.ownerAlive,true);assert.equal(p.externalAcquireRefused,true);
 assert.equal(p.acquiredAfterOwnerExit,true);assert.equal(p.ownerExitCode,0);
}
validateLock(lock);
const lostLock={...lock,externalAcquireRefused:false};assert.throws(()=>validateLock(lostLock));
assert(traces.at(-1).some(x=>x.databaseReadable===true),'Missing failed-disposer database readback');
const released=structuredClone(traces.at(-1));released.find(x=>x.event==='RT07').proof.lockAvailable=true;assert.throws(()=>validate(released));
const dropped=structuredClone(traces.at(-1));delete dropped.find(x=>x.event==='RT07').databaseReadable;assert.throws(()=>validate(dropped));
await mkdir(path.dirname(output),{recursive:true});
await writeFile(output,JSON.stringify({passed:true,cases,edges:Object.keys(labels),prematureLeaseReleaseRejected:true,missingDatabaseReadbackRejected:true,crossProcessLockLossRejected:true},null,2));
console.log('PASS RT01–RT07: real resource retry, database retention and OS lease readback');

