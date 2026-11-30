import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const report = JSON.parse(await readFile(process.argv[2], 'utf8'));
assert.equal(report.schema, 1);
const traces = report.scenarios.map(({initial, trace}) => {
  assert.equal(initial, 'Declared');
  return trace.map(({event, state}) => ({event, state}));
});
const {machine} = await readDocumentedMachine(new URL('../../../../docs/plugin/harness/harness-loop-contract.md', import.meta.url), {
  section: 'Assistant 工作区只读盘点',
  labels: {
    WR01: '本机读取当前授权账本', WR02: '配对手机读取当前授权账本', WR03: '按总数继续分页',
    WR04: '拒绝未授权工作区', WR05: '拒绝旧绑定或撤销授权', WR06: '拒绝非只读参数'
  }
});
const coverage = machine.verifyCoverage(traces);
assert.throws(() => machine.verifyTrace([{event: 'WR04', state: 'Page'}]), /WR04/);
assert.throws(() => machine.verifyCoverage(traces.filter(trace => !trace.some(row => row.event === 'WR02'))), /WR02/);
console.log(JSON.stringify({contract: 'assistant-workspace-read', scenarios: traces.length, coverage, negativeControls: 2}));
