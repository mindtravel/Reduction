import assert from 'node:assert/strict';
import test from 'node:test';
import {withCardPage} from './browser-test.mjs';

test('private component controls preserve table edits, nested groups and original attachment IDs after reopening', async () => {
  await withCardPage(async page => {
    const result = await page.evaluate(async () => {
      const {mountCard} = await import('/plugins/card/renderer.js');
      const {htmlFields} = await import('/js/features/cards/html-fields.js');
      const {projectHtml} = await import('/plugins/card/privacy.js');
      const id = '11111111111111111111111111111111';
      const source = '<!doctype html><html><body><p id=public>公开文字 data-card-privacy</p>' +
        '<table id=table><tbody><tr><td>count</td><td>7</td></tr></tbody></table>' +
        '<card-private id=outer><p id=outer-text>外层私密</p>' +
        '<card-private id=inner><p>内层私密</p><figure><img data-attachment="media:' + id + '" alt="fixture"></figure></card-private></card-private>' +
        '<pre data-card-source="example.cpp"><code>&lt;card-private&gt;示例&lt;/card-private&gt;</code></pre></body></html>';
      const commits = [];
      async function open(source) {
        const editor = htmlFields(source, text => commits.push(text), () => {});
        const doc = await new Promise(ready => mountCard(document.querySelector('main'), editor.html, {DOMPurify, ready}));
        editor.bind(doc);
        return doc;
      }
      let doc = await open(source);
      function click(node) { node.dispatchEvent(new doc.defaultView.MouseEvent('click', {bubbles:true})); }
      click(doc.querySelector('#table td'));
      const wrapLabel = doc.querySelector('.card-privacy-control').textContent;
      click(doc.querySelector('.card-privacy-control'));
      const wrapped = new DOMParser().parseFromString(commits.at(-1), 'text/html');
      const wrappedTable = wrapped.querySelector('#table').parentElement.localName;
      const field = doc.querySelector('#table td:last-child [data-reduction-field]');
      field.textContent = '19';
      field.dispatchEvent(new doc.defaultView.InputEvent('input', {bubbles:true, inputType:'insertText', data:'19'}));
      const saved = commits.at(-1);
      doc = await open(saved);
      const reopened = {cell:doc.querySelector('#table td:last-child').textContent,
        tablePrivate:doc.querySelector('#table').closest('card-private') !== null,
        originalId:doc.querySelector('img').getAttribute('data-attachment')};
      click(doc.querySelector('#outer-text'));
      const unwrapLabel = doc.querySelector('.card-privacy-control').textContent;
      click(doc.querySelector('.card-privacy-control'));
      const unwrapped = commits.at(-1);
      const clean = new DOMParser().parseFromString(unwrapped, 'text/html');
      const publicHtml = projectHtml(unwrapped);
      return {wrapLabel, unwrapLabel, wrappedTable, reopened,
        outerRemoved:clean.querySelector('#outer') === null,
        innerRetained:clean.querySelector('#inner')?.localName,
        privateTable:clean.querySelector('#table').closest('card-private') !== null,
        runtimeAttributes:clean.querySelectorAll('[data-card-privacy-control-target],[data-reduction-field],[contenteditable],.card-privacy-control,.card-text-format').length,
        publicText:new DOMParser().parseFromString(publicHtml, 'text/html').body.textContent,
        publicAttachment:publicHtml.includes(id), originalUnchanged:source.includes('<td>7</td>')};
    });
    assert.equal(result.wrapLabel, '设为私密');
    assert.equal(result.unwrapLabel, '解除这组私密');
    assert.equal(result.wrappedTable, 'card-private');
    assert.deepEqual(result.reopened, {cell:'19', tablePrivate:true, originalId:'media:' + '1'.repeat(32)});
    assert.equal(result.outerRemoved, true);
    assert.equal(result.innerRetained, 'card-private');
    assert.equal(result.privateTable, true);
    assert.equal(result.runtimeAttributes, 0);
    assert.match(result.publicText, /公开文字 data-card-privacy/);
    assert.match(result.publicText, /外层私密/);
    assert.ok(result.publicText.includes('<card-private>示例</card-private>'));
    assert.doesNotMatch(result.publicText, /内层私密|count|19/);
    assert.equal(result.publicAttachment, false);
    assert.equal(result.originalUnchanged, true);
  }, {editor:true});
});

test('formatting inside private components preserves the boundary and private image shortcuts cannot bypass public copying', async () => {
  await withCardPage(async page => {
    const result = await page.evaluate(async () => {
      const {mountCard} = await import('/plugins/card/renderer.js');
      const {htmlFields} = await import('/js/features/cards/html-fields.js');
      const source = '<!doctype html><html><body><card-private id=private><p>私密文字</p>' +
        '<figure><img alt=fixture data-attachment="media:22222222222222222222222222222222"></figure></card-private></body></html>';
      const commits = [], alerts = [];
      const editor = htmlFields(source, text => commits.push(text), () => {});
      const doc = await new Promise(ready => mountCard(document.querySelector('main'), editor.html, {DOMPurify, ready}));
      editor.bind(doc);
      const field = doc.querySelector('p [data-reduction-field]');
      field.focus();
      const range = doc.createRange(); range.selectNodeContents(field);
      const selection = doc.getSelection(); selection.removeAllRanges(); selection.addRange(range);
      doc.dispatchEvent(new doc.defaultView.KeyboardEvent('keydown', {key:'b', ctrlKey:true, bubbles:true, cancelable:true}));
      const formatted = new DOMParser().parseFromString(commits.at(-1), 'text/html');
      window.alert = text => alerts.push(text);
      const image = doc.querySelector('img');
      image.dispatchEvent(new doc.defaultView.MouseEvent('click', {bubbles:true}));
      image.dispatchEvent(new doc.defaultView.KeyboardEvent('keydown', {key:'c', ctrlKey:true, bubbles:true, cancelable:true}));
      image.dispatchEvent(new doc.defaultView.KeyboardEvent('keydown', {key:'x', ctrlKey:true, bubbles:true, cancelable:true}));
      const privateText = doc.querySelector('p [data-reduction-field]');
      const copyRange = doc.createRange(); copyRange.selectNodeContents(privateText);
      selection.removeAllRanges(); selection.addRange(copyRange);
      const copy = new doc.defaultView.Event('copy', {bubbles:true, cancelable:true});
      const cut = new doc.defaultView.Event('cut', {bubbles:true, cancelable:true});
      privateText.dispatchEvent(copy); privateText.dispatchEvent(cut);
      return {bold:formatted.querySelector('card-private p strong')?.textContent,
        wrappers:formatted.querySelectorAll('card-private').length,
        imageStillPresent:doc.querySelector('card-private img') !== null,
        selectionCopyBlocked:copy.defaultPrevented && cut.defaultPrevented,
        textStillPresent:privateText.textContent, alerts};
    });
    assert.equal(result.bold, '私密文字');
    assert.equal(result.wrappers, 1);
    assert.equal(result.imageStillPresent, true);
    assert.equal(result.selectionCopyBlocked, true);
    assert.equal(result.textStillPresent, '私密文字');
    assert.equal(result.alerts.length, 4);
    assert.ok(result.alerts.every(message => message.includes('私密')));
  }, {editor:true});
});
