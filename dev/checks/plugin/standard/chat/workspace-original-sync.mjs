import assert from 'node:assert/strict';
import {readFile,writeFile,readdir} from 'node:fs/promises';
import path from 'node:path';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';
const [directory,output]=process.argv.slice(2);
assert(directory&&output,'Use <JVM receipt evidence directory> <output.json>');
const labels={SX01:'同库同步',SX02:'采用新库',SX03:'同步失败',SX04:'原消息不符'};
const {machine}=await readDocumentedMachine(
  new URL('../../../../../docs/plugin/standard/chat/attachments.md',import.meta.url),{section:'手机原消息同步',labels});
function validate(trace){
  for(const step of trace){
    assert(Object.hasOwn(step,'returned'),'Missing host return observation');
    if(step.state==='Ready'){
      assert.equal(step.returned.libraryId,step.afterLibrary);assert.equal(step.sameMessage,true);assert.equal(step.syncCalls,1);
      assert(step.returned.messageId);
      if(step.event==='SX01')assert.equal(step.beforeLibrary,step.afterLibrary);
      if(step.event==='SX02')assert.notEqual(step.beforeLibrary,step.afterLibrary);
    }else assert.equal(step.returned,null);
  }
  machine.verifyTrace(trace);
}
const traces=await Promise.all((await readdir(directory)).filter(n=>/^sync-.*\.json$/.test(n))
  .map(async name=>JSON.parse(await readFile(path.join(directory,name),'utf8')).trace));
traces.forEach(validate);machine.verifyCoverage(traces);
const bad=structuredClone(traces.find(t=>t[0].event==='SX02'));bad[0].returned.libraryId=bad[0].beforeLibrary;
assert.throws(()=>validate(bad));
const missing=structuredClone(traces[0]);delete missing[0].returned;assert.throws(()=>validate(missing));
await writeFile(output,JSON.stringify({passed:true,edges:Object.keys(labels),wrongLibraryRejected:true,missingObservationRejected:true},null,2));
console.log('PASS: SX01–SX04; wrong-library and missing-observation negatives rejected');
