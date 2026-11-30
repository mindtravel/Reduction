import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {openPreview} from '../../../support/browser/browser-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const key = 'reduction.chatComposer.v2';
const original = '原来的草稿：中文🙂\n末尾标记';
const hash = text => createHash('sha256').update(text, 'utf8').digest('hex');
const payload = draft => ({draft, selected:null, copies:[]});
const container = draft => JSON.stringify({schemaVersion:2, payload:payload(draft),
  diagnostic:{draftId:'resilience-draft', revision:'resilience-revision', pending:[]}});
const seed = [{id:'resilience-origin', role:'user', content:'原来的聊天仍然可读', at:1}];
const labels = {
  CR01:'正常草稿打开页面', CR02:'草稿损坏或暂不可读仍可打开',
  CR03:'存储恢复后重新打开原稿', CR04:'断线编辑仍保存最新文字',
  CR05:'连续编辑并重开恢复最新文字', CR06:'重连确认实际保存的最新稿',
  CR07:'宿主已保存但确认返回丢失', CR08:'另一窗口编辑后旧确认不覆盖新稿',
};

// The synthetic host has its own durable receipt ledger, separate from the draft key.
// Returning false after writing a receipt simulates a lost acknowledgement.
function installHost({settings, seed, raw, fault}) {
  const key = 'reduction.chatComposer.v2';
  const read = Storage.prototype.getItem;
  const write = Storage.prototype.setItem;
  const rawGet = k => read.call(localStorage, k);
  const rawSet = (k, v) => write.call(localStorage, k, v);
  if (!rawGet('fixture.resilience.initialized')) {
    rawSet(key, raw);
    rawSet('fixture.resilience.receipts', '{}');
    rawSet('fixture.resilience.online', 'false');
    rawSet('fixture.resilience.dropAck', 'false');
    rawSet('fixture.resilience.initialized', 'true');
  }
  const f = window.resilienceFixture = {
    attempts:[], acknowledgements:[], conflicts:[], warnings:[],
    readRaw:() => rawGet(key),
    receipts:() => JSON.parse(rawGet('fixture.resilience.receipts')),
    online:value => rawSet('fixture.resilience.online', String(value)),
    dropAck:value => rawSet('fixture.resilience.dropAck', String(value)),
  };
  if (fault === 'read-error') {
    Storage.prototype.getItem = function(k) {
      if (this === localStorage && k === key) throw new DOMException('Synthetic unavailable draft store', 'SecurityError');
      return read.call(this, k);
    };
  }
  const observer = new MutationObserver(() => {
    for (const node of document.querySelectorAll('#toast, [role="alert"]')) {
      if (node.textContent.trim() && !node.classList.contains('hidden')) f.warnings.push(node.textContent.trim());
    }
  });
  observer.observe(document, {subtree:true, childList:true, characterData:true, attributes:true, attributeFilter:['class']});
  window.Android = {
    loadSettings:() => JSON.stringify(settings), listCards:() => '[]',
    loadHistory:() => JSON.stringify(seed), hasMicPermission:() => true,
    chatPageState:() => true, acknowledgeChatRender:() => true,
    recordChatDraft:raw => {
      const event = JSON.parse(raw);
      if (event.event !== 'saved') return true;
      f.attempts.push(event);
      if (rawGet('fixture.resilience.online') !== 'true') return false;
      const facts = {...event}; delete facts.observerPageInstanceId;
      const ledger = f.receipts(), encoded = JSON.stringify(facts);
      if (ledger[event.eventId] && JSON.stringify(ledger[event.eventId]) !== encoded) {
        f.conflicts.push(event.eventId); return false;
      }
      ledger[event.eventId] = facts;
      rawSet('fixture.resilience.receipts', JSON.stringify(ledger));
      const acknowledged = rawGet('fixture.resilience.dropAck') !== 'true';
      if (acknowledged) f.acknowledgements.push(event);
      return acknowledged;
    },
  };
}

const args = process.argv.slice(2);
assert(args.length <= 1, 'Usage: node chat-resilience-contract.mjs [evidence-directory]');
const dir = args[0] ? path.resolve(args[0]) : await fs.mkdtemp(path.join(os.tmpdir(), 'reduction-chat-resilience-'));
await fs.mkdir(dir, {recursive:true});
const report = {schema:1, status:'running', negativeControl:null, scenarios:[], covered:[],
  driverSha256:hash(await fs.readFile(new URL(import.meta.url))),
  limitations:['Synthetic host receipts; real isolated browser storage. This is not native-host or phone acceptance.']};
const diagram = await readDocumentedMachine(new URL('../../../../../docs/plugin/standard/chat/chat-composer.md', import.meta.url),
  {section:'草稿恢复状态图', labels});
const traces = [];
let preview, scene, page, pending;
async function open(context, raw = container(original), fault) {
  const p = await preview.newPage(context);
  p.setDefaultTimeout(5000);
  await p.evaluateOnNewDocument(installHost, {settings:previewSettings(), seed, raw, fault});
  await p.goto(preview.origin + '/?capture=1', {waitUntil:'load'});
  return p;
}
async function ready(p, expected = original) {
  await p.waitForFunction(() => !!window.ReductionChatStream &&
    document.querySelector('#messages')?.textContent.includes('原来的聊天仍然可读'));
  await p.waitForSelector('#splash', {hidden:true});
  assert.deepEqual(p.previewErrors, [], pending + ': no uncaught startup error');
  assert.equal(await p.$eval('#textInput', n => n.value), expected, pending + ': restored input');
  await p.click('#settingsBtn');
  await p.waitForSelector('#settingsSheet', {visible:true});
  await p.click('#closeSettings');
  await p.waitForSelector('#settingsSheet', {hidden:true});
}
async function step(id, run, state) {
  pending = diagram.location(id) + ' ' + labels[id] + ' · ' + scene.id;
  const evidence = await run();
  scene.trace.push({event:id, state});
  diagram.machine.verifyTrace(scene.trace);
  scene.steps.push({id, state, evidence});
}
async function scenario(id, run) {
  scene = {id, status:'running', steps:[], trace:[]}; report.scenarios.push(scene);
  page = null;
  try { await run(); scene.status = 'passed'; }
  catch (error) {
    scene.status = 'failed'; scene.operation = pending; scene.error = error.stack;
    if (error.code === 'ERR_ASSERTION') scene.comparison = {expected:error.expected, actual:error.actual};
    if (page && !page.isClosed()) {
      scene.pageErrors = page.previewErrors;
      scene.storage = await page.evaluate(() => window.resilienceFixture?.readRaw()).catch(() => null);
      await page.screenshot({path:path.join(dir, id + '-failure.png')}).catch(() => {});
    }
  } finally {
    traces.push(scene.trace);
    await page?.browserContext().close();
  }
}
async function edit(text) {
  if (!await page.$eval('#textInput', n => n.checkVisibility())) await page.click('#micBtn');
  await page.$eval('#textInput', (n, value) => {
    n.value = value;
    n.dispatchEvent(new InputEvent('input', {bubbles:true, inputType:'insertText', data:value}));
  }, text);
  await page.waitForFunction((key, expected) =>
    JSON.parse(localStorage.getItem(key))?.payload.draft === expected, {}, key, text);
  assert.equal(await page.$eval('#textInput', n => n.value), text, pending);
}
async function savedState() {
  return page.evaluate(() => JSON.parse(window.resilienceFixture.readRaw()));
}
async function reconnect() {
  await page.evaluate(() => {
    window.resilienceFixture.online(true);
    window.resilienceFixture.dropAck(false);
    window.dispatchEvent(new Event('reduction-desktop-reconnected'));
  });
}
async function latestConfirmed(text, requireAcknowledgement = true) {
  const stored = await savedState();
  assert.equal(stored.payload.draft, text, pending);
  const digest = hash(JSON.stringify(stored.payload));
  await page.waitForFunction(expected => Object.values(window.resilienceFixture.receipts())
    .some(row => row.sha256 === expected && row.persisted === true), {}, digest);
  if (requireAcknowledgement) await page.waitForFunction(expected =>
    window.resilienceFixture.acknowledgements.some(row => row.sha256 === expected), {}, digest);
  const result = await page.evaluate(() => ({
    receipts:Object.values(window.resilienceFixture.receipts()), conflicts:window.resilienceFixture.conflicts,
  }));
  assert.deepEqual(result.conflicts, [], pending + ': stable event identity');
  const receipt = result.receipts.find(row => row.sha256 === digest);
  assert.equal(receipt.length, JSON.stringify(stored.payload).length, pending + ': exact saved payload length');
  assert(!JSON.stringify(receipt).includes(text), pending + ': metadata excludes private draft text');
  return {digest, receiptId:receipt.eventId};
}
try {
  preview = await openPreview({sourceAssets:process.env.REDUCTION_TEST_SOURCE_ASSETS === '1'});
  report.browser = await preview.browser.version(); report.assetMode = preview.assetMode;
  await scenario('healthy-startup', async () => {
    page = await open();
    await step('CR01', async () => { await ready(page); return {text:original}; }, 'Ready');
  });
  for (const fault of ['malformed-json', 'future-version', 'read-error']) {
    await scenario(fault, async () => {
      const raw = fault === 'malformed-json' ? '{broken-draft' :
        fault === 'future-version' ? JSON.stringify({schemaVersion:99, payload:payload(original)}) : container(original);
      page = await open(undefined, raw, fault);
      await step('CR02', async () => {
        await ready(page, '');
        assert.equal(await page.evaluate(() => window.resilienceFixture.readRaw()), raw, pending + ': preserve original bytes');
        const warnings = await page.evaluate(() => window.resilienceFixture.warnings);
        assert(warnings.some(text => /草稿|draft/i.test(text)), pending + ': user-visible draft recovery notice');
        return {preserved:true, warnings};
      }, 'Recoverable');
      if (fault === 'read-error') {
        const context = page.browserContext();
        await page.close(); page = await open(context);
        await step('CR03', async () => { await ready(page); return {text:original}; }, 'Ready');
      }
    });
  }
  await scenario('offline-edits-reopen-reconnect', async () => {
    page = await open();
    await step('CR01', () => ready(page), 'Ready');
    await step('CR04', async () => {
      await edit('明天开会');
      assert.deepEqual(await page.evaluate(() => window.resilienceFixture.receipts()), {}, pending);
    }, 'Pending');
    const finalText = '明天下午开会\n附件另发🙂末尾';
    await step('CR05', async () => {
      await edit('明天上午开会'); await edit(finalText);
      const before = await savedState(), context = page.browserContext();
      await page.close(); page = await open(context);
      await ready(page, finalText);
      assert.deepEqual((await savedState()).payload, before.payload, pending + ': persisted payload unchanged after reopen');
      return {text:finalText};
    }, 'Pending');
    await step('CR06', async () => { await reconnect(); return latestConfirmed(finalText); }, 'Confirmed');
  });
  await scenario('lost-ack-retry-keeps-identity', async () => {
    page = await open();
    await step('CR01', () => ready(page), 'Ready');
    const text = '确认返回丢失，也要保留最新稿🙂';
    await step('CR04', () => edit(text), 'Pending');
    let identity;
    await step('CR07', async () => {
      await page.evaluate(() => {
        window.resilienceFixture.online(true); window.resilienceFixture.dropAck(true);
        window.dispatchEvent(new Event('reduction-desktop-reconnected'));
      });
      identity = await latestConfirmed(text, false);
      const context = page.browserContext(); await page.close(); page = await open(context);
      await ready(page, text);
      await page.waitForFunction(id => window.resilienceFixture.attempts.some(row => row.eventId === id), {}, identity.receiptId);
      return {receiptId:identity.receiptId, ackLost:true};
    }, 'Pending');
    await step('CR06', async () => {
      const acknowledgementsBefore = await page.evaluate(() => window.resilienceFixture.acknowledgements.length);
      await reconnect();
      await page.waitForFunction(({id, start}) => window.resilienceFixture.acknowledgements
        .slice(start).some(row => row.eventId === id), {}, {id:identity.receiptId, start:acknowledgementsBefore});
      const confirmed = await latestConfirmed(text);
      assert.equal(confirmed.receiptId, identity.receiptId, pending + ': retry uses the original event id');
      assert.equal(Object.values(await page.evaluate(() => window.resilienceFixture.receipts()))
        .filter(row => row.sha256 === confirmed.digest).length, 1, pending + ': one durable fact');
      return confirmed;
    }, 'Confirmed');
  });
  await scenario('late-ack-preserves-other-window', async () => {
    page = await open();
    await step('CR01', () => ready(page), 'Ready');
    await step('CR04', () => edit('窗口 A 的旧稿'), 'Pending');
    await step('CR06', async () => { await reconnect(); return latestConfirmed('窗口 A 的旧稿'); }, 'Confirmed');
    await step('CR08', async () => {
      const observed = await page.evaluate(async () => {
        const {ComposerDrafts} = await import('/js/features/chat/composer-drafts.js');
        let release, hold = false;
        const a = new ComposerDrafts(localStorage, event => hold && event.event === 'saved'
          ? new Promise(resolve => { release = resolve; }) : true, 'resilience-window-a');
        await a.flushDiagnostics();
        hold = true; a.edit('延迟确认的旧稿');
        a.flushNow();
        if (!release) throw new Error('Delayed acknowledgement was not requested');
        const b = new ComposerDrafts(localStorage, () => false, 'resilience-window-b');
        b.edit('另一个窗口的新稿🙂尾部');
        const before = localStorage.getItem('reduction.chatComposer.v2');
        release(true);
        await Promise.race([a.flushDiagnostics(), new Promise((_, reject) =>
          setTimeout(() => reject(Error('Delayed acknowledgement did not finish')), 3000))]);
        return {before, after:localStorage.getItem('reduction.chatComposer.v2')};
      });
      assert.equal(observed.after, observed.before, pending + ': acknowledgement cannot rewrite business content');
      const context = page.browserContext(); await page.close(); page = await open(context);
      await ready(page, '另一个窗口的新稿🙂尾部');
      return {text:'另一个窗口的新稿🙂尾部'};
    }, 'Pending');
  });
  report.covered = [...new Set(traces.flatMap(trace => trace.map(step => step.event)))].sort();
  if (report.scenarios.every(s => s.status === 'passed')) {
    report.covered = diagram.machine.verifyCoverage(traces).sort(); report.status = 'passed';
  } else report.status = 'failed';
} catch (error) { report.status = 'failed'; report.error = error.stack; }
finally {
  await preview?.close();
  await fs.writeFile(path.join(dir, 'report.json'), JSON.stringify(report, null, 2) + '\n');
}
console.log('Chat resilience ' + report.status + ' — ' + dir);
for (const s of report.scenarios) console.log(s.status + ' ' + s.id + (s.operation ? ' — ' + s.operation : ''));
if (report.status !== 'passed') process.exitCode = 1;

