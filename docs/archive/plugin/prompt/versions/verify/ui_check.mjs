import { fixtureCards } from '../../../../../dev/checks/support/card-write-fixture.cjs';
// Re-run the desktop original-files flow in a real page against a real desktop host.
// The shell script run_verify.sh prepares the host, its authorized mount, and the port.
import {mkdir} from 'node:fs/promises';
import path from 'node:path';
import {createRequire} from 'node:module';
const require = createRequire(new URL('../../../../../dev/checks/package.json', import.meta.url));
const puppeteer = require('puppeteer-core');

const PORT = process.env.PORT || process.argv[2];
if (!PORT || !process.env.REDUCTION_VERIFY_SAMPLES || !process.env.REDUCTION_VERIFY_TOKEN) throw Error('Run this fixture with run_verify.sh');
const CHROME = process.env.CHROME_PATH || '/mnt/d/tools/chrome/chrome-linux64/chrome';
const base = `http://127.0.0.1:${PORT}`;
const SOURCE = 'const a = 1;\n\tif (a < 2 && a > 0) {\n\t\tconsole.log("<&>", `x`);\n\t}\n';
const CARD = `<!doctype html><html><body>
<h1>公开标题</h1>
<p>第一段  公开 <span data-card-privacy="note">私密备注</span> 尾巴</p>
<pre data-card-source="src/demo.js" data-language="js">function main() {\n\tconst a = "<tag> & 'quote' \`tick\`";\n\tif (a) {\n\t\treturn \`line1\nline2\`; // 中文与 emoji 🙂\n\t}\n}\n</pre>
</body></html>`;
const CARD_NAME = 'verify/source-copy';

const bridge = (method, ...args) => fetch(base + '/bridge/' + method, {
  method: 'POST', headers: { 'X-Reduction': '1', 'Content-Type': 'application/json' },
  body: JSON.stringify(args),
}).then(r => r.json()).then(j => j.result);

const result = { errors: [], boundary: {}, source: {}, card: {}, calls: {} };
const assert = (ok, message) => { if (!ok) result.errors.push(message); };

const boundary = async (relative) => {
  const answer = await bridge('readCardSource', 'demo', relative);
  let parsed = null;
  try { parsed = JSON.parse(answer || 'null'); } catch (_) { parsed = null; }
  return parsed;
};
const mounts = JSON.parse(await bridge('cardSourceFolders'));
if (!mounts.includes(process.env.REDUCTION_VERIFY_TOKEN)) throw Error('The selected host does not own the temporary fixture');
const original = JSON.parse(await bridge('loadSettings'));
const settings = structuredClone(original);
settings.agentDirectories = [{path:process.env.REDUCTION_VERIFY_MOUNT, writable:false}];
Object.assign(settings.roleModels.assistant, {plugin:'dsh', dsh:{model:'fixture', key:'', baseUrl:base + '/unused/v1'}});
if (!await bridge('saveSettings', JSON.stringify({original,settings}))) throw Error('Could not grant the disposable mount');
result.boundary.parent = await boundary('../outside.txt');
result.boundary.hidden = await boundary('.secret');
result.boundary.symlink = await boundary('link.txt');
result.boundary.binary = await boundary('blob.bin');
for (const key of ['parent', 'hidden', 'symlink', 'binary']) {
  assert(result.boundary[key]?.error, `boundary ${key} did not return an error`);
}

const writes = fixtureCards((method,args) => bridge(method,...args));
const marker = await boundary('fixture-token.txt');
if (marker?.text?.trim() !== process.env.REDUCTION_VERIFY_TOKEN) throw Error('This host does not own the disposable source fixture');
const created = await writes.create(CARD_NAME,'',CARD);
if (created.status !== 'created') throw Error('Could not create the check card');

const browser = await puppeteer.launch({ executablePath: CHROME, args: ['--no-sandbox', '--disable-dev-shm-usage'] });
try {
  const page = await browser.newPage();
  await page.setViewport({ width: 1280, height: 900, deviceScaleFactor: 1 });
  page.on('pageerror', e => result.errors.push('pageerror: ' + e.message));
  await page.goto(base + '/?capture=1', { waitUntil: 'domcontentloaded' });
  await page.waitForSelector('#splash', {hidden:true});
  await page.evaluate(() => { if (!document.getElementById('settingsSheet').classList.contains('hidden')) document.getElementById('closeSettings').click(); });
  await page.evaluate(() => {
    const original = window.Android;
    window.__calls = [];
    Object.defineProperty(navigator.clipboard, 'writeText', {value:async text => { window.__calls.push(['clipboard.writeText', text]); }});
    const watch = new Set(['publicCardCopy', 'copyText', 'submitCardWrite', 'reviewCardConflict', 'lockCard',
      'showCardSource', 'readCardSource', 'listCardSource']);
    window.Android = new Proxy({}, { get(_target, method) {
      if (method === '__calls') return window.__calls;
      if (!watch.has(method)) return original[method];
      return (...args) => {
        window.__calls.push([method, ...args]);
        if (method === 'copyText') return; // Keep captured fixture text off the desktop clipboard.
        if (method === 'showCardSource') return true; // the real call opens the OS file manager
        return original[method](...args);
      };
    }});
  });
  await page.click('#tabCards');
  const row = (kind, relative) => '#cardList [data-key=' + JSON.stringify(kind + ':' + JSON.stringify(['shortcut', 'demo', relative])) + ']';
  await page.waitForSelector(row('source', ''), {visible:true});
  await page.click(row('source', ''));
  await page.waitForSelector(row('file', 'hello.js'), {visible:true});
  result.source.openedOriginals = true;
  await page.click(row('file', 'hello.js'));
  await page.waitForFunction(() => !!document.querySelector('#cardLivePreview iframe')?.contentDocument?.querySelector('pre[data-card-source]'));
  const frame = await (await page.$('#cardLivePreview iframe')).contentFrame();
  result.source.frame = frame ? await frame.evaluate(() => {
    const pre = document.querySelector('pre[data-card-source]');
    return {
      text: pre?.textContent ?? null,
      editable: pre?.getAttribute('contenteditable') ?? null,
      head: document.querySelector('.card-source-head')?.textContent.trim() ?? null,
      copy: !!document.querySelector('.card-source-head .card-copy'),
    };
  }) : null;
  assert(result.source.frame?.text === SOURCE, 'source text was not exact');
  assert(result.source.frame?.editable === 'false', 'source was not read-only');
  assert(result.source.frame?.copy, 'source copy control is missing');
  result.source.viewer = await page.evaluate(() => ({
    locate: !!(document.querySelector('#cardLocate') && !document.querySelector('#cardLocate').classList.contains('hidden')),
    moveHidden: document.querySelector('#cardMove').hidden,
    deleteHidden: document.querySelector('#cardDelete').classList.contains('hidden'),
    copyHidden: document.querySelector('#cardCopy').classList.contains('hidden'),
    exportHidden: document.querySelector('#cardExport').closest('label').classList.contains('hidden'),
  }));
  assert(result.source.viewer.locate, 'locate control was not kept');
  assert(result.source.viewer.moveHidden && result.source.viewer.deleteHidden && result.source.viewer.copyHidden, 'card edit controls were not hidden for a source file');
  assert(result.source.viewer.exportHidden, 'export control was not hidden for a source file');
  await mkdir(process.env.REDUCTION_VERIFY_SAMPLES, {recursive:true});
  const shot = path.join(process.env.REDUCTION_VERIFY_SAMPLES, 'source-viewer.png');
  await page.screenshot({ path: shot });
  result.source.screenshot = shot;

  await page.evaluate(() => { window.__calls = []; });
  if (frame) await frame.evaluate(() => document.querySelector('.card-source-head .card-copy').click());
  await new Promise(r => setTimeout(r, 300));
  await page.evaluate(() => document.querySelector('#cardLocate').click());
  await new Promise(r => setTimeout(r, 200));
  result.calls.source = await page.evaluate(() => window.__calls);
  const copied = result.calls.source.find(call => call[0] === 'clipboard.writeText');
  assert(copied?.[1] === SOURCE, 'copied source text was not exact');
  assert(result.calls.source.some(call => call[0] === 'showCardSource' && call[1] === 'demo' && call[2] === 'hello.js'), 'locate was not called');
  assert(!result.calls.source.some(call => ['submitCardWrite', 'reviewCardConflict', 'lockCard'].includes(call[0])), 'copy/locate triggered an edit or review call');

  await page.click('#cardBackToDirectory');
  const folder = '#cardList [data-folder="verify"]';
  await page.waitForSelector(folder, {visible:true});
  if (await page.$eval(folder, el => el.getAttribute('aria-expanded') === 'false')) await page.click(folder);
  await page.evaluate(() => { window.__calls = []; });
  await page.click('#cardList [data-key=' + JSON.stringify('card:' + created.cardId) + ']');
  await page.waitForFunction(() => !!document.querySelector('#cardBody iframe')?.contentDocument?.querySelector('p .card-copy'));
  const cardFrame = await (await page.$('#cardBody iframe')).contentFrame();
  result.card.block = await cardFrame.evaluate(() => ({
    hasButton: !!document.querySelector('p .card-copy'),
    text: document.querySelector('p')?.textContent ?? null,
  }));
  assert(result.card.block.hasButton, 'per-block copy control is missing');
  await cardFrame.evaluate(() => document.querySelector('p .card-copy').click());
  await new Promise(r => setTimeout(r, 300));
  result.calls.card = await page.evaluate(() => window.__calls);
  const blockCopy = result.calls.card.find(call => call[0] === 'clipboard.writeText');
  result.card.copied = blockCopy?.[1] ?? null;
  assert(result.card.copied === '第一段  公开  尾巴', 'private annotation was not removed from the block copy');
  assert(!result.card.copied?.includes('私密备注'), 'private annotation reached the clipboard');
  assert(!result.calls.card.some(call => ['submitCardWrite', 'reviewCardConflict', 'lockCard'].includes(call[0])), 'block copy triggered an edit or review call');
} finally {
  await browser.close();
}

result.ok = result.errors.length === 0;
console.log(JSON.stringify(result, null, 2));
if (!result.ok) process.exit(1);
