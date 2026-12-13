import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';
import {openPreview, previewTaskActivity} from '../../../support/browser/browser-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';

const spec = new URL('../../../../../docs/plugin/standard/chat/chat-composer.md', import.meta.url);
const labels = {
  V01: '按住开始录音',
  V02: '新的一条整句替换当前暂定句',
  V03: '一句定稿，已定稿前缀增加',
  V04: '松手发送，清空暂定文字',
  V05: '取消录音，清空暂定文字',
  V06: '识别失败，清空暂定文字并提示原因'
};
const input = '#textInput';

function installHost({settings, activity}) {
  const ledger = 'fixture.realtimeHistory';
  if (!localStorage.getItem(ledger)) localStorage.setItem(ledger, '[]');
  window.realtimeFixture = {submissions: [], seq: 0, bridgeCalls: 0};
  function append(text) {
    const lines = JSON.parse(localStorage.getItem(ledger));
    const id = 'turn-' + (++window.realtimeFixture.seq);
    lines.push({id, at: lines.length + 1, role: 'user', content: text});
    localStorage.setItem(ledger, JSON.stringify(lines));
    window.Native.onReplyBegin(id, text);
    window.Native.onChatDone(id, '收到');
  }
  const android = {
    loadSettings: () => JSON.stringify(settings),
    listCards: () => '[]',
    loadHistory: () => localStorage.getItem(ledger),
    hasMicPermission: () => true,
    requestMicPermission: () => {},
    voiceState: () => '{"state":"IDLE"}',
    pcState: () => 'disconnected',
    updateState: () => 'idle', updateVersion: () => '',
    agentActivity: () => activity, agentActivityHistory: () => activity,
    getAppInfo: () => '',
    submitVoice(id, text) {
      window.realtimeFixture.submissions.push({id, text});
      append(text);
      return true;
    }
  };
  // A redraw path must not call the host; every bridge call made while the words grow is counted.
  window.Android = new Proxy(android, {get(target, name) {
    const value = target[name];
    if (typeof value !== 'function') return value;
    return (...args) => { window.realtimeFixture.bridgeCalls++; return value(...args); };
  }});
}

const destination = process.argv[2];
assert(process.argv.length <= 3, 'Usage: node realtime-partial-ui.mjs [evidence-directory]');
const dir = destination ? path.resolve(destination) : await fs.mkdtemp(path.join(os.tmpdir(), 'reduction-realtime-partial-'));
await fs.mkdir(dir, {recursive: true});
const report = {status: 'running', negativeControl: null, spec: 'docs/plugin/standard/chat/chat-composer.md',
  section: '实时语音暂定文字', scenarios: [], covered: []};
let diagram, preview, page, scene, pending;
const traces = [];

async function scenario(id, {draft = ''} = {}) {
  await page?.browserContext().close();
  scene = {id, steps: [], trace: []}; report.scenarios.push(scene);
  pending = id;
  page = await preview.newPage();
  await page.setViewport({width: 1050, height: 780});
  await page.evaluateOnNewDocument(installHost, {settings: previewSettings(), activity: previewTaskActivity()});
  await page.goto(preview.origin + '/?capture=1', {waitUntil: 'load'});
  await page.waitForSelector('#splash', {hidden: true});
  // The realtime chain's words live in the composer; the page knows the provider from settings.
  await page.evaluate(() => { document.documentElement.dataset.voiceService = 'doubao'; });
  if (draft) {
    if (!await page.$eval(input, el => el.checkVisibility())) await page.click('#micBtn');
    await page.waitForSelector(input, {visible: true});
    await page.click(input);
    await page.keyboard.sendCharacter(draft);
    assert.equal(await value(), draft, pending + ': draft before recording');
  }
  assert.deepEqual(page.previewErrors, [], id);
}

const value = () => page.$eval(input, el => el.value);
const card = () => page.$eval('#voicePartial', el => ({
  hidden: el.classList.contains('hidden'),
  visible: el.checkVisibility(),
  text: el.textContent.trim(),
  finalized: document.getElementById('voicePartialFinal').textContent,
  tentative: document.getElementById('voicePartialTentative').textContent
}));
const draft = () => page.evaluate(async () => (await import('/js/core/state.js')).state.recId);
const rows = () => page.$$eval('.msg-row.user .bubble', nodes => nodes.map(node => node.textContent));
const submissions = () => page.evaluate(() => window.realtimeFixture.submissions);

async function start() {
  await page.evaluate(async () => (await import('/js/features/voice/voice.js')).startRecording());
  await page.waitForFunction(() => !document.getElementById('recordingBar').classList.contains('hidden'));
}

async function partial(finalized, tentative) {
  await page.evaluate(({finalized, tentative}) => window.Native.onVoicePartial(finalized, tentative),
    {finalized, tentative});
}

// Where the page's parts are: none of them may move while the words change.
const frame = () => page.evaluate(() => {
  const box = element => { const r = element.getBoundingClientRect(); return [r.left, r.top, r.width, r.height].map(Math.round); };
  return {partial: box(document.getElementById('voicePartial')), messages: box(document.getElementById('messages')),
    bar: box(document.getElementById('recordingBar')), mic: box(document.getElementById('micBtn'))};
});

async function state() {
  return (await card()).hidden ? 'Idle' : 'Listening';
}

function observe(id, observed) {
  pending = diagram.location(id);
  scene.trace.push({event: id, state: observed});
  diagram.machine.verifyTrace(scene.trace);
  scene.steps.push({id, to: observed});
}

async function noRecognisingText(where) {
  const words = await page.evaluate(() => ({
    status: document.getElementById('status')?.textContent || '',
    toast: document.getElementById('toast')?.textContent || '',
    partial: document.getElementById('voicePartial')?.textContent || ''
  }));
  const all = Object.values(words).join('\n');
  assert(!all.includes('识别中') && !all.includes('整理中'), where + ': progress wording is not for the realtime chain: ' + JSON.stringify(words));
}

try {
  diagram = await readDocumentedMachine(spec, {section: '实时语音暂定文字', labels});
  preview = await openPreview({sourceAssets: process.env.REDUCTION_TEST_SOURCE_ASSETS === '1'});
  report.browser = await preview.browser.version();
  report.sourceAssets = process.env.REDUCTION_TEST_SOURCE_ASSETS === '1';

  await scenario('tentative-grows-while-holding-and-final-text-is-sent', {draft: '先写好的草稿'});
  assert.deepEqual(await card(), {hidden: true, visible: false, text: '', finalized: '', tentative: ''});
  await start();
  await page.evaluate(() => { window.realtimeFixture.bridgeCalls = 0; });
  // The area is open, at its full size, before the first word is heard.
  const opened = await card();
  assert.deepEqual([opened.visible, opened.finalized, opened.tentative], [true, '', ''], pending + ': open before the first word');
  const still = await frame();
  assert(still.partial[3] > 60, pending + ': the area has room for three lines: ' + JSON.stringify(still));
  const samples = [];
  for (const [index, tentative] of ['我们', '我们讨论', '我们讨论报销'].entries()) {
    await partial('', tentative);
    const observed = await card();
    assert.equal(observed.hidden, false);
    assert.equal(observed.visible, true);
    assert.deepEqual([observed.finalized, observed.tentative], ['', tentative], pending + ': replaces, not appends');
    samples.push(observed.tentative);
    assert.deepEqual(await frame(), still, pending + ': nothing moves when words arrive');
    await noRecognisingText('while the sentence grows');
    // The first tentative line is the moment the composer starts showing words.
    if (index === 0) observe('V01', await state()); else observe('V02', await state());
  }
  scene.samples = samples;
  assert.equal(await page.evaluate(() => window.realtimeFixture.bridgeCalls), 0,
    pending + ': showing a partial must not call the host');
  // The settled and tentative parts use colours the shipped skins already define, not new ones.
  const skinColors = await page.evaluate(async () => {
    const skins = ['white_minimal', 'black_minimal', 'handwritten_letter'];
    const original = document.documentElement.dataset.skin;
    const probe = document.createElement('span');
    document.body.appendChild(probe);
    const result = [];
    try {
      for (const skin of skins) {
        document.documentElement.dataset.skin = skin;
        await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
        probe.style.color = 'var(--muted)';
        const muted = getComputedStyle(probe).color;
        probe.style.color = 'var(--text)';
        const ink = getComputedStyle(probe).color;
        result.push({
          skin,
          tentative: getComputedStyle(document.getElementById('voicePartialTentative')).color,
          finalized: getComputedStyle(document.getElementById('voicePartialFinal')).color,
          muted, ink
        });
      }
    } finally {
      probe.remove();
      document.documentElement.dataset.skin = original;
    }
    return result;
  });
  for (const colors of skinColors) {
    assert.equal(colors.tentative, colors.muted, pending + ': ' + colors.skin + ' tentative uses the existing muted colour');
    assert.equal(colors.finalized, colors.ink, pending + ': ' + colors.skin + ' settled text keeps the normal ink');
  }
  scene.skins = skinColors.map(colors => colors.skin);

  // Once a sentence is settled, later tentative lines update around it without redrawing it.
  await page.evaluate(() => { window.__tentativeNode = document.getElementById('voicePartialTentative').firstChild; });
  await partial('我们讨论报销单。', '');
  const settled = await card();
  assert.deepEqual([settled.finalized, settled.tentative], ['我们讨论报销单。', '']);
  await page.evaluate(() => { window.__finalizedNode = document.getElementById('voicePartialFinal').firstChild; });
  assert.equal(await page.evaluate(() => Boolean(window.__finalizedNode)), true,
    pending + ': the settled prefix has its own text node');
  observe('V03', await state());

  await partial('我们讨论报销单。', '下一');
  const next = await card();
  assert.deepEqual([next.finalized, next.tentative], ['我们讨论报销单。', '下一']);
  assert.deepEqual(await frame(), still, pending + ': nothing moves when a sentence settles');
  // Longer than the area, then rewritten shorter: it scrolls inside to the newest words, same size.
  await partial('我们讨论报销单。', '下一句很长'.repeat(120));
  assert.deepEqual(await frame(), still, pending + ': nothing moves when the text outgrows the area');
  assert.equal(await page.$eval('#voicePartial', el => el.scrollHeight > el.clientHeight &&
    el.scrollHeight - el.clientHeight - el.scrollTop < 2), true, pending + ': the newest words stay in view');
  await partial('我们讨论报销单。', '下一句');
  assert.deepEqual(await frame(), still, pending + ': nothing moves when a sentence is rewritten shorter');
  const rewritten = await card();
  assert.deepEqual([rewritten.finalized, rewritten.tentative], ['我们讨论报销单。', '下一句'],
    pending + ': the current sentence is replaced whole');
  assert.equal(await page.evaluate(() => document.getElementById('voicePartialFinal').firstChild === window.__finalizedNode),
    true, pending + ': a later partial does not redraw the settled prefix');
  assert.equal(await page.evaluate(() => document.getElementById('voicePartialTentative').firstChild === window.__tentativeNode),
    true, pending + ': the tentative sentence is updated in its own node');
  await noRecognisingText('before release');

  const id = await draft();
  const final = '我们讨论报销单。下一句。';
  await page.evaluate(async () => (await import('/js/features/voice/voice.js')).endRecording());
  assert.deepEqual(await card(), {hidden: true, visible: false, text: '', finalized: '', tentative: ''});
  // A tentative line that was already in flight must not paint again after release.
  await partial('我们讨论报销单。', '下一句');
  assert.deepEqual(await card(), {hidden: true, visible: false, text: '', finalized: '', tentative: ''});
  await noRecognisingText('right after release');
  await page.evaluate(({id, final}) => window.Native.onCaptureText(id, 'submission-1', final), {id, final});
  await page.waitForFunction(() => window.realtimeFixture.submissions.length === 1, {timeout: 15000});
  assert.deepEqual(await submissions(), [{id: 'submission-1', text: final}], pending + ': the message equals the completed sentences');
  assert.deepEqual(await rows(), [final]);
  assert.equal(await value(), '先写好的草稿', pending + ': the draft from before recording is untouched');
  await noRecognisingText('after the final message');
  observe('V04', await state());
  assert.deepEqual(page.previewErrors, []);
  traces.push(scene.trace);

  await scenario('cancel-clears-the-tentative-text');
  await start();
  await partial('', '这段');
  observe('V01', await state());
  await partial('', '这段不要');
  observe('V02', await state());
  assert.equal((await card()).visible, true);
  await page.evaluate(async () => (await import('/js/features/voice/voice.js')).cancelRecording());
  assert.deepEqual(await card(), {hidden: true, visible: false, text: '', finalized: '', tentative: ''});
  assert.equal(await page.$eval('#recordingBar', el => el.classList.contains('hidden')), true);
  assert.equal(await value(), '', pending + ': nothing is left in the input box');
  assert.deepEqual(await submissions(), [], pending + ': a cancelled recording sends nothing');
  await noRecognisingText('after cancel');
  observe('V05', await state());
  assert.deepEqual(page.previewErrors, []);
  traces.push(scene.trace);

  await scenario('failure-clears-the-tentative-text-and-keeps-the-draft', {draft: '没发出去的草稿'});
  await start();
  await partial('', '说到');
  observe('V01', await state());
  await partial('', '说到一半');
  observe('V02', await state());
  const failedId = await draft();
  await page.evaluate(id => window.Native.onAsrResult(id, false, '连接已断开'), failedId);
  assert.deepEqual(await card(), {hidden: true, visible: false, text: '', finalized: '', tentative: ''});
  const toast = await page.$eval('#toast', el => ({text: el.textContent, hidden: el.classList.contains('hidden')}));
  assert.equal(toast.hidden, false);
  assert.equal(toast.text, '连接已断开');
  assert.equal(await value(), '没发出去的草稿', pending + ': the draft from before recording is untouched');
  assert.deepEqual(await submissions(), [], pending + ': a failed recording sends nothing');
  await noRecognisingText('after failure');
  observe('V06', await state());
  assert.deepEqual(page.previewErrors, []);
  traces.push(scene.trace);

  report.covered = diagram.machine.verifyCoverage(traces).sort();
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
console.log('Realtime partial UI ' + report.status + ' — ' + dir);
if (report.error) console.error(report.error);
