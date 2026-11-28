import assert from 'node:assert/strict';
import test from 'node:test';
import {openPreview} from './browser-fixture.mjs';
import {installPreviewCardWrites} from './card-write-fixture.mjs';
import {previewSettings} from './settings-fixture.mjs';

const retry = '#cardSaveState button';
const firstBody = '<!doctype html><html><body><p>初版</p></body></html>';
const secondBody = '<!doctype html><html><body><p>第二版</p></body></html>';
const name = '隔离草稿';

test('CARD recovers a lost create receipt only in its original library and saves later changes under the same ID', async () => {
  const preview = await openPreview();
  try {
    const page = await preview.newPage();
    await page.evaluateOnNewDocument(settings => {
      window.__cards = {};
      window.Android = {loadSettings:() => JSON.stringify(settings), loadHistory:() => '[]'};
    }, previewSettings());
    await page.evaluateOnNewDocument(installPreviewCardWrites);
    await page.goto(preview.origin + '/?capture=1', {waitUntil:'load'});

    await page.evaluate(async (title, body) => {
      const {newCard} = await import('/js/features/cards/cards.js');
      const submit = window.Android.submitCardWrite;
      window.Android.submitCardWrite = request => {
        sessionStorage.setItem('fixture.firstWrite', request);
        window.Android.submitCardWrite = submit;
        submit(request);
        throw Error('fixture dropped the receipt after committing');
      };
      newCard();
      document.getElementById('cardNameInput').value = title;
      const text = document.getElementById('cardText');
      text.value = body;
      text.dispatchEvent(new Event('input', {bubbles:true}));
    }, name, firstBody);
    await page.waitForFunction(() => document.getElementById('cardSaveState').textContent.includes('待核对'));
    const created = await page.evaluate(title =>
      JSON.parse(Android.listCards()).find(card => card.name === title), name);
    assert.ok(created?.id);

    await page.evaluate(() => localStorage.setItem('fixture.cardWriteScope', 'b'.repeat(64)));
    await page.reload({waitUntil:'load'});
    await page.waitForSelector(retry, {visible:true});
    await page.click(retry);
    await page.waitForFunction(() => document.getElementById('cardSaveState').textContent.includes('个人库已变化'));
    assert.deepEqual(await page.evaluate(() => JSON.parse(Android.listCards())), []);

    await page.evaluate(() => localStorage.removeItem('fixture.cardWriteScope'));
    await page.reload({waitUntil:'load'});
    await page.waitForSelector(retry, {visible:true});
    await page.evaluate(() => {
      const submit = window.Android.submitCardWrite;
      window.Android.submitCardWrite = request => {
        sessionStorage.setItem('fixture.replayedWrite', request);
        return submit(request);
      };
    });
    await page.click(retry);
    const saved = () => page.waitForFunction(() =>
      document.getElementById('cardSaveState').textContent === '已自动保存');
    await saved();
    const recovered = await page.evaluate((title, id) => ({
      rows:JSON.parse(Android.listCards()).filter(card => card.name === title),
      snapshot:JSON.parse(Android.cardEditorSnapshot(id)),
      first:sessionStorage.getItem('fixture.firstWrite'),
      replay:sessionStorage.getItem('fixture.replayedWrite'),
    }), name, created.id);
    assert.deepEqual(recovered.rows.map(card => card.id), [created.id]);
    assert.equal(recovered.snapshot.content, firstBody);
    assert.ok(recovered.first);
    assert.equal(recovered.replay, recovered.first);

    await page.evaluate(body => {
      const text = document.getElementById('cardText');
      text.value = body;
      text.dispatchEvent(new Event('input', {bubbles:true}));
    }, secondBody);
    await saved();
    await page.reload({waitUntil:'load'});
    assert.equal(await page.evaluate(id =>
      JSON.parse(Android.cardEditorSnapshot(id)).content, created.id), secondBody);
    assert.deepEqual(page.previewErrors, []);
  } finally {
    await preview.close();
  }
});
