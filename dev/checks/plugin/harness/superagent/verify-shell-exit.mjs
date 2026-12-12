import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {join} from 'node:path';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const [directory] = process.argv.slice(2);
assert(directory, 'Pass the SuperAgent Shell exit evidence directory');
const labels = {
  SB01: '沙箱执行脚本',
  SB02: '执行完成并清理',
  SB03: '发出停止请求',
  SB05: '监督器确认未创建工作进程',
  SB06: '启动阶段缺少凭据',
  SB07: '启动后缺少退出凭据',
  SB04: '收到进程树退出凭据',
};
const {machine} = await readDocumentedMachine(
  new URL('../../../../../docs/plugin/harness/agent-company/superagent-tools.md', import.meta.url),
  {section: 'Shell 进程退出', labels},
);
const reports = await Promise.all(['natural', 'timeout', 'cancel'].map(async name =>
  JSON.parse(await readFile(join(directory, name + '.json'), 'utf8')),
));
function verify({trace, evidence}) {
  const {exit} = evidence;
  assert.equal(evidence.started, 'ready', 'SB01 did not read the marker from the execution root');
  assert.equal(evidence.ready.pid, exit.pid, 'SB01 startup and exit referred to different launchers');
  assert.equal(exit.processTreeExited, true, 'SB02/SB04 lacked a process-tree receipt');
  assert.equal(exit.processStopped, true, 'SB02/SB04 launcher was still running');
  assert.equal(exit.outputReaderStopped, true, 'SB02/SB04 output was still open');
  assert(Number.isSafeInteger(exit.supervisorLinuxPid) && exit.supervisorLinuxPid > 0);
  assert(exit.observedLinuxPids.length >= 2 && exit.observedLinuxPids.every(pid => Number.isSafeInteger(pid) && pid > 0));
  assert.deepEqual(exit.remainingLinuxPids, [], 'SB02/SB04 retained Linux processes');
  for (const {event} of trace) {
    if (event === 'SB02') {
      assert.equal(evidence.output.exit, exit.exitCode);
      if (exit.timedOut) {
        assert.equal(exit.exitCode, 124);
        assert.equal(evidence.output.error, 'timeout');
        assert.equal(evidence.output.output, 'before-timeout');
        assert.equal(evidence.lateFileExists, false);
      } else {
        assert.equal(exit.exitCode, 0);
        assert.equal(evidence.output.output, 'result');
      }
    }
    if (event === 'SB03') {
      assert.equal(evidence.stop.reason, 'cancelled');
      assert.equal(evidence.stop.pid, exit.pid);
    }
    if (event === 'SB04') {
      assert.equal(exit.cancelRequested, true);
      assert.equal(evidence.lateFileExists, false);
    }
  }
  machine.verifyTrace(trace);
}
reports.forEach(verify);
const failures = await Promise.all(['preflight','missing-preflight','missing-exit'].map(async name =>
  JSON.parse(await readFile(join(directory, name + '.json'), 'utf8'))));
for (const {trace, evidence} of failures) {
  const edge = trace.at(-1).event;
  const result = evidence.event;
  assert.equal(result.exitCode, 125);
  assert.equal(result.processStopped, true);
  if (edge === 'SB05') {
    assert.equal(result.workerStarted, false);
    assert.equal(result.stage, 'before_worker_spawn');
    assert.equal(evidence.independent.type, 'NOT_STARTED');
    assert.equal(Object.hasOwn(result, 'processTreeExited'), false);
  } else {
    assert.equal(result.reason, 'supervisor_receipt_missing');
    assert.equal(result.processTreeExited, false);
    assert.equal(result.workerStarted, edge === 'SB07' ? true : null);
    assert.equal(evidence.independent.type, edge === 'SB07' ? 'EXIT' : 'NOT_STARTED');
    if (edge === 'SB07') assert.equal(evidence.marker, 'ran');
  }
  machine.verifyTrace(trace);
}
machine.verifyCoverage([...reports, ...failures].map(report => report.trace));
const launcherOnly = structuredClone(reports[2]);
delete launcherOnly.evidence.exit.processTreeExited;
assert.throws(() => verify(launcherOnly), /lacked a process-tree receipt/);
const descendantAlive = structuredClone(reports[2]);
descendantAlive.evidence.exit.remainingLinuxPids = descendantAlive.evidence.exit.observedLinuxPids.slice(0, 1);
assert.throws(() => verify(descendantAlive), /retained Linux processes/);
console.log('PASS SB01–SB07: Shell marker and output, Linux process-tree exit, and receipt counterexamples');
