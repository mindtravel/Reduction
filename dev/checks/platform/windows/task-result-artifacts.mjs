import assert from 'node:assert/strict';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

let output = '';
for await (const chunk of process.stdin) output += chunk;
const evidence = output.split(/\r?\n/).filter(line=>line.startsWith('{')).map(line=>JSON.parse(line))
  .find(value=>Array.isArray(value.artifactTraces));
assert(evidence,'TaskResultDeliveryContract did not return its observed artifact states');
const {machine} = await readDocumentedMachine(new URL('../../../../docs/overview/task-result-delivery.md',import.meta.url),{
  section:'文件产物绑定', labels:{A01:'核验指定来源并冻结字节',A02:'拒绝同名文件替代缺失产物',
    A03:'完成交付前源文件丢失或改变',A04:'完成交付后读取冻结版本',A05:'在原来源补齐后重新核验'}
});
const coverage = machine.verifyCoverage(evidence.artifactTraces);
assert.throws(()=>machine.verifyCoverage(evidence.artifactTraces.map(trace=>trace.filter(step=>step.event!=='A04'))),/A04/);
console.log(JSON.stringify({artifactDelivery:coverage,traces:evidence.artifactTraces}));
