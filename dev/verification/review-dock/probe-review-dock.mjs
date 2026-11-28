// Runs the real computer build in a throwaway HOME, with a local stand-in for the model:
// no key is used, no real card or conversation is touched. It measures the review dock
// against the one composer input at a normal and a narrow window.
import http from 'node:http';
import fs from 'node:fs';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { spawn } from 'node:child_process';
import { createRequire } from 'node:module';
const puppeteer = createRequire(new URL('../../tools/ui-preview/package.json', import.meta.url))('puppeteer-core');

const root = fileURLToPath(new URL('../../', import.meta.url));
const resultDir = process.env.REDUCTION_RESULT_DIR || path.join(os.homedir(), '.reduction-result');
const outDir = path.join(root, 'verification/review-dock');
fs.mkdirSync(resultDir, { recursive: true });
fs.mkdirSync(outDir, { recursive: true });

const freePort = () => new Promise((resolve) => {
  const server = net.createServer();
  server.listen(0, '127.0.0.1', () => {
    const port = server.address().port;
    server.close(() => resolve(port));
  });
});

const asked = [];
const model = http.createServer((req, res) => {
  const chunks = [];
  req.on('data', (c) => chunks.push(c));
  req.on('end', () => {
    const body = Buffer.concat(chunks).toString();
    if (req.url === '/chat/completions') {
      const request = JSON.parse(body);
      asked.push(request);
      res.writeHead(200, { 'content-type': 'text/event-stream' });
      const send = (delta, finish) => res.write('data: ' + JSON.stringify({ choices: [{ delta, finish_reason: finish || null }] }) + '\n\n');
      send({ content: '隔离测试回复 ' + asked.length });
      send({}, 'stop');
      res.end('data: [DONE]\n\n');
      return;
    }
    if (req.url === '/v1/tools/tts') {
      res.writeHead(200, { 'content-type': 'application/octet-stream' });
      res.end(Buffer.alloc(4800));
      return;
    }
    if (req.url === '/v1/tools/asr') {
      res.writeHead(200, { 'content-type': 'application/json' });
      res.end(JSON.stringify({ text: '' }));
      return;
    }
    res.writeHead(404);
    res.end('{}');
  });
});
const modelPort = await freePort();
await new Promise((resolve) => model.listen(modelPort, '127.0.0.1', resolve));

const home = fs.mkdtempSync(path.join(os.tmpdir(), 'reduction-review-dock-'));
const appPort = await freePort();
const env = {
  ...process.env,
  HOME: home,
  JAVA_OPTS: '-Duser.home=' + home,
  REDUCTION_API_BASE: 'http://127.0.0.1:' + modelPort,
  DEEPSEEK_API_KEY: 'sk-isolated-review-dock'
};

const app = spawn(path.join(root, 'desktop/build/install/reduction/bin/reduction'), [String(appPort)], { env });
let log = '';
app.stdout.on('data', (d) => { log += d; });
app.stderr.on('data', (d) => { log += d; });
await new Promise((resolve, reject) => {
  const started = Date.now();
  const timer = setInterval(() => {
    if (log.includes('已启动')) { clearInterval(timer); resolve(); }
    else if (Date.now() - started > 30000) { clearInterval(timer); reject(new Error('desktop did not start: ' + log)); }
  }, 100);
});

for (const [name, purpose, text] of [
  ['待审甲', '甲的目的', '甲的正文。'],
  ['待审乙', '乙的目的', '乙的正文。'],
  ['待审丙', '丙的目的', '丙的正文。']
]) {
  const response = await fetch('http://127.0.0.1:' + appPort + '/bridge/saveCard', {
    method: 'POST',
    headers: { 'X-Reduction': '1', 'content-type': 'application/json' },
    body: JSON.stringify([name, purpose, text])
  });
  if (!response.ok) throw new Error('saveCard failed: ' + response.status);
}

const browser = await puppeteer.launch({
  executablePath: process.env.CHROME_PATH || '/usr/bin/google-chrome',
  headless: 'new',
  args: ['--no-sandbox', '--disable-dev-shm-usage', '--use-fake-ui-for-media-stream', '--use-fake-device-for-media-stream']
});
const wait = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
const errors = [];

async function clickPoint(page, selector) {
  const point = await page.evaluate((sel) => {
    const r = document.querySelector(sel).getBoundingClientRect();
    return { x: r.x + r.width / 2, y: r.y + r.height / 2 };
  }, selector);
  await page.mouse.click(point.x, point.y);
}

async function isVoiceMode(page) {
  return page.evaluate(() => !document.getElementById('voiceMode').classList.contains('hidden'));
}

async function openPage(width, height) {
  const page = await browser.newPage();
  await page.setViewport({ width, height, deviceScaleFactor: 1 });
  page.on('pageerror', (error) => errors.push('pageerror: ' + error.message));
  page.on('console', (message) => {
    if (message.type() === 'error') errors.push('console: ' + message.text());
  });
  await page.goto('http://127.0.0.1:' + appPort + '/', { waitUntil: 'networkidle2' });
  await wait(1800);
  await page.evaluate(() => {
    document.getElementById('splash')?.remove();
    document.querySelector('.splash')?.remove();
    const sheet = document.getElementById('settingsSheet');
    if (sheet && !sheet.classList.contains('hidden')) document.getElementById('closeSettings')?.click();
  });
  await wait(300);
  if (await isVoiceMode(page)) await clickPoint(page, '#micBtn');
  // The debug entry is mounted after the dock by a second module; wait so its compact state is measured too.
  await page.waitForFunction(() => !!document.getElementById('reviewDebug'), { timeout: 6000 }).catch(() => {});
  await wait(300);
  return page;
}

async function measure(page) {
  return page.evaluate(() => {
    const box = (el) => {
      const r = el.getBoundingClientRect();
      return {
        x: +r.x.toFixed(1), y: +r.y.toFixed(1), width: +r.width.toFixed(1), height: +r.height.toFixed(1),
        top: +r.top.toFixed(1), bottom: +r.bottom.toFixed(1), left: +r.left.toFixed(1), right: +r.right.toFixed(1)
      };
    };
    const dock = document.getElementById('reviewDock');
    const input = document.getElementById('textInput');
    const send = document.getElementById('sendBtn');
    const composer = document.querySelector('.composer');
    const d = box(dock);
    const i = box(input);
    const s = box(send);
    const c = box(composer);
    const hitInput = document.elementFromPoint(i.x + i.width / 2, i.y + i.height / 2);
    const hitSend = document.elementFromPoint(s.x + s.width / 2, s.y + s.height / 2);
    const overlaps = (a, b) => !(a.right <= b.left || a.left >= b.right || a.bottom <= b.top || a.top >= b.bottom);
    const visible = (el) => {
      const style = getComputedStyle(el);
      const r = el.getBoundingClientRect();
      return style.display !== 'none' && style.visibility !== 'hidden' && r.width > 0 && r.height > 0;
    };
    const camera = document.getElementById('reviewCamera');
    const toggle = document.getElementById('reviewToggle');
    const debug = document.getElementById('reviewDebug');
    const border = (el) => {
      const style = getComputedStyle(el);
      return [style.borderTopWidth, style.borderRightWidth, style.borderBottomWidth, style.borderLeftWidth];
    };
    return {
      viewport: { width: innerWidth, height: innerHeight },
      classes: dock.className,
      expanded: !dock.classList.contains('review-collapsed'),
      dockPosition: getComputedStyle(dock).position,
      dockParent: dock.parentElement ? dock.parentElement.className : null,
      dockParentIsComposer: dock.parentElement === composer,
      dockBorderWidths: border(dock),
      cameraBorderWidths: camera ? border(camera) : null,
      toggleBorderWidths: toggle ? border(toggle) : null,
      dock: d,
      composer: c,
      input: i,
      send: s,
      gapDockToInput: +(i.top - d.bottom).toFixed(1),
      dockOverlapsInput: overlaps(d, i),
      dockOverlapsSend: overlaps(d, s),
      inputVisible: visible(input),
      sendVisible: visible(send),
      inputClickable: visible(input) && (hitInput === input || input.contains(hitInput)),
      sendClickable: visible(send) && send.contains(hitSend),
      inputInViewport: visible(input) && i.top >= 0 && i.bottom <= innerHeight,
      sendInViewport: visible(send) && s.top >= 0 && s.bottom <= innerHeight,
      dockInViewport: d.top >= 0 && d.bottom <= innerHeight,
      countText: document.querySelector('.review-count')?.textContent || '',
      nameText: document.querySelector('.review-name')?.textContent || '',
      cameraVisible: camera ? visible(camera) : false,
      statusVisible: visible(document.getElementById('reviewStatus')),
      toggleVisible: toggle ? visible(toggle) : false,
      debugMounted: !!debug,
      debugVisible: debug ? visible(debug) : false
    };
  });
}

async function sendAt(page, text) {
  if (await isVoiceMode(page)) await clickPoint(page, '#micBtn');
  await wait(250);
  const input = await page.evaluate(() => {
    const r = document.getElementById('textInput').getBoundingClientRect();
    return { x: r.x + r.width / 2, y: r.y + r.height / 2 };
  });
  await page.mouse.click(input.x, input.y);
  const focused = await page.evaluate(() => document.activeElement?.id || '');
  await page.keyboard.type(text);
  const typed = await page.evaluate(() => document.getElementById('textInput').value);
  const beforeChat = asked.length;
  const beforeBubbles = await page.evaluate(() => document.querySelectorAll('.msg-row.user .bubble').length);
  const send = await page.evaluate(() => {
    const r = document.getElementById('sendBtn').getBoundingClientRect();
    return { x: r.x + r.width / 2, y: r.y + r.height / 2 };
  });
  await page.mouse.click(send.x, send.y);
  await wait(2200);
  const after = await page.evaluate(() => {
    const bubbles = Array.from(document.querySelectorAll('.msg-row.user .bubble')).map((b) => b.textContent.trim());
    return {
      valueAfterSend: document.getElementById('textInput').value,
      userBubbles: bubbles.length,
      lastUserBubble: bubbles[bubbles.length - 1] || ''
    };
  });
  const last = asked[asked.length - 1];
  return {
    focused,
    typed,
    modelRequestsGrew: asked.length > beforeChat,
    modelLastUserText: last?.messages?.[last.messages.length - 1]?.content || '',
    userBubblesGrew: after.userBubbles > beforeBubbles,
    ...after
  };
}

const report = { home, appPort, modelPort, cases: {} };
try {
  for (const test of [
    { name: 'normal', width: 1280, height: 860 },
    { name: 'narrow', width: 390, height: 740 }
  ]) {
    const page = await openPage(test.width, test.height);
    const collapsed = await measure(page);
    await page.screenshot({ path: path.join(resultDir, test.name + '-collapsed.png') });
    const collapsedSend = await sendAt(page, '收起时发送 ' + test.name);
    const collapsedAfter = await measure(page);
    await page.evaluate(() => {
      const r = document.getElementById('reviewToggle').getBoundingClientRect();
      window.__reviewTogglePoint = { x: r.x + r.width / 2, y: r.y + r.height / 2 };
    });
    const togglePoint = await page.evaluate(() => window.__reviewTogglePoint);
    await page.mouse.click(togglePoint.x, togglePoint.y);
    await wait(350);
    const expanded = await measure(page);
    await page.screenshot({ path: path.join(resultDir, test.name + '-expanded.png') });
    const expandedSend = await sendAt(page, '展开时发送 ' + test.name);
    const expandedAfter = await measure(page);
    report.cases[test.name] = {
      viewport: { width: test.width, height: test.height },
      collapsed,
      collapsedSend,
      collapsedAfter,
      expanded,
      expandedSend,
      expandedAfter
    };
    await page.close();
  }
} catch (error) {
  errors.push('probe: ' + (error && error.stack ? error.stack : error));
}
const checks = [];
for (const [name, c] of Object.entries(report.cases)) {
  const check = (ok, label, detail) => checks.push({ name, ok: !!ok, label, detail });
  check(!c.collapsed.expanded, 'starts compact collapsed', c.collapsed.classes);
  check(c.collapsed.dockParentIsComposer, 'dock sits inside the composer', c.collapsed.dockParent);
  check(c.collapsed.dockPosition === 'static', 'dock is in flow, not a fixed overlay', c.collapsed.dockPosition);
  check(!c.collapsed.dockOverlapsInput && !c.collapsed.dockOverlapsSend, 'collapsed clears the input and send button',
    { input: c.collapsed.dockOverlapsInput, send: c.collapsed.dockOverlapsSend });
  check(c.collapsed.gapDockToInput >= 4, 'collapsed keeps a gap above the input', c.collapsed.gapDockToInput);
  check(c.collapsed.inputClickable && c.collapsed.sendClickable, 'input and send are hit-testable when collapsed',
    { input: c.collapsed.inputClickable, send: c.collapsed.sendClickable });
  check(c.collapsed.inputInViewport && c.collapsed.sendInViewport, 'input and send are in the viewport when collapsed',
    { input: c.collapsed.inputInViewport, send: c.collapsed.sendInViewport });
  check(c.collapsed.dockBorderWidths.every((w) => w === '0px'), 'collapsed dock draws no border of its own', c.collapsed.dockBorderWidths);
  check(c.collapsed.cameraBorderWidths && c.collapsed.cameraBorderWidths.every((w) => w === '0px'),
    'camera button draws no nested border', c.collapsed.cameraBorderWidths);
  check(!c.collapsed.debugVisible, 'debug entry stays hidden while collapsed', c.collapsed.debugVisible);
  check(c.collapsedSend.focused === 'textInput' && c.collapsedSend.modelLastUserText === '收起时发送 ' + name &&
    c.collapsedSend.userBubblesGrew && c.collapsedSend.valueAfterSend === '',
    'typing and sending work while collapsed', c.collapsedSend);

  check(c.expanded.expanded, 'opening reveals the details', c.expanded.classes);
  check(c.expanded.dockParentIsComposer && c.expanded.dockPosition === 'static', 'expanded dock stays inside the composer',
    { parent: c.expanded.dockParent, position: c.expanded.dockPosition });
  check(!c.expanded.dockOverlapsInput && !c.expanded.dockOverlapsSend, 'expanded clears the input and send button',
    { input: c.expanded.dockOverlapsInput, send: c.expanded.dockOverlapsSend });
  check(c.expanded.gapDockToInput >= 4, 'expanded keeps a gap above the input', c.expanded.gapDockToInput);
  check(c.expanded.inputClickable && c.expanded.sendClickable, 'input and send are hit-testable when expanded',
    { input: c.expanded.inputClickable, send: c.expanded.sendClickable });
  check(c.expanded.inputInViewport && c.expanded.sendInViewport, 'input and send are in the viewport when expanded',
    { input: c.expanded.inputInViewport, send: c.expanded.sendInViewport });
  check(c.expanded.dockBorderWidths.every((w) => w === '0px'), 'expanded dock draws no border of its own', c.expanded.dockBorderWidths);
  check(c.expanded.cameraVisible && c.expanded.debugVisible, 'camera and debug entries are visible when expanded',
    { camera: c.expanded.cameraVisible, debug: c.expanded.debugVisible });
  check(c.expanded.toggleVisible, 'collapse control is visible when expanded', c.expanded.toggleVisible);
  check(c.expandedSend.focused === 'textInput' && c.expandedSend.modelLastUserText === '展开时发送 ' + name &&
    c.expandedSend.userBubblesGrew && c.expandedSend.valueAfterSend === '',
    'typing and sending work while expanded', c.expandedSend);
}
report.checks = checks;
errors.push(...checks.filter((check) => !check.ok).map((check) => check.name + ': ' + check.label));
report.errors = errors;
report.askedTexts = asked.map((request) => {
  const last = request.messages[request.messages.length - 1];
  return last?.content || '';
});
report.appLogTail = log.slice(-800);
fs.writeFileSync(path.join(outDir, 'report.json'), JSON.stringify(report, null, 2));
console.log(JSON.stringify(report, null, 2));
await browser.close();
app.kill();
model.close();
process.exit(errors.length ? 1 : 0);
