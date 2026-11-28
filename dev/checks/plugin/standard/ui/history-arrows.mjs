import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { readAsset } from '../../../support/browser/read-asset.mjs';
import puppeteer from 'puppeteer-core';
import { previewSettings } from '../../../support/browser/settings-fixture.mjs';

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, '../../../../../build/generated/webAssets');
const chrome = process.env.CHROME_PATH || (fs.existsSync('/tmp/chromium') ? '/tmp/chromium' : '/usr/bin/google-chrome');
const mime = {
  '.html': 'text/html; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.png': 'image/png',
  '.woff': 'font/woff',
  '.woff2': 'font/woff2',
  '.ttf': 'font/ttf'
};

const server = http.createServer((req, res) => {
  const requestPath = decodeURIComponent((req.url || '/').split('?')[0]);
  const file = path.resolve(root, '.' + (requestPath === '/' ? '/index.html' : requestPath));
  if (!file.startsWith(root)) {
    res.writeHead(403).end();
    return;
  }
  readAsset(root, file, (error, data) => {
    if (error) {
      res.writeHead(404).end('not found');
      return;
    }
    res.writeHead(200, { 'Content-Type': mime[path.extname(file)] || 'application/octet-stream' });
    res.end(data);
  });
});

await new Promise((resolve) => server.listen(8767, '127.0.0.1', resolve));

const browser = await puppeteer.launch({
  executablePath: chrome,
  headless: 'shell',
  args: ['--no-sandbox', '--disable-dev-shm-usage']
});
const page = await browser.newPage();
await page.setViewport({ width: 412, height: 915, deviceScaleFactor: 2, isMobile: true, hasTouch: true });

const errors = [];
page.on('pageerror', (error) => errors.push(error.message));
page.on('console', (message) => {
  if (message.type() === 'error') errors.push(message.text());
});

await page.evaluateOnNewDocument(settings => {
  window.__sends = [];
  window.__reply = 0;
  const history = [];
  window.Android = {
    loadSettings: () => JSON.stringify(window.__savedSettings ?? settings),
    saveSettings: () => true,
    listCards: () => '[]',
    readCard: () => '',
    cardPurpose: () => '',
    loadHistory: () => JSON.stringify(history),
    clearHistory: () => { history.length = 0; return true; },
    requestMicPermission: () => {},
    discardCapture: (id) => { window.Native.onCaptureDiscarded(id, 'Cancelled'); },
    voiceState: () => JSON.stringify({ state: 'IDLE' }),
    setWakeWordEnabled: () => true,
    submitPictures: () => true,
    submitText: (text) => {
      window.__sends.push(text);
      const id = 'r' + (++window.__reply);
      const full = '回复：' + text;
      history.push({id:id + '-user', role:'user', content:text, at:Date.now()});
      window.Native.onReplyBegin(id, text);
      window.Native.onChatToken(id, full);
      history.push({id:id + '-assistant', role:'assistant', content:full, at:Date.now()});
      window.Native.onChatDone(id, full);
      return true;
    },
    speak: () => {},
    copyText: () => {},
    canShareCard: () => false,
    stopSpeaking: () => {},
    clearAudioCache: () => '',
    vibrate: () => {},
    getAppInfo: () => JSON.stringify({ version: 'test', android: '15', sdk: 35, device: 'test', hasKey: true, cacheMb: 0 }),
    shareDiagnostics: () => {},
    pcState: () => 'disconnected',
    memoView: () => '{}',
    updateState: () => 'idle',
    updateVersion: () => ''
  };
}, previewSettings({autoSpeak:false}));

const wait = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

await page.goto('http://127.0.0.1:8767/index.html', { waitUntil: 'networkidle0' });
await page.evaluate(() => { document.getElementById('splash')?.remove(); });
await page.evaluate(() => {
  document.getElementById('micBtn').dispatchEvent(new PointerEvent('pointerdown', { bubbles: true }));
  window.dispatchEvent(new PointerEvent('pointerup', { bubbles: true }));
});
await wait(120);

async function read() {
  return page.evaluate(() => {
    const input = document.getElementById('textInput');
    return {
      value: input.value,
      start: input.selectionStart,
      end: input.selectionEnd,
      sends: window.__sends.slice()
    };
  });
}

function check(name, condition, detail) {
  if (!condition) throw new Error(name + ' failed: ' + JSON.stringify(detail));
  console.log('PASS ' + name + ': ' + JSON.stringify(detail));
}

async function press(key, modifiers = []) {
  for (const modifier of modifiers) await page.keyboard.down(modifier);
  await page.keyboard.press(key);
  for (const modifier of modifiers.slice().reverse()) await page.keyboard.up(modifier);
  await wait(20);
}

async function setInput(text, caret = null) {
  await page.evaluate((value, position) => {
    const input = document.getElementById('textInput');
    input.value = value;
    input.dispatchEvent(new Event('input', { bubbles: true }));
    input.focus();
    const pos = position === null ? value.length : position;
    input.setSelectionRange(pos, pos);
  }, text, caret);
  await wait(20);
}

async function selectRange(start, end) {
  await page.evaluate((from, to) => {
    const input = document.getElementById('textInput');
    input.focus();
    input.setSelectionRange(from, to);
  }, start, end);
  await wait(20);
}

async function wrappedLines() {
  return page.evaluate(() => {
    const input = document.getElementById('textInput');
    const style = getComputedStyle(input);
    const lineHeight = parseFloat(style.lineHeight) || 22.5;
    const padding = (parseFloat(style.paddingTop) || 0) + (parseFloat(style.paddingBottom) || 0);
    return Math.round((input.scrollHeight - padding) / lineHeight);
  });
}

async function readCaret() {
  const base = await read();
  const metrics = await page.evaluate(() => {
    const input = document.getElementById('textInput');
    const style = getComputedStyle(input);
    const mirror = document.createElement('div');
    Object.assign(mirror.style, {
      position: 'absolute',
      top: '-10000px',
      left: '-10000px',
      visibility: 'hidden',
      pointerEvents: 'none',
      whiteSpace: 'pre-wrap',
      wordWrap: 'break-word',
      overflowWrap: 'break-word',
      boxSizing: 'content-box'
    });
    for (const prop of ['fontFamily', 'fontSize', 'fontWeight', 'fontStyle', 'fontVariant', 'letterSpacing', 'lineHeight', 'textTransform', 'textIndent', 'tabSize']) {
      mirror.style[prop] = style[prop];
    }
    const padLeft = parseFloat(style.paddingLeft) || 0;
    const padRight = parseFloat(style.paddingRight) || 0;
    const padTop = parseFloat(style.paddingTop) || 0;
    const padBottom = parseFloat(style.paddingBottom) || 0;
    mirror.style.width = Math.max(0, input.clientWidth - padLeft - padRight) + 'px';
    mirror.style.paddingTop = padTop + 'px';
    mirror.style.paddingRight = padRight + 'px';
    mirror.style.paddingBottom = padBottom + 'px';
    mirror.style.paddingLeft = padLeft + 'px';
    const value = input.value;
    const caret = input.selectionStart === null ? value.length : input.selectionStart;
    mirror.textContent = value.slice(0, caret);
    const marker = document.createElement('span');
    marker.textContent = value.slice(caret, caret + 1) || '\u200b';
    mirror.appendChild(marker);
    mirror.appendChild(document.createTextNode(value.slice(caret + 1)));
    document.body.appendChild(mirror);
    const lineHeight = parseFloat(style.lineHeight) || (parseFloat(style.fontSize) || 15) * 1.5;
    const result = {
      lineTop: marker.offsetTop,
      lineHeight,
      height: mirror.scrollHeight,
      padTop,
      padBottom
    };
    mirror.remove();
    return result;
  });
  const first = metrics.lineTop - metrics.padTop < metrics.lineHeight / 2;
  const last = metrics.lineTop + metrics.lineHeight >= metrics.height - metrics.padBottom - 1;
  return {
    ...base,
    ...metrics,
    line: Math.round((metrics.lineTop - metrics.padTop) / metrics.lineHeight),
    first,
    last
  };
}

async function placeOnMiddleLine(text) {
  for (const fraction of [0.5, 0.4, 0.6, 0.3, 0.7, 0.35, 0.65, 0.25, 0.75]) {
    const position = Math.floor(text.length * fraction);
    await setInput(text, position);
    const caret = await readCaret();
    if (!caret.first && !caret.last) return { position, caret };
  }
  throw new Error('no middle visual line found: ' + JSON.stringify(await readCaret()));
}

await page.focus('#textInput');
let state = await read();
check('empty history starts empty', state.value === '' && state.sends.length === 0, state);
await press('ArrowUp');
state = await read();
check('Up with empty history does nothing', state.value === '' && state.start === 0, state);
await press('ArrowDown');
state = await read();
check('Down with empty history does nothing', state.value === '' && state.sends.length === 0, state);

await page.type('#textInput', '第一条');
await press('Enter');
await wait(40);
await page.type('#textInput', '第二条');
await press('Enter');
await wait(40);
state = await read();
check('two normal sends through composer', state.value === '' && state.sends.join('|') === '第一条|第二条', state);

await press('ArrowUp');
state = await read();
check('Up recalls newest user message', state.value === '第二条' && state.start === 3 && state.sends.length === 2, state);

await press('ArrowUp');
state = await read();
check('Up continues backwards', state.value === '第一条' && state.start === 3, state);

await press('ArrowUp');
state = await read();
check('Up at oldest stays at oldest', state.value === '第一条' && state.sends.length === 2, state);

await press('ArrowDown');
state = await read();
check('Down moves forward', state.value === '第二条' && state.start === 3, state);

await press('ArrowDown');
state = await read();
check('Down at newest restores the pre-history draft', state.value === '' && state.start === 0 && state.sends.length === 2, state);

await press('ArrowDown');
state = await read();
check('Down in draft keeps normal behavior', state.value === '' && state.sends.length === 2, state);

await page.evaluate(() => {
  const input = document.getElementById('textInput');
  input.value = '';
  input.dispatchEvent(new Event('input', { bubbles: true }));
  input.focus();
});
await page.type('#textInput', '草稿第一行');
await press('Enter', ['Shift']);
await page.type('#textInput', '草稿第二行');
state = await read();
check('Shift+Enter inserts a line break without sending', state.value === '草稿第一行\n草稿第二行' && state.sends.length === 2, state);

await press('ArrowUp');
state = await read();
check('Up on later line preserves in-text caret movement', state.value === '草稿第一行\n草稿第二行' && state.sends.length === 2, state);

await page.evaluate(() => document.getElementById('textInput').setSelectionRange(0, 0));
await press('ArrowUp');
state = await read();
check('Up on first line enters history and keeps the multi-line draft', state.value === '第二条' && state.sends.length === 2, state);

await press('ArrowDown');
state = await read();
check('Down restores the exact multi-line draft', state.value === '草稿第一行\n草稿第二行' && state.start === state.value.length && state.sends.length === 2, state);

await page.evaluate(() => document.getElementById('textInput').setSelectionRange(0, 0));
await press('ArrowDown');
state = await read();
check('Down on first line preserves in-text movement', state.value === '草稿第一行\n草稿第二行' && state.sends.length === 2, state);

await page.evaluate(() => document.getElementById('textInput').setSelectionRange(0, 0));
await press('ArrowUp');
await press('ArrowUp');
state = await read();
check('two Up from first line reach older history', state.value === '第一条', state);

await press('ArrowDown');
state = await read();
check('Down from older history moves to newest', state.value === '第二条', state);

await press('ArrowDown');
state = await read();
check('Down again restores the multi-line draft', state.value === '草稿第一行\n草稿第二行' && state.sends.length === 2, state);

await page.evaluate(() => {
  const input = document.getElementById('textInput');
  input.value = '';
  input.dispatchEvent(new Event('input', { bubbles: true }));
  input.focus();
});
await press('ArrowUp');
state = await read();
check('draft reset in input returns to newest history', state.value === '第二条', state);

await press('ArrowDown');
state = await read();
check('returned draft is empty again', state.value === '' && state.sends.length === 2, state);

const ime = await page.evaluate(() => {
  const input = document.getElementById('textInput');
  input.focus();
  input.value = '输入中的字';
  input.setSelectionRange(input.value.length, input.value.length);
  const send = (options) => input.dispatchEvent(new KeyboardEvent('keydown', {
    key: 'ArrowUp',
    bubbles: true,
    cancelable: true,
    ...options
  }));
  send({ isComposing: true });
  const duringComposition = input.value;
  input.dispatchEvent(new CompositionEvent('compositionstart', { bubbles: true }));
  send({});
  const afterCompositionStart = input.value;
  input.dispatchEvent(new CompositionEvent('compositionend', { bubbles: true }));
  send({ keyCode: 229 });
  const afterKeyCode229 = input.value;
  return { duringComposition, afterCompositionStart, afterKeyCode229, sends: window.__sends.slice() };
});
check('IME composing ArrowUp is left alone', ime.duringComposition === '输入中的字', ime);
check('compositionstart guard is left alone', ime.afterCompositionStart === '输入中的字', ime);
check('keyCode 229 guard is left alone', ime.afterKeyCode229 === '输入中的字', ime);
check('IME arrows never send', ime.sends.length === 2, ime);

await page.evaluate(() => {
  const input = document.getElementById('textInput');
  input.value = '';
  input.dispatchEvent(new Event('input', { bubbles: true }));
  input.focus();
});
await press('ArrowUp');
state = await read();
check('recalled message before Enter', state.value === '第二条', state);
await press('Enter');
await wait(40);
state = await read();
check('Enter still sends the recalled message and clears the input', state.value === '' && state.sends.join('|') === '第一条|第二条|第二条', state);
await press('ArrowUp');
state = await read();
check('history now starts at the newly sent message', state.value === '第二条' && state.sends.length === 3, state);

await press('ArrowDown');
state = await read();
check('returning to the draft resets navigation state', state.value === '' && state.sends.length === 3, state);

const longDraft = '自动折行的草稿内容'.repeat(6);
const longHistory = '这是一条会折行的历史消息'.repeat(5);

await setInput(longHistory);
await press('Enter');
await wait(40);
state = await read();
check('long history message sends normally', state.value === '' && state.sends.length === 4 && state.sends[3] === longHistory, state);

await setInput(longDraft);
const draftLines = await wrappedLines();
check('long draft wraps into several visual lines', draftLines >= 3, { draftLines, length: longDraft.length });
check('long draft has no hard line breaks', !longDraft.includes('\n'), { value: longDraft });

await press('ArrowUp');
state = await read();
check('Up on last visual line of wrapped draft moves natively without history', state.value === longDraft && state.start < longDraft.length, state);

await selectRange(0, 0);
await press('ArrowUp');
state = await read();
check('Up on first visual line of wrapped draft recalls history', state.value === longHistory && state.start === longHistory.length && state.sends.length === 4, state);

await selectRange(0, 0);
await press('ArrowDown');
state = await read();
check('Down on first visual line of wrapped history moves natively without restoring draft', state.value === longHistory && state.start > 0 && state.sends.length === 4, state);

await selectRange(longHistory.length, longHistory.length);
await press('ArrowDown');
state = await read();
check('Down on last visual line of wrapped history restores the wrapped draft', state.value === longDraft && state.start === longDraft.length && state.sends.length === 4, state);

await selectRange(0, 0);
await press('ArrowDown');
state = await read();
check('Down on first visual line of wrapped draft moves natively', state.value === longDraft && state.start > 0 && state.sends.length === 4, state);

await selectRange(0, 0);
await press('ArrowUp');
await press('ArrowUp');
state = await read();
check('two Up from first visual line reach older wrapped history', state.value === longHistory && state.sends.length === 4, state);

await selectRange(longHistory.length, longHistory.length);
await press('ArrowDown');
state = await read();
check('wrapped draft still restores exactly after repeated navigation', state.value === longDraft && state.start === longDraft.length && state.sends.length === 4, state);

await setInput(longDraft);
await selectRange(2, 7);
await press('ArrowUp');
state = await read();
check('Up with a selected range keeps the text and lets the browser handle the selection', state.value === longDraft && state.sends.length === 4, state);
await press('ArrowDown');
state = await read();
check('Down with a selected range keeps the text and never restores or sends', state.value === longDraft && state.sends.length === 4, state);

const sendsBeforeVisualRules = (await read()).sends.length;

await setInput(longDraft, 0);
let caretNow = await readCaret();
check('visual rules: wrapped draft starts on its first visual line with the caret at the start', caretNow.value === longDraft && caretNow.start === 0 && caretNow.first === true && caretNow.last === false, caretNow);

const draftMiddle = await placeOnMiddleLine(longDraft);
check('visual rules: draft caret can sit on a middle visual line', draftMiddle.caret.first === false && draftMiddle.caret.last === false && draftMiddle.caret.line > 0, draftMiddle.caret);
await press('ArrowUp');
caretNow = await readCaret();
check('visual rules: Up on a middle draft line moves exactly one line and keeps the draft', caretNow.value === longDraft && caretNow.sends.length === sendsBeforeVisualRules && Math.abs((draftMiddle.caret.lineTop - caretNow.lineTop) - caretNow.lineHeight) <= 1, { before: draftMiddle.caret, after: caretNow });
await press('ArrowDown');
caretNow = await readCaret();
check('visual rules: Down on a middle draft line moves exactly one line back and keeps the draft', caretNow.value === longDraft && caretNow.sends.length === sendsBeforeVisualRules && Math.abs(caretNow.lineTop - draftMiddle.caret.lineTop) <= 1, { before: draftMiddle.caret, after: caretNow });

await setInput(longDraft, 0);
await press('ArrowUp');
caretNow = await readCaret();
check('visual rules: Up on the first draft line recalls the wrapped history entry and puts the caret on its last visual line', caretNow.value === longHistory && caretNow.start === longHistory.length && caretNow.first === false && caretNow.last === true && caretNow.sends.length === sendsBeforeVisualRules, caretNow);

const historyMiddle = await placeOnMiddleLine(longHistory);
check('visual rules: history caret can sit on a middle visual line', historyMiddle.caret.value === longHistory && historyMiddle.caret.first === false && historyMiddle.caret.last === false, historyMiddle.caret);
await press('ArrowUp');
caretNow = await readCaret();
check('visual rules: Up on a middle history line moves exactly one line without recalling older history', caretNow.value === longHistory && caretNow.sends.length === sendsBeforeVisualRules && Math.abs((historyMiddle.caret.lineTop - caretNow.lineTop) - caretNow.lineHeight) <= 1, { before: historyMiddle.caret, after: caretNow });
await press('ArrowDown');
caretNow = await readCaret();
check('visual rules: Down on a middle history line moves exactly one line back without restoring the draft', caretNow.value === longHistory && caretNow.sends.length === sendsBeforeVisualRules && Math.abs(caretNow.lineTop - historyMiddle.caret.lineTop) <= 1, { before: historyMiddle.caret, after: caretNow });

await selectRange(longHistory.length, longHistory.length);
await press('ArrowDown');
caretNow = await readCaret();
check('visual rules: Down on the last history line restores the wrapped draft and puts the caret at its end', caretNow.value === longDraft && caretNow.start === longDraft.length && caretNow.last === true && caretNow.sends.length === sendsBeforeVisualRules, caretNow);

await setInput(longDraft, 0);
await press('ArrowUp');
caretNow = await readCaret();
check('consecutive Up 1: newest wrapped history entry with the caret at its end', caretNow.value === longHistory && caretNow.start === longHistory.length && caretNow.last === true && caretNow.sends.length === sendsBeforeVisualRules, caretNow);

await press('ArrowUp');
caretNow = await readCaret();
check('consecutive Up 2: Up on the last visual line only moves the caret and keeps the same history entry', caretNow.value === longHistory && caretNow.start < longHistory.length && caretNow.sends.length === sendsBeforeVisualRules, caretNow);

await selectRange(0, 0);
await press('ArrowUp');
caretNow = await readCaret();
check('consecutive Up 3: Up on the first visual line switches to the older history entry', caretNow.value === '第二条' && caretNow.start === 3 && caretNow.sends.length === sendsBeforeVisualRules, caretNow);

await press('ArrowUp');
caretNow = await readCaret();
check('consecutive Up 4: continues to the previous duplicate entry with the caret at its end', caretNow.value === '第二条' && caretNow.start === 3 && caretNow.sends.length === sendsBeforeVisualRules, caretNow);

await press('ArrowUp');
caretNow = await readCaret();
check('consecutive Up 5: reaches the oldest history entry with the caret at its end', caretNow.value === '第一条' && caretNow.start === 3 && caretNow.sends.length === sendsBeforeVisualRules, caretNow);

await press('ArrowUp');
caretNow = await readCaret();
check('consecutive Up 6: stays on the oldest history entry', caretNow.value === '第一条' && caretNow.start === 3 && caretNow.sends.length === sendsBeforeVisualRules, caretNow);

await press('ArrowDown');
caretNow = await readCaret();
check('switching down 1: oldest moves to the newer duplicate with the caret at its end', caretNow.value === '第二条' && caretNow.start === 3 && caretNow.sends.length === sendsBeforeVisualRules, caretNow);

await press('ArrowDown');
caretNow = await readCaret();
check('switching down 2: moves to the newest duplicate with the caret at its end', caretNow.value === '第二条' && caretNow.start === 3 && caretNow.sends.length === sendsBeforeVisualRules, caretNow);

await press('ArrowDown');
caretNow = await readCaret();
check('switching down 3: moves to the wrapped history entry with the caret at its last visual line', caretNow.value === longHistory && caretNow.start === longHistory.length && caretNow.last === true && caretNow.sends.length === sendsBeforeVisualRules, caretNow);

await press('ArrowDown');
caretNow = await readCaret();
check('switching down 4: last history line restores the draft exactly with the caret at its end', caretNow.value === longDraft && caretNow.start === longDraft.length && caretNow.last === true && caretNow.sends.length === sendsBeforeVisualRules, caretNow);

await press('ArrowDown');
caretNow = await readCaret();
check('switching down 5: Down on the last visual line of the draft keeps the draft and never restores or sends', caretNow.value === longDraft && caretNow.sends.length === sendsBeforeVisualRules && caretNow.last === true, caretNow);

await selectRange(0, 0);
await press('ArrowUp');
caretNow = await readCaret();
check('switching up: first visual line of the restored draft re-enters the newest history entry', caretNow.value === longHistory && caretNow.start === longHistory.length && caretNow.sends.length === sendsBeforeVisualRules, caretNow);

const sendsBeforeIme = (await read()).sends.length;

await setInput('组合中回车测试');
const composingEnter = await page.evaluate(() => {
  const input = document.getElementById('textInput');
  input.focus();
  input.dispatchEvent(new KeyboardEvent('keydown', {
    key: 'Enter', bubbles: true, cancelable: true, isComposing: true
  }));
  return { value: input.value, sends: window.__sends.length };
});
check('composing Enter does not send', composingEnter.value === '组合中回车测试' && composingEnter.sends === sendsBeforeIme, composingEnter);

await setInput('组合态回车测试');
const compositionStartEnter = await page.evaluate(() => {
  const input = document.getElementById('textInput');
  input.focus();
  input.dispatchEvent(new CompositionEvent('compositionstart', { bubbles: true }));
  input.dispatchEvent(new KeyboardEvent('keydown', {
    key: 'Enter', bubbles: true, cancelable: true
  }));
  const result = { value: input.value, sends: window.__sends.length };
  input.dispatchEvent(new CompositionEvent('compositionend', { bubbles: true }));
  return result;
});
check('compositionstart Enter does not send', compositionStartEnter.value === '组合态回车测试' && compositionStartEnter.sends === sendsBeforeIme, compositionStartEnter);

await setInput('229确认键测试');
const keyCode229Enter = await page.evaluate(() => {
  const input = document.getElementById('textInput');
  input.focus();
  input.dispatchEvent(new KeyboardEvent('keydown', {
    key: 'Enter', bubbles: true, cancelable: true, keyCode: 229
  }));
  return { value: input.value, sends: window.__sends.length, keyCode: 229 };
});
check('keyCode 229 confirm Enter does not send', keyCode229Enter.value === '229确认键测试' && keyCode229Enter.sends === sendsBeforeIme, keyCode229Enter);

await press('Enter');
await wait(40);
state = await read();
check('plain Enter after composition still sends normally', state.value === '' && state.sends.length === sendsBeforeIme + 1 && state.sends[state.sends.length - 1] === '229确认键测试', state);

check('no page errors', errors.length === 0, errors);

await browser.close();
server.close();
console.log('ALL PASS');
