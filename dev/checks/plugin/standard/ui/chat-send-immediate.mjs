import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {openPreview} from '../../../support/browser/browser-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';

const input = '#textInput';
const png = 'iVBORw0KGgoAAAANSUhEUgAAAAQAAAAECAIAAAAmkwkpAAAAE0lEQVR4nGMM7bjLAANMcBZeDgBW0AHC4KytUgAAAABJRU5ErkJggg==';

function installHost({settings, autoBegin}) {
  const ledger = 'fixture.sendHistory';
  if (!localStorage.getItem(ledger)) localStorage.setItem(ledger, '[]');
  const host = window.sendFixture = {
    submissions: [],
    reject: false,
    autoBegin,
    queue: [],
    seq: 0,
    begin(id, text) { window.Native.onReplyBegin(id, text); },
    flush() { for (const item of this.queue.splice(0)) window.Native.onReplyBegin(item.id, item.text); },
    finish(id) { window.Native.onChatDone(id, '收到'); }
  };
  function save(text, shown) {
    const lines = JSON.parse(localStorage.getItem(ledger));
    const id = 'turn-' + (++host.seq);
    lines.push({id, at: lines.length + 1, role: 'user', content: shown});
    localStorage.setItem(ledger, JSON.stringify(lines));
    if (host.autoBegin) host.begin(id, shown); else host.queue.push({id, text: shown});
    return id;
  }
  window.Android = {
    loadSettings: () => JSON.stringify(settings),
    listCards: () => '[]',
    loadHistory: () => localStorage.getItem(ledger),
    hasMicPermission: () => true,
    submitText(text) {
      host.submissions.push({kind: 'text', text});
      if (host.reject) return false;
      save(text, text);
      return true;
    },
    submitPictures(text, payload) {
      const files = JSON.parse(payload);
      host.submissions.push({kind: 'pictures', text, files});
      if (host.reject) return false;
      const labels = files.map(file => '［附件：' + file.name + '］').join('\n');
      save(text, [text.trim(), labels].filter(Boolean).join('\n'));
      return true;
    }
  };
}

const destination = process.argv[2];
assert(process.argv.length <= 3, 'Usage: node chat-send-immediate.mjs [evidence-directory]');
const dir = destination ? path.resolve(destination) : await fs.mkdtemp(path.join(os.tmpdir(), 'reduction-send-immediate-'));
await fs.mkdir(dir, {recursive: true});
const report = {status: 'running', negativeControl: null, spec: 'docs/plugin/standard/chat/chat-composer.md', scenarios: [], covered: []};
let preview, page, scene, pending;

async function scenario(id, options) {
  await page?.browserContext().close();
  scene = {id, steps: []}; report.scenarios.push(scene);
  pending = id;
  page = await preview.newPage();
  await page.setViewport({width: 1050, height: 780});
  await page.evaluateOnNewDocument(installHost, {settings: previewSettings(), autoBegin: options?.autoBegin !== false});
  await page.goto(preview.origin + '/?capture=1', {waitUntil: 'load'});
  await openInput();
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

async function send(text, click = false) {
  await page.click(input);
  if (text) await replace(text);
  if (click) await page.click('#sendBtn'); else await page.keyboard.press('Enter');
}

async function assertOne(text) {
  const shown = await rows();
  assert.deepEqual(shown, [text], pending + ': expected one user message');
}

try {
  preview = await openPreview({sourceAssets: process.env.REDUCTION_TEST_SOURCE_ASSETS === '1'});
  report.browser = await preview.browser.version();

  await scenario('message-appears-before-the-host-receipt', {autoBegin: false});
  await send('先看见我的消息');
  assert.deepEqual(await submissions(), [{kind: 'text', text: '先看见我的消息'}], pending + ': one submission');
  await assertOne('先看见我的消息');
  assert.equal(await value(), '');
  assert.equal(await disabled(), true);
  scene.steps.push({step: 'drawn before onReplyBegin', rows: await rows()});
  await page.evaluate(() => window.sendFixture.flush());
  await page.waitForSelector('.msg-row.assistant');
  await assertOne('先看见我的消息');
  scene.steps.push({step: 'delayed receipt reuses the bubble', rows: await rows()});

  await scenario('sending-while-a-reply-is-running');
  await send('第一轮');
  await page.waitForSelector('.msg-row.assistant');
  assert.equal(await busy(), true);
  await page.evaluate(() => { window.sendFixture.autoBegin = false; });
  await page.click(input);
  await page.keyboard.sendCharacter('等待回复时再发');
  assert.equal(await disabled(), false, pending + ': typing enables send while busy');
  await page.keyboard.press('Enter');
  assert.deepEqual(await submissions(), [
    {kind: 'text', text: '第一轮'},
    {kind: 'text', text: '等待回复时再发'}
  ], pending + ': accepted while busy');
  assert.deepEqual(await rows(), ['第一轮', '等待回复时再发']);
  await page.evaluate(() => window.sendFixture.flush());
  await page.waitForSelector('.msg-row.assistant');
  assert.deepEqual(await rows(), ['第一轮', '等待回复时再发'], pending + ': no duplicate after queued receipt');
  scene.steps.push({step: 'queued send shown and kept', rows: await rows()});

  await scenario('rejected-send-leaves-no-message');
  await page.evaluate(() => { window.sendFixture.reject = true; });
  await send('会被拒绝');
  assert.deepEqual(await submissions(), [{kind: 'text', text: '会被拒绝'}]);
  assert.deepEqual(await rows(), [], pending + ': no fake user message');
  assert.equal(await value(), '会被拒绝', pending + ': draft kept');
  await page.evaluate(() => window.Native.onError('turn-rejected', '消息发送失败'));
  assert.deepEqual(await toast(), {text: '消息发送失败', hidden: false}, pending + ': host rejection is reported');
  scene.steps.push({step: 'refused without a fake message', value: await value()});

  await scenario('empty-text-and-attachments', {autoBegin: false});
  await send('');
  assert.deepEqual(await submissions(), [], pending + ': empty text is not submitted');
  assert.deepEqual(await rows(), []);
  assert.equal(await disabled(), true);
  await page.evaluate(async base64 => {
    const pictures = await import('/js/features/chat/pictures.js');
    const bytes = Uint8Array.from(atob(base64), char => char.charCodeAt(0));
    await pictures.add([new File([bytes], '截图.png', {type: 'image/png'})]);
  }, png);
  await page.waitForFunction(async () => !(await import('/js/core/state.js')).state.loadingAttachments);
  assert.equal(await disabled(), false, pending + ': an attachment can be sent without text');
  await page.keyboard.press('Enter');
  const calls = await submissions();
  assert.equal(calls.length, 1);
  assert.equal(calls[0].kind, 'pictures');
  assert.equal(calls[0].text, '');
  assert.deepEqual(calls[0].files.map(file => file.name), ['截图.png']);
  assert.deepEqual(await rows(), ['']);
  assert.equal(await picturesInBubbles(), 1, pending + ': picture shown before the receipt');
  assert.equal(await value(), '');
  assert.equal(await page.$$eval('#pictureStrip .picture-thumb', nodes => nodes.length), 0);
  await page.evaluate(() => window.sendFixture.flush());
  await page.waitForSelector('.msg-row.assistant');
  assert.deepEqual(await rows(), ['［附件：截图.png］'], pending + ': attachment labels replace the placeholder once');
  assert.equal(await picturesInBubbles(), 1);
  scene.steps.push({step: 'attachment-only send', rows: await rows(), pictures: await picturesInBubbles()});

  assert.deepEqual(page.previewErrors, []);
  report.status = 'passed';
  report.covered = report.scenarios.map(item => item.id);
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
