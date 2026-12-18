// Opens the preview with one card, "主卡", whose writes are recorded in window.__writes and
// window.__diagnostics; `delay` slows each write, `normalize` makes the host rewrite the saved HTML.
import {previewSettings} from './settings-fixture.mjs';
import {installPreviewCardWrites} from './card-write-fixture.mjs';
import {installTaskPreviewFixture} from '../../plugin/standard/tasks/task-preview-fixture.mjs';

const activity = JSON.stringify({total: 0, kinds: [], workflows: [], runs: [],
  backlog: {counts: {}, open: {}, attempts: 0, unclassifiedLegacyParents: []}});
export async function openCardEditor(preview, cardText, {delay = 0, normalize = false, hook = null, edit = true, prepare = null} = {}) {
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
  return {page};
}

/** Puts the caret (or a selection of `selectLength`) at `offset` into the first text holding `needle`. */
export async function focusText(page, needle, {offset = 0, selectLength = 0} = {}) {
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
