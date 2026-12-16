// Real browser editing plus the real workspace card tool through an isolated HTTP bridge.
import assert from 'node:assert/strict';
import {writeFile} from 'node:fs/promises';
import {openPreview} from '../../support/browser/playwright-fixture.mjs';
import {previewSettings} from '../../support/browser/settings-fixture.mjs';

const [hostUrl, cardId, cellCardId, mergeCardId, output] = process.argv.slice(2);
const report = {status: 'running', stages: []};
let preview;
const activity = JSON.stringify({total: 0, kinds: [], workflows: [], runs: [],
  backlog: {counts: {}, open: {}, attempts: 0, unclassifiedLegacyParents: []}});

async function hostCall(method, args = []) {
  const response = await fetch(hostUrl + '/call', {method: 'POST', body: JSON.stringify({method, args})});
  const text = await response.text();
  if (!response.ok) throw Error(method + ': ' + text);
  return text;
}
async function toolCall(args) {
  const response = await fetch(hostUrl + '/tool', {method: 'POST', body: JSON.stringify(args)});
  const text = await response.text();
  if (!response.ok) throw Error('tool: ' + text);
  return JSON.parse(text);
}
async function snapshot(id) {
  const raw = await hostCall('cardEditorSnapshot', [id]);
  return raw ? JSON.parse(raw) : null;
}
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
async function waitFor(check, label, timeout = 8000) {
  const end = Date.now() + timeout;
  while (Date.now() < end) {
    const value = await check();
    if (value) return value;
    await sleep(30);
  }
  throw Error('timed out: ' + label);
}
async function readBlocks(id) {
  const result = await toolCall({card: id, do: {blocks: true}});
  assert.equal(result.status, 'SUCCEEDED', result.text);
  return JSON.parse(result.text);
}
async function toolWrite(page, id, args) {
  const result = await toolCall({card: id, do: args});
  assert.equal(result.status, 'SUCCEEDED', JSON.stringify(result));
  const notice = result.notifications?.at(-1);
  assert.ok(notice && notice[id], 'tool did not announce a card version: ' + JSON.stringify(result.notifications));
  await page.evaluate(payload => window.Native.onCardsChanged(JSON.stringify(payload)), notice);
  return result;
}
async function editorObserved(page, id) {
  return page.evaluate(cardId => {
    const frame = document.querySelector('#cardLivePreview iframe');
    const doc = frame?.contentDocument;
    const snapshot = window.__hostSnapshot(cardId);
    const selection = doc?.getSelection();
    let caret = 0;
    if (selection?.rangeCount) {
      const range = doc.createRange();
      const field = [...doc.querySelectorAll('[data-reduction-field]')].find(el => el.textContent.includes('原有段落'));
      if (field && field.contains(selection.anchorNode)) {
        range.selectNodeContents(field);
        range.setEnd(selection.anchorNode, selection.anchorOffset);
        caret = range.toString().length;
      }
    }
    return {
      frameSame: frame === window.__editorFrame,
      source: document.getElementById('cardText').value,
      library: snapshot?.content ?? '',
      dom: doc?.body?.innerText || '',
      caret,
      inField: Boolean(selection?.rangeCount && [...doc.querySelectorAll('[data-reduction-field]')]
        .some(el => el.textContent.includes('原有段落') && el.contains(selection.anchorNode))),
      marks: [...(doc?.querySelectorAll('.card-change-mark') || [])].map(node => node.title),
      markNodes: doc?.querySelectorAll('.card-change-mark').length || 0,
      conflicts: [...(doc?.querySelectorAll('.card-block-conflict') || [])].map(node => ({
        buttons: [...node.querySelectorAll('button')].map(button => button.textContent),
        text: node.textContent,
      })),
      statusButtons: [...document.querySelectorAll('#cardSaveState button')].map(button => button.textContent),
      status: document.getElementById('cardSaveState').textContent,
    };
  }, id);
}
async function placeCaretAtEnd(page, needle) {
  await page.evaluate(needle => {
    const frame = document.querySelector('#cardLivePreview iframe');
    window.__editorFrame = frame;
    const doc = frame.contentDocument;
    const walker = doc.createTreeWalker(doc.body, NodeFilter.SHOW_TEXT);
    let node;
    while (walker.nextNode()) if (walker.currentNode.data.includes(needle)) { node = walker.currentNode; break; }
    if (!node) throw Error('text not found: ' + needle);
    frame.contentWindow.focus();
    doc.body.focus();
    const range = doc.createRange();
    range.selectNodeContents(node);
    range.collapse(false);
    const selection = doc.getSelection();
    selection.removeAllRanges();
    selection.addRange(range);
  }, needle);
}
async function clickMark(page, textNeedle, buttonLabel) {
  await page.evaluate(({textNeedle, buttonLabel}) => {
    const doc = document.querySelector('#cardLivePreview iframe').contentDocument;
    const target = [...doc.querySelectorAll('p,td,th,figcaption')].find(node => node.textContent.includes(textNeedle));
    if (!target) throw Error('mark target not found: ' + textNeedle);
    const rect = target.getBoundingClientRect();
    const mark = [...doc.querySelectorAll('.card-change-mark')].find(node => {
      const box = node.getBoundingClientRect();
      return box.top <= rect.bottom && box.bottom >= rect.top;
    });
    if (!mark) throw Error('mark not found near: ' + textNeedle);
    mark.click();
    const button = [...doc.querySelectorAll('.card-change-menu button')].find(item => item.textContent === buttonLabel);
    if (!button) throw Error('mark menu button missing: ' + buttonLabel);
    button.click();
  }, {textNeedle, buttonLabel});
}

try {
  const page = await previewPage();
  await openCardEditor(page, mergeCardId);
  const cdp = await page.context().newCDPSession(page);

  // A. Real CardTool changes another paragraph, appends a paragraph and edits a table cell while
  // the user is composing in paragraph 3 and autosaving.
  await placeCaretAtEnd(page, '原有段落');
  await cdp.send('Input.insertText', {text: '用'});
  await waitFor(async () => (await snapshot(mergeCardId)).content.includes('原有段落。用户要继续写。用'), 'user autosave');
  await cdp.send('Input.imeSetComposition', {text: 'pin', selectionStart: 3, selectionEnd: 3});
  await sleep(120);
  const composingBefore = await editorObserved(page, mergeCardId);
  const directory = await readBlocks(mergeCardId);
  const otherParagraph = directory.blocks.find(block => block.tag === 'p' &&
    (block.target ?? block.preview ?? '').includes('另一段用来合入'));
  assert.ok(otherParagraph, 'other paragraph block missing: ' + JSON.stringify(directory.blocks));
  await toolWrite(page, mergeCardId, {ref: otherParagraph.ref, text: '第五段任务改写内容。'});
  const afterOther = await readBlocks(mergeCardId);
  await toolWrite(page, mergeCardId, {text: '末尾新段。', revision: afterOther.revision});
  const afterAppend = await readBlocks(mergeCardId);
  const table = afterAppend.blocks.find(block => block.tag === 'table');
  assert.ok(table && table.tableRef && table.rows?.[0]?.[1], 'table block missing: ' + orderLabel(afterAppend));
  const cell = table.rows[0][1];
  await toolWrite(page, mergeCardId, {action: 'table.cell.replace', tableRef: table.tableRef,
    cellRef: cell.cellRef, old: cell.text, text: '任务新值', revision: afterAppend.revision});
  await sleep(220);
  const duringCompose = await editorObserved(page, mergeCardId);
  assert.equal(duringCompose.frameSame, true, 'external changes rebuilt the editing frame during composition');
  assert.equal(duringCompose.source, composingBefore.source, 'external changes rewrote the editor during composition');
  assert(duringCompose.dom.includes('pin'), 'composition preedit vanished');
  assert.equal(duringCompose.dom.includes('第五段任务改写内容'), false, 'merge ran during composition');
  assert.equal(duringCompose.markNodes, 0, 'mark appeared during composition');
  await cdp.send('Input.insertText', {text: '拼'});
  await cdp.send('Input.insertText', {text: '字'});
  await waitFor(async () => {
    const snap = await snapshot(mergeCardId);
    return snap.content.includes('原有段落。用户要继续写。用拼字') &&
      snap.content.includes('第五段任务改写内容') && snap.content.includes('末尾新段') &&
      snap.content.includes('任务新值');
  }, 'task and user content in library');
  await waitFor(async () => {
    const observed = await editorObserved(page, mergeCardId);
    return observed.source === observed.library && observed.marks.length === 3;
  }, 'merged and saved with three marks');
  const merged = await editorObserved(page, mergeCardId);
  const expectedParagraph = '原有段落。用户要继续写。用拼字';
  assert.equal(merged.frameSame, true, 'merge replaced the editing frame');
  assert(merged.dom.includes(expectedParagraph), 'user input lost: ' + merged.dom);
  assert(merged.dom.includes('第五段任务改写内容') && merged.dom.includes('末尾新段') && merged.dom.includes('任务新值'));
  assert.equal(merged.conflicts.length, 0, 'unexpected block conflict');
  assert.equal(merged.statusButtons.length, 0, 'whole-card conflict bar appeared for different blocks');
  assert.equal(merged.marks.length, 3, 'expected three marks: ' + JSON.stringify(merged.marks));
  assert(merged.marks.every(title => title.includes('·')), 'mark labels missing time: ' + JSON.stringify(merged.marks));
  assert.equal(merged.caret, expectedParagraph.length, 'caret offset moved after merge: ' + merged.caret);
  assert.equal(merged.inField, true, 'caret left the edited paragraph');
  for (const forbidden of ['card-change-mark', 'card-change-overlay', 'card-block-conflict', '在别处改过']) {
    assert.equal(merged.source.includes(forbidden), false, 'mark leaked into source: ' + forbidden);
    assert.equal(merged.library.includes(forbidden), false, 'mark leaked into library: ' + forbidden);
  }
  report.stages.push({stage: 'real-tool-block-merge', marks: merged.marks, caret: merged.caret});

  // Export from the host snapshot has no marks.
  await page.evaluate(() => {
    const select = document.getElementById('cardExport');
    select.value = 'html';
    select.dispatchEvent(new Event('change', {bubbles: true}));
  });
  await page.waitForFunction(() => typeof window.__exported === 'string');
  const exported = await page.evaluate(() => window.__exported);
  assert.equal(exported.includes('card-change-mark'), false, 'export contains a mark');
  assert.equal(exported.includes('在别处改过'), false, 'export contains mark text');

  // Reading view has no editing marks; a live external change shows a reading mark and it
  // disappears on reopening.
  await page.evaluate(async id => {
    const cards = await import('/js/features/cards/cards.js');
    cards.back();
    cards.openDocument({kind: 'card', name: id});
  }, mergeCardId);
  await page.waitForFunction(() => document.querySelector('#cardBody iframe')?.cardReady === true);
  let reading = await page.evaluate(() => {
    const doc = document.querySelector('#cardBody iframe').contentDocument;
    return {text: doc.body.innerText,
      marks: doc.querySelectorAll('.card-change-mark,.card-block-conflict,.card-change-overlay').length};
  });
  assert(reading.text.includes('第五段任务改写内容'));
  assert.equal(reading.marks, 0, 'fresh reading view has marks');
  const readingDir = await readBlocks(mergeCardId);
  const readingParagraph = readingDir.blocks.find(block => block.tag === 'p' &&
    (block.target ?? block.preview ?? '').includes('第五段任务改写内容'));
  assert.ok(readingParagraph, 'reading paragraph missing');
  await toolWrite(page, mergeCardId, {ref: readingParagraph.ref, text: '阅读时任务改动。'});
  await page.waitForFunction(() => document.querySelector('#cardBody iframe')?.contentDocument?.body?.textContent.includes('阅读时任务改动'));
  await page.waitForFunction(() => document.querySelector('#cardBody iframe')?.contentDocument?.querySelector('.card-change-mark'));
  assert((await page.evaluate(() => document.querySelector('#cardBody iframe').contentDocument
    .querySelector('.card-change-mark')?.title || '')).includes('·'), 'reading mark missing time');
  await page.evaluate(async id => {
    const cards = await import('/js/features/cards/cards.js');
    cards.back();
    cards.openDocument({kind: 'card', name: id});
  }, mergeCardId);
  await page.waitForFunction(() => document.querySelector('#cardBody iframe')?.cardReady === true);
  assert.equal(await page.evaluate(() => document.querySelector('#cardBody iframe').contentDocument
    .querySelectorAll('.card-change-mark,.card-block-conflict,.card-change-overlay').length), 0,
    'reading mark survived reopening');
  report.stages.push({stage: 'markers-not-exported-or-in-reading'});

  // B. Task changes the paragraph the user is editing: only that block shows the three choices;
  // another changed block still merges. Marker revert, use-assistant and use-mine each once.
  await page.evaluate(async id => {
    const cards = await import('/js/features/cards/cards.js');
    cards.editCard();
  }, mergeCardId);
  await page.waitForFunction(() => document.querySelector('#cardLivePreview iframe')?.boundForEditing === true);
  await page.evaluate(() => { window.__editorFrame = document.querySelector('#cardLivePreview iframe'); });
  const beforeRevert = await readBlocks(mergeCardId);
  const revertParagraph = beforeRevert.blocks.find(block => block.tag === 'p' &&
    (block.target ?? block.preview ?? '').includes('阅读时任务改动'));
  await toolWrite(page, mergeCardId, {ref: revertParagraph.ref, text: '另一段再次任务改动。'});
  await waitFor(async () => {
    const observed = await editorObserved(page, mergeCardId);
    return observed.markNodes === 1 && observed.dom.includes('另一段再次任务改动');
  }, 'marker block merged before revert');
  await clickMark(page, '另一段再次任务改动', '撤回这一处');
  await waitFor(async () => {
    const snap = await snapshot(mergeCardId);
    return snap.content.includes('阅读时任务改动') && !snap.content.includes('另一段再次任务改动');
  }, 'marker revert saved through real host');
  report.stages.push({stage: 'real-tool-marker-revert'});

  // Same-block conflict with the assistant's choice.
  await placeCaretAtEnd(page, '原有段落');
  const conflictBaseDir = await readBlocks(mergeCardId);
  const conflictParagraph = conflictBaseDir.blocks.find(block => block.tag === 'p' &&
    (block.target ?? block.preview ?? '').includes('原有段落'));
  const otherBlock = conflictBaseDir.blocks.find(block => block.tag === 'p' &&
    (block.target ?? block.preview ?? '').includes('阅读时任务改动'));
  await cdp.send('Input.imeSetComposition', {text: 'yi', selectionStart: 2, selectionEnd: 2});
  await sleep(80);
  await toolWrite(page, mergeCardId, {ref: otherBlock.ref, text: '同块冲突时另一块合入。'});
  const nextDir = await readBlocks(mergeCardId);
  const nextParagraph = nextDir.blocks.find(block => block.tag === 'p' &&
    (block.target ?? block.preview ?? '').includes('原有段落'));
  await toolWrite(page, mergeCardId, {ref: nextParagraph.ref, text: '任务改写同一段。'});
  await sleep(150);
  await cdp.send('Input.insertText', {text: '一'});
  await waitFor(async () => {
    const observed = await editorObserved(page, mergeCardId);
    return observed.conflicts.length === 1 && observed.marks.length >= 1;
  }, 'same-block conflict with other block merged');
  const conflicted = await editorObserved(page, mergeCardId);
  assert.equal(conflicted.frameSame, true, 'block conflict rebuilt the frame');
  assert(conflicted.dom.includes('一'), 'my conflicted text missing from screen');
  assert(conflicted.dom.includes('同块冲突时另一块合入'), 'other block did not merge');
  assert.equal(conflicted.conflicts[0].buttons.includes('看分歧'), true);
  assert.equal(conflicted.conflicts[0].buttons.includes('用我的'), true);
  assert.equal(conflicted.conflicts[0].buttons.includes('用助手的'), true);
  assert.equal(conflicted.statusButtons.length, 0, 'whole-card conflict bar appeared for one block');
  assert.equal((await snapshot(mergeCardId)).content.includes('任务改写同一段'), true);
  assert.equal((await snapshot(mergeCardId)).content.includes('原有段落'), false,
    'conflicted block did not overwrite library');
  await page.evaluate(() => document.querySelector('#cardLivePreview iframe').contentDocument
    .querySelector('.card-block-conflict button').click());
  await page.waitForFunction(() => Boolean(document.querySelector('dialog.card-conflict-compare[open]')));
  const compare = await page.evaluate(() => document.querySelector('dialog.card-conflict-compare[open]').textContent);
  assert(compare.includes('任务改写同一段') && compare.includes('一'), 'conflict compare missed a side');
  await page.evaluate(() => document.querySelector('dialog.card-conflict-compare[open] button').click());
  await page.waitForFunction(() => !document.querySelector('dialog.card-conflict-compare[open]'));
  await page.evaluate(() => {
    const doc = document.querySelector('#cardLivePreview iframe').contentDocument;
    [...doc.querySelectorAll('.card-block-conflict button')].find(button => button.textContent === '用助手的').click();
  });
  await waitFor(async () => {
    const observed = await editorObserved(page, mergeCardId);
    return observed.conflicts.length === 0 && observed.source.includes('任务改写同一段');
  }, 'use assistant block saved');
  report.stages.push({stage: 'real-tool-same-block-use-assistant'});

  // Second same-block conflict with my choice.
  await placeCaretAtEnd(page, '任务改写同一段');
  const secondDir = await readBlocks(mergeCardId);
  const secondParagraph = secondDir.blocks.find(block => block.tag === 'p' &&
    (block.target ?? block.preview ?? '').includes('任务改写同一段'));
  await cdp.send('Input.imeSetComposition', {text: 'er', selectionStart: 2, selectionEnd: 2});
  await sleep(80);
  await toolWrite(page, mergeCardId, {ref: secondParagraph.ref, text: '任务第二次改写。'});
  await sleep(120);
  await cdp.send('Input.insertText', {text: '二'});
  await waitFor(async () => (await editorObserved(page, mergeCardId)).conflicts.length === 1,
    'second same-block conflict');
  const secondConflict = await editorObserved(page, mergeCardId);
  assert(secondConflict.dom.includes('二'), 'my second conflict text missing');
  await page.evaluate(() => {
    const doc = document.querySelector('#cardLivePreview iframe').contentDocument;
    [...doc.querySelectorAll('.card-block-conflict button')].find(button => button.textContent === '用我的').click();
  });
  await waitFor(async () => {
    const observed = await editorObserved(page, mergeCardId);
    const snap = await snapshot(mergeCardId);
    return observed.conflicts.length === 0 && snap.content.includes('二') &&
      !snap.content.includes('任务第二次改写') && observed.source === snap.content;
  }, 'use mine saved through real host');
  report.stages.push({stage: 'real-tool-same-block-use-mine'});
  assert.deepEqual(page.previewErrors, []);
  await cdp.detach();
  await page.close();

  // C. Stale table-cell edit without the read version: the task read before the user's save.
  const cellPage = await previewPage();
  await openCardEditor(cellPage, cellCardId);
  const cellCdp = await cellPage.context().newCDPSession(cellPage);
  const staleCellRead = await toolCall({card: cellCardId, do: {blocks: true}});
  assert.equal(staleCellRead.status, 'SUCCEEDED', staleCellRead.text);
  await cellPage.evaluate(() => {
    const frame = document.querySelector('#cardLivePreview iframe');
    const doc = frame.contentDocument;
    const field = [...doc.querySelectorAll('[data-reduction-field]')].find(el => el.textContent === '原值');
    frame.contentWindow.focus();
    doc.body.focus();
    const range = doc.createRange();
    range.selectNodeContents(field);
    const selection = doc.getSelection();
    selection.removeAllRanges();
    selection.addRange(range);
  });
  await cellCdp.send('Input.insertText', {text: '用户新值'});
  await waitFor(async () => (await snapshot(cellCardId)).content.includes('<td>用户新值</td>'), 'cell autosave');
  const cellUserText = (await snapshot(cellCardId)).content;
  const staleCell = await toolCall({card: cellCardId, do: {row: '甲', table: '事项表', column: '内容', text: '任务旧值'}});
  const afterCell = await snapshot(cellCardId);
  report.stages.push({stage: 'stale-row-edit', result: staleCell, libraryHasUser: afterCell.content.includes('用户新值')});
  assert.notEqual(staleCell.status, 'SUCCEEDED', 'stale row edit without a version was accepted: ' + JSON.stringify(staleCell));
  assert.equal(afterCell.content, cellUserText, 'stale table-cell write lost the user value');
  assert.deepEqual(cellPage.previewErrors, []);
  await cellPage.close();
  report.status = 'passed';
} catch (error) {
  report.status = 'failed';
  report.error = error.stack;
} finally {
  if (preview) await preview.close();
  if (output) await writeFile(output, JSON.stringify(report, null, 2) + '\n');
  console.log(JSON.stringify(report, null, 2));
  if (report.status !== 'passed') process.exitCode = 1;
}

function orderLabel(directory) {
  return JSON.stringify((directory.blocks || []).map(block => block.tag + ':' + (block.target ?? block.preview ?? '')));
}

async function previewPage() {
  if (!preview) preview = await openPreview();
  const page = await preview.newPage();
  await page.setViewportSize({width: 1120, height: 900});
  await page.route('**/card-media/**', route => route.fulfill({status: 200, contentType: 'image/png', body: Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=', 'base64')}));
  await page.route('**/__host/**', async route => {
    const request = route.request();
    const suffix = new URL(request.url()).pathname.replace(/^\/__host/, '');
    const response = await fetch(hostUrl + suffix, {
      method: request.method(), headers: {'Content-Type': 'text/plain'}, body: request.postData() || undefined
    });
    await route.fulfill({status: response.status, contentType: 'text/plain', body: await response.text()});
  });
  await page.addInitScript(({settings, activity}) => {
    const rpc = (method, args = []) => {
      const xhr = new XMLHttpRequest();
      xhr.open('POST', '/__host/call', false);
      xhr.setRequestHeader('Content-Type', 'text/plain');
      xhr.send(JSON.stringify({method, args}));
      if (xhr.status !== 200) throw Error('host ' + method + ': ' + xhr.responseText);
      return xhr.responseText;
    };
    window.__hostSnapshot = id => {
      const raw = rpc('cardEditorSnapshot', [id]);
      return raw ? JSON.parse(raw) : null;
    };
    window.Android = {
      loadSettings: () => JSON.stringify(settings),
      loadHistory: () => '[]',
      loadAppearance: () => '{}',
      canShareCard: () => true,
      copyText: () => {},
      voiceState: () => '{"state":"IDLE"}',
      requestMicPermission: () => {},
      hasMicPermission: () => false,
      submitText: () => true,
      submitPictures: () => true,
      agentActivity: () => activity,
      pcConnected: () => true,
      pcState: () => 'connected',
      updateState: () => 'idle',
      updateVersion: () => '',
      getAppInfo: () => '',
      cardExportFormats: () => JSON.stringify([{format: 'html', label: '网页'}]),
      cardSourceShortcuts: () => '[]',
      memoView: () => JSON.stringify({today: [], future: [], undated: [], reminders: null}),
      floatingCard: () => '',
      exportCard: (id, format) => {
        window.__exported = window.__hostSnapshot(id)?.content ?? '';
        return '已导出到 /tmp/card.' + format;
      },
      listCards: () => rpc('listCards'),
      readCard: id => rpc('readCard', [id]),
      importCard: source => source,
      cardPurpose: id => rpc('cardPurpose', [id]),
      resolveCardLink: reference => rpc('resolveCardLink', [reference]),
      cardWriteScope: () => rpc('cardWriteScope'),
      cardEditorSnapshot: id => rpc('cardEditorSnapshot', [id]),
      submitCardWrite: raw => rpc('submitCardWrite', [raw]),
      undoCard: raw => rpc('undoCard', [raw]),
      cardComponents: raw => rpc('cardComponents', [raw]),
      setPointerContext: () => {},
    };
  }, {settings: previewSettings(), activity});
  return page;
}

async function openCardEditor(page, cardId) {
  await page.goto(preview.origin + '/?capture=1', {waitUntil: 'load'});
  await page.waitForSelector('#splash', {state: 'hidden', timeout: 15000});
  await page.evaluate(() => document.getElementById('tabCards').click());
  await page.waitForFunction(() => document.querySelectorAll('#cardList .card-row, #cardList .directory-row').length > 0);
  await page.evaluate(async cardId => {
    const cards = await import('/js/features/cards/cards.js');
    cards.openDocument({kind: 'card', name: cardId});
    cards.editCard();
  }, cardId);
  await page.waitForFunction(() => !document.getElementById('cardEditor').classList.contains('hidden'));
  await page.waitForFunction(() => {
    const frame = document.querySelector('#cardLivePreview iframe');
    return frame?.boundForEditing === true && frame.contentDocument?.body?.textContent?.includes('原有段落');
  });
}
