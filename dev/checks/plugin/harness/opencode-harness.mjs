import assert from 'node:assert/strict';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

let output = '';
for await (const chunk of process.stdin) output += chunk;
const evidence = output.split(/\r?\n/).filter(line => line.startsWith('{')).map(line => JSON.parse(line))
  .find(value => Array.isArray(value.opencodeTraces));
assert(evidence, 'OpenCode harness tests did not return observed execution states');
const {machine} = await readDocumentedMachine(new URL('../../../../docs/plugin/harness/opencode.md', import.meta.url), {
  section: '会话执行与恢复', labels: {
    OC05: '启动已授权会话', OC06: '缺执行端或目录授权', OC07: '重试同一请求或重开后查询',
    OC08: '原生进程成功退出并保存结果', OC09: '停止并确认进程退出', OC10: '原生报错或监督进程丢失',
    OC11: '拒绝并发续用原生生成的会话', OC12: '按真实目录授权挂载执行', OC13: '停止后隔离子进程全部退出'
  }
});
const coverage = machine.verifyCoverage(evidence.opencodeTraces);
assert.throws(() => machine.verifyCoverage(evidence.opencodeTraces.map(trace => trace.filter(step => step.event !== 'OC13'))), /OC13/);
console.log(JSON.stringify({opencodeExecution: coverage, traces: evidence.opencodeTraces}));
