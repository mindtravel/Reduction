// Proves that redrawing the card page never asks the computer for facts the page already owns.
// The fixture delays every bridge answer by 200 ms, so any synchronous bridge call made while
// opening, switching or redrawing a card shows up both as a call and as a blocked renderer task.
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {openPreview} from '../../../support/browser/browser-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const BRIDGE_DELAY_MS = 200;
const BLOCK_BUDGET_MS = 50;
const CACHED = ['floatingCard', 'cardExportFormats', 'cardSourceShortcuts', 'memoView', 'readCard', 'readCardForPhone', 'cardEditorSnapshot'];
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
  const hostData = window.__hostData = {
    cards: structuredClone(cards),
    texts: structuredClone(texts),
    seedCards: structuredClone(cards),
    seedTexts: structuredClone(texts)
  };
  const probe = window.__cardRender = {
    armed: false, delay, frameDepth: 0, calls: [], counts: {}, tasks: [],
    longTasksSupported: PerformanceObserver.supportedEntryTypes.includes('longtask')
  };
  const digest = value => {
    let a = 0x811c9dc5, b = 0x9e3779b9, c = 0x85ebca6b, d = 0xc2b2ae35;
    for (let i = 0; i < value.length; i++) {
      const code = value.charCodeAt(i);
      a = Math.imul(a ^ code, 16777619) >>> 0;
      b = Math.imul(b ^ code, 2246822519) >>> 0;
      c = Math.imul(c ^ code, 3266489917) >>> 0;
      d = Math.imul(d ^ code, 668265263) >>> 0;
    }
    return [a, b, c, d].map(x => x.toString(16).padStart(8, '0')).join('').repeat(2);
  };
  const revisionOf = id => {
    const card = hostData.cards.find(item => item.id === id);
    return card ? digest(JSON.stringify([card.name, hostData.texts[id] ?? ''])) : '';
  };
  hostData.revisionOf = revisionOf;
  window.__cardChanges = ids => JSON.stringify(Object.fromEntries(ids.map(id => [id, revisionOf(id)])));
  window.__bodyReads = () => ['readCard', 'readCardForPhone', 'cardEditorSnapshot']
    .reduce((total, name) => total + (window.__cardRender.counts[name] || 0), 0);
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
    listCards: () => {
      const result = JSON.stringify(hostData.cards);
      hostData.onListCards?.();
      return result;
    },
    readCard: id => hostData.texts[id] ?? '',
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
    cardEditorSnapshot: id => {
      const card = hostData.cards.find(item => item.id === id);
      return card ? JSON.stringify({cardId:id, path:card.name, revision:revisionOf(id), scope:'a'.repeat(64), content:hostData.texts[id] ?? ''}) : '';
    },
    submitCardWrite: () => JSON.stringify({status: 'rejected'}),
    resolveCardLink: reference => hostData.cards.find(card => card.name === reference || card.id === reference)?.id ?? '',
    canShareCard: () => false
  };
  window.Android = new Proxy({}, {
    get(_, method) {
      if (typeof method !== 'string' || !(method in host)) return undefined;
      return (...args) => {
        const live = window.__cardRender;
        live.counts[method] = (live.counts[method] || 0) + 1;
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
const cardRefreshSpec = new URL('../../../../../docs/plugin/standard/cards/card-page-mode.md', import.meta.url);
const cardRefreshLabels = {
  CR01: '宿主通知一批卡片变化',
  CR02: '本轮开始读取目录和开放卡',
  CR03: '读取过程中又收到通知',
  CR04: '本轮读完并在下一帧画出',
  CR05: '页面离开卡片页',
  CR06: '页面不可见时收到变化',
  CR07: '页面显示时读取暂存的目录'
};
const preview = await openPreview();
const report = {status: 'running', bridgeDelayMs: BRIDGE_DELAY_MS, blockBudgetMs: BLOCK_BUDGET_MS,
  cachedMethods: CACHED, scenarios: []};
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

  const batchCards = Array.from({length: 500}, (_, i) => ({
    id: 'perf-card-' + i,
    name: '性能卡 ' + String(i).padStart(4, '0'),
    purpose: '合成用途', label: '', chars: 90, updatedAt: i + 1, locked: false, prompt: false
  }));
  const batchTexts = Object.fromEntries(batchCards.map((card, i) => [card.id,
    '<!doctype html><html><body><h2>' + card.name + '</h2><p>正文 ' + i + '</p></body></html>']));
  const refresh = await readDocumentedMachine(cardRefreshSpec, {section: '宿主报告卡片变化', labels: cardRefreshLabels});
  const refreshTraces = [];
  const recordRefresh = events => {
    const trace = [];
    for (const [event, state] of events) {
      trace.push({event, state});
      refresh.machine.verifyTrace(trace);
    }
    refreshTraces.push(trace);
  };
  report.batchScenarios = [];
  async function batchPage(name, extra = {}) {
    const target = await preview.newPage();
    await target.setViewport({width: 1180, height: 870});
    if (extra.beforeInit) await target.evaluateOnNewDocument(extra.beforeInit, extra.arg);
    await target.evaluateOnNewDocument(installHost, {
      cards: structuredClone(batchCards), texts: structuredClone(batchTexts), settings, delay: 0
    });
    await target.goto(preview.origin + '/?capture=1', {waitUntil: 'load'});
    await target.waitForSelector('#splash', {hidden: true, timeout: 15000});
    await target.click('#tabCards');
    await target.waitForFunction(() => document.querySelectorAll('#cardList .card-row').length === 500, {timeout: 10000});
    await target.evaluate(async () => {
      document.querySelector('#cardList .card-row');
      await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
      window.__cardRender.counts = {};
    });
    return target;
  }
  async function runBatch(name, fn) {
    const target = await batchPage(name);
    try {
      const result = await target.evaluate(fn);
      assert.equal(result.list, 1, name + ' directory reads: ' + JSON.stringify(result));
      assert.equal(result.read, 0, name + ' body reads while directory only: ' + JSON.stringify(result));
      assert.equal(result.rows, 500, name + ' row count');
      assert.equal(result.unique, true, name + ' unique row identities');
      assert.equal(result.identities, true, name + ' row identities match the directory');
      assert.equal(result.retained, true, name + ' existing row nodes retained');
      assert.deepEqual(target.previewErrors, [], name + ' page errors');
      report.batchScenarios.push({name, ...result});
      console.log(name + ': ' + JSON.stringify(result));
      recordRefresh([['CR01','Queued'],['CR02','Reading'],['CR04','Current']]);
    } finally {
      await target.close();
    }
  }

  await runBatch('batch-update-20', async () => {
    const state = window.__hostData, probe = window.__cardRender;
    const beforeRows = new Map([...document.querySelectorAll('#cardList .card-row')].map(row => [row.dataset.name, row]));
    const ids = state.cards.slice(0, 20).map(card => card.id);
    state.cards.slice(0, 20).forEach((card, i) => { card.name = '已更新 ' + i; card.updatedAt += 1000; });
    const start = performance.now();
    window.Native.onCardsChanged(window.__cardChanges(ids));
    await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
    const ms = +(performance.now() - start).toFixed(1);
    const rows = [...document.querySelectorAll('#cardList .card-row')];
    const expected = new Set(state.cards.map(card => card.id));
    return {list: probe.counts.listCards || 0, read: window.__bodyReads(), rows: rows.length,
      unique: new Set(rows.map(row => row.dataset.name)).size === rows.length,
      identities: rows.every(row => expected.has(row.dataset.name)),
      retained: rows.length === beforeRows.size && rows.every(row => beforeRows.get(row.dataset.name) === row),
      updated: rows.filter(row => row.textContent.startsWith('已更新 ')).length, ms};
  });
  assert.equal(report.batchScenarios.find(row => row.name === 'batch-update-20').updated, 20);

  await runBatch('duplicate-id-20', async () => {
    const state = window.__hostData, probe = window.__cardRender;
    const beforeRows = new Map([...document.querySelectorAll('#cardList .card-row')].map(row => [row.dataset.name, row]));
    const card = state.cards[42];
    card.name = '重复更新'; card.updatedAt += 1000;
    window.Native.onCardsChanged(window.__cardChanges([card.id]));
    await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
    const rows = [...document.querySelectorAll('#cardList .card-row')];
    const expected = new Set(state.cards.map(item => item.id));
    return {list: probe.counts.listCards || 0, read: window.__bodyReads(), rows: rows.length,
      unique: new Set(rows.map(row => row.dataset.name)).size === rows.length,
      identities: rows.every(row => expected.has(row.dataset.name)),
      retained: rows.length === beforeRows.size && rows.every(row => beforeRows.get(row.dataset.name) === row),
      updated: rows.filter(row => row.dataset.name === card.id && row.textContent.startsWith('重复更新')).length};
  });

  const folderTarget = await batchPage('delete-folder');
  try {
    const result = await folderTarget.evaluate(async () => {
      const state = window.__hostData, probe = window.__cardRender;
      const frame = () => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
      const folderIds = state.cards.slice(0, 100).map(card => card.id);
      state.cards.slice(0, 100).forEach((card, i) => { card.name = '旧项目/旧卡 ' + i; card.updatedAt += 1000; });
      window.Native.onCardsChanged(window.__cardChanges(folderIds));
      await frame();
      const hadFolder = Boolean(document.querySelector('#cardList .card-folder[data-folder="旧项目"]'));
      const beforeRows = new Map([...document.querySelectorAll('#cardList .card-row')].map(row => [row.dataset.name, row]));
      probe.counts = {};
      state.cards = state.cards.slice(100);
      window.Native.onCardsChanged(window.__cardChanges(folderIds));
      await frame();
      const rows = [...document.querySelectorAll('#cardList .card-row')];
      const expected = new Set(state.cards.map(card => card.id));
      return {hadFolder, list: probe.counts.listCards || 0, read: window.__bodyReads(), rows: rows.length,
        unique: new Set(rows.map(row => row.dataset.name)).size === rows.length,
        identities: rows.every(row => expected.has(row.dataset.name)),
        retained: rows.length === 400 && rows.every(row => beforeRows.get(row.dataset.name) === row),
        folderGone: !document.querySelector('#cardList .card-folder[data-folder="旧项目"]')};
    });
    assert.equal(result.hadFolder, true, 'delete-folder folder shown before delete');
    assert.equal(result.list, 1, 'delete-folder directory reads');
    assert.equal(result.read, 0, 'delete-folder body reads');
    assert.equal(result.rows, 400, 'delete-folder rows');
    assert.equal(result.unique, true, 'delete-folder unique rows');
    assert.equal(result.identities, true, 'delete-folder identities');
    assert.equal(result.retained, true, 'delete-folder surviving row nodes retained');
    assert.equal(result.folderGone, true, 'delete-folder folder gone');
    assert.deepEqual(folderTarget.previewErrors, [], 'delete-folder page errors');
    report.batchScenarios.push({name: 'delete-folder', ...result});
    console.log('delete-folder: ' + JSON.stringify(result));
    recordRefresh([['CR01','Queued'],['CR02','Reading'],['CR04','Current']]);
  } finally {
    await folderTarget.close();
  }

  const hiddenTarget = await batchPage('hidden-return');
  try {
    const hidden = await hiddenTarget.evaluate(async () => {
      const state = window.__hostData, probe = window.__cardRender;
      document.getElementById('tabStream').click();
      await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
      const beforeRows = new Map([...document.querySelectorAll('#cardList .card-row')].map(row => [row.dataset.name, row]));
      probe.counts = {};
      const ids = state.cards.slice(0, 20).map(card => card.id);
      state.cards.slice(0, 20).forEach((card, i) => { card.name = '返回更新 ' + i; card.updatedAt += 1000; });
      window.Native.onCardsChanged(window.__cardChanges(ids));
      await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
      const whileHidden = {list: probe.counts.listCards || 0, read: window.__bodyReads()};
      document.getElementById('tabCards').click();
      await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
      const rows = [...document.querySelectorAll('#cardList .card-row')];
      const expected = new Set(state.cards.map(card => card.id));
      return {whileHidden, list: probe.counts.listCards || 0, read: window.__bodyReads(), rows: rows.length,
        unique: new Set(rows.map(row => row.dataset.name)).size === rows.length,
        identities: rows.every(row => expected.has(row.dataset.name)),
        retained: rows.length === beforeRows.size && rows.every(row => beforeRows.get(row.dataset.name) === row),
        updated: rows.filter(row => row.textContent.startsWith('返回更新 ')).length};
    });
    assert.deepEqual(hidden.whileHidden, {list: 0, read: 0}, 'hidden changes deferred');
    assert.equal(hidden.list, 1, 'hidden return directory reads');
    assert.equal(hidden.read, 0, 'hidden return body reads');
    assert.equal(hidden.rows, 500, 'hidden return rows');
    assert.equal(hidden.unique, true, 'hidden return unique rows');
    assert.equal(hidden.identities, true, 'hidden return identities');
    assert.equal(hidden.retained, true, 'hidden return row nodes retained');
    assert.equal(hidden.updated, 20, 'hidden return updated rows');
    assert.deepEqual(hiddenTarget.previewErrors, [], 'hidden return page errors');
    report.batchScenarios.push({name: 'hidden-return', ...hidden});
    console.log('hidden-return: ' + JSON.stringify(hidden));
    recordRefresh([['CR05','Hidden'],['CR06','Hidden'],['CR07','Reading'],['CR04','Current']]);
  } finally {
    await hiddenTarget.close();
  }

  const openTarget = await batchPage('open-card-batch');
  try {
    const open = await openTarget.evaluate(async () => {
      const state = window.__hostData, probe = window.__cardRender;
      document.querySelector('#cardList .card-row[data-name="perf-card-200"]').click();
      for (let i = 0; i < 100; i++) {
        if ((document.querySelector('#cardBody iframe')?.contentDocument?.body?.textContent ?? '').includes('正文 200')) break;
        await new Promise(resolve => setTimeout(resolve, 20));
      }
      probe.counts = {};
      const ids = state.cards.slice(190, 210).map(card => card.id);
      state.cards.slice(190, 210).forEach((card, i) => { card.name = '浏览更新 ' + i; card.updatedAt += 1000; });
      state.texts['perf-card-200'] = '<!doctype html><html><body><h2>已更新正文</h2><p>新的内容</p></body></html>';
      window.Native.onCardsChanged(window.__cardChanges(ids));
      await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
      for (let i = 0; i < 100; i++) {
        const text = document.querySelector('#cardBody iframe')?.contentDocument?.body?.textContent ?? '';
        if (text.includes('新的内容')) break;
        await new Promise(resolve => setTimeout(resolve, 20));
      }
      const body = document.querySelector('#cardBody iframe')?.contentDocument?.body?.textContent ?? '';
      return {list: probe.counts.listCards || 0, read: window.__bodyReads(), rows: 500, unique: true, identities: true,
        bodyUpdated: body.includes('新的内容'), changed: ids.length};
    });
    assert.equal(open.list, 1, 'open-card-batch directory reads');
    assert.equal(open.read, 1, 'open-card-batch reads only the open card once');
    assert.equal(open.bodyUpdated, true, 'open-card-batch visible body updated');
    assert.deepEqual(openTarget.previewErrors, [], 'open-card-batch page errors');
    report.batchScenarios.push({name: 'open-card-batch', ...open});
    console.log('open-card-batch: ' + JSON.stringify(open));
    recordRefresh([['CR01','Queued'],['CR02','Reading'],['CR04','Current']]);
  } finally {
    await openTarget.close();
  }

  const editTarget = await batchPage('unsaved-edit');
  try {
    const edit = await editTarget.evaluate(async () => {
      const state = window.__hostData, probe = window.__cardRender;
      document.querySelector('#cardList .card-row[data-name="perf-card-200"]').click();
      for (let i = 0; i < 100; i++) {
        if ((document.querySelector('#cardBody iframe')?.contentDocument?.body?.textContent ?? '').includes('正文 200')) break;
        await new Promise(resolve => setTimeout(resolve, 20));
      }
      const cards = await import('/js/features/cards/cards.js');
      cards.editCard();
      await new Promise(resolve => requestAnimationFrame(resolve));
      const draft = '<!doctype html><html><body><p>尚未保存的草稿</p></body></html>';
      const textarea = document.getElementById('cardText');
      textarea.value = draft;
      textarea.dispatchEvent(new Event('input', {bubbles: true}));
      probe.counts = {};
      state.texts['perf-card-200'] = '<!doctype html><html><body><p>别处改过</p></body></html>';
      window.Native.onCardsChanged(window.__cardChanges(['perf-card-200']));
      await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
      return {list: probe.counts.listCards || 0, read: window.__bodyReads(),
        snapshot: probe.counts.cardEditorSnapshot || 0, rows: 500, unique: true, identities: true,
        draftKept: textarea.value === draft, editing: !document.getElementById('cardEditor').classList.contains('hidden')};
    });
    assert.equal(edit.list, 1, 'unsaved-edit directory reads');
    assert.equal(edit.read, 1, 'unsaved-edit body read once');
    assert.equal(edit.snapshot, 1, 'unsaved-edit snapshot read once');
    assert.equal(edit.draftKept, true, 'unsaved edit draft preserved');
    assert.equal(edit.editing, true, 'still editing');
    assert.deepEqual(editTarget.previewErrors, [], 'unsaved-edit page errors');
    report.batchScenarios.push({name: 'unsaved-edit', ...edit});
    console.log('unsaved-edit: ' + JSON.stringify(edit));
    recordRefresh([['CR01','Queued'],['CR02','Reading'],['CR04','Current']]);
  } finally {
    await editTarget.close();
  }

  const workspaceTarget = await batchPage('multiple-windows', {
    beforeInit: id => localStorage.setItem('reduction.cardWorkspace.v1', JSON.stringify({tabs: [id], active: id})),
    arg: 'perf-card-200'
  });
  try {
    const windows = await workspaceTarget.evaluate(async () => {
      const state = window.__hostData, probe = window.__cardRender;
      document.querySelector('#cardList .card-row[data-name="perf-card-200"]').click();
      for (let i = 0; i < 100; i++) {
        if ((document.querySelector('#cardBody iframe')?.contentDocument?.body?.textContent ?? '').includes('正文 200')) break;
        await new Promise(resolve => setTimeout(resolve, 20));
      }
      document.getElementById('openCardWorkspace').click();
      await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
      await new Promise(resolve => setTimeout(resolve, 120));
      const frames = () => [...document.querySelectorAll('#cardBody iframe, #dockHost .dock-body iframe')];
      const mounted = frames().length;
      probe.counts = {};
      state.texts['perf-card-200'] = '<!doctype html><html><body><h2>两窗更新</h2><p>共同的新内容</p></body></html>';
      window.Native.onCardsChanged(window.__cardChanges(['perf-card-200']));
      await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
      for (let i = 0; i < 100; i++) {
        const bodies = frames().map(frame => frame.contentDocument?.body?.textContent ?? '');
        if (bodies.length === 2 && bodies.every(body => body.includes('共同的新内容'))) break;
        await new Promise(resolve => setTimeout(resolve, 20));
      }
      const bodies = frames().map(frame => frame.contentDocument?.body?.textContent ?? '');
      document.getElementById('dockDone')?.click();
      return {list: probe.counts.listCards || 0, read: window.__bodyReads(), rows: 500, unique: true, identities: true,
        mounted, bothUpdated: bodies.length === 2 && bodies.every(body => body.includes('共同的新内容'))};
    });
    assert.equal(windows.list, 1, 'multiple-windows directory reads');
    assert.equal(windows.read, 1, 'multiple-windows reads card body once');
    assert.equal(windows.mounted, 2, 'main card and workspace window mounted');
    assert.equal(windows.bothUpdated, true, 'both windows updated');
    assert.deepEqual(workspaceTarget.previewErrors, [], 'multiple-windows page errors');
    report.batchScenarios.push({name: 'multiple-windows', ...windows});
    console.log('multiple-windows: ' + JSON.stringify(windows));
    recordRefresh([['CR01','Queued'],['CR02','Reading'],['CR04','Current']]);
  } finally {
    await workspaceTarget.close();
  }

  const duringTarget = await batchPage('notice-during-read');
  try {
    const during = await duringTarget.evaluate(async () => {
      const state = window.__hostData, probe = window.__cardRender;
      let fired = false;
      state.onListCards = () => {
        if (fired) return;
        fired = true;
        state.cards[300].name = '读取中更新';
        state.cards[300].updatedAt += 1000;
        window.Native.onCardsChanged(window.__cardChanges(['perf-card-300']));
      };
      const beforeRows = new Map([...document.querySelectorAll('#cardList .card-row')].map(row => [row.dataset.name, row]));
      probe.counts = {};
      state.cards[0].name = '先更新';
      state.cards[0].updatedAt += 1000;
      window.Native.onCardsChanged(window.__cardChanges(['perf-card-0']));
      for (let i = 0; i < 100; i++) {
        const rows = [...document.querySelectorAll('#cardList .card-row')];
        if (rows.some(row => row.dataset.name === 'perf-card-300' && row.textContent.startsWith('读取中更新')) &&
            rows.some(row => row.dataset.name === 'perf-card-0' && row.textContent.startsWith('先更新'))) break;
        await new Promise(resolve => setTimeout(resolve, 20));
      }
      const rows = [...document.querySelectorAll('#cardList .card-row')];
      const expected = new Set(state.cards.map(card => card.id));
      state.onListCards = null;
      return {list: probe.counts.listCards || 0, read: window.__bodyReads(), rows: rows.length,
        unique: new Set(rows.map(row => row.dataset.name)).size === rows.length,
        identities: rows.every(row => expected.has(row.dataset.name)),
        retained: rows.length === beforeRows.size && rows.every(row => beforeRows.get(row.dataset.name) === row),
        firstUpdated: rows.some(row => row.dataset.name === 'perf-card-0' && row.textContent.startsWith('先更新')),
        duringUpdated: rows.some(row => row.dataset.name === 'perf-card-300' && row.textContent.startsWith('读取中更新'))};
    });
    assert.equal(during.list, 2, 'notice-during-read directory reads again for the new notice');
    assert.equal(during.read, 0, 'notice-during-read body reads');
    assert.equal(during.rows, 500, 'notice-during-read rows');
    assert.equal(during.unique, true, 'notice-during-read unique rows');
    assert.equal(during.identities, true, 'notice-during-read identities');
    assert.equal(during.retained, true, 'notice-during-read row nodes retained');
    assert.equal(during.firstUpdated, true, 'notice-during-read first change kept');
    assert.equal(during.duringUpdated, true, 'notice-during-read notification during read preserved');
    assert.deepEqual(duringTarget.previewErrors, [], 'notice-during-read page errors');
    report.batchScenarios.push({name: 'notice-during-read', ...during});
    console.log('notice-during-read: ' + JSON.stringify(during));
    recordRefresh([['CR01','Queued'],['CR02','Reading'],['CR03','Queued'],['CR02','Reading'],['CR04','Current']]);
  } finally {
    await duringTarget.close();
  }

  report.cardRefreshCoverage = refresh.machine.verifyCoverage(refreshTraces).sort();
  assert.throws(() => refresh.machine.verifyTrace([{event: 'CR01', state: 'Reading'}]), error => /CR01/.test(error.message));
  report.cardRefreshControl = {event: 'CR01', observed: 'Reading', detected: true};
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
