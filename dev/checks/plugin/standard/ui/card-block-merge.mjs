// Real browser: editing block-by-block merge, marks, per-block conflicts, reading marks
// and the state machine in docs/plugin/standard/cards/card-page-mode.md.
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {openPreview} from '../../../support/browser/playwright-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';
import {installPreviewCardWrites} from '../../../support/browser/card-write-fixture.mjs';
import {installTaskPreviewFixture} from '../tasks/task-preview-fixture.mjs';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const output = process.argv[2] ? path.resolve(process.argv[2]) : null;
const report = {schema: 1, status: 'running', scenarios: [], edges: [], negativeControl: null};
const activity = JSON.stringify({total: 0, kinds: [], workflows: [], runs: [],
  backlog: {counts: {}, open: {}, attempts: 0, unclassifiedLegacyParents: []}});
const initial = '<!doctype html><html><body>' +
  '<p><br></p>' +
  '<h1>现场卡片</h1>' +
  '<aside data-card-routine>例行说明</aside>' +
  '<p><span style="white-space-collapse: preserve;">第三段原有文字，用来继续写。</span></p>' +
  '<p>第四段保持不动。</p>' +
  '<p>第五段原来是任务旧内容。</p>' +
  '<table data-chart="table"><caption>事项表</caption><thead><tr><th>事项</th><th>内容</th></tr></thead>' +
  '<tbody><tr><td>甲</td><td>原值</td></tr></tbody></table>' +
  '<figure><img src="data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw==" alt="图"><figcaption>图注</figcaption></figure>' +
  '</body></html>';

const preview = await openPreview();
const pageDelay = ms => new Promise(resolve => setTimeout(resolve, ms));

async function openCard(cardText = initial, {hook = null} = {}) {
  const page = await preview.newPage();
  await page.setViewportSize({width: 1120, height: 900});
  await page.addInitScript(({settings, activity, cardText}) => {
    window.__cards = {'主卡': {id: 'card-main', purpose: '', text: cardText}};
    window.Android = {
      loadSettings: () => JSON.stringify(settings), loadHistory: () => '[]', canShareCard: () => true,
      copyText: () => {}, voiceState: () => '{"state":"IDLE"}', requestMicPermission: () => {},
      submitText: () => true, submitPictures: () => true, agentActivity: () => activity,
      pcConnected: () => true, pcState: () => 'connected', updateState: () => 'idle', getAppInfo: () => '',
      cardExportFormats: () => JSON.stringify([{format: 'html', label: '网页'}]),
      cardSourceShortcuts: () => '[]',
      memoView: () => JSON.stringify({today: [], future: [], undated: [], reminders: null}),
      floatingCard: () => '',
    };
  }, {settings: previewSettings(), activity, cardText});
  await page.addInitScript(installPreviewCardWrites);
  await page.addInitScript(installTaskPreviewFixture);
  await page.addInitScript(() => {
    window.__writes = [];
    window.__diagnostics = [];
    window.__trace = [];
    window.__note = (event, state) => { window.__trace.push({event, state}); };
    window.Android.cardEditDiagnostic = raw => { window.__diagnostics.push(JSON.parse(raw)); return true; };
    window.Android.exportCard = (id, format) => {
      window.__exportCalls = (window.__exportCalls || 0) + 1;
      window.__exported = window.__cards['主卡'].text;
      const frame = document.querySelector('#cardBody iframe');
      window.__exportSample = {
        ready: frame?.cardReady === true,
        screen: frame?.contentDocument?.body?.textContent || '',
      };
      return '已导出到 /tmp/card.' + format;
    };
    const rawSubmit = window.__rawSubmit = window.Android.submitCardWrite;
    window.Android.submitCardWrite = raw => {
      const request = JSON.parse(raw);
      const reply = rawSubmit(raw);
      const receipt = JSON.parse(reply);
      window.__writes.push({action: request.action, content: request.content, revision: request.revision,
        status: receipt.status, replyRevision: receipt.revision});
      if (receipt.status === 'saved' || receipt.status === 'created') {
        const id = receipt.cardId, revision = receipt.revision;
        setTimeout(() => window.Native.onCardsChanged(JSON.stringify({[id]: revision})), 0);
      }
      return reply;
    };
    window.__assistantWrite = transform => {
      const snapshot = JSON.parse(window.Android.cardEditorSnapshot('card-main'));
      const content = transform(snapshot.content);
      if (content === snapshot.content) throw Error('assistant write changed nothing');
      const request = {scope: snapshot.scope, operationId: crypto.randomUUID(), action: 'save',
        cardId: snapshot.cardId, revision: snapshot.revision, content};
      const receipt = JSON.parse(rawSubmit(JSON.stringify(request)));
      if (receipt.status !== 'saved') throw Error('assistant write rejected: ' + receipt.status + ' ' + JSON.stringify(receipt));
      window.Native.onCardsChanged(JSON.stringify({[snapshot.cardId]: receipt.revision}));
      return receipt;
    };
    window.__sourceWrite = (transform, source) => {
      const snapshot = JSON.parse(window.Android.cardEditorSnapshot('card-main'));
      const content = transform(snapshot.content);
      if (content === snapshot.content) throw Error('source write changed nothing');
      const request = {scope: snapshot.scope, operationId: crypto.randomUUID(), action: 'save',
        cardId: snapshot.cardId, revision: snapshot.revision, content};
      const receipt = JSON.parse(rawSubmit(JSON.stringify(request)));
      if (receipt.status !== 'saved') throw Error('source write rejected: ' + receipt.status + ' ' + JSON.stringify(receipt));
      window.Native.onCardsChanged(JSON.stringify({[snapshot.cardId]: {revision: receipt.revision, source}}));
      return receipt;
    };
    window.__state = () => {
      const frame = document.querySelector('#cardLivePreview iframe');
      const doc = frame?.contentDocument;
      return {
        frameSame: frame === window.__frame,
        source: document.getElementById('cardText').value,
        library: window.__cards['主卡'].text,
        dom: doc?.body?.innerText || '',
        marks: [...(doc?.querySelectorAll('.card-change-mark') || [])].map(node => ({
          id: node.getAttribute('data-card-change-id'),
          title: node.title,
          label: node.getAttribute('aria-label'),
          top: node.style.top, left: node.style.left,
          // Beside the card: the mark ends before the card's own edge whenever there is room.
          beside: doc.body.getBoundingClientRect().left < 16 ||
            node.getBoundingClientRect().right <= doc.body.getBoundingClientRect().left + 0.5,
        })),
        conflicts: [...(doc?.querySelectorAll('.card-block-conflict') || [])].map(node => ({
          id: node.getAttribute('data-block-conflict-id'),
          buttons: [...node.querySelectorAll('button')].map(button => button.textContent),
          text: node.textContent,
        })),
        selection: (() => {
          const selection = doc?.getSelection();
          if (!selection?.rangeCount) return null;
          return {text: selection.toString(), offset: selection.anchorOffset,
            block: selection.anchorNode?.parentElement?.closest('p,td,th,li,h1,h2,h3,h4,h5,h6,aside,figcaption')?.tagName || ''};
        })(),
        statusButtons: [...document.querySelectorAll('#cardSaveState button')].map(button => button.textContent),
        status: document.getElementById('cardSaveState').textContent,
      };
    };
    window.__uiState = () => {
      const frame = document.querySelector('#cardLivePreview iframe');
      const doc = frame?.contentDocument;
      if (doc?.querySelector('.card-block-conflict')) return 'BlockConflict';
      const buttons = [...document.querySelectorAll('#cardSaveState button')].map(button => button.textContent);
      if (buttons.includes('用卡库里的')) return 'WholeConflict';
      if (doc?.querySelector('.card-change-mark')) return 'Merged';
      const status = document.getElementById('cardSaveState').textContent;
      if (status.includes('保存结果待核对') || buttons.includes('重试')) return 'Pending';
      if (window.__savingProbe) return 'Saving';
      return 'Idle';
    };
  });
  if (hook) await page.addInitScript(hook);
  await page.goto(preview.origin + '/?capture=1', {waitUntil: 'load'});
  await page.waitForSelector('#splash', {state: 'hidden', timeout: 15000});
  await page.evaluate(async () => {
    document.getElementById('tabCards').click();
    const cards = await import('/js/features/cards/cards.js');
    cards.openDocument({kind: 'card', name: 'card-main'});
    cards.editCard();
  });
  await page.waitForFunction(() => document.querySelector('#cardLivePreview iframe')?.boundForEditing === true);
  await page.evaluate(() => { window.__frame = document.querySelector('#cardLivePreview iframe'); });
  const cdp = await page.context().newCDPSession(page);
  return {page, cdp};
}

async function focusText(page, needle, {offset = 0, selectLength = 0} = {}) {
  await page.evaluate(({needle, offset, selectLength}) => {
    const frame = document.querySelector('#cardLivePreview iframe');
    const doc = frame.contentDocument;
    const walker = doc.createTreeWalker(doc.body, NodeFilter.SHOW_TEXT);
    let node;
    while (walker.nextNode()) if (walker.currentNode.data.includes(needle)) { node = walker.currentNode; break; }
    if (!node) throw Error('text not found: ' + needle);
    const at = node.data.indexOf(needle) + offset;
    doc.body.focus();
    const range = doc.createRange();
    range.setStart(node, at);
    if (selectLength) range.setEnd(node, at + selectLength); else range.collapse(true);
    const selection = doc.getSelection();
    selection.removeAllRanges();
    selection.addRange(range);
  }, {needle, offset, selectLength});
}
const state = page => page.evaluate(() => window.__state());
const noteState = async (page, event, observed) => {
  const value = await page.evaluate(({event, observed}) => {
    const state = observed ?? window.__uiState();
    window.__note(event, state);
    return state;
  }, {event, observed: observed ?? null});
  return value;
};
const pageTrace = page => page.evaluate(() => window.__trace.slice());
async function waitFor(page, check, label, arg = undefined, timeout = 8000) {
  try { await page.waitForFunction(check, arg, {timeout}); }
  catch (error) { throw Error('timed out: ' + label + ' — ' + JSON.stringify(await state(page))); }
}
function assertText(text, required, label) {
  for (const value of required) assert(text.includes(value), label + ' missing ' + value + ': ' + text.slice(0, 500));
}
const assistantChanges = source => source
  .replace('<p>第五段原来是任务旧内容。</p>', '<p>第五段任务改写内容。</p>')
  .replace('<td>原值</td>', '<td>任务新值</td>')
  .replace('</body>', '<p>末尾新段</p></body>');
const traces = [];

try {
  // 1. IME typing in paragraph 3 across autosave while the library changes other blocks.
  {
    const {page, cdp} = await openCard();
    await focusText(page, '原有文字', {offset: 4});
    await cdp.send('Input.insertText', {text: '用0'});
    await pageDelay(60);
    await cdp.send('Input.imeSetComposition', {text: 'pinyin', selectionStart: 6, selectionEnd: 6});
    await pageDelay(120);
    const duringCompose = await state(page);
    await page.evaluate(source => window.__assistantWrite(eval('(' + source + ')')), assistantChanges.toString());
    await pageDelay(250);
    const whileComposing = await state(page);
    assert.equal(whileComposing.frameSame, true, 'external change rebuilt the frame during composition');
    assert.equal(whileComposing.source, duringCompose.source, 'external change rewrote the editor during composition');
    assert(whileComposing.dom.includes('pinyin'), 'composition preedit vanished');
    assert.equal(whileComposing.dom.includes('第五段任务'), false, 'merge ran during composition');
    assert.equal(await noteState(page, 'BM01', 'Deferred'), 'Deferred');
    await cdp.send('Input.insertText', {text: '拼'});
    await waitFor(page, () => window.__state().library.includes('拼') &&
      window.__state().library.includes('第五段任务改写内容') &&
      window.__state().source === window.__state().library, 'merged and saved after composition');
    await pageDelay(100);
    const afterMerge = await state(page);
    assert.equal(afterMerge.frameSame, true, 'merge replaced the editing frame');
    assertText(afterMerge.dom, ['用0', '拼', '第三段原有文字', '第五段任务改写内容', '末尾新段', '任务新值'], 'screen');
    assertText(afterMerge.library, ['用0', '拼', '第三段原有文字', '第五段任务改写内容', '末尾新段', '任务新值'], 'library');
    assert.equal(afterMerge.source, afterMerge.library, 'source and library differ after merge save');
    assert.equal(afterMerge.selection?.block, 'P', 'caret left the edited paragraph');
    assert.equal(afterMerge.conflicts.length, 0, 'unexpected block conflict');
    assert.equal(afterMerge.statusButtons.length, 0, 'whole-card conflict bar appeared for different blocks');
    assert.equal(afterMerge.marks.length, 3, 'expected marks on paragraph, appended paragraph and table: ' + JSON.stringify(afterMerge.marks));
    const markTitles = afterMerge.marks.map(mark => mark.title).join('|');
    assert(markTitles.includes('在别处改过') || markTitles.includes('助手改过'), 'mark title missing source: ' + markTitles);
    assert(markTitles.includes(':'), 'mark title missing time: ' + markTitles);
    assert.equal(await noteState(page, 'BM02'), 'Merged');

    // Marks never enter the source, library, export or reading view.
    for (const forbidden of ['card-change-mark', 'card-change-overlay', 'card-change-menu', 'card-block-conflict', '在别处改过'])
      assert.equal(afterMerge.source.includes(forbidden), false, 'mark leaked into source: ' + forbidden);
    for (const forbidden of ['card-change-mark', 'card-change-overlay', 'card-block-conflict', '在别处改过'])
      assert.equal(afterMerge.library.includes(forbidden), false, 'mark leaked into library: ' + forbidden);

    // Click a mark: tooltip/menu and diff dialog.
    const markOpened = await page.evaluate(() => {
      const doc = document.querySelector('#cardLivePreview iframe').contentDocument;
      const mark = doc.querySelector('.card-change-mark');
      mark.dispatchEvent(new doc.defaultView.MouseEvent('mouseenter'));
      const tip = doc.querySelector('.card-change-tip')?.textContent || '';
      mark.click();
      const menu = [...doc.querySelectorAll('.card-change-menu button')].map(button => button.textContent);
      return {tip, menu};
    });
    assert(markOpened.tip.includes('·'), 'mark hover did not show time: ' + markOpened.tip);
    assert.deepEqual(markOpened.menu, ['看改了什么', '撤回这一处']);
    await page.evaluate(() => [...document.querySelector('#cardLivePreview iframe').contentDocument
      .querySelectorAll('.card-change-menu button')].find(button => button.textContent === '看改了什么').click());
    await page.waitForFunction(() => Boolean(document.querySelector('dialog.card-conflict-compare[open]')));
    const diffText = await page.evaluate(() => document.querySelector('dialog.card-conflict-compare[open]').textContent);
    assert(diffText.includes('第五段') || diffText.includes('任务新值') || diffText.includes('末尾新段'),
      'block diff dialog missed content: ' + diffText.slice(0, 300));
    await page.evaluate(() => document.querySelector('dialog.card-conflict-compare[open] button').click());
    await page.waitForFunction(() => !document.querySelector('dialog.card-conflict-compare[open]'));

    // Export reads the library/source without marks.
    await page.evaluate(() => {
      const select = document.getElementById('cardExport');
      select.value = 'html';
      select.dispatchEvent(new Event('change', {bubbles: true}));
    });
    await page.waitForFunction(() => typeof window.__exported === 'string');
    const exported = await page.evaluate(() => window.__exported);
    assert.equal(exported.includes('card-change-mark'), false, 'export contains a mark');
    assert.equal(exported.includes('在别处改过'), false, 'export contains mark text');

    // Reading view refreshes from the library and shows no editing marks on open.
    await page.evaluate(async () => {
      const cards = await import('/js/features/cards/cards.js');
      cards.back();
      cards.openDocument({kind: 'card', name: 'card-main'});
    });
    await page.waitForFunction(() => document.querySelector('#cardBody iframe')?.cardReady === true);
    const reading = await page.evaluate(() => {
      const doc = document.querySelector('#cardBody iframe').contentDocument;
      return {text: doc.body.innerText,
        marks: doc.querySelectorAll('.card-change-mark,.card-block-conflict,.card-change-overlay').length};
    });
    assert(reading.text.includes('第五段任务改写内容'));
    assert.equal(reading.marks, 0, 'fresh reading view has marks');
    await page.evaluate(() => window.__assistantWrite(source => source.replace('任务新值', '阅读时改动')));
    await page.waitForFunction(() => document.querySelector('#cardBody iframe')?.contentDocument?.body?.textContent.includes('阅读时改动'));
    await page.waitForFunction(() => document.querySelector('#cardBody iframe')?.contentDocument?.querySelector('.card-change-mark'));
    const readingMark = await page.evaluate(() => {
      const doc = document.querySelector('#cardBody iframe').contentDocument;
      return {title: doc.querySelector('.card-change-mark')?.title || '',
        marks: doc.querySelectorAll('.card-change-mark').length};
    });
    assert(readingMark.marks >= 1 && readingMark.title.includes('·'), 'reading mark missing: ' + JSON.stringify(readingMark));
    await page.evaluate(async () => {
      const cards = await import('/js/features/cards/cards.js');
      cards.back();
      cards.openDocument({kind: 'card', name: 'card-main'});
    });
    await page.waitForFunction(() => document.querySelector('#cardBody iframe')?.cardReady === true);
    assert.equal(await page.evaluate(() => document.querySelector('#cardBody iframe').contentDocument
      .querySelectorAll('.card-change-mark,.card-block-conflict,.card-change-overlay').length), 0,
      'reading mark survived reopening');
    assert.deepEqual(page.previewErrors, []);
    traces.push(await pageTrace(page));
    report.scenarios.push({name:'ime-typing-merge-marks-reading', writes: await page.evaluate(() => window.__writes.length)});
    await cdp.detach();
    await page.close();
  }

  // 2. Same block both changed: only that block gets the three choices; other blocks merge.
  {
    const {page, cdp} = await openCard();
    await focusText(page, '第三段原有文字', {offset: 2});
    await cdp.send('Input.insertText', {text: '我写'});
    await pageDelay(80);
    await page.evaluate(() => window.__assistantWrite(source => source
      .replace('第三段原有文字', '任务改写第三段')
      .replace('<p>第四段保持不动。</p>', '<p>第四段任务改动。</p>')));
    await waitFor(page, () => window.__state().marks.length === 1 && window.__state().conflicts.length === 1,
      'block conflict and merged other block');
    const conflicted = await state(page);
    assert(conflicted.conflicts[0].buttons.includes('看分歧'));
    assert(conflicted.conflicts[0].buttons.includes('用我的'));
    assert(conflicted.conflicts[0].buttons.includes('用助手的'));
    assert(conflicted.dom.includes('我写'), 'conflict did not keep my content on screen');
    assert(conflicted.dom.includes('第四段任务改动'), 'other block did not merge');
    assert.equal(conflicted.statusButtons.length, 0, 'whole-card conflict bar appeared for one block');
    assert.equal(conflicted.frameSame, true, 'block conflict rebuilt the frame');
    assert.equal(conflicted.library.includes('我写'), false, 'conflicted block wrote over library');
    assert.equal(conflicted.library.includes('任务改写第三段'), true, 'library lost task text');
    assert.equal(await noteState(page, 'BM07'), 'BlockConflict');

    await page.evaluate(() => document.querySelector('#cardLivePreview iframe').contentDocument
      .querySelector('.card-block-conflict button').click());
    await page.waitForFunction(() => Boolean(document.querySelector('dialog.card-conflict-compare[open]')));
    const compare = await page.evaluate(() => document.querySelector('dialog.card-conflict-compare[open]').textContent);
    assert(compare.includes('任务改写第三段') && compare.includes('我写'), 'block compare missed a side: ' + compare.slice(0, 300));
    await page.evaluate(() => document.querySelector('dialog.card-conflict-compare[open] button').click());
    await page.waitForFunction(() => !document.querySelector('dialog.card-conflict-compare[open]'));

    await page.evaluate(() => {
      const doc = document.querySelector('#cardLivePreview iframe').contentDocument;
      [...doc.querySelectorAll('.card-block-conflict button')].find(button => button.textContent === '用助手的').click();
    });
    await waitFor(page, () => window.__state().conflicts.length === 0 &&
      window.__state().source.includes('任务改写第三段') && window.__state().library.includes('任务改写第三段'),
      'use assistant block saved');
    const usedTheirs = await state(page);
    assert.equal(usedTheirs.dom.includes('我写'), false, 'assistant block choice kept my conflicted text');
    assert.equal(usedTheirs.conflicts.length, 0);
    assert.equal(await noteState(page, 'BM08'), 'Merged');

    // Another different block merges while marks already exist.
    await page.evaluate(() => window.__assistantWrite(source =>
      source.replace('<p>第五段原来是任务旧内容。</p>', '<p>第五段再次任务改动。</p>')));
    await waitFor(page, () => window.__state().marks.length >= 2 &&
      window.__state().dom.includes('第五段再次任务改动'), 'second different block merge');
    assert.equal(await noteState(page, 'BM05'), 'Merged');
    assert.ok((await page.evaluate(() => document.querySelector('#cardLivePreview iframe').contentDocument.body.getBoundingClientRect().left)) >= 16,
      'the check window leaves no room beside the card');
    assert.deepEqual((await state(page)).marks.map(mark => mark.beside), (await state(page)).marks.map(() => true),
      'a change mark sits on the card instead of beside it');
    const marksBeforeRevert = (await state(page)).marks.length;
    await page.evaluate(count => {
      window.__marksBeforeRevert = count;
      const doc = document.querySelector('#cardLivePreview iframe').contentDocument;
      const target = [...doc.querySelectorAll('p')].find(node => node.textContent.includes('第五段再次任务改动'));
      const rect = target.getBoundingClientRect();
      const mark = [...doc.querySelectorAll('.card-change-mark')].find(node => {
        const box = node.getBoundingClientRect();
        return box.top <= rect.bottom && box.bottom >= rect.top;
      });
      mark.click();
      [...doc.querySelectorAll('.card-change-menu button')].find(button => button.textContent === '撤回这一处').click();
    }, marksBeforeRevert);
    await waitFor(page, () => window.__state().marks.length < window.__marksBeforeRevert &&
      window.__state().library.includes('第五段原来是任务旧内容') && !window.__state().library.includes('再次任务改动') &&
      window.__state().source === window.__state().library, 'revert merged block saved');
    assert.deepEqual(page.previewErrors, []);
    traces.push(await pageTrace(page));
    report.scenarios.push({name:'block-conflict-use-assistant-and-second-merge', marksBeforeRevert});
    await cdp.detach();
    await page.close();
  }

  // 3. 用我的 on a standalone block conflict saves my content.
  {
    const {page, cdp} = await openCard();
    await focusText(page, '第三段原有文字', {offset: 0});
    await cdp.send('Input.insertText', {text: '我的选择'});
    await pageDelay(80);
    await page.evaluate(() => window.__assistantWrite(source => source.replace('第三段原有文字', '助手冲突改写')));
    await waitFor(page, () => window.__state().conflicts.length === 1, 'standalone block conflict');
    assert.equal(await noteState(page, 'BM07'), 'BlockConflict');
    await page.evaluate(() => {
      const doc = document.querySelector('#cardLivePreview iframe').contentDocument;
      [...doc.querySelectorAll('.card-block-conflict button')].find(button => button.textContent === '用我的').click();
    });
    await waitFor(page, () => window.__state().conflicts.length === 0 &&
      window.__state().library.includes('我的选择第三段原有文字') &&
      window.__state().source === window.__state().library, 'use my block saved');
    assert.equal(await noteState(page, 'BM09'), 'Idle');
    assert.deepEqual(page.previewErrors, []);
    traces.push(await pageTrace(page));
    report.scenarios.push({name:'block-conflict-use-mine'});
    await cdp.detach();
    await page.close();
  }

  // 4. Marker revert (and editing a marked block) removes the mark as a normal edit.
  {
    const {page, cdp} = await openCard();
    await focusText(page, '第三段原有文字', {offset: 0});
    await cdp.send('Input.insertText', {text: '写'});
    await pageDelay(80);
    await page.evaluate(() => window.__assistantWrite(source =>
      source.replace('<p>第四段保持不动。</p>', '<p>第四段任务改动。</p>')));
    await waitFor(page, () => window.__state().marks.length === 1 &&
      window.__state().dom.includes('第四段任务改动'), 'single marker merge');
    assert.equal(await noteState(page, 'BM04'), 'Merged');
    await page.evaluate(() => {
      const doc = document.querySelector('#cardLivePreview iframe').contentDocument;
      doc.querySelector('.card-change-mark').click();
      [...doc.querySelectorAll('.card-change-menu button')].find(button => button.textContent === '撤回这一处').click();
    });
    await waitFor(page, () => window.__state().marks.length === 0 &&
      window.__state().library.includes('第四段保持不动') && !window.__state().library.includes('第四段任务改动') &&
      window.__state().source === window.__state().library, 'marker revert saved');
    assert.equal(await noteState(page, 'BM06'), 'Idle');
    // Another merge, then the user edits the marked block directly: its mark disappears.
    await page.evaluate(() => window.__assistantWrite(source =>
      source.replace('<p>第四段保持不动。</p>', '<p>第四段任务再改。</p>')));
    await waitFor(page, () => window.__state().marks.length === 1 &&
      window.__state().dom.includes('第四段任务再改'), 'second single marker');
    await focusText(page, '第四段任务再改', {offset: 0});
    await cdp.send('Input.insertText', {text: '我改'});
    await waitFor(page, () => window.__state().marks.length === 0 &&
      window.__state().library.includes('我改第四段任务再改'), 'editing marked block removed its mark');
    assert.deepEqual(page.previewErrors, []);
    traces.push(await pageTrace(page));
    report.scenarios.push({name:'marker-revert-and-edit-removes-mark'});
    await cdp.detach();
    await page.close();
  }

  // 5. Whole-card rewrite falls back to the whole-card conflict bar.
  {
    const {page, cdp} = await openCard();
    await focusText(page, '第三段原有文字', {offset: 0});
    await cdp.send('Input.insertText', {text: '改'});
    await pageDelay(60);
    await page.evaluate(() => window.__assistantWrite(() =>
      '<!doctype html><html><body><p>整卡重写甲</p><p>整卡重写乙</p></body></html>'));
    await waitFor(page, () => [...document.querySelectorAll('#cardSaveState button')]
      .some(button => button.textContent === '用卡库里的'), 'whole conflict fallback');
    assert.equal(await noteState(page, 'BM10'), 'WholeConflict');
    await page.evaluate(() => [...document.querySelectorAll('#cardSaveState button')]
      .find(button => button.textContent === '用卡库里的').click());
    await waitFor(page, () => window.__state().library.includes('整卡重写甲') &&
      window.__state().source === window.__state().library &&
      !document.querySelector('#cardSaveState button'), 'whole conflict resolved');
    assert.equal(await noteState(page, 'BM17'), 'Idle');
    assert.deepEqual(page.previewErrors, []);
    traces.push(await pageTrace(page));
    report.scenarios.push({name:'whole-rewrite-fallback'});
    await cdp.detach();
    await page.close();
  }

  // 6. Composition plus same-block external change: deferred, then only that block conflicts.
  {
    const {page, cdp} = await openCard();
    await focusText(page, '第三段原有文字', {offset: 0});
    await cdp.send('Input.imeSetComposition', {text: 'pin', selectionStart: 3, selectionEnd: 3});
    await pageDelay(80);
    const composing = await state(page);
    await page.evaluate(() => window.__assistantWrite(source => source.replace('第三段原有文字', '助手改同一段')));
    await pageDelay(200);
    const deferred = await state(page);
    assert.equal(deferred.source, composing.source, 'external same-block change rewrote the editor during composition');
    assert(deferred.dom.includes('pin'), 'composition preedit vanished');
    assert.equal(await noteState(page, 'BM01', 'Deferred'), 'Deferred');
    await cdp.send('Input.insertText', {text: '拼'});
    await waitFor(page, () => window.__state().conflicts.length === 1, 'same-block conflict after composition');
    assert.equal(await noteState(page, 'BM03'), 'BlockConflict');
    const conflicted = await state(page);
    assert(conflicted.dom.includes('拼'), 'my composition text missing');
    assert(conflicted.library.includes('助手改同一段'), 'library lost assistant text');
    assert.equal(conflicted.statusButtons.length, 0);
    assert.deepEqual(page.previewErrors, []);
    traces.push(await pageTrace(page));
    report.scenarios.push({name:'composition-same-block-conflict'});
    await cdp.detach();
    await page.close();
  }

  // 7. Save in flight while the other side changes a different block: both survive.
  {
    const hook = () => {
      const baseSubmit = window.Android.submitCardWrite;
      window.Android.submitCardWrite = raw => {
        const request = JSON.parse(raw);
        if (request.action === 'save' && !window.__peerDone) {
          window.__peerDone = true;
          window.__savingProbe = true;
          window.__note('BM11', 'Saving');
          const snapshot = JSON.parse(window.Android.cardEditorSnapshot('card-main'));
          const peer = {scope: snapshot.scope, cardId: snapshot.cardId, revision: snapshot.revision,
            operationId: crypto.randomUUID(), action: 'save',
            content: snapshot.content.replace('<p>第四段保持不动。</p>', '<p>第四段交叉改动。</p>')};
          const reply = JSON.parse(window.__rawSubmit(JSON.stringify(peer)));
          if (reply.status !== 'saved') throw Error('peer write failed: ' + reply.status);
          window.__savingProbe = false;
          return baseSubmit(raw);
        }
        window.__savingProbe = false;
        return baseSubmit(raw);
      };
    };
    const {page, cdp} = await openCard(initial, {hook});
    await focusText(page, '第三段原有文字', {offset: 0});
    await cdp.send('Input.insertText', {text: '用户交叉'});
    await waitFor(page, () => window.__state().library.includes('用户交叉') &&
      window.__state().library.includes('第四段交叉改动') &&
      window.__state().source === window.__state().library && window.__state().marks.length === 1,
      'interleaved save keeps both blocks', undefined, 8000);
    assert.equal(await noteState(page, 'BM12'), 'Merged');
    assert.equal((await state(page)).conflicts.length, 0);
    assert.deepEqual(page.previewErrors, []);
    traces.push(await pageTrace(page));
    report.scenarios.push({name:'save-in-flight-different-block'});
    await cdp.detach();
    await page.close();
  }

  // 8. Save in flight while the other side changes the same block: only that block conflicts.
  {
    const hook = () => {
      const baseSubmit = window.Android.submitCardWrite;
      window.Android.submitCardWrite = raw => {
        const request = JSON.parse(raw);
        if (request.action === 'save' && !window.__peerDone) {
          window.__peerDone = true;
          window.__savingProbe = true;
          window.__note('BM11', 'Saving');
          const snapshot = JSON.parse(window.Android.cardEditorSnapshot('card-main'));
          const peer = {scope: snapshot.scope, cardId: snapshot.cardId, revision: snapshot.revision,
            operationId: crypto.randomUUID(), action: 'save',
            content: snapshot.content.replace('第三段原有文字', '任务交叉改写第三段')};
          const reply = JSON.parse(window.__rawSubmit(JSON.stringify(peer)));
          if (reply.status !== 'saved') throw Error('peer write failed: ' + reply.status);
          window.__savingProbe = false;
          return baseSubmit(raw);
        }
        window.__savingProbe = false;
        return baseSubmit(raw);
      };
    };
    const {page, cdp} = await openCard(initial, {hook});
    await focusText(page, '第三段原有文字', {offset: 0});
    await cdp.send('Input.insertText', {text: '我的交叉'});
    await waitFor(page, () => window.__state().conflicts.length === 1, 'in-flight same-block conflict');
    assert.equal(await noteState(page, 'BM13'), 'BlockConflict');
    const conflicted = await state(page);
    assert(conflicted.dom.includes('我的交叉'), 'my content lost during in-flight conflict');
    assert(conflicted.library.includes('任务交叉改写第三段'), 'peer content lost in library');
    assert.equal(conflicted.statusButtons.length, 0);
    assert.deepEqual(page.previewErrors, []);
    traces.push(await pageTrace(page));
    report.scenarios.push({name:'save-in-flight-same-block'});
    await cdp.detach();
    await page.close();
  }

  // 9. Pending save receipt, external change while pending, then retry merges both.
  {
    const hook = () => {
      const baseSubmit = window.Android.submitCardWrite;
      window.Android.submitCardWrite = raw => {
        const request = JSON.parse(raw);
        if (request.action === 'save' && !window.__pendingOnce) {
          window.__pendingOnce = true;
          return 'not-a-receipt';
        }
        return baseSubmit(raw);
      };
    };
    const {page, cdp} = await openCard(initial, {hook});
    await focusText(page, '第三段原有文字', {offset: 0});
    await cdp.send('Input.insertText', {text: '用户待发'});
    await waitFor(page, () => window.__state().status.includes('保存结果待核对'), 'pending receipt');
    assert.equal(await noteState(page, 'BM14'), 'Pending');
    const pendingScreen = await state(page);
    await page.evaluate(() => window.__assistantWrite(source =>
      source.replace('<p>第四段保持不动。</p>', '<p>第四段待发时改动。</p>')));
    await pageDelay(200);
    const duringPending = await state(page);
    assert.equal(duringPending.source, pendingScreen.source, 'external change rewrote screen while save was pending');
    assert(duringPending.library.includes('第四段待发时改动'), 'external change not in library');
    assert.equal(await noteState(page, 'BM15'), 'Pending');
    await page.evaluate(() => [...document.querySelectorAll('#cardSaveState button')]
      .find(button => button.textContent === '重试').click());
    await waitFor(page, () => window.__state().library.includes('用户待发') &&
      window.__state().library.includes('第四段待发时改动') &&
      window.__state().source === window.__state().library && window.__state().marks.length === 1,
      'retry merged both contents', undefined, 8000);
    assert.equal(await noteState(page, 'BM16'), 'Merged');
    assert.deepEqual(page.previewErrors, []);
    traces.push(await pageTrace(page));
    report.scenarios.push({name:'pending-save-merge-on-retry'});
    await cdp.detach();
    await page.close();
  }

  // 10. Export reads the screen version: unsaved extra paragraph is saved first and exported;
  // a failed save blocks export with a hint; reading refreshes a stale screen before exporting.
  {
    const {page, cdp} = await openCard(initial.replace('<p><br></p>', '<p>第一段原有文字。</p>'));
    await focusText(page, '第一段原有文字。', {offset: 7});
    await cdp.send('Input.dispatchKeyEvent', {type: 'keyDown', key: 'Enter', code: 'Enter',
      windowsVirtualKeyCode: 13, nativeVirtualKeyCode: 13, text: '\r'});
    await cdp.send('Input.dispatchKeyEvent', {type: 'keyUp', key: 'Enter', code: 'Enter',
      windowsVirtualKeyCode: 13, nativeVirtualKeyCode: 13});
    await cdp.send('Input.insertText', {text: '屏幕新增的一段'});
    const beforeExport = await state(page);
    assert.equal(beforeExport.library.includes('屏幕新增的一段'), false, 'library already had the unsaved paragraph');
    await page.evaluate(() => { window.__exportCalls = 0; window.__exported = null; });
    await page.evaluate(() => {
      const select = document.getElementById('cardExport');
      select.value = 'html';
      select.dispatchEvent(new Event('change', {bubbles: true}));
    });
    await page.waitForFunction(() => window.__exportCalls > 0 && typeof window.__exported === 'string');
    const screenExport = await page.evaluate(() => ({exported: window.__exported, calls: window.__exportCalls}));
    assert.equal(screenExport.calls, 1, 'export called more than once');
    assert(screenExport.exported.includes('屏幕新增的一段'), 'export missed the screen paragraph: ' + screenExport.exported);
    assert((await state(page)).library.includes('屏幕新增的一段'), 'export did not save the screen paragraph first');
    await page.evaluate(() => { window.__exported = null; window.__exportCalls = 0; });
    await page.evaluate(() => { window.Android.submitCardWrite = () => JSON.stringify({status: 'invalid'}); });
    await focusText(page, '屏幕新增的一段', {offset: 7});
    await cdp.send('Input.insertText', {text: '存不上'});
    assert((await state(page)).source.includes('存不上'), 'failed-save text did not reach the editor');
    await page.evaluate(() => {
      const select = document.getElementById('cardExport');
      select.value = 'html';
      select.dispatchEvent(new Event('change', {bubbles: true}));
    });
    await pageDelay(150);
    const failedExport = await page.evaluate(() => ({
      exported: window.__exported, calls: window.__exportCalls,
      toast: document.getElementById('toast').textContent,
      status: document.getElementById('cardSaveState').textContent,
    }));
    assert.equal(failedExport.calls, 0, 'failed save still exported');
    assert.equal(failedExport.exported, null, 'failed save produced a file');
    assert(failedExport.toast.includes('有内容没存上，先处理再导出'), 'export failure hint missing: ' + failedExport.toast);
    assert.equal(failedExport.status, '有内容没存上，草稿已保留',
      'export failure status must show this blocked reason instead of stale status: ' + failedExport.status);
    report.scenarios.push({name:'export-editing-saves-screen-and-blocks-failed-save', failedStatus: failedExport.status});
    await cdp.detach();
    await page.close();
  }
  {
    const {page} = await openCard(initial);
    await page.evaluate(async () => {
      const cards = await import('/js/features/cards/cards.js');
      cards.back();
      cards.openDocument({kind: 'card', name: 'card-main'});
    });
    await page.waitForFunction(() => document.querySelector('#cardBody iframe')?.cardReady === true &&
      !document.querySelector('#cardLivePreview iframe')?.boundForEditing);
    await page.evaluate(() => {
      window.__cards['主卡'].text = window.__cards['主卡'].text.replace('第四段保持不动。', '第四段是屏幕刷新后的新内容。');
      window.__exportCalls = 0; window.__exported = null; window.__exportSample = null;
      const select = document.getElementById('cardExport');
      select.value = 'html';
      select.dispatchEvent(new Event('change', {bubbles: true}));
      select.value = 'html';
      select.dispatchEvent(new Event('change', {bubbles: true}));
    });
    await page.waitForFunction(() => window.__exportCalls > 0 && typeof window.__exported === 'string');
    await page.waitForFunction(() => document.querySelector('#cardBody iframe')?.cardReady === true &&
      document.querySelector('#cardBody iframe')?.contentDocument?.body?.textContent.includes('第四段是屏幕刷新后的新内容'));
    await pageDelay(120);
    const readingExport = await page.evaluate(() => ({
      exported: window.__exported,
      calls: window.__exportCalls,
      sample: window.__exportSample,
      screen: document.querySelector('#cardBody iframe').contentDocument.body.textContent,
    }));
    assert.equal(readingExport.calls, 1, 'double export click produced more than one export');
    assert(readingExport.exported.includes('第四段是屏幕刷新后的新内容'), 'stale reading export missed current library version');
    assert.equal(readingExport.sample.ready, true, 'export ran before the refreshed screen was ready');
    assert(readingExport.sample.screen.includes('第四段是屏幕刷新后的新内容'),
      'export ran before the refreshed screen content was painted: ' + readingExport.sample.screen);
    assert(readingExport.screen.includes('第四段是屏幕刷新后的新内容'), 'reading screen was not refreshed before export');
    report.scenarios.push({name:'export-reading-refreshes-stale-screen'});
    await page.close();
  }
  {
    const {page, cdp} = await openCard();
    await focusText(page, '第三段原有文字', {offset: 0});
    await cdp.send('Input.insertText', {text: '我在写'});
    await pageDelay(60);
    await page.evaluate(() => window.__sourceWrite(source =>
      source.replace('<p>第四段保持不动。</p>', '<p>第四段助手来源。</p>'),
      {kind: 'assistant', label: '整理卡片任务'}));
    await waitFor(page, () => window.__state().marks.length === 1 &&
      window.__state().dom.includes('第四段助手来源'), 'assistant source mark');
    const assistantMark = await page.evaluate(() => window.__state().marks[0].title);
    assert(assistantMark.startsWith('助手改过 · 整理卡片任务 · '), 'assistant source label missing: ' + assistantMark);
    await page.evaluate(() => window.__sourceWrite(source =>
      source.replace('<p>第五段原来是任务旧内容。</p>', '<p>第五段设备来源。</p>'),
      {kind: 'device', label: '我的手机'}));
    await waitFor(page, () => window.__state().marks.length === 2, 'device source mark');
    const marksWithDevice = await page.evaluate(() => window.__state().marks.map(mark => mark.title));
    assert(marksWithDevice.some(title => title.startsWith('我的手机改过 · ')), 'device source label missing: ' + JSON.stringify(marksWithDevice));
    await page.evaluate(() => window.__assistantWrite(source =>
      source.replace('<td>原值</td>', '<td>旧记录来源</td>')));
    await waitFor(page, () => window.__state().marks.length === 3, 'legacy mark');
    const allMarks = await page.evaluate(() => window.__state().marks.map(mark => mark.title));
    assert(allMarks.some(title => title.startsWith('在别处改过 · ')), 'old record without source must stay unknown: ' + JSON.stringify(allMarks));
    await waitFor(page, () => window.__state().source === window.__state().library, 'source merge saved');
    await page.evaluate(async () => {
      const cards = await import('/js/features/cards/cards.js');
      cards.back();
      cards.openDocument({kind: 'card', name: 'card-main'});
    });
    await page.waitForFunction(() => document.querySelector('#cardBody iframe')?.cardReady === true);
    await page.evaluate(() => window.__sourceWrite(source =>
      source.replace('<td>旧记录来源</td>', '<td>阅读来源</td>'),
      {kind: 'assistant', label: '阅读任务'}));
    await page.waitForFunction(() => document.querySelector('#cardBody iframe')?.contentDocument?.body?.textContent.includes('阅读来源'));
    await page.waitForFunction(() => document.querySelector('#cardBody iframe')?.contentDocument?.querySelector('.card-change-mark'));
    const readingMark = await page.evaluate(() => document.querySelector('#cardBody iframe').contentDocument
      .querySelector('.card-change-mark')?.title || '');
    assert(readingMark.startsWith('助手改过 · 阅读任务 · '), 'reading source label missing: ' + readingMark);
    report.scenarios.push({name:'change-source-labels-and-unknown-old-record', assistantMark, readingMark});
    await cdp.detach();
    await page.close();
  }

  // An outside rename while the card is open for editing: the untouched title follows the new
  // path, and only a title the user typed is kept as an intent to rename.
  {
    const watchRenames = page => page.evaluate(() => {
      window.__renames = [];
      const rawRename = window.Android.renameCard;
      window.Android.renameCard = raw => { window.__renames.push(JSON.parse(raw).path); return rawRename(raw); };
      window.__outsideRename = path => {
        const snapshot = JSON.parse(window.Android.cardEditorSnapshot('card-main'));
        const receipt = JSON.parse(rawRename(JSON.stringify({scope: snapshot.scope, operationId: crypto.randomUUID(),
          action: 'rename', cardId: snapshot.cardId, revision: snapshot.revision, path})));
        if (receipt.status !== 'renamed') throw Error('outside rename rejected: ' + receipt.status);
        window.Native.onCardsChanged(JSON.stringify({[snapshot.cardId]: receipt.revision}));
      };
      window.__renameState = () => {
        const snapshot = JSON.parse(window.Android.cardEditorSnapshot('card-main'));
        return {path: snapshot.path, content: snapshot.content, renames: window.__renames.slice(),
          input: document.getElementById('cardNameInput').value,
          status: document.getElementById('cardSaveState').textContent};
      };
    });
    const renameState = page => page.evaluate(() => window.__renameState());

    const {page, cdp} = await openCard();
    await watchRenames(page);
    await page.evaluate(() => window.__outsideRename('归档/主卡'));
    await pageDelay(500);
    const followed = await renameState(page);
    assert.equal(followed.path, '归档/主卡', 'editor moved the card back to its old path: ' + JSON.stringify(followed));
    assert.equal(followed.input, '归档/主卡', 'title input kept the old path: ' + JSON.stringify(followed));
    assert.deepEqual(followed.renames, [], 'editor sent a rename the user never asked for');
    await focusText(page, '第三段原有文字', {offset: 0});
    await cdp.send('Input.insertText', {text: '改名后继续写'});
    try {
      await page.waitForFunction(() => window.__renameState().content.includes('改名后继续写'), undefined, {timeout: 8000});
    } catch { throw Error('timed out: save after outside rename — ' + JSON.stringify(await renameState(page))); }
    await pageDelay(300);
    const afterSave = await renameState(page);
    assert.equal(afterSave.path, '归档/主卡', 'saving moved the card back: ' + JSON.stringify(afterSave));
    assert.equal(afterSave.input, '归档/主卡');
    assert.deepEqual(afterSave.renames, [], 'saving sent a rename the user never asked for');
    await cdp.detach();
    await page.close();

    const typed = await openCard();
    await watchRenames(typed.page);
    await typed.page.evaluate(() => {
      const input = document.getElementById('cardNameInput');
      input.value = '我起的名字';
      input.dispatchEvent(new Event('input', {bubbles: true}));
      window.__outsideRename('归档/主卡');
    });
    try {
      await typed.page.waitForFunction(() => window.__renameState().path === '我起的名字', undefined, {timeout: 8000});
    } catch { throw Error('timed out: typed title after outside rename — ' + JSON.stringify(await renameState(typed.page))); }
    const kept = await renameState(typed.page);
    assert.equal(kept.input, '我起的名字', 'outside rename replaced the title the user typed: ' + JSON.stringify(kept));
    assert.deepEqual(kept.renames, ['我起的名字'], 'the typed title was not the one rename sent');
    report.scenarios.push({name: 'outside-rename-follows-untouched-title-and-keeps-typed-title', followed, afterSave, kept});
    await typed.cdp.detach();
    await typed.page.close();
  }

  const spec = new URL('../../../../../docs/plugin/standard/cards/card-page-mode.md', import.meta.url);
  const labels = {
    BM01: '组词中收到外部块改动，先记下不改字',
    BM02: '组词结束后无冲突，悄悄合入并留标记',
    BM03: '组词结束后同一块两边都改，只提示该块',
    BM04: '外部只改了基线后我没动过的块，悄悄合入并留标记',
    BM05: '又一个不同的块被外部改动，继续合入并留标记',
    BM06: '用户撤回或编辑标记的块，标记消失',
    BM07: '同一块两边都改，只显示该块三选并保留我的内容',
    BM08: '点用助手的，该块换成对方内容',
    BM09: '点用我的，保留我的内容并凭最新版本保存',
    BM10: '结构大改或整卡重写，退回整卡冲突条',
    BM11: '保存发出时对方也改了别的块',
    BM12: '保存被拒后按块合入对方改动并重存，两边内容都在',
    BM13: '保存被拒且同块两边都改，只提示该块',
    BM14: '保存回执未明确，保留待发请求',
    BM15: '待发期间收到外部改动，暂不合入，屏幕与草稿保留',
    BM16: '重试被拒后按块合入对方改动并重存，两边内容都在',
    BM17: '在整卡冲突里点用卡库里的或保存成功，冲突解除',
  };
  const {machine, location} = await readDocumentedMachine(spec, {section: '按块合入外部改动', labels});
  const covered = machine.verifyCoverage(traces);
  assert.deepEqual(covered.sort(), Object.keys(labels).sort());
  assert.throws(() => machine.verifyTrace([{event: 'BM07', state: 'Idle'}]), /BM07/);
  assert.throws(() => machine.verifyTrace([{event: 'BM01', state: 'Deferred'}, {event: 'BM03', state: 'Merged'}]), /BM03/);
  report.negativeControl = {event: 'BM07', observed: 'Idle', detected: true,
    composition: {event: 'BM03', observed: 'Merged', detected: true}};
  report.edges = covered.sort();
  report.location = location('BM07');
  report.status = 'passed';
} catch (error) {
  report.status = 'failed';
  report.error = error.stack;
} finally {
  await preview.close();
  const dir = output || await fs.mkdtemp(path.join(os.tmpdir(), 'reduction-card-block-merge-'));
  await fs.mkdir(dir, {recursive: true});
  await fs.writeFile(path.join(dir, 'report.json'), JSON.stringify(report, null, 2) + '\n');
  if (report.status !== 'passed') {
    console.error(report.error);
    process.exitCode = 1;
  }
  console.log('Card block merge ' + report.status + ' — ' + dir);
}
