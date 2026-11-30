import assert from 'node:assert/strict';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

let input = '';
for await (const chunk of process.stdin) input += chunk;
const {traces} = JSON.parse(input);
const {machine} = await readDocumentedMachine(new URL('../../../../docs/plugin/harness/opencode.md', import.meta.url), {
  section:'内部工作目录', labels:{
    OC14:'首次任务创建内部目录', OC15:'后续任务复用内部目录', OC16:'拒绝替换链接或越界目录',
    OC17:'重开后查询内部运行', OC18:'外部目录仍按授权选择',
  },
});
const coverage = machine.verifyCoverage(traces);
assert.throws(() => machine.verifyCoverage(traces.map(trace => trace.filter(step => step.event !== 'OC16'))), /OC16/);
console.log(JSON.stringify({managedWorkspace:coverage}));
