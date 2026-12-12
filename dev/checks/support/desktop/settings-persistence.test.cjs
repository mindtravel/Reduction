const {test} = require('node:test');
const assert = require('node:assert/strict');
const {saveSettings} = require('./settings-fixture.cjs');

const snapshot = (overrides = {}) => ({
  settingsContext:{libraryId:'isolated-library', roleRevisions:{assistant:'revision-1'}},
  assistantName:'before',
  agentDirectories:[{projectId:'fixture-project', path:'fixture-workspace', writable:false}],
  ...overrides,
});

// Script the bridge boundary independently: a receipt and a persisted readback
// are different observations. No real host, account or personal library is used.
function bridge({original = snapshot(), receipt = snapshot(), current = snapshot(), ok = true} = {}) {
  const calls = [];
  let reads = 0;
  return {calls, call:async (method, args) => {
    calls.push({method, args:structuredClone(args)});
    if (method === 'loadSettings') return JSON.stringify(reads++ === 0 ? original : current);
    assert.equal(method, 'saveSettings');
    return JSON.stringify({version:1, ok, settings:receipt});
  }};
}

test('successful setup sends the original snapshot and verifies the requested persisted values', async () => {
  const original = snapshot(), desired = snapshot({assistantName:'after'});
  const current = snapshot({assistantName:'after', settingsContext:{libraryId:'isolated-library', roleRevisions:{assistant:'revision-2'}}});
  const host = bridge({original, receipt:current, current});
  const before = structuredClone(desired);
  assert.equal(await saveSettings(host.call, desired), true);
  assert.deepEqual(host.calls.map(call => call.method), ['loadSettings', 'saveSettings', 'loadSettings']);
  assert.deepEqual(JSON.parse(host.calls[1].args[0]), {original, settings:desired});
  assert.deepEqual(desired, before);
});

for (const [name, modify] of [
  ['unchanged persisted settings', value => snapshot()],
  ['partially persisted settings', value => ({...value, agentDirectories:snapshot().agentDirectories})],
  ['missing requested field', value => { const result = structuredClone(value); delete result.assistantName; return result; }],
]) test('setup rejects ' + name + ' even with a successful receipt and the same library ID', async () => {
  const desired = snapshot({assistantName:'after', agentDirectories:[{projectId:'fixture-project', path:'fixture-workspace', writable:true}]});
  const host = bridge({receipt:desired, current:modify(desired)});
  assert.equal(await saveSettings(host.call, desired), false, 'A library identity is not proof that requested settings persisted');
});

test('a rejected receipt stops setup without claiming a successful readback', async () => {
  const host = bridge({ok:false});
  assert.equal(await saveSettings(host.call, snapshot({assistantName:'after'})), false);
  assert.deepEqual(host.calls.map(call => call.method), ['loadSettings', 'saveSettings']);
});

test('a readback failure propagates instead of being converted to setup success', async () => {
  const host = bridge();
  const failure = new Error('isolated readback failed');
  await assert.rejects(saveSettings(async (method, args) => {
    if (host.calls.length === 2) throw failure;
    return host.call(method, args);
  }, snapshot()), error => error === failure);
});
