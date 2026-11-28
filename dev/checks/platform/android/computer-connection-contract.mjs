import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

assert(process.argv.length === 4 && process.argv[2] === '--trace',
  'Usage: node dev/checks/platform/android/computer-connection-contract.mjs --trace <observed.json>');
const report = JSON.parse(await readFile(process.argv[3], 'utf8'));
assert.equal(report.schema, 1);
assert.equal(report.producer, 'PcControllerReadinessTest');
const controller = 'platform/android/src/pc/ui/PcController.kt';
const sources = [
  controller,
  'plugin/harness/agent-company/src/legacy/PcPublisher.kt',
  'runtime/api/src/pc/PcGateway.kt',
  'runtime/api/src/pc/PcCommandResult.kt',
  'platform/android/test/feature/pc/ui/PcControllerReadinessTest.kt',
  'docs/platform/android/computer-connection.md',
];
assert.equal(report.sourceHash, report.sourceHashes?.[controller]);
for (const file of sources) {
  const current = createHash('sha256').update(await readFile(new URL('../../../../' + file, import.meta.url))).digest('hex');
  assert.equal(report.sourceHashes[file], current, 'Observed source differs from current source: ' + file);
}
const states = new Map([
  ['disconnected', 'Disconnected'], ['checking', 'Checking'], ['connected', 'Ready'],
  ['pairing-required', 'Required'], ['authorization-required', 'Required'],
  ['unavailable', 'Unavailable'], ['stopped', 'Stopped'],
]);
function observedTraces(value) {
  assert(Array.isArray(value.scenarios) && value.scenarios.length > 0);
  const ids = new Set();
  return value.scenarios.map(scenario => {
    assert(typeof scenario.id === 'string' && scenario.id && !ids.has(scenario.id), 'Scenario IDs must be unique');
    ids.add(scenario.id);
    assert.equal(scenario.initial?.state, 'disconnected', scenario.id + ' must start from observed Disconnected');
    assert(Array.isArray(scenario.records) && scenario.records.length > 0);
    let previousGeneration = scenario.initial.generation;
    return scenario.records.map(record => {
      const status = record.status;
      const state = states.get(status?.state);
      assert(state, scenario.id + ' has an unknown observed state');
      assert.equal(record.isConnected, state === 'Ready', 'isConnected disagrees with observed statusJson');
      assert(Number.isInteger(status.generation) && status.generation >= previousGeneration, 'Generation went backwards');
      assert(Array.isArray(record.nativeEvents) && record.nativeEvents.every(event => states.has(event)));
      assert(Number.isInteger(record.probeCalls) && record.probeCalls >= 0);
      assert(Array.isArray(record.cancelledSignals) && record.cancelledSignals.every(v => typeof v === 'boolean'));
      if (state === 'Ready') {
        assert(status.checkedAt > 0 && status.validForMs > 0, 'Ready needs a fresh successful receipt');
      } else {
        assert.equal(status.validForMs, 0, 'Non-ready state retains a valid readiness lease');
      }
      if (record.event === 'PC07' || record.event === 'PC17') {
        assert(status.generation > previousGeneration, 'Identity change did not advance generation');
      }
      if (['PC10', 'PC18', 'PC19'].includes(record.event)) {
        assert.equal(record.details?.oldProbeFinished, true, 'Late probe must actually finish');
        assert(record.details.oldGeneration < status.generation, 'Late result must belong to an older generation');
        assert(record.cancelledSignals.some(Boolean), 'Old check was not cancelled');
        assert.deepEqual(record.nativeEvents, [], 'Old result emitted a new UI state');
      } else if (record.event !== 'PC17') {
        assert(record.nativeEvents.includes(status.state), 'Transition lacks its actual EventSink state');
      }
      previousGeneration = status.generation;
      return {event: record.event, state};
    });
  });
}
const labels = {
  PC01:'用户连接或前台检查', PC02:'当前代次认证握手成功', PC03:'配对或授权缺失',
  PC04:'超时或传输协议失败', PC05:'有效期届满或重新检查', PC06:'当前通路请求失败',
  PC07:'目标或授权身份变化', PC08:'配对授权后重新检查', PC09:'有界退避后重试',
  PC10:'丢弃旧代次回执', PC11:'用户停止', PC12:'检查期间停止', PC13:'等待期间停止',
  PC14:'故障期间停止', PC15:'未连接时停止', PC16:'用户重新连接',
  PC17:'检查期间更换目标或授权身份', PC18:'可用期间丢弃旧代次回执', PC19:'停止后丢弃迟到回执',
};
const {machine} = await readDocumentedMachine(new URL('../../../../docs/platform/android/computer-connection.md', import.meta.url), {
  section: '连接就绪状态机', labels
});
const traces = observedTraces(report);
const coverage = machine.verifyCoverage(traces);
const wrongObservation = structuredClone(report);
wrongObservation.scenarios.flatMap(s => s.records).find(r => r.event === 'PC02').status.state = 'unavailable';
assert.throws(() => observedTraces(wrongObservation), /isConnected/, 'A tampered readiness observation must fail');
assert.throws(() => machine.verifyCoverage(traces.map(trace => trace.filter(row => row.event !== 'PC18'))),
  /PC18/, 'Missing stale-ready evidence must fail coverage');
console.log(JSON.stringify({contract:'computer-connection', sourceHash:report.sourceHash,
  scenarios:traces.length, coverage, negativeControls:['tampered-readiness-observation','missing-PC18']}));

