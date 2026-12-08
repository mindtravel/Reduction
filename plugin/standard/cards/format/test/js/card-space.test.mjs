import assert from 'node:assert/strict';
import test from 'node:test';
import {withCardPage} from './browser-test.mjs';

test('disabling fields for cross-field selection preserves authored spaces and layout', async () => {
  await withCardPage(async page => {
    const result = await page.evaluate(async () => {
      const {mountCard} = await import('/plugins/card/renderer.js');
      const {htmlFields} = await import('/js/features/cards/html-fields.js');
      const source = '<!doctype html><html><body><p id="spaced">alpha   beta gamma</p></body></html>';
      const editor = htmlFields(source, () => {}, () => {});
      const doc = await new Promise(ready => mountCard(document.querySelector('main'), editor.html, {DOMPurify, ready}));
      editor.bind(doc);
      const field = doc.querySelector('#spaced [data-reduction-field]');
      field.focus();
      const snapshot = () => ({
        text: field.textContent,
        whiteSpace: doc.defaultView.getComputedStyle(field).whiteSpace,
        width: field.getBoundingClientRect().width
      });
      const before = snapshot();
      for (const handle of doc.querySelectorAll('[data-reduction-field]')) handle.contentEditable = 'false';
      const disabled = snapshot();
      for (const handle of doc.querySelectorAll('[data-reduction-field]')) handle.contentEditable = 'plaintext-only';
      return {before, disabled};
    });
    assert.equal(result.before.whiteSpace, 'pre-wrap');
    assert.equal(result.disabled.whiteSpace, 'pre-wrap');
    assert.equal(result.disabled.text, result.before.text);
    assert.ok(Math.abs(result.disabled.width - result.before.width) < 0.01,
      `field width changed from ${result.before.width} to ${result.disabled.width}`);
  }, {editor: true});
});
