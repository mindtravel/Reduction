import assert from 'node:assert/strict';
import {DatabaseSync} from 'node:sqlite';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const document = new URL('../../../../docs/overview/agent-workflow.md', import.meta.url);
const labels = {
  W01:'接单入账', W02:'领取工单', W03:'推进执行', W04:'复核交付',
  W05:'缺项、中断或待决定', W06:'恢复同一工单',
  W07:'停止排队工单', W08:'停止执行中的工单', W09:'停止暂停工单',
};

// Identify the operation by the execution epoch, phase and interruption evidence.
// SQLite's separately recorded status is the value compared to the diagram.
function observedOperation(row, previous, cancelEvent) {
  if (!previous) return 'W01';
  if (row.phase === '已停止') return cancelEvent;
  if (row.epoch !== previous.epoch) return 'W02';
  if (row.phase === '已重新排队' && previous.phase !== row.phase) return 'W06';
  if (row.error && row.error !== previous.error) return 'W05';
  if (row.phase === '已交付') return 'W04';
  return 'W03';
}

export async function verifyTicketLifecycle({filename, post, wait, handoff, events, stop, start, releaseWork}) {
  const {machine, location} = await readDocumentedMachine(document, {section:'工作区工单状态图', labels});
  async function step(event, action) {
    try { return await action(); }
    catch (cause) { throw new Error(location(event) + ' — ' + cause.message, {cause}); }
  }
  const project = 'alpha';
  const submit = goal => step('W01', async () => {
    const {id} = await post('/assistant/submit', handoff(project, goal));
    assert(id, 'Host returned no ticket ID');
    return {project, id};
  });
  const detail = ref => post('/chief/detail', ref);
  const cancel = (event, ref) => step(event, () => post('/assistant/cancel', ref));
  const target = await submit();
  await step('W02', () => wait(() => events.includes('alpha:plan')));
  await step('W03', () => wait(() => events.includes('alpha:second')));
  const queued = await submit('Stop before the workspace lane opens');
  await cancel('W07', queued);
  const saved = await step('W05', async () => {
    await stop();
    await start();
    const ticket = await detail(target);
    assert.equal(ticket.status, 'paused');
    assert.equal(ticket.nodes[0].status, 'done');
    return ticket;
  });
  const blocked = await submit('cycle');
  await step('W05', () => wait(async () => (await detail(blocked)).status === 'paused'));
  await cancel('W09', blocked);
  const other = await submit('Hold the workspace lane');
  await step('W03', () => wait(() => events.filter(event => event === 'alpha:second').length === 2));
  await step('W06', async () => {
    await post('/assistant/resume', target);
    const pending = await detail(target);
    assert.equal(pending.status, 'queued');
    assert.equal(pending.phase, '已重新排队');
    assert.equal(pending.epoch, saved.epoch);
    assert.deepEqual(pending.nodes, saved.nodes);
    const listed = (await post('/chief/list', {project})).find(ticket => ticket.id === target.id);
    assert.equal(listed.status, pending.status);
    assert.equal(listed.phase, pending.phase);
  });
  releaseWork();
  await cancel('W08', other);
  await step('W04', async () => {
    await wait(() => events.includes('alpha:report'));
    await wait(async () => (await detail(target)).status === 'done');
    const resumed = await detail(target);
    assert.equal(resumed.epoch, saved.epoch + 1);
    assert.deepEqual(resumed.nodes.map(n => n.attempts), [1,2]);
    assert.equal(resumed.result, 'alpha delivery');
    assert.equal(events.filter(event => event === 'alpha:first').length, 2);
  });
  const cases = [
    {id:target.id, operations:['W01','W02','W05','W06','W02','W04']},
    {id:queued.id, cancel:'W07', operations:['W01','W07']},
    {id:other.id, cancel:'W08', operations:['W01','W02','W08']},
    {id:blocked.id, cancel:'W09', operations:['W01','W02','W05','W09']},
  ];
  const db = new DatabaseSync(filename, {readOnly:true});
  try {
    const logs = db.prepare('SELECT seq, snapshot FROM ticket_event WHERE ticket=? ORDER BY seq');
    const current = db.prepare('SELECT status, body FROM ticket WHERE id=?');
    const traces = cases.map(({id, cancel, operations}) => {
      const records = [];
      let previous;
      for (const entry of logs.all(id)) {
        const row = JSON.parse(entry.snapshot);
        const event = observedOperation(row, previous, cancel);
        assert(event, location(operations.at(-1)) + ' Unexpected stop on ticket ' + id + ', sequence ' + entry.seq);
        const where = location(event) + ' ticket ' + id + ', sequence ' + entry.seq;
        if (event === 'W01') {
          assert.equal(row.phase, '已交办', where);
          assert.equal(row.epoch, 0, where);
        } else if (event === 'W02' || event === cancel) {
          assert.equal(row.epoch, previous.epoch + 1, where);
        }
        records.push({event, state:row.status, seq:entry.seq, epoch:row.epoch});
        previous = row;
      }
      machine.verifyTrace(records);
      // A stage or node may produce multiple running snapshots between external operations.
      const observed = records.filter(row => row.event !== 'W03').map(row => row.event);
      assert.deepEqual(observed, operations, operations.map(location).join(', '));
      const persisted = current.get(id);
      const body = JSON.parse(persisted.body);
      const last = records.at(-1);
      assert.equal(persisted.status, last.state, location(last.event));
      assert.equal(body.status, last.state, location(last.event));
      assert.equal(body.epoch, last.epoch, location(last.event));
      return records;
    });
    const covered = machine.verifyCoverage(traces);
    const changed = structuredClone(traces);
    changed[1].at(-1).state = 'running';
    assert.throws(() => machine.verifyCoverage(changed), error =>
      error.message.includes(location('W07')) && error.message.includes('observed "running"'),
    'The checker must locate the corrupted queue cancellation in the documented diagram');
    console.log('TICKET_LIFECYCLE ' + JSON.stringify({covered, tickets:cases.map(({id}, i) => ({id, events:traces[i]}))}));
    console.log('PASS queued resume updates both views and resumes only the interrupted node');
  } finally {
    db.close();
  }
}
