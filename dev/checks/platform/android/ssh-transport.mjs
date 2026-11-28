import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

assert(process.argv.length === 4 && process.argv[2] === '--trace',
  'Usage: node dev/checks/platform/android/ssh-transport.mjs --trace <observed.json>');
const report = JSON.parse(await readFile(process.argv[3], 'utf8'));
assert.equal(report.schema, 1);
assert.equal(report.producer, 'SshPcClientTest');
assert(Array.isArray(report.scenarios) && report.scenarios.length > 0);
const labels = {
  ST01: '开始新连接',
  ST02: '核验连接后打开命令',
  ST03: '复用当前连接',
  ST04: '取得零退出码和完整输出',
  ST05: '取得非零退出码',
  ST06: '未取得可确认的退出状态',
  ST07: '等待期间取消',
  ST08: '握手期间取消',
  ST09: '读取期间取消',
  ST10: '执行期间连接被关闭或替换',
  ST11: '连接或核验失败',
  ST12: '请求开始前已取消',
  ST13: '连接结果迟到且代次已失效',
};
const {machine} = await readDocumentedMachine(new URL('../../../../docs/platform/android/ssh-transport.md', import.meta.url), {
  section: '请求状态机', labels
});
const traces = report.scenarios.map(scenario => {
  assert(typeof scenario.id === 'string' && scenario.records.length > 0);
  return scenario.records.map(record => {
    assert(record.evidence && Object.keys(record.evidence).length > 0, scenario.id + ' needs observed evidence');
    return {event: record.event, state: record.state};
  });
});
const coverage = machine.verifyCoverage(traces);
assert.throws(() => machine.verifyCoverage(traces.filter(trace => !trace.some(row => row.event === 'ST09'))), /ST09/,
  'Removing the running-cancellation observation must fail coverage');
console.log(JSON.stringify({contract: 'android-ssh-transport', scenarios: traces.length, coverage}));

