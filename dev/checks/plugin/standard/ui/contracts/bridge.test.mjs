import {importSource} from '../../../../support/browser/source-modules.mjs';
import { afterEach, test } from 'node:test';
import assert from 'node:assert/strict';
const { callBridge, callBridgeAsync } = await importSource('js/core/bridge.js');

afterEach(() => {
  delete globalThis.window;
  delete globalThis.document;
});

for (const host of ['Android', 'Windows', 'WSL']) {
  test(`${host} forwards the declared arguments and accepts only the declared result`, () => {
    const calls = [];
    const bridge = {
      submitVoice(...args) { calls.push(args); return true; },
      cardPages() { return 2; },
      agentActivityDetail() { return '{"task":"inspect"}'; },
      speak() {},
      saveSettings(raw) { calls.push([raw]); return '{"version":1,"ok":false,"code":"revision_conflict","message":"settings changed"}'; },
      modelSettingsConflict(raw) { calls.push([raw]); return '{"version":1,"ok":false,"code":"unavailable","message":"unavailable"}'; },
    };
    globalThis.window = { Android: bridge };
    globalThis.document = { documentElement: { classList: { contains: () => host !== 'Android' } } };
    assert.equal(callBridge('submitVoice', 'voice', '你好', '[]'), true);
    assert.deepEqual(calls, [['voice', '你好', '[]']]);
    assert.equal(callBridge('cardPages', 'pdf'), 2);
    assert.equal(callBridge('agentActivityDetail', '{"kind":"attempt","number":701}'), '{"task":"inspect"}');
    assert.equal(callBridge('speak', 'id', '你好'), undefined);
    assert.throws(() => callBridge('agentActivityDetail', 'attempt', '701'), /Invalid arguments/);
    assert.throws(() => callBridge('saveCardPage', 'pdf', 1.5, 'jpeg'), /Invalid arguments/);
    assert.throws(() => callBridge('saveCardPage', 'pdf', 2147483648, 'jpeg'), /Invalid arguments/);
    assert.equal(typeof callBridge('saveSettings', '{"original":{},"settings":{}}'), 'string');
    assert.equal(typeof callBridge('modelSettingsConflict', '{"mode":"read","role":"orchestrator"}'), 'string');
    assert.throws(() => callBridge('modelSettingsConflict', 'read', 'orchestrator'), /Invalid arguments/);
    bridge.saveSettings = () => true;
    assert.throws(() => callBridge('saveSettings', '{}'), /Invalid result/);
    bridge.modelSettingsConflict = () => false;
    assert.throws(() => callBridge('modelSettingsConflict', '{}'), /Invalid result/);
    assert.throws(() => callBridge('constructor'), /Unknown bridge method/);
    assert.throws(() => callBridge('pcPublish'), /Unknown bridge method/);
    bridge.cardPages = () => '2';
    assert.throws(() => callBridge('cardPages', 'pdf'), /Invalid result/);
    bridge.speak = () => true;
    assert.throws(() => callBridge('speak', 'id', '你好'), /Invalid result/);
  });
}

test('callBridgeAsync accepts Android synchronous booleans and desktop pending promises', async () => {
  const args = JSON.stringify({messageId:'m1'});
  globalThis.window = { Android: { acknowledgeChatRender: value => value === args } };
  globalThis.document = { documentElement: { classList: { contains: () => false } } };
  assert.equal(await callBridgeAsync('acknowledgeChatRender', args), true);
  let release;
  const pending = new Promise(resolve => { release = resolve; });
  globalThis.window = { Android: { acknowledgeChatRender: () => pending } };
  let settled = false;
  const result = callBridgeAsync('acknowledgeChatRender', args).then(value => { settled = true; return value; });
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(settled, false);
  release(true);
  assert.equal(await result, true);
  globalThis.window = { Android: { acknowledgeChatRender: async () => 'true' } };
  await assert.rejects(callBridgeAsync('acknowledgeChatRender', args), /Invalid result/);
});
