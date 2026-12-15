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
  S02: '宿主接受回执',
  S03: '宿主拒绝，撤回气泡并恢复草稿'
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
    begin(id, text) { window.Native.onReplyBegin(id, text); },
    flush() { for (const item of this.queue.splice(0)) window.Native.onReplyBegin(item.id, item.text); },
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
    }
  };
  document.addEventListener('keydown', event => {
    if (event.key === 'Enter' && !event.shiftKey) host.observeFrame(performance.now());
  }, true);
  function save(text, shown) {
    const lines = JSON.parse(localStorage.getItem(ledger));
    const id = 'turn-' + (++host.seq);
    lines.push({id, at: lines.length + 1, role: 'user', content: shown});
    localStorage.setItem(ledger, JSON.stringify(lines));
    if (host.autoBegin) host.begin(id, shown); else host.queue.push({id, text: shown});
    return id;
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
        () => { save(text, text); return true; });
    },
    undoCard(raw) {
      const request = JSON.parse(raw);
      host.undoRequests.push(request);
      const status = host.undoResult;
      if (status === 'saved' || status === 'version_conflict') {
        const lines = JSON.parse(localStorage.getItem(ledger) || '[]');
        const href = '#card=' + encodeURIComponent(request.cardId);
        for (const line of lines) for (const undo of line.undos || [])
          if (undo.href === href && undo.revision === request.revision)
            undo.status = status === 'saved' ? 'undone' : 'changed';
        localStorage.setItem(ledger, JSON.stringify(lines));
      }
      return JSON.stringify({status, cardId: request.cardId, revision: request.revision});
    },
    submitVoice(id, text, payload) {
      return answer(() => host.submissions.push({kind: 'voice', id, text}), () => {
        if (payload !== '[]') {
          const files = JSON.parse(payload);
          const labels = files.map(file => '［附件：' + file.name + '］').join('\n');
          save(text, [text.trim(), labels].filter(Boolean).join('\n'));
        } else {
          save(text, text);
        }
        return true;
      });
    },
    submitPictures(text, payload) {
      const files = JSON.parse(payload);
      return answer(() => host.submissions.push({kind: 'pictures', text, files}), () => {
        const labels = files.map(file => '［附件：' + file.name + '］').join('\n');
        save(text, [text.trim(), labels].filter(Boolean).join('\n'));
        return true;
      });
    }
  };
}

const destination = process.argv[2];
assert(process.argv.length <= 3, 'Usage: node chat-send-immediate.mjs [evidence-directory]');
const dir = destination ? path.resolve(destination) : await fs.mkdtemp(path.join(os.tmpdir(), 'reduction-send-immediate-'));
await fs.mkdir(dir, {recursive: true});
const report = {status: 'running', negativeControl: null, spec: 'docs/plugin/standard/chat/chat-composer.md', section: '发送状态图', scenarios: [], covered: []};
let preview, page, scene, pending, machine, trace;
const traces = [];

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
const frame = () => page.evaluate(() => window.sendFixture.frame);
const longTasks = () => page.evaluate(() => window.sendFixture.longTasks.slice());

async function waitSubmissions(count) {
  await page.waitForFunction(expected => window.sendFixture.submissions.length >= expected, {timeout: 15000}, count);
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

try {
  const diagram = await readDocumentedMachine(spec, {section: '发送状态图', labels: sendLabels});
  machine = diagram.machine;
  const mergedDiagram = await readDocumentedMachine(spec, {section: '连说两句时的并入标记', labels: {
    CH01: '这一轮处理中再发一句', CH02: '宿主确认并入当前轮', CH03: '未并入，正常排队',
    CH04: '这一轮的回复出现', CH05: '刷新对话记录'
  }});
  preview = await openPreview();
  report.browser = await preview.browser.version();

  await scenario('message-appears-before-the-host-receipt', {autoBegin: false, blockMs: 2000});
  await send('先看见我的消息');
  const painted = await waitFrame();
  assertPainted(painted, '先看见我的消息');
  observe('S01', 'Sending');
  await waitSubmissions(1);
  assert.deepEqual(await submissions(), [{kind: 'text', text: '先看见我的消息'}], pending + ': one submission');
  await assertOne('先看见我的消息');
  assert.equal(await value(), '');
  assert.equal(await disabled(), true);
  scene.steps.push({step: 'drawn before onReplyBegin', rows: await rows()});
  await page.evaluate(() => window.sendFixture.flush());
  await page.waitForSelector('.msg-row.assistant');
  await assertOne('先看见我的消息');
  observe('S02', 'Accepted');
  scene.steps.push({step: 'delayed receipt reuses the bubble', rows: await rows()});
  await page.click(input);
  await page.keyboard.sendCharacter('下一句');
  assert.equal(await value(), '下一句', pending + ': the composer takes the next message');
  await replace('');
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
  await send('第一句');
  await waitSubmissions(1);
  await page.waitForSelector('.msg-row.assistant');
  assert.equal(await busy(), true);
  await page.evaluate(() => { window.sendFixture.autoBegin = false; });
  await page.click(input);
  await page.keyboard.sendCharacter('第二句');
  await page.keyboard.press('Enter');
  await waitSubmissions(2);
  await page.waitForSelector('.msg-row.user [data-received]');
  await page.evaluate(() => {
    const key = 'fixture.sendHistory';
    const lines = JSON.parse(localStorage.getItem(key));
    const merged = {...lines.at(-1), merged: true};
    lines[lines.length - 1] = merged;
    localStorage.setItem(key, JSON.stringify(lines));
    window.Native.onMessageMerged(merged.id, merged.content);
  });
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
  mergedDiagram.machine.verifyTrace([
    {event: 'CH01', state: 'Sending'}, {event: 'CH02', state: 'Merged'},
    {event: 'CH04', state: 'Replied'}, {event: 'CH05', state: 'Replied'}
  ]);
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
  assert.deepEqual(await submissions(), [{kind: 'voice', id: 'submission-1', text: '口述的一句话'}]);
  await assertOne('口述的一句话');
  await page.evaluate(() => window.sendFixture.flush());
  await page.waitForSelector('.msg-row.assistant');
  observe('S02', 'Accepted');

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
      RU01: '回复对应的改动含卡片',
      RU02: '同一改动只保留一条',
      RU03: '点撤销且卡片仍是改动后的版本',
      RU04: '卡片之后又被改过',
      RU05: '刷新或重启读回已撤销',
      RU06: '刷新或重启读回已改过',
    }
  });
  const undoA = {title:'报告卡', href:'#card=card-a', revision:'a'.repeat(64), status:'available'};
  const undoB = {title:'乙卡', href:'#card=card-b', revision:'b'.repeat(64), status:'available'};
  await scenario('reply-undo-entry-follows-the-saved-record', {
    seedHistory: [
      {id:'undo-origin', at:1, role:'user', content:'改一下'},
      {id:'undo-a', at:2, role:'assistant', speech:'改好了。', spoken:'改好了。', content:'改好了。',
       cards:[{title:'报告卡',href:'#card=card-a'}], undos:[undoA, {...undoA, title:'重复条目'}]},
      {id:'undo-b', at:3, role:'assistant', speech:'又改了。', spoken:'又改了。', content:'又改了。',
       cards:[{title:'乙卡',href:'#card=card-b'}], undos:[undoB]},
      {id:'undo-none', at:4, role:'assistant', speech:'没改卡。', spoken:'没改卡。', content:'没改卡。'}
    ]
  });
  const undoButtons = () => page.$$eval('.msg-row.assistant .bubble', bubbles => bubbles.map(bubble => {
    const button = bubble.querySelector('.reply-card-undo');
    return button ? {text: button.textContent, disabled: button.disabled, state: button.dataset.undoState,
      cardId: button.dataset.cardId, revision: button.dataset.revision} : null;
  }));
  let buttons = await undoButtons();
  assert.deepEqual(buttons, [
    {text:'撤销', disabled:false, state:'available', cardId:'card-a', revision:'a'.repeat(64)},
    {text:'撤销', disabled:false, state:'available', cardId:'card-b', revision:'b'.repeat(64)},
    null
  ], pending + ': one undo entry per change, duplicates merged');
  const undoTraces = [
    [{event:'RU01', state:'Valid'}, {event:'RU02', state:'Valid'}],
    [{event:'RU01', state:'Valid'}],
  ];
  await page.evaluate(() => { window.sendFixture.undoResult = 'saved'; });
  await page.click('#messages .msg-row.assistant:nth-child(2) .reply-card-undo');
  await page.waitForFunction(() => document.querySelector('#messages .msg-row.assistant .reply-card-undo')?.textContent === '已撤销');
  const firstRequest = await page.evaluate(() => window.sendFixture.undoRequests[0]);
  assert.deepEqual({cardId:firstRequest.cardId, revision:firstRequest.revision},
    {cardId:'card-a', revision:'a'.repeat(64)});
  undoTraces[0].push({event:'RU03', state:'Undone'});
  await page.reload({waitUntil:'load'});
  await page.waitForSelector('#splash', {hidden:true});
  await page.waitForSelector('.msg-row.assistant .bubble', {visible:true});
  buttons = await undoButtons();
  assert.equal(buttons[0].text, '已撤销');
  assert.equal(buttons[0].disabled, true);
  assert.equal(buttons[1].text, '撤销');
  undoTraces[0].push({event:'RU05', state:'Undone'});
  await page.evaluate(() => { window.sendFixture.undoResult = 'version_conflict'; });
  await page.click('#messages .msg-row.assistant:nth-child(3) .reply-card-undo');
  await page.waitForFunction(() => document.querySelectorAll('.msg-row.assistant .reply-card-undo')[1]?.textContent === '卡片已改过，无法撤销');
  undoTraces[1].push({event:'RU04', state:'Changed'});
  await page.reload({waitUntil:'load'});
  await page.waitForSelector('#splash', {hidden:true});
  await page.waitForSelector('.msg-row.assistant .bubble', {visible:true});
  buttons = await undoButtons();
  assert.equal(buttons[1].text, '卡片已改过，无法撤销');
  assert.equal(buttons[1].disabled, true);
  undoTraces[1].push({event:'RU06', state:'Changed'});
  report.replyUndo = replyUndo.machine.verifyCoverage(undoTraces);
  assert.deepEqual(page.previewErrors, []);
  scene.steps.push({step:'reply undo entries show validity and survive reload', buttons, machine:report.replyUndo});

  if (trace.length) traces.push([...trace]);
  report.covered = machine.verifyCoverage(traces);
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
