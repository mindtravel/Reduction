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
const slideHtml = '<script>const slides=' + JSON.stringify([
  {draw: "node('主助手',1,2)"}, {draw: "node('第二页',1,2)"}
]) + ';\n</script>';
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
  const bigTable = '<table><thead><tr><th>项目</th>' +
    Array.from({length: 7}, (_, c) => '<th>列' + (c + 1) + '</th>').join('') + '</tr></thead><tbody>' +
    Array.from({length: 10}, (_, r) => '<tr><th>组' + (r + 1) + '</th>' +
      Array.from({length: 7}, (_, c) => '<td>' + ((r + 1) * 100 + c + 1) + '</td>').join('') + '</tr>').join('') +
    '</tbody></table>';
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
    },
    '大表格': {
      id: 'card-big-table', purpose: '表格扫描',
      text: '<!doctype html><html><body>' +
        Array.from({length: 20}, (_, i) => '<p>Section ' + i + ' 合成文字。</p>').join('') + bigTable +
        '</body></html>'
    },
    '演示': {
      id: 'card-slides', purpose: '演示',
      text: '<!doctype html><html><body><p>上一段</p><section data-card-attachment-block data-slides>' +
        '<a data-asset="a_' + 'a'.repeat(32) + '">演示.html</a></section></body></html>'
    }
  };
  const ledgerKey = 'fixture.pointer.history';
  if (!localStorage.getItem(ledgerKey)) localStorage.setItem(ledgerKey, '[]');
  window.pointer = '';
  window.pointerCalls = [];
  window.submissions = [];
  const hostPointer = window.__hostPointer = {cardId: null, version: null, revision: '', builds: 0};
  const revisionFor = text => {
    let hash = 2166136261;
    for (let i = 0; i < text.length; i++) hash = Math.imul(hash ^ text.charCodeAt(i), 16777619) >>> 0;
    return (hash.toString(16).padStart(8, '0') + ((hash ^ 0x9e3779b9) >>> 0).toString(16).padStart(8, '0')).slice(0, 16);
  };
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
    setPointerContext: raw => {
      const value = raw ? JSON.parse(raw) : null;
      if (value?.block) {
        const card = Object.values(window.__cards).find(item => (item.id || '') === value.cardId);
        const source = card?.text ?? '';
        if (hostPointer.cardId !== value.cardId || hostPointer.version !== source) {
          hostPointer.cardId = value.cardId; hostPointer.version = source;
          hostPointer.revision = revisionFor(source); hostPointer.builds++;
        }
        value.ref = hostPointer.revision + '.' + value.block;
      }
      window.pointer = value ? JSON.stringify(value) : '';
      window.pointerCalls.push(window.pointer);
    },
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
    canShareCard: () => !window.privateCard,
    stageCardAttachment: (_name, _type, raw) => { window.size = atob(raw).length; return 'a'.repeat(32); },
    releaseCardAttachment: () => true,
    importCard: source => source,
  };
}

async function openCard(name = '报告', {slides = false, waitText = '这是要改短的段落。'} = {}) {
  page = await preview.newPage();
  await page.setViewportSize({width: 1120, height: 900});
  if (slides) await page.route('**/card-media/file/**', route =>
    route.fulfill({body: slideHtml, contentType: 'application/octet-stream'}));
  await page.addInitScript(installHost, previewSettings());
  await page.addInitScript(installPreviewCardWrites);
  await page.goto(preview.origin + '/?capture=1', {waitUntil: 'load'});
  await page.locator('#splash').waitFor({state: 'hidden'});
  await page.locator('#tabCards').click();
  await page.locator('#cardList .card-row', {hasText: name}).first().click();
  await page.locator('#cardBody iframe').waitFor({state: 'attached'});
  await page.waitForFunction(text =>
    document.querySelector('#cardBody iframe')?.contentDocument?.body?.textContent.includes(text),
    waitText, {timeout: 5000});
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
    const second = await observe();
    assert.equal(second.pointer.ref, await page.evaluate(() => window.__hostPointer.revision + '.4'));
    assert.equal(await page.evaluate(() => window.__hostPointer.builds), 1);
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
    assert.equal(pointer.ref, second.pointer.ref);
    await record('MP16', 'Sent');
  });

  await scenario('table-scan-reuses-directory-and-rebuilds-after-edit', async () => {
    await openCard('大表格', {waitText: 'Section 0'});
    const scan = await page.evaluate(async () => {
      const doc = document.querySelector('#cardBody iframe').contentDocument;
      const cells = [...doc.querySelectorAll('tbody td')];
      const move = node => node.dispatchEvent(new doc.defaultView.PointerEvent('pointermove', {bubbles: true, pointerType: 'mouse'}));
      const start = performance.now();
      for (const cell of cells) move(cell);
      await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
      return {cells: cells.length, ms: +(performance.now() - start).toFixed(1),
        builds: window.__hostPointer.builds, revision: window.__hostPointer.revision,
        pointer: window.pointer ? JSON.parse(window.pointer) : null};
    });
    assert.equal(scan.cells, 70);
    assert.equal(scan.builds, 1);
    const last = scan.pointer;
    assert.equal(last.cardId, 'card-big-table');
    assert.equal(last.cardName, '大表格');
    assert.equal(last.kind, 'table-cell');
    assert.equal(last.block, 21);
    assert.equal(last.row, 11);
    assert.equal(last.column, 8);
    assert.equal(last.rowLabel, '组10');
    assert.equal(last.columnLabel, '列7');
    assert.equal(last.text, '1007');
    assert.equal(last.ref, scan.revision + '.21');
    await record('MP09', pointerState(await observe()));

    const status = await page.evaluate(() => {
      const before = JSON.parse(window.Android.cardEditorSnapshot('card-big-table'));
      const receipt = JSON.parse(window.Android.submitCardWrite(JSON.stringify({
        operationId: crypto.randomUUID(), scope: window.Android.cardWriteScope(), action: 'save',
        cardId: before.cardId, revision: before.revision, content: before.content.replace('Section 0', 'Updated 0')
      })));
      window.Native.onCardsChanged(JSON.stringify({[before.cardId]: receipt.revision}));
      return receipt.status;
    });
    assert.equal(status, 'saved');
    await page.waitForFunction(() => document.querySelector('#cardBody iframe')?.contentDocument?.body?.textContent.includes('Updated 0'));
    const edited = await page.evaluate(async () => {
      const doc = document.querySelector('#cardBody iframe').contentDocument;
      const cell = [...doc.querySelectorAll('tbody td')].at(-1);
      cell.dispatchEvent(new doc.defaultView.PointerEvent('pointermove', {bubbles: true, pointerType: 'mouse'}));
      await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
      return {builds: window.__hostPointer.builds, revision: window.__hostPointer.revision,
        pointer: window.pointer ? JSON.parse(window.pointer) : null};
    });
    assert.equal(edited.builds, 2);
    assert.notEqual(edited.revision, scan.revision);
    assert.equal(edited.pointer.cardId, 'card-big-table');
    assert.equal(edited.pointer.block, 21);
    assert.equal(edited.pointer.row, 11);
    assert.equal(edited.pointer.column, 8);
    assert.equal(edited.pointer.rowLabel, '组10');
    assert.equal(edited.pointer.columnLabel, '列7');
    assert.equal(edited.pointer.text, '1007');
    assert.equal(edited.pointer.ref, edited.revision + '.21');
    report.directoryScan = {cells: scan.cells, ms: scan.ms, builds: scan.builds, editedBuilds: edited.builds,
      beforeRef: last.ref, afterRef: edited.pointer.ref};
    await record('MP10', pointerState(await observe()));
    await page.mouse.move(5, 5);
    await page.waitForFunction(() => window.pointer === '');
    await record('MP11', pointerState(await observe()));
  });

  await scenario('slide-page-and-flip-update-and-send', async () => {
    await openCard('演示', {slides: true, waitText: '上一段'});
    const frame = page.frameLocator('#cardBody iframe');
    await frame.getByText('主助手', {exact: true}).first().waitFor({timeout: 6000});
    await prepareComposer('翻页后问这一页');
    await hover('p', {kind: 'paragraph', block: 1, text: '上一段'});
    await record('MP09', pointerState(await observe()));
    await page.evaluate(() => {
      const win = document.querySelector('#cardBody iframe').contentWindow;
      window.__slideClones = 0;
      const clone = win.Node.prototype.cloneNode;
      win.Node.prototype.cloneNode = function(...args) { window.__slideClones++; return clone.apply(this, args); };
    });
    const slideBox = await frame.locator('.slide-reader small').first().boundingBox();
    await page.mouse.move(slideBox.x + slideBox.width / 2, slideBox.y + slideBox.height / 2);
    await page.waitForFunction(() => {
      const pointer = window.pointer ? JSON.parse(window.pointer) : null;
      return pointer?.kind === 'slide-page' && pointer.page === 1 && pointer.text === '主助手';
    }, {timeout: 5000});
    assert.equal(await page.evaluate(() => window.__slideClones), 0);
    await record('MP10', pointerState(await observe()));
    await frame.getByRole('button', {name: '下一页', exact: true}).click();
    const nextBox = await frame.locator('.slide-reader small').first().boundingBox();
    await page.mouse.move(nextBox.x + nextBox.width / 2, nextBox.y + nextBox.height / 2);
    await page.waitForFunction(() => {
      const pointer = window.pointer ? JSON.parse(window.pointer) : null;
      return pointer?.kind === 'slide-page' && pointer.page === 2 && pointer.text === '第二页';
    }, {timeout: 5000});
    await record('MP10', pointerState(await observe()));
    await page.locator('#textInput').focus();
    await page.keyboard.press('Enter');
    await page.waitForFunction(() => window.submissions.length === 1);
    const seen = await observe();
    const pointer = seen.submissions[0].pointer;
    assert.equal(pointer.kind, 'slide-page');
    assert.equal(pointer.page, 2);
    assert.equal(pointer.text, '第二页');
    assert.equal(pointer.cardId, 'card-slides');
    assert.equal(pointer.ref, undefined);
    await record('MP16', 'Sent');
  });

  await scenario('slide-leave-send-has-no-card-context', async () => {
    await openCard('演示', {slides: true, waitText: '上一段'});
    const frame = page.frameLocator('#cardBody iframe');
    await frame.getByText('主助手', {exact: true}).first().waitFor({timeout: 6000});
    await prepareComposer('离开演示页后的问题');
    const box = await frame.locator('.slide-reader small').first().boundingBox();
    await page.mouse.move(box.x + box.width / 2, box.y + box.height / 2);
    await page.waitForFunction(() => {
      const pointer = window.pointer ? JSON.parse(window.pointer) : null;
      return pointer?.kind === 'slide-page';
    }, {timeout: 5000});
    await record('MP09', pointerState(await observe()));
    await page.mouse.move(5, 5);
    await page.waitForFunction(() => window.pointer === '');
    await record('MP11', pointerState(await observe()));
    await page.keyboard.press('Enter');
    await page.waitForFunction(() => window.submissions.length === 1);
    const seen = await observe();
    assert.equal(seen.submissions[0].pointer, null);
    await record('MP17', 'Sent');
  });

  await scenario('switch-card-does-not-reuse-old-pointer', async () => {
    await openCard('演示', {slides: true, waitText: '上一段'});
    const frame = page.frameLocator('#cardBody iframe');
    await frame.getByText('主助手', {exact: true}).first().waitFor({timeout: 6000});
    const box = await frame.locator('.slide-reader small').first().boundingBox();
    await page.mouse.move(box.x + box.width / 2, box.y + box.height / 2);
    await page.waitForFunction(() => {
      const pointer = window.pointer ? JSON.parse(window.pointer) : null;
      return pointer?.kind === 'slide-page';
    }, {timeout: 5000});
    await record('MP09', pointerState(await observe()));
    await page.evaluate(async () => {
      const cards = await import('/js/features/cards/cards.js');
      cards.openDocument({kind: 'card', name: 'card-big-table'});
    });
    await page.waitForFunction(() => document.querySelector('#cardBody iframe')?.contentDocument?.body?.textContent.includes('Section 0'));
    await page.mouse.move(5, 5);
    await page.waitForFunction(() => window.pointer === '');
    await record('MP11', pointerState(await observe()));
    await prepareComposer('换卡后的问题');
    await hover('p:has-text("Section 0 合成文字。")', {kind: 'paragraph', block: 1, text: 'Section 0 合成文字。'});
    await record('MP09', pointerState(await observe()));
    await page.keyboard.press('Enter');
    await page.waitForFunction(() => window.submissions.length === 1);
    const seen = await observe();
    const pointer = seen.submissions[0].pointer;
    assert.equal(pointer.cardId, 'card-big-table');
    assert.equal(pointer.kind, 'paragraph');
    assert.equal(pointer.block, 1);
    assert.notEqual(pointer.kind, 'slide-page');
    await record('MP16', 'Sent');
  });

  await scenario('slide-extraction-failure-clears-old-pointer', async () => {
    await openCard('演示', {slides: true, waitText: '上一段'});
    const frame = page.frameLocator('#cardBody iframe');
    await frame.getByText('主助手', {exact: true}).first().waitFor({timeout: 6000});
    await hover('p', {kind: 'paragraph', block: 1, text: '上一段'});
    await record('MP09', pointerState(await observe()));
    const cleared = await page.evaluate(() => {
      const doc = document.querySelector('#cardBody iframe').contentDocument;
      const slot = doc.createElement('div');
      slot.className = 'slide-reader';
      slot.textContent = '坏演示';
      doc.body.append(slot);
      Object.defineProperty(slot, 'dataset', {get() { throw Error('pointer read failed'); }, configurable: true});
      slot.dispatchEvent(new doc.defaultView.PointerEvent('pointermove', {bubbles: true, pointerType: 'mouse'}));
      return window.pointer;
    });
    assert.equal(cleared, '');
    await record('MP11', pointerState(await observe()));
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
      if (notify) window.Native.onCardsChanged(JSON.stringify({[before.cardId]: receipt.revision}));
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
