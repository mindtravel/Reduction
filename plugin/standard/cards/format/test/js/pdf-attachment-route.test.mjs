import assert from 'node:assert/strict';
import test from 'node:test';
import {cardMediaPath} from '../../../../../../build/generated/webAssets/js/core/card-media.js';
import {savePdfAttachment} from '../../../../../../build/generated/webAssets/js/features/cards/multilingual-pdf/pdf-versions.js';
import {loadTranslationParts, storeTranslationParts} from '../../../../../../build/generated/webAssets/js/features/cards/multilingual-pdf/pdf-translation-storage.js';
import {withCardPage} from './browser-test.mjs';

test('CARD host paths require authored references and preserve legacy media extensions', () => {
  const id = 'f'.repeat(32);
  assert.equal(cardMediaPath('media:' + id, 'pdf'), '/card-media/file/' + id);
  assert.equal(cardMediaPath('media:' + id, 'json'), '/card-media/file/' + id);
  assert.equal(cardMediaPath('media:m0123456789ab.pdf', 'pdf'), '/card-media/m0123456789ab.pdf');
  assert.equal(cardMediaPath('media:m0123456789ab.jpg'), '/card-media/m0123456789ab.jpg');
  for (const address of [id, 'media:m0123456789ab.json', 'media:' + id + '/../a.pdf', undefined])
    assert.equal(cardMediaPath(address, 'pdf'), undefined);
});

test('PDF versions and translations stage named originals and still read legacy translation attachments', async t => {
  const writes = [];
  const staged = new Map();
  globalThis.sessionStorage = {getItem:key => staged.get(key), setItem:(key,value) => staged.set(key,value)};
  globalThis.document = {documentElement: {classList: {contains: () => false}}};
  globalThis.window = {Android: {
    cardWriteScope:() => 'c'.repeat(64),
    stageCardAttachment(name, type, base64) {
      writes.push({name, type, base64});
      return writes.length.toString(16).padStart(32, '0');
    },
  }};
  t.after(() => { delete globalThis.document; delete globalThis.window; delete globalThis.sessionStorage; });

  const bytes = Uint8Array.of(0, 255, 66);
  const pdf = savePdfAttachment(bytes, '观测版本.pdf');
  assert.equal(pdf, 'media:' + '1'.padStart(32, '0'));
  assert.deepEqual(writes[0], {name:'观测版本.pdf', type:'application/pdf', base64:'AP9C'});

  const authoringDocument = {createElement: () => ({
    dataset:{}, children:[], append(child) { this.children.push(child); },
  })};
  const pages = [[{text:'第一段', box:[.1,.2,.3,.1], size:.1, masks:[]}]];
  const links = storeTranslationParts(authoringDocument, pdf, pages).children.slice(1);
  assert.equal(writes[1].type, 'application/json');
  assert.match(writes[1].name, /\.json$/);

  const requests = [];
  t.mock.method(globalThis, 'fetch', async path => {
    requests.push(path);
    return new Response(Buffer.from(writes[1].base64, 'base64'));
  });
  assert.deepEqual(await loadTranslationParts(links, pdf, 1), pages);
  assert.deepEqual(await loadTranslationParts([{dataset:{asset:'a_m0123456789ab.json'}}], pdf, 1), pages);
  assert.deepEqual(requests, ['/card-media/file/' + '2'.padStart(32, '0'), '/card-media/m0123456789ab.json']);
  const part = JSON.parse(Buffer.from(writes[1].base64, 'base64'));
  part.pages[0][0].size = '0.1';
  writes[1].base64 = Buffer.from(JSON.stringify(part)).toString('base64');
  await assert.rejects(loadTranslationParts(links, pdf, 1), /译文附件与原页不匹配/);
});

test('editing and reloading a draft settle only confirmed or unreferenced originals', async () => {
  await withCardPage(async page => {
    const result = await page.evaluate(async () => {
      const {stageOriginalAttachment, restoreDraftAttachments, settleAttachments} = await import('/js/features/cards/attachment-insertion.js');
      const {attachmentReferences} = await import('/plugins/card/components.js');
      const id = 'a'.repeat(32), second = 'b'.repeat(32), scope = 'c'.repeat(64);
      const released = [];
      let releaseOK = false;
      window.Android = {cardWriteScope:() => scope, importCard:html => '<html><body>' + html + '</body></html>', stageCardAttachment:() => id, releaseCardAttachment:key => {
        released.push(key); return releaseOK;
      }};
      const stored = 'reduction.card.draft.id:d';
      const write = 'reduction.card.write:' + stored;
      const body = '<img data-asset="a_' + id + '"><audio data-asset="a_' + second + '">';
      const literal = '<pre><code>media:' + id + '</code></pre><!-- <a href="media:' + second + '"> -->';
      stageOriginalAttachment('a.png','image/png',new Uint8Array([42]));
      const online = window.Android;
      window.Android = {cardWriteScope() { throw Error('offline'); }};
      settleAttachments([]);
      restoreDraftAttachments(body,scope);
      let refused = false;
      try { stageOriginalAttachment('offline.png','image/png',new Uint8Array([7])); } catch { refused = true; }
      if (!refused || !sessionStorage.getItem('reduction.card.staged:' + scope)?.includes(id)) throw Error('staging lost on disconnect');
      const otherScope = 'd'.repeat(64);
      sessionStorage.setItem('reduction.card.staged:' + otherScope,JSON.stringify([id]));
      window.Android = {cardWriteScope:() => otherScope,releaseCardAttachment:() => { throw Error('wrong library'); }};
      settleAttachments([], [id], scope);
      if (!sessionStorage.getItem('reduction.card.staged:' + otherScope)?.includes(id)) throw Error('receipt applied to a different library');
      sessionStorage.removeItem('reduction.card.staged:' + otherScope);
      window.Android = online;
      localStorage.setItem(stored,JSON.stringify({name:'A', text:body, original:{text:literal}}));
      settleAttachments([]);
      sessionStorage.clear();
      restoreDraftAttachments(body,scope);
      localStorage.setItem(write,JSON.stringify({content:body,scope}));
      localStorage.removeItem(stored);
      settleAttachments([]);
      localStorage.removeItem(write);
      settleAttachments([body]);
      const whileReferenced = released.length;
      settleAttachments([literal],[second]);
      releaseOK = true;
      settleAttachments([literal]);
      return {whileReferenced, released, referenced:attachmentReferences(body + literal), remaining:sessionStorage.length};
    });
    assert.deepEqual(result, {whileReferenced:0, released:['a'.repeat(32), 'a'.repeat(32)],
      referenced:['a'.repeat(32), 'b'.repeat(32)], remaining:0});
  }, {editor:true});
});

test('the PDF picker reads modern versions and legacy images and embedded pages keep their authored numbers', async () => {
  await withCardPage(async page => {
    const result = await page.evaluate(async () => {
      const {existingPdfAttachments} = await import('/js/features/cards/multilingual-pdf/pdf-card-protocol.js');
      const {readLayout} = await import('/js/features/cards/multilingual-pdf/pdf-layout-blocks.js');
      const modern = 'f'.repeat(32);
      const group = (ref, label) => '<section data-pdf-group="g"><h3>报告</h3><p data-pdf-version><a data-asset="a_' + ref + '">' + label + '</a></p></section>';
      const doc = new DOMParser().parseFromString('<img data-asset="a_m0123456789ab.pdf" alt="旧稿">' +
        group(modern, '原文') + group(modern, '同一原件') + '<img data-asset="a_' + 'e'.repeat(32) + '">' +
        '<card-private>' + group('0'.repeat(32), '私密版本') + '</card-private>' +
        '<details><section data-pdf-page="1"></section><section data-pdf-page="2"><p data-pdf-box="[0,0,1,1]" data-pdf-masks="[]" data-pdf-size=".1">第二页</p></section></details>', 'text/html');
      const pages = readLayout(doc.querySelector('details'),2);
      if (readLayout(doc.querySelector('details'),1) !== null) throw Error('out-of-range translation page was accepted');
      const missing = new DOMParser().parseFromString('<details><section data-pdf-page="2"><p data-pdf-box="[0,0,1,1]" data-pdf-masks="[]" data-pdf-size=".1">第二页</p></section></details>', 'text/html');
      if (readLayout(missing.querySelector('details'),2) !== null) throw Error('missing translation page was accepted');
      return {options:existingPdfAttachments(doc), first:pages[0].length, second:pages[1][0].text};
    });
    assert.deepEqual(result, {options:[{reference:'m0123456789ab.pdf',label:'旧稿'},
      {reference:'f'.repeat(32),label:'报告 · 原文'}], first:0, second:'第二页'});
  }, {editor:true});
});
