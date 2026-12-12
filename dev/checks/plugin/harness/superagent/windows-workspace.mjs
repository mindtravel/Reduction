import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const labels = {
  WW01: '首次授权',
  WW02: '开始命令',
  WW03: '只读命令开始',
  WW04: '命令结束',
  WW05: '取消并确认进程树退出',
  WW06: '再次命令复用权限',
  WW07: '改为只读',
  WW08: '改回可写',
  WW09: '取消文件夹授权',
  WW10: '取消只读文件夹授权',
  WW11: '文件夹已不存在',
  WW12: '命令前发现文件夹已不存在',
  WW13: '授权中途失败',
  WW14: '授权中途失败',
  WW15: '重新授权',
  WW16: '文件夹恢复后重新授权',
  WW17: '修复后重新授权',
};

const contract = await readDocumentedMachine(
  new URL('../../../../../docs/plugin/harness/windows-workspace-sandbox.md', import.meta.url),
  {section: '状态', labels},
);

// Every documented edge is reachable from the initial state and no state is a dead end.
const plan = contract.machine.coverage({});
assert.deepEqual(plan.unreachableStates, []);
assert.deepEqual(plan.deadlocks, []);
const reached = new Set(plan.witnesses.map(edge => edge.id));
for (const id of Object.keys(labels)) assert.ok(reached.has(id), `${id} is not reachable`);

// The Windows native contract can hand real observations ({event, state}) to the same suite.
if (process.argv[2]) {
  const traces = JSON.parse(await readFile(process.argv[2], 'utf8'));
  contract.machine.verifyCoverage(traces);
}

console.log(`PASS ${Object.keys(labels).join(' ')} documented Windows workspace states`);
