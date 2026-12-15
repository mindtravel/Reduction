import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {openPreview} from '../../../support/browser/browser-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const spec = new URL('../../../../../docs/plugin/standard/chat/chat-composer.md', import.meta.url);
const sendLabels = {
  S01: '发送，气泡先画到屏幕上',
  S02: '宿主接受回执，只结算原消息',
  S03: '宿主拒绝且输入区未改，撤回气泡并恢复草稿',
  S04: '回执前继续写，下一条独立保留',
  S05: '宿主拒绝且已有新稿，保留新稿并标记原消息可重试',
  S06: '重试原消息，只重新提交这一条'
};
const voiceLabels = {
  VM01: '定稿立即画出本人消息，不等保存或上一轮结束',
  VM02: '宿主保存成功，同一气泡绑定消息身份',
  VM03: '宿主拒绝，撤回这条气泡',
  VM04: '重试同一段录音',
  VM05: '宿主确认并入当前轮',
  VM06: '本轮回复出现，仍只有这一条',
  VM07: '回复出现后并入标记保留',
  VM08: '重连快照复用同一条消息',
  VM09: '重连保留尚未保存的本机气泡',
  VM10: '再次重连或刷新不重复'
};
const input = '#textInput';
const png = 'iVBORw0KGgoAAAANSUhEUgAAAAQAAAAECAIAAAAmkwkpAAAAE0lEQVR4nGMM7bjLAANMcBZeDgBW0AHC4KytUgAAAABJRU5ErkJggg==';
const delay = ms => new Promise(resolve => setTimeout(resolve, ms));

function installHost({settings, autoBegin, blockMs, seedHistory}) {
  const ledger = 'fixture.sendHistory';
  if (Array.isArray(seedHistory) && !sessionStorage.getItem('fixture.sendSeeded')) {
    localStorage.setItem(ledger, JSON.stringify(seedHistory));
    sessionStorage.setItem('fixture.sendSeeded', '1');
  } else if (!localStorage.getItem(ledger)) localStorage.setItem(ledger, '[]');
  // The host answers over the network: the page keeps painting and typing until it does.
  const longTasks = [];
  try { new PerformanceObserver(list => { for (const entry of list.getEntries()) longTasks.push(entry.duration); }).observe({type: 'longtask', buffered: true}); } catch (_) {}
  const host = window.sendFixture = {
    submissions: [],
    reject: false,
    autoBegin,
    blockMs,
    longTasks,
    loadHistoryCalls: 0,
    loadDelayMs: 0,
    queue: [],
    seq: 0,
    undoResult: 'saved',
    undoRequests: [],
    frame: null,
    saved: [],
    waiters: {},
    accepted: {},
    voiceEchoes: 0,
    emit(fn, args, extra = {}) {
      const event = {fn, args, ...extra};
      if (window.ReductionChatStream?.applyEvent) window.ReductionChatStream.applyEvent(event);
      else window.Native[fn](...args);
    },
    begin(id, text, origin = '') { host.emit('onReplyBegin', [id, text], {originMessageId: origin}); },
    flush() { for (const item of host.queue.splice(0)) host.begin(item.id, item.text, item.origin); },
    finish(id) { window.Native.onChatDone(id, '收到'); },
    // Observe the first frame after an action: proof the new bubble reached the screen.
    observeFrame(started) {
      requestAnimationFrame(() => {
        const bubbles = document.querySelectorAll('.msg-row.user .bubble');
        const bubble = bubbles[bubbles.length - 1];
        const box = bubble?.getBoundingClientRect();
        let hit = false;
        if (box && box.width > 0 && box.height > 0) {
          const x = Math.min(window.innerWidth - 1, Math.max(0, box.left + box.width / 2));
          const y = Math.min(window.innerHeight - 1, Math.max(0, box.top + Math.min(box.height / 2, 12)));
          const node = document.elementFromPoint(x, y);
          hit = Boolean(node && (node === bubble || bubble.contains(node)));
        }
        host.frame = {
          started,
          frameAt: performance.now(),
          delta: performance.now() - started,
          input: document.getElementById('textInput')?.value ?? null,
          rows: [...bubbles].map(node => node.textContent),
          hit
        };
      });
    },
    waitSaved(id) {
      const found = host.saved.find(row => row.id === id);
      if (found) return Promise.resolve(found);
      return new Promise(resolve => { (host.waiters[id] ||= []).push(resolve); });
    },
    petFinalize(submission, text, {delayMs = 0, accepted = true, duplicate = false} = {}) {
      host.voiceEchoes++;
      host.emit('onUserMessageEcho', [submission, text]);
      return new Promise(resolve => {
        const complete = () => {
          if (!accepted) {
            host.emit('onError', [submission, '保存对话失败，请重试']);
            resolve({accepted: false, saveAt: performance.now()});
            return;
          }
          if (duplicate && host.accepted[submission]) {
            host.emit('onUserMessageAccepted', [submission, host.accepted[submission]]);
            resolve({accepted: true, saveAt: performance.now(), lineId: host.accepted[submission]});
            return;
          }
          const row = save(text, text, {kind: 'pet', id: submission, text});
          host.accepted[submission] = row.lineId;
          host.emit('onUserMessageAccepted', [submission, row.lineId]);
          resolve({accepted: true, saveAt: performance.now(), lineId: row.lineId, replyId: row.replyId});
        };
        if (delayMs > 0) setTimeout(complete, delayMs); else complete();
      });
    },
    hostPageFinalize(captureId, submission, text) {
      host.emit('onCaptureText', [captureId, submission, text]);
    }
  };
  document.addEventListener('keydown', event => {
    if (event.key === 'Enter' && !event.shiftKey) host.observeFrame(performance.now());
  }, true);
  function persist(text, shown, meta = {}) {
    const lines = JSON.parse(localStorage.getItem(ledger));
    const seq = ++host.seq;
    const lineId = 'line-' + seq;
    const replyId = 'turn-' + seq;
    lines.push({id: lineId, at: lines.length + 1, role: 'user', content: shown});
    localStorage.setItem(ledger, JSON.stringify(lines));
    const row = {kind: meta.kind, id: meta.id, lineId, replyId, text, shown, at: performance.now()};
    host.saved.push(row);
    for (const resolve of host.waiters[meta.id] || []) resolve(row);
    if (meta.id) delete host.waiters[meta.id];
    return {lineId, replyId};
  }
  function save(text, shown, meta = {}) {
    const row = persist(text, shown, meta);
    if (host.autoBegin) host.begin(row.replyId, shown, row.lineId);
    else host.queue.push({id: row.replyId, text: shown, origin: row.lineId});
    return row;
  }
  function answer(record, work) {
    return new Promise(resolve => setTimeout(() => {
      record();
      resolve(host.reject ? false : work());
    }, host.blockMs));
  }
  window.Android = {
    loadSettings: () => JSON.stringify(settings),
    listCards: () => '[]',
    loadHistory: () => {
      host.loadHistoryCalls++;
      const until = performance.now() + host.loadDelayMs;
      while (performance.now() < until) {}
      return localStorage.getItem(ledger);
    },
    hasMicPermission: () => true,
    submitText(text) {
      return answer(() => host.submissions.push({kind: 'text', text}),
        () => { save(text, text, {kind: 'text', id: 'text:' + text, text}); return true; });
    },
    undoCard(raw) {
      const request = JSON.parse(raw);
      host.undoRequests.push(request);
      const status = host.undoResult;
      if (status === 'saved' || status === 'version_conflict') {
        const lines = JSON.parse(localStorage.getItem(ledger) || '[]');
        const href = '#card=' + encodeURIComponent(request.cardId);
        for (const line of lines) {
          if (!Array.isArray(line.undos)) continue;
          line.undos = line.undos.filter(undo => !(undo.href === href && undo.beforeRevision === request.beforeRevision));
          if (!line.undos.length) delete line.undos;
        }
        localStorage.setItem(ledger, JSON.stringify(lines));
      }
      return JSON.stringify({status, cardId: request.cardId, beforeRevision: request.beforeRevision});
    },
    submitVoice(id, text, payload) {
      return answer(() => host.submissions.push({kind: 'voice', id, text}), () => {
        const row = payload !== '[]'
          ? save(text, [text.trim(), JSON.parse(payload).map(file => '［附件：' + file.name + '］').join('\n')].filter(Boolean).join('\n'), {kind: 'voice', id, text})
          : save(text, text, {kind: 'voice', id, text});
        host.accepted[id] = row.lineId;
        host.emit('onUserMessageAccepted', [id, row.lineId]);
        return true;
      });
    },
    submitPictures(text, payload) {
      const files = JSON.parse(payload);
      return answer(() => host.submissions.push({kind: 'pictures', text, files}), () => {
        const labels = files.map(file => '［附件：' + file.name + '］').join('\n');
        save(text, [text.trim(), labels].filter(Boolean).join('\n'), {kind: 'pictures', text});
        return true;
      });
    }
  };
}

const destination = process.argv[2];
assert(process.argv.length <= 3, 'Usage: node chat-send-immediate.mjs [evidence-directory]');
const dir = destination ? path.resolve(destination) : await fs.mkdtemp(path.join(os.tmpdir(), 'reduction-send-immediate-'));
await fs.mkdir(dir, {recursive: true});
const report = {status: 'running', negativeControl: null, spec: 'docs/plugin/standard/chat/chat-composer.md', section: '发送状态图', scenarios: [], covered: [], voiceFirstPaint: [], maximizeFirstPaint: []};
let preview, page, scene, pending, machine, trace, voiceDiagram, voiceTrace = [];
const traces = [];
const voiceTraces = [];
const mergedTraces = [];

function voiceObserve(event, state) {
  voiceTrace.push({event, state});
  voiceDiagram.machine.verifyTrace(voiceTrace);
  scene.steps.push({step: 'voice ' + event, state, location: voiceDiagram.location(event)});
}
function finishVoiceTrace() {
  if (voiceTrace.length) voiceTraces.push([...voiceTrace]);
  voiceTrace = [];
}
function stats(values) {
  const sorted = [...values].sort((a, b) => a - b);
  const at = p => sorted[Math.min(sorted.length - 1, Math.max(0, Math.ceil(p * sorted.length) - 1))];
  return {n: sorted.length, p50: at(0.5), p95: at(0.95), max: sorted.at(-1)};
}

async function scenario(id, options) {
  if (trace?.length) traces.push([...trace]);
  await page?.browserContext().close();
  scene = {id, steps: []}; report.scenarios.push(scene);
  trace = [];
  pending = id;
  page = await preview.newPage();
  await page.setViewport({width: 1050, height: 780});
  await page.evaluateOnNewDocument(installHost, {
    settings: previewSettings(),
    autoBegin: options?.autoBegin !== false,
    blockMs: options?.blockMs ?? 0,
    seedHistory: options?.seedHistory
  });
  await page.goto(preview.origin + '/?capture=1', {waitUntil: 'load'});
  if (options?.openInput !== false) await openInput();
  assert.deepEqual(page.previewErrors, [], id);
}

async function openInput() {
  await page.waitForSelector('#splash', {hidden: true});
  if (!await page.$eval(input, el => el.checkVisibility())) await page.click('#micBtn');
  await page.waitForSelector(input, {visible: true});
  await page.click(input);
}

async function replace(value) {
  await page.keyboard.down('Control');
  try { await page.keyboard.press('a'); } finally { await page.keyboard.up('Control'); }
  if (value) await page.keyboard.sendCharacter(value);
  else await page.keyboard.press('Backspace');
}

const value = () => page.$eval(input, el => el.value);
const disabled = () => page.$eval('#sendBtn', el => el.disabled);
const submissions = () => page.evaluate(() => window.sendFixture.submissions);
const rows = () => page.$$eval('.msg-row.user .bubble', nodes => nodes.map(node => node.textContent));
const picturesInBubbles = () => page.$$eval('.msg-row.user .bubble-pictures img', nodes => nodes.length);
const toast = () => page.$eval('#toast', el => ({text: el.textContent, hidden: el.classList.contains('hidden')}));
const busy = () => page.evaluate(async () => (await import('/js/core/state.js')).state.busy);
const frame = () => page.evaluate(() => window.sendFixture.frame);
const longTasks = () => page.evaluate(() => window.sendFixture.longTasks.slice());
const draftText = () => page.evaluate(() => JSON.parse(localStorage.getItem('reduction.chatComposer.v2') || 'null')?.payload?.draft ?? null);
const waitDraft = expected => page.waitForFunction(value => {
  try { return JSON.parse(localStorage.getItem('reduction.chatComposer.v2') || 'null')?.payload?.draft === value; }
  catch { return false; }
}, {timeout: 15000}, expected);
const attached = () => page.$$eval('#pictureStrip .picture-thumb', nodes => nodes.map(node => node.title));
async function attach(name) {
  await page.evaluate(async name => {
    const chatPictures = await import('/js/features/chat/pictures.js');
    await chatPictures.add([new File(['Sample ' + name], name, {type: 'text/plain'})]);
  }, name);
  await page.waitForFunction(async () => !(await import('/js/core/state.js')).state.loadingAttachments);
  await page.waitForFunction(name => [...document.querySelectorAll('#pictureStrip .picture-thumb')].some(node => node.title === name), {timeout: 15000}, name);
}

async function waitSubmissions(count) {
  await page.waitForFunction(expected => window.sendFixture.submissions.length >= expected, {timeout: 15000}, count);
}

async function sendWhileBusy(first, second) {
  await send(first);
  await waitSubmissions(1);
  await page.waitForSelector('.msg-row.assistant');
  assert.equal(await busy(), true);
  await page.evaluate(() => { window.sendFixture.autoBegin = false; });
  await page.click(input);
  await page.keyboard.sendCharacter(second);
  await page.keyboard.press('Enter');
  await waitSubmissions(2);
  await page.waitForSelector('.msg-row.user [data-received]');
}

function persistMergedAndNotify() {
  return page.evaluate(() => {
    const key = 'fixture.sendHistory';
    const lines = JSON.parse(localStorage.getItem(key));
    const merged = {...lines.at(-1), merged: true};
    lines[lines.length - 1] = merged;
    localStorage.setItem(key, JSON.stringify(lines));
    window.Native.onMessageMerged(merged.id, merged.content);
  });
}

async function send(text, click = false) {
  await page.click(input);
  if (text) await replace(text);
  await page.evaluate(() => { window.sendFixture.frame = null; });
  if (click) await page.click('#sendBtn'); else await page.keyboard.press('Enter');
}

async function waitFrame() {
  await page.waitForFunction(() => Boolean(window.sendFixture.frame), {timeout: 15000});
  return frame();
}

function observe(event, state) {
  trace.push({event, state});
  machine.verifyTrace(trace);
  scene.steps.push({id: event, state});
}

function assertPainted(observation, text) {
  assert(observation, pending + ': no paint observation');
  scene.steps.push({step: 'paint timing', ...observation});
  assert.ok(observation.delta < 100,
    pending + ': message must be drawn within 100 ms of Enter, observed ' + observation.delta.toFixed(1) + ' ms');
  assert.equal(observation.input, '', pending + ': input is cleared when the message is drawn');
  assert.equal(observation.hit, true, pending + ': the drawn message is on screen');
  if (text) assert(observation.rows.includes(text), pending + ': the drawn message has the typed text');
}

async function assertOne(text) {
  const shown = await rows();
  assert.deepEqual(shown, [text], pending + ': expected one user message');
}

const historyEighty = Array.from({length:80}, (_, index) => ({
  id: 'voice-first-history-' + index, at: index + 1,
  role: index % 2 ? 'assistant' : 'user',
  content: index % 2 ? ('历史回复 ' + index + '\n\n' + '合成历史正文。'.repeat(12)) : ('历史问题 ' + index + ' ' + '合成历史问题。'.repeat(6))
}));

async function setPageVisibility(visibility) {
  await page.evaluate(visibility => {
    Object.defineProperty(document, 'visibilityState', {configurable: true, get: () => visibility});
    Object.defineProperty(document, 'hidden', {configurable: true, get: () => visibility !== 'visible'});
    document.dispatchEvent(new Event('visibilitychange'));
  }, visibility);
}

async function measureVoiceFirstPaint({mode = 'page', blockMs = 150, backgroundReturn = false, submission, text}) {
  return page.evaluate(async ({mode, blockMs, backgroundReturn, submission, text}) => {
    const host = window.sendFixture;
    const {state} = await import('/js/core/state.js');
    host.autoBegin = true;
    host.blockMs = blockMs;
    host.longTasks.length = 0;
    const setVisibility = visibility => {
      Object.defineProperty(document, 'visibilityState', {configurable: true, get: () => visibility});
      Object.defineProperty(document, 'hidden', {configurable: true, get: () => visibility !== 'visible'});
      document.dispatchEvent(new Event('visibilitychange'));
    };
    if (backgroundReturn) {
      setVisibility('hidden');
      await new Promise(resolve => setTimeout(resolve, 40));
      setVisibility('visible');
      await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
    }
    const hit = node => {
      const box = node?.getBoundingClientRect();
      if (!box || box.width <= 0 || box.height <= 0) return false;
      const x = Math.min(window.innerWidth - 1, Math.max(0, box.left + box.width / 2));
      const y = Math.min(window.innerHeight - 1, Math.max(0, box.top + Math.min(box.height / 2, 12)));
      const at = document.elementFromPoint(x, y);
      return Boolean(at && (at === node || node.contains(at)));
    };
    const rowOf = () => [...document.querySelectorAll('.msg-row.user')].find(row => row.textContent.includes(text));
    let bubbleNode = null, bubbleAt = null, boundAt = null, receiptNode = null, replyAt = null, replyNode = null, replyText = '';
    let resolveDone;
    const done = new Promise(resolve => { resolveDone = resolve; });
    const receiptObserver = new MutationObserver(() => {
      const row = rowOf();
      const receipt = row?.querySelector('[data-received]');
      if (receipt && bubbleNode && bubbleNode.isConnected && boundAt === null) {
        boundAt = performance.now();
        receiptNode = receipt;
      }
    });
    receiptObserver.observe(document.getElementById('messages'), {subtree: true, childList: true, attributes: true});
    const poll = () => {
      const now = performance.now();
      const row = rowOf();
      if (row && bubbleNode === null) {
        const bubble = row.querySelector('.bubble');
        if (bubble && hit(bubble)) { bubbleNode = bubble; bubbleAt = now; }
      }
      if (row && bubbleNode && boundAt === null && row.querySelector('[data-received]')) boundAt = now;
      const assistant = [...document.querySelectorAll('.msg-row.assistant .bubble')].at(-1);
      if (assistant && assistant.textContent.trim() && hit(assistant) && boundAt !== null && replyAt === null) {
        replyAt = now;
        replyNode = assistant;
        replyText = assistant.textContent.trim();
      }
      if (replyAt !== null) resolveDone(); else requestAnimationFrame(poll);
    };
    requestAnimationFrame(poll);
    const started = performance.now();
    let replyId;
    if (mode === 'pet') {
      const saved = await host.petFinalize(submission, text, {delayMs: blockMs});
      replyId = saved.replyId;
    } else {
      const capture = 'capture-' + submission;
      state.recId = capture;
      host.hostPageFinalize(capture, submission, text);
      const saved = await host.waitSaved(submission);
      replyId = saved.replyId;
    }
    while (boundAt === null) await new Promise(resolve => requestAnimationFrame(resolve));
    const finishAt = performance.now();
    host.finish(replyId);
    await done;
    receiptObserver.disconnect();
    const row = rowOf();
    return {
      mode, backgroundReturn, started,
      bubbleFirstVisibleMs: bubbleAt - started,
      bindingMs: boundAt - started,
      replyVisibleMs: replyAt - started,
      replyFromBindingMs: replyAt - boundAt,
      finishToReplyMs: replyAt - finishAt,
      bubbleText: bubbleNode?.textContent.trim() ?? '',
      receiptText: receiptNode?.textContent ?? row?.querySelector('[data-received]')?.textContent ?? '',
      replyText,
      sameBubble: Boolean(bubbleNode && bubbleNode.isConnected && row?.contains(bubbleNode) && row?.querySelectorAll('.bubble').length === 1),
      oneRow: [...document.querySelectorAll('.msg-row.user .bubble')].filter(node => node.textContent.includes(text)).length,
      longTasks: host.longTasks.slice(),
      maxBlockMs: Math.max(0, ...host.longTasks)
    };
  }, {mode, blockMs, backgroundReturn, submission, text});
}

async function measureMaximize({backgroundReturn = false, expectedHistoryRows = 80}) {
  await setPageVisibility('visible');
  if (backgroundReturn) {
    await setPageVisibility('hidden');
    await delay(40);
  }
  await page.evaluate(expectedHistoryRows => {
    const host = window.sendFixture;
    host.longTasks.length = 0;
    const stream = document.getElementById('streamPage');
    const app = document.querySelector('.app');
    const probe = window.__firstPaintProbe = {
      startedAt: performance.now(), oldWidth: stream.getBoundingClientRect().width,
      resizeEventAt: null, widthAt: null, firstCorrectAt: null, frames: [performance.now()]
    };
    const hit = node => {
      const box = node?.getBoundingClientRect();
      if (!box || box.width <= 0 || box.height <= 0) return false;
      const x = Math.min(window.innerWidth - 1, Math.max(0, box.left + box.width / 2));
      const y = Math.min(window.innerHeight - 1, Math.max(0, box.top + Math.min(box.height / 2, 12)));
      const at = document.elementFromPoint(x, y);
      return Boolean(at && (at === node || node.contains(at)));
    };
    window.addEventListener('resize', () => { if (probe.resizeEventAt === null) probe.resizeEventAt = performance.now(); }, {once: true});
    const poll = () => {
      const now = performance.now();
      probe.frames.push(now);
      const width = stream.getBoundingClientRect().width;
      const appWidth = app.getBoundingClientRect().width;
      const adopted = width > probe.oldWidth + 100 && Math.abs(width - appWidth) <= 1.5;
      if (adopted && probe.widthAt === null) probe.widthAt = now;
      const rows = [...document.querySelectorAll('#messages .msg-row')];
      const last = rows.at(-1);
      const bubbles = [...document.querySelectorAll('#messages .msg-row .bubble')];
      const messages = document.getElementById('messages');
      const visibleBubbles = bubbles.filter(bubble => {
        const box = bubble.getBoundingClientRect();
        return box.width > 0 && box.height > 0 && box.bottom > 0 && box.top < window.innerHeight &&
          bubble.textContent.trim().length > 0;
      });
      const correct = adopted && rows.length >= expectedHistoryRows && last &&
        visibleBubbles.length > 0 &&
        bubbles.every(bubble => { const box = bubble.getBoundingClientRect(); return box.width > 0 && box.left >= -1 && box.right <= window.innerWidth + 1; }) &&
        messages.scrollWidth <= messages.clientWidth + 1;
      if (correct && probe.firstCorrectAt === null) probe.firstCorrectAt = now;
      if (probe.firstCorrectAt === null) requestAnimationFrame(poll);
    };
    requestAnimationFrame(poll);
  }, expectedHistoryRows);
  await page.setViewport({width: 1600, height: 1000, deviceScaleFactor: 1});
  if (backgroundReturn) await setPageVisibility('visible');
  try {
    await page.waitForFunction(() => window.__firstPaintProbe?.firstCorrectAt != null, {timeout: 10000});
  } catch (error) {
    const debug = await page.evaluate(() => {
      const p = window.__firstPaintProbe, s = document.getElementById('streamPage'), a = document.querySelector('.app');
      const rows = document.querySelectorAll('#messages .msg-row').length;
      const bubbles = [...document.querySelectorAll('#messages .msg-row .bubble')];
      const box = b => { const r = b.getBoundingClientRect(); return [r.left,r.top,r.width,r.height]; };
      return {oldWidth:p.oldWidth, widthAt:p.widthAt, firstCorrectAt:p.firstCorrectAt,
        stream:s.getBoundingClientRect().width, app:a.getBoundingClientRect().width, innerWidth, rows,
        messagesScroll:[document.getElementById('messages').scrollWidth, document.getElementById('messages').clientWidth],
        bubbleCount:bubbles.length, first:box(bubbles[0]), last:box(bubbles.at(-1)),
        hidden:document.hidden, visibility:document.visibilityState};
    });
    throw new Error('maximize probe did not complete: ' + JSON.stringify(debug) + ' ' + error.message);
  }
  await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
  return page.evaluate(expectedHistoryRows => {
    const probe = window.__firstPaintProbe;
    const host = window.sendFixture;
    const frames = probe.frames;
    let maxFrameGapMs = 0;
    for (let index = 1; index < frames.length; index++) maxFrameGapMs = Math.max(maxFrameGapMs, frames[index] - frames[index - 1]);
    const rows = document.querySelectorAll('#messages .msg-row').length;
    const bubbles = [...document.querySelectorAll('#messages .msg-row .bubble')];
    return {
      oldWidth: probe.oldWidth,
      newWidth: document.getElementById('streamPage').getBoundingClientRect().width,
      innerWidth: window.innerWidth,
      firstAdoptMs: probe.widthAt - probe.startedAt,
      firstCorrectFrameMs: probe.firstCorrectAt - probe.startedAt,
      resizeEventMs: probe.resizeEventAt === null ? null : probe.resizeEventAt - probe.startedAt,
      maxBlockMs: Math.max(0, ...host.longTasks),
      longTasks: host.longTasks.slice(),
      maxFrameGapMs,
      historyRows: rows,
      allBubblesInViewport: bubbles.length > 0 && bubbles.every(bubble => { const box = bubble.getBoundingClientRect(); return box.width > 0 && box.left >= -1 && box.right <= window.innerWidth + 1; }),
      expectedHistoryRows
    };
  }, expectedHistoryRows);
}

try {
  const diagram = await readDocumentedMachine(spec, {section: '发送状态图', labels: sendLabels});
  machine = diagram.machine;
  const mergedDiagram = await readDocumentedMachine(spec, {section: '连说两句时的并入标记', labels: {
    CH01: '这一轮处理中再发一句', CH06: '投递结果待核', CH07: '读回收件箱已持有原投递编号',
    CH08: '读回已落库，只恢复唤醒', CH03: '未并入，正常排队', CH09: '存储暂不可读，保留可重试',
    CH02: '宿主确认并入当前轮', CH10: '本轮答复未读取第二句，第二句单独排队',
    CH04: '这一轮的回复出现', CH05: '刷新对话记录'
  }});
  voiceDiagram = await readDocumentedMachine(spec, {section: '语音本人消息的独立回显', labels: voiceLabels});
  preview = await openPreview();
  report.browser = await preview.browser.version();

  await scenario('message-appears-before-the-host-receipt', {autoBegin: false, blockMs: 2000});
  await send('先看见我的消息');
  const painted = await waitFrame();
  assertPainted(painted, '先看见我的消息');
  observe('S01', 'Sending');
  await page.click(input);
  await page.keyboard.sendCharacter('回执前写下的下一句');
  await waitDraft('回执前写下的下一句');
  assert.equal(await value(), '回执前写下的下一句', pending + ': the composer takes the next message before the receipt');
  assert.equal(await disabled(), false, pending + ': typing the next message enables send before the receipt');
  observe('S04', 'Sending');
  const beforeReceipt = {box: await value(), draft: await draftText(), rows: await rows()};
  assert.deepEqual(beforeReceipt, {box: '回执前写下的下一句', draft: '回执前写下的下一句', rows: ['先看见我的消息']});
  await waitSubmissions(1);
  assert.deepEqual(await submissions(), [{kind: 'text', text: '先看见我的消息'}], pending + ': one submission');
  await assertOne('先看见我的消息');
  scene.steps.push({step: 'drawn before onReplyBegin', rows: await rows()});
  await page.waitForSelector('.msg-row.user [data-received]');
  await page.evaluate(() => window.sendFixture.flush());
  await page.waitForSelector('.msg-row.assistant');
  await assertOne('先看见我的消息');
  observe('S02', 'Accepted');
  const afterReceipt = {box: await value(), draft: await draftText(), rows: await rows()};
  assert.deepEqual(afterReceipt, beforeReceipt, pending + ': the receipt settles only the sent message');
  scene.steps.push({step: 'delayed receipt reuses the bubble', beforeReceipt, afterReceipt});
  await page.reload({waitUntil: 'load'});
  await page.waitForSelector('#splash', {hidden: true});
  await openInput();
  assert.equal(await value(), '回执前写下的下一句', pending + ': the next draft survives reopen');
  assert.equal(await draftText(), '回执前写下的下一句', pending + ': the next draft is still stored after reopen');
  assert.deepEqual(await rows(), ['先看见我的消息']);
  assert.deepEqual(page.previewErrors, []);

  await scenario('slow-host-keeps-the-page-responsive', {autoBegin: false, blockMs: 2000});
  await page.click(input);
  await replace('慢宿主也不卡');
  await page.evaluate(() => { window.sendFixture.frame = null; window.sendFixture.longTasks.length = 0; });
  await page.keyboard.press('Enter');
  const paintedSlow = await waitFrame();
  assertPainted(paintedSlow, '慢宿主也不卡');
  observe('S01', 'Sending');
  // While the host holds the receipt, timers keep firing and the composer keeps taking text.
  const responsive = await page.evaluate(async () => {
    const started = performance.now();
    let ticks = 0;
    const timer = setInterval(() => ticks++, 10);
    await new Promise(resolve => setTimeout(resolve, 600));
    clearInterval(timer);
    return {elapsed: performance.now() - started, ticks};
  });
  assert.ok(responsive.ticks >= 20, pending + ': the page keeps running during the host delay ' + JSON.stringify(responsive));
  await page.click(input);
  await page.keyboard.sendCharacter('接着写');
  assert.equal(await value(), '接着写', pending + ': the composer takes typing during the host delay');
  const long = await longTasks();
  assert.ok(Math.max(0, ...long) < 100, pending + ': no main-thread task over 100 ms while the host answers ' + JSON.stringify(long));
  await waitSubmissions(1);
  await page.waitForFunction(() => window.sendFixture.seq >= 1, {timeout: 15000});
  await page.evaluate(() => window.sendFixture.flush());
  await page.waitForSelector('.msg-row.assistant');
  observe('S02', 'Accepted');
  assert.deepEqual(await rows(), ['慢宿主也不卡'], pending + ': the delayed receipt reuses the bubble');
  scene.steps.push({step: 'host delay leaves the page live', responsive, longTasks: long, rows: await rows()});

  await scenario('sending-while-a-reply-is-running');
  await send('第一轮');
  await waitSubmissions(1);
  await page.waitForSelector('.msg-row.assistant');
  assert.equal(await busy(), true);
  await page.evaluate(() => { window.sendFixture.autoBegin = false; });
  await page.click(input);
  await page.keyboard.sendCharacter('等待回复时再发');
  assert.equal(await disabled(), false, pending + ': typing enables send while busy');
  await page.keyboard.press('Enter');
  await waitSubmissions(2);
  assert.deepEqual(await submissions(), [
    {kind: 'text', text: '第一轮'},
    {kind: 'text', text: '等待回复时再发'}
  ], pending + ': accepted while busy');
  assert.deepEqual(await rows(), ['第一轮', '等待回复时再发']);
  await page.evaluate(() => window.sendFixture.flush());
  await page.waitForSelector('.msg-row.assistant');
  await delay(100);
  assert.deepEqual(await rows(), ['第一轮', '等待回复时再发'], pending + ': no duplicate after queued receipt');
  scene.steps.push({step: 'queued send shown and kept', rows: await rows()});

  await scenario('merged-second-message-shows-persisted-marker');
  await sendWhileBusy('第一句', '第二句');
  assert.equal(await page.$$eval('.msg-row.user [data-merged]', nodes => nodes.length), 0,
    pending + ': delivered but unread message keeps only the received receipt');
  await persistMergedAndNotify();
  await page.waitForFunction(() => document.querySelectorAll('.msg-row.user').length === 2 &&
    document.querySelectorAll('.msg-row.user')[1].querySelector('[data-merged]')?.textContent === '已并入正在处理的这一轮');
  assert.equal(await page.$$eval('.msg-row.user', nodes => nodes[0].querySelectorAll('[data-merged]').length), 0);
  assert.equal(await page.$$eval('.msg-row.user', nodes => nodes[1].querySelectorAll('[data-received]').length), 0);
  assert.equal(await page.$$eval('.msg-row.assistant', nodes => nodes.length), 1);
  const markerStyle = await page.$$eval('.msg-row.user [data-merged]', nodes => {
    const node = nodes.at(-1);
    return {tag: node.tagName, color: node.style.color, background: node.style.backgroundColor};
  });
  assert.deepEqual(markerStyle, {tag: 'SMALL', color: 'var(--muted)', background: ''});
  const persistedTrace = [
    {event: 'CH01', state: 'Sending'}, {event: 'CH07', state: 'Delivered'},
    {event: 'CH02', state: 'Merged'}, {event: 'CH04', state: 'Replied'}, {event: 'CH05', state: 'Replied'}
  ];
  mergedDiagram.machine.verifyTrace(persistedTrace);
  mergedTraces.push(persistedTrace);
  const markerText = () => page.$$eval('.msg-row.user', nodes =>
    nodes.at(-1).querySelector('[data-merged]')?.textContent ?? null);
  await page.evaluate(() => window.sendFixture.finish('turn-1'));
  assert.equal(await markerText(), '已并入正在处理的这一轮');
  await page.evaluate(() => window.Native.onHistoryChanged());
  await page.waitForSelector('.msg-row.user [data-merged]');
  assert.equal(await markerText(), '已并入正在处理的这一轮');
  await page.reload({waitUntil: 'load'});
  await page.waitForSelector('#splash', {hidden: true});
  await page.waitForSelector('.msg-row.user [data-merged]');
  assert.equal(await page.$$eval('.msg-row.user', nodes => nodes.length), 2);
  assert.equal(await markerText(), '已并入正在处理的这一轮');
  assert.deepEqual(page.previewErrors, []);
  scene.steps.push({step: 'merged marker kept in live page, after reply and after reload', rows: await rows()});

  await scenario('stored-after-ambiguous-delivery-merges-only-when-read');
  await sendWhileBusy('第一句', '第二句');
  const ambiguousTrace = [
    {event: 'CH01', state: 'Sending'}, {event: 'CH06', state: 'Verifying'}, {event: 'CH08', state: 'Delivered'}
  ];
  mergedDiagram.machine.verifyTrace(ambiguousTrace);
  assert.equal(await page.$$eval('.msg-row.user [data-merged]', nodes => nodes.length), 0);
  await persistMergedAndNotify();
  await page.waitForSelector('.msg-row.user [data-merged]');
  ambiguousTrace.push({event: 'CH02', state: 'Merged'});
  mergedDiagram.machine.verifyTrace(ambiguousTrace);
  await page.evaluate(() => window.sendFixture.finish('turn-1'));
  ambiguousTrace.push({event: 'CH04', state: 'Replied'});
  mergedDiagram.machine.verifyTrace(ambiguousTrace);
  mergedTraces.push(ambiguousTrace);
  assert.equal(await page.$$eval('.msg-row.assistant', nodes => nodes.length), 1);
  assert.deepEqual(page.previewErrors, []);
  scene.steps.push({step: 'stored delivery marks merged only when the answer reads it', rows: await rows()});

  await scenario('unread-delivery-answers-separately-without-merge');
  await sendWhileBusy('第一句', '第二句');
  const unreadTrace = [
    {event: 'CH01', state: 'Sending'}, {event: 'CH07', state: 'Delivered'}, {event: 'CH10', state: 'Busy'}
  ];
  mergedDiagram.machine.verifyTrace(unreadTrace);
  mergedTraces.push(unreadTrace);
  await page.evaluate(() => window.sendFixture.finish('turn-1'));
  await delay(100);
  assert.deepEqual(await page.$$eval('.msg-row.user [data-merged]', nodes => nodes.length), 0);
  assert.equal(await page.$$eval('.msg-row.assistant', nodes => nodes.length), 1);
  await page.evaluate(() => window.sendFixture.flush());
  await page.waitForFunction(() => document.querySelectorAll('.msg-row.assistant').length === 2);
  await page.evaluate(() => window.sendFixture.finish('turn-2'));
  assert.deepEqual(await page.$$eval('.msg-row.user', nodes =>
    nodes.map(node => node.querySelector('[data-merged]')?.textContent ?? null)), [null, null]);
  assert.deepEqual(await rows(), ['第一句', '第二句']);
  assert.deepEqual(page.previewErrors, []);
  scene.steps.push({step: 'unread second message gets its own reply without a merged marker', rows: await rows()});

  await scenario('unverified-delivery-stays-retryable-then-queues');
  await sendWhileBusy('第一句', '第二句');
  const retryTrace = [
    {event: 'CH01', state: 'Sending'}, {event: 'CH06', state: 'Verifying'},
    {event: 'CH09', state: 'Verifying'}, {event: 'CH03', state: 'Busy'}
  ];
  mergedDiagram.machine.verifyTrace(retryTrace);
  mergedTraces.push(retryTrace);
  assert.equal(await page.$$eval('.msg-row.user [data-merged]', nodes => nodes.length), 0);
  await page.evaluate(() => window.sendFixture.finish('turn-1'));
  await delay(100);
  await page.evaluate(() => window.sendFixture.flush());
  await page.waitForFunction(() => document.querySelectorAll('.msg-row.assistant').length === 2);
  await page.evaluate(() => window.sendFixture.finish('turn-2'));
  assert.deepEqual(await rows(), ['第一句', '第二句']);
  assert.deepEqual(await page.$$eval('.msg-row.user [data-merged]', nodes => nodes.length), 0);
  assert.deepEqual(page.previewErrors, []);
  scene.steps.push({step: 'unverified delivery keeps retryable state then queues without merge', rows: await rows()});

  await scenario('rejected-send-leaves-no-message', {autoBegin: false, blockMs: 2000});
  await page.evaluate(() => { window.sendFixture.reject = true; });
  await send('会被拒绝');
  const refused = await waitFrame();
  assertPainted(refused, '会被拒绝');
  observe('S01', 'Sending');
  await waitSubmissions(1);
  await page.waitForFunction(text => document.getElementById('textInput').value === text, {timeout: 15000}, '会被拒绝');
  assert.deepEqual(await submissions(), [{kind: 'text', text: '会被拒绝'}]);
  assert.deepEqual(await rows(), [], pending + ': no fake user message');
  assert.equal(await value(), '会被拒绝', pending + ': draft kept');
  observe('S03', 'Ready');
  await page.evaluate(() => window.Native.onError('turn-rejected', '消息发送失败'));
  assert.deepEqual(await toast(), {text: '消息发送失败', hidden: false}, pending + ': host rejection is reported');
  scene.steps.push({step: 'refused without a fake message', value: await value()});
  await page.evaluate(() => { window.sendFixture.reject = false; });
  await page.evaluate(() => { window.sendFixture.frame = null; });
  await page.click(input);
  await page.keyboard.press('Enter');
  const retryPainted = await waitFrame();
  assertPainted(retryPainted, '会被拒绝');
  observe('S01', 'Sending');
  await waitSubmissions(2);
  await page.waitForFunction(() => window.sendFixture.seq >= 1, {timeout: 15000});
  await page.evaluate(() => window.sendFixture.flush());
  await page.waitForSelector('.msg-row.assistant');
  observe('S02', 'Accepted');
  await delay(100);
  assert.equal((await submissions()).length, 2, pending + ': retrying a refused draft submits once more');
  assert.deepEqual((await submissions()).map(row => row.text), ['会被拒绝', '会被拒绝']);
  assert.deepEqual(await rows(), ['会被拒绝']);
  const retriedHistory = await page.evaluate(() => JSON.parse(localStorage.getItem('fixture.sendHistory')).filter(row => row.role === 'user'));
  assert.deepEqual(retriedHistory.map(row => row.content), ['会被拒绝']);
  scene.steps.push({step: 'rejected draft restored and retried once', calls: (await submissions()).length, rows: await rows()});

  await scenario('same-text-sends-keep-independent-drafts', {autoBegin: false, blockMs: 1500});
  await page.click(input);
  await replace('同一句');
  await page.evaluate(() => { window.sendFixture.frame = null; });
  await page.keyboard.press('Enter');
  const samePainted = await waitFrame();
  assertPainted(samePainted, '同一句');
  observe('S01', 'Sending');
  await page.click(input);
  await page.keyboard.sendCharacter('同一句');
  await waitDraft('同一句');
  observe('S04', 'Sending');
  const sameBefore = {box: await value(), draft: await draftText(), rows: await rows()};
  assert.deepEqual(sameBefore, {box: '同一句', draft: '同一句', rows: ['同一句']}, pending + ': equal text starts a separate next draft');
  await page.waitForSelector('.msg-row.user [data-received]');
  observe('S02', 'Accepted');
  const sameAfter = {box: await value(), draft: await draftText(), rows: await rows()};
  assert.deepEqual(sameAfter, sameBefore, pending + ': an equal-text receipt settles only the sent message');
  await page.evaluate(() => { window.sendFixture.frame = null; });
  await page.keyboard.press('Enter');
  const sameSecondFrame = await waitFrame();
  assertPainted(sameSecondFrame, '同一句');
  await waitSubmissions(2);
  assert.deepEqual((await submissions()).map(row => row.text), ['同一句', '同一句']);
  assert.deepEqual(await rows(), ['同一句', '同一句']);
  await page.waitForFunction(() => document.querySelectorAll('.msg-row.user [data-received]').length === 2, {timeout: 15000});
  await page.evaluate(() => window.sendFixture.flush());
  await page.waitForSelector('.msg-row.assistant');
  await delay(100);
  assert.deepEqual(await rows(), ['同一句', '同一句']);
  const sameHistory = await page.evaluate(() => JSON.parse(localStorage.getItem('fixture.sendHistory')).filter(row => row.role === 'user'));
  assert.deepEqual(sameHistory.map(row => row.content), ['同一句', '同一句']);
  const sameIds = await page.evaluate(async () => {
    const {state} = await import('/js/core/state.js');
    const users = state.messages.filter(message => message.role === 'user');
    return {ids: users.map(message => message.id), pending: users.filter(message => message.localPending).length};
  });
  assert.equal(sameIds.ids.length, 2);
  assert.equal(new Set(sameIds.ids).size, 2);
  assert.equal(sameIds.pending, 0);
  scene.steps.push({step: 'same text keeps separate drafts, bubbles and records', sameBefore, sameAfter, sameIds});

  await scenario('ime-composition-survives-previous-receipt', {autoBegin: false, blockMs: 250});
  const imeSession = await page.createCDPSession();
  try {
    await page.click(input);
    await replace('前一条');
    await page.evaluate(() => { window.sendFixture.frame = null; });
    await page.keyboard.press('Enter');
    const imePainted = await waitFrame();
    assertPainted(imePainted, '前一条');
    observe('S01', 'Sending');
    await page.click(input);
    await imeSession.send('Input.imeSetComposition', {text: 'zhong', selectionStart: 5, selectionEnd: 5});
    assert.equal(await value(), 'zhong', pending + ': the IME composition is visible');
    observe('S04', 'Sending');
    await page.waitForSelector('.msg-row.user [data-received]');
    assert.equal(await value(), 'zhong', pending + ': the previous receipt keeps the composing text');
    await page.$eval(input, el => el.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', code: 'Enter', keyCode: 229, isComposing: true, bubbles: true, cancelable: true})));
    assert.equal((await submissions()).length, 1, pending + ': Enter while composing does not send');
    assert.equal(await value(), 'zhong');
    await imeSession.send('Input.insertText', {text: '中文'});
    assert.equal(await value(), '中文', pending + ': committing Chinese replaces the composition once');
    await waitDraft('中文');
    await page.evaluate(() => { window.sendFixture.frame = null; });
    await page.keyboard.press('Enter');
    const imeSecondFrame = await waitFrame();
    assertPainted(imeSecondFrame, '中文');
    await waitSubmissions(2);
    assert.deepEqual((await submissions()).map(row => row.text), ['前一条', '中文']);
    assert.equal(await value(), '');
    await waitDraft('');
    scene.steps.push({step: 'IME composition kept across receipt and sent once after commit', submissions: await submissions()});
  } finally {
    await imeSession.detach();
  }

  await scenario('rejected-send-keeps-new-draft-and-retries-once', {autoBegin: false, blockMs: 1200});
  await page.evaluate(() => { window.sendFixture.reject = true; });
  await page.click(input);
  await replace('会被拒绝');
  await page.evaluate(() => { window.sendFixture.frame = null; });
  await page.keyboard.press('Enter');
  const rejectedPainted = await waitFrame();
  assertPainted(rejectedPainted, '会被拒绝');
  observe('S01', 'Sending');
  await page.click(input);
  await page.keyboard.sendCharacter('先写的新稿');
  await waitDraft('先写的新稿');
  observe('S04', 'Sending');
  await waitSubmissions(1);
  await page.waitForSelector('[data-retry-send]', {timeout: 15000});
  observe('S05', 'Retryable');
  const retryButton = await page.$eval('[data-retry-send]', el => ({text: el.textContent, visible: el.checkVisibility()}));
  assert.deepEqual(retryButton, {text: '重试', visible: true}, pending + ': failed message offers retry');
  assert.deepEqual({box: await value(), draft: await draftText(), rows: await rows()},
    {box: '先写的新稿', draft: '先写的新稿', rows: ['会被拒绝']}, pending + ': new draft survives rejection');
  await page.evaluate(() => { window.sendFixture.reject = false; });
  await page.evaluate(() => { const button = document.querySelector('[data-retry-send]'); button.click(); button.click(); });
  observe('S06', 'Sending');
  await waitSubmissions(2);
  await page.waitForFunction(() => window.sendFixture.seq >= 1, {timeout: 15000});
  await page.evaluate(() => window.sendFixture.flush());
  await page.waitForSelector('.msg-row.assistant');
  observe('S02', 'Accepted');
  await delay(100);
  assert.equal((await submissions()).length, 2, pending + ': retry submits the old message exactly once');
  assert.deepEqual((await submissions()).map(row => row.text), ['会被拒绝', '会被拒绝']);
  assert.deepEqual(await rows(), ['会被拒绝']);
  const retriedOnce = await page.evaluate(() => ({
    history: JSON.parse(localStorage.getItem('fixture.sendHistory')).filter(row => row.role === 'user').map(row => row.content),
    saved: window.sendFixture.saved.filter(row => row.text === '会被拒绝').length
  }));
  assert.deepEqual(retriedOnce, {history: ['会被拒绝'], saved: 1});
  assert.equal(await value(), '先写的新稿');
  assert.equal(await draftText(), '先写的新稿');
  scene.steps.push({step: 'rejection keeps the new draft and retry sends once', retryButton, retriedOnce});

  await scenario('attachment-receipt-keeps-next-selection', {autoBegin: false, blockMs: 1500});
  await page.click(input);
  await attach('A.txt');
  await page.keyboard.sendCharacter('一');
  await page.evaluate(() => { window.sendFixture.frame = null; });
  await page.keyboard.press('Enter');
  const attachmentPainted = await waitFrame();
  assertPainted(attachmentPainted, '一');
  observe('S01', 'Sending');
  assert.deepEqual(await attached(), [], pending + ': sent attachments leave the composer at once');
  assert.equal(await page.$eval('#pictureStrip', el => el.classList.contains('hidden')), true);
  await attach('B.txt');
  await page.click(input);
  await page.keyboard.sendCharacter('二');
  await waitDraft('二');
  observe('S04', 'Sending');
  const attachBefore = {box: await value(), draft: await draftText(), files: await attached(), rows: await rows()};
  assert.deepEqual(attachBefore, {box: '二', draft: '二', files: ['B.txt'], rows: ['一']});
  await page.waitForSelector('.msg-row.user [data-received]');
  observe('S02', 'Accepted');
  const attachAfter = {box: await value(), draft: await draftText(), files: await attached(), rows: await rows()};
  assert.deepEqual(attachAfter, attachBefore, pending + ': the receipt keeps the next attachment and draft');
  assert.deepEqual((await submissions()).map(call => ({kind: call.kind, text: call.text, files: call.files.map(file => file.name)})),
    [{kind: 'pictures', text: '一', files: ['A.txt']}]);
  await page.reload({waitUntil: 'load'});
  await page.waitForSelector('#splash', {hidden: true});
  await openInput();
  assert.equal(await value(), '二', pending + ': the next draft survives reopen after an attachment receipt');
  assert.equal(await draftText(), '二');
  assert.deepEqual(await attached(), []);
  assert.deepEqual(await rows(), ['一\n［附件：A.txt］']);
  scene.steps.push({step: 'attachment receipt keeps next draft and uploaded selection', attachBefore, attachAfter});

  await scenario('two-attachment-sends-keep-strict-sets', {autoBegin: false, blockMs: 600});
  await page.click(input);
  await attach('A.txt');
  await page.keyboard.sendCharacter('一');
  await page.evaluate(() => { window.sendFixture.frame = null; });
  await page.keyboard.press('Enter');
  const firstAttachmentFrame = await waitFrame();
  assertPainted(firstAttachmentFrame, '一');
  observe('S01', 'Sending');
  await attach('B.txt');
  await page.click(input);
  await page.keyboard.sendCharacter('二');
  await page.evaluate(() => { window.sendFixture.frame = null; });
  await page.keyboard.press('Enter');
  const secondAttachmentFrame = await waitFrame();
  assertPainted(secondAttachmentFrame, '二');
  await waitSubmissions(2);
  const attachmentCalls = await submissions();
  assert.deepEqual(attachmentCalls.map(call => ({kind: call.kind, text: call.text, files: call.files.map(file => file.name)})),
    [{kind: 'pictures', text: '一', files: ['A.txt']}, {kind: 'pictures', text: '二', files: ['B.txt']}],
    pending + ': each message submits only its own attachments');
  assert.deepEqual(await rows(), ['一', '二']);
  await page.waitForFunction(() => document.querySelectorAll('.msg-row.user [data-received]').length === 2, {timeout: 15000});
  await page.evaluate(() => window.sendFixture.flush());
  await page.waitForSelector('.msg-row.assistant');
  await delay(100);
  const attachmentHistory = await page.evaluate(() => JSON.parse(localStorage.getItem('fixture.sendHistory'))
    .filter(row => row.role === 'user').map(row => row.content));
  assert.deepEqual(attachmentHistory, ['一\n［附件：A.txt］', '二\n［附件：B.txt］']);
  scene.steps.push({step: 'two attachment sends keep strict attachment sets', attachmentCalls, attachmentHistory});

  await scenario('double-enter-submits-once', {autoBegin: false, blockMs: 2000});
  await page.click(input);
  await replace('只发一次');
  await page.evaluate(() => {
    window.sendFixture.frame = null;
    const box = document.getElementById('textInput');
    for (let i = 0; i < 2; i++) {
      box.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', code: 'Enter', bubbles: true, cancelable: true}));
    }
  });
  await waitSubmissions(1);
  await delay(100);
  assert.equal((await submissions()).length, 1, pending + ': two Enters submit once');
  await assertOne('只发一次');
  assert.equal(await value(), '');
  scene.steps.push({step: 'two Enters, one bubble', rows: await rows()});

  await scenario('two-quick-sends-keep-their-order', {autoBegin: false, blockMs: 300});
  await page.click(input);
  await replace('第一条');
  await page.evaluate(() => { window.sendFixture.frame = null; });
  await page.keyboard.press('Enter');
  await page.click(input);
  await page.keyboard.sendCharacter('第二条');
  await page.evaluate(() => { window.sendFixture.frame = null; });
  await page.keyboard.press('Enter');
  await waitSubmissions(2);
  assert.deepEqual((await submissions()).map(item => item.text), ['第一条', '第二条'],
    pending + ': quick sends reach the host in order');
  assert.deepEqual(await rows(), ['第一条', '第二条'], pending + ': both bubbles stay in order');
  await page.waitForFunction(() => window.sendFixture.seq >= 2, {timeout: 15000});
  await page.evaluate(() => window.sendFixture.flush());
  await page.waitForSelector('.msg-row.assistant');
  await delay(150);
  assert.deepEqual(await rows(), ['第一条', '第二条'], pending + ': no duplicate after both receipts');
  scene.steps.push({step: 'two quick sends kept their order', rows: await rows()});

  await scenario('voice-message-paints-before-host-receipt', {autoBegin: false, blockMs: 2000});
  await page.evaluate(async () => { (await import('/js/core/state.js')).state.recId = 'voice-1'; });
  const voiceFrame = await page.evaluate(() => new Promise(resolve => {
    const fixture = window.sendFixture;
    fixture.frame = null;
    const started = performance.now();
    fixture.observeFrame(started);
    window.Native.onCaptureText('voice-1', 'submission-1', '口述的一句话');
    requestAnimationFrame(() => resolve(fixture.frame));
  }));
  assertPainted(voiceFrame, '口述的一句话');
  observe('S01', 'Sending');
  await waitSubmissions(1);
  await page.waitForSelector('.msg-row.user [data-received]');
  assert.deepEqual(await submissions(), [{kind: 'voice', id: 'submission-1', text: '口述的一句话'}]);
  await assertOne('口述的一句话');
  await page.evaluate(() => window.sendFixture.flush());
  await page.waitForSelector('.msg-row.assistant');
  observe('S02', 'Accepted');

  await scenario('voice-pet-shows-before-save-while-previous-reply-runs', {autoBegin: false, blockMs: 0});
  await send('上一轮还在回答');
  await waitSubmissions(1);
  await page.evaluate(() => window.sendFixture.flush());
  await page.waitForSelector('.msg-row.assistant');
  await page.evaluate(() => window.sendFixture.emit('onChatToken', ['turn-1', '正在回答']));
  assert.equal(await busy(), true);
  const petSubmission = 'pet-submission-1';
  const petText = '桌宠听写的一句话';
  const petBeforeSave = await page.evaluate(({submission, text}) => new Promise(resolve => {
    const host = window.sendFixture;
    host.autoBegin = false;
    host.frame = null;
    const started = performance.now();
    host.observeFrame(started);
    window.__voicePending = host.petFinalize(submission, text, {delayMs: 250});
    const poll = () => {
      if (host.frame?.started === started) resolve({
        frame: {...host.frame},
        saved: host.saved.some(row => row.id === submission),
        submits: host.submissions.length,
        busy: document.querySelectorAll('.msg-row.assistant .bubble.streaming').length > 0
      });
      else requestAnimationFrame(poll);
    };
    requestAnimationFrame(poll);
  }), {submission: petSubmission, text: petText});
  assert.ok(petBeforeSave.frame.delta < 100, 'pet voice bubble must paint within 100 ms: ' + JSON.stringify(petBeforeSave));
  assert.equal(petBeforeSave.frame.hit, true, 'pet voice bubble hit the visible viewport');
  assert.equal(petBeforeSave.saved, false, 'the own bubble must not wait for host save');
  assert.equal(petBeforeSave.submits, 1, 'the host-submitted pet voice must not be submitted again by the page');
  assert.deepEqual(petBeforeSave.frame.rows, ['上一轮还在回答', petText]);
  assert.equal(petBeforeSave.busy, true);
  voiceObserve('VM01', 'Echoed');
  const reconnectPending = await page.evaluate(submission => {
    const host = window.sendFixture;
    const history = JSON.parse(localStorage.getItem('fixture.sendHistory'));
    window.ReductionChatStream.applySnapshot({signal: 'chatSnapshot', epoch: 'fixture', sequence: 1,
      history, active: {id: 'turn-1', originMessageId: 'line-1', content: '正在回答', phase: 'text', status: '回复中…', tools: []},
      speaking: false, playingId: null});
    return {
      rows: [...document.querySelectorAll('.msg-row.user .bubble')].map(node => node.textContent),
      pending: host.saved.some(row => row.id === submission),
      submits: host.submissions.length
    };
  }, petSubmission);
  assert.deepEqual(reconnectPending.rows, ['上一轮还在回答', petText]);
  assert.equal(reconnectPending.pending, false);
  assert.equal(reconnectPending.submits, 1);
  voiceObserve('VM09', 'Echoed');
  const petReceipt = await page.evaluate(() => window.__voicePending);
  assert.equal(petReceipt.accepted, true);
  await page.waitForFunction(() => document.querySelectorAll('.msg-row.user').length === 2 &&
    document.querySelectorAll('.msg-row.user')[1].querySelector('[data-received]') !== null);
  assert.equal(await page.evaluate(({id, text}) => {
    const messages = [...document.querySelectorAll('.msg-row.user .bubble')];
    const last = messages.at(-1);
    return last.textContent === text && window.sendFixture.accepted[id] !== undefined &&
      window.sendFixture.saved.filter(row => row.id === id && row.text === text).length === 1;
  }, {id: petSubmission, text: petText}), true);
  voiceObserve('VM02', 'Accepted');
  const acceptedReconnect = await page.evaluate(() => {
    const history = JSON.parse(localStorage.getItem('fixture.sendHistory'));
    window.ReductionChatStream.applySnapshot({signal: 'chatSnapshot', epoch: 'fixture', sequence: 2,
      history, active: {id: 'turn-1', originMessageId: 'line-1', content: '正在回答', phase: 'text', status: '回复中…', tools: []},
      speaking: false, playingId: null});
    return [...document.querySelectorAll('.msg-row.user .bubble')].map(node => node.textContent);
  });
  assert.deepEqual(acceptedReconnect, ['上一轮还在回答', petText]);
  voiceObserve('VM08', 'Accepted');
  await page.evaluate(() => window.sendFixture.finish('turn-1'));
  await page.evaluate(() => window.sendFixture.flush());
  await page.waitForSelector('.msg-row.assistant');
  await page.evaluate(() => window.sendFixture.finish('turn-2'));
  assert.deepEqual(await rows(), ['上一轮还在回答', petText]);
  voiceObserve('VM06', 'Replied');
  const afterReconnect = await page.evaluate(() => {
    const history = JSON.parse(localStorage.getItem('fixture.sendHistory'));
    window.ReductionChatStream.applySnapshot({signal: 'chatSnapshot', epoch: 'fixture', sequence: 2,
      history, active: null, speaking: false, playingId: null});
    return [...document.querySelectorAll('.msg-row.user .bubble')].map(node => node.textContent);
  });
  assert.deepEqual(afterReconnect, ['上一轮还在回答', petText]);
  voiceObserve('VM10', 'Replied');
  finishVoiceTrace();
  assert.deepEqual(page.previewErrors, []);

  await scenario('voice-page-mic-fails-then-retries-same-submission', {autoBegin: false, blockMs: 120});
  const retrySubmission = 'page-retry-submission';
  const retryText = '重试的一句话';
  await page.evaluate(({capture, submission}) => {
    const state = document.querySelector('#textInput');
    window.__retryCapture = capture;
    return import('/js/core/state.js').then(module => { module.state.recId = capture; });
  }, {capture: 'capture-retry', submission: retrySubmission});
  const failedFrame = await page.evaluate(({capture, submission, text}) => new Promise(resolve => {
    const host = window.sendFixture;
    host.reject = true;
    host.frame = null;
    const started = performance.now();
    host.observeFrame(started);
    host.hostPageFinalize(capture, submission, text);
    const poll = () => host.frame?.started === started ? resolve({...host.frame}) : requestAnimationFrame(poll);
    requestAnimationFrame(poll);
  }), {capture: 'capture-retry', submission: retrySubmission, text: retryText});
  assertPainted(failedFrame, retryText);
  voiceObserve('VM01', 'Echoed');
  await waitSubmissions(1);
  await page.waitForFunction(() => document.querySelectorAll('.msg-row.user').length === 0);
  await page.evaluate(id => window.Native.onError(id, '保存对话失败，请重试'), retrySubmission);
  await page.waitForFunction(() => !document.getElementById('toast').classList.contains('hidden'));
  assert.deepEqual(await rows(), []);
  voiceObserve('VM03', 'Refused');
  await page.evaluate(() => { window.sendFixture.reject = false; });
  const retried = await page.evaluate(({capture, submission, text}) => new Promise(resolve => {
    const host = window.sendFixture;
    host.frame = null;
    const started = performance.now();
    host.observeFrame(started);
    host.hostPageFinalize(capture, submission, text);
    const poll = () => host.frame?.started === started ? resolve({...host.frame}) : requestAnimationFrame(poll);
    requestAnimationFrame(poll);
  }), {capture: 'capture-retry', submission: retrySubmission, text: retryText});
  assertPainted(retried, retryText);
  voiceObserve('VM04', 'Echoed');
  await waitSubmissions(2);
  await page.waitForSelector('.msg-row.user [data-received]');
  assert.deepEqual(await rows(), [retryText]);
  const retryHistory = await page.evaluate(() => JSON.parse(localStorage.getItem('fixture.sendHistory')));
  assert.deepEqual(retryHistory.map(row => row.content), [retryText]);
  assert.equal(await page.evaluate(() => window.sendFixture.submissions.filter(row => row.id === 'page-retry-submission').length), 2);
  voiceObserve('VM02', 'Accepted');
  finishVoiceTrace();
  assert.deepEqual(page.previewErrors, []);

  await scenario('voice-pet-merges-into-running-turn', {autoBegin: true, blockMs: 0});
  await send('第一句');
  await waitSubmissions(1);
  await page.waitForSelector('.msg-row.assistant');
  await page.evaluate(() => window.sendFixture.emit('onChatToken', ['turn-1', '正在回答']));
  const mergeSubmission = 'pet-merge-1';
  const mergeText = '并入这一轮';
  const mergeFrame = await page.evaluate(({submission, text}) => new Promise(resolve => {
    const host = window.sendFixture;
    host.autoBegin = false;
    host.frame = null;
    const started = performance.now();
    host.observeFrame(started);
    window.__mergePending = host.petFinalize(submission, text, {delayMs: 40});
    const poll = () => host.frame?.started === started ? resolve({...host.frame}) : requestAnimationFrame(poll);
    requestAnimationFrame(poll);
  }), {submission: mergeSubmission, text: mergeText});
  assertPainted(mergeFrame, mergeText);
  voiceObserve('VM01', 'Echoed');
  const mergedReceipt = await page.evaluate(() => window.__mergePending);
  await page.waitForFunction(() => document.querySelectorAll('.msg-row.user').length === 2);
  voiceObserve('VM02', 'Accepted');
  await page.evaluate(({lineId, text}) => {
    const host = window.sendFixture;
    host.queue.length = 0;
    const lines = JSON.parse(localStorage.getItem('fixture.sendHistory'));
    const row = lines.find(item => item.id === lineId);
    row.merged = true;
    localStorage.setItem('fixture.sendHistory', JSON.stringify(lines));
    host.emit('onMessageMerged', [lineId, text]);
  }, {lineId: mergedReceipt.lineId, text: mergeText});
  await page.waitForFunction(() => document.querySelectorAll('.msg-row.user')[1]?.querySelector('[data-merged]')?.textContent === '已并入正在处理的这一轮');
  assert.equal(await page.$$eval('.msg-row.assistant', nodes => nodes.length), 1);
  voiceObserve('VM05', 'Merged');
  await page.evaluate(() => window.sendFixture.finish('turn-1'));
  assert.equal(await page.$$eval('.msg-row.user', nodes =>
    nodes[1].querySelector('[data-merged]')?.textContent ?? null), '已并入正在处理的这一轮');
  voiceObserve('VM07', 'Replied');
  const mergedReload = await page.evaluate(() => {
    const history = JSON.parse(localStorage.getItem('fixture.sendHistory'));
    window.ReductionChatStream.applySnapshot({signal: 'chatSnapshot', epoch: 'fixture', sequence: 3,
      history, active: null, speaking: false, playingId: null});
    return [...document.querySelectorAll('.msg-row.user')].map(row =>
      row.querySelector('[data-merged]')?.textContent ?? null);
  });
  assert.deepEqual(mergedReload, [null, '已并入正在处理的这一轮']);
  voiceObserve('VM10', 'Replied');
  finishVoiceTrace();
  assert.deepEqual(page.previewErrors, []);

  await scenario('voice-page-mic-two-identical-phrases-and-late-receipt', {autoBegin: false, blockMs: 120});
  const phrase = '同一句话';
  for (let index = 0; index < 2; index++) {
    const submission = 'page-same-' + index;
    const capture = 'capture-same-' + index;
    await page.evaluate(async ({capture}) => {
      const {state} = await import('/js/core/state.js');
      state.recId = capture;
    }, {capture});
    await page.evaluate(({capture, submission}) => { window.sendFixture.frame = null; void capture; void submission; }, {capture, submission});
    const injected = await page.evaluate(({capture, submission, text}) => new Promise(resolve => {
      const host = window.sendFixture;
      host.frame = null;
      const started = performance.now();
      host.observeFrame(started);
      host.hostPageFinalize(capture, submission, text);
      const poll = () => host.frame?.started === started ? resolve({...host.frame}) : requestAnimationFrame(poll);
      requestAnimationFrame(poll);
    }), {capture, submission, text: phrase});
    assertPainted(injected, phrase);
    voiceObserve('VM01', 'Echoed');
    await page.waitForFunction(count => window.sendFixture.submissions.length >= count, {timeout: 15000}, index + 1);
    await page.waitForFunction(count => document.querySelectorAll('.msg-row.user [data-received]').length === count, {timeout: 15000}, index + 1);
    assert.deepEqual(await rows(), Array(index + 1).fill(phrase));
    voiceObserve('VM02', 'Accepted');
    finishVoiceTrace();
  }
  const identicalMessages = await page.evaluate(async () => {
    const {state} = await import('/js/core/state.js');
    return {
      ids: state.messages.filter(message => message.role === 'user').map(message => message.id),
      submissions: window.sendFixture.submissions.map(row => [row.id, row.text]),
      history: JSON.parse(localStorage.getItem('fixture.sendHistory')).map(row => [row.id, row.content])
    };
  });
  assert.equal(identicalMessages.ids.length, 2);
  assert.equal(new Set(identicalMessages.ids).size, 2);
  assert.equal(identicalMessages.history.length, 2);
  assert.equal(new Set(identicalMessages.history.map(row => row[0])).size, 2);
  assert.deepEqual(identicalMessages.history.map(row => row[1]), [phrase, phrase]);
  assert.deepEqual(identicalMessages.submissions, [['page-same-0', phrase], ['page-same-1', phrase]]);
  await page.evaluate(() => window.sendFixture.flush());
  await page.waitForFunction(() => document.querySelectorAll('.msg-row.assistant').length >= 1);
  assert.deepEqual(await rows(), [phrase, phrase]);
  assert.deepEqual(page.previewErrors, []);

  await scenario('voice-finalization-latency-samples', {autoBegin: false, blockMs: 0});
  const voicePerformance = await page.evaluate(async () => {
    const host = window.sendFixture;
    const {state} = await import('/js/core/state.js');
    host.autoBegin = false;
    const samples = {pet: [], page: []};
    async function frameOf(inject) {
      return new Promise(resolve => {
        host.frame = null;
        const started = performance.now();
        host.observeFrame(started);
        const saving = inject(started);
        const poll = () => host.frame?.started === started ? resolve({started, frame: {...host.frame}, saving}) : requestAnimationFrame(poll);
        requestAnimationFrame(poll);
      });
    }
    for (let index = 0; index < 20; index++) {
      const submission = 'perf-pet-' + index;
      const text = '桌宠性能样本 ' + index;
      const observed = await frameOf(() => host.petFinalize(submission, text, {delayMs: 0}));
      const receipt = await observed.saving;
      samples.pet.push({firstFrame: observed.frame.delta, saveMs: receipt.saveAt - observed.started,
        hit: observed.frame.hit, text});
    }
    for (let index = 0; index < 20; index++) {
      const submission = 'perf-page-' + index;
      const capture = 'capture-' + submission;
      const text = '对话页性能样本 ' + index;
      state.recId = capture;
      const observed = await frameOf(() => { host.hostPageFinalize(capture, submission, text); return host.waitSaved(submission); });
      const saved = await observed.saving;
      samples.page.push({firstFrame: observed.frame.delta, saveMs: saved.at - observed.started,
        hit: observed.frame.hit, text});
    }
    const keyboard = [];
    const input = document.getElementById('textInput');
    if (!input.checkVisibility()) document.getElementById('micBtn').click();
    for (let index = 0; index < 20; index++) {
      const text = '键盘性能样本 ' + index;
      input.value = text;
      input.dispatchEvent(new Event('input', {bubbles: true}));
      await new Promise(resolve => setTimeout(resolve, 0));
      host.frame = null;
      input.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', code: 'Enter', bubbles: true, cancelable: true}));
      const frame = await new Promise(resolve => {
        const poll = () => host.frame ? resolve(host.frame) : requestAnimationFrame(poll);
        requestAnimationFrame(poll);
      });
      const saved = await host.waitSaved('text:' + text);
      keyboard.push({firstFrame: frame.delta, saveMs: saved.at - frame.started,
        hit: frame.hit, text});
    }
    samples.keyboard = keyboard;
    return samples;
  });
  const summarize = rows => {
    const frame = stats(rows.map(row => row.firstFrame));
    const save = stats(rows.map(row => row.saveMs));
    for (const row of rows) {
      assert.ok(row.firstFrame < 100, 'finalization to own message frame must be under 100 ms: ' + JSON.stringify(row));
      assert.equal(row.hit, true, 'own message is visibly on screen: ' + JSON.stringify(row));
      assert.ok(Number.isFinite(row.saveMs) && row.saveMs >= 0, 'host save time recorded: ' + JSON.stringify(row));
    }
    return {samples: rows, firstFrameMs: frame, saveMs: save};
  };
  report.voiceLatency = {
    pet: summarize(voicePerformance.pet),
    page: summarize(voicePerformance.page),
    keyboard: summarize(voicePerformance.keyboard)
  };
  scene.steps.push({step: 'voice finalization latency samples', pet: report.voiceLatency.pet.firstFrameMs,
    page: report.voiceLatency.page.firstFrameMs, keyboard: report.voiceLatency.keyboard.firstFrameMs});
  assert.deepEqual(page.previewErrors, []);

  async function runVoiceMeasurement(id, {mode = 'page', blockMs = 150, backgroundReturn = false, seedHistory} = {}) {
    await scenario(id, {autoBegin: false, blockMs, seedHistory, openInput: mode === 'page' && !seedHistory});
    const text = '首次可见语音 ' + id;
    const submission = 'first-paint-' + id;
    const result = await measureVoiceFirstPaint({mode, blockMs, backgroundReturn, submission, text});
    assert.ok(result.bubbleFirstVisibleMs >= 0 && result.bubbleFirstVisibleMs < 100,
      id + ': VM01 finalization to first visible bubble: ' + JSON.stringify(result));
    assert.ok(result.bindingMs >= 0 && result.replyVisibleMs >= result.bindingMs,
      id + ': ordered finalize -> bubble -> binding -> reply timing: ' + JSON.stringify(result));
    assert.equal(result.bubbleText, text, id + ': VM01 bubble text');
    assert.equal(result.receiptText, '已收到', id + ': VM02 same bubble bound to a persisted message');
    assert.equal(result.sameBubble, true, id + ': VM02 keeps the same bubble');
    assert.equal(result.oneRow, 1, id + ': one own message row');
    assert.ok(result.replyText.includes('收到'), id + ': assistant reply became visible: ' + JSON.stringify(result));
    voiceObserve('VM01', 'Echoed');
    voiceObserve('VM02', 'Accepted');
    voiceObserve('VM06', 'Replied');
    finishVoiceTrace();
    const row = {
      scenario: id, edge: ['VM01', 'VM02', 'VM06'], mode, backgroundReturn,
      foreground: !backgroundReturn && !seedHistory,
      coldStartHistory: seedHistory ? seedHistory.length : 0,
      finalizeToBubbleFirstVisibleMs: result.bubbleFirstVisibleMs,
      finalizeToPersistedBindingMs: result.bindingMs,
      finalizeToReplyVisibleMs: result.replyVisibleMs,
      bindingToReplyVisibleMs: result.replyFromBindingMs,
      maxBlockMs: result.maxBlockMs,
      longTasks: result.longTasks,
      sameBubble: result.sameBubble,
      oneRow: result.oneRow,
      hostSaveDelayMs: blockMs
    };
    report.voiceFirstPaint.push(row);
    scene.steps.push({step: 'voice first visible measurement', ...row});
    assert.deepEqual(page.previewErrors, []);
    return result;
  }

  await runVoiceMeasurement('voice-first-paint-foreground', {mode: 'page'});
  await runVoiceMeasurement('voice-first-paint-foreground-pet', {mode: 'pet'});
  await runVoiceMeasurement('voice-first-paint-background-return', {mode: 'page', backgroundReturn: true});

  async function runMaximizeMeasurement(id, {backgroundReturn = false, seedHistory, coldStart = false, voiceAfter = false} = {}) {
    await scenario(id, {seedHistory, openInput: false});
    if (!coldStart) {
      await page.waitForFunction(() => document.querySelectorAll('#messages .msg-row').length >= 80, {timeout: 15000});
    }
    const result = await measureMaximize({backgroundReturn, expectedHistoryRows: 80});
    assert.equal(result.historyRows, 80, id + ': 80 history messages remain rendered');
    assert.ok(result.newWidth > result.oldWidth + 100, id + ': page adopted the wider window: ' + JSON.stringify(result));
    assert.ok(result.firstAdoptMs >= 0 && result.firstCorrectFrameMs >= result.firstAdoptMs,
      id + ': first width adoption precedes first correct frame: ' + JSON.stringify(result));
    assert.equal(result.allBubblesInViewport, true, id + ': every rendered bubble fits the new width');
    assert.deepEqual(page.previewErrors, []);
    const row = {
      scenario: id, backgroundReturn, coldStart, historyRows: result.historyRows,
      oldWidth: result.oldWidth, newWidth: result.newWidth, innerWidth: result.innerWidth,
      maximizeToFirstWidthMs: result.firstAdoptMs,
      maximizeToFirstCorrectFrameMs: result.firstCorrectFrameMs,
      resizeEventMs: result.resizeEventMs,
      maxBlockMs: result.maxBlockMs,
      maxFrameGapMs: result.maxFrameGapMs,
      longTasks: result.longTasks,
      viewport: 'headless browser viewport 1050x780 -> 1600x1000; not a real Windows host window'
    };
    report.maximizeFirstPaint.push(row);
    scene.steps.push({step: 'maximize first paint measurement', ...row});
    if (voiceAfter) {
      const text = '冷启动最大化语音';
      const submission = 'first-paint-cold-maximized';
      const voice = await measureVoiceFirstPaint({mode: 'page', blockMs: 150, submission, text});
      assert.ok(voice.bubbleFirstVisibleMs >= 0 && voice.bubbleFirstVisibleMs < 100,
        'voice-first-paint-cold-80-history-maximized: VM01 timing: ' + JSON.stringify(voice));
      assert.ok(voice.bindingMs >= 0 && voice.replyVisibleMs >= voice.bindingMs,
        'voice-first-paint-cold-80-history-maximized: ordered timing: ' + JSON.stringify(voice));
      assert.equal(voice.bubbleText, text);
      assert.equal(voice.receiptText, '已收到');
      assert.equal(voice.sameBubble, true);
      assert.equal(voice.oneRow, 1);
      voiceObserve('VM01', 'Echoed');
      voiceObserve('VM02', 'Accepted');
      voiceObserve('VM06', 'Replied');
      finishVoiceTrace();
      const voiceRow = {
        scenario: 'voice-first-paint-cold-80-history-maximized', edge: ['VM01', 'VM02', 'VM06'],
        mode: 'page', backgroundReturn: false, foreground: false, coldStartHistory: 80,
        finalizeToBubbleFirstVisibleMs: voice.bubbleFirstVisibleMs,
        finalizeToPersistedBindingMs: voice.bindingMs,
        finalizeToReplyVisibleMs: voice.replyVisibleMs,
        bindingToReplyVisibleMs: voice.replyFromBindingMs,
        maxBlockMs: voice.maxBlockMs, longTasks: voice.longTasks,
        sameBubble: voice.sameBubble, oneRow: voice.oneRow, hostSaveDelayMs: 150
      };
      report.voiceFirstPaint.push(voiceRow);
      scene.steps.push({step: 'voice first visible measurement', ...voiceRow});
      assert.deepEqual(page.previewErrors, []);
    }
  }

  await runMaximizeMeasurement('maximize-foreground-80-history', {seedHistory: historyEighty});
  await runMaximizeMeasurement('maximize-background-return-80-history', {seedHistory: historyEighty, backgroundReturn: true});
  await runMaximizeMeasurement('maximize-cold-start-80-history', {seedHistory: historyEighty, coldStart: true, voiceAfter: true});

  report.firstPaintLimits = {
    unmeasured: [
      '真实 Windows 宿主窗口尺寸、DPI 缩放、系统标题栏与任务栏占用',
      '系统窗口最大化/还原事件触发到 WebView2/Chromium 实际呈现的真实帧时刻',
      '真实窗口最小化、遮挡、系统挂起后的后台切回及焦点变化',
      '真实麦克风按键、音频设备租约、桌宠原生窗口和真实桌面宠显隐',
      '真实显示器上的肉眼可见性与首帧，需要真人或真实窗口录屏/追踪'
    ],
    requiredForRealHost: [
      '在 Windows 10/11 宿主用隔离个人库打开当前候选，记录实际窗口/客户区尺寸、DPI 和最大化前后坐标',
      '用系统窗口操作最大化，同时采集宿主与 WebView 事件、主线程长任务和屏幕录制首帧',
      '重复前台最大化、最小化/后台切回后最大化、冷启动加载 80 条历史并最大化',
      '由真人确认气泡首次可见、同一气泡绑定和回复可见，并由宿主回执核对持久身份'
    ],
    browserFixture: '无头 Chromium 视口、合成历史、合成宿主回执；只改变浏览器视口，不使用 CSS/浏览器缩放冒充窗口尺寸'
  };

  await scenario('empty-text-and-attachments', {autoBegin: false, blockMs: 2000});
  const beforeEmpty = await page.evaluate(() => window.sendFixture.submissions.length);
  await send('');
  await delay(100);
  assert.equal((await submissions()).length, beforeEmpty, pending + ': empty text is not submitted');
  assert.deepEqual(await rows(), []);
  assert.equal(await disabled(), true);
  await page.evaluate(async base64 => {
    const chatPictures = await import('/js/features/chat/pictures.js');
    const bytes = Uint8Array.from(atob(base64), char => char.charCodeAt(0));
    await chatPictures.add([new File([bytes], '截图.png', {type: 'image/png'})]);
  }, png);
  await page.waitForFunction(async () => !(await import('/js/core/state.js')).state.loadingAttachments);
  assert.equal(await disabled(), false, pending + ': an attachment can be sent without text');
  await page.evaluate(() => { window.sendFixture.frame = null; });
  await page.keyboard.press('Enter');
  const picturesFrame = await waitFrame();
  assertPainted(picturesFrame, '');
  observe('S01', 'Sending');
  await waitSubmissions(beforeEmpty + 1);
  const calls = await submissions();
  assert.equal(calls.length, beforeEmpty + 1);
  const pictureCall = calls.at(-1);
  assert.equal(pictureCall.kind, 'pictures');
  assert.equal(pictureCall.text, '');
  assert.deepEqual(pictureCall.files.map(file => file.name), ['截图.png']);
  assert.deepEqual(await rows(), ['']);
  assert.equal(await picturesInBubbles(), 1, pending + ': picture shown before the receipt');
  assert.equal(await value(), '');
  assert.equal(await page.$$eval('#pictureStrip .picture-thumb', nodes => nodes.length), 0);
  await page.evaluate(() => window.sendFixture.flush());
  await page.waitForSelector('.msg-row.assistant');
  assert.deepEqual(await rows(), ['［附件：截图.png］'], pending + ': attachment labels replace the placeholder once');
  assert.equal(await picturesInBubbles(), 1);
  observe('S02', 'Accepted');
  scene.steps.push({step: 'attachment-only send', rows: await rows(), pictures: await picturesInBubbles()});

  await scenario('expand-keeps-the-main-thread-responsive', {
    seedHistory: [
      {id:'expand-origin', at:1, role:'user', content:'展开我'},
      {id:'expand-target', at:2, role:'assistant', speech:'摘要内容', content:'完整正文\n\n第二段',
       cards:[{title:'报告卡', href:'#card=card-1'}]}
    ]
  });
  await page.waitForSelector('.bubble-expand');
  await page.evaluate(() => {
    window.sendFixture.longTasks.length = 0;
    window.sendFixture.loadHistoryCalls = 0;
    window.sendFixture.loadDelayMs = 150;
    window.dispatchEvent(new CustomEvent('reduction-open-reply', {detail:'expand-target'}));
  });
  await page.waitForSelector('.assistant-detail:not(.hidden)', {visible:true});
  await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
  const expandEvidence = await page.evaluate(() => ({
    longTasks: window.sendFixture.longTasks.slice(),
    loadHistoryCalls: window.sendFixture.loadHistoryCalls,
    cards: [...document.querySelectorAll('.reply-card-links a')].map(a => [a.textContent, a.getAttribute('href')])
  }));
  assert.equal(expandEvidence.loadHistoryCalls, 0, pending + ': expanding must not call sync loadHistory');
  assert.ok(Math.max(0, ...expandEvidence.longTasks) <= 100,
    pending + ': no main-thread task over 100 ms while expanding ' + JSON.stringify(expandEvidence.longTasks));
  assert.deepEqual(expandEvidence.cards, [['报告卡', '#card=card-1']], pending + ': reply card links listed below');
  scene.steps.push({step:'expand without synchronous host read', expandEvidence});
  assert.deepEqual(page.previewErrors, []);

  const replyCards = await readDocumentedMachine(new URL('../../../../../docs/plugin/standard/chat.md', import.meta.url), {
    section: '回复下方的卡片链接',
    labels: {
      CL01: '有已核实成品或本轮工具回执里的卡片',
      CL02: '没有软件已知的卡片',
      CL03: '刷新或重启读回同一条记录',
      CL04: '正文只写卡片名或链接不改变这一行',
    }
  });
  await scenario('reply-card-links-follow-the-saved-record', {
    seedHistory: [
      {id:'origin', at:1, role:'user', content:'请整理'},
      {id:'linked', at:2, role:'assistant', speech:'交付完成。', spoken:'交付完成。', content:'交付完成。',
       cards:[{title:'甲',href:'#card=card-a'},{title:'乙',href:'#card=card-b'},{title:'甲重复',href:'#card=card-a'}]},
      {id:'name-only', at:3, role:'assistant', speech:'卡片叫甲。', spoken:'卡片叫甲。', content:'卡片叫甲。'},
      {id:'body-link', at:4, role:'assistant', speech:'正文自己写[丙](#card=card-c)。', spoken:'正文自己写丙。',
       content:'正文自己写[丙](#card=card-c)。'},
      {id:'plain', at:5, role:'assistant', speech:'好了。', spoken:'好了。', content:'好了。'}
    ]
  });
  const readReplyCards = () => page.$$eval('.msg-row.assistant .bubble', nodes => nodes.map(bubble => ({
    row: bubble.querySelector('.reply-card-links')
      ? [...bubble.querySelectorAll('.reply-card-links a')].map(a => [a.textContent, a.getAttribute('href')]) : null,
    all: [...bubble.querySelectorAll('a[href^="#card="]')].map(a => [a.textContent, a.getAttribute('href')])
  })));
  const linked = [['甲','#card=card-a'],['乙','#card=card-b']];
  let cardsView = await readReplyCards();
  assert.equal(cardsView.length, 4);
  assert.deepEqual(cardsView[0], {row: linked, all: linked}, pending + ': task cards listed once below the reply');
  assert.deepEqual(cardsView[1], {row: null, all: []}, pending + ': a card name in the body adds no row');
  assert.deepEqual(cardsView[2], {row: null, all: [['丙','#card=card-c']]}, pending + ': body link is not the row source');
  assert.deepEqual(cardsView[3], {row: null, all: []}, pending + ': no cards means no row');
  const replyCardTraces = [
    [{event:'CL01', state:'Linked'}, {event:'CL03', state:'Linked'}],
    [{event:'CL02', state:'Hidden'}],
    [{event:'CL02', state:'Hidden'}, {event:'CL04', state:'Hidden'}],
  ];
  await page.reload({waitUntil:'load'});
  await page.waitForSelector('#splash', {hidden:true});
  await page.waitForSelector('.msg-row.assistant .bubble', {visible:true});
  cardsView = await readReplyCards();
  assert.deepEqual(cardsView.map(row => row.row), [linked, null, null, null], pending + ': reload keeps the same card rows');
  assert.deepEqual(page.previewErrors, []);
  report.replyCardLinks = replyCards.machine.verifyCoverage(replyCardTraces);
  scene.steps.push({step:'reply cards come from the saved record', cardsView, machine: report.replyCardLinks});

  const replyUndo = await readDocumentedMachine(new URL('../../../../../docs/plugin/standard/chat.md', import.meta.url), {
    section: '回复下方的撤销入口',
    labels: {
      RU01: '回复里这张卡的改动仍可撤销',
      RU02: '同一回复再次改这张卡，仍只有这一个入口',
      RU03: '点撤销且卡片仍是这条回复最后改完的版本',
      RU04: '卡片之后被改过、不存在或版本已变',
      RU05: '重新渲染或刷新对话',
      RU06: '旧对话只有旧的逐次撤销记录',
      RU07: '两条回复各改一次同一张卡，较早回复的撤销不显示',
    }
  });
  const undoA = {title:'报告卡', href:'#card=card-a', beforeRevision:'a'.repeat(64)};
  const undoB = {title:'乙卡', href:'#card=card-b', beforeRevision:'b'.repeat(64)};
  await scenario('reply-undo-one-entry-per-card-and-hidden-when-unusable', {
    seedHistory: [
      {id:'undo-origin', at:1, role:'user', content:'改一下'},
      {id:'undo-old', at:2, role:'assistant', speech:'旧回复。', spoken:'旧回复。', content:'旧回复。',
       cards:[{title:'报告卡',href:'#card=card-a'}]},
      {id:'undo-older-same-card', at:3, role:'assistant', speech:'更早改过报告卡。', spoken:'更早改过报告卡。', content:'更早改过报告卡。',
       cards:[{title:'报告卡',href:'#card=card-a'}]},
      {id:'undo-a', at:4, role:'assistant', speech:'改好了。', spoken:'改好了。', content:'改好了。',
       cards:[{title:'报告卡',href:'#card=card-a'}], undos:[undoA]},
      {id:'undo-b', at:5, role:'assistant', speech:'又改了。', spoken:'又改了。', content:'又改了。',
       cards:[{title:'乙卡',href:'#card=card-b'}], undos:[undoB]},
      {id:'undo-none', at:6, role:'assistant', speech:'没改卡。', spoken:'没改卡。', content:'没改卡。'}
    ]
  });
  const undoButtons = () => page.$$eval('.msg-row.assistant .bubble', bubbles => bubbles.map(bubble => {
    const button = bubble.querySelector('.reply-card-undo');
    return button ? {text: button.textContent, disabled: button.disabled,
      cardId: button.dataset.cardId, revision: button.dataset.revision} : null;
  }));
  const undoText = () => page.$$eval('.msg-row.assistant .bubble', bubbles => bubbles.map(b => b.textContent).join('\n'));
  const assertNoUnavailable = async message => {
    const text = await undoText();
    assert(!/卡片已改过|无法撤销/.test(text), message + ': no unavailable explanation text is shown');
  };
  let buttons = await undoButtons();
  assert.deepEqual(buttons, [
    null,
    null,
    {text:'撤销', disabled:false, cardId:'card-a', revision:'a'.repeat(64)},
    {text:'撤销', disabled:false, cardId:'card-b', revision:'b'.repeat(64)},
    null
  ], pending + ': one undo entry per card and no entry for an old or unchanged reply');
  await assertNoUnavailable(pending);
  const traceA = [{event:'RU01', state:'Valid'}];
  const traceB = [{event:'RU01', state:'Valid'}];
  const traceOld = [{event:'RU06', state:'Hidden'}];
  const traceOlder = [{event:'RU07', state:'Hidden'}];
  await page.reload({waitUntil:'load'});
  await page.waitForSelector('#splash', {hidden:true});
  await page.waitForSelector('.msg-row.assistant .bubble', {visible:true});
  buttons = await undoButtons();
  assert.deepEqual(buttons.map(button => button?.cardId ?? null), [null, null, 'card-a', 'card-b', null]);
  traceA.push({event:'RU02', state:'Valid'});
  await page.evaluate(() => { window.sendFixture.undoResult = 'saved'; });
  await page.click('.reply-card-undo[data-card-id="card-a"]');
  await page.waitForFunction(() => document.querySelector('.reply-card-undo[data-card-id="card-a"]')?.textContent === '已撤销');
  const firstRequest = await page.evaluate(() => window.sendFixture.undoRequests[0]);
  assert.deepEqual({cardId:firstRequest.cardId, beforeRevision:firstRequest.beforeRevision},
    {cardId:'card-a', beforeRevision:'a'.repeat(64)});
  assert.equal('revision' in firstRequest, false);
  traceA.push({event:'RU03', state:'Undone'});
  const afterUndo = await undoButtons();
  assert.equal(afterUndo[2].text, '已撤销');
  assert.equal(afterUndo[2].disabled, true);
  assert.equal(afterUndo[3].text, '撤销');
  await page.reload({waitUntil:'load'});
  await page.waitForSelector('#splash', {hidden:true});
  await page.waitForSelector('.msg-row.assistant .bubble', {visible:true});
  buttons = await undoButtons();
  assert.deepEqual(buttons.map(button => button?.cardId ?? null), [null, null, null, 'card-b', null]);
  traceA.push({event:'RU05', state:'Hidden'});
  await page.evaluate(() => { window.sendFixture.undoResult = 'version_conflict'; });
  await page.click('.reply-card-undo[data-card-id="card-b"]');
  await page.waitForFunction(() => !document.querySelector('.reply-card-undo[data-card-id="card-b"]'));
  traceB.push({event:'RU04', state:'Hidden'});
  await assertNoUnavailable(pending + ' after conflict');
  await page.reload({waitUntil:'load'});
  await page.waitForSelector('#splash', {hidden:true});
  await page.waitForSelector('.msg-row.assistant .bubble', {visible:true});
  buttons = await undoButtons();
  assert.deepEqual(buttons, [null, null, null, null, null]);
  await assertNoUnavailable(pending + ' after reload');
  report.replyUndo = replyUndo.machine.verifyCoverage([traceA, traceB, traceOld, traceOlder]);
  assert.throws(() => replyUndo.machine.verifyTrace([{event: 'RU01', state: 'Undone'}]),
    error => /RU01/.test(error.message));
  assert.deepEqual(page.previewErrors, []);
  scene.steps.push({step:'reply undo entries fold per card, hide when unusable and survive reload',
    buttons, machine:report.replyUndo});

  if (trace.length) traces.push([...trace]);
  report.covered = machine.verifyCoverage(traces);
  finishVoiceTrace();
  report.voiceCovered = voiceDiagram.machine.verifyCoverage(voiceTraces).sort();
  report.mergedCovered = mergedDiagram.machine.verifyCoverage(mergedTraces).sort();
  assert.throws(() => voiceDiagram.machine.verifyTrace([{event: 'VM01', state: 'Accepted'}]),
    error => /VM01/.test(error.message));
  report.voiceNegativeControl = 'VM01 with wrong observed state is rejected';
  assert.throws(() => mergedDiagram.machine.verifyTrace([{event: 'CH01', state: 'Merged'}]),
    error => /CH01/.test(error.message));
  report.mergedNegativeControl = 'CH01 with wrong observed state is rejected';
  report.status = 'passed';
} catch (error) {
  report.status = 'failed';
  report.operation = pending;
  report.error = [pending, error.stack].filter(Boolean).join('\n');
  if (error.code === 'ERR_ASSERTION') report.comparison = {expected: error.expected, actual: error.actual};
  if (page && !page.isClosed()) await page.screenshot({path: path.join(dir, 'failure.png')}).catch(() => {});
  process.exitCode = 1;
} finally {
  await preview?.close();
  await fs.writeFile(path.join(dir, 'report.json'), JSON.stringify(report, null, 2) + '\n');
}
console.log('Chat send immediate ' + report.status + ' — ' + dir);
if (report.error) console.error(report.error);
