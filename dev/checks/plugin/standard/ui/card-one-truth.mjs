// One card, one truth: screen text and its revision move together; the library only checks
// revisions and never merges. State diagram: docs/plugin/standard/cards/card-page-mode.md.
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {openPreview} from '../../../support/browser/playwright-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';
import {installPreviewCardWrites} from '../../../support/browser/card-write-fixture.mjs';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';
import {installTaskPreviewFixture} from '../tasks/task-preview-fixture.mjs';

const output = process.argv[2] ? path.resolve(process.argv[2]) : null;
const report = {schema: 1, status: 'running', edges: [], scenarios: [], negativeControl: null};
const preview = await openPreview();
const activity = JSON.stringify({total: 0, kinds: [], workflows: [], runs: [],
  backlog: {counts: {}, open: {}, attempts: 0, unclassifiedLegacyParents: []}});
const mainInitial = '<!doctype html><html><body><p>段落一 内容</p><p>段落二 内容</p></body></html>';

function baseHost({settings, activity, cards, host}) {
  window.__cards = cards;
  window.Android = {
    loadSettings: () => JSON.stringify(settings),
    loadHistory: () => '[]',
    canShareCard: () => true,
    copyText: () => {},
    voiceState: () => '{"state":"IDLE"}',
    requestMicPermission: () => {},
    submitText: () => true,
    submitPictures: () => true,
    agentActivity: () => activity,
    pcConnected: () => true,
    pcState: () => 'connected',
    updateState: () => 'idle',
    getAppInfo: () => '',
    ...host,
  };
}

try {
  const page = await preview.newPage();
  await page.setViewportSize({width: 1120, height: 900});
  await page.addInitScript(baseHost, {settings: previewSettings(), activity, cards: {
    '主卡': {id: 'card-main', purpose: '', text: mainInitial},
    '别的卡': {id: 'card-other', purpose: '', text: '<!doctype html><html><body><p>别的正文</p></body></html>'},
  }, host: {}});
  await page.addInitScript(installPreviewCardWrites);
  await page.addInitScript(installTaskPreviewFixture);
  await page.addInitScript(() => {
    const rawSubmit = window.Android.submitCardWrite;
    const rawSnapshot = window.Android.cardEditorSnapshot;
    const rawList = window.Android.listCards;
    const calls = window.__calls = {snapshot: {}, snapshotFailures: 0, submit: 0, list: 0};
    window.__directoryUpdatedAt = 1;
    window.Android.listCards = () => {
      calls.list++;
      const rows = JSON.parse(rawList());
      return JSON.stringify(rows.map(row => row.id === 'card-main' ? {...row, updatedAt: window.__directoryUpdatedAt} : row));
    };
    let snapshotCounter = 0;
    window.__readSnapshot = rawSnapshot;
    window.Android.cardEditorSnapshot = id => {
      calls.snapshot[id] = (calls.snapshot[id] || 0) + 1;
      if (window.__failSnapshots && ++snapshotCounter % 3 === 0) {
        calls.snapshotFailures++;
        return snapshotCounter % 2 ? '' : (() => { throw Error('host busy'); })();
      }
      return rawSnapshot(id);
    };
    const writes = window.__writes = [];
    const violations = window.__violations = [];
    const revisions = window.__revisions = [];
    window.__notify = (id, revision, delay = 0, duplicate = false) => {
      const fire = () => window.Native.onCardsChanged(JSON.stringify({[id]: revision}));
      setTimeout(fire, delay);
      if (duplicate) setTimeout(fire, delay + 5);
    };
    window.Android.submitCardWrite = raw => {
      const request = JSON.parse(raw);
      const reply = rawSubmit(raw);
      const receipt = JSON.parse(reply);
      calls.submit++;
      const screen = document.getElementById('cardText')?.value;
      const saved = request.action === 'create' || request.action === 'save';
      const entry = {
        action: request.action, content: request.content, revision: request.revision,
        operationId: request.operationId, status: receipt.status, replyRevision: receipt.revision,
        cardId: receipt.cardId, at: Math.round(performance.now()),
        screen: screen === undefined || request.action !== 'save' ? undefined : screen,
        screenMatches: request.action !== 'save' || screen === request.content,
      };
      writes.push(entry);
      if (request.action === 'save' && entry.status === 'saved' && screen !== request.content)
        violations.push({kind: 'submitted-content-is-not-screen', ...entry});
      if (saved && (receipt.status === 'saved' || receipt.status === 'created')) {
        window.__directoryUpdatedAt++;
        const id = receipt.cardId, revision = receipt.revision;
        const delay = [0, 4, 22, 70][writes.length % 4];
        window.__notify(id, revision, delay, writes.length % 3 === 0);
        const prior = revisions.find(row => row.id === id && row.revision !== revision);
        if (prior && writes.length % 5 === 0) window.__notify(id, prior.revision, delay + 35, false);
        revisions.push({id, revision});
      }
      return reply;
    };
    window.__assistantEdit = (id, from, to) => {
      const snapshot = JSON.parse(rawSnapshot(id));
      const content = snapshot.content.replace(from, to);
      if (content === snapshot.content) throw Error('assistant edit changed nothing: '+JSON.stringify({from, snapshot:snapshot.content}));
      const request = {scope: snapshot.scope, operationId: crypto.randomUUID(), action: 'save',
        cardId: id, revision: snapshot.revision, content};
      const receipt = JSON.parse(rawSubmit(JSON.stringify(request)));
      if (receipt.status !== 'saved') throw Error('assistant edit rejected: ' + receipt.status);
      window.__notify(id, receipt.revision, window.__notifyDelay ?? 0, false);
      revisions.push({id, revision: receipt.revision});
      return receipt;
    };
    window.__assistantRewrite = (id, content) => {
      const snapshot = JSON.parse(rawSnapshot(id));
      if (content === snapshot.content) throw Error('assistant rewrite changed nothing');
      const request = {scope: snapshot.scope, operationId: crypto.randomUUID(), action: 'save',
        cardId: id, revision: snapshot.revision, content};
      const receipt = JSON.parse(rawSubmit(JSON.stringify(request)));
      if (receipt.status !== 'saved') throw Error('assistant rewrite rejected: ' + receipt.status);
      window.__notify(id, receipt.revision, window.__notifyDelay ?? 0, false);
      revisions.push({id, revision: receipt.revision});
      return receipt;
    };
  });
  await page.goto(preview.origin + '/?capture=1', {waitUntil: 'load'});
  await page.waitForSelector('#splash', {state: 'hidden', timeout: 15000});
  await page.evaluate(() => document.getElementById('tabCards').click());
  await page.waitForFunction(() => document.querySelectorAll('#cardList .card-row').length === 2);
  await page.evaluate(async () => {
    const cards = await import('/js/features/cards/cards.js');
    cards.openDocument({kind: 'card', name: 'card-main'});
    cards.editCard();
  });
  await page.waitForFunction(() => !document.getElementById('cardEditor').classList.contains('hidden'));

  const main = await page.evaluate(async () => {
    const text = document.getElementById('cardText');
    const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
    const waitFor = async (check, label, timeout = 5000) => {
      const end = performance.now() + timeout;
      while (performance.now() < end) {
        if (check()) return;
        await sleep(20);
      }
      throw Error('timed out: ' + label);
    };
    const libText = () => window.__cards['主卡'].text;
    const status = () => document.getElementById('cardSaveState');
    const statusButtons = () => [...status().querySelectorAll('button')].map(button => button.textContent);
    const stateOf = () => {
      const buttons = statusButtons();
      if (['看分歧', '用我的', '用卡库里的'].every(label => buttons.includes(label))) return 'Rejected';
      return text.value === libText() ? 'Clean' : 'Dirty';
    };
    const trace = [];
    const note = event => trace.push({event, state: stateOf()});
    const type = value => {
      text.value = value;
      text.dispatchEvent(new Event('input', {bubbles: true}));
    };
    const clickButton = label => {
      const button = [...status().querySelectorAll('button')].find(item => item.textContent === label);
      if (!button) throw Error('missing button: ' + label + ' (have ' + statusButtons().join(',') + ')');
      button.click();
    };
    const replaceParagraph = (source, token) =>
      source.replace(/<p>段落一[^<]*<\/p>/, '<p>' + token + '</p>');
    const savedWrites = () => window.__writes.filter(row => row.status === 'saved' || row.status === 'created');
    const results = {};

    // CS01 / CS02: typing creates a draft; the user save receipt updates the baseline.
    const first = replaceParagraph(libText(), '段落一 用户 1');
    type(first);
    note('CS01');
    await waitFor(() => savedWrites().length === 1 && libText() === first, 'first save');
    note('CS02');
    if (stateOf() !== 'Clean' || text.value !== first || libText() !== first)
      throw Error('first save did not leave screen and library equal');

    // CS03: the host echo of our own save is discarded without reading the body or writing.
    const echoRevision = savedWrites().at(-1).replyRevision;
    const readsBeforeEcho = window.__calls.snapshot['card-main'] || 0;
    const writesBeforeEcho = window.__writes.length;
    const listsBeforeEcho = window.__calls.list;
    window.Native.onCardsChanged(JSON.stringify({'card-main': echoRevision}));
    window.Native.onCardsChanged(JSON.stringify({'card-main': echoRevision}));
    await sleep(180);
    if (text.value !== first) throw Error('echo changed the screen');
    if (libText() !== first || window.__writes.length !== writesBeforeEcho)
      throw Error('echo triggered a save');
    if ((window.__calls.snapshot['card-main'] || 0) !== readsBeforeEcho)
      throw Error('echo read the card body');
    if (window.__calls.list !== listsBeforeEcho + 1)
      throw Error('echo batch did not refresh the directory once');
    const {state} = await import('/js/core/state.js');
    const row = state.cards.find(card => card.id === 'card-main');
    if (row?.updatedAt !== window.__directoryUpdatedAt || row?.chars !== first.length)
      throw Error('directory metadata did not follow the receipt');
    note('CS03');

    // CS04: an external change while there is no draft and the user is not typing replaces text
    // and baseline without saving. Wait past the recent-input window so this is a real idle card.
    await sleep(2100);
    window.__notifyDelay = 0;
    const assistantClean = window.__assistantEdit('card-main', '<p>段落二 内容</p>', '<p>段落二 助手 A</p>');
    const readsBeforeClean = window.__calls.snapshot['card-main'] || 0;
    const writesBeforeClean = window.__writes.length;
    await waitFor(() => text.value === libText() && libText().includes('段落二 助手 A'), 'clean external swap');
    if ((window.__calls.snapshot['card-main'] || 0) - readsBeforeClean !== 1)
      throw Error('external clean change must read the body once');
    if (window.__writes.length !== writesBeforeClean)
      throw Error('external change saved something');
    note('CS04');
    results.assistantClean = assistantClean.revision;

    // CS23: the user just typed and auto-saved (draft clean) but is still editing. Another block
    // changed in the library merges silently with a mark: no conflict bar, same frame and caret.
    const activeText = replaceParagraph(text.value, '段落一 用户正在输入');
    type(activeText);
    note('CS01');
    const activeSaveCount = savedWrites().length + 1;
    await sleep(710);
    await waitFor(() => savedWrites().length >= activeSaveCount && libText() === activeText, 'active editing save');
    note('CS02');
    const frameBeforeActiveMerge = document.querySelector('#cardLivePreview iframe');
    const assistantDuringInput = window.__assistantEdit('card-main', '<p>段落二 助手 A</p>', '<p>段落二 助手 输入中</p>');
    await waitFor(() => libText().includes('段落二 助手 输入中') &&
      text.value === libText() && stateOf() === 'Clean', 'active other-block merge');
    if (document.querySelector('#cardLivePreview iframe') !== frameBeforeActiveMerge)
      throw Error('other-block merge rebuilt the editing frame');
    const activeDraft = localStorage.getItem('reduction.card.draft.id:card-main');
    if (activeDraft !== null) throw Error('clean merge left a local draft: ' + activeDraft);
    const activeMarks = document.querySelector('#cardLivePreview iframe').contentDocument
      .querySelectorAll('.card-change-mark').length;
    if (activeMarks !== 1) throw Error('other-block merge did not mark the changed block: ' + activeMarks);
    if ([...document.querySelectorAll('#cardSaveState button')].length)
      throw Error('different-block merge showed the whole-card conflict bar');
    note('CS23');
    results.activeInputMerge = {library: libText(), revision: assistantDuringInput.revision, marks: activeMarks};

    // CS01 / CS02: continuous typing with the user's pace; the same paragraph returns to an
    // earlier value twice. Notifications are out of order, late and repeated; snapshots fail
    // randomly; an unopened card is announced too and must never be read.
    window.__failSnapshots = true;
    const tokens = [];
    for (let i = 2; i <= 25; i++) {
      const token = i === 10 ? '段落一 用户 4' : i === 18 ? '段落一 用户 9' : '段落一 用户 ' + i;
      tokens.push(token);
      const value = replaceParagraph(text.value, token);
      type(value);
      note('CS01');
      const expected = savedWrites().length + 1;
      await sleep(710);
      await waitFor(() => savedWrites().length >= expected && libText() === value, 'autosave ' + i);
      if (text.value !== value) throw Error('screen drifted at edit ' + i + ': ' + text.value);
      if (libText() !== value) throw Error('library drifted at edit ' + i);
      note('CS02');
      if (i % 5 === 0) window.__notify('card-other', 'f'.repeat(64), 8, true);
    }
    window.__failSnapshots = false;
    window.__notifyDelay = 0;
    await sleep(250);
    if ((window.__calls.snapshot['card-other'] || 0) !== 0)
      throw Error('an unopened card body was read');
    results.afterLoopText = text.value;
    results.loopWrites = savedWrites().length;

    // CS05 / CS06 / CS07 / CS09: an external change while a draft is unsaved leaves every
    // character alone and only prompts; the later save is rejected; the draft stays locally and
    // auto-save stops; "看分歧" only compares; "用我的" writes with the latest library version.
    const draftA = replaceParagraph(text.value, '段落一 用户草稿 A');
    type(draftA);
    note('CS01');
    const rewrittenA = '<!doctype html><html><body><p>整卡重写甲</p><p>整卡重写乙</p></body></html>';
    const assistantDraft = window.__assistantRewrite('card-main', rewrittenA);
    await waitFor(() => status().textContent.includes('这张卡在别处被改过'), 'dirty external notice');
    if (text.value !== draftA) throw Error('external change touched an unsaved draft');
    note('CS05');
    await waitFor(() => stateOf() === 'Rejected', 'rejected buttons', 4000);
    if (text.value !== draftA) throw Error('rejection touched the draft');
    const storedDraft = JSON.parse(localStorage.getItem('reduction.card.draft.id:card-main') || 'null');
    if (storedDraft?.text !== draftA) throw Error('rejected draft was not kept on this device');
    const writesAfterReject = window.__writes.length;
    await sleep(900);
    if (window.__writes.length !== writesAfterReject) throw Error('auto-save did not stop after rejection');
    note('CS06');
    clickButton('看分歧');
    await waitFor(() => document.querySelector('dialog[open]'), 'compare dialog');
    const compareText = document.querySelector('dialog[open]').textContent;
    if (!compareText.includes('用户草稿 A') || !compareText.includes('整卡重写甲'))
      throw Error('compare dialog did not mark both sides: ' + compareText.slice(0, 200));
    note('CS07');
    document.querySelector('dialog[open] button').click();
    await waitFor(() => !document.querySelector('dialog[open]'), 'compare closed');
    const beforeMine = window.__writes.length;
    clickButton('用我的');
    await waitFor(() => libText() === draftA && text.value === draftA && stateOf() === 'Clean', 'use mine saved');
    const mineWrite = window.__writes.slice(beforeMine).find(row => row.status === 'saved');
    if (!mineWrite || mineWrite.revision !== assistantDraft.revision)
      throw Error('use mine did not send the latest library revision');
    note('CS09');

    // CS05 / CS06 / CS08: another rejection; "用卡库里的" only replaces the screen and keeps
    // the user's draft in the undo stack; undo then saves the user's draft as a user action.
    const draftB = replaceParagraph(text.value, '段落一 用户草稿 B');
    type(draftB);
    note('CS01');
    const rewrittenB = '<!doctype html><html><body><p>整卡重写丙</p><p>整卡重写丁</p></body></html>';
    window.__assistantRewrite('card-main', rewrittenB);
    await waitFor(() => status().textContent.includes('这张卡在别处被改过'), 'second dirty external notice');
    if (text.value !== draftB) throw Error('second external change touched draft');
    note('CS05');
    await waitFor(() => stateOf() === 'Rejected', 'second rejection', 4000);
    note('CS06');
    const libraryBeforeChoice = libText();
    const writesBeforeChoice = window.__writes.length;
    clickButton('用卡库里的');
    await waitFor(() => text.value === libraryBeforeChoice && stateOf() === 'Clean', 'use library');
    if (libText() !== libraryBeforeChoice || window.__writes.length !== writesBeforeChoice)
      throw Error('use library wrote to the library');
    note('CS08');
    const editor = document.getElementById('cardEditor');
    editor.dispatchEvent(new KeyboardEvent('keydown', {key: 'z', ctrlKey: true, bubbles: true, cancelable: true}));
    await waitFor(() => text.value === draftB && libText() === draftB, 'undo brought back draft');
    results.undoSavedDraft = true;

    // One last user edit; after every delayed notification settles, both sides hold it.
    const finalText = replaceParagraph(text.value, '段落一 最终输入');
    type(finalText);
    note('CS01');
    const finalCount = savedWrites().length + 1;
    await sleep(710);
    await waitFor(() => savedWrites().length >= finalCount && libText() === finalText, 'final save');
    note('CS02');
    await sleep(300);
    if (text.value !== finalText) throw Error('final screen is not the last input');
    if (libText() !== finalText) throw Error('final library is not the last input');

    // The library never saw a submitted body that was not the user's current screen, nor a
    // rollback that the user did not make by typing, choosing undo or choosing a library copy.
    if (window.__violations.length) throw Error('violations: ' + JSON.stringify(window.__violations));
    const committed = [];
    for (const row of savedWrites()) {
      if (!committed.includes(row.content)) committed.push(row.content);
    }
    results.committedVersions = committed.length;
    results.writeCount = window.__writes.length;
    results.snapshotCalls = window.__calls.snapshot;
    results.snapshotFailures = window.__calls.snapshotFailures;
    results.finalText = finalText;
    results.trace = trace;
    return results;
  });

  const enterCard = async page => {
    await page.waitForSelector('#splash', {state: 'hidden', timeout: 15000});
    await page.evaluate(async () => {
      document.getElementById('tabCards').click();
      const cards = await import('/js/features/cards/cards.js');
      cards.openDocument({kind: 'card', name: 'card-main'});
      cards.editCard();
    });
    await page.waitForFunction(() => !document.getElementById('cardEditor').classList.contains('hidden'));
  };

  const reopenedCases = [];
  const reopenTraces = [];
  for (const tag of ['figure', 'aside']) {
    const page = await preview.newPage();
    await page.setViewportSize({width: 1120, height: 900});
    const doc = extra => '<!doctype html><html><body><p>baseline</p>' + extra + '</body></html>';
    const block = text => '<' + tag + '><p>' + text + '</p></' + tag + '>';
    const draftText = doc(''), initialText = doc(block('A'));
    const latestText = '<!doctype html><html><body><p>整卡重写戊</p><p>整卡重写己</p></body></html>';
    await page.addInitScript(baseHost, {settings: previewSettings(), activity, cards: {
      '主卡': {id: 'card-main', purpose: '', text: initialText},
    }, host: {}});
    await page.addInitScript(installPreviewCardWrites);
    await page.addInitScript(installTaskPreviewFixture);
    await page.addInitScript(() => {
      const rawSubmit = window.Android.submitCardWrite;
      window.Android.submitCardWrite = raw => {
        const reply = rawSubmit(raw);
        const log = JSON.parse(sessionStorage.getItem('fixture.cardWrites') || '[]');
        log.push(JSON.parse(reply).status);
        sessionStorage.setItem('fixture.cardWrites', JSON.stringify(log));
        return reply;
      };
    });
    const read = () => page.evaluate(() => {
      const stored = JSON.parse(localStorage.getItem('reduction.card.draft.id:card-main') || 'null');
      const snapshot = JSON.parse(window.Android.cardEditorSnapshot('card-main'));
      const labels = [...document.querySelectorAll('#cardSaveState button')].map(button => button.textContent);
      const screen = document.getElementById('cardText').value;
      const state = ['看分歧', '用我的', '用卡库里的'].every(label => labels.includes(label)) ? 'Rejected'
        : screen === snapshot.content ? 'Clean' : 'Dirty';
      return {state, labels, writes: JSON.parse(sessionStorage.getItem('fixture.cardWrites') || '[]'),
        draft: stored?.text ?? null, rejected: stored?.rejected ?? null,
        screen, library: snapshot.content, revision: snapshot.revision};
    });
    const trace = [];
    const note = (event, state) => trace.push({event, state});
    const click = label => page.evaluate(text => {
      const button = [...document.querySelectorAll('#cardSaveState button')].find(item => item.textContent === text);
      if (!button) throw Error('missing button: ' + text + ' (have ' +
        [...document.querySelectorAll('#cardSaveState button')].map(item => item.textContent).join(',') + ')');
      button.click();
    }, label);

    await page.goto(preview.origin + '/?capture=1', {waitUntil: 'load'});
    await enterCard(page);
    await page.evaluate(value => {
      const input = document.getElementById('cardText');
      input.value = value;
      input.dispatchEvent(new Event('input', {bubbles: true}));
    }, draftText);
    note('CS01', (await read()).state);
    await page.evaluate(value => {
      // A second writer updates the same card during the 700 ms autosave window.
      const snapshot = JSON.parse(window.Android.cardEditorSnapshot('card-main'));
      const reply = JSON.parse(window.Android.submitCardWrite(JSON.stringify({
        operationId: crypto.randomUUID(), scope: snapshot.scope, revision: snapshot.revision,
        cardId: snapshot.cardId, action: 'save', content: value})));
      if (reply.status !== 'saved') throw Error('Other writer failed: ' + reply.status);
      window.Native.onCardsChanged(JSON.stringify({[snapshot.cardId]: reply.revision}));
    }, latestText);
    await page.waitForFunction(() => document.getElementById('cardSaveState').textContent.includes('这张卡在别处被改过'),
      null, {timeout: 5000});
    note('CS05', (await read()).state);
    await page.waitForFunction(() => document.querySelectorAll('#cardSaveState button').length === 3,
      null, {timeout: 5000});
    const before = await read();
    note('CS06', before.state);
    const labels = ['看分歧', '用我的', '用卡库里的'].sort();
    assert.equal(before.state, 'Rejected');
    assert.deepEqual(before.writes, ['saved', 'version_conflict']);
    assert.equal(before.rejected, 'version_conflict');
    assert.equal(before.draft, draftText);
    assert.equal(before.screen, draftText);
    assert.equal(before.library, latestText);
    assert.deepEqual(before.labels.slice().sort(), labels);

    for (let round = 0; round < 2; round++) {
      await page.reload();
      await enterCard(page);
      await page.waitForTimeout(900);
      const after = await read();
      note('CS10', after.state);
      assert.equal(after.state, 'Rejected', tag + ' reopen round ' + round + ': ' + JSON.stringify(after));
      assert.equal(after.draft, draftText, tag + ' reopen lost draft');
      assert.equal(after.screen, draftText, tag + ' reopen lost screen deletion');
      assert.equal(after.library, latestText, tag + ' reopen changed library');
      assert.equal(after.revision, before.revision, tag + ' reopen changed library revision');
      assert.equal(after.rejected, 'version_conflict');
      assert.deepEqual(after.labels.slice().sort(), labels, tag + ' reopen lost choices');
      assert.deepEqual(after.writes, before.writes, tag + ' reopen wrote to library');
    }

    await click('看分歧');
    await page.waitForFunction(() => document.querySelector('dialog[open]'), null, {timeout: 5000});
    const compared = await page.evaluate(() => document.querySelector('dialog[open]').textContent);
    assert(compared.includes(draftText) && compared.includes(latestText), 'compare dialog missed a side');
    await page.evaluate(() => document.querySelector('dialog[open] button').click());
    await page.waitForFunction(() => !document.querySelector('dialog[open]'));
    const afterCompare = await read();
    note('CS07', afterCompare.state);
    assert.equal(afterCompare.state, 'Rejected');
    assert.equal(afterCompare.draft, draftText);
    assert.equal(afterCompare.screen, draftText);
    assert.deepEqual(afterCompare.labels.slice().sort(), labels);

    if (tag === 'figure') {
      const writesBefore = afterCompare.writes.length;
      await click('用卡库里的');
      await page.waitForFunction(value => document.getElementById('cardText').value === value, latestText);
      const usedLibrary = await read();
      note('CS08', usedLibrary.state);
      assert.equal(usedLibrary.state, 'Clean');
      assert.equal(usedLibrary.screen, latestText);
      assert.equal(usedLibrary.library, latestText);
      assert.equal(usedLibrary.revision, before.revision);
      assert.equal(usedLibrary.draft, null);
      assert.equal(usedLibrary.writes.length, writesBefore);
      await page.evaluate(() => document.getElementById('cardEditor').dispatchEvent(
        new KeyboardEvent('keydown', {key: 'z', ctrlKey: true, bubbles: true, cancelable: true})));
      await page.waitForFunction(value => document.getElementById('cardText').value === value &&
        JSON.parse(window.Android.cardEditorSnapshot('card-main')).content === value, draftText, {timeout: 5000});
      const undone = await read();
      assert.equal(undone.state, 'Clean');
      assert.equal(undone.screen, draftText);
      assert.equal(undone.library, draftText);
      assert.equal(undone.draft, null);
      assert.equal(undone.writes.at(-1), 'saved');
    } else {
      const peerText = '<!doctype html><html><body><p>同伴重写甲</p><p>同伴重写乙</p></body></html>';
      await page.evaluate(peer => {
        const submit = window.Android.submitCardWrite;
        window.__peerUpdated = false;
        window.Android.submitCardWrite = raw => {
          const request = JSON.parse(raw);
          if (request.action === 'save' && !window.__peerUpdated) {
            window.__peerUpdated = true;
            const snapshot = JSON.parse(window.Android.cardEditorSnapshot('card-main'));
            const reply = JSON.parse(submit(JSON.stringify({operationId: crypto.randomUUID(),
              scope: snapshot.scope, revision: snapshot.revision, cardId: snapshot.cardId,
              action: 'save', content: peer})));
            if (reply.status !== 'saved') throw Error('Peer update failed: ' + reply.status);
            window.Native.onCardsChanged(JSON.stringify({[snapshot.cardId]: reply.revision}));
          }
          return submit(raw);
        };
      }, peerText);
      const writesBefore = afterCompare.writes.length;
      await click('用我的');
      await page.waitForFunction(count =>
        JSON.parse(sessionStorage.getItem('fixture.cardWrites') || '[]').length >= count,
      writesBefore + 2, {timeout: 5000});
      const conflicted = await read();
      assert.equal(conflicted.state, 'Rejected');
      assert.equal(conflicted.draft, draftText);
      assert.equal(conflicted.screen, draftText);
      assert.equal(conflicted.library, peerText);
      assert.equal(conflicted.rejected, 'version_conflict');
      assert.deepEqual(conflicted.writes.slice(writesBefore), ['saved', 'version_conflict']);
      assert.deepEqual(conflicted.labels.slice().sort(), labels);
      await click('用我的');
      await page.waitForFunction(value => document.getElementById('cardText').value === value &&
        JSON.parse(window.Android.cardEditorSnapshot('card-main')).content === value, draftText, {timeout: 5000});
      const usedMine = await read();
      note('CS09', usedMine.state);
      assert.equal(usedMine.state, 'Clean');
      assert.equal(usedMine.screen, draftText);
      assert.equal(usedMine.library, draftText);
      assert.equal(usedMine.draft, null);
      assert.equal(usedMine.rejected, null);
      assert.equal(usedMine.writes.at(-1), 'saved');
    }
    assert.deepEqual(page.previewErrors, []);
    await page.close();
    reopenTraces.push(trace);
    reopenedCases.push({tag, before, trace});
  }

  // Adding a picture saves it with a receipt; reopening keeps that saved body and no draft.
  const imagePage = await preview.newPage();
  await imagePage.setViewportSize({width: 1120, height: 900});
  const imageInitial = '<!doctype html><html><body><p>baseline</p></body></html>';
  const imageDraft = '<!doctype html><html><body><p>baseline</p>' +
    '<figure><svg width="48" height="24"><rect width="48" height="24"></rect></svg><figcaption>新图</figcaption></figure>' +
    '</body></html>';
  await imagePage.addInitScript(baseHost, {settings: previewSettings(), activity, cards: {
    '主卡': {id: 'card-main', purpose: '', text: imageInitial},
  }, host: {}});
  await imagePage.addInitScript(installPreviewCardWrites);
  await imagePage.addInitScript(installTaskPreviewFixture);
  await imagePage.addInitScript(() => {
    const rawSubmit = window.Android.submitCardWrite;
    window.__imageWrites = [];
    window.Android.submitCardWrite = raw => {
      const request = JSON.parse(raw), reply = rawSubmit(raw), receipt = JSON.parse(reply);
      window.__imageWrites.push({action: request.action, content: request.content,
        status: receipt.status, revision: receipt.revision});
      return reply;
    };
  });
  await imagePage.goto(preview.origin + '/?capture=1', {waitUntil: 'load'});
  await enterCard(imagePage);
  await imagePage.evaluate(value => {
    const input = document.getElementById('cardText');
    input.value = value;
    input.dispatchEvent(new Event('input', {bubbles: true}));
  }, imageDraft);
  await imagePage.waitForFunction(value => JSON.parse(window.Android.cardEditorSnapshot('card-main')).content === value &&
    window.__imageWrites.length === 1, imageDraft, {timeout: 5000});
  const imageSaved = await imagePage.evaluate(() => ({
    writes: window.__imageWrites,
    snapshot: JSON.parse(window.Android.cardEditorSnapshot('card-main')),
    draft: localStorage.getItem('reduction.card.draft.id:card-main'),
    screen: document.getElementById('cardText').value,
    labels: [...document.querySelectorAll('#cardSaveState button')].map(button => button.textContent),
  }));
  assert.equal(imageSaved.writes[0].action, 'save');
  assert.equal(imageSaved.writes[0].status, 'saved');
  assert.equal(imageSaved.writes[0].content, imageDraft);
  assert.equal(imageSaved.writes[0].revision, imageSaved.snapshot.revision);
  assert.equal(imageSaved.snapshot.content, imageDraft);
  assert.equal(imageSaved.screen, imageDraft);
  assert.equal(imageSaved.draft, null);
  assert.deepEqual(imageSaved.labels, []);
  await imagePage.reload();
  await enterCard(imagePage);
  await imagePage.waitForTimeout(900);
  const imageReopened = await imagePage.evaluate(() => ({
    writes: window.__imageWrites.length,
    screen: document.getElementById('cardText').value,
    library: JSON.parse(window.Android.cardEditorSnapshot('card-main')).content,
    draft: localStorage.getItem('reduction.card.draft.id:card-main'),
    labels: [...document.querySelectorAll('#cardSaveState button')].map(button => button.textContent),
  }));
  assert.equal(imageReopened.library, imageDraft);
  assert.equal(imageReopened.screen, imageDraft);
  assert.equal(imageReopened.draft, null);
  assert.equal(imageReopened.writes, 0);
  assert.deepEqual(imageReopened.labels, []);
  assert.deepEqual(imagePage.previewErrors, []);
  await imagePage.close();

  // Typing state machine: composition defers autosave without rebuilding, an external change
  // during composition only prompts, and own save receipts update only the baseline revision.
  const pause = ms => new Promise(resolve => setTimeout(resolve, ms));
  const typingInitial = '<!doctype html><html><body>' +
    '<p><span style="white-space-collapse: preserve;">在过去的几天里，<strong>第一点</strong>，目前看来：<strong>第二点</strong>。尽管这样，还是继续写。</span></p>' +
    '<p>第二段内容</p></body></html>';
  const focusTypingText = (page, needle, offset = 0) => page.evaluate(({needle, offset}) => {
    const frame = document.querySelector('#cardLivePreview iframe');
    const doc = frame.contentDocument;
    window.__frame = frame;
    const walker = doc.createTreeWalker(doc.body, NodeFilter.SHOW_TEXT);
    let node;
    while (walker.nextNode()) if (walker.currentNode.data.includes(needle)) { node = walker.currentNode; break; }
    if (!node) throw Error('typing text not found: ' + needle);
    const range = doc.createRange();
    range.setStart(node, node.data.indexOf(needle) + offset);
    range.collapse(true);
    const selection = doc.getSelection();
    doc.body.focus();
    selection.removeAllRanges();
    selection.addRange(range);
  }, {needle, offset});
  const installTypingHost = () => {
    window.__trace = [];
    window.__note = (event, state) => window.__trace.push({event, state});
    window.__composing = false;
    window.__saving = false;
    window.__writes = [];
    window.__stateOf = () => {
      const labels = [...document.querySelectorAll('#cardSaveState button')].map(button => button.textContent);
      if (['看分歧', '用我的', '用卡库里的'].every(label => labels.includes(label))) return 'Rejected';
      if (window.__saving) return 'Saving';
      if (window.__composing) return 'Composing';
      return document.getElementById('cardText').value === window.__cards['主卡'].text ? 'Clean' : 'Dirty';
    };
    const rawSubmit = window.__rawSubmit = window.Android.submitCardWrite;
    window.Android.submitCardWrite = raw => {
      const request = JSON.parse(raw);
      window.__writes.push(request);
      if (request.action === 'save') {
        window.__saving = true;
        window.__note('CS16', window.__stateOf());
      }
      if (window.__duringSubmit) window.__duringSubmit();
      const reply = rawSubmit(raw);
      window.__saving = false;
      const receipt = JSON.parse(reply);
      if (receipt.status === 'saved' || receipt.status === 'created') {
        const id = receipt.cardId, revision = receipt.revision;
        setTimeout(() => window.Native.onCardsChanged(JSON.stringify({[id]: revision})), 0);
      }
      return reply;
    };
  };

  const typingPage = await preview.newPage();
  await typingPage.setViewportSize({width: 1120, height: 900});
  await typingPage.addInitScript(baseHost, {settings: previewSettings(), activity, cards: {
    '主卡': {id: 'card-main', purpose: '', text: typingInitial},
  }, host: {}});
  await typingPage.addInitScript(installPreviewCardWrites);
  await typingPage.addInitScript(installTaskPreviewFixture);
  await typingPage.addInitScript(installTypingHost);
  await typingPage.goto(preview.origin + '/?capture=1', {waitUntil: 'load'});
  await enterCard(typingPage);
  const typingCdp = await typingPage.context().newCDPSession(typingPage);
  const noteTyping = event => typingPage.evaluate(event => window.__note(event, window.__stateOf()), event);
  await focusTypingText(typingPage, '目前看来');
  await typingCdp.send('Input.imeSetComposition', {text: 'kaishi', selectionStart: 6, selectionEnd: 6});
  await typingPage.evaluate(() => { window.__composing = true; });
  await noteTyping('CS11');
  await typingCdp.send('Input.insertText', {text: '始'});
  await typingPage.evaluate(() => { window.__composing = false; });
  await noteTyping('CS14');
  await typingPage.waitForFunction(() => window.__cards['主卡'].text.includes('始') &&
    document.getElementById('cardSaveState').textContent.includes('已自动保存'), null, {timeout: 5000});
  await noteTyping('CS17');
  await typingCdp.send('Input.insertText', {text: '甲'});
  await noteTyping('CS01');
  await pause(250);
  const writesBeforeDeferred = await typingPage.evaluate(() => window.__writes.length);
  await typingCdp.send('Input.imeSetComposition', {text: 'jia', selectionStart: 3, selectionEnd: 3});
  await typingPage.evaluate(() => { window.__composing = true; });
  await noteTyping('CS12');
  await pause(600);
  await noteTyping('CS13');
  assert.equal(await typingPage.evaluate(() => window.__writes.length), writesBeforeDeferred,
    'autosave ran while composing');
  await typingCdp.send('Input.insertText', {text: '加'});
  await typingPage.evaluate(() => { window.__composing = false; });
  await noteTyping('CS14');
  await typingPage.waitForFunction(() => window.__cards['主卡'].text.includes('甲加') &&
    document.getElementById('cardSaveState').textContent.includes('已自动保存'), null, {timeout: 5000});
  await noteTyping('CS17');
  await focusTypingText(typingPage, '目前看来');
  await typingCdp.send('Input.imeSetComposition', {text: 'wai', selectionStart: 3, selectionEnd: 3});
  await typingPage.evaluate(() => { window.__composing = true; });
  await noteTyping('CS11');
  const beforeExternal = await typingPage.evaluate(() => ({
    frameSame: document.querySelector('#cardLivePreview iframe') === window.__frame,
    source: document.getElementById('cardText').value,
  }));
  await typingPage.evaluate(() => {
    const snapshot = JSON.parse(window.Android.cardEditorSnapshot('card-main'));
    const reply = JSON.parse(window.__rawSubmit(JSON.stringify({scope: snapshot.scope, operationId: crypto.randomUUID(),
      action: 'save', cardId: snapshot.cardId, revision: snapshot.revision,
      content: '<!doctype html><html><body><p>整卡重写甲</p><p>整卡重写乙</p></body></html>'})));
    if (reply.status !== 'saved') throw Error('external edit failed: ' + reply.status);
    window.Native.onCardsChanged(JSON.stringify({[snapshot.cardId]: reply.revision}));
  });
  await typingPage.waitForFunction(() => document.getElementById('cardSaveState').textContent.includes('这张卡在别处被改过'),
    null, {timeout: 5000});
  const afterExternal = await typingPage.evaluate(() => ({
    frameSame: document.querySelector('#cardLivePreview iframe') === window.__frame,
    source: document.getElementById('cardText').value,
    composing: window.__composing,
    trace: window.__trace,
  }));
  assert.equal(afterExternal.frameSame, true, 'external change rebuilt the frame during composition');
  assert.equal(afterExternal.source, beforeExternal.source, 'external change rewrote the editor during composition');
  await noteTyping('CS15');
  await typingCdp.send('Input.insertText', {text: '外'});
  await typingPage.evaluate(() => { window.__composing = false; });
  await noteTyping('CS14');
  await typingPage.waitForFunction(() => [...document.querySelectorAll('#cardSaveState button')]
    .some(button => button.textContent === '用卡库里的'), null, {timeout: 5000});
  await noteTyping('CS19');
  const typingTrace = await typingPage.evaluate(() => window.__trace.slice());
  assert.deepEqual(typingPage.previewErrors, []);
  await typingCdp.detach();
  await typingPage.close();

  // A later edit made while the save request is in flight stays in the draft and is saved next.
  const laterPage = await preview.newPage();
  await laterPage.setViewportSize({width: 1120, height: 900});
  await laterPage.addInitScript(baseHost, {settings: previewSettings(), activity, cards: {
    '主卡': {id: 'card-main', purpose: '', text: '<!doctype html><html><body><p><span>原文</span></p></body></html>'},
  }, host: {}});
  await laterPage.addInitScript(installPreviewCardWrites);
  await laterPage.addInitScript(installTaskPreviewFixture);
  await laterPage.addInitScript(installTypingHost);
  await laterPage.addInitScript(() => {
    window.__duringSubmit = () => {
      window.__duringSubmit = null;
      const doc = document.querySelector('#cardLivePreview iframe').contentDocument;
      const walker = doc.createTreeWalker(doc.body, NodeFilter.SHOW_TEXT);
      let node;
      while (walker.nextNode()) if (walker.currentNode.data.includes('原文')) { node = walker.currentNode; break; }
      if (!node) throw Error('later edit text missing');
      node.data = node.data.replace('原文', '原文后');
      const range = doc.createRange();
      range.setStart(node, 3);
      range.collapse(true);
      const selection = doc.getSelection();
      selection.removeAllRanges();
      selection.addRange(range);
      node.parentElement.dispatchEvent(new doc.defaultView.InputEvent('input', {bubbles: true, inputType: 'insertText', data: '后'}));
    };
  });
  await laterPage.goto(preview.origin + '/?capture=1', {waitUntil: 'load'});
  await enterCard(laterPage);
  const laterCdp = await laterPage.context().newCDPSession(laterPage);
  const noteLater = event => laterPage.evaluate(event => window.__note(event, window.__stateOf()), event);
  await focusTypingText(laterPage, '原文', 2);
  await laterCdp.send('Input.insertText', {text: '先'});
  await noteLater('CS01');
  await laterPage.waitForFunction(() => window.__writes.length >= 1 &&
    document.getElementById('cardSaveState').textContent.includes('上次已保存'), null, {timeout: 5000});
  await noteLater('CS18');
  await laterPage.waitForFunction(() => window.__writes.length >= 2 &&
    window.__cards['主卡'].text.includes('原文后先') &&
    document.getElementById('cardSaveState').textContent.includes('已自动保存'), null, {timeout: 5000});
  await noteLater('CS17');
  const laterTrace = await laterPage.evaluate(() => window.__trace.slice());
  const laterFinal = await laterPage.evaluate(() => ({
    screen: document.getElementById('cardText').value,
    library: window.__cards['主卡'].text,
    frameSame: document.querySelector('#cardLivePreview iframe') === window.__frame,
  }));
  assert.equal(laterFinal.frameSame, true, 'save receipt replaced the editor frame');
  assert(laterFinal.screen.includes('原文后先') && laterFinal.library.includes('原文后先'));
  assert.deepEqual(laterPage.previewErrors, []);
  await laterCdp.detach();
  await laterPage.close();

  // CS20 / CS21 / CS22: a post-save text check catches a broken screen-to-source mapping,
  // rebuilds once from the screen and saves again; a second mismatch keeps the draft and stops.
  const divergenceInitial = '<!doctype html><html><body><p>第一段文字</p><p>第二段文字</p><p>第三段文字</p></body></html>';
  async function divergencePage(persist) {
    const page = await preview.newPage();
    await page.setViewportSize({width: 1120, height: 900});
    await page.addInitScript(baseHost, {settings: previewSettings(), activity, cards: {
      '主卡': {id: 'card-main', purpose: '', text: divergenceInitial},
    }, host: {}});
    await page.addInitScript(installPreviewCardWrites);
    await page.addInitScript(installTaskPreviewFixture);
    await page.addInitScript(persist => {
      window.__trace = [];
      window.__writes = [];
      window.__saving = false;
      window.__verifying = false;
      window.__note = (event, state) => window.__trace.push({event, state});
      window.__stateOf = () => {
        if (window.__verifying) return 'Verifying';
        if (window.__saving) return 'Saving';
        return document.getElementById('cardText').value === window.__cards['主卡'].text ? 'Clean' : 'Dirty';
      };
      const rawSubmit = window.__rawSubmit = window.Android.submitCardWrite;
      let calls = 0;
      window.Android.submitCardWrite = raw => {
        const request = JSON.parse(raw);
        if (request.action === 'save') {
          window.__writes.push(request);
          if (calls === 0) { window.__saving = true; window.__note('CS16', window.__stateOf()); }
          else if (calls === 1) { window.__saving = false; window.__verifying = true; window.__note('CS20', window.__stateOf()); }
          calls++;
        }
        const reply = rawSubmit(raw);
        const doc = document.querySelector('#cardLivePreview iframe')?.contentDocument;
        const paragraph = doc?.querySelector('p');
        if (paragraph && (persist || calls === 1)) paragraph.textContent += '漂' + (calls - 1);
        window.__saving = false;
        return reply;
      };
    }, persist);
    await page.goto(preview.origin + '/?capture=1', {waitUntil: 'load'});
    await enterCard(page);
    const cdp = await page.context().newCDPSession(page);
    const note = event => page.evaluate(event => window.__note(event, window.__stateOf()), event);
    await focusTypingText(page, '第一段文字', 0);
    await cdp.send('Input.insertText', {text: '改'});
    await note('CS01');
    return {page, cdp, note};
  }
  const divergenceTrace = [];
  {
    const {page, cdp, note} = await divergencePage(false);
    await page.waitForFunction(() => window.__cards['主卡'].text.includes('漂0') &&
      document.getElementById('cardSaveState').textContent.includes('已自动保存'), null, {timeout: 5000});
    await page.evaluate(() => { window.__verifying = false; });
    await note('CS21');
    divergenceTrace.push(...await page.evaluate(() => window.__trace.slice()));
    assert.deepEqual(page.previewErrors, []);
    await cdp.detach();
    await page.close();
  }
  {
    const {page, cdp, note} = await divergencePage(true);
    await page.waitForFunction(() =>
      document.getElementById('cardSaveState').textContent.includes('有内容没存上，草稿已保留'), null, {timeout: 5000});
    await page.evaluate(() => { window.__verifying = false; });
    await note('CS22');
    assert.equal(await page.evaluate(() => window.__writes.length), 2, 'still-divergent card kept retrying');
    assert.equal(await page.evaluate(() => JSON.parse(localStorage.getItem('reduction.card.draft.id:card-main')).text.includes('漂1')), true);
    divergenceTrace.push(...await page.evaluate(() => window.__trace.slice()));
    assert.deepEqual(page.previewErrors, []);
    await cdp.detach();
    await page.close();
  }

  const spec = new URL('../../../../../docs/plugin/standard/cards/card-page-mode.md', import.meta.url);
  const labels = {
    CS01: '用户改字或点撤销', CS02: '保存成功并更新基线', CS03: '收到自己保存的回声，丢弃',
    CS04: '别处改动且本机无稿，换成新正文和新基线', CS05: '别处改动但本机有稿，只提示不动字',
    CS06: '保存因基线不符被拒绝', CS07: '点看分歧', CS08: '点用卡库里的，旧稿进撤销栈',
    CS09: '点用我的并保存成功', CS10: '冲突中重新打开，仍在冲突',
    CS11: '开始拼音组词', CS12: '已有改动时开始拼音组词',
    CS13: '组词中自动保存延后且不重画', CS14: '组词提交为新草稿',
    CS15: '组词中别处改动只提示不换字', CS16: '发出带基线版本的保存',
    CS17: '自己的保存回执按版本更新基线且不重写编辑区',
    CS18: '保存回执回来前又有输入，保留新草稿', CS19: '保存被拒且草稿保留',
    CS20: '保存成功后核对发现屏幕文字与卡库正文不同',
    CS21: '从屏幕全量重建源文并重存成功',
    CS22: '重存后仍不一致，保留草稿并停止重试',
    CS23: '用户正在输入时卡库改了别的块，悄悄合入并留标记',
  };
  const {machine, location} = await readDocumentedMachine(spec, {section: '卡片正文和版本', labels});
  const covered = machine.verifyCoverage([main.trace, ...reopenTraces, typingTrace, laterTrace, divergenceTrace]);
  assert.deepEqual(covered.sort(), Object.keys(labels).sort());
  assert.throws(() => machine.verifyTrace([{event: 'CS06', state: 'Clean'}]), /CS06/);
  assert.throws(() => machine.verifyTrace([{event: 'CS01', state: 'Dirty'},
    {event: 'CS06', state: 'Rejected'}, {event: 'CS10', state: 'Clean'}]), /CS10/);
  assert.throws(() => machine.verifyTrace([{event: 'CS11', state: 'Dirty'}]), /CS11/);
  assert.throws(() => machine.verifyTrace([{event: 'CS23', state: 'Dirty'}]), /CS23/);
  assert.throws(() => machine.verifyTrace([{event: 'CS01', state: 'Dirty'},
    {event: 'CS12', state: 'Composing'}, {event: 'CS13', state: 'Dirty'}]), /CS13/);
  assert.throws(() => machine.verifyTrace([{event: 'CS20', state: 'Clean'}]), /CS20/);
  assert.throws(() => machine.verifyTrace([{event: 'CS01', state: 'Dirty'},
    {event: 'CS16', state: 'Saving'}, {event: 'CS20', state: 'Verifying'},
    {event: 'CS22', state: 'Clean'}]), /CS22/);
  report.negativeControl = {event: 'CS06', observed: 'Clean', detected: true,
    reopen: {event: 'CS10', observed: 'Clean', detected: true},
    composition: {event: 'CS13', observed: 'Dirty', detected: true},
    activeInput: {event: 'CS23', observed: 'Dirty', detected: true},
    divergence: {event: 'CS20', observed: 'Clean', detected: true},
    stillDiverged: {event: 'CS22', observed: 'Clean', detected: true}};
  report.edges = covered;
  report.scenarios.push({
    name: 'continuous-edit-notifications-and-rejection', ...main,
    trace: undefined,
  });
  for (const item of reopenedCases) report.scenarios.push({name: 'conflict-reopen-' + item.tag, ...item});
  report.scenarios.push({name: 'image-save-receipt-reopen', imageDraft,
    writes: imageSaved.writes, draft: imageSaved.draft, reopened: imageReopened});
  report.scenarios.push({name: 'typing-composition-and-receipt', trace: typingTrace});
  report.scenarios.push({name: 'later-edit-during-save', trace: laterTrace});
  report.scenarios.push({name: 'divergence-check-and-still-diverged', trace: divergenceTrace});
  console.log('card one truth: ' + JSON.stringify({
    writes: main.writeCount, versions: main.committedVersions,
    snapshotFailures: main.snapshotFailures, snapshotCalls: main.snapshotCalls,
    edges: covered.sort(), location: location('CS06')
  }));
  assert.deepEqual(page.previewErrors, []);
  await page.close();

  // Continuous inline editing: IME composition, caret/selection and scroll survive an autosave
  // and its echo; the live preview frame is not rebuilt. Inline image captions use the same
  // revisioned write path as typed edits.
  const editPage = await preview.newPage();
  await editPage.setViewportSize({width: 1050, height: 760});
  const paragraph = i => '<p>填充段落 ' + i + '：' + '用于滚动位置和编辑连续性检查的正文。'.repeat(3) + '</p>';
  const editInitial = '<!doctype html><html><body>' +
    '<figure><svg width="48" height="24"><rect width="48" height="24"></rect></svg></figure>' +
    Array.from({length: 16}, (_, i) => paragraph(i)).join('') +
    '<p>原文</p>' +
    Array.from({length: 16}, (_, i) => paragraph(i + 16)).join('') + '</body></html>';
  await editPage.addInitScript(baseHost, {settings: previewSettings(), activity, cards: {
    '编辑卡': {id: 'card-edit', purpose: '', text: editInitial},
  }, host: {}});
  await editPage.addInitScript(installPreviewCardWrites);
  await editPage.addInitScript(installTaskPreviewFixture);
  await editPage.addInitScript(() => {
    const rawSubmit = window.Android.submitCardWrite;
    window.__edits = [];
    window.Android.submitCardWrite = raw => {
      const request = JSON.parse(raw);
      const reply = rawSubmit(raw);
      const receipt = JSON.parse(reply);
      window.__edits.push({revision: request.revision, status: receipt.status,
        replyRevision: receipt.revision, content: request.content});
      return reply;
    };
  });
  await editPage.goto(preview.origin + '/?capture=1', {waitUntil: 'load'});
  await editPage.waitForSelector('#splash', {state: 'hidden', timeout: 15000});
  await editPage.evaluate(async () => {
    const cards = await import('/js/features/cards/cards.js');
    cards.openDocument({kind: 'card', name: 'card-edit'});
    cards.editCard();
  });
  await editPage.waitForFunction(() => document.querySelector('#cardLivePreview iframe')?.boundForEditing === true);
  const cdp = await editPage.context().newCDPSession(editPage);
  const beforeInline = await editPage.evaluate(() => {
    const frame = document.querySelector('#cardLivePreview iframe');
    window.__liveFrame = frame;
    const doc = frame.contentDocument;
    const field = [...doc.querySelectorAll('[data-reduction-field]')].find(el => el.textContent === '原文');
    doc.body.focus();
    const range = doc.createRange();
    range.selectNodeContents(field);
    const selection = doc.getSelection();
    selection.removeAllRanges();
    selection.addRange(range);
    doc.scrollingElement.scrollTop = 900;
    return {scroll: doc.scrollingElement.scrollTop, text: field.textContent, library: window.__cards['编辑卡'].text};
  });
  await cdp.send('Input.imeSetComposition', {text: 'zhong', selectionStart: 5, selectionEnd: 5});
  const duringComposition = await editPage.evaluate(libraryBaseline => {
    const frame = document.querySelector('#cardLivePreview iframe');
    const doc = frame.contentDocument;
    return {sameFrame: frame === window.__liveFrame,
      composing: [...doc.querySelectorAll('[data-reduction-field]')].some(el => el.textContent.length > 0),
      libraryUnchanged: window.__cards['编辑卡'].text === libraryBaseline};
  }, beforeInline.library);
  assert.equal(duringComposition.sameFrame, true);
  assert.equal(duringComposition.libraryUnchanged, true, 'composition must not save before it commits');
  await cdp.send('Input.insertText', {text: '中文修改'});
  await editPage.waitForFunction(() => window.__cards['编辑卡'].text.includes('中文修改'));
  const afterInline = await editPage.evaluate(() => {
    const frame = document.querySelector('#cardLivePreview iframe');
    const doc = frame.contentDocument;
    const fields = [...doc.querySelectorAll('[data-reduction-field]')];
    const field = fields.find(el => el.textContent.includes('中文修改')) || fields[0];
    const selection = doc.getSelection();
    return {frameSame: frame === window.__liveFrame,
      scroll: doc.scrollingElement.scrollTop,
      selectionInTarget: Boolean(selection.anchorNode && field.contains(selection.anchorNode)),
      anchorOffset: selection.anchorOffset,
      selectionText: selection.toString(),
      previewText: field.textContent,
      sourceText: document.getElementById('cardText').value};
  });
  const savedRevision = await editPage.evaluate(() =>
    window.__edits.filter(row => row.status === 'saved').at(-1).replyRevision);
  await editPage.evaluate(revision => {
    window.Native.onCardsChanged(JSON.stringify({'card-edit': revision}));
    window.Native.onCardsChanged(JSON.stringify({'card-edit': revision}));
  }, savedRevision);
  await editPage.waitForTimeout(160);
  const afterEcho = await editPage.evaluate(() => {
    const frame = document.querySelector('#cardLivePreview iframe');
    const doc = frame.contentDocument;
    const fields = [...doc.querySelectorAll('[data-reduction-field]')];
    const field = fields.find(el => el.textContent.includes('中文修改')) || fields[0];
    const selection = doc.getSelection();
    return {frameSame: frame === window.__liveFrame,
      scroll: doc.scrollingElement.scrollTop,
      selectionInTarget: Boolean(selection.anchorNode && field.contains(selection.anchorNode)),
      anchorOffset: selection.anchorOffset,
      selectionText: selection.toString(),
      previewText: field.textContent,
      sourceText: document.getElementById('cardText').value};
  });
  assert.equal(afterInline.frameSame, true);
  assert.equal(afterInline.previewText, '中文修改');
  assert.equal(afterInline.selectionInTarget, true);
  assert.equal(afterInline.sourceText.includes('中文修改'), true);
  assert.equal(afterEcho.frameSame, true, 'save echo rebuilt the live preview');
  assert.equal(afterEcho.scroll, afterInline.scroll, 'save echo changed the reading position');
  assert.equal(afterEcho.selectionInTarget, true, 'save echo moved the caret out of the edited text');
  assert.equal(afterEcho.anchorOffset, afterInline.anchorOffset, 'save echo moved the caret');
  assert.equal(afterEcho.previewText, '中文修改');
  assert.equal(afterEcho.scroll > 0, true, 'fixture did not scroll');
  // Inline picture edit (image-edit.js): selecting and deleting the authored picture uses
  // the same revisioned write path as typed edits.
  await editPage.evaluate(() => {
    const frame = document.querySelector('#cardLivePreview iframe');
    const doc = frame.contentDocument;
    const svg = doc.querySelector('figure svg');
    svg.dispatchEvent(new doc.defaultView.MouseEvent('click', {bubbles: true}));
    svg.setAttribute('tabindex', '-1');
    svg.focus();
    svg.dispatchEvent(new doc.defaultView.KeyboardEvent('keydown', {key: 'Delete', bubbles: true, cancelable: true}));
  });
  await editPage.waitForFunction(() => !window.__cards['编辑卡'].text.includes('<svg'));
  const pictureWrites = await editPage.evaluate(() => window.__edits.filter(row => row.status === 'saved'));
  assert(pictureWrites.length >= 2, 'inline picture edit did not save');
  assert.equal(pictureWrites.at(-1).content.includes('<svg'), false);
  assert(/^[0-9a-f]{64}$/.test(pictureWrites.at(-1).revision), 'inline picture edit did not send its baseline revision');
  assert.equal(pictureWrites.at(-1).revision, pictureWrites.at(-2).replyRevision,
    'inline picture edit did not use the latest receipt revision');
  assert.deepEqual(editPage.previewErrors, []);
  await cdp.detach();
  await editPage.close();

  // The phone projects attachments in its versioned read snapshot, uses the same page code, and
  // still edits and writes the raw source with one baseline revision.
  const phonePage = await preview.newPage();
  await phonePage.setViewportSize({width: 420, height: 860});
  await phonePage.addInitScript(baseHost, {settings: previewSettings(), activity, cards: {
    '手机卡': {id: 'phone-card', purpose: '', text: '<!doctype html><html><body><p>原始正文</p></body></html>'},
  }, host: {}});
  await phonePage.addInitScript(() => {
    window.__phoneReads = 0;
    window.Android.readCardForPhone = id => {
      window.__phoneReads++;
      const raw = window.Android.cardEditorSnapshot(id);
      if (!raw) return '';
      const snapshot = JSON.parse(raw);
      snapshot.display = snapshot.content.replace('原始正文', '手机排版').replace('手机保存', '手机排版');
      return JSON.stringify(snapshot);
    };
    window.__phoneExternalEdit = (id, from, to) => {
      const snapshot = JSON.parse(window.Android.cardEditorSnapshot(id));
      const content = snapshot.content.replace(from, to);
      if (content === snapshot.content) throw Error('phone external edit changed nothing');
      const receipt = JSON.parse(window.Android.submitCardWrite(JSON.stringify({
        scope: snapshot.scope, operationId: crypto.randomUUID(), action: 'save',
        cardId: id, revision: snapshot.revision, content,
      })));
      if (receipt.status !== 'saved') throw Error('phone external edit rejected: ' + receipt.status);
      window.Native.onCardsChanged(JSON.stringify({[id]: receipt.revision}));
      return receipt;
    };
  });
  await phonePage.addInitScript(installPreviewCardWrites);
  await phonePage.addInitScript(installTaskPreviewFixture);
  await phonePage.goto(preview.origin + '/?capture=1', {waitUntil: 'load'});
  await phonePage.waitForSelector('#splash', {state: 'hidden', timeout: 15000});
  await phonePage.evaluate(async () => {
    const cards = await import('/js/features/cards/cards.js');
    cards.openDocument({kind: 'card', name: 'phone-card'});
  });
  await phonePage.waitForFunction(() =>
    document.querySelector('#cardBody iframe')?.contentDocument?.body?.textContent.includes('手机排版'));
  const phoneReadsAfterOpen = await phonePage.evaluate(() => window.__phoneReads);
  assert.equal(phoneReadsAfterOpen, 1, 'phone read view did not use the versioned projection once');
  await phonePage.evaluate(async () => {
    const cards = await import('/js/features/cards/cards.js');
    cards.editCard();
  });
  await phonePage.waitForFunction(() => !document.getElementById('cardEditor').classList.contains('hidden'));
  const rawEditor = await phonePage.evaluate(() => ({
    raw: document.getElementById('cardText').value,
    reads: window.__phoneReads,
  }));
  assert.equal(rawEditor.raw.includes('原始正文'), true, 'phone editor did not receive the raw source');
  await phonePage.evaluate(() => {
    const text = document.getElementById('cardText');
    text.value = text.value.replace('原始正文', '手机保存');
    text.dispatchEvent(new Event('input', {bubbles: true}));
  });
  await phonePage.waitForFunction(() => window.__cards['手机卡'].text.includes('手机保存'));
  await phonePage.evaluate(async () => {
    const cards = await import('/js/features/cards/cards.js');
    cards.back();
    cards.openDocument({kind: 'card', name: 'phone-card'});
  });
  await phonePage.waitForFunction(() =>
    document.querySelector('#cardBody iframe')?.contentDocument?.body?.textContent.includes('手机排版'));
  assert.equal(await phonePage.evaluate(() => window.__cards['手机卡'].text.includes('手机保存')), true);
  assert.equal((await phonePage.evaluate(() => window.__phoneReads)) > phoneReadsAfterOpen, true,
    'phone read view did not reload its versioned projection after saving');

  // While the card is being edited, opening the same card side by side reads its presentation
  // for that view; that read must never become the editor body, baseline or library write.
  await phonePage.evaluate(async () => {
    const cards = await import('/js/features/cards/cards.js');
    cards.editCard();
  });
  await phonePage.waitForFunction(() => !document.getElementById('cardEditor').classList.contains('hidden'));
  assert.equal((await phonePage.evaluate(() => document.getElementById('cardText').value)).includes('手机保存'), true,
    'phone editor did not start from the raw saved source');
  const readsBeforeSideBySide = await phonePage.evaluate(() => window.__phoneReads);
  await phonePage.evaluate(() => document.getElementById('compareCards').click());
  await phonePage.waitForFunction(reads => window.__phoneReads > reads &&
    document.getElementById('cardWorkspace').open, readsBeforeSideBySide);
  await phonePage.evaluate(() => window.__phoneExternalEdit('phone-card', '手机保存', '手机保存 助手'));
  await phonePage.waitForFunction(() => document.getElementById('cardText').value.includes('助手'));
  await phonePage.evaluate(() => {
    const text = document.getElementById('cardText');
    text.value = text.value.replace('助手', '用户续写');
    text.dispatchEvent(new Event('input', {bubbles: true}));
  });
  await phonePage.waitForFunction(() => window.__cards['手机卡'].text.includes('用户续写'));
  const sideBySideSaved = await phonePage.evaluate(() => window.__cards['手机卡'].text);
  assert.equal(sideBySideSaved,
    '<!doctype html><html><body><p>手机保存 用户续写</p></body></html>',
    'phone edit saved presentation content into the library: ' + sideBySideSaved);

  // The undo notice over an external change must keep and write back the raw previous body.
  await phonePage.evaluate(async () => {
    document.getElementById('cardWorkspace').close();
    const cards = await import('/js/features/cards/cards.js');
    cards.back();
    cards.openDocument({kind: 'card', name: 'phone-card'});
  });
  await phonePage.waitForFunction(() =>
    document.querySelector('#cardBody iframe')?.contentDocument?.body?.textContent.includes('手机排版 用户续写'));
  const beforeExternalUndo = await phonePage.evaluate(() => window.__cards['手机卡'].text);
  await phonePage.evaluate(() => window.__phoneExternalEdit('phone-card', '用户续写', '助手新改动'));
  await phonePage.waitForFunction(() => {
    const doc = document.querySelector('#cardBody iframe')?.contentDocument;
    return Boolean(doc?.body?.textContent.includes('手机排版 助手新改动')) &&
      Boolean(doc.querySelector('.card-edit-undo'));
  });
  await phonePage.evaluate(() =>
    document.querySelector('#cardBody iframe').contentDocument.querySelector('.card-edit-undo').click());
  await phonePage.waitForFunction(() => !window.__cards['手机卡'].text.includes('助手新改动'));
  const afterUndo = await phonePage.evaluate(() => window.__cards['手机卡'].text);
  assert.equal(afterUndo, beforeExternalUndo,
    'phone undo wrote presentation content back to the library: ' + afterUndo);

  // A rejected save's "看分歧" comparison shows raw bodies on both sides.
  await phonePage.evaluate(async () => {
    const cards = await import('/js/features/cards/cards.js');
    cards.editCard();
  });
  await phonePage.waitForFunction(() => !document.getElementById('cardEditor').classList.contains('hidden'));
  await phonePage.evaluate(() => {
    const text = document.getElementById('cardText');
    text.value = text.value.replace('用户续写', '我的草稿');
    text.dispatchEvent(new Event('input', {bubbles: true}));
  });
  await phonePage.evaluate(() => window.__phoneExternalEdit('phone-card', '用户续写', '卡库新版'));
  await phonePage.waitForFunction(() => {
    const buttons = [...(document.querySelector('#cardLivePreview iframe')?.contentDocument
      ?.querySelectorAll('.card-block-conflict button') || [])].map(button => button.textContent);
    return ['看分歧', '用我的', '用助手的'].every(label => buttons.includes(label));
  }, undefined, {timeout: 5000}).catch(async () => {
    throw Error('phone conflict did not offer comparison: ' + await phonePage.evaluate(() =>
      document.getElementById('cardSaveState').textContent));
  });
  await phonePage.evaluate(() => {
    const button = [...document.querySelector('#cardLivePreview iframe').contentDocument
      .querySelectorAll('.card-block-conflict button')]
      .find(item => item.textContent === '看分歧');
    button.click();
  });
  await phonePage.waitForFunction(() => Boolean(document.querySelector('dialog.card-conflict-compare[open]')));
  const conflictText = await phonePage.evaluate(() =>
    document.querySelector('dialog.card-conflict-compare[open]').textContent);
  assert.equal(conflictText.includes('卡库新版'), true, 'comparison did not show the library body');
  assert.equal(conflictText.includes('手机排版'), false,
    'comparison showed presentation content instead of raw bodies: ' + conflictText.slice(0, 300));
  assert.deepEqual(phonePage.previewErrors, []);
  await phonePage.close();

  // Rename is its own request through the card library: a rejected name leaves the saved body
  // intact and explains the reason next to the name; a later valid rename advances the same card.
  const renamePage = await preview.newPage();
  await renamePage.setViewportSize({width: 1120, height: 900});
  await renamePage.addInitScript(baseHost, {settings: previewSettings(), activity, cards: {
    '主卡': {id: 'card-main', purpose: '', text: mainInitial},
    '别的卡': {id: 'card-other', purpose: '', text: '<!doctype html><html><body><p>别的正文</p></body></html>'},
  }, host: {}});
  await renamePage.addInitScript(installPreviewCardWrites);
  await renamePage.addInitScript(installTaskPreviewFixture);
  await renamePage.addInitScript(() => {
    const rawSubmit = window.Android.submitCardWrite;
    const rawRename = window.Android.renameCard;
    window.__renameSaves = [];
    window.__renameCalls = [];
    window.Android.submitCardWrite = raw => {
      const request = JSON.parse(raw);
      const reply = rawSubmit(raw);
      window.__renameSaves.push({request, receipt: JSON.parse(reply)});
      return reply;
    };
    window.Android.renameCard = raw => {
      const request = JSON.parse(raw);
      const reply = rawRename(raw);
      window.__renameCalls.push({request, receipt: JSON.parse(reply)});
      return reply;
    };
  });
  await renamePage.goto(preview.origin + '/?capture=1', {waitUntil: 'load'});
  await enterCard(renamePage);
  const renameScenario = await renamePage.evaluate(async () => {
    const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
    const waitFor = async (check, label, timeout = 5000) => {
      const end = performance.now() + timeout;
      while (performance.now() < end) {
        if (check()) return;
        await sleep(20);
      }
      throw Error('timed out: ' + label);
    };
    const text = document.getElementById('cardText');
    const nameInput = document.getElementById('cardNameInput');
    const state = () => document.getElementById('cardNameState').textContent;
    text.value = '<!doctype html><html><body><p>改名时的正文已保存</p></body></html>';
    text.dispatchEvent(new Event('input', {bubbles: true}));
    nameInput.value = '别的卡';
    nameInput.dispatchEvent(new Event('input', {bubbles: true}));
    await waitFor(() => window.__renameCalls.length === 1 && state().includes('已有卡片'), 'rejected rename');
    const rejected = {
      body: window.__cards['主卡'].text,
      path: JSON.parse(window.Android.cardEditorSnapshot('card-main')).path,
      other: window.__cards['别的卡'].text,
      nameState: state(),
      call: window.__renameCalls[0],
      saves: window.__renameSaves.slice(),
    };
    nameInput.value = '新目录/新名';
    nameInput.dispatchEvent(new Event('input', {bubbles: true}));
    await waitFor(() => window.__renameCalls.length === 2 && state() === '' &&
      JSON.parse(window.Android.cardEditorSnapshot('card-main')).path === '新目录/新名', 'valid rename');
    const renamed = {
      path: JSON.parse(window.Android.cardEditorSnapshot('card-main')).path,
      nameState: state(),
      call: window.__renameCalls[1],
      saves: window.__renameSaves.slice(),
      list: JSON.parse(window.Android.listCards()),
      crumb: document.querySelector('#cardCrumbs .crumb.here')?.textContent,
      body: JSON.parse(window.Android.cardEditorSnapshot('card-main')).content,
      linkedId: window.Android.resolveCardLink('card-main'),
      pathId: window.Android.resolveCardLink('新目录/新名'),
    };
    return {rejected, renamed};
  });
  assert.equal(renameScenario.rejected.body.includes('改名时的正文已保存'), true);
  assert.equal(renameScenario.rejected.path, '主卡');
  assert.equal(renameScenario.rejected.other.includes('别的正文'), true);
  assert.match(renameScenario.rejected.nameState, /已有卡片/);
  assert.match(renameScenario.rejected.nameState, /别的卡/);
  assert.equal(renameScenario.rejected.call.receipt.status, 'path_conflict');
  assert.deepEqual(renameScenario.rejected.saves.map(row => 'path' in row.request), [false]);
  assert.equal(renameScenario.rejected.call.request.revision, renameScenario.rejected.saves[0].receipt.revision);
  assert.equal(renameScenario.renamed.path, '新目录/新名');
  assert.equal(renameScenario.renamed.nameState, '');
  assert.equal(renameScenario.renamed.call.receipt.status, 'renamed');
  assert.deepEqual(renameScenario.renamed.saves.map(row => 'path' in row.request), [false, false]);
  assert.equal(renameScenario.renamed.saves.at(-1).request.content.includes('改名时的正文已保存'), true);
  assert.equal(renameScenario.renamed.call.request.revision, renameScenario.renamed.saves.at(-1).receipt.revision);
  assert.equal(renameScenario.renamed.body.includes('改名时的正文已保存'), true);
  assert.equal(renameScenario.renamed.crumb, '新名');
  assert.equal(renameScenario.renamed.list.find(row => row.id === 'card-main').name, '新目录/新名');
  assert.equal(renameScenario.renamed.linkedId, 'card-main');
  assert.equal(renameScenario.renamed.pathId, 'card-main');
  assert.deepEqual(renamePage.previewErrors, []);
  await renamePage.close();
  report.scenarios.push({name: 'rename-separate-from-save', ...renameScenario});

  report.status = 'passed';
} catch (error) {
  report.status = 'failed';
  report.error = error.stack;
} finally {
  await preview.close();
  const dir = output || await fs.mkdtemp(path.join(os.tmpdir(), 'reduction-card-one-truth-'));
  await fs.mkdir(dir, {recursive: true});
  await fs.writeFile(path.join(dir, 'report.json'), JSON.stringify(report, null, 2) + '\n');
  if (report.status !== 'passed') {
    console.error(report.error);
    process.exitCode = 1;
  }
  console.log('Card one truth ' + report.status + ' — ' + dir);
}
