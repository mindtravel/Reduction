const {saveSettings} = require('../../support/desktop/settings-fixture.cjs');
const assert = require('node:assert/strict');
const {randomUUID} = require('node:crypto');
const {once} = require('node:events');
const fs = require('node:fs/promises');
const http = require('node:http');
const path = require('node:path');
const {setTimeout: delay} = require('node:timers/promises');

// Exercise a real workspace ticket and SSE transport without external model requests.
module.exports = async function verifyWorkspaceDotBudget(open, profile) {
  const slowReplyMs = 185_000;
  const history = {plans: 0, work: 0, reports: 0, slowWork: null, cancelledWork: null};
  let fixtureError;
  function reply(res, type, output) {
    res.end('data: ' + JSON.stringify({type, response: {output}}) + '\n\n');
  }
  function submission(res, name, args) {
    reply(res, 'response.completed', [{type: 'function_call', call_id: 'fixture-' + name,
      name, arguments: JSON.stringify(args)}]);
  }
  const fixture = http.createServer(async (req, res) => {
    try {
      assert.equal(req.url, '/v1/responses');
      let raw = '';
      for await (const part of req) raw += part;
      const body = JSON.parse(raw);
      assert.equal(body.stream, true);
      const tools = (body.tools || []).map(tool => tool.name);
      res.writeHead(200, {'Content-Type': 'text/event-stream'});
      res.flushHeaders();
      if (tools.includes('submit_plan')) {
        history.plans++;
        return submission(res, 'submit_plan', {nodes: [{title: 'Fixture worker', task: 'Return the fixture receipt',
          deps: [], deliverables: [{kind: 'text', subject: 'Slow workspace fixture'}]}]});
      }
      if (tools.includes('submit_report')) {
        history.reports++;
        return submission(res, 'submit_report', {summary: 'Verified slow worker', report: 'Fixture receipt was saved.'});
      }
      const started = performance.now();
      const result = {closed: false, delivered: false};
      const slow = ++history.work === 1;
      history[slow ? 'slowWork' : 'cancelledWork'] = result;
      const heartbeat = setInterval(() => res.write(': fixture heartbeat\n\n'), 5000);
      const completion = slow && setTimeout(() => {
        result.delivered = true;
        result.elapsedMs = performance.now() - started;
        reply(res, 'response.completed', [{type: 'message', role: 'assistant',
          content: [{type: 'output_text', text: 'Slow workspace fixture delivered.'}]}]);
      }, slowReplyMs);
      res.once('close', () => {
        clearInterval(heartbeat);
        clearTimeout(completion);
        result.closed = true;
        result.closedAtMs = performance.now() - started;
      });
    } catch (error) {
      fixtureError = error;
      res.destroy();
    }
  });
  fixture.listen(0, '127.0.0.1');
  await once(fixture, 'listening');
  const previous = process.env.REDUCTION_DOT_RESPONSES_URL;
  process.env.REDUCTION_DOT_RESPONSES_URL = 'http://127.0.0.1:' + fixture.address().port + '/v1/responses';
  async function waitFor(label, budget, check) {
    const until = performance.now() + budget;
    while (performance.now() < until) {
      if (fixtureError) throw fixtureError;
      const value = await check();
      if (value) return value;
      await delay(200);
    }
    assert.fail('Timed out: ' + label);
  }
  try {
    const host = await open();
    const workspace = path.join(profile, 'workspace');
    await fs.mkdir(workspace, {recursive: true});
    const project = 'dot-budget-fixture';
    const settings = JSON.parse(await host.call('loadSettings', []));
    settings.autoSpeak = false;
    settings.opencodeEnabled = true;
    settings.agentDirectories = [{projectId: project, path: workspace, writable: false}];
    settings.roleModels.chief.plugin = 'dot-astra';
    settings.roleModels.staff.plugin = 'dot-astra';
    assert(await saveSettings(host.call.bind(host), settings));

    async function submit(goal) {
      const {id} = await host.post('/assistant/submit', {project, request: randomUUID(), goal, files: []});
      return {project, id};
    }
    const first = await submit('Verify the slow fixture and return exactly one text receipt.');
    await waitFor('worker request', 15_000, () => history.slowWork);
    await waitFor('worker deadline or completion', slowReplyMs + 15_000, () => history.slowWork.closed);
    assert(history.slowWork.delivered, 'workspace transport closed before the slow model reply');
    const done = await waitFor('completed ticket', 15_000, async () => {
      const t = await host.post('/chief/detail', first);
      assert.notEqual(t.status, 'paused', t.error);
      return t.status === 'done' ? t : null;
    });
    assert.equal(done.networkRetries || 0, 0);
    assert.equal(done.nodes[0].output, 'Slow workspace fixture delivered.');
    assert.deepEqual([history.plans, history.work, history.reports], [1, 1, 1]);

    const second = await submit('Start a second fixture that the caller will cancel.');
    await waitFor('second worker request', 15_000, () => history.cancelledWork);
    const cancelling = performance.now();
    await host.post('/assistant/cancel', second);
    await waitFor('cancel closing the active transport', 5000, () => history.cancelledWork.closed);
    const cancelled = await host.post('/chief/detail', second);
    assert.equal(cancelled.status, 'cancelled');
    assert.equal(history.cancelledWork.delivered, false);
    history.cancelledWork.afterCancelMs = performance.now() - cancelling;
  } finally {
    if (previous === undefined) delete process.env.REDUCTION_DOT_RESPONSES_URL;
    else process.env.REDUCTION_DOT_RESPONSES_URL = previous;
    fixture.closeAllConnections();
    await new Promise(resolve => fixture.close(resolve));
    if (process.env.REDUCTION_DOT_BUDGET_EVIDENCE)
      await fs.writeFile(process.env.REDUCTION_DOT_BUDGET_EVIDENCE, JSON.stringify(history, null, 2) + '\n');
    console.log(JSON.stringify(history));
  }
};
