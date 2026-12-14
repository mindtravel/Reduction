import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const {machine}=await readDocumentedMachine(new URL('../../../../../docs/plugin/harness/request-correction.md',import.meta.url),
  {section:'撤回与派工',labels:{RC01:'收到请求',RC02:'同对话明确撤回上一条',RC03:'拒绝过期决定',
    RC04:'建单等待执行',RC05:'启动前收到撤回',RC06:'无关追问或其他对话',RC07:'未撤回时正常启动'}});
const xml=await readFile(process.argv[2],'utf8');
assert.match(xml,/<testsuite name="com\.mindtravel\.reduction\.checks\.superagentruntime\.RequestCorrectionTest"/);
assert.doesNotMatch(xml,/<(?:failure|error|skipped)\b/);
const traces=[...xml.matchAll(/<testcase name="(RC\d+_\w+)"/g)].map(([,name])=>{
  const fields=name.split('_');
  const trace=[];
  while(fields.length)trace.push({event:fields.shift(),state:fields.shift()});
  return trace;
});
console.log(machine.verifyCoverage(traces));

if (process.argv[3]) {
  const queued=JSON.parse(await readFile(process.argv[3],'utf8'));
  const correction=await readDocumentedMachine(new URL('../../../../../docs/plugin/harness/request-correction.md',import.meta.url),
    {section:'连续说两句话',labels:{CQ01:'首轮未返回时收到改口',CQ02:'处理迟到的派单决定'}});
  assert.equal(queued.early,true,'CQ01');
  assert.equal(queued.copies,1,'CQ01');
  assert.equal(queued.tickets,0,'CQ02');
  correction.machine.verifyCoverage([[{event:'CQ01',state:'Marked'},{event:'CQ02',state:'Clear'}]]);
}
