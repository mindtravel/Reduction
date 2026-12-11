import assert from 'node:assert/strict';
import test from 'node:test';
import {withCardPage} from './browser-test.mjs';

const imageId = '0123456789abcdef0123456789abcdef';
const revisedParagraph = '修订 <b>& "注释"</b> 😀';
const revisedCaption = '原图图注 & 透明底';
const markup = '<!doctype html><html><body>' +
  '<p id="notes">初稿</p><p id="annotations"><card-date>2026 年 11 月 27 日</card-date>' +
  '<card-private>作者的便签</card-private></p>' +
  '<table data-chart="bar"><tbody><tr><th>A</th><td>7</td></tr><tr><th>B</th><td>3</td></tr></tbody></table>' +
  '<figure><img alt="观察图" data-asset="a_' + imageId + '"><figcaption>旧图注</figcaption></figure>' +
  '<pre data-card-source="observation.cpp"><code>  a &lt; b &amp;&amp; b &gt; 0\n</code></pre>' +
  '</body></html>';

test('CARD edits one rendered document and reopens only its authored source', async () => {
  await withCardPage(async page => {
    const initial = await page.evaluate(async ({markup, imageId}) => {
      const {mountCard} = await import('/plugins/card/renderer.js');
      const {htmlFields} = await import('/js/features/cards/html-fields.js');
      const {mountBlockCopies, sourceCopyButton} = await import('/js/components/html/source.js');
      const canvas = document.createElement('canvas');
      canvas.width = 7;
      canvas.height = 4;
      const imageUrl = canvas.toDataURL('image/png');

      const commits = [];
      const attachmentIds = [];
      const editor = htmlFields(markup, updated => commits.push(updated), () => {});
      const readCopy = () => ({card:'', source:commits.at(-1) ?? markup});
      const mount = source => new Promise(ready => mountCard(document.querySelector('main'), source, {
        DOMPurify:window.DOMPurify,
        resolveAttachment(id) {
          attachmentIds.push(id);
          return id === imageId ? imageUrl : undefined;
        },
        sourceAction: (pre, name) => sourceCopyButton(pre, name, readCopy),
        decorateBlocks: doc => mountBlockCopies(doc, readCopy),
        ready
      }));

      const doc = await mount(editor.html);
      const image = doc.images[0];
      await image.decode();
      const frame = doc.defaultView.frameElement;
      const chart = doc.querySelector('.reduction-chart-output');
      const beforeBinding = doc.querySelector('#notes [data-reduction-field]').isContentEditable;
      editor.bind(doc);
      const touchField = doc.querySelector('#notes [data-reduction-field]');
      const pointerDown = new doc.defaultView.Event('pointerdown', {bubbles:true});
      Object.defineProperty(pointerDown, 'pointerType', {value:'touch'});
      touchField.dispatchEvent(pointerDown);
      touchField.dispatchEvent(new doc.defaultView.MouseEvent('mousedown', {bubbles:true, button:0, detail:1}));
      const touchKeepsEditable = touchField.isContentEditable;
      touchField.dispatchEvent(new doc.defaultView.Event('pointerup', {bubbles:true}));
      window.editFixture = {doc, frame, image, chart, commits, attachmentIds, mount};
      return {
        beforeBinding,
        afterBinding:doc.querySelector('#notes [data-reduction-field]').isContentEditable,
        touchKeepsEditable,
        commits:commits.length,
        chart:chart.innerText,
        hasCopyControl:Boolean(doc.querySelector('button[data-card-copy]')),
        hasEditorToolbar:Boolean(doc.querySelector('.card-text-format')),
        imageWidth:image.naturalWidth,
        codeEditable:Boolean(doc.querySelector('pre[data-card-source] [data-reduction-field]'))
      };
    }, {markup, imageId});
    assert.equal(initial.beforeBinding, false);
    assert.equal(initial.afterBinding, true);
    assert.equal(initial.touchKeepsEditable, true);
    assert.equal(initial.commits, 0);
    assert.match(initial.chart, /A · 7/);
    assert.equal(initial.hasCopyControl, true);
    assert.equal(initial.hasEditorToolbar, true);
    assert.equal(initial.imageWidth, 7);
    assert.equal(initial.codeEditable, false);

    // Set the selection explicitly. Chromium delivers input and composition to the bound editor.
    const selectField = async selector => {
      await page.evaluate(selector => {
        const doc = window.editFixture.doc;
        const handle = doc.querySelector(selector + ' [data-reduction-field]');
        doc.body.focus();
        const range = doc.createRange();
        range.selectNodeContents(handle);
        const selection = doc.getSelection();
        selection.removeAllRanges();
        selection.addRange(range);
      }, selector);
    };
    await selectField('#notes');
    const input = await page.createCDPSession();
    try {
      await input.send('Input.imeSetComposition', {text:'xiuding', selectionStart:7, selectionEnd:7});
      assert.equal(await page.evaluate(() => window.editFixture.commits.length), 0);
      await input.send('Input.insertText', {text:revisedParagraph});
      await selectField('tbody tr:first-child td');
      await input.send('Input.insertText', {text:'11'});
      await selectField('figcaption');
      await input.send('Input.insertText', {text:revisedCaption});
    } finally {
      await input.detach();
    }

    const result = await page.evaluate(async () => {
      const {doc, frame, image, chart, commits, attachmentIds, mount} = window.editFixture;
      const saved = commits.at(-1);
      const labels = chart => Array.from(chart.children, el => el.textContent).filter(Boolean);
      const liveChart = doc.querySelector('.reduction-chart-output');
      const live = {
        sameFrame:frame === document.querySelector('main iframe') && frame.contentDocument === doc,
        sameImage:doc.images[0] === image,
        chartUpdated:chart !== liveChart,
        chart:labels(liveChart),
        text:(() => { const copy=doc.querySelector('#notes').cloneNode(true); copy.querySelector('.card-copy')?.remove(); return copy.textContent; })(),
        requests:[...attachmentIds],
      };
      const authored = new DOMParser().parseFromString(saved, 'text/html');
      const reopened = await mount(saved);
      await reopened.images[0].decode();
      return {
        live, saved, commitCount:commits.length,
        authoredImage:authored.images[0].getAttribute('data-asset'),
        runtimeNodes:authored.querySelectorAll('button, [contenteditable], [data-reduction-field], [data-reduction-block], ' +
          '[data-card-picture], .reduction-chart-output, .card-source-head, .card-copy-host, .text-table-scroll').length,
        reopened:{
          paragraph:reopened.querySelector('#notes').firstChild.textContent,
          nestedMarkup:reopened.querySelector('#notes b') !== null,
          caption:reopened.querySelector('figcaption').firstChild.textContent,
          date:reopened.querySelector('card-date').textContent,
          privateNote:reopened.querySelector('card-private').textContent,
          code:reopened.querySelector('pre code').textContent,
          chart:labels(reopened.querySelector('.reduction-chart-output')),
          controls:reopened.querySelectorAll('.card-text-format, [contenteditable="plaintext-only"]').length,
          image:[reopened.images[0].naturalWidth, reopened.images[0].naturalHeight],
          requests:attachmentIds,
        },
      };
    });
    assert.equal(result.commitCount, 3);
    assert.deepEqual(result.live, {
      sameFrame:true, sameImage:true, chartUpdated:true, chart:['A · 11','B · 3'],
      text:revisedParagraph, requests:[imageId],
    });
    assert.match(result.saved, /修订 &lt;b&gt;&amp; "注释"&lt;\/b&gt;/);
    assert.equal(result.authoredImage, 'a_' + imageId);
    assert.doesNotMatch(result.saved, /data:image|<meta[^>]*Content-Security-Policy/i);
    assert.equal(result.runtimeNodes, 0);
    assert.deepEqual(result.reopened, {
      paragraph:revisedParagraph, nestedMarkup:false, caption:revisedCaption, date:'2026 年 11 月 27 日',
      privateNote:'作者的便签', code:'  a < b && b > 0\n', chart:['A · 11','B · 3'], controls:0,
      image:[7, 4], requests:[imageId, imageId],
    });
  }, {editor:true});
});
