const {saveSettings} = require('../../support/desktop/settings-fixture.cjs');
const assert = require('node:assert/strict');
const {once} = require('node:events');
const fs = require('node:fs/promises');
const http = require('node:http');
const path = require('node:path');
const {setTimeout: delay} = require('node:timers/promises');

function completion(res, content) {
  res.writeHead(200, {'Content-Type': 'text/event-stream'});
  const packet = {choices: [{index: 0, delta: {content}, finish_reason: 'stop'}]};
  res.end('data: ' + JSON.stringify(packet) + '\n\ndata: [DONE]\n\n');
}

module.exports = async function verifyChatJournal(open, profile) {
  const token = 'synthetic-journal-header-value';
  const success = 'journal-success\nAuthorization: Bearer ' + token;
  const failure = 'journal-failure';
  const cancel = 'journal-cancel';
  const modelRequests = [];
  let modelError;
  let waitingForCancel = false;
  const model = http.createServer(async (req, res) => {
    try {
      assert.equal(req.url, '/v1/chat/completions');
      let raw = '';
      for await (const bytes of req) raw += bytes;
      const marker = JSON.parse(raw).messages.at(-1).content;
      modelRequests.push(marker);
      switch (marker) {
        case success:
          return completion(res, 'journal-success-reply');
        case failure:
          res.writeHead(400, {'Content-Type': 'application/json'});
          return res.end(JSON.stringify({error: {message: 'synthetic model rejected this turn'}}));
        case cancel:
          res.once('close', () => { waitingForCancel = false; });
          waitingForCancel = true;
          return;
        default:
          assert.fail('Unexpected fixture request');
      }
    } catch (error) {
      modelError = error;
      res.destroy();
    }
  });
  model.listen(0, '127.0.0.1');
  await once(model, 'listening');
  const waitFor = async (description, check) => {
    for (let i = 0; i < 150; i++) {
      if (modelError) throw modelError;
      const value = await check();
      if (value) return value;
      await delay(100);
    }
    assert.fail('Timed out: ' + description);
  };
  try {
    let host = await open();
    const settings = JSON.parse(await host.call('loadSettings', []));
    settings.autoSpeak = false;
    const assistant = settings.roleModels.assistant;
    assistant.plugin = 'dsh';
    assistant.dsh = {model: 'journal-fixture', baseUrl: 'http://127.0.0.1:' + model.address().port + '/v1', key: ''};
    assert.equal(await saveSettings(host.call.bind(host), settings), true);
    const log = async () => JSON.parse(await host.call('personalLog', ['*'])).entries;
    const completedBy = async (marker, name) => {
      const history = JSON.parse(await host.call('loadHistory', []));
      const line = history.find(row => row.role === 'user' && row.content === marker);
      if (!line) return null;
      const rows = await log();
      const user = rows.find(row => row.type === 'message' && row.role === 'user' && row.line === line.id);
      if (!user) return null;
      const exchange = rows.filter(row => row.session === user.session);
      return exchange.some(row => row.type === 'action' && row.name === name) ? {user, exchange} : null;
    };
    assert.equal(await host.call('submitText', [success]), true);
    const succeeded = await waitFor('same-session success', () => completedBy(success, 'chat.completed'));
    assert(succeeded.exchange.some(row => row.type === 'message' && row.role === 'assistant'));
    assert.equal(await host.call('submitText', [failure]), true);
    const failed = await waitFor('same-session failure', () => completedBy(failure, 'chat.failed'));
    assert.equal(await host.call('submitText', [cancel]), true);
    await waitFor('model receiving the turn to interrupt', () => waitingForCancel);
    await host.post('/pet/interrupt', {});
    const cancelled = await waitFor('same-session cancellation', () => completedBy(cancel, 'chat.cancelled'));
    await waitFor('cancelled request closing', () => !waitingForCancel);
    assert.deepEqual(modelRequests, [success, failure, cancel]);

    const outcomes = [succeeded, failed, cancelled];
    assert.equal(new Set(outcomes.map(outcome => outcome.user.session)).size, outcomes.length);
    const version = process.env.REDUCTION_TEST_SOURCE_VERSION || succeeded.user.sourceVersion;
    assert.match(version, /^[0-9a-f]{64}$/);
    const terminalActions = ['chat.completed', 'chat.failed', 'chat.cancelled'];
    for (const [index, outcome] of outcomes.entries()) {
      const {exchange, user} = outcome;
      assert.equal(exchange[0].name, 'chat.submitted');
      assert.equal(exchange.filter(row => row.name === 'chat.submitted').length, 1);
      assert(exchange.indexOf(user) < exchange.findIndex(row => row.name === terminalActions[index]));
      assert.deepEqual(exchange.filter(row => terminalActions.includes(row.name)).map(row => row.name), [terminalActions[index]]);
      assert(exchange.every(row => row.sourceVersion === version));
    }
    assert.equal(await host.call('submitText', ['']), false);
    const rows = await log();
    const rejected = rows.find(row => row.name === 'chat.rejected' && row.detail === 'empty');
    assert(rejected);
    assert(!outcomes.some(outcome => outcome.user.session === rejected.session));
    assert.deepEqual(rows.filter(row => row.session === rejected.session).map(row => row.name), ['chat.submitted', 'chat.rejected']);
    assert.equal(modelRequests.length, 3);
    const journalFile = path.join(profile, 'data', 'personal-log', 'journal.jsonl');
    assert(!(await fs.readFile(journalFile, 'utf8')).includes(token));
    await host.close();
    host = await open();
    for (const [index, marker] of [success, failure, cancel].entries()) {
      assert.deepEqual(await completedBy(marker, terminalActions[index]), outcomes[index]);
    }
    if (process.argv.includes('--retention-ui')) {
      await require('./retention-boundaries.cjs')(host,open,profile,outcomes);
    } else {
      assert.equal(await host.call('clearHistory', []), true);
      await host.close();
      host = await open();
      assert.deepEqual(JSON.parse(await host.call('loadHistory', [])), []);
    }
    console.log(JSON.stringify({sourceVersion: version, outcomes: terminalActions, distinctSessions: outcomes.length,
      rejectedBeforeModel: true,
      redacted: true, reopenedJournal: true, reopenedClearedHistory: true}));
  } finally {
    model.closeAllConnections();
    await new Promise(resolve => model.close(resolve));
  }
};
