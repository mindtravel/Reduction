import assert from 'node:assert/strict';
import path from 'node:path';
import {fileURLToPath} from 'node:url';
import test from 'node:test';
import {withCardPage} from './browser-test.mjs';

export async function verifyStandaloneRenderer(browser) {
  return withCardPage(async page => {
    await page.evaluate(async () => {
      const {mountCard} = await import('/plugins/card/renderer.js');
      const id = '0123456789abcdef0123456789abcdef';
      const image = document.createElement('canvas');
      image.width = 7;
      image.height = 4;
      const uri = image.toDataURL();
      const markup = '<!doctype html><html><body><pre data-card-source="counter.cpp"><code>int count = 7;</code></pre>' +
        '<table data-chart="bar"><tbody><tr><th>A</th><td>7</td></tr><tr><th>B</th><td>3</td></tr></tbody></table>' +
        '<img alt="独立渲染" src="media:' + id + '"></body></html>';
      window.testIds = [];
      const sanitizer = window.DOMPurify;
      delete window.DOMPurify;
      window.testFrame = mountCard(document.querySelector('main'), markup, {
        DOMPurify:sanitizer,
        extraCss:'pre.card-source-code { tab-size: 5; }',
        resolveAttachment(attachmentId) { window.testIds.push(attachmentId); return attachmentId === id ? uri : ''; },
        ready(doc) { window.testDoc = doc; }
      });
    });
    await page.waitForFunction(() => window.testDoc?.images[0]?.naturalWidth === 7, {timeout:6000});
    const result = await page.evaluate(() => {
      const doc = window.testDoc;
      const chart = doc.querySelector('.reduction-chart-output');
      return {
        frame:window.testFrame === document.querySelector('main iframe') && window.testFrame.contentDocument === doc,
        hasHost:'Android' in window || 'Reduction' in window,
        path:doc.querySelector('.card-source-path')?.textContent, source:doc.querySelector('pre code')?.textContent,
        tabSize:doc.defaultView.getComputedStyle(doc.querySelector('pre')).tabSize,
        chart:chart?.textContent, visible:chart?.getBoundingClientRect().height > 0,
        ids:window.testIds, image:[doc.images[0].naturalWidth,doc.images[0].naturalHeight]
      };
    });
    assert.equal(result.frame, true);
    assert.equal(result.hasHost, false);
    assert.equal(result.path, 'counter.cpp');
    assert.equal(result.source, 'int count = 7;');
    assert.equal(result.tabSize, '5');
    assert.match(result.chart, /A\s*·\s*7/);
    assert.match(result.chart, /B\s*·\s*3/);
    assert.equal(result.visible, true);
    assert.deepEqual(result.image, [7,4]);
    assert.deepEqual(result.ids, ['0123456789abcdef0123456789abcdef']);
    const update = await page.evaluate(async () => {
      const {updateCardBlock} = await import('/plugins/card/renderer.js');
      const doc = window.testDoc;
      const image = doc.images[0];
      updateCardBlock(doc.querySelector('tbody tr td'), '11');
      return {frames:document.querySelectorAll('main iframe').length,
        sameImage:image === doc.images[0], chart:doc.querySelector('.reduction-chart-output')?.textContent};
    });
    assert.equal(update.frames, 1);
    assert.equal(update.sameImage, true);
    assert.match(update.chart, /A\s*·\s*11/);
    await page.reload();
    const singleFiles = [
      {id:'0123456789abcdef0123456789abcdef', name:'legacy.cpp', label:'原件', download:'legacy.cpp',
        markup:'<figure><pre data-card-source="legacy.cpp"><code>int value;</code></pre><figcaption>' +
          '<a data-attachment="media:0123456789abcdef0123456789abcdef">原件</a></figcaption></figure>'},
      {id:'m123456789abc.pdf', name:'观测记录.pdf', label:'原文', download:null,
        markup:'<section data-pdf-group="report"><h3>观测记录.pdf</h3><p data-pdf-version>' +
          '<a href="#" data-attachment="media:m123456789abc.pdf">原文</a></p></section>'},
      {id:'abcdef0123456789abcdef0123456789', name:'观测仪.raw', label:'观测仪.raw', download:'观测仪.raw',
        markup:'<p><a data-attachment="media:abcdef0123456789abcdef0123456789">观测仪.raw</a></p>'}
    ];
    for (const file of singleFiles) {
      const address = new URL(page.url()).origin + '/original/' + file.id;
      const link = await page.evaluate(async ({file, address}) => {
        const {mountCard} = await import('/plugins/card/renderer.js');
        const ids = [];
        const doc = await new Promise(resolve => mountCard(document.querySelector('main'),
          '<!doctype html><html><body>' + file.markup + '</body></html>', {
            DOMPurify:window.DOMPurify,
            resolveAttachment(id) { ids.push(id); return id === file.id ? address : undefined; },
            ready:resolve
          }));
        const original = doc.querySelector('a[data-attachment]');
        return {ids, title:(doc.querySelector('h3,.card-source-path') || original).innerText, label:original.innerText,
          href:original.href, download:original.getAttribute('download'), blocks:doc.body.children.length};
      }, {file, address});
      assert.deepEqual(link, {ids:[file.id], title:file.name, label:file.label, href:address, download:file.download, blocks:1});
    }
    return {path:result.path, image:result.image, initialChart:result.chart, updatedChart:update.chart,
      resolvedFiles:singleFiles.map(file => file.name)};
  }, {browser});
}

if (path.resolve(process.argv[1] ?? '') === fileURLToPath(import.meta.url)) {
  test('CARD renders source, charts, images and original attachment links without a Reduction host', () => verifyStandaloneRenderer());
}
