import { hostCards } from '../../support/card-write-fixture.cjs';
import assert from 'node:assert/strict';
import {createHash, randomUUID} from 'node:crypto';
import {createRequire} from 'node:module';

const require = createRequire(new URL('../../package.json', import.meta.url));
const desktop = {width:1120, height:900, isMobile:false, hasTouch:false};
const narrow = {width:390, height:844, isMobile:true, hasTouch:true};

// Runs in the top document. A text range can have layout even when another surface covers it.
function visibleCardText(marker) {
  const frame = document.querySelector('#cardBody iframe');
  const doc = frame?.contentDocument;
  const visible = element => element?.checkVisibility({opacityProperty:true, visibilityProperty:true});
  if (!doc?.body || !visible(frame) || visible(document.querySelector('#settingsSheet'))) return false;

  const box = frame.getBoundingClientRect();
  const sx = box.width / frame.offsetWidth, sy = box.height / frame.offsetHeight;
  const originX = box.left + frame.clientLeft * sx, originY = box.top + frame.clientTop * sy;
  const view = window.visualViewport;
  const vx = view?.offsetLeft ?? 0, vy = view?.offsetTop ?? 0;
  const width = view?.width ?? window.innerWidth, height = view?.height ?? window.innerHeight;
  const walker = doc.createTreeWalker(doc.body, NodeFilter.SHOW_TEXT);
  const range = doc.createRange();
  for (let text = walker.nextNode(); text; text = walker.nextNode()) {
    // The reader can put a copy button in the same block. Measure only the seeded glyphs.
    const offset = text.data.indexOf(marker);
    if (offset < 0 || !visible(text.parentElement) ||
        text.parentElement.closest('button,script,style,[hidden],[aria-hidden="true"]')) continue;
    const readingBlock = text.parentElement.closest('p,li,blockquote,pre,h1,h2,h3,h4,h5,h6') ?? text.parentElement;
    range.setStart(text, offset);
    range.setEnd(text, offset + marker.length);
    for (const line of range.getClientRects()) {
      const left = Math.max(vx, originX + Math.max(0, line.left) * sx);
      const right = Math.min(vx + width, originX + Math.min(frame.clientWidth, line.right) * sx);
      const top = Math.max(vy, originY + Math.max(0, line.top) * sy);
      const bottom = Math.min(vy + height, originY + Math.min(frame.clientHeight, line.bottom) * sy);
      if (right - left < 6 || bottom - top < 6) continue;
      const y = (top + bottom) / 2;
      for (const ratio of [0.5, 0.25, 0.75]) {
        const x = Math.min(right - 2, Math.max(left + 2, left + (right - left) * ratio));
        const framePoint = (x, y) => ({x:(x - originX) / sx, y:(y - originY) / sy});
        const clear = [[0,0], [-2,-2], [2,-2], [-2,2], [2,2]].every(([dx,dy]) => {
          const point = framePoint(x + dx, y + dy);
          const outer = document.elementFromPoint(x + dx, y + dy);
          const inner = doc.elementFromPoint(point.x, point.y);
          return outer === frame && visible(inner) && readingBlock.contains(inner) && inner.contains(text);
        });
        if (clear) {
          const point = framePoint(x, y);
          return {text:range.toString(), textElement:text.parentElement.tagName, topPoint:{x,y}, framePoint:point,
            topHit:document.elementFromPoint(x,y).tagName, frameHit:doc.elementFromPoint(point.x,point.y).tagName,
            viewport:{left:vx,top:vy,width,height}, lineViewportIntersection:{left,top,right,bottom}, unobstructedSamples:5};
        }
      }
    }
  }
  return false;
}

export async function runCardJourney({page, host, step, viewport}) {
  await page.setViewport(viewport);
  const press = selector => viewport.hasTouch ? page.tap(selector) : page.click(selector);
  const sample = randomUUID().slice(0, 8);
  const name = '移动样本-' + sample;
  const source = '草稿/' + name;
  const folder = '归档';
  const target = folder + '/' + name;
  const marker = '保留原文和已有链接 · ' + sample;
  const dialog = 'dialog.card-lifecycle-dialog[open]';
  const destination = dialog + ' select[aria-label="目标目录"]';
  let cardId, originalDocument, trashId, reloadedPath, visibleText;

  const liveCards = async () => JSON.parse(await host.call('listCards', []));
  const trash = async () => JSON.parse(await host.call('listTrashedCards', []));
  const resolve = path => host.call('resolveCardLink', [path]);

  async function finishStartup() {
    await page.waitForSelector('#splash', {hidden:true});
    if (await page.$eval('#settingsSheet', sheet => !sheet.classList.contains('hidden'))) await press('#closeSettings');
    await page.waitForSelector('#settingsSheet', {hidden:true});
  }

  async function assertLive(path) {
    const rows = (await liveCards()).filter(card => card.id === cardId);
    assert.deepEqual(rows.map(card => card.name), [path], 'active directory entry must keep its original ID');
    assert.equal(await resolve(path), cardId);
    assert.equal(await resolve(source), cardId, 'original link must still resolve');
    assert.equal(await host.call('readCard', [cardId]), originalDocument);
    assert(!(await trash()).some(card => card.id === cardId), 'live card must be outside the trash');
    return rows[0].name;
  }

  async function assertOpen(path) {
    await page.waitForSelector('#cardCrumbs', {visible:true});
    await page.waitForSelector('#cardBody iframe', {visible:true});
    await page.waitForFunction((path, marker) =>
      document.querySelector('#cardCrumbs')?.title === path &&
      document.querySelector('#cardBody iframe')?.contentDocument?.body?.innerText.includes(marker),
    {}, path, marker);
  }

  async function chooseDestination() {
    await press('#cardMove');
    await page.waitForSelector(destination, {visible:true});
    assert.equal(await page.$eval(destination, select => select.value), '草稿');
    await page.select(destination, folder);
    assert.equal(await page.$eval(destination, select => select.value), folder);
  }

  // The trash lives in the directory's collapsed "More" menu.
  async function openTrash() {
    await page.waitForSelector('.card-library-more summary', {visible:true});
    if (!(await page.$eval('.card-library-more', menu => menu.open))) await press('.card-library-more summary');
    await page.waitForSelector('#openCardTrash', {visible:true});
    await press('#openCardTrash');
  }

  async function openDirectoryCard() {
    const directory = '#cardList [data-folder="' + folder + '"]';
    await page.waitForSelector(directory, {visible:true});
    if (await page.$eval(directory, row => row.getAttribute('aria-expanded') === 'false')) await press(directory);
    const row = '#cardList [data-key="card:' + cardId + '"]';
    await page.waitForSelector(row, {visible:true});
    assert((await page.$eval(row, button => button.innerText)).includes(name));
    await press(row);
    await assertOpen(target);
  }

  await step('打开合成卡片并核对正文', async () => {
    // A configured local fixture avoids the application's deferred first-run settings prompt.
    const origin = new URL(host.base);
    assert(['127.0.0.1','localhost','[::1]'].includes(origin.hostname), 'use an isolated loopback host');
    const original = JSON.parse(await host.call('loadSettings', []));
    const settings = structuredClone(original);
    const api = {model:'synthetic-card-journey', baseUrl:origin.origin + '/unused-fixture-model/v1', key:''};
    Object.assign(settings.roleModels.assistant, {plugin:'deepseek', deepseek:api});
    assert(await host.call('saveSettings', [JSON.stringify({original, settings})]));
    const role = JSON.parse(await host.call('loadSettings', [])).roleModels.assistant;
    assert.equal(role.plugin, 'deepseek');
    assert.deepEqual([role.deepseek.model, role.deepseek.baseUrl, role.deepseek.key], [api.model, api.baseUrl, '']);
    assert(await hostCards(host).put(source, '', '<html><body><p>' + marker + '</p></body></html>'));
    assert(await hostCards(host).put(folder + '/目录样本-' + sample, '', '目录样本'));
    cardId = await resolve(source);
    assert(cardId && cardId !== source);
    originalDocument = await host.call('readCard', [cardId]);
    assert.equal(typeof originalDocument, 'string');
    assert(originalDocument.includes(marker), 'stored document must contain the seeded text');
    await page.goto(host.base + '/?view=card&card=' + encodeURIComponent(cardId), {waitUntil:'domcontentloaded'});
    await finishStartup();
    await assertOpen(source);
    await assertLive(source);
  });

  await step('选中目标后取消移动，原路径仍在', async () => {
    await chooseDestination();
    await press(dialog + ' header button');
    await page.waitForSelector(dialog, {hidden:true});
    await assertOpen(source);
    await assertLive(source);
    assert.equal(await resolve(target), '', 'cancelling must not create a destination link');
  });

  await step('移动到归档并验证原链接', async () => {
    await chooseDestination();
    await press(dialog + ' > button');
    await page.waitForSelector(dialog, {hidden:true});
    await assertOpen(target);
    await assertLive(target);
  });

  await step('删除前从目录重开，回收站仍为空', async () => {
    await press('#cardBackToDirectory');
    await openTrash();
    await page.waitForSelector(dialog, {visible:true});
    assert.equal(await page.$eval(dialog + ' > div', rows => rows.innerText.trim()), '回收站为空');
    await assertLive(target);
    await press(dialog + ' header button');
    await page.waitForSelector(dialog, {hidden:true});
    await openDirectoryCard();
  });

  await step('删除卡片并核对回收站条目', async () => {
    await press('#cardDelete');
    await page.waitForSelector('.card-library-more summary', {visible:true});
    assert(!(await liveCards()).some(row => row.id === cardId));
    assert.equal(await resolve(source), '');
    assert.equal(await resolve(target), '');
    const deleted = (await trash()).filter(row => row.id === cardId);
    assert.deepEqual(deleted.map(row => row.path), [target]);
    trashId = deleted[0].trashId;
    assert(trashId);
    await openTrash();
    await page.waitForSelector(dialog + ' > div button', {visible:true});
    assert.deepEqual(await page.$$eval(dialog + ' > div span', labels => labels.map(label => label.innerText)), [target]);
  });

  await step('恢复原卡并从目录打开', async () => {
    // The isolated trash contains exactly the row verified above.
    assert.equal(await page.$eval(dialog + ' > div button', button => button.innerText.trim()), '恢复');
    await press(dialog + ' > div button');
    await page.waitForFunction(selector => document.querySelector(selector)?.innerText.trim() === '回收站为空', {}, dialog + ' > div');
    await assertLive(target);
    await press(dialog + ' header button');
    await page.waitForSelector(dialog, {hidden:true});
    await openDirectoryCard();
  });

  await step('重新加载后验证路径、ID 和合成正文', async () => {
    await page.reload({waitUntil:'domcontentloaded'});
    await finishStartup();
    await assertOpen(target);
    reloadedPath = await assertLive(target);
    const proof = await page.waitForFunction(visibleCardText, {polling:'raf'}, marker);
    try { visibleText = await proof.jsonValue(); } finally { await proof.dispose(); }
    assert.equal(visibleText.text, marker);
    assert.equal(visibleText.topHit, 'IFRAME');
  });

  return {cardId, sourcePath:source, movedPath:target, trashId, reloadedPath, seededText:marker, visibleText,
    documentSha256:createHash('sha256').update(originalDocument).digest('hex')};
}

export async function verifyCardLifecycle(host) {
  const browser = await require('puppeteer-core').launch({
    executablePath:process.env.REDUCTION_TEST_BROWSER || '/usr/bin/google-chrome',
    args:['--no-sandbox','--disable-dev-shm-usage'], headless:true
  });
  try {
    for (const viewport of [desktop, narrow]) {
      const page = await browser.newPage();
      try {
        await runCardJourney({host, page, viewport, step:(_label, check) => check()});
        if (viewport === desktop) await verifyEditorReceiptRecovery(page, host);
      } finally { await page.close(); }
    }
    console.log('PASS real move, trash, restore and old path link resolving to the same card ID at desktop and touch widths');
  } finally { await browser.close(); }
}

async function verifyEditorReceiptRecovery(page, host) {
  const title = '断线重试-' + randomUUID().slice(0, 8);
  const first = '<!doctype html><html><body><p>首次提交的草稿</p></body></html>';
  const later = '<!doctype html><html><body><p>首次提交的草稿</p><p>等待结果时补写的段落</p></body></html>';
  await page.evaluate(async (name, content) => {
    const bridge = window.Android;
    window.Android = new Proxy(bridge, {get(target, method) {
      if (method !== 'submitCardWrite') return target[method];
      return raw => {
        target[method](raw);
        window.Android = bridge;
        throw Error('fixture dropped the success response after the real write');
      };
    }});
    const editor = await import('/js/features/cards/cards.js');
    editor.newCard();
    document.getElementById('cardNameInput').value = name;
    const text = document.getElementById('cardText');
    text.value = content;
    text.dispatchEvent(new Event('input', {bubbles:true}));
  }, title, first);
  await page.waitForFunction(() => document.getElementById('cardSaveState')?.textContent.includes('待核对'));
  const matches = async () => JSON.parse(await host.call('listCards', [])).filter(card => card.name === title);
  const rows = await matches();
  assert.equal(rows.length, 1);
  const id = rows[0].id;

  await page.$eval('#cardText', (area, content) => {
    area.value = content;
    area.dispatchEvent(new Event('input', {bubbles:true}));
  }, later);
  await page.reload({waitUntil:'domcontentloaded'});
  await page.waitForSelector('#splash', {hidden:true});
  await page.waitForSelector('#cardSaveState button', {visible:true});
  assert.match(await page.$eval('#cardText', area => area.value), /等待结果时补写的段落/);
  await page.click('#cardSaveState button');
  try {
    await page.waitForFunction(() => document.getElementById('cardSaveState')?.textContent === '已自动保存', {timeout:8000});
  } catch (error) {
    const state = await page.evaluate(() => ({
      status:document.getElementById('cardSaveState').textContent,
      path:document.getElementById('cardNameInput').value,
      draftKeys:Object.keys(localStorage).filter(key => key.startsWith('reduction.card.')),
    }));
    throw new Error('Retry editor state ' + JSON.stringify(state), {cause:error});
  }
  assert.deepEqual((await matches()).map(card => card.id), [id]);
  assert.match(await host.call('readCard', [id]), /等待结果时补写的段落/);
  console.log('PASS editor restored a lost create receipt after reload and saved later typing on the original card');
}
