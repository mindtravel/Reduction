// Proves that redrawing the card page never asks the computer for facts the page already owns.
// The fixture delays every bridge answer by 200 ms, so any synchronous bridge call made while
// opening, switching or redrawing a card shows up both as a call and as a blocked renderer task.
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {openPreview} from '../../../support/browser/browser-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';

const BRIDGE_DELAY_MS = 200;
const BLOCK_BUDGET_MS = 50;
const CACHED = ['floatingCard', 'cardExportFormats', 'cardSourceShortcuts', 'memoView', 'readCard', 'readCardForPhone'];
const cards = [
  {id: 'card-a', name: '甲', purpose: '', label: '', chars: 12, updatedAt: 3, locked: false, prompt: false},
  {id: 'card-b', name: '乙', purpose: '', label: '', chars: 12, updatedAt: 2, locked: false, prompt: false}
];
const texts = {'card-a': '<h2>甲</h2><p>甲的正文</p>', 'card-b': '<h2>乙</h2><p>乙的正文</p>'};
const settings = previewSettings();
const destination = process.argv[2];
assert(process.argv.length <= 3, 'Usage: node card-render-performance-contract.mjs [evidence-directory]');
const dir = destination ? path.resolve(destination) : await fs.mkdtemp(path.join(os.tmpdir(), 'reduction-card-render-'));
await fs.mkdir(dir, {recursive: true});

function installHost({cards, texts, settings, delay}) {
  const probe = window.__cardRender = {
    armed: false, delay, frameDepth: 0, calls: [], tasks: [],
    longTasksSupported: PerformanceObserver.supportedEntryTypes.includes('longtask')
  };
  probe.collect = records => {
    for (const entry of records) probe.tasks.push({at: entry.startTime, ms: entry.duration});
  };
  if (probe.longTasksSupported) {
    probe.observer = new PerformanceObserver(list => probe.collect(list.getEntries()));
    probe.observer.observe({type: 'longtask', buffered: true});
  }
  const raf = window.requestAnimationFrame.bind(window);
  window.requestAnimationFrame = callback => raf(time => {
    probe.frameDepth++;
    try { return callback(time); } finally { probe.frameDepth--; }
  });
  const pause = ms => { const end = performance.now() + ms; while (performance.now() < end) { /* controlled delay */ } };
  const emptyActivity = JSON.stringify({
    total: 0, kinds: [], workflows: [], runs: [],
    backlog: {counts: {}, open: {}, attempts: 0, unclassifiedLegacyParents: []}
  });
  const host = {
    loadAppearance: () => '{}',
    loadSettings: () => JSON.stringify(settings),
    loadHistory: () => '[]',
    listCards: () => JSON.stringify(cards),
    readCard: id => texts[id] ?? '',
    floatingCard: () => '',
    cardExportFormats: () => JSON.stringify([{format: 'pdf', label: 'PDF'}, {format: 'png', label: '图片'}]),
    cardSourceShortcuts: () => '[]',
    memoView: () => JSON.stringify({today: [], future: [], undated: [], reminders: null}),
    chatPageState: () => true,
    acknowledgeChatRender: () => true,
    recordChatDraft: () => true,
    clearHistory: () => true,
    voiceState: () => JSON.stringify({state: 'IDLE'}),
    hasMicPermission: () => true,
    requestMicPermission: () => {},
    pcState: () => 'connected',
    pcLibraryStatus: () => JSON.stringify({state: 'synced'}),
    pcLibraryState: () => 'synced',
    updateState: () => 'idle',
    updateVersion: () => '',
    agentActivity: () => emptyActivity,
    copyText: () => {},
    vibrate: () => {},
    speak: () => {},
    stopSpeaking: () => {},
    submitText: () => false,
    submitVoice: () => false,
    submitPictures: () => false,
    cardWriteScope: () => 'a'.repeat(64),
    cardEditorSnapshot: () => '',
    submitCardWrite: () => JSON.stringify({status: 'rejected'}),
    resolveCardLink: reference => cards.find(card => card.name === reference || card.id === reference)?.id ?? '',
    canShareCard: () => false
  };
  window.Android = new Proxy({}, {
    get(_, method) {
      if (typeof method !== 'string' || !(method in host)) return undefined;
      return (...args) => {
        const live = window.__cardRender;
        if (!live.armed) return host[method](...args);
        const started = performance.now();
        const inFrame = live.frameDepth > 0;
        pause(live.delay);
        try { return host[method](...args); }
        finally { live.calls.push({name: method, at: started, ms: performance.now() - started, inFrame}); }
      };
    }
  });
}

const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
const preview = await openPreview({sourceAssets: process.env.REDUCTION_TEST_SOURCE_ASSETS === '1'});
const report = {status: 'running', bridgeDelayMs: BRIDGE_DELAY_MS, blockBudgetMs: BLOCK_BUDGET_MS,
  cachedMethods: CACHED, sourceAssets: process.env.REDUCTION_TEST_SOURCE_ASSETS === '1', scenarios: []};
let page;

async function frame() { await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)))); }

async function run(name) {
  const result = await page.evaluate(async ({name, delay}) => {
    const probe = window.__cardRender;
    probe.calls = [];
    probe.tasks = [];
    probe.startedAt = performance.now();
    probe.armed = true;
    const action = {
      'open-card': () => document.querySelector('#cardList .card-row[data-name="card-a"]').click(),
      'switch-card': () => document.dispatchEvent(new KeyboardEvent('keydown', {key: 'ArrowRight', bubbles: true, cancelable: true})),
      'list-redraw': () => window.Native.onCardsChanged(''),
      'streaming': () => {
        window.Native.onReplyBegin('stream-1', '流式回答');
        for (let i = 0; i < 8; i++) window.Native.onChatToken('stream-1', '流式输出' + i + '。');
        window.Native.onChatDone('stream-1', '流式输出结束。');
      }
    }[name];
    try { action(); } finally {
      await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
      window.__cardRender.armed = false;
      window.__cardRender.stoppedAt = performance.now();
      if (window.__cardRender.observer) window.__cardRender.collect(window.__cardRender.observer.takeRecords());
    }
    return {name, calls: probe.calls, tasks: probe.tasks.filter(task =>
      task.at + task.ms >= probe.startedAt && task.at <= probe.stoppedAt)};
  }, {name, delay: BRIDGE_DELAY_MS});
  const pathCalls = result.name === 'list-redraw' ? result.calls.filter(call => call.inFrame) : result.calls;
  const cached = pathCalls.filter(call => CACHED.includes(call.name));
  const blockingTasks = result.tasks.filter(task => task.ms >= BLOCK_BUDGET_MS &&
    pathCalls.some(call => task.at < call.at + call.ms && task.at + task.ms > call.at));
  const measured = {
    scenario: name,
    calls: result.calls.length,
    pathCalls: pathCalls.map(call => call.name + '@' + Math.round(call.ms) + 'ms' + (call.inFrame ? ' frame' : '')),
    cachedCalls: cached.length,
    maxBridgeBlockMs: pathCalls.length ? Math.max(...pathCalls.map(call => call.ms)) : 0,
    blockingLongTasks: blockingTasks.length,
    longTaskMaxMs: result.tasks.length ? Math.max(...result.tasks.map(task => task.ms)) : 0
  };
  report.scenarios.push(measured);
  console.log(name + ': ' + JSON.stringify(measured));
  return {measured, result};
}

try {
  page = await preview.newPage();
  await page.setViewport({width: 1050, height: 780});
  await page.evaluateOnNewDocument(installHost, {cards, texts, settings, delay: BRIDGE_DELAY_MS});
  await page.goto(preview.origin + '/?capture=1', {waitUntil: 'load'});
  await page.waitForSelector('#splash', {hidden: true, timeout: 15000});
  await page.waitForFunction(() => document.querySelectorAll('#cardList .card-row').length === 2, {timeout: 15000});

  // Warm the page: read both cards once (a user action), then return to the list. A redraw must
  // never fetch them again; the first read is what fills the page's own copy.
  await page.evaluate(async () => {
    const frame = () => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
    document.getElementById('tabCards').click();
    await frame();
    const row = name => document.querySelector('#cardList .card-row[data-name="' + name + '"]');
    row('card-a').click();
    await frame();
    document.getElementById('cardBackToDirectory').click();
    await frame();
    row('card-b').click();
    await frame();
    document.getElementById('cardBackToDirectory').click();
    await frame();
    document.getElementById('tabStream').click();
    await frame();
  });
  assert.equal(await page.evaluate(() => document.querySelectorAll('#cardList .card-row').length), 2);
  assert.equal((await page.evaluate(() => window.Android.readCard('card-a'))), texts['card-a']);

  // Opening a card the page has already read.
  await page.evaluate(() => document.getElementById('tabCards').click());
  await frame();
  await run('open-card');
  assert.equal(await page.evaluate(() => document.querySelector('#cardCrumbs .crumb.here')?.textContent), '甲');
  assert((await page.evaluate(() => document.querySelector('#cardBody iframe')?.contentDocument?.body.textContent ?? '')).includes('甲的正文'));

  // Switching to the neighbouring card while reading.
  await run('switch-card');
  assert.equal(await page.evaluate(() => document.querySelector('#cardCrumbs .crumb.here')?.textContent), '乙');

  // Redrawing the directory after the host reports a change: the page refreshes its own copy in
  // the event handler, the render frame itself reads only that copy.
  await page.evaluate(() => document.getElementById('tabCards').click());
  await frame();
  await page.evaluate(() => document.getElementById('cardBackToDirectory').click());
  await frame();
  await run('list-redraw');
  assert.equal(await page.evaluate(() => document.querySelectorAll('#cardList .card-row').length), 2);

  // Streaming tokens while the card page is shown.
  await page.evaluate(() => document.getElementById('tabCards').click());
  await frame();
  await run('streaming');
  assert.equal(await page.evaluate(() => document.querySelectorAll('#messages .msg-row.assistant').length > 0), true);

  for (const scenario of report.scenarios) {
    assert.equal(scenario.cachedCalls, 0, scenario.scenario + ' must not re-read a fact the page owns: ' + scenario.pathCalls.join(', '));
    assert(scenario.maxBridgeBlockMs < BLOCK_BUDGET_MS, scenario.scenario + ' blocked ' + scenario.maxBridgeBlockMs + ' ms in a bridge call');
    assert.equal(scenario.blockingLongTasks, 0, scenario.scenario + ' had a bridge-caused long task');
  }
  assert.equal(report.scenarios.find(row => row.scenario === 'open-card').calls, 0);
  assert.equal(report.scenarios.find(row => row.scenario === 'switch-card').calls, 0);
  assert.equal(report.scenarios.find(row => row.scenario === 'streaming').calls, 0);
  assert.equal(report.scenarios.find(row => row.scenario === 'list-redraw').pathCalls.length, 0);
  assert.deepEqual(page.previewErrors, []);
  report.status = 'passed';
} catch (error) {
  report.status = 'failed';
  report.error = error.stack;
} finally {
  await preview.close();
  await fs.writeFile(path.join(dir, 'report.json'), JSON.stringify(report, null, 2) + '\n');
}
console.log('Card render performance ' + report.status + ' — ' + dir);
if (report.status !== 'passed') { process.exitCode = 1; console.error(report.error); }
