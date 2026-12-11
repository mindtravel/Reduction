// Focused interaction check for the persistent composer and the live refactor card.
// It runs the real page with a stand-in bridge; it does not replace run.js.
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { previewSettings } from '../../../support/browser/settings-fixture.mjs';
import { installPreviewCardWrites } from '../../../support/browser/card-write-fixture.mjs';
import { openPreview, previewTaskActivity } from '../../../support/browser/browser-fixture.mjs';
import { installTaskPreviewFixture } from '../tasks/task-preview-fixture.mjs';

const here = path.dirname(fileURLToPath(import.meta.url));
const desktopCss = path.resolve(here, '../../../../../app/desktop-host/resources/desktop.css');
const preview = await openPreview();
try {
const page = await preview.newPage();
await page.setViewport({ width: 412, height: 915, deviceScaleFactor: 2, isMobile: true, hasTouch: true });
const errors = page.previewErrors;
page.on('console', message => { if (message.type() === 'error') errors.push(message.text()); });

await page.evaluateOnNewDocument((settings, emptyActivity) => {
  window.__cards = { 卡片: { purpose: '测试', text: '<h2>标题</h2><p>正文</p>' },
    另一张: { purpose: '测试', text: '<h2>另一张</h2><p>正文</p>' } };
  window.Android = {
    loadSettings: () => JSON.stringify(window.__savedSettings ?? settings),
    saveSettings: (raw) => {
      const edit=JSON.parse(raw),prior=window.__savedSettings ?? settings;
      window.__savedSettings={...edit.settings,settingsContext:prior.settingsContext,modelSettings:prior.modelSettings};
      return JSON.stringify({version:1,ok:true,settings:window.__savedSettings});
    },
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
await page.evaluateOnNewDocument(installTaskPreviewFixture);

await page.goto(preview.origin, { waitUntil: 'networkidle0' });
await page.waitForFunction(() => Object.keys(window.__cards || {}).every(name =>
  Array.from(document.querySelectorAll('#cardList .card-row')).some(row => row.dataset.name === name)
) && document.querySelector('#cardList .card-row'));

const result = await page.evaluate(async activity => {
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
  const taskFixture = window.previewTaskFixture;
  taskFixture.activity = JSON.parse(activity);
  const sample = taskFixture.activity.runs[0];
  const progress = document.getElementById('runProgress');
  const taskRow = () => progress.querySelector('[data-task-target="task/7"]');
  const waitFor = async condition => {
    const deadline = performance.now() + 18000;
    while (!condition()) {
      if (performance.now() >= deadline) throw new Error('Current task page did not return its expected receipt');
      await new Promise(resolve => setTimeout(resolve, 50));
    }
  };
  document.getElementById('openTasks').click();
  await waitFor(taskRow);
  const shown = progress.getBoundingClientRect().height > 0 &&
    taskRow().textContent.includes(sample.title) && taskRow().dataset.status === sample.status &&
    taskRow().querySelector('[role="img"]')?.getAttribute('aria-label') === sample.status && kept();
  const readsBefore = taskFixture.reads.filter(read => read.action === 'tasks').length;
  taskFixture.completed = true;
  // The current page polls task receipts; the old activity panel's ticking seconds are retired.
  await waitFor(() => taskRow()?.dataset.status === '完成');
  const refreshes = taskFixture.reads.filter(read => read.action === 'tasks').length > readsBefore;
  const completedVisible = progress.getBoundingClientRect().height > 0 &&
    taskRow().textContent.includes(sample.title) && kept();
  taskRow().click();
  await waitFor(() => progress.querySelector('.chief-content')?.textContent.includes('核对完成'));
  const detail = taskFixture.reads.find(read => read.action === 'record');
  const detailMatches = JSON.stringify(detail?.args) ===
    JSON.stringify({kind:'task',number:7,project:'preview',scope:'scope-preview'}) && kept();
  const readOnlyTasks = taskFixture.reads.every(read => ['questions','directory','tasks','record'].includes(read.action));
  // Completion remains readable. Leaving Tasks, rather than an empty legacy event, hides the page.
  document.getElementById('tabCards').click();
  const hiddenAfterLeaving = progress.getBoundingClientRect().height === 0 && kept();
  return { speaking, cardsPage, openCard, backToList, backToSpeech, shown, refreshes,
    completedVisible, detailMatches, readOnlyTasks, hiddenAfterLeaving };
}, previewTaskActivity(Date.now() - 3000));

// Bare model mistakes stay literal; only canonical Markdown becomes a card anchor.
const cardLinks = await page.evaluate(async () => {
  const ui = await import('/js/ui/ui.js');
  const raw = ui.appendMessage('assistant', '卡：**卡片** ・ [#card=卡片]');
  const bare = ui.appendMessage('assistant', '卡：#card=卡片 结束');
  const canonical = ui.appendMessage('assistant', '[卡片](#card=卡片)');
  const sameBubble = document.createElement('div');
  ui.renderAssistantSummary(sameBubble, {id:'same', speech:'摘要', content:'摘要'});
  const splitBubble = document.createElement('div');
  ui.renderAssistantSummary(splitBubble, {id:'split', speech:'摘要', content:'完整正文'});
  await new Promise(resolve => setTimeout(resolve, 30));
  const link = canonical.bubble.querySelector('a.card-link');
  return {
    id: link?.dataset.cardId, label: link?.textContent,
    rawLiteral: raw.bubble.textContent.includes('[#card=卡片]') && !raw.bubble.querySelector('a.card-link'),
    bareHidden: !bare.bubble.textContent.includes('#card='),
    expandControl: !sameBubble.querySelector('.bubble-expand') && !!splitBubble.querySelector('.bubble-expand')
  };
});
// The generic renderer owns Markdown and plain text; CARD contributes only the card anchor.
const renderTextCases = await page.evaluate(async () => {
  const { renderText } = await import('/js/rendering/text.js');
  const plain = document.createElement('div');
  renderText(plain, '普通文字 [#card=卡片]');
  const markdown = document.createElement('div');
  renderText(markdown, '**普通文字** [卡片](#card=卡片)', {markdown:true});
  const anchor = root => root.querySelector('a.card-link[href="#card=卡片"]');
  return {
    plain: !anchor(plain) && plain.textContent.includes('普通文字 [#card=卡片]'),
    markdown: !!markdown.querySelector('a.card-link[data-card-id="卡片"]') && !!markdown.querySelector('strong')
  };
});

// Arrows switch cards only while reading. In edit mode a focused toolbar control must not
// turn a right-arrow into a card switch and steal the editor.
const editArrow = await page.evaluate(async () => {
  const wait = ms => new Promise(resolve => setTimeout(resolve, ms));
  const hidden = id => document.getElementById(id).classList.contains('hidden');
  document.getElementById('tabCards').click();
  await wait(100);
  [...document.querySelectorAll('#cardList .card-row')].find(row => row.textContent === '卡片').click();
  await wait(150);
  document.querySelector('#cardBody iframe')?.contentDocument?.body.click();
  await wait(150);
  const editing = !hidden('cardEditor');
  const tools = document.getElementById('cardCopy');
  tools.focus();
  tools.dispatchEvent(new KeyboardEvent('keydown', {key: 'ArrowRight', bubbles: true, cancelable: true}));
  return { editing, stayedEditing: !hidden('cardEditor'),
    title: document.querySelector('#cardCrumbs .crumb.here')?.textContent };
});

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
  // The phone steps above left the cards tab showing; a computer keeps one page until asked to split.
  const opensUnsplit = document.querySelector('.app').classList.contains('panes-single')
    && hidden('streamPage') !== hidden('cardsPage');
  const singleWide = Math.abs(document.querySelector('.app').getBoundingClientRect().width
    - document.documentElement.clientWidth) <= 1;
  const paneLine = () => getComputedStyle(document.querySelector('#paneToggle .pane-split-line')).display;
  const singleIcon = paneLine();
  document.getElementById('paneToggle').click();
  await wait(120);
  const splitIcon = paneLine();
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
  const foldedToCard = hidden('streamPage') && !hidden('cardPage');
  document.getElementById('tabCards').click();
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
  return { opensUnsplit, singleWide, singleIcon, splitIcon, foldedToCard, alone, withCard, cardsOnly, cardsCard, cardsEditing, cardsEditingShown,
    splitAgain, sent, afterSend, editing, editingShown, keyboard, restored };
});

// Opening the conversation starts at the newest message, even when the previous
// visit left a middle offset in localStorage.
await page.evaluate(() => localStorage.setItem('reduction.chatScroll', '0'));
await page.evaluateOnNewDocument(() => {
  const history = Array.from({length: 60}, (_, index) => ({
    id: 'scroll-' + index,
    at: index + 1,
    role: index % 2 === 0 ? 'user' : 'assistant',
    content: '第 ' + (index + 1) + ' 条消息：打开对话时应直接位于最新内容。'
  }));
  window.Android = {
    ...window.Android,
    loadHistory: () => JSON.stringify(history)
  };
  localStorage.setItem('reduction.chatScroll', '0');
  localStorage.setItem('reduction.lastPage', 'stream');
  localStorage.removeItem('reduction.openCard');
});
await page.reload({waitUntil:'networkidle0'});
await new Promise(resolve => setTimeout(resolve, 200));
const initialScroll = await page.evaluate(() => {
  const box = document.getElementById('messages');
  return { top: box.scrollTop, bottom: box.scrollHeight - box.clientHeight, count: box.childElementCount,
    client: box.clientHeight, height: box.scrollHeight, page: document.getElementById('streamPage').className,
    display: getComputedStyle(box).display, lastPage: localStorage.getItem('reduction.lastPage') };
});

const checks = {
  ...result,
  cardRawLink: cardLinks.id === '卡片' && cardLinks.label === '卡片' && cardLinks.rawLiteral === true,
  cardBareTarget: cardLinks.bareHidden === true,
  cardExpandControl: cardLinks.expandControl === true,
  cardPlainText: renderTextCases.plain,
  cardMarkdownText: renderTextCases.markdown,
  opensAtBottom: initialScroll.count > 0 && initialScroll.bottom > 0 && initialScroll.top >= initialScroll.bottom - 2,
  cardEditArrow: editArrow.editing && editArrow.stayedEditing && editArrow.title === '卡片',
  phoneStream: phone.stream.atBottom && phone.stream.uncovered && phone.stream.draft === '跨页草稿',
  phoneCards: phone.cards.atBottom && phone.cards.uncovered && phone.cards.draft === '跨页草稿',
  opensUnsplit: split.opensUnsplit,
  singleWide: split.singleWide,
  paneIcon: split.singleIcon !== 'none' && split.splitIcon === 'none',
  foldedToCard: split.foldedToCard,
  split: split.alone.atBottom && split.alone.uncovered && split.alone.app.includes('panes-split'),
  splitCard: split.withCard.atBottom && split.withCard.uncovered && split.withCard.draft === '跨页草稿',
  cardsOnly: split.cardsOnly.atBottom && split.cardsOnly.uncovered && split.cardsOnly.app.includes('panes-single'),
  cardsCard: split.cardsCard.atBottom && split.cardsCard.uncovered && split.cardsCard.draft === '跨页草稿',
  cardsEditing: split.cardsEditing.atBottom && split.cardsEditing.uncovered && split.cardsEditingShown && split.cardsEditing.draft === '跨页草稿',
  splitAgain: split.splitAgain.atBottom && split.splitAgain.draft === '跨页草稿',
  splitEditing: split.editing.atBottom && split.editing.uncovered && split.editingShown && split.editing.draft === '跨页草稿',
  keyboard: split.keyboard.atBottom && Math.abs(split.keyboard.usableBottom - 300) <= 0.75,
  keyboardRestored: split.restored.atBottom && split.restored.draft === '跨页草稿',
  sent: split.sent,
  keyboardMeta: phone.keyboardContent.includes('interactive-widget=resizes-content')
};

const failed = Object.entries(checks).filter(([, value]) => !value).map(([key]) => key);
if (errors.length) throw new Error('page errors: ' + errors.join(' | '));
if (failed.length) throw new Error('failed checks: ' + failed.join(', '));
console.log('PASS', JSON.stringify(checks));
console.log('GEOMETRY', JSON.stringify({ phone: { stream: phone.stream, cards: phone.cards }, split: split.alone, splitCard: split.withCard, cardsOnly: split.cardsOnly, cardsCard: split.cardsCard, cardsEditing: split.cardsEditing, editing: split.editing, keyboard: split.keyboard, restored: split.restored }));
} finally {
  await preview.close();
}
