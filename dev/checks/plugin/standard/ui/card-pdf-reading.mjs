// PDF originals and page images: diagram and edge numbers in docs/plugin/standard/cards/card-page-mode.md.
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import path from 'node:path';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';
import {openPreview} from '../../../support/browser/playwright-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';
import {installPreviewCardWrites} from '../../../support/browser/card-write-fixture.mjs';

const diagram = await readDocumentedMachine(new URL('../../../../../docs/plugin/standard/cards/card-page-mode.md', import.meta.url), {
  section: 'PDF 原件与阅读', labels: {
    PD01: '插入 PDF 只保存原件', PD02: '打开卡片阅读 PDF', PD03: '跳到指定页',
    PD04: '只看一页就离开阅读页', PD05: '开始全文翻译后离开阅读页',
    PD06: '翻译进行中重新打开再离开', PD07: '全文翻译完成并写回卡片',
    PD08: '阅读页内翻译完成并写回卡片', PD09: '重新打开离线卡片或读取旧页图',
  },
});

const output = process.argv[2] ? path.resolve(process.argv[2]) : null;
if (output) await fs.mkdir(output, {recursive: true});
const report = {schema: 1, status: 'running', negativeControl: null,
  specification: 'docs/plugin/standard/cards/card-page-mode.md', edges: [], scenarios: [], measurements: {}};

const escapePdf = value => value.replace(/\\/g, '\\\\').replace(/\(/g, '\\(').replace(/\)/g, '\\)');
function makePdf(pages, text) {
  let source = '%PDF-1.4\n';
  const offsets = [0];
  const add = body => {
    offsets.push(Buffer.byteLength(source, 'latin1'));
    source += (offsets.length - 1) + ' 0 obj\n' + body + '\nendobj\n';
  };
  add('<< /Type /Catalog /Pages 2 0 R >>');
  add('<< /Type /Pages /Count ' + pages + ' /Kids [' +
    Array.from({length: pages}, (_, i) => (5 + i) + ' 0 R').join(' ') + '] >>');
  add('<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>');
  const stream = 'BT /F1 14 Tf 72 720 Td (' + escapePdf(text) + ') Tj ET\n';
  add('<< /Length ' + Buffer.byteLength(stream, 'latin1') + ' >>\nstream\n' + stream + 'endstream');
  for (let i = 0; i < pages; i++) {
    add('<< /Type /Page /Parent 2 0 R /Resources << /Font << /F1 3 0 R >> >> ' +
      '/MediaBox [0 0 500 800] /Contents 4 0 R >>');
  }
  const xref = Buffer.byteLength(source, 'latin1');
  source += 'xref\n0 ' + offsets.length + '\n0000000000 65535 f \n' +
    offsets.slice(1).map(offset => String(offset).padStart(10, '0') + ' 00000 n \n').join('') +
    'trailer\n<< /Size ' + offsets.length + ' /Root 1 0 R >>\nstartxref\n' + xref + '\n%%EOF\n';
  return Buffer.from(source, 'latin1');
}

const longId = 'a'.repeat(32), secondId = 'b'.repeat(32);
const translateId = 'c'.repeat(32), openTranslateId = 'd'.repeat(32);
const legacyPage = 'mabcdef123456.pdf.p1.jpg';
const media = new Map([
  [longId, makePdf(12, 'Long sample document text for reading')],
  [secondId, makePdf(10, 'Second sample PDF text')],
  [translateId, makePdf(2, 'Translatable sample paragraph')],
  [openTranslateId, makePdf(2, 'Open translation sample')],
  [legacyPage, Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAusB9WlO0u4AAAAASUVORK5CYII=', 'base64')],
]);
const stageIds = {
  'fixture-long.pdf': longId, 'fixture-second.pdf': secondId,
  'fixture-translate.pdf': translateId, 'fixture-open.pdf': openTranslateId,
};
const cards = {
  '长文档': {purpose: 'test', text: '<!doctype html>\n<html><body><p></p></body></html>'},
  '译文样本': {purpose: 'test', text: '<!doctype html>\n<html><body><p></p></body></html>'},
  '开着译文': {purpose: 'test', text: '<!doctype html>\n<html><body><p></p></body></html>'},
  '旧页图': {purpose: '', text: '<!doctype html>\n<html><body><div class="pdf-pages">' +
    '<img src="/card-media/' + legacyPage + '" alt="旧页图"></div></body></html>'},
};

const mediaRequests = [];
const preview = await openPreview();
try {
  const page = await preview.newPage({viewport: {width: 1100, height: 850}});
  page.setDefaultTimeout(10000);
  await page.addInitScript(({settings, cards, stageIds}) => {
    window.__cards = cards;
    window.__stageIds = stageIds;
    const jobs = {starts: [], cancels: [], hold: true, pending: new Map(), next: 0};
    window.__jobs = jobs;
    window.__completeJob = (id, error) => {
      const entry = jobs.pending.get(id);
      if (!entry) return;
      jobs.pending.delete(id);
      const result = error ? {error} : {translations: entry.blocks.map(text => '译文：' + text)};
      window.dispatchEvent(new CustomEvent('reduction-card-job', {detail: {id, result: JSON.stringify(result)}}));
    };
    window.Android = {
      loadSettings: () => JSON.stringify(settings), loadHistory: () => '[]',
      hasMicPermission: () => true, chatPageState: () => true,
      stageCardAttachment: (name, type, base64) => {
        window.__stagedLength = atob(base64).length;
        return window.__stageIds[name];
      },
      releaseCardAttachment: () => true,
      cardComponents: query => {
        const {attachment} = JSON.parse(query);
        if (!attachment) return '{}';
        return JSON.stringify({html: '<section data-pdf-group="g-' + attachment.id + '">' +
          '<p data-pdf-version><a data-asset="a_' + attachment.id + '">' + attachment.name + '</a></p></section>'});
      },
      saveCardPage: () => { window.__saveCardPage = (window.__saveCardPage || 0) + 1; return true; },
      startPdfTranslation: raw => {
        const blocks = JSON.parse(raw);
        const id = 'job-' + (++jobs.next);
        jobs.starts.push({id, blocks});
        jobs.pending.set(id, {blocks});
        if (!jobs.hold) Promise.resolve().then(() => window.__completeJob(id));
        return id;
      },
      cancelPdfTranslation: id => { jobs.cancels.push(id); },
    };
  }, {settings: previewSettings(), cards, stageIds});
  await page.addInitScript(installPreviewCardWrites);
  await page.route('**/card-media/**', route => {
    const pathname = new URL(route.request().url()).pathname;
    const key = pathname.slice('/card-media/'.length);
    mediaRequests.push(pathname);
    if (key.startsWith('file/')) {
      const bytes = media.get(key.slice(5));
      return bytes ? route.fulfill({status: 200, contentType: 'application/pdf', body: bytes}) : route.fulfill({status: 404});
    }
    const bytes = media.get(key);
    return bytes ? route.fulfill({status: 200, contentType: 'image/png', body: bytes}) : route.fulfill({status: 404});
  });
  const errors = page.previewErrors;
  await page.goto(preview.origin + '/?capture=1', {waitUntil: 'load'});
  await page.waitForSelector('#splash', {state: 'hidden'});
  await page.click('#tabCards');
  await page.evaluate(async () => {
    window.cardsModule = await import('/js/features/cards/cards.js');
  });

  const attach = async (name, files) => {
    const result = await page.evaluate(async ({name, files}) => {
      const mod = window.cardsModule;
      mod.openDocument({kind: 'card', name});
      mod.editCard();
      for (const item of files) {
        const bytes = Uint8Array.from(atob(item.base64), value => value.charCodeAt(0));
        await mod.attachMedia({target: {files: [new File([bytes], item.name, {type: 'application/pdf'})], value: ''}});
      }
      const before = window.__saveCardPage || 0;
      const ok = mod.back();
      return {ok, closed: !mod.isOpen(), before, after: window.__saveCardPage || 0};
    }, {name, files});
    await page.waitForTimeout(150);
    return {...result, afterWait: await page.evaluate(() => window.__saveCardPage || 0)};
  };
  const openCard = async (name, expected) => {
    await page.evaluate(name => window.cardsModule.openDocument({kind: 'card', name}), name);
    await page.waitForSelector('#cardBody iframe');
    if (expected) await page.waitForFunction(expected => {
      const doc = document.querySelector('#cardBody iframe')?.contentDocument;
      return Boolean(doc?.body?.textContent.includes(expected));
    }, expected);
  };
  const closeCard = async () => {
    await page.evaluate(() => window.cardsModule.back());
    await page.waitForFunction(() => document.getElementById('cardPage').classList.contains('hidden'));
  };
  const reader = () => page.frameLocator('#cardBody iframe');
  const cardText = name => page.evaluate(name => window.__cards[name]?.text || '', name);

  // PD01, PD02, PD04: two long PDFs only save originals, reading draws the first page, leaving generates nothing.
  const longInsert = await attach('长文档', [
    {name: 'fixture-long.pdf', base64: media.get(longId).toString('base64')},
    {name: 'fixture-second.pdf', base64: media.get(secondId).toString('base64')},
  ]);
  assert.equal(longInsert.ok, true);
  assert.equal(longInsert.closed, true);
  assert.equal(longInsert.after, 0, diagram.location('PD01') + ' inserting PDFs must not save page images');
  await page.waitForTimeout(450);
  assert.equal(await page.evaluate(() => window.__saveCardPage || 0), 0,
    diagram.location('PD04') + ' leaving after insertion must not keep generating page images');
  const longCard = await cardText('长文档');
  assert(longCard.includes('a_' + longId) && longCard.includes('a_' + secondId),
    diagram.location('PD02') + ' both inserted originals must be referenced');
  const servedOriginal = await page.evaluate(async id => {
    const response = await fetch('/card-media/file/' + id);
    return (await response.arrayBuffer()).byteLength;
  }, longId);
  assert.equal(servedOriginal, media.get(longId).length, diagram.location('PD01') + ' original bytes stay readable');

  await openCard('长文档', 'fixture-long.pdf');
  let frame = reader();
  const longPanel = frame.locator('.card-inline-pdf').first();
  await longPanel.waitFor();
  await longPanel.locator('.pdf-page:not([hidden]) .pdf-page-image').first().waitFor();
  const firstPage = await longPanel.locator('.pdf-page:not([hidden])').evaluate(node => ({
    page: node.dataset.page, image: node.querySelector('.pdf-page-image')?.src.startsWith('data:image/png'),
  }));
  assert.deepEqual(firstPage, {page: '1', image: true}, diagram.location('PD02'));
  assert.equal(await longPanel.locator('.pdf-page').count(), 12, diagram.location('PD02'));

  // PD03: jump to page 5 and draw only that page from the same original.
  const beforeJumpReads = mediaRequests.filter(path => path === '/card-media/file/' + longId).length;
  const pageInput = longPanel.getByLabel('跳到 PDF 页');
  await pageInput.fill('5');
  await pageInput.dispatchEvent('change');
  await longPanel.locator('.pdf-page:not([hidden])[data-page="5"] .pdf-page-image').waitFor();
  assert.equal(await longPanel.locator('.pdf-page:not([hidden])').count(), 1, diagram.location('PD03'));
  assert.equal(await longPanel.locator('.pdf-page:not([hidden])').getAttribute('data-page'), '5');
  assert.equal(mediaRequests.filter(path => path === '/card-media/file/' + longId).length, beforeJumpReads,
    diagram.location('PD03') + ' jump uses the open original');
  assert.equal(await page.evaluate(() => window.__saveCardPage || 0), 0, diagram.location('PD03'));

  await closeCard();
  await page.waitForTimeout(300);
  assert.equal(await page.evaluate(() => window.__saveCardPage || 0), 0,
    diagram.location('PD04') + ' closing the reader generates no page images');
  report.measurements.longInsert = {
    pages: 12, insertedBytes: media.get(longId).length,
    saveCardPageBefore: longInsert.before, saveCardPageAfterClose: await page.evaluate(() => window.__saveCardPage || 0),
    originalReads: mediaRequests.filter(path => path === '/card-media/file/' + longId).length,
  };

  // PD09: old saved page image addresses still load, and offline reload still draws from the original.
  const legacyRequests = mediaRequests.length;
  await openCard('旧页图');
  await frame.locator('.pdf-pages img').waitFor();
  await page.waitForFunction(() => {
    const doc = document.querySelector('#cardBody iframe')?.contentDocument;
    const image = doc?.querySelector('.pdf-pages img');
    return Boolean(image?.complete && image.naturalWidth > 0);
  });
  assert(mediaRequests.slice(legacyRequests).includes('/card-media/' + legacyPage),
    diagram.location('PD09') + ' legacy page image route must still be served');

  await page.reload({waitUntil: 'load'});
  await page.waitForSelector('#splash', {state: 'hidden'});
  await page.click('#tabCards');
  await page.evaluate(async () => { window.cardsModule = await import('/js/features/cards/cards.js'); });
  const readsBeforeReloadOpen = mediaRequests.filter(path => path === '/card-media/file/' + longId).length;
  await openCard('长文档', 'fixture-long.pdf');
  frame = reader();
  await frame.locator('.pdf-page:not([hidden]) .pdf-page-image').first().waitFor();
  assert(mediaRequests.filter(path => path === '/card-media/file/' + longId).length > readsBeforeReloadOpen,
    diagram.location('PD09') + ' reopened offline card reads the stored original');
  await closeCard();
  report.scenarios.push([{event: 'PD01', state: 'Idle'}, {event: 'PD02', state: 'Reading'},
    {event: 'PD03', state: 'Reading'}, {event: 'PD04', state: 'Idle'}]);
  report.scenarios.push([{event: 'PD09', state: 'Idle'}]);

  // Background translation: leaving the reader does not cancel the full-text task.
  await attach('译文样本', [{name: 'fixture-translate.pdf', base64: media.get(translateId).toString('base64')}]);
  await openCard('译文样本', 'fixture-translate.pdf');
  frame = reader();
  await frame.locator('.card-inline-pdf').waitFor();
  await frame.locator('.card-inline-pdf .pdf-options').evaluate(el => { el.open = true; });
  await page.evaluate(() => { window.__jobs.hold = true; });
  await frame.getByRole('button', {name: '翻译为中文'}).click();
  await page.waitForFunction(() => window.__jobs.starts.length === 1);
  await closeCard();
  await page.waitForTimeout(150);
  assert.deepEqual(await page.evaluate(() => window.__jobs.cancels), [],
    diagram.location('PD05') + ' leaving the reader must not cancel translation');
  assert.equal((await cardText('译文样本')).includes('data-pdf-translation'), false,
    diagram.location('PD05') + ' translation is still running in the background');
  report.scenarios.push([{event: 'PD02', state: 'Reading'}, {event: 'PD05', state: 'Background'}]);

  // Replace the mounted reader by opening another card: the translation belongs to the card, not the page.
  await openCard('长文档', 'fixture-long.pdf');
  await reader().locator('.pdf-page:not([hidden]) .pdf-page-image').first().waitFor();
  await closeCard();
  await page.waitForTimeout(100);
  assert.deepEqual(await page.evaluate(() => window.__jobs.cancels), [],
    diagram.location('PD05') + ' replacing the reader must not cancel translation');
  assert.equal(await page.evaluate(() => window.__jobs.starts.length), 1,
    diagram.location('PD05') + ' replacing the reader must not start another translation');

  // PD06: reopen and leave while the same translation is still running; no new request is started.
  await openCard('译文样本', 'fixture-translate.pdf');
  frame = reader();
  await frame.locator('.card-inline-pdf').waitFor();
  await frame.locator('.card-inline-pdf .pdf-options').evaluate(el => { el.open = true; });
  const pendingButton = frame.getByRole('button', {name: '停止翻译'});
  await pendingButton.waitFor();
  assert.equal(await page.evaluate(() => window.__jobs.starts.length), 1,
    diagram.location('PD06') + ' reopening must reuse the running translation');
  await closeCard();
  await page.waitForTimeout(100);
  assert.deepEqual(await page.evaluate(() => window.__jobs.cancels), [],
    diagram.location('PD06') + ' leaving again must not cancel the shared task');
  assert.equal(await page.evaluate(() => window.__jobs.starts.length), 1,
    diagram.location('PD06') + ' leaving again must not start a second task');

  // PD07: finish after the reader closed; the card receives the translation and reopens with it.
  await page.evaluate(() => {
    window.__jobs.hold = false;
    const first = window.__jobs.starts[0].id;
    window.__completeJob(first);
  });
  await page.waitForFunction(() => {
    const text = window.__cards['译文样本']?.text || '';
    return text.includes('data-pdf-translation') && text.includes('译文：');
  });
  const completedStarts = await page.evaluate(() => window.__jobs.starts.length);
  assert.equal(completedStarts, 2, diagram.location('PD07') + ' two translated pages mean two page requests');
  await openCard('译文样本', 'fixture-translate.pdf');
  frame = reader();
  await frame.locator('.card-inline-pdf').waitFor();
  await frame.locator('.pdf-page:not([hidden]) [lang="zh-CN"]').first().waitFor();
  assert.match(await frame.locator('.pdf-page:not([hidden])').textContent(), /译文：/, diagram.location('PD07'));
  await closeCard();
  report.scenarios.at(-1).push({event: 'PD06', state: 'Background'}, {event: 'PD07', state: 'Idle'});

  // PD08: finish while the reader stays open; the page shows the translation and the card is written.
  await attach('开着译文', [{name: 'fixture-open.pdf', base64: media.get(openTranslateId).toString('base64')}]);
  await openCard('开着译文', 'fixture-open.pdf');
  frame = reader();
  await frame.locator('.card-inline-pdf').waitFor();
  await frame.locator('.card-inline-pdf .pdf-options').evaluate(el => { el.open = true; });
  const openStartsBefore = await page.evaluate(() => {
    window.__jobs.hold = true;
    return window.__jobs.starts.length;
  });
  await frame.getByRole('button', {name: '翻译为中文'}).click();
  await page.waitForFunction(count => window.__jobs.starts.length === count + 1, openStartsBefore);
  await page.evaluate(count => {
    window.__jobs.hold = false;
    window.__completeJob(window.__jobs.starts[count].id);
  }, openStartsBefore);
  await page.waitForFunction(() => (window.__cards['开着译文']?.text || '').includes('data-pdf-translation'));
  await frame.locator('.pdf-page:not([hidden]) [lang="zh-CN"]').first().waitFor();
  assert.match(await frame.locator('.pdf-page:not([hidden])').textContent(), /译文：/, diagram.location('PD08'));
  await closeCard();
  report.scenarios.push([{event: 'PD02', state: 'Reading'}, {event: 'PD08', state: 'Reading'}, {event: 'PD04', state: 'Idle'}]);

  let negativeControl = null;
  try {
    diagram.machine.verifyTrace([{event: 'PD05', state: 'Reading'}], {});
  } catch (error) { negativeControl = error.message; }
  assert.match(negativeControl ?? '', /card-page-mode\.md:\d+ \[PD05\]/,
    'a wrong observation must name the document and edge');
  if (errors.length) throw new Error('page errors: ' + errors.join(' | '));
  const covered = diagram.machine.verifyCoverage(report.scenarios).sort();
  assert.deepEqual(covered, ['PD01', 'PD02', 'PD03', 'PD04', 'PD05', 'PD06', 'PD07', 'PD08', 'PD09']);
  report.edges = covered;
  report.negativeControl = null;
  report.status = 'passed';
  console.log('PASS card PDF reading ' + covered.join(' '));
  console.log(JSON.stringify(report.measurements.longInsert));
} catch (error) {
  report.status = 'failed';
  report.error = String(error?.message ?? error);
  throw error;
} finally {
  await preview.close();
  if (output) await fs.writeFile(path.join(output, 'report.json'), JSON.stringify(report, null, 2) + '\n');
}
