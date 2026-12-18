// The card editor works like a word processor: what is on screen is what gets saved, and what the
// screen never shows (scripts, comments, filtered attributes) stays in the card.
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {openPreview} from '../../../support/browser/playwright-fixture.mjs';
import {openCardEditor} from '../../../support/browser/card-editor-fixture.mjs';

const openCard = (cardText, options) => openCardEditor(preview, cardText, options);

const preview = await openPreview();
const SCRIPT = '<script>var x="</scriptx><p>旧</p>";</script>';
const card = '<!doctype html><html><body>' +
  '<p id="a">甲乙丙</p>' + SCRIPT + '<!--note-->' +
  '<p id="b" onclick="x()" data-k="1">丁戊己</p>' +
  '<p id="c">庚辛</p></body></html>';
const saved = page => page.evaluate(() => window.__cards['主卡'].text);
const settle = async (page, test) => {
  try { await page.waitForFunction(test, null, {timeout: 15000}); }
  catch (error) { throw Error('the save never arrived; card: ' + await saved(page) + ' writes: ' + await page.evaluate(() => window.__writes.length)); }
};
const inFrame = (page, action) => page.evaluate(action);

const scenarios = {
  async 'typing keeps what the screen never showed'() {
    const {page} = await openCard(card);
    await inFrame(page, () => {
      const doc = window.__frame.contentDocument, p = doc.getElementById('a') ?? doc.querySelector('p');
      const w = doc.createTreeWalker(p, NodeFilter.SHOW_TEXT); let t; while ((t = w.nextNode())) if (t.data) break;
      const range = doc.createRange(); range.setStart(t, t.data.length); range.collapse(true);
      doc.getSelection().removeAllRanges(); doc.getSelection().addRange(range); doc.body.focus();
    });
    await page.keyboard.type('改');
    await settle(page, () => window.__cards['主卡'].text.includes('甲乙丙改'));
    const text = await saved(page);
    assert.ok(text.includes(SCRIPT), 'the script is kept byte for byte: ' + text);
    assert.ok(text.includes('<!--note-->'), 'the comment is kept: ' + text);
    assert.ok(/<p id="b" onclick="x\(\)" data-k="1">丁戊己<\/p>/.test(text), 'a filtered attribute is kept: ' + text);
    assert.ok(text.indexOf('甲乙丙改') < text.indexOf('<script>') && text.indexOf('<script>') < text.indexOf('丁戊己'),
      'hidden content stays where it was: ' + text);
    await page.close();
  },
  async 'bold across two paragraphs'() {
    const {page} = await openCard(card);
    await inFrame(page, () => {
      const doc = window.__frame.contentDocument, ps = doc.querySelectorAll('p');
      const text = node => { const w = doc.createTreeWalker(node, NodeFilter.SHOW_TEXT); let t; while ((t = w.nextNode())) if (t.data) return t; };
      const range = doc.createRange(); range.setStart(text(ps[0]), 1); range.setEnd(text(ps[1]), 2);
      doc.getSelection().removeAllRanges(); doc.getSelection().addRange(range); doc.body.focus();
    });
    await page.keyboard.press('Control+b');
    await settle(page, () => /<(b|strong)\b/.test(window.__cards['主卡'].text));
    const text = await saved(page);
    const plain = text.replace(/<script>.*?<\/script>|<!--.*?-->|<[^>]+>|\s/gs, '');
    assert.equal(plain, '甲乙丙丁戊己庚辛', 'bolding changes no text: ' + text);
    assert.ok(/<p id="a">甲<(b|strong)[^>]*>乙丙<\/\1><\/p>/.test(text), 'first paragraph is bold from the selection start: ' + text);
    assert.ok(/<p id="b" onclick="x\(\)" data-k="1"><(b|strong)[^>]*>丁戊<\/\1>己<\/p>/.test(text), 'second paragraph keeps its attributes: ' + text);
    assert.ok(text.includes(SCRIPT), 'the script survives formatting: ' + text);
    await page.close();
  },
  async 'moving a paragraph'() {
    const {page} = await openCard(card);
    await inFrame(page, () => {
      const doc = window.__frame.contentDocument, ps = doc.querySelectorAll('p');
      doc.body.insertBefore(ps[2], ps[0]);
      doc.body.dispatchEvent(new InputEvent('input', {bubbles: true, inputType: 'insertFromDrop'}));
    });
    await settle(page, () => { const t = window.__cards['主卡'].text; return t.indexOf('庚辛') >= 0 && t.indexOf('庚辛') < t.indexOf('甲乙丙'); });
    const text = await saved(page);
    assert.ok(/<p id="c">庚辛<\/p><p id="a">甲乙丙<\/p><script>/.test(text), 'the order follows the screen and the script follows its paragraph: ' + text);
    assert.equal((text.match(/id="c"/g) ?? []).length, 1, 'nothing is duplicated: ' + text);
    await page.close();
  },
  async 'splitting and deleting paragraphs'() {
    const {page} = await openCard(card);
    await inFrame(page, () => {
      const doc = window.__frame.contentDocument, p = doc.querySelectorAll('p')[1];
      const w = doc.createTreeWalker(p, NodeFilter.SHOW_TEXT); let t; while ((t = w.nextNode())) if (t.data) break;
      const range = doc.createRange(); range.setStart(t, 1); range.collapse(true);
      doc.getSelection().removeAllRanges(); doc.getSelection().addRange(range); doc.body.focus();
    });
    await page.keyboard.press('Enter');
    await settle(page, () => (window.__cards['主卡'].text.match(/<p\b/g) ?? []).length === 5);
    let text = await saved(page);
    assert.ok(/丁<\/p><p[^>]*>戊己<\/p>/.test(text), 'the paragraph is split where the caret was: ' + text);
    assert.ok(text.includes(SCRIPT), 'the script survives a split: ' + text);
    await inFrame(page, () => {
      const doc = window.__frame.contentDocument;
      doc.querySelectorAll('p')[0].remove();
      doc.body.dispatchEvent(new InputEvent('input', {bubbles: true, inputType: 'deleteContent'}));
    });
    await settle(page, () => !window.__cards['主卡'].text.includes('甲乙丙'));
    text = await saved(page);
    assert.ok(text.includes(SCRIPT) && text.includes('<!--note-->'), 'deleting a paragraph does not delete what followed it unseen: ' + text);
    await page.close();
  },
  async 'what the program puts on screen is not saved'() {
    const table = '<table id="t"><tbody><tr><td>格一</td><td>格二</td></tr></tbody></table>';
    const {page} = await openCard(card.replace('<p id="c">', table + '<p id="c">'));
    const before = await inFrame(page, () => {
      const doc = window.__frame.contentDocument;
      // Everything on screen without an authored identity was put there by the program.
      const added = [...doc.body.querySelectorAll('*')].filter(node => !node.hasAttribute('data-reduction-source-id') &&
        !node.querySelector('[data-reduction-source-id]') && !node.closest('[data-reduction-field]') && !node.matches('[data-reduction-field]'));
      for (const node of added) if (!node.children.length) node.textContent = '程序提示';
      doc.getElementById('t')?.setAttribute('aria-label', '表格选区');
      (doc.querySelector('table') ?? doc.body).setAttribute('aria-label', '表格选区');
      doc.body.insertBefore(doc.createComment('later'), doc.querySelectorAll('p')[2]);
      const p = doc.querySelector('p');
      const w = doc.createTreeWalker(p, NodeFilter.SHOW_TEXT); let t; while ((t = w.nextNode())) if (t.data) break;
      const range = doc.createRange(); range.setStart(t, t.data.length); range.collapse(true);
      doc.getSelection().removeAllRanges(); doc.getSelection().addRange(range); doc.body.focus();
      return added.length;
    });
    await page.keyboard.type('改');
    await settle(page, () => window.__cards['主卡'].text.includes('甲乙丙改'));
    const text = await saved(page);
    assert.ok(before > 0, 'the editor did add its own elements to the screen');
    assert.ok(!text.includes('程序提示'), 'text the program shows is not saved: ' + text);
    assert.ok(!text.includes('aria-label'), 'selection state is not saved: ' + text);
    assert.ok(text.includes('<!--later-->'), 'a comment that arrived on screen later is kept: ' + text);
    assert.ok(/<table id="t"><tbody><tr><td>格一<\/td><td>格二<\/td><\/tr><\/tbody><\/table>/.test(text), 'the table is saved as authored: ' + text);
    await page.close();
  },
  async 'opening without editing saves nothing'() {
    const {page} = await openCard(card);
    await page.waitForTimeout(1500);
    assert.equal(await saved(page), card, 'the card is untouched');
    assert.deepEqual(await page.evaluate(() => window.__writes.length), 0, 'nothing was written');
    await page.close();
  },
};

let failed = false;
try {
  for (const [name, run] of Object.entries(scenarios)) {
    try { await run(); console.log('PASS ' + name); }
    catch (error) { failed = true; console.error('FAIL ' + name + ': ' + error.message); }
  }
} finally { await preview.close(); }
if (failed) process.exit(1);
console.log('PASS card editing follows the screen and keeps what it does not show');
