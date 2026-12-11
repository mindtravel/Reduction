import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const labels = {
  TW01: '接单并写明主工作区',
  TW02: '接单且不写工作区',
  TW03: '写了不存在或未授权的工作区',
  TW04: '涉及的工作区重名',
  TW05: '执行者落在主工作区',
  TW06: '执行者落在草稿目录',
  TW07: '写主工作区',
  TW08: '写只读工作区被拒',
  TW09: '访问工单没写到的文件夹被拒',
  TW10: 'Super-agent 给工单补一个工作区',
  TW11: '运行中授权被撤销',
};

const contract = await readDocumentedMachine(
  new URL('../../../../../docs/plugin/harness/ticket-workspace.md', import.meta.url),
  {section: '状态', labels},
);

// Every documented edge is reachable from the initial state and no state is a dead end.
const plan = contract.machine.coverage({});
assert.deepEqual(plan.unreachableStates, []);
assert.deepEqual(plan.deadlocks, []);
const reached = new Set(plan.witnesses.map(edge => edge.id));
for (const id of Object.keys(labels)) assert.ok(reached.has(id), `${id} is not reachable`);

// A host can hand real observations ({event, state}) to the same suite.
if (process.argv[2]) {
  const traces = JSON.parse(await readFile(process.argv[2], 'utf8'));
  contract.machine.verifyCoverage(traces);
}

console.log(`PASS ${Object.keys(labels).join(' ')} documented workspace states`);
