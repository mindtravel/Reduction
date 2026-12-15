import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {createHash} from 'node:crypto';
import {fileURLToPath} from 'node:url';
import {openPreview, previewTaskActivity} from '../../../support/browser/browser-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';
import {PERFORMANCE_BUDGETS} from '../../../support/performance/budgets.mjs';

const root = fileURLToPath(new URL('../../../../../', import.meta.url));
const desktopCss = path.join(root, 'app/desktop-host/resources/desktop.css');
const budgets = PERFORMANCE_BUDGETS.P13;
const args = process.argv.slice(2);
let destination = null;
while (args.length) {
  const arg = args.shift();
  if (arg === '--output' && args.length) destination = path.resolve(args.shift());
  else if (!arg.startsWith('--') && !destination) destination = path.resolve(arg);
  else throw new Error('Usage: node resize-panes-performance.mjs [--output <directory>]');
}
const output = destination || await fs.mkdtemp(path.join(os.tmpdir(), 'reduction-resize-panes-'));
await fs.mkdir(output, {recursive: true});
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
const steps = 20;
const messages = 100;
const cardsCount = 300;
const cardParagraphs = 120;
const report = {schema: 2, producer: 'browser', status: 'measured', gateStatus: 'failed', cases: [],
  failures: [], details: {workload: {messages, cards: cardsCount, cardParagraphs, steps, toggles: 2, pdfPages: 2}}, budgets};

function installProbe() {
  const probe = window.__resizeProbe = {
    armed: false, counts: {}, calls: [], activity: 0, lastActivityAt: 0,
    nativeRaf: window.requestAnimationFrame.bind(window), longTasks: [], bridgeCounts: {}, longTaskObserver: null
  };
  const note = (kind, name, started, ended) => {
    if (!probe.armed) return;
    const key = kind + ':' + name;
    probe.counts[key] = (probe.counts[key] ?? 0) + 1;
    probe.calls.push({kind, name, at: started, ms: ended - started});
    probe.activity++;
    probe.lastActivityAt = Math.max(probe.lastActivityAt, ended);
  };
  probe.reset = () => {
    probe.counts = {}; probe.calls = []; probe.activity = 0; probe.lastActivityAt = 0;
    probe.longTasks = []; probe.bridgeCounts = {};
  };
  probe.collectLong = entries => {
    for (const entry of entries) if (probe.armed) probe.longTasks.push({at: entry.startTime, ms: entry.duration});
  };
  if (PerformanceObserver.supportedEntryTypes.includes('longtask')) {
    probe.longTaskObserver = new PerformanceObserver(list => probe.collectLong(list.getEntries()));
    probe.longTaskObserver.observe({type: 'longtask', buffered: true});
  }
  probe.longTasksSupported = Boolean(probe.longTaskObserver);

  const nativeAdd = EventTarget.prototype.addEventListener;
  const nativeRemove = EventTarget.prototype.removeEventListener;
  const wrapped = new WeakMap();
  let anonymous = 0;
  const wrap = (target, type, listener) => {
    let byType = wrapped.get(target);
    if (!byType) wrapped.set(target, byType = new Map());
    let byListener = byType.get(type);
    if (!byListener) byType.set(type, byListener = new Map());
    if (byListener.has(listener)) return byListener.get(listener);
    const label = (typeof listener === 'function' ? listener.name : listener.handleEvent?.name) || 'anonymous' + (++anonymous);
    const wrapper = function(event) {
      if (!probe.armed) return typeof listener === 'function' ? listener.call(this, event) : listener.handleEvent(event);
      const started = performance.now();
      try { return typeof listener === 'function' ? listener.call(this, event) : listener.handleEvent(event); }
      finally { note('event', type + ':' + label, started, performance.now()); }
    };
    byListener.set(listener, wrapper);
    return wrapper;
  };
  const relevantTypes = new Set(['resize', 'orientationchange', 'pageshow', 'fullscreenchange', 'visibilitychange']);
  EventTarget.prototype.addEventListener = function(type, listener, options) {
    const relevantTarget = this === window || this === document || this === window.visualViewport ||
      (typeof MediaQueryList !== 'undefined' && this instanceof MediaQueryList);
    const isQueryChange = type === 'change' && typeof MediaQueryList !== 'undefined' && this instanceof MediaQueryList;
    const isViewportScroll = type === 'scroll' && this === window.visualViewport;
    if (listener && relevantTarget && ((relevantTypes.has(type)) || isQueryChange || isViewportScroll)) {
      return nativeAdd.call(this, type, wrap(this, type, listener), options);
    }
    return nativeAdd.call(this, type, listener, options);
  };
  EventTarget.prototype.removeEventListener = function(type, listener, options) {
    const wrapper = wrapped.get(this)?.get(type)?.get(listener);
    return nativeRemove.call(this, type, wrapper || listener, options);
  };

  const labels = new WeakMap();
  const NativeObserver = window.ResizeObserver;
  if (NativeObserver) {
    let index = 0;
    window.ResizeObserver = class extends NativeObserver {
      constructor(callback) {
        const id = ++index;
        super((entries, observer) => {
          if (!probe.armed) return callback(entries, observer);
          const started = performance.now();
          try { return callback(entries, observer); }
          finally { note('observer', 'ResizeObserver#' + id + '[' + (labels.get(this) || []).join(',') + ']', started, performance.now()); }
        });
        this.__resizeProbeId = id;
      }
      observe(target, options) {
        const list = labels.get(this) ? [...labels.get(this)] : [];
        const label = target === document?.getElementById?.('textInput') ? 'textInput'
          : target === document?.getElementById?.('dockHost') ? 'dockHost'
          : target?.id ? '#' + target.id
          : target?.className ? '.' + String(target.className).split(/\s+/)[0]
          : target?.nodeName || 'node';
        if (!list.includes(label)) list.push(label);
        labels.set(this, list);
        return super.observe(target, options);
      }
    };
  }

  const nativeSetTimeout = window.setTimeout;
  window.setTimeout = function(callback, delay, ...rest) {
    if (typeof callback !== 'function') return nativeSetTimeout.call(window, callback, delay, ...rest);
    const label = callback.name || 'anonymous';
    return nativeSetTimeout.call(window, function(...runArgs) {
      if (!probe.armed) return callback(...runArgs);
      const started = performance.now();
      try { return callback(...runArgs); }
      finally { note('timer', String(delay) + ':' + label, started, performance.now()); }
    }, delay, ...rest);
  };

  const nativeSetProperty = CSSStyleDeclaration.prototype.setProperty;
  CSSStyleDeclaration.prototype.setProperty = function(name, value, priority) {
    if (probe.armed && name === '--usable-height') {
      const started = performance.now();
      try { return nativeSetProperty.call(this, name, value, priority); }
      finally { note('style', name, started, performance.now()); }
    }
    return nativeSetProperty.call(this, name, value, priority);
  };
}

function installHost({settings, history, cards, texts, activity, pdfBase64, slowAck = 0}) {
  installProbe();
  if (slowAck) {
    window.__slowAckCheck = {pages:[], acks:[], order:[], active:0, maxActive:0, activeAtResize:0,
      armed:false, started:0, resizeAt:null, laidoutAt:null, pane:0, rows:0};
    window.addEventListener('resize', () => {
      const check = window.__slowAckCheck;
      if (!check.armed || check.resizeAt !== null) return;
      check.resizeAt = performance.now();
      check.activeAtResize = check.active;
      requestAnimationFrame(() => requestAnimationFrame(() => {
        check.laidoutAt = performance.now();
        check.pane = Math.round(document.getElementById('streamPage')?.getBoundingClientRect().width || 0);
        check.rows = document.querySelectorAll('#messages .msg-row').length;
      }));
    });
  }
  const snapshotFor = id => {
    const card = cards.find(item => item.id === id);
    return card ? JSON.stringify({cardId:id, path:card.name, revision:'a'.repeat(64), scope:'a'.repeat(64), content:texts[id] ?? ''}) : '';
  };
  const rawHost = {
    loadSettings: () => JSON.stringify(settings),
    loadHistory: () => JSON.stringify(history),
    listCards: () => JSON.stringify(cards),
    cardSourceShortcuts: () => '[]',
    cardExportFormats: () => JSON.stringify([{format: 'pdf', label: 'PDF'}, {format: 'png', label: '图片'}]),
    readCard: id => texts[id] ?? '',
    readCardForPhone: id => snapshotFor(id),
    floatingCard: () => '',
    memoView: () => JSON.stringify({today: [], future: [], undated: [], reminders: null}),
    agentActivity: () => activity,
    chatPageState: raw => {
      if (slowAck) {
        const check = window.__slowAckCheck;
        check.pages.push(JSON.parse(raw));
        check.order.push('page');
      }
      return true;
    },
    acknowledgeChatRender: raw => {
      if (!slowAck) return true;
      const check = window.__slowAckCheck;
      check.acks.push(JSON.parse(raw));
      check.order.push('ack');
      check.active++;
      check.maxActive = Math.max(check.maxActive, check.active);
      const delay = check.acks.length === 1 ? 200 : slowAck;
      return new Promise(resolve => setTimeout(() => { check.active--; resolve(true); }, delay));
    },
    recordChatDraft: () => true,
    clearHistory: () => true,
    voiceState: () => JSON.stringify({state: 'IDLE'}),
    hasMicPermission: () => true,
    requestMicPermission: () => {},
    pcState: () => 'connected',
    pcConnected: () => true,
    pcLibraryStatus: () => JSON.stringify({state: 'synced'}),
    pcLibraryState: () => 'synced',
    pcConnectionStatus: () => JSON.stringify({state: 'connected', transport: 'ssh', sshConnected: true, generation: 1, checkedAt: Date.now(), validForMs: 60000}),
    updateState: () => 'idle',
    updateVersion: () => '',
    installedModelProviders: () => '[]',
    getAppInfo: () => 'Isolated resize performance fixture',
    publicCardPrivacy: () => 'redact-private',
    copyText: () => {},
    vibrate: () => {},
    speak: () => {},
    stopSpeaking: () => {},
    submitText: () => false,
    submitVoice: () => false,
    submitPictures: () => false,
    cardWriteScope: () => 'a'.repeat(64),
    stageCardAttachment: () => 'a'.repeat(32),
    releaseCardAttachment: () => true,
    cardEditorSnapshot: id => snapshotFor(id),
    submitCardWrite: () => JSON.stringify({status: 'rejected'}),
    resolveCardLink: reference => cards.find(card => card.name === reference || card.id === reference)?.id ?? '',
    canShareCard: () => false,
    setPointerContext: () => {},
    setWakeWordEnabled: () => true,
    mikaPhoneSettings: () => '{"enabled":false,"configured":false,"baseUrl":""}',
    saveSettings: raw => { const request = JSON.parse(raw); return JSON.stringify({version: 1, ok: true, settings: request.settings ?? request}); }
  };
  window.Android = new Proxy({}, {
    get(_, method) {
      if (typeof method !== 'string' || !(method in rawHost)) return undefined;
      return (...methodArgs) => {
        const probe = window.__resizeProbe;
        if (!probe.armed) return rawHost[method](...methodArgs);
        const started = performance.now();
        try { return rawHost[method](...methodArgs); }
        finally {
          const ended = performance.now();
          probe.bridgeCounts[method] = (probe.bridgeCounts[method] ?? 0) + 1;
          probe.activity++;
          probe.lastActivityAt = Math.max(probe.lastActivityAt, ended);
        }
      };
    }
  });
  const nativeFetch = window.fetch.bind(window);
  window.fetch = async (input, init) => {
    const url = new URL(typeof input === 'string' ? input : input.url, location.href);
    if (url.pathname.startsWith('/card-media/file/')) {
      const bytes = Uint8Array.from(atob(pdfBase64), character => character.charCodeAt(0));
      return new Response(bytes, {status: 200, headers: {'Content-Type': 'application/pdf'}});
    }
    if (url.pathname === '/chief/directory') return new Response(JSON.stringify({protocol: 'superagent-workspace-v1', workspaces: []}), {status: 200, headers: {'Content-Type': 'application/json'}});
    if (url.pathname.startsWith('/chief/')) return new Response('{}', {status: 200, headers: {'Content-Type': 'application/json'}});
    if (url.pathname === '/task-harness' || url.pathname === '/tool-plugins') return new Response(JSON.stringify({plugins: [], providers: []}), {status: 200, headers: {'Content-Type': 'application/json'}});
    return nativeFetch(input, init);
  };
  const markDesktop = () => {
    if (!document.documentElement) return false;
    document.documentElement.classList.add('desktop-client');
    return true;
  };
  if (!markDesktop()) {
    const observer = new MutationObserver(() => { if (markDesktop()) observer.disconnect(); });
    observer.observe(document, {childList: true});
  }
  try { localStorage.setItem('reduction.skin', 'white_minimal'); localStorage.setItem('reduction.lang', 'zh'); } catch {}
}

const history = Array.from({length: messages}, (_, index) => ({
  id: 'resize-msg-' + index, at: index + 1, role: index % 2 ? 'assistant' : 'user',
  content: index % 2 ? ('## 回答 ' + index + '\n\n' + '合成回答正文。'.repeat(20)) : ('问题 ' + index + '：' + '合成问题内容。'.repeat(5))
}));
const cards = Array.from({length: cardsCount}, (_, index) => ({
  id: 'resize-card-' + index, name: '性能卡 ' + String(index).padStart(4, '0'), purpose: '合成用途',
  chars: 200, updatedAt: index + 1, locked: false, prompt: false
}));
const longCardId = 'resize-long';
const pdfCardId = 'resize-pdf';
cards.unshift({id: longCardId, name: '长卡 测试', purpose: '长卡', chars: 80000, updatedAt: 9999, locked: false, prompt: false});
cards.unshift({id: pdfCardId, name: 'PDF 卡片', purpose: 'PDF', chars: 5000, updatedAt: 10000, locked: false, prompt: false});
const paragraphs = Array.from({length: cardParagraphs}, (_, index) => `<h2>段落 ${index}</h2><p>长卡片正文内容 ${index}，用于测试布局与滚动位置保持。</p>`).join('');
const tableRows = Array.from({length: 20}, (_, index) => `<tr><td>行 ${index}</td><td>数值 ${index * 7}</td><td>说明文字 ${index}</td></tr>`).join('');
const longText = `<!doctype html><html><body><h1>长卡标题</h1>${paragraphs}<table><thead><tr><th>项目</th><th>值</th><th>备注</th></tr></thead><tbody>${tableRows}</tbody></table><card-private><p>私密内容</p></card-private><p>尾部内容</p></body></html>`;
const pdfText = `<!doctype html><html><body><h1>PDF 卡片</h1><p>正文前说明。</p><section data-pdf-group="g"><p data-pdf-version><a data-asset="a_${'b'.repeat(32)}">原文</a></p></section><p>正文后说明。</p></body></html>`;
const texts = {[longCardId]: longText, [pdfCardId]: pdfText};
const prefix = 'resize-panes';

const preview = await openPreview();
const checks = [];
const addCheck = (name, passed, actual, expected) => checks.push({name, passed: Boolean(passed), actual, expected});

function metricCount(value, stimulusCount, extra = {}) {
  return {unit: 'count', observationStatus: 'observed', sampleCount: 1, observedValue: value,
    evidence: {probeActive: true, stimulusCount, ...extra}};
}
function metricMs(value, stimulusCount, extra = {}) {
  return {unit: 'ms', observationStatus: 'observed', sampleCount: 1, samples: [value],
    evidence: {probeActive: true, stimulusCount, ...extra}};
}
function analyzeTrace(bytes) {
  const data = JSON.parse(typeof bytes === 'string' ? bytes : Buffer.from(bytes).toString());
  const rows = data.traceEvents ?? [];
  const marks = rows.filter(row => row.name?.startsWith(prefix + ':'));
  const start = marks.find(row => row.name === prefix + ':phase-start');
  const end = marks.findLast(row => row.name === prefix + ':phase-end');
  if (!start || !end) throw new Error('Trace lacks phase marks');
  const thread = rows.filter(row => row.pid === start.pid && row.tid === start.tid);
  const inPhase = row => row.ts >= start.ts && row.ts <= end.ts;
  const layouts = thread.filter(row => row.ph === 'X' && Number.isFinite(row.dur) && inPhase(row) && row.name === 'Layout');
  const styles = thread.filter(row => row.ph === 'X' && Number.isFinite(row.dur) && inPhase(row) && row.name === 'UpdateLayoutTree');
  const tasks = thread.filter(row => row.ph === 'X' && Number.isFinite(row.dur) && inPhase(row) && /^(RunTask|ThreadControllerImpl::RunTask)$/.test(row.name))
    .map(row => ({at: Math.max(row.ts, start.ts), ms: (Math.min(row.ts + row.dur, end.ts) - Math.max(row.ts, start.ts)) / 1000}))
    .filter(row => row.ms >= 0);
  const longTasks = tasks.filter(row => row.ms >= 50);
  return {
    layoutCount: layouts.length, layoutMs: layouts.reduce((sum, row) => sum + row.dur, 0) / 1000,
    styleCount: styles.length, styleMs: styles.reduce((sum, row) => sum + row.dur, 0) / 1000,
    layoutRecalcs: layouts.length + styles.length,
    maxTaskMs: tasks.reduce((best, row) => Math.max(best, row.ms), 0),
    longTaskMs: longTasks.reduce((sum, row) => sum + row.ms, 0),
    longTaskCount: longTasks.length
  };
}

try {
  const page = await preview.newPage();
  page.setDefaultTimeout(20000);
  await page.setViewport({width: 1050, height: 780, deviceScaleFactor: 1});
  const helper = await preview.newPage();
  await helper.setContent('<p>First page PDF fixture</p><p style="break-before:page">Second page PDF fixture</p>');
  const pdfBase64 = Buffer.from(await helper.pdf({format: 'A4'})).toString('base64');
  await helper.close();
  await page.evaluateOnNewDocument(`globalThis.installProbe = ${installProbe.toString()}; (${installHost.toString()})(${JSON.stringify({settings: previewSettings(), history, cards, texts, activity: previewTaskActivity(), pdfBase64})});`);
  await page.goto(preview.origin + '/?capture=1', {waitUntil: 'load'});
  await page.addStyleTag({path: desktopCss});
  await page.waitForSelector('#splash', {hidden: true});
  await page.waitForFunction(count => document.querySelectorAll('#messages .msg-row').length === count, {}, messages);
  await page.waitForFunction(count => document.querySelectorAll('#cardList .card-row').length === count, {}, cards.length);
  if (!await page.$eval('#textInput', node => node.checkVisibility())) await page.click('#micBtn');
  await page.waitForSelector('#textInput', {visible: true});
  await page.$eval('#textInput', node => {
    node.value = '切换前草稿';
    node.dispatchEvent(new InputEvent('input', {bubbles: true, inputType: 'insertFromPaste', data: node.value}));
  });
  const openCard = async id => {
    if (!await page.$eval(`#cardList .card-row[data-name="${id}"]`, node => node.checkVisibility()).catch(() => false)) {
      await page.evaluate(() => { const ui = document.getElementById('tabCards'); if (ui) ui.click(); });
    }
    await page.evaluate(cardId => {
      const row = [...document.querySelectorAll('#cardList .card-row')].find(node => node.dataset.name === cardId);
      if (!row) throw new Error('card row missing: ' + cardId);
      row.click();
    }, id);
    await page.waitForFunction(cardId => {
      const frame = document.querySelector('#cardBody iframe');
      return frame?.cardReady && frame.cardName === cardId;
    }, {}, id);
    await sleep(250);
  };
  const waitStable = () => page.evaluate(async () => {
    const probe = window.__resizeProbe;
    const nativeRaf = probe.nativeRaf;
    const started = performance.now();
    let quiet = 0;
    while (true) {
      await new Promise(resolve => nativeRaf(resolve));
      quiet++;
      if (performance.now() - Math.max(probe.lastActivityAt, 0) >= 140 && quiet >= 2) break;
      if (performance.now() - started > 5000) break;
      if (quiet > 600) break;
    }
    return performance.now();
  });
  async function measure(name, facet, workload, body) {
    await page.evaluate(() => window.__resizeProbe.reset());
    await page.tracing.start({categories: ['devtools.timeline', 'toplevel', 'blink.user_timing'], screenshots: false});
    await page.evaluate(p => { window.__resizeProbe.armed = true; performance.mark(p + ':phase-start'); }, prefix);
    const started = await page.evaluate(() => performance.now());
    const intermediate = await body();
    const stableAt = await waitStable();
    await page.evaluate(p => { window.__resizeProbe.armed = false; performance.mark(p + ':phase-end'); }, prefix);
    const raw = await page.evaluate(() => {
      const probe = window.__resizeProbe;
      if (probe.longTaskObserver) probe.collectLong(probe.longTaskObserver.takeRecords());
      return {counts: probe.counts, calls: probe.calls, bridgeCounts: probe.bridgeCounts,
        longTasks: probe.longTasks, longTasksSupported: probe.longTasksSupported, lastActivityAt: probe.lastActivityAt};
    });
    const trace = await page.tracing.stop();
    const timing = analyzeTrace(trace);
    const handlerCalls = Object.entries(raw.counts).filter(([key]) => key.startsWith('event:resize:')).reduce((sum, [, value]) => sum + value, 0);
    const viewportFitCalls = raw.counts['style:--usable-height'] ?? 0;
    const chatPageStateCalls = raw.bridgeCounts.chatPageState ?? 0;
    const stimulus = facet === 'toggle' ? workload.toggles : workload.steps;
    const extraEvidence = {handlerCounts: raw.counts, bridgeCounts: raw.bridgeCounts};
    const caseRow = {
      id: 'P13', producer: 'browser', facet, name, workload,
      correctness: {checks: []},
      metrics: {
        handlerCalls: metricCount(handlerCalls, stimulus, extraEvidence),
        viewportFitCalls: metricCount(viewportFitCalls, stimulus, extraEvidence),
        chatPageStateCalls: metricCount(chatPageStateCalls, stimulus, extraEvidence),
        layoutCount: metricCount(timing.layoutCount, stimulus, extraEvidence),
        layoutRecalcs: metricCount(timing.layoutRecalcs, stimulus, extraEvidence),
        maxTaskMs: metricMs(timing.maxTaskMs, stimulus, extraEvidence),
        longTaskMs: metricMs(timing.longTaskMs, stimulus, extraEvidence)
      }
    };
    report.details[name] = {facet, workload, stableMs: stableAt - started, handlerCalls, viewportFitCalls,
      chatPageStateCalls, handlerCounts: raw.counts, bridgeCounts: raw.bridgeCounts, timing,
      longTasksObserved: raw.longTasks, intermediate};
    report.cases.push(caseRow);
    return {caseRow, raw, timing, intermediate};
  }

  await page.evaluate(async () => { const ui = await import('/js/ui/ui.js'); ui.setPaneChoice('split'); });
  await sleep(250);
  await page.evaluate(cardId => localStorage.setItem('reduction.cardScroll.' + cardId, '400'), longCardId);
  await openCard(longCardId);
  const setCardScroll = async top => page.evaluate(async top => {
    const frame = document.querySelector('#cardBody iframe');
    window.__resizeCardFrame = frame;
    const doc = frame.contentDocument;
    doc.scrollingElement.scrollTop = top;
    await new Promise(resolve => setTimeout(resolve, 60));
    return {scrollTop: doc.scrollingElement.scrollTop, draft: document.getElementById('textInput').value};
  }, top);
  const initialFrame = await setCardScroll(400);
  const resizeResult = await measure('resize-long-card', 'resize', {steps, messages, cards: cardsCount, cardParagraphs}, async () => {
    const sequence = [];
    for (let index = 1; index <= steps / 2; index++) {
      sequence.push({width: Math.round(1050 + (1920 - 1050) * index / (steps / 2)), height: Math.round(780 + (1080 - 780) * index / (steps / 2))});
    }
    for (let index = steps / 2 - 1; index >= 0; index--) {
      sequence.push({width: Math.round(1050 + (1920 - 1050) * index / (steps / 2)), height: Math.round(780 + (1080 - 780) * index / (steps / 2))});
    }
    for (const step of sequence) {
      await page.setViewport({...step, deviceScaleFactor: 1});
      await sleep(16);
    }
    return {};
  });
  const afterResize = await page.evaluate(() => {
    const frame = document.querySelector('#cardBody iframe');
    return {sameFrame: frame === window.__resizeCardFrame, scrollTop: frame?.contentDocument?.scrollingElement?.scrollTop,
      draft: document.getElementById('textInput').value, panes: document.querySelector('.app').className,
      cardName: frame?.cardName};
  });
  addCheck('resize keeps the open card, its frame, scroll position, draft and split layout',
    afterResize.sameFrame && afterResize.cardName === longCardId && afterResize.scrollTop === initialFrame.scrollTop &&
    afterResize.draft === initialFrame.draft && afterResize.panes.includes('panes-split'),
    afterResize, {sameFrame: true, scrollTop: initialFrame.scrollTop, draft: initialFrame.draft, panes: 'panes-split'});
  resizeResult.caseRow.correctness.checks.push(...checks.slice(-1));

  await page.setViewport({width: 1050, height: 780, deviceScaleFactor: 1});
  await page.evaluate(async () => { const ui = await import('/js/ui/ui.js'); ui.setPaneChoice('single'); });
  await sleep(250);
  if (await page.$eval('#cardPage', node => node.classList.contains('hidden'))) {
    await page.evaluate(async () => { const ui = await import('/js/ui/ui.js'); ui.showPage('cards'); });
    await sleep(150);
  }
  const beforeToggle = await setCardScroll(400);
  const toggleResult = await measure('toggle-long-card', 'toggle', {toggles: 2, messages, cards: cardsCount, cardParagraphs}, async () => {
    await page.click('#paneToggle');
    await sleep(120);
    const split = await page.evaluate(() => ({panes: document.querySelector('.app').className,
      stored: localStorage.getItem('reduction.desktopPanes')}));
    await page.click('#paneToggle');
    return {split};
  });
  const afterToggle = await page.evaluate(() => {
    const frame = document.querySelector('#cardBody iframe');
    return {sameFrame: frame === window.__resizeCardFrame, scrollTop: frame?.contentDocument?.scrollingElement?.scrollTop,
      draft: document.getElementById('textInput').value, panes: document.querySelector('.app').className,
      stored: localStorage.getItem('reduction.desktopPanes'), cardOpen: !document.getElementById('cardPage').classList.contains('hidden')};
  });
  toggleResult.caseRow.correctness.checks.push(
    {name: 'First click opens split layout and remembers the choice', passed: toggleResult.intermediate.split.panes.includes('panes-split') && toggleResult.intermediate.split.stored === 'split', actual: toggleResult.intermediate.split, expected: {panes: 'panes-split', stored: 'split'}},
    {name: 'Second click returns to single layout and remembers the choice', passed: afterToggle.panes.includes('panes-single') && afterToggle.stored === 'single', actual: afterToggle, expected: {panes: 'panes-single', stored: 'single'}},
    {name: 'Toggle keeps the open card frame, scroll position and draft', passed: afterToggle.sameFrame && afterToggle.cardOpen && afterToggle.scrollTop === beforeToggle.scrollTop && afterToggle.draft === beforeToggle.draft, actual: afterToggle, expected: {sameFrame: true, scrollTop: beforeToggle.scrollTop, draft: beforeToggle.draft, cardOpen: true}}
  );
  checks.push(...toggleResult.caseRow.correctness.checks);

  await page.evaluate(() => { document.getElementById('cardBackToDirectory').click(); });
  await sleep(150);
  await openCard(pdfCardId);
  await page.waitForFunction(cardId => {
    const frame = document.querySelector('#cardBody iframe');
    if (!frame?.cardReady || frame.cardName !== cardId) return false;
    const doc = frame.contentDocument;
    return Boolean(doc?.querySelector('.card-inline-pdf') && doc.querySelector('.pdf-page-image') && doc.querySelectorAll('.pdf-page').length >= 2);
  }, {}, pdfCardId);
  await page.evaluate(async () => { const ui = await import('/js/ui/ui.js'); ui.setPaneChoice('split'); });
  await sleep(250);
  const pdfResult = await measure('resize-pdf-card', 'resize-pdf', {steps, messages, cards: cardsCount, cardParagraphs, pdfPages: 2}, async () => {
    const sequence = [];
    for (let index = 1; index <= steps / 2; index++) {
      sequence.push({width: Math.round(1050 + (1920 - 1050) * index / (steps / 2)), height: Math.round(780 + (1080 - 780) * index / (steps / 2))});
    }
    for (let index = steps / 2 - 1; index >= 0; index--) {
      sequence.push({width: Math.round(1050 + (1920 - 1050) * index / (steps / 2)), height: Math.round(780 + (1080 - 780) * index / (steps / 2))});
    }
    for (const step of sequence) {
      await page.setViewport({...step, deviceScaleFactor: 1});
      await sleep(16);
    }
    return {};
  });
  const pdfState = await page.evaluate(() => {
    const frame = document.querySelector('#cardBody iframe');
    const doc = frame?.contentDocument;
    return {cardName: frame?.cardName, reader: Boolean(doc?.querySelector('.card-inline-pdf')),
      pages: doc?.querySelectorAll('.pdf-page').length ?? 0,
      image: Boolean(doc?.querySelector('.pdf-page-image'))};
  });
  pdfResult.caseRow.correctness.checks.push(
    {name: 'PDF reader remains open with both pages after resizing', passed: pdfState.cardName === pdfCardId && pdfState.reader && pdfState.image && pdfState.pages >= 2, actual: pdfState, expected: {cardName: pdfCardId, reader: true, image: true, pages: '>=2'}}
  );
  checks.push(...pdfResult.caseRow.correctness.checks);

  await page.setViewport({width: 1050, height: 780, deviceScaleFactor: 1});
  await page.evaluate(async () => { const ui = await import('/js/ui/ui.js'); ui.setPaneChoice('single'); });
  await sleep(200);
  await page.evaluate(() => { document.getElementById('cardBackToDirectory').click(); });
  await sleep(150);
  await openCard(longCardId);
  await page.evaluate(async () => {
    const cards = await import('/js/features/cards/cards.js');
    cards.editCard();
  });
  await page.waitForFunction(() => !document.getElementById('cardEditor').classList.contains('hidden'), {timeout: 5000});
  await page.$eval('#cardText', node => {
    node.value += '\n编辑中的草稿';
    node.dispatchEvent(new Event('input', {bubbles: true}));
  });
  await page.click('#paneToggle');
  await sleep(120);
  await page.click('#paneToggle');
  await sleep(160);
  const draftState = await page.evaluate(async () => {
    const {state} = await import('/js/core/state.js');
    return {
      editorVisible: !document.getElementById('cardEditor').classList.contains('hidden'),
      draft: document.getElementById('cardText').value.includes('编辑中的草稿'),
      cardName: state.cardName
    };
  });
  addCheck('Card editing draft survives switching panes back and forth', draftState.editorVisible && draftState.draft && draftState.cardName === longCardId, draftState, {editorVisible: true, draft: true, cardName: longCardId});
  toggleResult.caseRow.correctness.checks.push(checks.at(-1));
  addCheck('No page errors during resize, pane switching and PDF reading', page.previewErrors.length === 0, page.previewErrors, []);
  toggleResult.caseRow.correctness.checks.push(checks.at(-1));

  const slowMessages = Array.from({length:70}, (_, index) => {
    const content = '慢确认历史 ' + index + ' ' + 'abcdef '.repeat(40);
    return {id:'slow-ack-' + index, at:index + 1, role:index % 2 ? 'assistant' : 'user', content,
      diagnostic:{conversationId:'slow-ack', originMessageId:'slow-origin-' + index,
        contentDigest:createHash('sha256').update(content,'utf8').digest('hex')}};
  });
  const slowPage = await preview.newPage();
  try {
    await slowPage.setViewport({width:675, height:750, deviceScaleFactor:1});
    await slowPage.evaluateOnNewDocument(`globalThis.installProbe = ${installProbe.toString()}; (${installHost.toString()})(${JSON.stringify({settings:previewSettings(), history:slowMessages, cards:[], texts:{}, activity:previewTaskActivity(), pdfBase64:'', slowAck:25})});`);
    await slowPage.goto(preview.origin + '/?capture=1', {waitUntil:'load'});
    await slowPage.addStyleTag({path:desktopCss});
    await slowPage.waitForFunction(count => document.querySelectorAll('#messages .msg-row').length === count, {}, slowMessages.length);
    await slowPage.waitForFunction(() => window.__slowAckCheck.acks.length >= 1 && window.__slowAckCheck.active >= 1);
    await slowPage.evaluate(() => { const check = window.__slowAckCheck; check.armed = true; check.started = performance.now(); });
    await slowPage.setViewport({width:1350, height:750, deviceScaleFactor:1});
    await slowPage.waitForFunction(() => window.__slowAckCheck.laidoutAt !== null);
    await slowPage.waitForFunction(count => window.__slowAckCheck.acks.length === count, {timeout:15000}, slowMessages.length);
    await slowPage.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
    const slowResult = await slowPage.evaluate(() => {
      const check = window.__slowAckCheck;
      return {layoutMs:check.laidoutAt - check.started, resizeDelayMs:check.resizeAt - check.started,
        resizeAt:check.resizeAt, laidoutAt:check.laidoutAt, pane:check.pane, rows:check.rows,
        acks:check.acks.length, uniqueAcks:new Set(check.acks.map(row => row.messageId)).size,
        maxActive:check.maxActive, activeAtResize:check.activeAtResize, order:check.order.slice(0,2), pages:check.pages.length};
    });
    addCheck('A slow asynchronous render acknowledgement keeps resize responsive and acknowledges every history message once',
      slowResult.layoutMs <= 200 && slowResult.resizeAt !== null && slowResult.pane === 1348 &&
      slowResult.rows === 70 && slowResult.acks === 70 && slowResult.uniqueAcks === 70 && slowResult.maxActive <= 1 &&
      slowResult.activeAtResize >= 1 && slowResult.order[0] === 'page' && slowResult.order[1] === 'ack' && slowResult.pages >= 1,
      slowResult, {layoutMs:'<=200', pane:1348, rows:70, acks:70, uniqueAcks:70, maxActive:1, activeAtResize:'>=1', order:['page','ack']});
    report.details.slowAck = slowResult;
  } finally { await slowPage.close(); }

  for (const row of report.cases) {
    if (row.correctness.checks.some(check => !check.passed)) report.failures.push(row.name + ': correctness checks failed');
  }
  for (const check of checks) {
    if (!check.passed && !report.failures.includes('correctness failed: ' + check.name)) {
      report.failures.push('correctness failed: ' + check.name);
    }
  }
  const limitError = (name, metric, actual, limit, operator) => {
    const ok = operator === '<=' ? actual <= limit : operator === '<' ? actual < limit : actual === limit;
    if (!ok) report.failures.push(name + ': ' + metric + ' ' + actual + ' must be ' + operator + ' ' + limit);
  };
  for (const row of report.cases) {
    const metrics = row.metrics;
    const value = key => metrics[key].samples ? metrics[key].samples[0] : metrics[key].observedValue;
    if (row.facet === 'toggle') {
      limitError(row.name, 'handlerCalls', value('handlerCalls'), budgets.toggleHandlerCallsPerToggle * row.workload.toggles, '<=');
      limitError(row.name, 'chatPageStateCalls', value('chatPageStateCalls'), budgets.chatPageStateCalls, '=');
      limitError(row.name, 'layoutCount', value('layoutCount'), budgets.toggleLayoutCountPerToggle * row.workload.toggles + budgets.toggleLayoutCountSlack, '<=');
    } else {
      const perStep = row.facet === 'resize-pdf' ? budgets.pdfResizeHandlerCallsPerStep : budgets.resizeHandlerCallsPerStep;
      limitError(row.name, 'handlerCalls', value('handlerCalls'), perStep * row.workload.steps, '<=');
      limitError(row.name, 'viewportFitCalls', value('viewportFitCalls'), budgets.viewportFitCallsPerStep * row.workload.steps + budgets.viewportFitCallsSlack, '<=');
      limitError(row.name, 'chatPageStateCalls', value('chatPageStateCalls'), budgets.chatPageStateCalls, '=');
    }
    if (row.facet !== 'resize-pdf') {
      limitError(row.name, 'maxTaskMs', value('maxTaskMs'), budgets.maxTaskMs, '<');
      limitError(row.name, 'longTaskMs', value('longTaskMs'), budgets.longTaskMs, '<=');
    }
  }
  report.details.checks = checks;
  report.gateStatus = report.failures.length ? 'failed' : 'passed';
} catch (error) {
  report.status = 'error';
  report.gateStatus = 'failed';
  report.error = error.stack || String(error);
  report.failures.push(String(error));
} finally {
  await preview.close();
  await fs.writeFile(path.join(output, 'report.json'), JSON.stringify(report, null, 2) + '\n');
  for (const row of report.cases) {
    const value = key => row.metrics[key].samples ? row.metrics[key].samples[0] : row.metrics[key].observedValue;
    console.log(row.name + ': handlerCalls=' + value('handlerCalls') + ' viewportFitCalls=' + value('viewportFitCalls') +
      ' chatPageStateCalls=' + value('chatPageStateCalls') + ' layoutCount=' + value('layoutCount') + ' layoutRecalcs=' + value('layoutRecalcs') +
      ' maxTaskMs=' + value('maxTaskMs').toFixed(1) + ' longTaskMs=' + value('longTaskMs').toFixed(1));
  }
  if (report.failures.length) console.error('P13 failed:\n' + report.failures.join('\n'));
  else console.log('P13 passed: ' + path.join(output, 'report.json'));
  if (report.gateStatus !== 'passed') process.exitCode = 1;
}
