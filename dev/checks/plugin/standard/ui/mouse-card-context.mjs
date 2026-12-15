import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {openPreview} from '../../../support/browser/playwright-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';
import {installPreviewCardWrites} from '../../../support/browser/card-write-fixture.mjs';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const spec = new URL('../../../../../docs/platform/windows/mouse-context.md', import.meta.url);
const noticeSpec = new URL('../../../../../docs/plugin/standard/cards/card-page-mode.md', import.meta.url);
const noticeLabels = {
  EU01: '阅读时卡片被别处改动',
  EU02: '卡片再次被改动，换成最新一次',
  EU03: '点撤销且版本仍匹配',
  EU04: '用户编辑这张卡',
  EU05: '关掉这张卡',
  EU06: '点撤销时卡片已被抢改，提示未完成'
};
const labels = {
  MP09: '鼠标移到卡片某一块',
  MP10: '鼠标移到另一块',
  MP11: '鼠标离开卡片',
  MP12: '按住说话键',
  MP13: '按住期间移到另一块',
  MP14: '松开发送',
  MP15: '取消录音',
  MP16: '打字或普通语音发送',
  MP17: '不在卡片上发送'
};
const destination = process.argv[2];
assert(process.argv.length <= 3, 'Usage: node mouse-card-context.mjs [evidence-directory]');
const dir = destination ? path.resolve(destination) : await fs.mkdtemp(path.join(os.tmpdir(), 'reduction-mouse-card-'));
await fs.mkdir(dir, {recursive: true});
const report = {status: 'running', negativeControl: null, spec: 'docs/platform/windows/mouse-context.md', section: '指着卡片说', scenarios: [], covered: []};
let preview, page;
let traces = [];
let noticeFinal = [];
const trace = [];
let pending = '';

function installHost(settings) {
  window.__cards = {
    '报告': {
      id: 'card-report', purpose: '鼠标所指测试',
      text: '<!doctype html><html><body>' +
        '<h2>标题</h2>' +
        '<p>这是要改短的段落。</p>' +
        '<ul><li>列表项甲</li><li>列表项乙</li></ul>' +
        '<table><caption>成绩</caption><tr><th>姓名</th><th>分数</th></tr><tr><td>甲</td><td>90</td></tr></table>' +
        '<figure><svg width="80" height="40"><rect width="80" height="40"/></svg><figcaption>图注文字</figcaption></figure>' +
        '</body></html>'
    }
  };
  const ledgerKey = 'fixture.pointer.history';
  if (!localStorage.getItem(ledgerKey)) localStorage.setItem(ledgerKey, '[]');
  window.pointer = '';
  window.pointerCalls = [];
  window.submissions = [];
  let seq = 0;
  const save = (kind, text) => {
    const pointer = window.pointer ? JSON.parse(window.pointer) : null;
    window.submissions.push({kind, text, pointer});
    const lines = JSON.parse(localStorage.getItem(ledgerKey));
    const id = 'turn-' + (++seq);
    const at = lines.length + 1;
    lines.push({id, at, role: 'user', content: text, ...(pointer ? {pointer} : {})});
    lines.push({id: id + '-reply', at: at + 1, role: 'assistant', content: '收到。'});
    localStorage.setItem(ledgerKey, JSON.stringify(lines));
    window.Native.onReplyBegin(id, text);
    window.Native.onChatDone(id, '收到。');
    return true;
  };
  window.Android = {
    loadSettings: () => JSON.stringify(settings),
    loadHistory: () => localStorage.getItem(ledgerKey),
    setPointerContext: raw => { window.pointer = raw; window.pointerCalls.push(raw); },
    submitText: text => save('text', text),
    submitVoice: (_id, text) => save('voice', text),
    hasMicPermission: () => true,
    requestMicPermission: () => { setTimeout(() => window.Native.onMicPermission(true), 1); },
    voiceState: () => '{"state":"IDLE"}',
    pcState: () => 'connected',
    updateState: () => 'idle',
    updateVersion: () => '',
    getAppInfo: () => '',
    speak: () => {},
    stopSpeaking: () => {},
    copyText: () => {},
    vibrate: () => {},
  };
}

async function openCard() {
  page = await preview.newPage();
  await page.setViewportSize({width: 1120, height: 900});
  await page.addInitScript(installHost, previewSettings());
  await page.addInitScript(installPreviewCardWrites);
  await page.goto(preview.origin + '/?capture=1', {waitUntil: 'load'});
  await page.locator('#splash').waitFor({state: 'hidden'});
  await page.locator('#tabCards').click();
  await page.locator('#cardList .card-row', {hasText: '报告'}).first().click();
  await page.locator('#cardBody iframe').waitFor({state: 'attached'});
  await page.frameLocator('#cardBody iframe').locator('p', {hasText: '这是要改短的段落。'}).waitFor();
}

async function prepareComposer(text) {
  if (!(await page.locator('#textInput').isVisible())) await page.locator('#micBtn').click();
  await page.locator('#textInput').fill(text);
}

async function boxFor(selector) {
  const box = await page.frameLocator('#cardBody iframe').locator(selector).boundingBox();
  assert(box, 'missing box for ' + selector);
  return {x: box.x + box.width / 2, y: box.y + box.height / 2};
}

async function hover(selector, expected) {
  const {x, y} = await boxFor(selector);
  await page.mouse.move(x, y);
  await page.waitForFunction(value => {
    if (!window.pointer) return false;
    const pointer = JSON.parse(window.pointer);
    return Object.entries(value).every(([key, expected]) => pointer[key] === expected ||
      (Array.isArray(pointer[key]) && pointer[key].includes(expected)));
  }, expected, {timeout: 5000});
}

async function observe() {
  return page.evaluate(() => {
    const doc = document.querySelector('#cardBody iframe')?.contentDocument;
    const highlighted = [...(doc?.querySelectorAll('.card-pointer-target') || [])].map(el => ({
      tag: el.tagName,
      text: el.textContent.trim().slice(0, 80),
      outline: doc.defaultView.getComputedStyle(el).outlineColor
    }));
    return {pointer: window.pointer ? JSON.parse(window.pointer) : null, highlighted,
      submissions: window.submissions.slice()};
  });
}

function pointerState(observation) {
  if (!observation.pointer) return 'Outside';
  return observation.highlighted.length ? 'Holding' : 'Pointing';
}

async function record(event, state) {
  pending = event;
  trace.push({event, state});
  diagram.machine.verifyTrace(trace);
  report.scenarios.at(-1).steps.push({event, state});
}

async function scenario(id, run) {
  pending = id;
  if (trace.length) traces.push([...trace]);
  trace.length = 0;
  const scene = {id, steps: []};
  report.scenarios.push(scene);
  await run();
  assert.deepEqual(page.previewErrors, [], id + ' page errors');
}

let diagram, notice;
try {
  diagram = await readDocumentedMachine(spec, {section: '指着卡片说', labels});
  notice = await readDocumentedMachine(noticeSpec, {section: '外部改动提示', labels: noticeLabels});
  preview = await openPreview();
  report.browser = await preview.browser.version();

  await scenario('outside-send-has-no-card-context', async () => {
    await openCard();
    await prepareComposer('今天有什么事');
    await page.mouse.move(5, 5);
    await page.waitForFunction(() => window.pointer === '');
    await page.keyboard.press('Enter');
    await page.waitForFunction(() => window.submissions.length === 1);
    const seen = await observe();
    assert.equal(seen.submissions[0].pointer, null);
    const stored = await page.evaluate(() => JSON.parse(window.Android.loadHistory()));
    assert.equal(stored[0].pointer, undefined);
    await record('MP17', 'Sent');
  });

  await scenario('table-cell-context-on-send', async () => {
    await openCard();
    await prepareComposer('这个数对吗');
    await hover('p', {kind: 'paragraph', block: 2, text: '这是要改短的段落。'});
    await record('MP09', pointerState(await observe()));
    await hover('td:has-text("90")', {kind: 'table-cell', block: 4, row: 2, column: 2, rowLabel: '甲', columnLabel: '分数', text: '90'});
    await record('MP10', pointerState(await observe()));
    await page.keyboard.press('Enter');
    await page.waitForFunction(() => window.submissions.length === 1);
    const seen = await observe();
    const pointer = seen.submissions[0].pointer;
    assert.equal(pointer.cardId, 'card-report');
    assert.equal(pointer.cardName, '报告');
    assert.equal(pointer.kind, 'table-cell');
    assert.equal(pointer.block, 4);
    assert.equal(pointer.row, 2);
    assert.equal(pointer.column, 2);
    assert.equal(pointer.rowLabel, '甲');
    assert.equal(pointer.columnLabel, '分数');
    assert.equal(pointer.text, '90');
    await record('MP16', 'Sent');
  });

  await scenario('hold-highlights-and-changes-block', async () => {
    await openCard();
    await hover('p', {kind: 'paragraph', text: '这是要改短的段落。'});
    await record('MP09', pointerState(await observe()));
    await page.evaluate(() => window.Native.onPointerHold(true));
    await page.waitForFunction(() => {
      const doc = document.querySelector('#cardBody iframe')?.contentDocument;
      return doc?.querySelectorAll('.card-pointer-target').length === 1;
    });
    const held = await observe();
    assert.equal(pointerState(held), 'Holding');
    assert.equal(held.highlighted[0].tag, 'P');
    assert.equal(held.highlighted[0].outline, 'rgb(84, 139, 201)');
    await record('MP12', 'Holding');
    await hover('td:has-text("90")', {kind: 'table-cell', text: '90'});
    await page.waitForFunction(() => {
      const doc = document.querySelector('#cardBody iframe')?.contentDocument;
      const nodes = [...(doc?.querySelectorAll('.card-pointer-target') || [])];
      return nodes.length === 1 && nodes[0].tagName === 'TD' && nodes[0].textContent.trim() === '90';
    });
    await record('MP13', 'Holding');
    await page.evaluate(() => window.Native.onPointerHold(false));
    await page.waitForFunction(() => {
      const doc = document.querySelector('#cardBody iframe')?.contentDocument;
      return doc?.querySelectorAll('.card-pointer-target').length === 0;
    });
    await record('MP15', pointerState(await observe()));
    await page.mouse.move(5, 5);
    await page.waitForFunction(() => window.pointer === '');
    await record('MP11', pointerState(await observe()));
  });

  await scenario('release-sends-pointed-block-and-clears-highlight', async () => {
    await openCard();
    await prepareComposer('这段再短一点');
    await hover('p', {kind: 'paragraph', text: '这是要改短的段落。'});
    await record('MP09', pointerState(await observe()));
    await page.evaluate(() => window.Native.onPointerHold(true));
    await page.waitForFunction(() => {
      const doc = document.querySelector('#cardBody iframe')?.contentDocument;
      return doc?.querySelectorAll('.card-pointer-target').length === 1;
    });
    await record('MP12', 'Holding');
    await page.evaluate(() => window.Native.onPointerHold(false));
    await page.waitForFunction(() => {
      const doc = document.querySelector('#cardBody iframe')?.contentDocument;
      return doc?.querySelectorAll('.card-pointer-target').length === 0;
    });
    await page.keyboard.press('Enter');
    await page.waitForFunction(() => window.submissions.length === 1);
    const seen = await observe();
    assert.equal(seen.submissions[0].pointer.kind, 'paragraph');
    assert.equal(seen.submissions[0].pointer.block, 2);
    assert.equal(seen.submissions[0].pointer.text, '这是要改短的段落。');
    assert.equal(seen.highlighted.length, 0);
    await record('MP14', 'Sent');
  });

  await scenario('voice-send-keeps-context-after-reload', async () => {
    await openCard();
    await hover('p', {kind: 'paragraph', text: '这是要改短的段落。'});
    await record('MP09', pointerState(await observe()));
    const accepted = await page.evaluate(async () => {
      const chat = await import('/js/features/chat/chat.js');
      return chat.sendText('把这段改短', 'voice-fixture');
    });
    assert.equal(accepted, true);
    await page.waitForFunction(() => window.submissions.length === 1);
    assert.equal((await observe()).submissions[0].kind, 'voice');
    assert.equal((await observe()).submissions[0].pointer.text, '这是要改短的段落。');
    await record('MP16', 'Sent');
    await page.reload({waitUntil: 'load'});
    await page.locator('#splash').waitFor({state: 'hidden'});
    const stored = await page.evaluate(() => JSON.parse(window.Android.loadHistory()));
    const row = stored.find(line => line.role === 'user' && line.content === '把这段改短');
    assert(row?.pointer);
    assert.equal(row.pointer.cardId, 'card-report');
    assert.equal(row.pointer.block, 2);
    assert.equal(row.pointer.text, '这是要改短的段落。');
    assert.deepEqual(page.previewErrors, []);
  });

  await scenario('external-edit-highlights-and-undoes', async () => {
    await openCard();
    const noticeTrace = [];
    const recordNotice = async (event, state) => {
      noticeTrace.push({event, state});
      notice.machine.verifyTrace(noticeTrace);
      report.scenarios.at(-1).steps.push({notice: event, state});
    };
    const changeCard = (from, to, notify = true) => page.evaluate(({from, to, notify}) => {
      const before = JSON.parse(window.Android.cardEditorSnapshot('card-report'));
      const replacement = before.content.replace(from, to);
      const receipt = JSON.parse(window.Android.submitCardWrite(JSON.stringify({
        operationId: crypto.randomUUID(), scope: window.Android.cardWriteScope(),
        action: 'save', cardId: before.cardId, revision: before.revision, content: replacement
      })));
      if (notify) window.Native.onCardsChanged('card-report');
      return receipt.status;
    }, {from, to, notify});
    const waitNotice = (text, count = 1) => page.waitForFunction(({text, count}) => {
      const doc = document.querySelector('#cardBody iframe')?.contentDocument;
      return Boolean(doc?.body?.textContent.includes(text)) &&
        doc.querySelectorAll('.card-edit-just-changed').length === count &&
        Boolean(doc.querySelector('.card-edit-undo'));
    }, {text, count});
    const clickNotice = () => page.evaluate(() =>
      document.querySelector('#cardBody iframe').contentDocument.querySelector('.card-edit-undo').click());
    const reopenCard = async () => {
      await page.locator('#cardList .card-row', {hasText: '报告'}).first().click();
      await page.locator('#cardBody iframe').waitFor({state: 'attached'});
    };

    assert.equal(await changeCard('这是要改短的段落。', '模型改过的段落。'), 'saved');
    await waitNotice('模型改过的段落。');
    const first = await page.evaluate(() => {
      const doc = document.querySelector('#cardBody iframe').contentDocument;
      return {highlight: doc.querySelector('.card-edit-just-changed')?.textContent,
        undo: doc.querySelector('.card-edit-undo')?.textContent};
    });
    assert.match(first.highlight, /模型改过的段落/);
    assert.equal(first.undo, '撤销');
    await recordNotice('EU01', 'Notice');
    await page.waitForTimeout(6300);
    assert.equal(await page.evaluate(() =>
      Boolean(document.querySelector('#cardBody iframe')?.contentDocument?.querySelector('.card-edit-undo'))), true,
      'the undo button must stay after six seconds');

    assert.equal(await changeCard('模型改过的段落。', '模型又改过的段落。'), 'saved');
    await waitNotice('模型又改过的段落。');
    await recordNotice('EU02', 'Notice');
    await clickNotice();
    await page.waitForFunction(() => {
      const doc = document.querySelector('#cardBody iframe')?.contentDocument;
      return Boolean(doc?.body?.textContent.includes('模型改过的段落。')) &&
        !doc.querySelector('.card-edit-undo') && !doc.querySelector('.card-edit-just-changed');
    });
    await recordNotice('EU03', 'Clear');

    assert.equal(await changeCard('模型改过的段落。', '关掉前的改动。'), 'saved');
    await waitNotice('关掉前的改动。');
    await recordNotice('EU01', 'Notice');
    await page.locator('#cardBackToDirectory').click();
    await page.locator('#cardList').waitFor({state: 'visible'});
    await reopenCard();
    await page.waitForFunction(() => Boolean(document.querySelector('#cardBody iframe')?.contentDocument?.body?.textContent.includes('关掉前的改动。')));
    assert.equal(await page.evaluate(() =>
      Boolean(document.querySelector('#cardBody iframe')?.contentDocument?.querySelector('.card-edit-undo'))), false);
    await recordNotice('EU05', 'Clear');

    assert.equal(await changeCard('关掉前的改动。', '编辑前的改动。'), 'saved');
    await waitNotice('编辑前的改动。');
    await recordNotice('EU01', 'Notice');
    await page.frameLocator('#cardBody iframe').locator('h2').click();
    await page.waitForFunction(() => !document.getElementById('cardEditor').classList.contains('hidden'));
    assert.equal(await page.evaluate(() =>
      Boolean(document.querySelector('#cardBody iframe')?.contentDocument?.querySelector('.card-edit-undo'))), false);
    await recordNotice('EU04', 'Clear');
    await page.locator('#cardBackToDirectory').click();
    await page.locator('#cardList').waitFor({state: 'visible'});
    await reopenCard();
    await page.waitForFunction(() => Boolean(document.querySelector('#cardBody iframe')?.contentDocument?.body?.textContent.includes('编辑前的改动。')));

    assert.equal(await changeCard('编辑前的改动。', '待撤销的改动。'), 'saved');
    await waitNotice('待撤销的改动。');
    await recordNotice('EU01', 'Notice');
    // The UI still shows the first change; a second edit arrives without a host notification.
    assert.equal(await changeCard('待撤销的改动。', '抢改后的段落。', false), 'saved');
    await page.waitForFunction(() => Boolean(document.querySelector('#cardBody iframe')?.contentDocument?.body?.textContent.includes('待撤销的改动。')));
    await clickNotice();
    await page.waitForFunction(() => document.querySelector('#toast')?.textContent.includes('卡片已变化'));
    await recordNotice('EU06', 'Notice');
    const kept = await page.evaluate(() => JSON.parse(window.Android.cardEditorSnapshot('card-report')).content);
    assert.match(kept, /抢改后的段落/);
    noticeFinal = [...noticeTrace];
    report.scenarios.at(-1).steps.push({step: 'changed block highlighted with undo and reverted; undo worked until closed or edited; stale click kept newer edit',
      noticeCoverage: notice.machine.verifyCoverage([noticeTrace])});
  });

  if (trace.length) traces.push([...trace]);
  pending = 'coverage';
  report.covered = diagram.machine.verifyCoverage(traces).sort();
  report.noticeCovered = notice.machine.verifyCoverage([noticeFinal]).sort();
  assert.throws(() => notice.machine.verifyTrace([{event: 'EU03', state: 'Clear'}]), error => /EU03/.test(error.message));
  report.noticeComparisonControl = {event: 'EU03', detected: true};
  const wrong = traces[0].map(step => ({...step}));
  wrong[0].state = 'Pointing';
  assert.throws(() => diagram.machine.verifyTrace(wrong), error => /MP17/.test(error.message));
  report.comparisonControl = {event: 'MP17', observed: 'Pointing', detected: true};
  report.status = 'passed';
} catch (error) {
  report.status = 'failed';
  report.operation = pending;
  report.error = [pending, error.stack].filter(Boolean).join('\n');
  if (page && !page.isClosed()) await page.screenshot({path: path.join(dir, 'failure.png')}).catch(() => {});
  process.exitCode = 1;
} finally {
  await preview?.close();
  await fs.writeFile(path.join(dir, 'report.json'), JSON.stringify(report, null, 2) + '\n');
}
console.log('Mouse card context ' + report.status + ' — ' + dir);
if (report.error) console.error(report.error);
