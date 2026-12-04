import assert from 'node:assert/strict';
import {readFile,writeFile,mkdir} from 'node:fs/promises';
import path from 'node:path';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';
const [directory,output]=process.argv.slice(2);
assert(directory&&output,'Use <model selection evidence> <output.json>');
const labels={MR01:'当前请求',MR02:'下一请求切换',MR03:'拒绝新配置',MR04:'关闭',MR05:'旧模型清理失败',MR06:'完成清理',MR07:'新实例清理仍失败'};
const {machine}=await readDocumentedMachine(new URL('../../../../docs/plugin/model/model-selection.md',import.meta.url),
 {section:'角色模型请求',labels});
function validate(trace){
 for(const step of trace){
  assert.equal(typeof step.allClosed,'boolean');
  if(step.state==='Closed')assert.equal(step.allClosed,true);else assert.equal(step.allClosed,false);
  if(step.event==='MR01'){assert.equal(step.model,'first');assert.equal(step.requests,1)}
  if(step.event==='MR02'){assert.equal(step.model,'second');assert.equal(step.requests,2);assert.equal(step.previousClosed,true)}
  if(step.event==='MR03')assert.equal(step.requests,0);
  if(step.event==='MR05')assert.equal(typeof step.replacementClosed,'boolean');
  if(step.event==='MR07')assert.equal(step.replacementClosed,false);
  if(step.event==='MR06'&&step.replacementClosed!==undefined)assert.equal(step.replacementClosed,true);
 }
 machine.verifyTrace(trace);
}
const traces=await Promise.all(['requests','refused','cleanup','double-cleanup'].map(async name=>
 JSON.parse(await readFile(path.join(directory,'model-'+name+'.json'),'utf8')).trace));
traces.forEach(validate);machine.verifyCoverage(traces);
assert.equal(traces[2].find(x=>x.event==='MR05').replacementClosed,true);
assert.equal(traces[3].find(x=>x.event==='MR05').replacementClosed,false);
const changed=structuredClone(traces[0]);changed[1].model='first';assert.throws(()=>validate(changed));
const missing=structuredClone(traces[2]);delete missing[0].replacementClosed;assert.throws(()=>validate(missing));
const leaked=structuredClone(traces[3]);leaked.find(x=>x.event==='MR07').replacementClosed=true;assert.throws(()=>validate(leaked));
await mkdir(path.dirname(output),{recursive:true});
await writeFile(output,JSON.stringify({passed:true,edges:Object.keys(labels),oldModelFallbackRejected:true,missingCleanupRejected:true,unpublishedModelCompletionRejected:true},null,2));
console.log('PASS MR01–MR07: actual model requests and retained model cleanup observations');
