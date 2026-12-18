// A free web page from a mounted folder opens in the card page as it is: its scripts run, and
// it reaches neither the app nor the network. Runs against a real desktop host.
import { hostCards } from '../../support/card-write-fixture.cjs';
import assert from 'node:assert/strict';
import { readdir, readFile, stat, writeFile } from 'node:fs/promises';
import http from 'node:http';
import { createRequire } from 'node:module';
import path from 'node:path';
import { readDocumentedMachine } from '../../support/model/documented-machine.mjs';

const repository = new URL('../../../../', import.meta.url);
const require = createRequire(new URL('../../package.json', import.meta.url));
const {machine, location} = await readDocumentedMachine(
  new URL('docs/plugin/standard/cards/card-page-mode.md', repository), {section:'自由网页原件', labels:{
    HS01:'点开目录里的网页', HS02:'在网页里展开折叠和点按钮', HS03:'网页未经点击请求打开地址，被忽略',
    HS04:'点外部链接，交给应用打开', HS05:'从网页返回目录', HS06:'网页脚本把框导航到别处', HS07:'从提示返回目录',
  }});
const marker = 'free-page-marker-7c1e';
const pixel = 'data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==';

async function holds(directory, text) {
  for (const entry of await readdir(directory, {withFileTypes:true})) {
    const file = path.join(directory, entry.name);
    if (entry.isDirectory()) { if (await holds(file, text)) return file; }
    else if (entry.isFile() && (await stat(file)).size < 256 * 1048576 && (await readFile(file)).includes(text)) return file;
  }
  return null;
}

// The shape of a real self-contained report: a large inert data block, a short inline script,
// an inline stylesheet with a sticky bar and a grid, tables, folds, buttons and outside links.
function page(outside, app, megabytes) {
  const rows = Array.from({length:40}, (_, row) => '<tr><td>' + row + '</td><td><button type="button">行 ' + row + '</button></td></tr>').join('');
  return `<!doctype html>
<html lang="zh"><head><meta charset="utf-8"><title>自由网页夹具</title>
<script>const violations = []; document.addEventListener('securitypolicyviolation', event => violations.push(event.effectiveDirective));</script>
<style>
body{margin:0;font-family:sans-serif}
nav{position:sticky;top:0;display:grid;grid-template-columns:repeat(3,1fr);background:#fff}
.grid{display:grid;grid-template-columns:1fr 1fr;gap:8px}
@font-face{font-family:Outside;src:url("${outside}/font.woff2")}
h1{font-family:Outside,sans-serif}
.spacer{height:3000px}
</style>
<link rel="stylesheet" href="${outside}/style.css">
<script src="${outside}/script.js"></script>
</head><body>
<nav><a id="hash" href="#end">末尾</a><a id="external" href="${outside}/link?from=page">外部</a><a id="blank" href="${outside}/blank" target="_blank">新窗</a></nav>
<h1>${marker}</h1>
<div class="grid"><table>${rows}</table><details id="fold"><summary>展开</summary><p>折叠内容</p></details></div>
<button id="add" type="button">加一行</button><ul id="rows"></ul>
<button id="leave" type="button">离开</button>
<img id="inline" src="${pixel}" alt=""><img id="remote" src="${outside}/pixel.png" alt="">
<form id="form" action="${outside}/form" method="post"><input name="q" value="1"></form>
<div class="spacer"></div><p id="end">末尾</p>
<script type="application/json" id="data">{"blob":"${'QUJD'.repeat(megabytes * 262144)}"}</script>
<script>
const probes = {violations};
const attempt = (name, read) => { try { probes[name] = String(read()); } catch (error) { probes[name] = 'blocked:' + error.name; } };
probes.origin = self.origin;
attempt('parent', () => parent.document);
attempt('bridge', () => top.Android);
attempt('cookie', () => document.cookie);
attempt('local', () => localStorage.length);
attempt('session', () => sessionStorage.length);
attempt('topNavigation', () => { top.location = '${outside}/top'; return 'open'; });
attempt('popup', () => window.open('${outside}/popup') ? 'open' : 'blocked');
// A beacon reports success before the policy drops it; only the outside server can tell.
attempt('beacon', () => { navigator.sendBeacon('${outside}/beacon', 'x'); return 'asked'; });
attempt('submit', () => { document.getElementById('form').submit(); return 'asked'; });
const settled = (name, promise) => promise.then(() => probes[name] = 'open', () => probes[name] = 'blocked');
const socket = new Promise((open, blocked) => {
  try { const ws = new WebSocket('${outside.replace('http', 'ws')}/socket'); ws.onopen = open; ws.onerror = blocked; } catch (error) { blocked(error); }
});
const request = new Promise((open, blocked) => {
  const xhr = new XMLHttpRequest(); xhr.onload = open; xhr.onerror = blocked;
  try { xhr.open('GET', '${outside}/xhr'); xhr.send(); } catch (error) { blocked(error); }
});
Promise.all([
  settled('fetch', fetch('${outside}/fetch', {mode: 'no-cors'})),
  settled('appRead', fetch('${app}/runtime-identity.json')),
  settled('appBridge', fetch('${app}/bridge/listCards', {method: 'POST', headers: {'X-Reduction': '1'}, body: '[]'})),
  settled('xhr', request), settled('socket', socket),
  settled('inlineData', fetch('${pixel}')),
]).then(() => { probes.remoteImage = document.getElementById('remote').naturalWidth; document.body.dataset.probes = JSON.stringify(probes); });
document.getElementById('add').addEventListener('click', () => {
  const row = document.createElement('li');
  row.textContent = String(JSON.parse(document.getElementById('data').textContent).blob.length);
  document.getElementById('rows').append(row);
});
document.getElementById('leave').addEventListener('click', () => { location.href = '${outside}/leave'; });
</script></body></html>`;
}

export async function verifySourceHtml(host, profile, folder, sample = '') {
  const megabytes = 3;
  const asked = [];
  const outside = http.createServer((request, response) => { asked.push(request.url); response.end('outside'); });
  outside.on('upgrade', (request, socket) => { asked.push(request.url); socket.destroy(); });
  await new Promise(done => outside.listen(0, '127.0.0.1', done));
  const away = 'http://127.0.0.1:' + outside.address().port;
  const body = page(away, host.base, megabytes);
  await writeFile(path.join(folder, 'report.html'), body);
  await writeFile(path.join(folder, 'notes.md'), '# 笔记\n');
  const cards = hostCards(host);
  assert(await cards.put('过滤验收', 'fixture',
    '<p onclick="window.cardScriptRan=1">正文</p><script>window.cardScriptRan=1</script><iframe src="' + away + '/card-frame"></iframe>'));
  const listed = await host.call('listCards', []);

  const source = name => readFile(new URL(name, repository), 'utf8');
  const policy = (await source('app/desktop-host/src/http/DesktopSourceHtml.kt'))
    .match(/const val POLICY = ((?:\s*"[^"\n]*"\s*\+?)+)/)[1].replace(/"\s*\+\s*"/g, '').trim().slice(1, -1);

  const {launch} = require('puppeteer-core');
  const browser = await launch({
    executablePath: process.env.REDUCTION_TEST_BROWSER || process.env.CHROME_PATH || '/usr/bin/google-chrome',
    headless: true, args: ['--no-sandbox', '--disable-dev-shm-usage'],
  });
  const errors = [];
  let mount = 'Pages';
  const row = (kind, relative) => '[data-key=' + JSON.stringify(kind + ':' + JSON.stringify(['shortcut', mount, relative])) + ']';
  const open = async file => {
    const page = await (await browser.createBrowserContext()).newPage();
    page.setDefaultTimeout(15000);
    page.on('pageerror', error => errors.push(error.message));
    await page.setViewport({width:1200, height:850});
    await page.goto(host.base, {waitUntil:'domcontentloaded'});
    await page.waitForSelector('#splash', {hidden:true});
    await page.click('#tabCards');
    await page.click(row('source', ''));
    await page.waitForSelector(row('file', file));
    return page;
  };
  const inner = async page => {
    await page.waitForFunction(() => document.querySelector('#cardLivePreview iframe.source-html'));
    for (let turn = 0; turn < 150; turn++) {
      const frame = page.frames().find(frame => frame.url().includes('/card-source/html/'));
      if (frame) return frame;
      await new Promise(done => setTimeout(done, 100));
    }
    throw Error('The page frame did not load');
  };
  try {
    const view = await open('report.html');
    const outer = '#cardLivePreview iframe.source-html';
    const shellOf = async () => (await view.$(outer)).contentFrame();
    const observe = async () => {
      if (!await view.$(outer) || await view.$eval('#cardPage', page => page.classList.contains('hidden'))) return 'Directory';
      return (await shellOf()).evaluate(() => document.querySelector('iframe') ? 'Shown' : 'Blocked');
    };
    const record = async (trace, event) => trace.push({event, state:await observe()});
    const reading = [], leaving = [];
    assert.equal(await observe(), 'Directory');

    // HS01: the frame's flags and the page's policy, as the browser received them.
    const answered = view.waitForResponse(response => response.url().includes('/card-source/html/'));
    await view.click(row('file', 'report.html'));
    const response = await answered;
    const frame = await inner(view);
    await record(reading, 'HS01');
    assert.equal(response.status(), 200, location('HS01'));
    assert.equal(response.headers()['content-security-policy'], policy, location('HS01'));
    assert.match(policy, /^sandbox allow-scripts; default-src 'none'; /);
    assert.doesNotMatch(policy, /https?:|\*|allow-(?!scripts)/);
    assert.equal(await view.$eval(outer, frame => frame.getAttribute('sandbox')), 'allow-scripts', location('HS01'));
    assert.equal(await view.$eval(outer, frame => frame.contentDocument), null, 'The app cannot script the page either');
    const shell = await shellOf();
    assert.equal(await shell.$eval('iframe', frame => frame.getAttribute('sandbox')), 'allow-scripts', location('HS01'));
    assert.match(await shell.$eval('meta[http-equiv]', meta => meta.content),
      /^default-src 'none'; frame-src http:\/\/127\.0\.0\.1:\d+\/card-source\/html\/[0-9a-f]{32}; script-src 'nonce-[0-9a-f-]{36}'; style-src 'unsafe-inline'$/);
    assert.equal(await view.$eval('#cardSourceEdit', button => button.hidden), true);
    assert.equal(await view.$eval('#cardSourceReader', select => select.hidden), true);
    assert.equal(await view.$eval('#cardLocate', button => button.classList.contains('hidden')), false);
    assert.equal(await frame.$eval('h1', heading => heading.textContent), marker);
    assert.equal(await frame.evaluate(() => document.compatMode), 'CSS1Compat', 'The appended handler must not cost the page its doctype');

    // HS01: inside the frame there is no app, no storage and no network.
    await frame.waitForFunction(() => document.body.dataset.probes);
    const {violations, ...seen} = JSON.parse(await frame.evaluate(() => document.body.dataset.probes));
    assert.deepEqual(seen, {
      origin:'null', parent:'blocked:SecurityError', bridge:'blocked:SecurityError', cookie:'blocked:SecurityError',
      local:'blocked:SecurityError', session:'blocked:SecurityError', topNavigation:'blocked:SecurityError',
      popup:'blocked', beacon:'asked', submit:'asked', fetch:'blocked', appRead:'blocked', appBridge:'blocked',
      xhr:'blocked', socket:'blocked', inlineData:'open', remoteImage:0,
    }, location('HS01'));
    for (const directive of ['script-src-elem', 'style-src-elem', 'img-src', 'connect-src'])
      assert(violations.includes(directive), location('HS01') + ' expected a ' + directive + ' violation, saw ' + violations);
    assert.equal(await frame.$eval('#inline', image => image.naturalWidth), 1);
    assert.equal(view.url().replace(/#.*$/, ''), host.base + '/');

    // HS03: a request the user did not click for opens nothing.
    await view.evaluate(() => { window.opened = []; window.open = address => { window.opened.push(address); return null; }; });
    await frame.evaluate(address => parent.postMessage({reductionSourceLink:address}, '*'), away + '/unasked');
    await shell.evaluate(address => parent.postMessage({reductionSourceLink:address}, '*'), 'file:///etc/hosts');
    await view.evaluate(() => new Promise(done => setTimeout(done, 200)));
    assert.deepEqual(await view.evaluate(() => window.opened), [], location('HS03'));
    await record(reading, 'HS03');

    // HS02: the page's own scripts and native controls work.
    await frame.click('#fold summary');
    assert.equal(await frame.$eval('#fold', fold => fold.open), true, location('HS02'));
    await frame.click('#add');
    assert.equal(await frame.$eval('#rows li', item => item.textContent), String(megabytes * 1048576), location('HS02'));
    await frame.click('#hash');
    await frame.waitForFunction(() => document.scrollingElement.scrollTop > 1000);
    assert.equal(await frame.$eval('nav', bar => Math.round(bar.getBoundingClientRect().top)), 0, 'The sticky bar stays at the top of the frame');
    await frame.evaluate(() => document.scrollingElement.scrollTo(0, 0));
    await record(reading, 'HS02');

    // HS04: an outside link is handed to the app; the frame stays on the page.
    const address = frame.url().replace(/#.*$/, '');
    await frame.click('#external');
    await view.waitForFunction(() => window.opened.length === 1);
    await frame.click('#blank');
    await view.waitForFunction(() => window.opened.length === 2);
    assert.deepEqual(await view.evaluate(() => window.opened), [away + '/link?from=page', away + '/blank'], location('HS04'));
    assert.equal(frame.url().replace(/#.*$/, ''), address, location('HS04'));
    assert.equal(await frame.$eval('h1', heading => heading.textContent), marker);
    assert.equal(view.url().replace(/#.*$/, ''), host.base + '/');
    await record(reading, 'HS04');

    // HS05: leaving takes the frame, and the page with it, out of the app.
    await view.click('#cardBackToDirectory');
    await view.waitForSelector(row('file', 'report.html'), {visible:true});
    assert.equal(await view.$(outer), null, location('HS05'));
    await record(reading, 'HS05');

    // HS06: a script that sends the frame away is stopped before any request leaves.
    await view.click(row('file', 'report.html'));
    const again = await inner(view);
    await record(leaving, 'HS01');
    await again.click('#leave');
    await (await shellOf()).waitForFunction(() => document.body.textContent.includes('已拦截'));
    await record(leaving, 'HS06');
    assert.deepEqual(asked, [], location('HS06') + ' nothing may reach the network');

    // HS07: opening the page stored nothing: no card, no history, no copy under the data directory.
    await view.click('#cardBackToDirectory');
    await view.waitForSelector(row('file', 'report.html'), {visible:true});
    await record(leaving, 'HS07');
    assert.equal(await host.call('listCards', []), listed, location('HS07'));
    assert.equal(await holds(profile, marker), null, location('HS07'));
    assert.equal(await readFile(path.join(folder, 'report.html'), 'utf8'), body, location('HS07'));
    const raw = await host.call('readCardSource', ['Pages', 'report.html']);
    assert(raw.length < 400 && !raw.includes(marker), 'The bridge carries a ticket, not the page');
    assert.deepEqual(machine.verifyCoverage([reading, leaving]).sort(), ['HS01', 'HS02', 'HS03', 'HS04', 'HS05', 'HS06', 'HS07']);
    // The comparison must be able to fail: a blocked frame reported as still shown is refused.
    assert.throws(() => machine.verifyTrace([leaving[0], {event:'HS06', state:'Shown'}]));

    // A card after a page: the card's own filter is what it was.
    await view.evaluate(name => window.Native.onOpenCard(name), '过滤验收');
    await view.waitForFunction(() => document.querySelector('#cardLivePreview iframe')?.contentDocument?.body?.textContent.includes('正文'));
    assert.deepEqual(await view.$eval('#cardLivePreview iframe', frame => {
      const doc = frame.contentDocument;
      return [doc.querySelectorAll('script:not([src]),iframe,[onclick]').length, frame.contentWindow.cardScriptRan ?? null, window.cardScriptRan ?? null];
    }), [0, null, null]);
    assert.deepEqual(asked, []);

    // The older source kinds still open the way they did.
    await view.click('#cardBackToDirectory');
    await view.click(row('file', 'notes.md'));
    await view.waitForFunction(() => document.querySelector('#cardLivePreview iframe')?.contentDocument
      ?.querySelector('pre[data-card-source]')?.textContent.includes('# 笔记'));
    assert.deepEqual(await view.$$eval('#cardSourceReader option', options => options.map(option => option.value)),
      ['source-text', 'source-markdown']);

    // A phone has no such folders; if a page reference reaches a reader without a host route it says so.
    assert.equal(await view.evaluate(async () => {
      const {default: reader} = await import('/js/features/cards/source-html-reader.js');
      const target = document.createElement('div');
      reader.mount(target, {name:'report.html', relative:'report.html', folder:'Pages', format:'html'});
      return target.textContent + '|' + target.querySelectorAll('iframe').length;
    }), '此设备无法打开网页。|0');
    assert.deepEqual(errors, []);
    console.log('PASS free web page: opens as a source, scripts and folds work in the frame, no app object, storage or network, outside links go to the app, card filter unchanged');

    // Optional timing of a real large page from the folder mounted as Sample; it is only read.
    if (sample) {
      mount = 'Sample';
      const large = await open(sample);
      const started = Date.now();
      const first = large.waitForResponse(response => response.url().includes('/card-source/html/'), {timeout:120000});
      await large.click(row('file', sample));
      await first;
      const headersMs = Date.now() - started;
      const big = await inner(large);
      await big.waitForFunction(() => document.readyState === 'complete', {timeout:180000});
      const loadedMs = Date.now() - started;
      const counts = await big.evaluate(() => ({
        tables: document.querySelectorAll('table').length, details: document.querySelectorAll('details').length,
        buttons: document.querySelectorAll('button').length, images: document.querySelectorAll('img').length,
        frameHeapMb: Math.round((performance.memory?.usedJSHeapSize ?? 0) / 1048576),
      }));
      const fold = await big.$('details:not([open]) > summary');
      const before = Date.now();
      if (fold) await fold.click();
      const foldClickMs = Date.now() - before;
      const appHeapMb = Math.round((await large.metrics()).JSHeapUsedSize / 1048576);
      // Resident memory of the host and of the largest page process this browser started.
      const resident = pid => readFile('/proc/' + pid + '/status', 'utf8')
        .then(status => Math.round(Number(status.match(/VmRSS:\s+(\d+)/)?.[1] ?? 0) / 1024), () => null);
      const hostRssMb = await resident(host.pid ?? host.diagnostics().pid);
      const profile = browser.process().spawnargs.find(argument => argument.startsWith('--user-data-dir=')) ?? '\0';
      let pageRssMb = null;
      for (const pid of (await readdir('/proc').catch(() => [])).filter(name => /^\d+$/.test(name))) {
        const command = await readFile('/proc/' + pid + '/cmdline', 'utf8').catch(() => '');
        if (command.includes('--type=renderer') && command.includes(profile.slice(16))) pageRssMb = Math.max(pageRssMb ?? 0, await resident(pid) ?? 0);
      }
      console.log('MEASURE ' + JSON.stringify({headersMs, loadedMs, foldClickMs, ...counts, appHeapMb, hostRssMb, pageRssMb}));
    }
  } finally {
    await browser.close();
    await new Promise(done => outside.close(done));
  }
}
