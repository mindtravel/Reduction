import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const {machine} = await readDocumentedMachine(
  new URL('../../../../docs/plugin/harness/superagent-delivery.md', import.meta.url),
  {section: '任务变动直接送达执行者', labels: {
    TC01: '补充说明', TC02: '追加消息或附件', TC03: '追加工作区', TC04: '修改交付要求',
    TC05: '当前工具调用结束', TC06: '下一次模型请求读到结构化变动',
    TC07: '停止任务', TC08: '执行进程与后台工作确认退出'
  }});
const changes = JSON.parse(await readFile('app/desktop-superagent-host/build/ticket-changes.json', 'utf8'));
const stop = JSON.parse(await readFile('app/desktop-superagent-host/build/ticket-stop.json', 'utf8'));
const expected = ['note', 'message', 'workspaces', 'deliverables'];
assert.deepEqual(changes.changes.map(row => row.change).sort(), expected.slice().sort());
for (const row of changes.changes) {
  assert.equal(row.queued, true, row.change + ' must wait in the worker next-step queue');
  assert.equal(row.nextRequest, true, row.change + ' must reach the next worker request');
  machine.verifyTrace([
    {event: row.event, state: 'Queued'}, {event: 'TC05', state: 'Delivered'}, {event: 'TC06', state: 'Running'}
  ]);
}
assert.equal(stop.waitingForExit, true, 'stop must wait while the worker process is alive');
assert.equal(stop.stoppedAfterExit, true, 'stop completes only after exit confirmation');
machine.verifyTrace([{event: 'TC07', state: 'Stopping'}, {event: 'TC08', state: 'Stopped'}]);
assert.throws(() => machine.verifyTrace([{event: 'TC08', state: 'Stopped'}]));
console.log('PASS ticket changes TC01–TC08');
