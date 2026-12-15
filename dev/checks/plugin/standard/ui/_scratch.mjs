import assert from 'node:assert/strict';
import {openPreview} from '../../../support/browser/playwright-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';
import {installPreviewCardWrites} from '../../../support/browser/card-write-fixture.mjs';

const preview = await openPreview();
const page = await preview.newPage();
await page.setViewportSize({width: 1120, height: 900});
await page.addInitScript(settings => {
  window.__cards = {
    '测试卡': {id: 'card-test', purpose: '', text: '<!doctype html><html><body><p>段落一 内容</p><p>段落二 内容</p></body></html>'}
  };
  window.__writes = [];
  window.__notifyPlan = null;
  window.Android = {
    loadSettings: () => JSON.stringify(settings),
    loadHistory: () => '[]',
    canShareCard: () => true,
    copyText: () => {}, voiceState: () => '{"state":"IDLE"}',
    requestMicPermission: () => {}, submitText: () => true, agentActivity: () => '{}',
    pcConnected: () => true, updateState: () => 'idle', getAppInfo: () => '',
    readCardForPhone: name => window.Android.readCard(name),
  };
}, previewSettings());
await page.addInitScript(installPreviewCardWrites);
await page.addInitScript(() => {
  const origSubmit = window.Android.submitCardWrite;
  const suffix = s => { const m = /段落一 内容(?: (\d+))?/.exec(s || ''); return m ? (m[1] ?? '-') : '?'; };
  window.Android.submitCardWrite = raw => {
    const request = JSON.parse(raw);
    const reply = origSubmit(raw);
    const receipt = JSON.parse(reply);
    window.__writes.push({content: request.content, revision: request.revision, status: receipt.status, replyRevision: receipt.revision, suffix: suffix(request.content), at: Math.round(performance.now())});
    if (receipt.status === 'saved' || receipt.status === 'created') {
      const id = receipt.cardId;
      const fire = () => window.Native.onCardsChanged(id);
      const plan = window.__notifyPlan;
      const mode = plan?.mode ?? 'sync';
      if (mode === 'microtask') queueMicrotask(fire);
      else if (mode === 'timeout') setTimeout(fire, 0);
      else if (mode === 'delay') setTimeout(fire, plan.delay ?? 5);
      else if (mode === 'late') { const d = plan.delay ?? 698; setTimeout(fire, d); setTimeout(fire, d + 1); }
      else if (mode === 'none') {}
      else fire();
    }
    return reply;
  };
});
await page.goto(preview.origin + '/?capture=1', {waitUntil: 'load'});
await page.waitForSelector('#splash', {state: 'hidden', timeout: 15000});
await page.evaluate(() => document.getElementById('tabCards').click());
await page.waitForFunction(() => document.querySelectorAll('#cardList .card-row').length === 1);
await page.evaluate(() => document.querySelector('#cardList .card-row').click());
await page.waitForFunction(() => (document.querySelector('#cardBody iframe')?.contentDocument?.body?.textContent ?? '').includes('段落一'));
await page.evaluate(async () => {
  const cards = await import('/js/features/cards/cards.js');
  cards.editCard();
});
await page.waitForFunction(() => !document.getElementById('cardEditor').classList.contains('hidden'));
const mode = process.argv[2] || 'late';
const result = await page.evaluate(async mode => {
  const text = document.getElementById('cardText');
  const sleep = ms => new Promise(r => setTimeout(r, ms));
  const suffix = s => { const m = /段落一 内容(?: (\d+))?/.exec(s || ''); return m ? (m[1] ?? '-') : '?'; };
  const out = [];
  window.__notifyPlan = {mode, delay: 698};
  let value = '<!doctype html><html><body><p>段落一 内容</p><p>段落二 内容</p></body></html>';
  text.value = value;
  text.dispatchEvent(new Event('input', {bubbles: true}));
  for (let i = 0; i < 12; i++) {
    value = value.replace(/段落一 内容[^<]*/, '段落一 内容 ' + i);
    text.value = value;
    text.dispatchEvent(new Event('input', {bubbles: true}));
    await sleep(700);
    out.push({step: i, expect: i, screen: suffix(document.getElementById('cardText').value), lib: suffix(window.__cards['测试卡'].text), writes: window.__writes.map(w => w.suffix).join(','), status: document.getElementById('cardSaveState').textContent});
  }
  await sleep(1000);
  return {out, writes: window.__writes, screen: suffix(document.getElementById('cardText').value), lib: suffix(window.__cards['测试卡'].text), status: document.getElementById('cardSaveState').textContent};
}, mode);
console.log(JSON.stringify({mode, ...result}, null, 2));
await preview.close();
