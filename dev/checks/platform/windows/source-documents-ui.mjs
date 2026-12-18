import { hostCards } from '../../support/card-write-fixture.cjs';
import settingsFixture from '../../support/desktop/settings-fixture.cjs';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { readFile, writeFile } from 'node:fs/promises';
import { createRequire } from 'node:module';
import path from 'node:path';
import { verifyCardDirectory } from '../../plugin/standard/ui/card-directory-interactions.mjs';

const require = createRequire(new URL('../../package.json', import.meta.url));

function twoPagePdf() {
  const stream = color => {
    const drawing = color + ' rg 0 0 100 100 re f\n';
    return '<< /Length ' + drawing.length + ' >>\nstream\n' + drawing + 'endstream';
  };
  const objects = [
    '<< /Type /Catalog /Pages 2 0 R >>',
    '<< /Type /Pages /Kids [3 0 R 4 0 R] /Count 2 >>',
    '<< /Type /Page /Parent 2 0 R /MediaBox [0 0 100 100] /Contents 5 0 R >>',
    '<< /Type /Page /Parent 2 0 R /MediaBox [0 0 100 100] /Contents 6 0 R >>',
    stream('1 0 0'), stream('0 0 1'),
  ];
  let pdf = '%PDF-1.4\n';
  const offsets = objects.map((object, index) => {
    const offset = pdf.length;
    pdf += (index + 1) + ' 0 obj\n' + object + '\nendobj\n';
    return offset;
  });
  const xref = pdf.length;
  pdf += 'xref\n0 7\n0000000000 65535 f \n';
  for (const offset of offsets) pdf += String(offset).padStart(10, '0') + ' 00000 n \n';
  return pdf + 'trailer\n<< /Size 7 /Root 1 0 R >>\nstartxref\n' + xref + '\n%%EOF\n';
}

export async function verifySourceDocuments(host, writable, readonly) {
  const markdown = path.join(writable, 'notes.md');
  const original = '\uFEFF# Notes\r\n\r\n<script>literal text</script>\r\n';
  await writeFile(markdown, original);
  await writeFile(path.join(readonly, 'notes.md'), original);
  await writeFile(path.join(writable, 'restricted', 'notes.md'), original);
  await writeFile(path.join(readonly, 'sample.pdf'), twoPagePdf());
  const cardName = '打开入口验收';
  const linkedCard = '打开链接验收';
  assert(await hostCards(host).put(cardName, 'fixture', '<p>打开入口卡片正文</p>'));
  assert(await hostCards(host).put(linkedCard, 'fixture', '<p>链接卡片正文</p>'));
  const catalog = JSON.parse(await host.call('listCards',[]));
  const key = title => catalog.find(card => card.name === title).id;
  const {launch} = require('puppeteer-core');
  const browser = await launch({
    executablePath: process.env.REDUCTION_TEST_BROWSER || process.env.CHROME_PATH || '/usr/bin/google-chrome',
    headless: true,
    args: ['--no-sandbox', '--disable-dev-shm-usage'],
  });
  const errors = [];
  const open = async (mount, file, prepare) => {
    const context = await browser.createBrowserContext();
    const page = await context.newPage();
    await prepare?.(page);
    page.setDefaultTimeout(6500);
    page.setDefaultNavigationTimeout(20000);
    page.on('pageerror', error => errors.push(error.message));
    await page.setViewport({width:1200,height:850});
    await page.goto(host.base, {waitUntil:'domcontentloaded'});
    await page.waitForSelector('#splash', {hidden:true});
    await page.click('#tabCards');
    const row = (kind, relative) => '[data-key=' + JSON.stringify(kind + ':' + JSON.stringify(['shortcut',mount,relative])) + ']';
    await page.click(row('source',''));
    const parts = file.split('/');
    for (let count = 1; count < parts.length; count++) {
      await page.click(row('source', parts.slice(0, count).join('/')));
    }
    await page.click(row('file',file));
    return page;
  };
  const editButton = '#cardSourceEdit';
  const editor = '.source-editor textarea';
  const status = '.source-editor [role="status"]';
  const clickButton = (page, label) => page.evaluate(label => {
    const button = [...document.querySelectorAll('dialog[open] button')].find(button => button.textContent === label);
    if (!button) throw Error('Missing button: ' + label);
    button.click();
  }, label);
  const saved = page => page.waitForSelector('.source-editor', {hidden:true});
  const opened = (page,name) => page.waitForFunction(
    title=>document.querySelector('#cardLivePreview iframe')?.cardName===title,{},key(name));
  const append = async (page, text) => {
    await page.click(editor);
    await page.keyboard.down('Control');
    await page.keyboard.press('End');
    await page.keyboard.up('Control');
    await page.keyboard.type(text);
  };
  try {
    const first = await open('Writable', 'notes.md');
    await first.waitForFunction(() => {
      const source = document.querySelector('#cardLivePreview iframe')?.contentDocument?.querySelector('pre[data-card-source]');
      return source?.textContent.includes('<script>literal text</script>') && !source.querySelector('script');
    });
    await first.waitForSelector(editButton, {visible:true});
    const reader = '#cardSourceReader';
    assert.deepEqual(await first.$$eval(reader + ' option', options=>options.map(option=>option.value)),
      ['source-text','source-markdown']);
    await first.select(reader,'source-markdown');
    await first.waitForFunction(() => {
      const doc = document.querySelector('#cardLivePreview iframe')?.contentDocument;
      return doc?.querySelector('h1') && !doc.querySelector('script');
    });
    assert.equal(await first.evaluate(() => localStorage.getItem('reduction.documentReader.markdown')), 'source-markdown');
    await first.select(reader,'source-text');
    const fallback = await open('Readonly', 'notes.md', page => page.evaluateOnNewDocument(() => {
      localStorage.setItem('reduction.documentReader.markdown','source-retired');
    }));
    await fallback.waitForFunction(() =>
      document.querySelector('#cardLivePreview [role="status"]')?.textContent.includes('正在使用原文'));
    assert.equal(await fallback.$eval(reader, select => select.value), 'source-text');
    assert.deepEqual(await fallback.$$eval(reader + ' option', options => options.map(option => option.value)),
      ['source-text', 'source-markdown']);
    assert.equal(await fallback.evaluate(() => localStorage.getItem('reduction.documentReader.markdown')), 'source-retired');
    await fallback.close();
    const second = await open('Writable', 'notes.md');
    for (const page of [first,second]) {
      await page.click(editButton);
      await page.waitForSelector(editor,{visible:true});
      await append(page, page === first ? 'First window' : 'Second window');
    }
    await first.evaluate(name=>window.Native.onOpenCard(name),cardName);
    assert.equal(await first.$eval(editButton,element=>element.hidden),false,
      'A native open request must keep the active mounted document while the editor has a draft');
    assert.match(await first.$eval(editor,element=>element.value),/First window$/);
    await clickButton(first, '保存文件');
    await saved(first);
    assert.equal(await readFile(markdown, 'utf8'),original+'First window');
    await clickButton(second, '保存文件');
    await second.waitForFunction(selector=>document.querySelector(selector)?.textContent.includes('文件已有新版本'),{},status);
    assert.match(await second.$eval(editor, element=>element.value),/Second window$/);
    assert.equal(await readFile(markdown, 'utf8'),original+'First window');
    await second.click('.source-editor summary');
    assert.match(await second.$eval('.source-editor details pre',element=>element.textContent),/First window$/);
    await clickButton(second, '以此版本为基准继续编辑');
    await second.keyboard.press('Escape');
    await second.waitForSelector(editor,{visible:true});
    await append(second, '\nFirst window');
    await clickButton(second, '保存文件');
    await saved(second);
    assert.equal(await readFile(markdown, 'utf8'),original+'Second window\r\nFirst window');

    const restricted = await open('Readonly', 'notes.md');
    assert.equal(await restricted.$eval(editButton,element=>element.hidden),true);
    const revision = createHash('sha256').update(original).digest('hex');
    assert.equal(await host.call('saveCardSource',['Readonly','notes.md',revision,'modified']), 'read-only');
    assert.equal(await readFile(path.join(readonly,'notes.md'),'utf8'),original);
    const nested = await open('Writable', 'restricted/notes.md');
    assert.equal(await nested.$eval(editButton,element=>element.hidden),true);
    assert.equal(await host.call('saveCardSource',['Writable','restricted/notes.md',revision,'modified']), 'read-only');
    assert.equal(await readFile(path.join(writable,'restricted','notes.md'),'utf8'),original);

    const pdf = await open('Readonly', 'sample.pdf');
    assert.equal(await pdf.$eval(editButton,element=>element.hidden),true);
    assert.equal(await pdf.$eval('#cardSourceReader',element=>element.hidden),true);
    const pdfStatus = '.source-pdf [role="status"]';
    await pdf.waitForFunction(selector=>document.querySelector(selector)?.textContent === '第 1 / 2 页',{},pdfStatus);
    const pixel = () => pdf.$eval('.source-pdf canvas',canvas=>[...canvas.getContext('2d').getImageData(20,20,1,1).data]);
    assert.deepEqual(await pixel(),[255,0,0,255]);
    const next = '.source-pdf button:last-of-type';
    await pdf.click(next);
    await pdf.waitForFunction(selector=>document.querySelector(selector)?.textContent === '第 2 / 2 页',{},pdfStatus);
    assert.deepEqual(await pixel(),[0,0,255,255]);

    await first.click(editButton);
    await first.waitForSelector(editor,{visible:true});
    await append(first, 'unsaved');
    const settings = JSON.parse(await host.call('loadSettings',[]));
    settings.agentDirectories.find(grant=>grant.path === writable).access = 'read';
    assert(await settingsFixture.saveSettings(host.call.bind(host),settings));
    await clickButton(first,'保存文件');
    await first.waitForFunction(selector=>document.querySelector(selector)?.textContent.includes('文件已不可写'),{},status);
    assert.match(await first.$eval(editor,element=>element.value),/unsaved$/);
    assert.equal(await readFile(markdown,'utf8'),original+'Second window\r\nFirst window');
    await clickButton(first, '放弃修改');
    await saved(first);
    await first.evaluate(name=>window.Native.onOpenCard(name),cardName);
    await opened(first,cardName);
    const frame = await (await first.$('#cardLivePreview iframe')).contentFrame();
    await frame.waitForSelector('p');
    await frame.click('p');
    await first.waitForSelector('#cardEditor:not(.hidden)');
    const edit = () => {
      const text = document.getElementById('cardText');
      text.dispatchEvent(new Event('input',{bubbles:true}));
    };
    await first.evaluate((linkedCard) => {
      const store = Storage.prototype.setItem;
      Storage.prototype.setItem = function(key, value) {
        if (key.startsWith('reduction.card.draft.id:')) throw new DOMException('fixture quota', 'QuotaExceededError');
        return store.call(this,key,value);
      };
      window.restoreFixtureStorage = () => { Storage.prototype.setItem = store; };
      const text = document.getElementById('cardText');
      text.value += '<p>未落盘的编辑</p>';
      text.dispatchEvent(new Event('input',{bubbles:true}));
      const history = JSON.stringify([{id:'opening-msa',at:1,role:'assistant',content:'[查看卡片](#card='+encodeURIComponent(linkedCard)+')'}]);
      window.Android = new Proxy(window.Android, {
        get(target, method) {return method==='loadHistory'?()=>history:Reflect.get(target,method);}
      });
      window.Native.onHistoryChanged();
    },key(linkedCard));
    await first.click('#tabStream');
    const chatLink = '.assistant .bubble a[href^="#card="]';
    await first.click(chatLink);
    assert.match(await first.$eval('#cardText',input=>input.value),/未落盘的编辑/);
    await first.waitForFunction(()=>document.querySelector('#cardEditor:not(.hidden)'));
    await first.evaluate(()=>window.restoreFixtureStorage());
    await first.evaluate(edit);
    await first.waitForFunction(id=>!localStorage.getItem('reduction.card.draft.id:'+id),{},key(cardName));
    await first.click(chatLink);
    await opened(first,linkedCard);
    assert.match(await host.call('readCard',[cardName]),/未落盘的编辑/);
    await verifyCardDirectory(browser,host.base);
    assert.deepEqual(errors,[]);
    console.log('PASS mounted Markdown and PDF, stale-save and authorization checks, native open preserves a mounted draft, chat open preserves an in-memory card draft and works on retry');
  } finally {
    await browser.close();
  }
}
