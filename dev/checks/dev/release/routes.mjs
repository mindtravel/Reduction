import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const documented = await readDocumentedMachine(new URL('../../../../docs/dev/release-boundary.md', import.meta.url), {
  section: '路由事务状态机',
  labels: {
    RTE01: '核对封存清单与原批准',
    RTE02: '拒绝产物或批准漂移',
    RTE03: '已有精确路由',
    RTE04: '缺路由并验证精确增量',
    RTE05: '预检或活动配置变化',
    RTE06: '缺少本次批准的路由程序',
    RTE07: '原子替换并确认重载',
    RTE08: '重载失败并恢复原配置',
    RTE09: '失败时保留并发编辑',
    RTE10: '同事务丢失答复后只读重试',
    RTE11: '同一输入重新验证',
    RTE12: '旧封存不执行旧路由工具',
    RTE13: '拒绝无效或越界配置',
  },
});
assert(process.argv[2], 'Pass the Python tests actual observation file');
const observations = JSON.parse(await readFile(process.argv[2], 'utf8'));
const traces = observations.map(row => row.transitions);
const coverage = documented.machine.verifyCoverage(traces);
const damaged = structuredClone(traces[0]);
damaged[damaged.length - 1].state = 'Rejected';
assert.throws(() => documented.machine.verifyTrace(damaged));
assert.throws(() => documented.machine.verifyCoverage(traces.filter(trace => !trace.some(row => row.event === 'RTE09'))));
console.log(JSON.stringify({status: 'passed', coverage, rejectedWrongState: true, rejectedMissingEvidence: true}));
