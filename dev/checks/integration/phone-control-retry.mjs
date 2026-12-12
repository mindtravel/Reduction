import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../support/model/documented-machine.mjs';

assert.equal(process.argv[2], '--trace', 'Usage: phone-control-retry.mjs --trace <observed.json>');
const report = JSON.parse(await readFile(process.argv[3], 'utf8'));
const labels = {
  PR01:'真实端点接受启动', PR02:'副作用提交后丢失启动回执',
  PR03:'同进程按原业务身份重试', PR04:'桌面进程退出后重新打开原数据',
  PR05:'新进程收到原业务身份', PR06:'现存执行返回原结果',
  PR07:'磁盘登记阻止重新执行', PR08:'重试耗尽后停止外层重执行',
};
const {machine} = await readDocumentedMachine(new URL('../../../docs/platform/android/phone-control-retry.md', import.meta.url),
  {section:'回执恢复状态机', labels});
const modes = ['lost-ack', 'restart-completed', 'restart-unknown', 'exhaust-start'];

function traces(value) {
  assert.equal(value.schema, 1);
  assert.equal(value.producer, 'PhoneControlRetryIntegrationTest');
  assert.deepEqual(value.scenarios.map(row => row.mode).sort(), [...modes].sort());
  return value.scenarios.map(row => {
    assert.equal(row.effects, 1, 'The operation must commit exactly one durable row');
    assert.equal(row.claims, 1);
    assert(row.starts.length >= 2);
    const ids = new Set(row.starts.map(start => start.id));
    assert.equal(ids.size, 1, 'A retry changed its business ID');
    assert.deepEqual(row.claimIds, [...ids]);
    assert.equal(new Set(row.starts.map(start => start.nonce)).size, row.starts.length, 'A sealed envelope was reused');
    assert(row.starts.every(start => start.nonce && /^[a-f0-9]{64}$/.test(start.digest)));
    assert.equal(new Set(row.starts.map(start => start.digest)).size, 1);
    assert.equal(row.events.filter(event => event.event === 'effect-committed').length, 1);
    assert(row.events.some(event => event.event === 'reply-lost'));
    const replies = row.events.filter(event => event.event === 'start-response');
    assert.equal(replies[0]?.accepted, true);
    const trace = [{event:'PR01', state:'Accepted'}, {event:'PR02', state:'Unknown'}];
    const restarted = row.mode.startsWith('restart-');
    if (restarted) {
      assert.equal(row.terminations.length, 1, 'Missing actual process exit');
      assert.equal(row.terminations[0].pid, row.starts[0].pid);
      assert.equal(row.terminations[0].exitCode, row.mode === 'restart-unknown' ? 73 : 74);
      assert.equal(new Set(row.starts.map(start => start.pid)).size, 2);
      assert.equal(replies.at(-1).accepted, false);
      assert(replies.at(-1).error.length > 0 && row.failureType);
      assert.equal(row.receipts, row.mode === 'restart-unknown' ? 0 : 1);
      trace.push({event:'PR04', state:'Restarted'}, {event:'PR05', state:'Retried'}, {event:'PR07', state:'Refused'});
    } else {
      assert.equal(row.terminations.length, 0);
      assert.equal(new Set(row.starts.map(start => start.pid)).size, 1);
      trace.push({event:'PR03', state:'Retried'});
      if (row.mode === 'lost-ack') {
        assert.equal(row.failureType, null);
        assert.equal(row.completed, 'fixture-result');
        trace.push({event:'PR06', state:'Returned'});
      } else {
        assert(row.failureType?.endsWith('.PhoneModelExecutionUncertain'));
        assert(row.failureCauseType?.endsWith('.NetworkException'));
        assert.equal(row.outerRetries, 0, 'Unknown completion caused an outer retry');
        assert.equal(row.unknownRequestId, [...ids][0], 'Unknown completion lost its original identity');
        assert.equal(row.completed, '');
        trace.push({event:'PR08', state:'Retained'});
      }
    }
    return trace;
  });
}

const observed = traces(report);
const coverage = machine.verifyCoverage(observed);
const duplicate = structuredClone(report);
duplicate.scenarios[0].effects = 2;
assert.throws(() => traces(duplicate), /exactly one durable row/);
const changedIdentity = structuredClone(report);
changedIdentity.scenarios[0].starts[1].id = '00000000-0000-4000-8000-000000000000';
assert.throws(() => traces(changedIdentity), /business ID/);
const reusedEnvelope = structuredClone(report);
reusedEnvelope.scenarios[0].starts[1].nonce = reusedEnvelope.scenarios[0].starts[0].nonce;
assert.throws(() => traces(reusedEnvelope), /envelope/);
const missingExit = structuredClone(report);
missingExit.scenarios.find(row => row.mode === 'restart-unknown').terminations = [];
assert.throws(() => traces(missingExit), /process exit/);
assert.throws(() => machine.verifyCoverage(observed.filter(trace => !trace.some(row => row.event === 'PR08'))), /PR08/);
console.log(JSON.stringify({contract:'phone-control-retry', scenarios:observed.length, coverage,
  negativeControls:['duplicate-effect','changed-business-id','reused-envelope','missing-process-exit','missing-outer-retry-evidence']}));
