import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {readFile} from 'node:fs/promises';
import test from 'node:test';
import {withCardPage} from './browser-test.mjs';
import {decodeAttachmentText} from '../../../../../../build/generated/webAssets/js/features/cards/attachment-insertion.js';

test('one original becomes a visible, recoverable CARD in the standalone renderer', async t => {
  const manifest = process.env.CARD_ATTACHMENT_FIXTURES || new URL('../../build/card-suite/attachments.json', import.meta.url);
  const cases = JSON.parse(await readFile(manifest, 'utf8'));
  assert.deepEqual(new Set(cases.map(file => file.kind)), new Set(['text','source','markdown','image','audio','video','pdf','file']));
  assert.deepEqual(new Set(cases.filter(file => file.previewable).map(file => file.kind)), new Set(['image','audio','video']));
  await withCardPage(async page => {
    for (const file of cases) {
      const original = Buffer.from(file.base64, 'base64');
      if (file.text !== undefined || file.mime.startsWith('text/')) {
        const bytes = original.buffer.slice(original.byteOffset, original.byteOffset + original.byteLength);
        assert.equal(decodeAttachmentText(bytes), file.text, 'Decoded input to the CARD converter: ' + file.name);
      }
      const actual = await page.evaluate(async file => {
        const {mountCard} = await import('/plugins/card/renderer.js');
        const bytes = Uint8Array.from(atob(file.base64), value => value.charCodeAt(0));
        const address = URL.createObjectURL(new Blob([bytes], {type:file.mime}));
        try {
          const ids = [];
          const doc = await new Promise(ready => mountCard(document.querySelector('main'), file.source, {
            resolveAttachment(id) { ids.push(id); return id === file.id ? address : undefined; }, ready
          }));
          const selectors = {text:'figure p', source:'pre[data-card-source] code', markdown:'figure',
            image:'img', audio:'audio[controls]', video:'video[controls]', pdf:'section[data-pdf-group]', file:'a[data-attachment]'};
          const view = doc.querySelector(selectors[file.kind]);
          const link = doc.querySelector('a[data-attachment]');
          if (!view || !link || link.href !== address) throw Error(file.name + ': missing component or original link');
          if (file.previewable && file.kind === 'image') await view.decode();
          if (file.previewable && ['audio','video'].includes(file.kind) && view.readyState < 1) {
            await new Promise((resolve, reject) => {
              const timer = setTimeout(() => reject(Error('Metadata timed out for ' + file.name)), 5000);
              const settle = callback => () => { clearTimeout(timer); callback(); };
              view.addEventListener('loadedmetadata', settle(resolve), {once:true});
              view.addEventListener('error', settle(() => reject(Error('Cannot decode ' + file.name))), {once:true});
              view.preload = 'metadata';
              view.load();
            });
          }
          const original = await (await fetch(link.href)).arrayBuffer();
          const rect = view.getBoundingClientRect();
          return {ids:[...new Set(ids)], visible:link.getBoundingClientRect().height > 0,
            componentVisible:rect.width > 0 && rect.height > 0 && doc.defaultView.getComputedStyle(view).visibility === 'visible',
            body:doc.body.innerText, component:view.textContent, download:link.download,
            sourceName:doc.querySelector('.card-source-path')?.textContent,
            width:view.naturalWidth ?? view.videoWidth, duration:view.duration || 0,
            heading:doc.querySelector('h1,h2,h3')?.textContent,
            bytes:Array.from(new Uint8Array(original))};
        } finally { URL.revokeObjectURL(address); }
      }, file);
      assert.deepEqual(actual.ids, [file.id], file.name);
      assert.ok(actual.visible && actual.body.includes(file.name), 'Missing visible filename: ' + file.name);
      if (file.previewable || file.kind !== 'image') assert.ok(actual.componentVisible, 'Hidden component: ' + file.name);
      const returned = Buffer.from(actual.bytes);
      assert.deepEqual(returned, original, file.name);
      assert.equal(createHash('sha256').update(returned).digest('hex'), file.sha256, file.name);
      if (file.kind !== 'pdf') assert.equal(actual.download, file.name, file.name);
      if (file.kind === 'source') {
        assert.equal(actual.component, file.text, file.name);
        assert.ok(actual.sourceName.includes(file.name), file.name);
      }
      if (file.expectedText) assert.ok(actual.body.includes(file.expectedText), file.name);
      if (file.kind === 'markdown') assert.ok(actual.heading, file.name);
      if (file.previewable && file.kind !== 'audio') assert.ok(actual.width > 0, file.name);
      if (file.previewable && file.kind === 'audio') assert.ok(actual.duration > 0, file.name);
    }
  });
  t.diagnostic(cases.length + ' JVM-generated cards, all original bytes recovered in the browser.');
});
