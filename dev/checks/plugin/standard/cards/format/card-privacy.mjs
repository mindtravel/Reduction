import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../../../support/model/documented-machine.mjs';

assert.equal(process.argv[2], '--trace');
const report = JSON.parse(await readFile(process.argv[3], 'utf8'));
assert.equal(report.schema, 1);
assert.equal(report.contract, 'card-privacy');
assert(report.scenarios.length > 0);
const traces = report.scenarios.map(({records}) => {
  for (const record of records) assert(record.evidence && Object.keys(record.evidence).length);
  return records.map(({event,state}) => ({event,state}));
});
const {machine} = await readDocumentedMachine(new URL('../../../../../../plugin/standard/cards/format/privacy.md', import.meta.url), {
  section: '公开投影状态', labels: {
    PR01:'普通内容通过结构检查', PR02:'隐私容器边界已确认', PR03:'损坏或歧义标记被拒绝',
    PR04:'无标注正文逐字保留', PR05:'移除完整隐私子树', PR06:'禁止规则拒绝私密内容',
    PR07:'重复投影保持相同结果',
  },
});
const coverage = machine.verifyCoverage(traces);
assert.throws(() => machine.verifyCoverage(traces.filter(trace => !trace.some(step => step.event === 'PR03'))), /PR03/);
const incorrect = structuredClone(traces.find(trace => trace.some(step => step.event === 'PR05')));
incorrect.find(step => step.event === 'PR05').state = 'Rejected';
assert.throws(() => machine.verifyTrace(incorrect), /PR05/);
console.log(JSON.stringify({contract:report.contract, scenarios:traces.length, coverage}));
