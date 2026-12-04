import assert from 'node:assert/strict';
import {readFile,writeFile,mkdir} from 'node:fs/promises';
import path from 'node:path';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';
const [directory,output]=process.argv.slice(2);
assert(directory&&output,'Use <superagentManagementEvidence directory> <output.json>');
const labels={MA01:'读取当前事实',MA02:'预览不写库',MA03:'实际保存回执',MA04:'参数或范围拒绝',MA05:'乐观版本冲突',
 MA06:'异步返回前撤权',MA07:'通知待送达或重启',MA08:'保存后生效失败',MA09:'下一请求采用新版',MA10:'相同设置不增版本',MA11:'撤权与提交原子互斥'};
const {machine}=await readDocumentedMachine(new URL('../../../../../docs/plugin/harness/agent-company/superagent-management.md',import.meta.url),{section:'管理操作',labels});
const names=['read','settings','unchanged','conflict','preview','prompt-bind','invalid','async-save-revoked','async-read-revoked','pending','restart','post-commit-failed','settings-commit-gate','prompt-commit-gate'];
const traces=await Promise.all(names.map(async name=>JSON.parse(await readFile(path.join(directory,name+'.json'),'utf8')).trace));
function validate(trace){
 for(const step of trace){
  const p=step.proof;assert(p,'Missing management readback');
  switch(step.event){
   case 'MA01':{
    assert.equal(p.readback.settings.blocks.executor.revision,p.storedExecutorRevision);
    assert.deepEqual(p.readback.settings.sources.map(x=>x.id),['assistant']);
    assert.equal(p.readback.models.groups[0].id,'fixture');
    assert.equal(p.readback.models.groups[0].models[0].contextWindow,16384);
    const parts=p.readback.prompts.builtIn.parts;
    const shared=parts.find(part=>part.key==='runtime/shared');
    const environment=parts.find(part=>part.key==='runtime/environment');
    assert.deepEqual(shared.roles,['orchestrator','worker']);
    assert.deepEqual(shared.placeholders,[]);
    assert.deepEqual(environment.placeholders,['{variables}']);
    assert(environment.text.includes('{variables}'));
    assert(!JSON.stringify(p.readback).includes('fixture-api-secret'));
    assert(!JSON.stringify(p.readback).includes('private.invalid'));break;
   }
   case 'MA02':assert.equal(p.unchanged,true);assert(p.orchestrator.includes('Management next request marker'));break;
   case 'MA03':
    if(p.stored){assert.equal(p.origin,'panel');assert.deepEqual(p.stored,p.readback.block.value)}
    else {assert.equal(p.revision,1);assert.equal(p.boundRevision,0);assert.equal(p.requests,1)}
    break;
   case 'MA04':assert(p.cases>=6);assert.equal(p.allRefused,true);assert.equal(p.unchanged,true);break;
   case 'MA05':assert.equal(p.error,'conflict');assert.equal(p.storedTimeout,121);assert.equal(p.promptError,'conflict');assert.equal(p.storedCommunication,'First saved version');break;
   case 'MA06':
    assert.equal(p.error,'forbidden');
    if(p.dataAbsent!==undefined)assert.equal(p.dataAbsent,true);
    else {assert.equal(p.before,p.after);assert.equal(p.lockReleasedDuringIo,true)}break;
   case 'MA07':
    if(p.receipt){assert.equal(p.revision,1);assert.equal(p.noticePending,true);assert.equal(p.receipt.context_delivery,'pending')}
    else {assert.equal(p.restarting,true);assert.equal(p.restartRequests,1);assert.equal(p.storedTimeout,123)}break;
   case 'MA08':
    assert.equal(p.after,p.before+1);assert.equal(p.receipt.error.code,'operation_failed');
    assert.equal(p.receipt.error.operationMayHaveCommitted,true);assert.equal(p.receipt.block.revision,p.after);break;
   case 'MA09':assert.equal(p.boundRevision,1);assert.equal(p.requests,2);assert(p.systemPrompt.includes('Management next request marker'));break;
   case 'MA10':assert.equal(p.before,p.after);break;
   case 'MA11':
    assert.equal(p.writeObserved,true);assert.equal(p.authorizedAtWrite,true);assert.equal(p.revokedBeforeWrite,false);
    assert.equal(p.operationSucceeded,true);assert.equal(p.returned.revision,p.persisted.revision);assert.equal(p.persisted.revision,1);
    assert(['125','Gate mutation'].includes(p.persisted.value));assert.equal(p.subsequentReadRefused,true);break;
  }
 }
 machine.verifyTrace(trace);
}
traces.forEach(validate);machine.verifyCoverage(traces);
const exposed=structuredClone(traces[0]);exposed[0].proof.readback.models.apiKey='fixture-api-secret';assert.throws(()=>validate(exposed));
const stringified=structuredClone(traces[names.indexOf('read')]);
const shared=stringified[0].proof.readback.prompts.builtIn.parts.find(part=>part.key==='runtime/shared');
shared.roles=JSON.stringify(shared.roles);
assert.throws(()=>validate(stringified),assert.AssertionError);
const stale=structuredClone(traces[5]);stale.at(-1).proof.boundRevision=0;assert.throws(()=>validate(stale));
const unlocked=structuredClone(traces.at(-1));unlocked[0].proof.authorizedAtWrite=false;assert.throws(()=>validate(unlocked));
const failed=structuredClone(traces.at(-1));failed[0].proof.operationSucceeded=false;assert.throws(()=>validate(failed));
const uncommitted=structuredClone(traces.at(-1));uncommitted[0].proof.persisted.revision=0;assert.throws(()=>validate(uncommitted));
const lost=structuredClone(traces[names.indexOf('post-commit-failed')]);lost[0].proof.receipt.error.operationMayHaveCommitted=false;assert.throws(()=>validate(lost));
const missing=structuredClone(traces[7]);delete missing[0].proof.lockReleasedDuringIo;assert.throws(()=>validate(missing));
await mkdir(path.dirname(output),{recursive:true});
await writeFile(output,JSON.stringify({passed:true,edges:Object.keys(labels),cases:names,credentialLeakRejected:true,stringifiedPromptRolesRejected:true,stalePromptAdoptionRejected:true,
 unlockedCommitRejected:true,failedLockedOperationRejected:true,missingDatabaseCommitRejected:true,hiddenCommitRejected:true,missingAuthorizationObservationRejected:true},null,2));
console.log('PASS MA01–MA11: actual SQLite, native request binding, panel settings and authorization gates');
