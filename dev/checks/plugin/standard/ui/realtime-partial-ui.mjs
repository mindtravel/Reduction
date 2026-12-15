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
const delay = ms => new Promise(resolve => setTimeout(resolve, ms));

function installHost({settings, activity}) {
  const ledger = 'fixture.realtimeHistory';
  if (!localStorage.getItem(ledger)) localStorage.setItem(ledger, '[]');
  window.realtimeFixture = {submissions: [], seq: 0, bridgeCalls: 0, holdReplies: false, queued: []};
  function emit(fn, args, extra = {}) {
    const event = {fn, args, ...extra};
    if (window.ReductionChatStream?.applyEvent) window.ReductionChatStream.applyEvent(event);
    else window.Native[fn](...args);
  }
  function replyNow(item) {
    emit('onReplyBegin', [item.id, item.text], {originMessageId: item.origin});
    emit('onChatDone', [item.id, '收到']);
  }
  window.realtimeFixture.flushReplies = () => {
    for (const item of window.realtimeFixture.queued.splice(0)) replyNow(item);
  };
  function append(submission, text) {
    const lines = JSON.parse(localStorage.getItem(ledger));
    const seq = ++window.realtimeFixture.seq;
    const lineId = 'line-' + seq;
    const replyId = 'turn-' + seq;
    lines.push({id: lineId, at: lines.length + 1, role: 'user', content: text});
    localStorage.setItem(ledger, JSON.stringify(lines));
    if (submission) emit('onUserMessageAccepted', [submission, lineId]);
    const item = {id: replyId, text, origin: lineId};
    if (window.realtimeFixture.holdReplies) window.realtimeFixture.queued.push(item);
    else replyNow(item);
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
      append(id, text);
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

async function scenario(id, {draft = '', width = 1050, height = 780} = {}) {
  await page?.browserContext().close();
  scene = {id, steps: [], trace: []}; report.scenarios.push(scene);
  pending = id;
  page = await preview.newPage();
  await page.setViewport({width, height});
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

const controls = () => page.evaluate(() => {
  const bar = document.getElementById('recordingBar');
  const box = id => {
    const el = document.getElementById(id);
    if (!el || el.classList.contains('hidden')) return null;
    const r = el.getBoundingClientRect();
    return [r.left, r.top, r.width, r.height].map(Math.round);
  };
  return {bar: box('recordingBar'), time: box('recordingTime'), hint: box('recordingHint'),
    cancel: box('cancelRecording'), finish: Boolean(document.getElementById('finishRecording')),
    timeText: document.getElementById('recordingTime').textContent,
    hintText: document.getElementById('recordingHint').textContent,
    cancelTag: document.getElementById('cancelRecording').tagName};
});

async function partial(finalized, tentative) {
  await page.evaluate(({finalized, tentative}) => window.Native.onVoicePartial(finalized, tentative),
    {finalized, tentative});
}

// Where the page's parts are: none of them may move while the words change.
const frame = () => page.evaluate(() => {
  const box = element => { if (!element) return [0, 0, 0, 0]; const r = element.getBoundingClientRect(); return [r.left, r.top, r.width, r.height].map(Math.round); };
  const byId = id => document.getElementById(id);
  return {partial: box(byId('voicePartial')), messages: box(byId('messages')),
    bar: box(byId('recordingBar')), mic: box(byId('micBtn')),
    voiceMode: box(byId('voiceMode')), textMode: box(byId('textMode')),
    input: box(byId('textInput')), composer: box(document.querySelector('.composer'))};
});
const rowHeight = current => (current.textMode[3] ? current.textMode : current.voiceMode)[3];
const insideRow = (part, row) => part[1] >= row[1] - 1 && part[1] + part[3] <= row[1] + row[3] + 1 &&
  part[0] >= row[0] - 1 && part[0] + part[2] <= row[0] + row[2] + 1;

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
  preview = await openPreview();
  report.browser = await preview.browser.version();

  await scenario('tentative-grows-while-holding-and-final-text-is-sent', {draft: '先写好的草稿'});
  assert.deepEqual(await card(), {hidden: true, visible: false, text: '', finalized: '', tentative: ''});
  const idle = await frame();
  assert(idle.textMode[3] > 0, pending + ': the draft is shown in text mode');
  await start();
  await page.evaluate(() => { window.realtimeFixture.bridgeCalls = 0; });
  // The live line is in the bottom row, at its full size, before the first word is heard.
  const opened = await card();
  assert.deepEqual([opened.visible, opened.finalized, opened.tentative], [true, '', ''], pending + ': open before the first word');
  const still = await frame();
  const row = still.textMode[3] ? still.textMode : still.voiceMode;
  assert.equal(rowHeight(still), rowHeight(idle), pending + ': the bottom row keeps its height when speaking starts');
  assert(still.partial[3] > 0 && still.partial[3] < 32, pending + ': the live text takes one line: ' + JSON.stringify(still));
  assert(insideRow(still.partial, row), pending + ': live text is inside the bottom row: ' + JSON.stringify(still));
  const liveControls = await controls();
  assert.equal(liveControls.finish, false, pending + ': the separate finish button is gone; the microphone ends recording');
  assert.equal(liveControls.cancelTag, 'BUTTON', pending + ': cancel stays a small text button');
  assert.equal(liveControls.hintText, '松开发送', pending + ': the release hint stays in the row');
  assert(liveControls.time && liveControls.hint && liveControls.cancel, pending + ': timer, hint and cancel are present: ' + JSON.stringify(liveControls));
  assert(liveControls.timeText.length > 0, pending + ': the timer has text');
  for (const part of [liveControls.bar, liveControls.time, liveControls.hint, liveControls.cancel])
    assert(insideRow(part, row), pending + ': recording controls share the bottom row: ' + JSON.stringify(liveControls));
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
  // Longer than the row, then rewritten shorter: it scrolls left to the newest words, same size.
  await partial('我们讨论报销单。', '下一句很长'.repeat(120));
  assert.deepEqual(await frame(), still, pending + ': nothing moves when the text outgrows the row');
  const overflow = await page.$eval('#voicePartial', el => ({
    whiteSpace: getComputedStyle(el).whiteSpace, scrollWidth: el.scrollWidth, clientWidth: el.clientWidth,
    scrollLeft: el.scrollLeft, height: el.getBoundingClientRect().height }));
  assert.equal(overflow.whiteSpace, 'nowrap', pending + ': live text stays on one line');
  assert(overflow.scrollWidth > overflow.clientWidth &&
    overflow.scrollWidth - overflow.clientWidth - overflow.scrollLeft < 2,
    pending + ': the newest words stay in view: ' + JSON.stringify(overflow));
  await partial('我们讨论报销单。', '下一句');
  assert.deepEqual(await frame(), still, pending + ': nothing moves when a sentence is rewritten shorter');
  const settledShort = await page.$eval('#voicePartial', el => ({
    scrollWidth: el.scrollWidth, clientWidth: el.clientWidth, scrollLeft: el.scrollLeft }));
  assert(settledShort.scrollWidth <= settledShort.clientWidth + 1 && settledShort.scrollLeft <= 1,
    pending + ': a shorter sentence scrolls back out: ' + JSON.stringify(settledShort));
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
  assert.equal(rowHeight(await frame()), rowHeight(idle), pending + ': the bottom row keeps its height after release');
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
  const cancelIdle = await frame();
  await start();
  await partial('', '这段');
  observe('V01', await state());
  await partial('', '这段不要');
  observe('V02', await state());
  assert.equal((await card()).visible, true);
  const cancelControls = await controls();
  assert(cancelControls.cancel, pending + ': the cancel button is in the recording row');
  await page.click('#cancelRecording');
  assert.deepEqual(await card(), {hidden: true, visible: false, text: '', finalized: '', tentative: ''});
  assert.equal(await page.$eval('#recordingBar', el => el.classList.contains('hidden')), true);
  assert.equal(rowHeight(await frame()), rowHeight(cancelIdle), pending + ': the bottom row keeps its height after cancel');
  assert.equal(await value(), '', pending + ': nothing is left in the input box');
  assert.deepEqual(await submissions(), [], pending + ': a cancelled recording sends nothing');
  await noRecognisingText('after cancel');
  observe('V05', await state());
  assert.deepEqual(page.previewErrors, []);
  traces.push(scene.trace);

  await scenario('failure-clears-the-tentative-text-and-keeps-the-draft', {draft: '没发出去的草稿'});
  const failureIdle = await frame();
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
  assert.equal(rowHeight(await frame()), rowHeight(failureIdle), pending + ': the bottom row keeps its height after failure');
  assert.deepEqual(await submissions(), [], pending + ': a failed recording sends nothing');
  await noRecognisingText('after failure');
  observe('V06', await state());
  assert.deepEqual(page.previewErrors, []);
  traces.push(scene.trace);

  await scenario('microphone-button-ends-recording', {width: 1050, height: 780});
  await start();
  await partial('', '按麦克风结束');
  const micId = await draft();
  assert.equal((await card()).visible, true);
  await page.click('#micBtn');
  assert.deepEqual(await card(), {hidden: true, visible: false, text: '', finalized: '', tentative: ''});
  assert.equal(await page.$eval('#recordingBar', el => el.classList.contains('hidden')), true);
  await page.evaluate(({micId}) => window.Native.onCaptureText(micId, 'submission-mic', '按麦克风结束'), {micId});
  await page.waitForFunction(() => window.realtimeFixture.submissions.length === 1, {timeout: 15000});
  assert.deepEqual(await submissions(), [{id: 'submission-mic', text: '按麦克风结束'}], pending + ': the microphone button ends and sends');
  await scenario('release-clears-tentative-and-shows-own-message-before-reply', {width: 1050, height: 780});
  await page.evaluate(() => {
    window.Native.onReplyBegin('previous-reply', '上一轮问题');
    window.Native.onChatToken('previous-reply', '正在回答');
    window.realtimeFixture.holdReplies = true;
  });
  await start();
  await partial('我们讨论报销单。', '这一段');
  observe('V01', await state());
  await partial('我们讨论报销单。下一句。', '');
  observe('V03', await state());
  const releaseId = await draft();
  await page.evaluate(async () => (await import('/js/features/voice/voice.js')).endRecording());
  assert.deepEqual(await card(), {hidden: true, visible: false, text: '', finalized: '', tentative: ''});
  assert.deepEqual(await rows(), ['上一轮问题'], pending + ': tentative words are not sent as the final message');
  const firstFrame = await page.evaluate(({id}) => new Promise(resolve => {
    const started = performance.now();
    window.Native.onCaptureText(id, 'submission-release', '我们讨论报销单。下一句。');
    requestAnimationFrame(() => resolve(performance.now() - started));
  }), {id: releaseId});
  assert.ok(firstFrame < 100, pending + ': own voice message must be on screen within 100 ms: ' + firstFrame);
  await page.waitForFunction(() => window.realtimeFixture.submissions.length === 1, {timeout: 15000});
  await page.waitForSelector('.msg-row.user [data-received]');
  assert.deepEqual(await rows(), ['上一轮问题', '我们讨论报销单。下一句。'], pending + ': own message shows while the previous reply is still running');
  assert.equal(await page.evaluate(async () => (await import('/js/core/state.js')).state.busy), true,
    pending + ': previous reply remains active until it finishes');
  observe('V04', await state());
  assert.deepEqual(await card(), {hidden: true, visible: false, text: '', finalized: '', tentative: ''});
  await page.evaluate(() => {
    window.Native.onChatDone('previous-reply', '上一轮回答');
    window.realtimeFixture.flushReplies();
  });
  await page.waitForFunction(() => window.realtimeFixture.submissions.length === 1);
  await delay(50);
  assert.deepEqual(await rows(), ['上一轮问题', '我们讨论报销单。下一句。'], pending + ': queued reply reuses the same own message');
  assert.equal(await page.evaluate(() => JSON.parse(localStorage.getItem('fixture.realtimeHistory')).filter(row => row.role === 'user').length), 1,
    pending + ': the final message is saved once');
  await noRecognisingText('after the released message');
  assert.deepEqual(page.previewErrors, []);
  traces.push(scene.trace);

  await scenario('narrow-bottom-row-stays-one-line-without-overflow', {width: 390, height: 844});
  const narrowIdle = await frame();
  await start();
  await partial('我们讨论报销单。', '这一句很长很长，在手机宽度下也只占最底下的一行，并且不把页面撑出横向滚动。'.repeat(6));
  const narrow = await frame();
  const narrowRow = narrow.voiceMode;
  assert.equal(rowHeight(narrow), rowHeight(narrowIdle), pending + ': narrow bottom row height stays fixed');
  assert(insideRow(narrow.partial, narrowRow) && insideRow(narrow.bar, narrowRow),
    pending + ': narrow live text and controls stay in the bottom row: ' + JSON.stringify(narrow));
  assert(narrow.partial[3] > 0 && narrow.partial[3] < 32, pending + ': narrow live text stays one line');
  const narrowMetrics = await page.evaluate(() => {
    const partial = document.getElementById('voicePartial');
    const composer = document.querySelector('.composer');
    return {whiteSpace: getComputedStyle(partial).whiteSpace,
      partialRight: partial.getBoundingClientRect().right,
      cancelRight: document.getElementById('cancelRecording').getBoundingClientRect().right,
      documentOverflow: document.documentElement.scrollWidth - innerWidth,
      composerOverflow: composer.scrollWidth - composer.clientWidth,
      newestVisible: partial.scrollWidth > partial.clientWidth &&
        partial.scrollWidth - partial.clientWidth - partial.scrollLeft < 2};
  });
  assert.equal(narrowMetrics.whiteSpace, 'nowrap', pending + ': narrow live text does not wrap');
  assert(narrowMetrics.partialRight <= 390 + 1 && narrowMetrics.cancelRight <= 390 + 1,
    pending + ': narrow row stays inside the viewport: ' + JSON.stringify(narrowMetrics));
  assert(narrowMetrics.documentOverflow <= 1 && narrowMetrics.composerOverflow <= 1,
    pending + ': narrow page does not overflow horizontally: ' + JSON.stringify(narrowMetrics));
  assert.equal(narrowMetrics.newestVisible, true, pending + ': narrow overflow keeps the newest words visible');
  await page.click('#cancelRecording');
  assert.deepEqual(await card(), {hidden: true, visible: false, text: '', finalized: '', tentative: ''});
  assert.equal(rowHeight(await frame()), rowHeight(narrowIdle), pending + ': narrow row height unchanged after cancel');
  assert.deepEqual(page.previewErrors, []);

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
