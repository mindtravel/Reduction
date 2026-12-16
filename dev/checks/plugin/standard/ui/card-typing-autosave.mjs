// Typing in the inline card editor survives autosaves, Chinese IME composition and
// paragraph splits: the editing region owns screen text, the library owns saved versions.
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {openPreview} from '../../../support/browser/playwright-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';
import {installPreviewCardWrites} from '../../../support/browser/card-write-fixture.mjs';
import {installTaskPreviewFixture} from '../tasks/task-preview-fixture.mjs';

const output = process.argv[2] ? path.resolve(process.argv[2]) : null;
const report = {schema: 1, status: 'running', scenarios: [], negativeControl: null};
const activity = JSON.stringify({total: 0, kinds: [], workflows: [], runs: [],
  backlog: {counts: {}, open: {}, attempts: 0, unclassifiedLegacyParents: []}});
const initial = '<!doctype html><html><body>' +
  '<p><span style="white-space-collapse: preserve;">在过去的几天里，<strong>第一点</strong>，目前看来：<strong>第二点</strong>。尽管这样，还是继续写。</span></p>' +
  '<p>第二段内容</p></body></html>';
const preview = await openPreview();

async function openCard(cardText = initial, {delay = 0, normalize = false, hook = null, edit = true, prepare = null} = {}) {
  const page = await preview.newPage();
  await page.setViewportSize({width: 1120, height: 900});
  await page.addInitScript(({settings, activity, cardText}) => {
    window.__cards = {'主卡': {id: 'card-main', purpose: '', text: cardText}};
    window.Android = {
      loadSettings: () => JSON.stringify(settings), loadHistory: () => '[]', canShareCard: () => true,
      copyText: () => {}, voiceState: () => '{"state":"IDLE"}', requestMicPermission: () => {},
      submitText: () => true, submitPictures: () => true, agentActivity: () => activity,
      pcConnected: () => true, pcState: () => 'connected', updateState: () => 'idle', getAppInfo: () => '',
    };
  }, {settings: previewSettings(), activity, cardText});
  await page.addInitScript(installPreviewCardWrites);
  await page.addInitScript(installTaskPreviewFixture);
  await page.addInitScript(({delay, normalize}) => {
    window.__diagnostics = [];
    window.__writes = [];
    window.__delay = delay;
    window.__normalize = normalize;
    window.Android.cardEditDiagnostic = raw => { window.__diagnostics.push(JSON.parse(raw)); return true; };
    const rawSubmit = window.__rawSubmit = window.Android.submitCardWrite;
    window.Android.submitCardWrite = raw => {
      const request = JSON.parse(raw);
      if (window.__normalize && request.content && (request.action === 'save' || request.action === 'create'))
        request.content = request.content.replace('<p>', '<p data-norm="1">');
      if (window.__delay) { const end = performance.now() + window.__delay; while (performance.now() < end) {} }
      const reply = rawSubmit(JSON.stringify(request));
      const receipt = JSON.parse(reply);
      window.__writes.push({content: request.content, status: receipt.status,
        revision: request.revision, replyRevision: receipt.revision});
      if (receipt.status === 'saved' || receipt.status === 'created') {
        const id = receipt.cardId, revision = receipt.revision;
        setTimeout(() => window.Native.onCardsChanged(JSON.stringify({[id]: revision})), 0);
      }
      return reply;
    };
  }, {delay, normalize});
  if (hook) await page.addInitScript(hook);
  await page.goto(preview.origin + '/?capture=1', {waitUntil: 'load'});
  await page.waitForSelector('#splash', {state: 'hidden', timeout: 15000});
  if (prepare) await prepare(page);
  await page.evaluate(async edit => {
    document.getElementById('tabCards').click();
    const cards = await import('/js/features/cards/cards.js');
    cards.openDocument({kind: 'card', name: 'card-main'});
    if (edit) cards.editCard();
  }, edit);
  if (edit) {
    await page.waitForFunction(() => document.querySelector('#cardLivePreview iframe')?.boundForEditing === true);
    await page.evaluate(() => { window.__frame = document.querySelector('#cardLivePreview iframe'); });
  } else {
    await page.waitForFunction(() => document.querySelector('#cardBody iframe')?.cardReady === true);
  }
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

async function snapshot(page) {
  return page.evaluate(() => {
    const frame = document.querySelector('#cardLivePreview iframe');
    const doc = frame.contentDocument;
    const selection = doc.getSelection();
    return {
      frameSame: frame === window.__frame,
      library: window.__cards['主卡'].text,
      source: document.getElementById('cardText').value,
      dom: doc.body.innerText.replace(/复制/g, '').trim(),
      selection: selection?.rangeCount ? {
        anchor: selection.anchorNode?.parentElement?.closest('p')?.textContent || '',
        offset: selection.anchorOffset,
      } : null,
      writes: window.__writes.length,
      writeList: window.__writes.map(row => ({status: row.status, revision: row.revision, replyRevision: row.replyRevision})),
      diagnostics: window.__diagnostics,
      status: document.getElementById('cardSaveState').textContent,
      buttons: [...document.querySelectorAll('#cardSaveState button')].map(button => button.textContent),
      draft: localStorage.getItem('reduction.card.draft.id:card-main'),
      dialogs: document.querySelectorAll('dialog[open]').length,
    };
  });
}

async function waitFor(page, predicate, arg, label, timeout = 8000) {
  await page.waitForFunction(predicate, arg, {timeout});
}

async function imeCommit(cdp, pinyin, han, pause = 180) {
  await cdp.send('Input.imeSetComposition', {text: pinyin, selectionStart: pinyin.length, selectionEnd: pinyin.length});
  await pageDelay(pause);
  await cdp.send('Input.insertText', {text: han});
}
const pageDelay = ms => new Promise(resolve => setTimeout(resolve, ms));

function assertText(text, required, label) {
  for (const value of required) assert(text.includes(value), label + ' missing ' + value + ': ' + text.slice(0, 300));
}

try {
  // CS11-CS14 source behavior: continuous Chinese IME typing with autosave timers firing during
  // composition and slow host saves up to 800 ms. No save or DOM replacement happens while composing.
  const delays = [0, 150, 300, 500, 800, 250];
  {
    const {page, cdp} = await openCard();
    await focusText(page, '目前看来');
    const tokens = [];
    for (let i = 0; i < delays.length; i++) {
      const before = (await snapshot(page)).writes;
      await page.evaluate(delay => { window.__delay = delay; }, delays[i]);
      await cdp.send('Input.insertText', {text: '优' + i});
      await pageDelay(300);
      await cdp.send('Input.imeSetComposition', {text: 'pinyin' + i, selectionStart: 'pinyin'.length + 1, selectionEnd: 'pinyin'.length + 1});
      await pageDelay(500);
      const mid = await snapshot(page);
      assert.equal(mid.writes, before, 'autosave saved while IME composition was active');
      assert.equal(mid.frameSame, true, 'editing frame was replaced during IME composition');
      assert(mid.dom.includes('优' + i + 'pinyin' + i), 'composition preedit disappeared: ' + mid.dom);
      assert.equal(mid.library.includes('优' + i), false, 'uncommitted text reached the library during composition');
      assert.equal(mid.selection?.anchor.includes('pinyin' + i), true, 'caret left the composed text');
      await cdp.send('Input.insertText', {text: '拼' + i});
      await waitFor(page, index => window.__writes.length > index &&
        window.__cards['主卡'].text.includes('拼' + index), i, 'composition commit saved', 10000);
      await pageDelay(120);
      const end = await snapshot(page);
      assert.equal(end.frameSame, true, 'autosave replaced the editing frame at cycle ' + i);
      assert.equal(end.writes, before + 1, 'expected one save after composition cycle ' + i);
      assertText(end.dom, ['优' + i, '拼' + i, '在过去的几天里', '目前看来'], 'screen');
      assertText(end.library, ['优' + i, '拼' + i, '在过去的几天里', '目前看来'], 'library');
      assert.equal(end.draft, null, 'draft was not cleared after save');
      assert.equal(end.dialogs, 0, 'unexpected dialog after save');
      tokens.push('优' + i, '拼' + i);
    }
    const final = await snapshot(page);
    assert.equal(final.frameSame, true, 'frame changed across continuous typing');
    assert(final.writes >= 6, 'fewer than six autosave cycles: ' + final.writes);
    assertText(final.dom, tokens, 'final screen');
    assertText(final.library, tokens, 'final library');
    assert(final.diagnostics.some(row => row.event === 'card.save'), 'no card.save diagnostic recorded');
    for (const row of final.diagnostics) {
      assert.equal(row.event === 'card.save' || row.event === 'card.save.shrunk', true);
      assert.equal(typeof row.data.composing, 'boolean');
      assert.equal(typeof row.data.rerendered, 'boolean');
      assert.equal(typeof row.data.baseRevision, 'string');
      assert.equal(typeof row.data.resultRevision, 'string');
      assert.equal(typeof row.data.lengthBefore, 'number');
      assert.equal(typeof row.data.lengthAfter, 'number');
      const serialized = JSON.stringify(row);
      assert.equal(serialized.includes('在过去的几天里'), false, 'diagnostic recorded body text');
      assert.equal(serialized.includes('优0'), false, 'diagnostic recorded typed text');
    }
    assert(final.diagnostics.every(row => row.data.composing === false), 'save observed while composing');
    assert(final.diagnostics.every(row => row.data.rerendered === false), 'own save reported a rerender');
    assert.deepEqual(page.previewErrors, []);
    report.scenarios.push({name: 'ime-across-autosave', writes: final.writes, tokens});
    await cdp.detach();
    await page.close();
  }

  // CS16-CS18 paragraph split: Enter splits a paragraph; both halves and later edits survive.
  {
    const {page, cdp} = await openCard();
    await focusText(page, '目前看来');
    await cdp.send('Input.dispatchKeyEvent', {type: 'keyDown', key: 'Enter', code: 'Enter',
      windowsVirtualKeyCode: 13, nativeVirtualKeyCode: 13, text: '\r'});
    await cdp.send('Input.dispatchKeyEvent', {type: 'keyUp', key: 'Enter', code: 'Enter',
      windowsVirtualKeyCode: 13, nativeVirtualKeyCode: 13});
    await pageDelay(120);
    await imeCommit(cdp, 'hou', '后');
    await pageDelay(900);
    let state = await snapshot(page);
    assertText(state.dom, ['在过去的几天里，第一点，', '目前看来：第二点', '后'], 'split screen');
    assertText(state.library, ['在过去的几天里', '第一点', '目前看来', '第二点', '尽管这样', '后'], 'split library lost a half');
    await page.evaluate(() => {
      const doc = document.querySelector('#cardLivePreview iframe').contentDocument;
      const paragraph = [...doc.querySelectorAll('p')].find(row => row.textContent.includes('在过去的几天里'));
      const range = doc.createRange();
      range.selectNodeContents(paragraph);
      range.collapse(false);
      const selection = doc.getSelection();
      doc.body.focus();
      selection.removeAllRanges();
      selection.addRange(range);
    });
    await imeCommit(cdp, 'qian', '前');
    await pageDelay(900);
    state = await snapshot(page);
    assertText(state.dom, ['在过去的几天里，第一点，', '目前看来：第二点', '前', '后'], 'split screen after both halves');
    assertText(state.library, ['在过去的几天里', '第一点', '目前看来', '第二点', '尽管这样', '前', '后'], 'split library alternated halves');
    await focusText(page, '目前看来');
    const added = [];
    for (let i = 0; i < 4; i++) {
      await imeCommit(cdp, 'chai' + i, '拆' + i);
      added.push('拆' + i);
      await pageDelay(880);
    }
    state = await snapshot(page);
    assertText(state.dom, ['在过去的几天里，第一点，', '目前看来：第二点', '前', '后', ...added], 'split screen after continued typing');
    assertText(state.library, ['在过去的几天里', '第一点', '目前看来', '第二点', '尽管这样', '前', '后', ...added], 'split library after continued typing');
    assert.equal(state.frameSame, true, 'split editing replaced the frame');
    assert.deepEqual(page.previewErrors, []);
    report.scenarios.push({name: 'enter-split-continued-ime', added, writes: state.writes});
    await cdp.detach();
    await page.close();
  }

  // Variants: paragraph start, typed inside <strong>, and delete followed immediately by IME.
  {
    const start = await openCard();
    await focusText(start.page, '在过去的几天里', {offset: 0});
    for (let i = 0; i < 3; i++) await imeCommit(start.cdp, 'kaishi' + i, '开始' + i);
    await pageDelay(900);
    const started = await snapshot(start.page);
    assertText(started.dom, ['开始0开始1开始2在过去的几天里', '目前看来'], 'paragraph-start screen');
    assertText(started.library, ['开始0开始1开始2在过去的几天里', '目前看来'], 'paragraph-start library');
    assert.equal(started.frameSame, true);
    assert.deepEqual(start.page.previewErrors, []);
    await start.cdp.detach();
    await start.page.close();

    const strong = await openCard();
    await focusText(strong.page, '第一点', {offset: 1});
    for (let i = 0; i < 3; i++) await imeCommit(strong.cdp, 'qiang' + i, '强' + i);
    await pageDelay(900);
    const strongState = await snapshot(strong.page);
    assertText(strongState.dom, ['第强0强1强2一点', '目前看来'], 'strong screen');
    assertText(strongState.library, ['第强0强1强2一点', '目前看来'], 'strong library');
    assert.equal(strongState.frameSame, true);
    assert.deepEqual(strong.page.previewErrors, []);
    await strong.cdp.detach();
    await strong.page.close();

    const removed = await openCard();
    await focusText(removed.page, '第一点', {selectLength: 3});
    await removed.cdp.send('Input.dispatchKeyEvent', {type: 'keyDown', key: 'Backspace', code: 'Backspace',
      windowsVirtualKeyCode: 8, nativeVirtualKeyCode: 8});
    await removed.cdp.send('Input.dispatchKeyEvent', {type: 'keyUp', key: 'Backspace', code: 'Backspace',
      windowsVirtualKeyCode: 8, nativeVirtualKeyCode: 8});
    await removed.cdp.send('Input.imeSetComposition', {text: 'shanchu', selectionStart: 7, selectionEnd: 7});
    await pageDelay(750);
    const mid = await snapshot(removed.page);
    assert.equal(mid.writes, 0, 'delete trigger saved during following composition');
    await removed.cdp.send('Input.insertText', {text: '删除'});
    await pageDelay(950);
    const deleted = await snapshot(removed.page);
    assertText(deleted.dom, ['在过去的几天里，删除，目前看来', '尽管这样'], 'delete screen');
    assertText(deleted.library, ['在过去的几天里', '删除', '目前看来', '第二点', '尽管这样'], 'delete library');
    assert.equal(deleted.frameSame, true);
    assert.deepEqual(removed.page.previewErrors, []);
    report.scenarios.push({name: 'ime-variants'});
    await removed.cdp.detach();
    await removed.page.close();
  }

  // H4: own save receipt carries a new version, never rewrites the editing screen even when the
  // host stores a normalized body; the next save uses that receipt version as its baseline.
  {
    const simple = '<!doctype html><html><body><p><span>原文内容很长很长很长很长很长</span></p></body></html>';
    const {page, cdp} = await openCard(simple, {normalize: true});
    await focusText(page, '原文内容', {offset: 4});
    await cdp.send('Input.insertText', {text: '新'});
    await waitFor(page, () => window.__writes.length >= 1 && window.__cards['主卡'].text.includes('新'), undefined, 'normalized save', 8000);
    await pageDelay(150);
    const first = await snapshot(page);
    assert.equal(first.frameSame, true, 'own normalized save replaced the editor frame');
    assert.equal(first.source.includes('data-norm'), false, 'own normalized save rewrote the editor source');
    assert.equal(first.source.includes('原文内容新很长'), true, 'editor source lost typed text');
    assert.equal(first.library.includes('data-norm="1"'), true, 'host normalization did not apply');
    assert.equal(first.draft, null);
    assert.equal(first.status, '已自动保存');
    await pageDelay(900);
    assert.equal((await snapshot(page)).writes, 1, 'normalized save triggered a second write loop');
    await cdp.send('Input.insertText', {text: '再'});
    await waitFor(page, () => window.__writes.length >= 2, undefined, 'second normalized save', 8000);
    await pageDelay(100);
    const second = await snapshot(page);
    assert.equal(second.frameSame, true, 'second save replaced the editor frame');
    assert.equal(second.writeList[1].revision, second.writeList[0].replyRevision,
      'next save did not use the receipt version as baseline');
    assert.equal(second.source.includes('data-norm'), false, 'second save rewrote editor source');
    assertText(second.source, ['原文内容新再很长'], 'normalized editor source');
    assertText(second.library, ['原文内容新再很长'], 'normalized library');
    assert(second.diagnostics.every(row => row.data.rerendered === false));
    assert.deepEqual(page.previewErrors, []);
    report.scenarios.push({name: 'own-save-normalization-keeps-editor', writes: second.writes});
    await cdp.detach();
    await page.close();
  }

  // Diagnostic events: a non-delete shrink is saved and recorded as card.save.shrunk without any
  // popup or body text; an explicit delete is saved without card.save.shrunk.
  {
    const long = '<!doctype html><html><body><p>' + '原文内容'.repeat(12) + '</p></body></html>';
    const {page, cdp} = await openCard(long);
    await page.evaluate(() => {
      const text = document.getElementById('cardText');
      text.value = '<!doctype html><html><body><p>缩短</p></body></html>';
      text.dispatchEvent(new Event('input', {bubbles: true}));
    });
    await waitFor(page, () => window.__writes.length >= 1, undefined, 'shrink save', 8000);
    await pageDelay(100);
    const shrunk = await snapshot(page);
    assert.equal(shrunk.library.includes('缩短'), true, 'shrink was blocked from saving');
    assert.equal(shrunk.dialogs, 0, 'shrink showed a dialog');
    const shrinkEvent = shrunk.diagnostics.find(row => row.event === 'card.save.shrunk');
    assert(shrinkEvent, 'missing card.save.shrunk diagnostic: ' + JSON.stringify(shrunk.diagnostics));
    assert.equal(shrinkEvent.data.explicitDelete, false);
    assert(shrinkEvent.data.lengthBefore > shrinkEvent.data.lengthAfter);
    const diagnosticText = JSON.stringify(shrunk.diagnostics);
    assert.equal(diagnosticText.includes('原文内容'), false, 'diagnostic contained body text');
    assert.equal(diagnosticText.includes('缩短'), false, 'diagnostic contained body text');
    await waitFor(page, () => window.__writes.length === 1, undefined, 'settled shrink save', 8000);

    const full = '<!doctype html><html><body><p>' + '需要明确删除的长文本'.repeat(14) + '</p></body></html>';
    await page.evaluate(value => {
      window.__diagnostics = [];
      const text = document.getElementById('cardText');
      text.value = value;
      text.dispatchEvent(new Event('input', {bubbles: true}));
    }, full);
    await waitFor(page, () => window.__writes.length >= 2, undefined, 'restore long card', 8000);
    await pageDelay(100);
    await page.evaluate(() => {
      window.__diagnostics = [];
      const doc = document.querySelector('#cardLivePreview iframe').contentDocument;
      const walker = doc.createTreeWalker(doc.body, NodeFilter.SHOW_TEXT);
      const node = walker.nextNode();
      const range = doc.createRange();
      range.setStart(node, 0);
      range.setEnd(node, node.data.length);
      const selection = doc.getSelection();
      doc.body.focus();
      selection.removeAllRanges();
      selection.addRange(range);
    });
    const writesBeforeDelete = (await snapshot(page)).writes;
    await cdp.send('Input.dispatchKeyEvent', {type: 'keyDown', key: 'Backspace', code: 'Backspace',
      windowsVirtualKeyCode: 8, nativeVirtualKeyCode: 8});
    await cdp.send('Input.dispatchKeyEvent', {type: 'keyUp', key: 'Backspace', code: 'Backspace',
      windowsVirtualKeyCode: 8, nativeVirtualKeyCode: 8});
    await waitFor(page, count => window.__writes.length > count, writesBeforeDelete, 'explicit delete save', 8000);
    await pageDelay(100);
    const deleted = await snapshot(page);
    assert.equal(deleted.dialogs, 0, 'explicit delete showed a dialog');
    assert(deleted.diagnostics.some(row => row.event === 'card.save' && row.data.explicitDelete === true),
      'explicit delete was not marked: ' + JSON.stringify(deleted.diagnostics));
    assert.equal(deleted.diagnostics.some(row => row.event === 'card.save.shrunk'), false,
      'explicit delete recorded card.save.shrunk: ' + JSON.stringify(deleted.diagnostics));
    const saved = deleted.diagnostics.find(row => row.event === 'card.save');
    assert(saved.data.lengthBefore > saved.data.lengthAfter * 1.2, 'fixture did not shrink by more than 20%');
    assert.deepEqual(page.previewErrors, []);
    report.scenarios.push({name: 'shrink-diagnostic-without-dialog'});
    await cdp.detach();
    await page.close();
  }

  // Composition also refuses external content: the editor is untouched during composition, and
  // once it ends the same block changed by both sides shows that block's three choices.
  {
    const {page, cdp} = await openCard();
    await focusText(page, '目前看来');
    await cdp.send('Input.imeSetComposition', {text: 'abc', selectionStart: 3, selectionEnd: 3});
    await pageDelay(80);
    const before = await snapshot(page);
    await page.evaluate(() => {
      const raw = window.__rawSubmit;
      const snapshot = JSON.parse(window.Android.cardEditorSnapshot('card-main'));
      const reply = JSON.parse(raw(JSON.stringify({scope: snapshot.scope, operationId: crypto.randomUUID(),
        action: 'save', cardId: snapshot.cardId, revision: snapshot.revision,
        content: snapshot.content.replace('<p>', '<p data-external="1">')})));
      if (reply.status !== 'saved') throw Error('external edit failed: ' + reply.status);
      window.Native.onCardsChanged(JSON.stringify({[snapshot.cardId]: reply.revision}));
    });
    await page.waitForFunction(() => document.getElementById('cardSaveState').textContent.includes('这张卡在别处被改过') ||
      document.getElementById('cardText').value.includes('data-external') ||
      document.querySelector('#cardLivePreview iframe') !== window.__frame, null, {timeout: 5000});
    await pageDelay(120);
    const during = await snapshot(page);
    assert.equal(during.frameSame, true, 'external change replaced the frame during composition');
    assert.equal(during.source, before.source, 'external change rewrote the editor during composition');
    assert(during.dom.includes('abc'), 'composition preedit was removed by an external change');
    assert.equal(during.library.includes('data-external="1"'), true);
    await cdp.send('Input.insertText', {text: '外'});
    await page.waitForFunction(() => [...document.querySelectorAll('#cardLivePreview iframe')]
      .some(() => true) && [...(document.querySelector('#cardLivePreview iframe')?.contentDocument
        ?.querySelectorAll('.card-block-conflict button') || [])].some(button => button.textContent === '用助手的'),
      null, {timeout: 5000});
    const conflicted = await snapshot(page);
    assertText(conflicted.dom, ['外', '在过去的几天里'], 'conflicted screen');
    assert.equal(conflicted.library.includes('data-external="1"'), true);
    assert.equal(conflicted.library.includes('外'), false, 'conflicting draft overwrote the external version');
    assert(conflicted.draft.includes('外'), 'conflicting draft was not kept on this device');
    assert.deepEqual(page.previewErrors, []);
    report.scenarios.push({name: 'composition-ignores-external-change'});
    await cdp.detach();
    await page.close();
  }

  // CS20 / CS21: a broken source-block mapping after typing makes the saved request body differ
  // from the screen. The post-save check notices, rebuilds the source once from every screen
  // block, saves once more, and the library text equals the screen text.
  const mappingCases = [
    {name: 'duplicate-source-id', expected: ['重复编号后的第二段'], absent: [],
      mutate: () => {
        const ps = [...document.querySelector('#cardLivePreview iframe').contentDocument.querySelectorAll('p')];
        ps[1].setAttribute('data-reduction-source-id', ps[0].getAttribute('data-reduction-source-id'));
        ps[1].textContent = '重复编号后的第二段';
      }},
    {name: 'missing-source-id', expected: ['缺编号后的第二段'], absent: [],
      mutate: () => {
        const ps = [...document.querySelector('#cardLivePreview iframe').contentDocument.querySelectorAll('p')];
        ps[1].removeAttribute('data-reduction-source-id');
        ps[1].textContent = '缺编号后的第二段';
      }},
    {name: 'screen-extra-block', expected: ['屏幕多出来的一段'], absent: [],
      mutate: () => {
        const doc = document.querySelector('#cardLivePreview iframe').contentDocument;
        const extra = doc.createElement('p');
        extra.textContent = '屏幕多出来的一段';
        doc.body.append(extra);
      }},
    {name: 'screen-missing-block', expected: ['第一段文字', '第二段文字'], absent: ['第三段文字'],
      mutate: () => {
        const doc = document.querySelector('#cardLivePreview iframe').contentDocument;
        [...doc.querySelectorAll('p')][2].remove();
      }},
    {name: 'block-order-changed', expected: ['第二段文字', '改第一段文字'], absent: [], swap: true,
      mutate: () => {
        const ps = [...document.querySelector('#cardLivePreview iframe').contentDocument.querySelectorAll('p')];
        ps[0].before(ps[1]);
      }},
  ];
  const mappingBase = '<!doctype html><html><body><p>第一段文字</p><p>第二段文字</p><p>第三段文字</p></body></html>';
  for (const item of mappingCases) {
    const {page, cdp} = await openCard(mappingBase);
    await focusText(page, '第一段文字', {offset: 0});
    await cdp.send('Input.insertText', {text: '改'});
    await page.evaluate(item.mutate);
    await waitFor(page, () => window.__writes.length >= 2 &&
      document.getElementById('cardSaveState').textContent.includes('已自动保存'), undefined,
      'divergence recovered: ' + item.name, 8000);
    await pageDelay(120);
    const state = await snapshot(page);
    const compared = await page.evaluate(async () => {
      const frame = document.querySelector('#cardLivePreview iframe');
      const {compareCardHtml} = await import('/js/features/cards/html-fields.js');
      return compareCardHtml(window.__cards['主卡'].text, frame.contentDocument.body);
    });
    assert.equal(compared.equal, true, item.name + ' library text differs from screen: ' + JSON.stringify(compared));
    assert.equal(state.frameSame, true, item.name + ' self-check replaced the editing frame');
    assert.equal(state.writes, 2, item.name + ' expected one check and one resave: ' + state.writes);
    assert.equal(state.draft, null, item.name + ' draft remained after recovered save');
    assert.equal(state.status, '已自动保存', item.name + ' status: ' + state.status);
    assert.equal(state.dialogs, 0, item.name + ' showed a dialog');
    for (const token of item.expected) assert(state.library.includes(token), item.name + ' library missing ' + token);
    for (const token of item.absent) assert(!state.library.includes(token), item.name + ' library kept ' + token);
    if (item.swap) assert(state.library.indexOf('第二段文字') < state.library.indexOf('第一段文字'),
      item.name + ' library kept the old block order: ' + state.library);
    const diverged = state.diagnostics.find(row => row.event === 'card.save.diverged');
    assert(diverged, item.name + ' did not record card.save.diverged: ' + JSON.stringify(state.diagnostics));
    for (const field of ['screenLength', 'savedLength', 'blockCount', 'firstDifferentBlock'])
      assert.equal(typeof diverged.data[field], 'number', item.name + ' missing ' + field);
    assert.equal(Object.keys(diverged.data).sort().join(','),
      'blockCount,firstDifferentBlock,savedLength,screenLength', item.name + ' diagnostic fields');
    const serialized = JSON.stringify(state.diagnostics);
    assert.equal(serialized.includes('第一段文字'), false, item.name + ' diagnostic recorded body text');
    assert.equal(serialized.includes('重复编号'), false, item.name + ' diagnostic recorded body text');
    assert.deepEqual(page.previewErrors, []);
    report.scenarios.push({name: item.name, writes: state.writes,
      block: diverged.data.firstDifferentBlock});
    await cdp.detach();
    await page.close();
  }

  // CS22: if the screen still differs after the one full rebuild and resave, saving stops,
  // the local draft keeps the screen text and the status says plainly what happened.
  {
    const {page, cdp} = await openCard(mappingBase, {hook: () => {
      const raw = window.Android.submitCardWrite;
      let count = 0;
      window.Android.submitCardWrite = rawRequest => {
        const reply = raw(rawRequest);
        const doc = document.querySelector('#cardLivePreview iframe')?.contentDocument;
        const paragraph = doc?.querySelector('p');
        if (paragraph) paragraph.textContent += '漂' + count;
        count++;
        return reply;
      };
    }});
    await focusText(page, '第一段文字', {offset: 0});
    await cdp.send('Input.insertText', {text: '改'});
    await waitFor(page, () => window.__writes.length === 2 &&
      document.getElementById('cardSaveState').textContent.includes('有内容没存上，草稿已保留'), undefined,
      'divergence stopped after one resave', 8000);
    await pageDelay(120);
    const state = await snapshot(page);
    assert.equal(state.writes, 2, 'still-divergent card kept retrying: ' + state.writes);
    assert.equal(state.buttons.length, 0, 'still-divergent card showed conflict choices');
    assert.equal(state.dialogs, 0, 'still-divergent card showed a dialog');
    assert(state.draft.includes('漂1'), 'screen text was not kept in the local draft: ' + state.draft);
    assert(state.library.includes('漂0'), 'first resave did not reach the library');
    assert.equal(state.library.includes('漂1'), false, 'unexpected third save reached the library');
    assert(state.diagnostics.some(row => row.event === 'card.save.diverged'),
      'missing card.save.diverged: ' + JSON.stringify(state.diagnostics));
    const serialized = JSON.stringify(state.diagnostics);
    assert.equal(serialized.includes('漂0'), false, 'diagnostic recorded body text');
    assert.deepEqual(page.previewErrors, []);
    report.scenarios.push({name: 'divergence-stops-with-draft', writes: state.writes, status: state.status});
    await cdp.detach();
    await page.close();
  }

  // Opening a card checks rendered screen text against the library body once; a mismatch is
  // recorded without body text and neither the card nor the screen is rewritten.
  {
    const openedText = '<!doctype html><html><body><p>第一段开启核对</p><p>第二段开启核对</p></body></html>';
    const {page, cdp} = await openCard(openedText, {edit: false, prepare: async page => {
      await page.evaluate(() => {
        window.__sanitizeDrops = true;
        const original = window.DOMPurify.sanitize.bind(window.DOMPurify);
        window.DOMPurify.sanitize = (...args) => {
          const result = original(...args);
          if (window.__sanitizeDrops && result?.querySelectorAll) {
            const walker = result.ownerDocument.createTreeWalker(result, NodeFilter.SHOW_TEXT);
            while (walker.nextNode()) {
              const node = walker.currentNode;
              if (node.data.includes('第二段开启核对'))
                node.data = node.data.replace('第二段开启核对', '');
            }
          }
          return result;
        };
      });
    }});
    await waitFor(page, () => window.__diagnostics.some(row => row.event === 'card.open.diverged'),
      undefined, 'open-card divergence diagnostic', 5000);
    await pageDelay(180);
    const opened = await page.evaluate(() => {
      const frame = document.querySelector('#cardBody iframe');
      return {
        diagnostics: window.__diagnostics,
        library: window.__cards['主卡'].text,
        screen: frame.contentDocument.body.innerText,
        frameSame: frame === document.querySelector('#cardBody iframe'),
        writes: window.__writes.length,
      };
    });
    const divergent = opened.diagnostics.find(row => row.event === 'card.open.diverged');
    for (const field of ['screenLength', 'savedLength', 'blockCount', 'firstDifferentBlock'])
      assert.equal(typeof divergent.data[field], 'number', 'open diagnostic missing ' + field);
    assert.equal(Object.keys(divergent.data).sort().join(','),
      'blockCount,firstDifferentBlock,savedLength,screenLength', 'open diagnostic fields');
    assert.equal(JSON.stringify(opened.diagnostics).includes('开启核对'), false,
      'open diagnostic recorded body text');
    assert.equal(opened.library, openedText, 'open check changed the library body');
    assert(opened.screen.includes('第一段开启核对') && !opened.screen.includes('第二段开启核对'),
      'open check rewrote the screen: ' + opened.screen);
    assert.equal(opened.frameSame, true, 'open check replaced the reading frame');
    assert.equal(opened.writes, 0, 'open check wrote to the library');
    assert.deepEqual(page.previewErrors, []);
    report.scenarios.push({name: 'open-card-diagnostic-without-change'});
    await cdp.detach();
    await page.close();
  }

  // Self-check performance on a 4000-character card with a table and three pictures.
  {
    const paragraph = '用来核对屏幕文字与卡库正文是否一致的一段文字，包含标点和数字12345。'.repeat(3);
    let text = '';
    for (let i = 0; i < 45; i++) text += '<p>' + paragraph + '</p>';
    text += '<table data-chart="share"><tbody>' +
      '<tr><th>项目甲</th><td>40</td></tr><tr><th>项目乙</th><td>60</td></tr></tbody></table>';
    const image = '<img src="data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw==" alt="图">';
    for (let i = 1; i <= 3; i++)
      text += '<figure>' + image + '<figcaption>图' + i + '</figcaption></figure>';
    const huge = '<!doctype html><html><body>' + text + '</body></html>';
    const {page, cdp} = await openCard(huge);
    const measured = await page.evaluate(async () => {
      const {compareCardHtml} = await import('/js/features/cards/html-fields.js');
      const frame = document.querySelector('#cardLivePreview iframe');
      const library = window.__cards['主卡'].text;
      const first = compareCardHtml(library, frame.contentDocument.body);
      const rounds = 40;
      let checkSum = 0;
      for (let i = 0; i < rounds; i++) {
        const start = performance.now();
        compareCardHtml(library, frame.contentDocument.body);
        checkSum += performance.now() - start;
      }
      const writeStart = performance.now();
      const snapshot = window.Android.cardEditorSnapshot('card-main');
      const writeMs = performance.now() - writeStart;
      return {equal: first.equal, length: first.savedLength, blockCount: first.blockCount,
        averageMs: checkSum / rounds, snapshotMs: writeMs, snapshotLength: snapshot.length};
    });
    assert.equal(measured.equal, true, 'performance fixture self-check failed');
    assert(measured.length >= 4000, 'performance card shorter than 4000 characters: ' + measured.length);
    assert(measured.averageMs < 5, 'self-check took ' + measured.averageMs.toFixed(2) + ' ms');
    console.log('self-check performance: ' + JSON.stringify(measured));
    report.scenarios.push({name: 'self-check-performance', ...measured});
    assert.deepEqual(page.previewErrors, []);
    await cdp.detach();
    await page.close();
  }

  // A success receipt without a revision is not accepted as saved; the draft stays local.
  {
    const {page, cdp} = await openCard(mappingBase, {hook: () => {
      const raw = window.Android.submitCardWrite;
      window.Android.submitCardWrite = rawRequest => {
        const reply = JSON.parse(raw(rawRequest));
        if (reply.status === 'saved') delete reply.revision;
        return JSON.stringify(reply);
      };
    }});
    await focusText(page, '第一段文字', {offset: 2});
    await cdp.send('Input.insertText', {text: '旧'});
    await waitFor(page, () => window.__writes.length >= 1 &&
      !document.getElementById('cardSaveState').textContent.includes('已自动保存'), undefined,
      'receipt without revision', 8000);
    await pageDelay(120);
    const state = await snapshot(page);
    assert.equal(state.writes, 1, 'receipt without revision triggered another save: ' + state.writes);
    assert.notEqual(state.status, '已自动保存');
    assert(state.draft?.includes('旧'), 'receipt without revision lost the draft');
    assert.equal(state.library.includes('旧'), true, 'fixture did not apply the save');
    assert.deepEqual(page.previewErrors, []);
    report.scenarios.push({name: 'receipt-without-revision-stays-strict', status: state.status});
    await cdp.detach();
    await page.close();
  }

  report.status = 'passed';
} catch (error) {
  report.status = 'failed';
  report.error = error.stack;
} finally {
  await preview.close();
  const dir = output || await fs.mkdtemp(path.join(os.tmpdir(), 'reduction-card-typing-autosave-'));
  await fs.mkdir(dir, {recursive: true});
  await fs.writeFile(path.join(dir, 'report.json'), JSON.stringify(report, null, 2) + '\n');
  if (report.status !== 'passed') {
    console.error(report.error);
    process.exitCode = 1;
  }
  console.log('Card typing autosave ' + report.status + ' — ' + dir);
}
