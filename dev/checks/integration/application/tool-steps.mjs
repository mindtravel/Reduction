import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const contract = await readDocumentedMachine(new URL('../../../../docs/plugin/harness/superagent-beta.md', import.meta.url), {
  section: '状态与边',
  labels: {
    TS01: '工具开始，显示一行并念这一句',
    TS02: '同一串里的下一个工具，只显示',
    TS03: '工具结束，这一行标成完成或失败',
    TS04: '这一轮结束',
    TS05: '提交答复，不显示也不念',
    TS06: '没开朗读，工具开始只显示',
    TS07: '这一轮被取消或出错',
  },
});

const traces = JSON.parse(await readFile(process.argv[2], 'utf8'));
assert.ok(Array.isArray(traces) && traces.length > 0, 'No observed traces');
contract.machine.verifyCoverage(traces);

const wrongState = structuredClone(traces);
wrongState[0][0].state = wrongState[0][0].state === 'Run' ? 'Quiet' : 'Run';
assert.throws(() => contract.machine.verifyTrace(wrongState[0]), /TS01/);
assert.throws(() => contract.machine.verifyCoverage(traces.filter(trace => !trace.some(step => step.event === 'TS06'))), /TS06/);
assert.throws(() => contract.machine.verifyCoverage(traces.filter(trace => !trace.some(step => step.event === 'TS07'))), /TS07/);

console.log('PASS TS01-TS07 shown and spoken steps, quiet turns and interruption');
