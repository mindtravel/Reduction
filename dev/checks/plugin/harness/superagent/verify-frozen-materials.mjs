import assert from 'node:assert/strict';
import {readFile,writeFile,mkdir} from 'node:fs/promises';
import path from 'node:path';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';
const [directory,output]=process.argv.slice(2);
assert(directory&&output,'Use <superagentDesktopHostEvidence directory> <output.json>');
const labels={FM01:'验证当前原件',FM02:'核验已冻结缓存',FM03:'无关原件未冻结',FM04:'worker 缺少材料',FM05:'身份或内容不符',FM06:'纯文字交办时核验来源并保存空快照',FM07:'聊天清空后核验交办快照并恢复任务'};
const {machine}=await readDocumentedMachine(new URL('../../../../../docs/plugin/harness/agent-company/superagent-desktop-host.md',import.meta.url),{section:'已冻结的聊天材料',labels});
const mutations=['library','workspace','binding','trigger','message','time','digest','attachment-id','attachment-name','attachment-type','attachment-sha','attachment-message','attachment-time','attachment-path','attachment-size','attachment-count','object-hash','object-missing'];
const cases=['frozen-captured','frozen-cleared','frozen-empty-handoff','unfrozen-main','unfrozen-worker','frozen-present-mismatch',...mutations.map(x=>'frozen-tampered-'+x)];
const documents=await Promise.all(cases.map(async name=>JSON.parse(await readFile(path.join(directory,name+'.json'),'utf8'))));
function validate(document){
 const p=document.evidence;assert(p,'Missing independent material observation');
 for(const step of document.trace){
  if(step.event==='FM01')assert.equal(p.snapshotSaved,true);
  if(step.event==='FM02'){assert.equal(p.sourceMissing,true);assert(p.output.includes('Previously frozen attachment'))}
  if(step.event==='FM03'){assert.equal(p.sourceMissing,true);assert.equal(p.snapshotMissing,true);assert.equal(p.mainReadAvailable,true)}
  if(step.event==='FM04'){assert.equal(p.sourceMissing,true);assert.equal(p.snapshotMissing,true);assert.equal(p.workerRefused,true)}
  if(step.event==='FM06'){assert.equal(p.handoffSnapshotSaved,true);assert.equal(p.chatAttachmentsEmpty,true)}
  if(step.event==='FM07'){assert.equal(p.sourceMissing,true);assert.equal(p.workerRestored,true);assert.equal(p.chatAttachmentsEmpty,true)}
  if(step.event==='FM05'){
   if(p.case){assert(mutations.includes(p.case));assert.equal(p.refused,true)}
   else for(const key of ['liveAuthorizationChecked','changedWordsAccepted','recreatedSourceRefused'])assert.equal(p[key],true);
  }
 }
 machine.verifyTrace(document.trace);
}
documents.forEach(validate);machine.verifyCoverage(documents.map(x=>x.trace));
assert.deepEqual(new Set(documents.map(x=>x.evidence.case).filter(Boolean)),new Set(mutations));
const invented=structuredClone(documents[3]);invented.trace[0].state='Ready';assert.throws(()=>validate(invented));
const missing=structuredClone(documents[1]);delete missing.evidence.output;assert.throws(()=>validate(missing));
await mkdir(path.dirname(output),{recursive:true});
await writeFile(output,JSON.stringify({passed:true,cases,edges:Object.keys(labels),tamperedFields:mutations,missingRequiredMaterialAcceptedRejected:true,missingReadbackRejected:true},null,2));
console.log('PASS FM01–FM07: real cleared-chat recovery, empty handoff evidence, identity/object tampering and live-source checks');

