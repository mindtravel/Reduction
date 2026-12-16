// Real browser editing plus the real workspace card tool through an isolated HTTP bridge.
// Reproduces user text changing while a task rewrites the same paragraph or table cell.
import assert from 'node:assert/strict';
import {writeFile} from 'node:fs/promises';
import {openPreview} from '../../support/browser/playwright-fixture.mjs';
import {previewSettings} from '../../support/browser/settings-fixture.mjs';

const [hostUrl, cardId, cellCardId, output] = process.argv.slice(2);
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
async function waitFor(check, label, timeout = 6000) {
  const end = Date.now() + timeout;
  while (Date.now() < end) {
    const value = await check();
    if (value) return value;
    await sleep(30);
  }
  throw Error('timed out: ' + label);
}

try {
  const page = await previewPage();
  await openCardEditor(page, cardId);

  // 1. The user types a new sentence in the rendered editor and its autosave completes.
  const before = await snapshot(cardId);
  const initialSelection = await page.evaluate(() => {
    const frame = document.querySelector('#cardLivePreview iframe');
    window.__editorFrame = frame;
    const doc = frame.contentDocument;
    const field = [...doc.querySelectorAll('[data-reduction-field]')].find(el => el.textContent.includes('原有段落'));
    frame.contentWindow.focus();
    doc.body.focus();
    const range = doc.createRange();
    range.selectNodeContents(field);
    range.collapse(false);
    const selection = doc.getSelection();
    selection.removeAllRanges();
    selection.addRange(range);
    return {text: field.textContent, offset: selection.anchorOffset};
  });
  report.stages.push({stage: 'paragraph-field', initialSelection});
  const cdp = await page.context().newCDPSession(page);
  await cdp.send('Input.insertText', {text: '先说说什么是'});
  const userParagraph = '原有段落。用户要继续写。先说说什么是';
  report.stages.push({stage: 'after-first-typing', state: await page.evaluate(() => ({
    frameText: document.querySelector('#cardLivePreview iframe')?.contentDocument?.body?.textContent,
    source: document.getElementById('cardText').value,
    active: document.activeElement?.tagName
  }))});
  await waitFor(async () => (await snapshot(cardId)).content.includes(userParagraph), 'user autosave');
  const userText = (await snapshot(cardId)).content;
  report.stages.push({stage: 'user-autosave', libraryHasSentence: userText.includes(userParagraph)});

  // Put the caret inside the sentence before the external change; the user pauses there.
  const caret = await page.evaluate(sentence => {
    const frame = window.__editorFrame;
    const doc = frame.contentDocument;
    const field = [...doc.querySelectorAll('[data-reduction-field]')].find(el => el.textContent.includes(sentence));
    const walker = doc.createTreeWalker(field, NodeFilter.SHOW_TEXT);
    let last = null;
    while (walker.nextNode()) last = walker.currentNode;
    const offset = last.data.indexOf('先说说') + 3;
    frame.contentWindow.focus();
    doc.body.focus();
    const range = doc.createRange();
    range.setStart(last, offset);
    range.collapse(true);
    const selection = doc.getSelection();
    selection.removeAllRanges();
    selection.addRange(range);
    return offset;
  }, userParagraph);
  const expectedAfterTyping = userText.replace('先说说什么是', '先说说四个字什么是');
  report.stages.push({stage: 'caret-placed', caret});
  // 2. A task uses the real card tool on the same paragraph read from the current version.
  const blocks = await toolCall({card: cardId, do: {blocks: true}});
  assert.equal(blocks.status, 'SUCCEEDED', blocks.text);
  const directory = JSON.parse(blocks.text);
  const paragraph = directory.blocks.find(block => block.tag === 'p' && (block.preview ?? block.target ?? '').includes('先说说'));
  assert.ok(paragraph, 'paragraph block missing: ' + blocks.text);
  const taskText = '任务写的整段旧文改写。';
  const taskWrite = await toolCall({card: cardId, do: {ref: paragraph.ref, text: taskText}});
  assert.equal(taskWrite.status, 'SUCCEEDED', taskWrite.text);
  const afterTask = await snapshot(cardId);
  assert(afterTask.content.includes(taskText), 'task write did not reach the library');
  const taskNotice = taskWrite.notifications.at(-1);
  assert.ok(taskNotice && taskNotice[cardId], 'task did not announce a new card version: ' + JSON.stringify(taskWrite.notifications));
  report.stages.push({stage: 'task-write', libraryHasUser: afterTask.content.includes('先说说'), notification: taskNotice});

  // 3. The host announces the new version while the user is still in the same paragraph.
  await page.evaluate(payload => window.Native.onCardsChanged(payload), JSON.stringify(taskNotice));
  await page.waitForTimeout(350);
  const afterNotice = await page.evaluate(cardId => {
    const frame = document.querySelector('#cardLivePreview iframe');
    const doc = frame?.contentDocument;
    const selection = doc?.getSelection();
    const paragraph = doc ? [...doc.querySelectorAll('p')].find(el => el.textContent.includes('原有段落')) : null;
    const active = document.activeElement;
    const insideEditor = active === frame || active === document.getElementById('cardEditor') ||
      Boolean(doc?.activeElement && (doc.activeElement === doc.body || doc.activeElement.isContentEditable));
    return {
      screen: document.getElementById('cardText').value,
      preview: paragraph?.textContent ?? '',
      sameFrame: frame === window.__editorFrame,
      focused: insideEditor,
      selectionText: selection?.toString() ?? '',
      selectionOffset: selection?.anchorOffset ?? -1,
      labels: [...document.querySelectorAll('#cardSaveState button')].map(button => button.textContent),
      status: document.getElementById('cardSaveState').textContent
    };
  }, cardId);
  const draftKey = await page.evaluate(cardId => localStorage.getItem('reduction.card.draft.id:' + cardId), cardId);
  const draft = draftKey ? JSON.parse(draftKey) : null;
  report.stages.push({stage: 'external-notice', observed: {...afterNotice, draft}, expectedScreen: userText, caret});
  assert.equal(afterNotice.screen, userText,
    'silent swap lost the user sentence at external notice: ' + JSON.stringify(report.stages.at(-1)));
  assert.ok(afterNotice.preview.includes(userParagraph) && !afterNotice.preview.includes(taskText),
    'rendered preview lost the user sentence: ' + JSON.stringify(report.stages.at(-1)));
  assert.equal(afterNotice.sameFrame, true, 'external notice rebuilt the editor frame under the caret');
  assert.ok(['看分歧', '用我的', '用卡库里的'].every(label => afterNotice.labels.includes(label)),
    'conflict choices were not shown: ' + JSON.stringify(afterNotice));
  assert.equal(afterNotice.focused, true, 'external notice moved focus away from the editor');
  assert.equal(afterNotice.selectionOffset, caret, 'external notice moved the caret');
  assert.equal(draft?.text, userText, 'conflict did not keep the user draft locally');

  // Typing continues at the same caret; the conflict bar remains and nothing is silently saved.
  await cdp.send('Input.insertText', {text: '四个字'});
  await page.waitForTimeout(900);
  const afterTyping = await page.evaluate(cardId => ({
    screen: document.getElementById('cardText').value,
    preview: [...document.querySelector('#cardLivePreview iframe').contentDocument.querySelectorAll('[data-reduction-field]')]
      .find(el => el.textContent.includes('原有段落'))?.textContent ?? '',
    library: JSON.parse(window.Android.cardEditorSnapshot(cardId)).content,
    labels: [...document.querySelectorAll('#cardSaveState button')].map(button => button.textContent)
  }), cardId);
  report.stages.push({stage: 'typing-during-conflict', observed: afterTyping, expected: expectedAfterTyping});
  assert.equal(afterTyping.screen, expectedAfterTyping, 'typing during conflict did not continue at the caret');
  assert.ok(afterTyping.preview.includes('原有段落。用户要继续写。先说说四个字什么是'));
  assert.equal(afterTyping.library, afterTask.content, 'typing during conflict wrote over the library');
  assert.ok(['看分歧', '用我的', '用卡库里的'].every(label => afterTyping.labels.includes(label)));

  // "用我的" saves the user's text with the latest library revision and keeps it on both sides.
  await page.evaluate(() => {
    [...document.querySelectorAll('#cardSaveState button')].find(button => button.textContent === '用我的').click();
  });
  await waitFor(async () => (await snapshot(cardId)).content === expectedAfterTyping, 'use my draft saved');
  const afterMine = await page.evaluate(() => document.getElementById('cardText').value);
  assert.equal(afterMine, expectedAfterTyping);
  report.stages.push({stage: 'use-my-draft', library: expectedAfterTyping});
  assert.deepEqual(page.previewErrors, []);
  await page.close();

  // 4. Stale table-cell edit without the read version: the task read before the user's save.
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
      cardExportFormats: () => '[]',
      cardSourceShortcuts: () => '[]',
      memoView: () => JSON.stringify({today: [], future: [], undated: [], reminders: null}),
      floatingCard: () => '',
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
