import assert from 'node:assert/strict';
import {readFile,writeFile} from 'node:fs/promises';
import path from 'node:path';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';
const [directory,output]=process.argv.slice(2);
assert(directory&&output,'Use <RuntimeServices evidence directory> <output.json>');
const labels={PB01:'预览',PB02:'构造请求',PB03:'保存新版',PB04:'下一请求',PB05:'重开回读',PB06:'拒绝越权版本'};
const {machine}=await readDocumentedMachine(
 new URL('../../../../../docs/plugin/harness/agent-company/superagent-prompts.md',import.meta.url),
 {section:'模型请求使用的版本',labels});
function validate(trace){
 for(const item of trace){
  assert(Array.isArray(item.bound),'Missing persisted revision observation');
  assert.equal(typeof item.requests,'number');
  if(item.event==='PB01'){assert.deepEqual(item.bound,[]);assert.equal(item.requests,0)}
  if(item.event==='PB02'){assert.equal(item.bound.at(-1),item.revision);assert(item.requests>0)}
  if(item.event==='PB03'||item.event==='PB06')assert(item.bound.at(-1)<item.revision);
  if(item.event==='PB04'){assert.deepEqual(item.bound,[0,1]);assert.equal(item.requests,2)}
  if(item.event==='PB05'){assert.deepEqual(item.bound,[0,1]);assert.equal(item.requests,0)}
 }
 machine.verifyTrace(trace);
}
const traces=await Promise.all(['binding','reopened','worker'].map(async name=>
 JSON.parse(await readFile(path.join(directory,name+'.json'),'utf8')).trace));
traces.forEach(validate);machine.verifyCoverage(traces);
const changed=structuredClone(traces[0]);changed.find(x=>x.event==='PB03').bound=[1];assert.throws(()=>validate(changed));
const missing=structuredClone(traces[0]);delete missing[0].bound;assert.throws(()=>validate(missing));
await writeFile(output,JSON.stringify({passed:true,edges:Object.keys(labels),prematureBindingRejected:true,missingObservationRejected:true},null,2));
console.log('PASS PB01–PB06: actual request/persistence observations; premature binding and missing evidence rejected');
