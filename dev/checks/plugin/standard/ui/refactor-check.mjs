// Focused interaction check for the persistent composer and the live refactor card.
// It runs the real page with a stand-in bridge; it does not replace run.js.
import http from 'node:http';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { readAsset } from '../../../support/browser/read-asset.mjs';
import puppeteer from 'puppeteer-core';
import { previewSettings } from '../../../support/browser/settings-fixture.mjs';
import { installPreviewCardWrites } from '../../../support/browser/card-write-fixture.mjs';
import { previewTaskActivity } from '../../../support/browser/browser-fixture.mjs';

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, '../../../../../build/generated/webAssets');
const desktopCss = path.resolve(here, '../../../../../platform/windows/resources/desktop.css');
const chrome = process.env.CHROME_PATH || '/usr/bin/google-chrome';
const mime = { '.html': 'text/html; charset=utf-8', '.css': 'text/css; charset=utf-8', '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8', '.png': 'image/png', '.woff': 'font/woff', '.woff2': 'font/woff2', '.ttf': 'font/ttf' };

const server = http.createServer((req, res) => {
  const requestPath = decodeURIComponent((req.url || '/').split('?')[0]);
  const file = path.resolve(root, '.' + (requestPath === '/' ? '/index.html' : requestPath));
  if (!file.startsWith(root)) return res.writeHead(403).end();
  readAsset(root, file, (error, data) => {
    if (error) return res.writeHead(404).end('not found');
    res.writeHead(200, { 'Content-Type': mime[path.extname(file)] || 'application/octet-stream' });
    res.end(data);
  });
});
await new Promise(resolve => server.listen(8767, '127.0.0.1', resolve));

const browser = await puppeteer.launch({ executablePath: chrome, headless: 'new', args: ['--no-sandbox', '--disable-dev-shm-usage'] });
const page = await browser.newPage();
await page.setViewport({ width: 412, height: 915, deviceScaleFactor: 2, isMobile: true, hasTouch: true });
const errors = [];
page.on('pageerror', error => errors.push(error.message));
page.on('console', message => { if (message.type() === 'error') errors.push(message.text()); });

await page.evaluateOnNewDocument((settings, emptyActivity) => {
  window.__cards = { 卡片: { purpose: '测试', text: '<h2>标题</h2><p>正文</p>' } };
  window.Android = {
    loadSettings: () => JSON.stringify(window.__savedSettings ?? settings),
    saveSettings: () => true,
    loadHistory: () => '[]',
    canShareCard: () => true,
    copyText: () => {},
    lockCard: (name, locked) => { window.__cards[name].prompt = locked; return true; },
    requestMicPermission: () => setTimeout(() => window.Native.onMicPermission(true), 1),
    voiceState: () => '{"state":"IDLE"}',
    submitText: (text) => { (window.__sentTexts ||= []).push(text); return true; },
    agentActivity: () => emptyActivity,
    pcConnected: () => true,
    updateState: () => 'idle',
    getAppInfo: () => ''
  };
}, previewSettings({pcHost:'desktop', webSearchEnabled:false, calculatorEnabled:false}), previewTaskActivity());
await page.evaluateOnNewDocument(installPreviewCardWrites);

await page.goto('http://127.0.0.1:8767/', { waitUntil: 'networkidle0' });
await page.waitForFunction(() => Object.keys(window.__cards || {}).every(name =>
  Array.from(document.querySelectorAll('#cardList .card-row')).some(row => row.dataset.name === name)
) && document.querySelector('#cardList .card-row'));

const result = await page.evaluate(async (activity, emptyActivity) => {
  const hidden = id => document.getElementById(id).classList.contains('hidden');
  document.getElementById('micBtn').dispatchEvent(new PointerEvent('pointerdown', { bubbles: true }));
  window.dispatchEvent(new PointerEvent('pointerup', { bubbles: true }));
  const draft = document.getElementById('textInput');
  draft.value = '跨页草稿';
  draft.dispatchEvent(new Event('input', { bubbles: true }));
  const composer = () => document.querySelector('.composer').getBoundingClientRect().height > 0;
  const kept = () => draft.value === '跨页草稿' && composer();
  window.Native.onTtsStart('preview-speech');
  const speaking = kept();
  window.Native.onTtsDone('preview-speech');
  document.getElementById('tabCards').click();
  const cardsPage = kept();
  document.querySelector('#cardList .card-row').click();
  await new Promise(resolve => setTimeout(resolve, 100));
  const openCard = kept() && !hidden('cardPage');
  document.getElementById('cardBackToDirectory').click();
  const backToList = kept() && hidden('cardPage') && !hidden('cardsPage');
  document.getElementById('tabStream').click();
  const backToSpeech = kept() && !hidden('streamPage');

  document.getElementById('tabCards').click();
  window.Native.onAgentActivity(activity);
  const progress = document.getElementById('runProgress');
  const first = progress.textContent;
  const row = progress.querySelector('.run-item');
  const rowText = row ? row.textContent : '';
  const shown = progress.getBoundingClientRect().height > 0 && row?.querySelector('summary[data-detail]')?.dataset.detail === JSON.stringify({kind:'task', number:7}) && rowText.includes('核对输入框');
  await new Promise(resolve => setTimeout(resolve, 1150));
  const ticking = progress.textContent !== first;
  window.Native.onAgentActivity(emptyActivity);
  const hiddenWhenDone = progress.getBoundingClientRect().height === 0;
  return { speaking, cardsPage, openCard, backToList, backToSpeech, shown, ticking, hiddenWhenDone };
}, previewTaskActivity(Date.now() - 3000), previewTaskActivity());

// The one input under the three layouts at phone sizes: read-aloud, cards alone, and the two
// side by side. Its bottom is measured against the visible viewport, not the window, and the
// safe area and the keyboard's inset are recorded beside it.
const phone = await page.evaluate(async () => {
  const wait = ms => new Promise(resolve => setTimeout(resolve, ms));
  if (document.getElementById('textMode').classList.contains('hidden')) {
    document.getElementById('micBtn').dispatchEvent(new PointerEvent('pointerdown', { bubbles: true }));
    window.dispatchEvent(new PointerEvent('pointerup', { bubbles: true }));
    await wait(80);
  }
  const draft = document.getElementById('textInput');
  draft.value = '跨页草稿';
  draft.dispatchEvent(new Event('input', { bubbles: true }));
  const safe = (() => {
    const probe = document.createElement('div');
    probe.style.cssText = 'position:fixed;bottom:0;width:1px;height:env(safe-area-inset-bottom,0px)';
    document.body.appendChild(probe);
    const value = probe.getBoundingClientRect().height;
    probe.remove();
    return value;
  })();
  const round = value => Math.round(value * 100) / 100;
  const measure = (label) => {
    const composer = document.querySelector('.composer');
    const box = composer.getBoundingClientRect();
    const view = window.visualViewport;
    const usableBottom = view ? view.height + view.offsetTop : window.innerHeight;
    const pages = [...document.querySelectorAll('.page')].filter(el => getComputedStyle(el).display !== 'none');
    return {
      label,
      app: document.querySelector('.app').className,
      composerTop: round(box.top),
      composerBottom: round(box.bottom),
      composerHeight: round(box.height),
      usableBottom: round(usableBottom),
      gap: round(usableBottom - box.bottom),
      atBottom: box.height > 0 && Math.abs(usableBottom - box.bottom) <= 0.75,
      uncovered: box.height > 0 && pages.every(el => el.getBoundingClientRect().bottom <= box.top + 1),
      visiblePages: pages.map(el => el.id),
      safeBottom: safe,
      paddingBottom: getComputedStyle(composer).paddingBottom,
      draft: draft.value
    };
  };
  document.getElementById('tabStream').click();
  await wait(60);
  const stream = measure('stream');
  document.getElementById('tabCards').click();
  await wait(60);
  const cards = measure('cards');
  return {
    stream,
    cards,
    keyboardContent: document.querySelector('meta[name="viewport"]').content
  };
});

await page.setViewport({ width: 915, height: 412, deviceScaleFactor: 2, isMobile: true, hasTouch: true });
await page.addStyleTag({ path: desktopCss });
const split = await page.evaluate(async () => {
  const wait = ms => new Promise(resolve => setTimeout(resolve, ms));
  const hidden = id => document.getElementById(id).classList.contains('hidden');
  document.documentElement.classList.add('desktop-client');
  window.dispatchEvent(new Event('resize'));
  await wait(120);
  const draft = document.getElementById('textInput');
  const safe = (() => {
    const probe = document.createElement('div');
    probe.style.cssText = 'position:fixed;bottom:0;width:1px;height:env(safe-area-inset-bottom,0px)';
    document.body.appendChild(probe);
    const value = probe.getBoundingClientRect().height;
    probe.remove();
    return value;
  })();
  const round = value => Math.round(value * 100) / 100;
  const measure = (label) => {
    const composer = document.querySelector('.composer');
    const box = composer.getBoundingClientRect();
    const view = window.visualViewport;
    const usableBottom = view ? view.height + view.offsetTop : window.innerHeight;
    const pages = [...document.querySelectorAll('.page')].filter(el => getComputedStyle(el).display !== 'none');
    return {
      label,
      app: document.querySelector('.app').className,
      composerTop: round(box.top),
      composerBottom: round(box.bottom),
      composerHeight: round(box.height),
      usableBottom: round(usableBottom),
      gap: round(usableBottom - box.bottom),
      atBottom: box.height > 0 && Math.abs(usableBottom - box.bottom) <= 0.75,
      uncovered: box.height > 0 && pages.every(el => el.getBoundingClientRect().bottom <= box.top + 1),
      visiblePages: pages.map(el => el.id),
      safeBottom: safe,
      paddingBottom: getComputedStyle(composer).paddingBottom,
      draft: draft.value
    };
  };
  const openCard = () => [...document.querySelectorAll('#cardList .card-row')].find(row => row.textContent === '卡片')?.click();
  document.getElementById('tabStream').click();
  await wait(60);
  const alone = measure('split');
  openCard();
  await wait(150);
  const withCard = measure('split-card');
  draft.value = '发送验收';
  draft.dispatchEvent(new Event('input', { bubbles: true }));
  document.getElementById('sendBtn').click();
  await wait(120);
  const sent = (window.__sentTexts || []).includes('发送验收') && draft.value === '';
  const afterSend = measure('after-send');
  draft.value = '跨页草稿';
  draft.dispatchEvent(new Event('input', { bubbles: true }));
  document.getElementById('paneToggle').click();
  await wait(100);
  const cardsOnly = measure('cards-only');
  openCard();
  await wait(150);
  const cardsCard = measure('cards-card');
  const clickBody = () => {
    const body = document.querySelector('#cardBody iframe');
    if (body) body.contentDocument.body.click(); else document.getElementById('cardBody').click();
  };
  clickBody();
  await wait(150);
  const cardsEditing = measure('cards-editing');
  const cardsEditingShown = !hidden('cardEditor');
  document.getElementById('paneToggle').click();
  await wait(120);
  const splitAgain = measure('split-again');
  const editing = measure('split-editing');
  const editingShown = !hidden('cardEditor');
  const realView = Object.getOwnPropertyDescriptor(window, 'visualViewport');
  Object.defineProperty(window, 'visualViewport', {
    configurable: true,
    value: { height: 300, offsetTop: 0, addEventListener() {} }
  });
  window.dispatchEvent(new Event('resize'));
  await wait(120);
  const keyboard = measure('keyboard');
  if (realView) Object.defineProperty(window, 'visualViewport', realView);
  window.dispatchEvent(new Event('resize'));
  await wait(120);
  const restored = measure('restored');
  return { alone, withCard, cardsOnly, cardsCard, cardsEditing, cardsEditingShown,
    splitAgain, sent, afterSend, editing, editingShown, keyboard, restored };
});

const checks = {
  ...result,
  phoneStream: phone.stream.atBottom && phone.stream.uncovered && phone.stream.draft === '跨页草稿',
  phoneCards: phone.cards.atBottom && phone.cards.uncovered && phone.cards.draft === '跨页草稿',
  split: split.alone.atBottom && split.alone.uncovered && split.alone.app.includes('panes-split'),
  splitCard: split.withCard.atBottom && split.withCard.uncovered && split.withCard.draft === '跨页草稿',
  cardsOnly: split.cardsOnly.atBottom && split.cardsOnly.uncovered && split.cardsOnly.app.includes('panes-cards'),
  cardsCard: split.cardsCard.atBottom && split.cardsCard.uncovered && split.cardsCard.draft === '跨页草稿',
  cardsEditing: split.cardsEditing.atBottom && split.cardsEditing.uncovered && split.cardsEditingShown && split.cardsEditing.draft === '跨页草稿',
  splitAgain: split.splitAgain.atBottom && split.splitAgain.draft === '跨页草稿',
  splitEditing: split.editing.atBottom && split.editing.uncovered && split.editingShown && split.editing.draft === '跨页草稿',
  keyboard: split.keyboard.atBottom && Math.abs(split.keyboard.usableBottom - 300) <= 0.75,
  keyboardRestored: split.restored.atBottom && split.restored.draft === '跨页草稿',
  sent: split.sent,
  keyboardMeta: phone.keyboardContent.includes('interactive-widget=resizes-content')
};

await browser.close();
server.close();
const failed = Object.entries(checks).filter(([, value]) => !value).map(([key]) => key);
if (errors.length) throw new Error('page errors: ' + errors.join(' | '));
if (failed.length) throw new Error('failed checks: ' + failed.join(', '));
console.log('PASS', JSON.stringify(checks));
console.log('GEOMETRY', JSON.stringify({ phone: { stream: phone.stream, cards: phone.cards }, split: split.alone, splitCard: split.withCard, cardsOnly: split.cardsOnly, cardsCard: split.cardsCard, cardsEditing: split.cardsEditing, editing: split.editing, keyboard: split.keyboard, restored: split.restored }));
