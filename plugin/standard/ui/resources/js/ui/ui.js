import { callBridge } from '../core/bridge.js';
import { connectionState } from './device-status.js';
import { renderText } from '../rendering/text.js';
import { createMessageMenu } from './message-menu.js';
import { state } from '../core/state.js';
import { observeRenderedMessage, refreshRenderedDiagnostics } from '../features/chat/diagnostics.js';
import { renderReplyCardLinks } from '../features/cards/card-link-text.js';
import { undoCardBatch, undoCardChange } from '../features/cards/card-write.js';

const undoReplyCard = undo => undo.batchId ? undoCardBatch(undo.batchId) : undoCardChange(undo.cardId, undo.beforeRevision);

/** @param {string} id @returns {HTMLElement} */
const byId = (id) => /** @type {HTMLElement} */ (document.getElementById(id));

export const els = {
  status: byId('status'),
  messages: byId('messages'),
  emptyState: byId('emptyState'),
  micBtn: byId('micBtn'),
  voiceMode: byId('voiceMode'),
  textMode: byId('textMode'),
  voiceBtn: byId('voiceBtn'),
  /** @type {HTMLTextAreaElement} */
  textInput: /** @type {HTMLTextAreaElement} */ (byId('textInput')),
  /** @type {HTMLButtonElement} */
  sendBtn: /** @type {HTMLButtonElement} */ (byId('sendBtn')),
  composerHint: byId('composerHint'),
  voiceLive: byId('voiceLive'),
  recordingBar: byId('recordingBar'),
  recordingTime: byId('recordingTime'),
  recordingHint: byId('recordingHint'),
  voicePartial: byId('voicePartial'),
  voicePartialFinal: byId('voicePartialFinal'),
  voicePartialTentative: byId('voicePartialTentative'),
  cancelRecording: byId('cancelRecording'),
  settingsBtn: byId('settingsBtn'),
  settingsBackdrop: byId('settingsBackdrop'),
  settingsSheet: byId('settingsSheet'),
  closeSettings: byId('closeSettings'),
  apiKeyInput: byId('apiKeyInput'),
  voiceSelect: byId('voiceSelect'),
  autoSpeakInput: byId('autoSpeakInput'),
  wakeWordInput: byId('wakeWordInput'),
  bargeInInput: byId('bargeInInput'),
  headsetMicInput: byId('headsetMicInput'),
  saveSettings: byId('saveSettings'),
  testTts: byId('testTts'),
  clearAudioCache: byId('clearAudioCache'),
  clearHistory: byId('clearHistory'),
  shareDiagnostics: byId('shareDiagnostics'),
  appInfo: byId('appInfo'),
  pcBtn: byId('pcBtn'),
  pcPill: byId('pcPill'),
  pcPillText: byId('pcPillText'),
  /** @type {HTMLButtonElement} */
  updatePill: /** @type {HTMLButtonElement} */ (byId('updatePill')),
  updatePillText: byId('updatePillText'),
  tabStream: byId('tabStream'),
  tabCards: byId('tabCards'),
  paneToggle: byId('paneToggle'),
  streamPage: byId('streamPage'),
  cardsPage: byId('cardsPage'),
  cardList: byId('cardList'),
  cardNew: byId('cardNew'),
  cardPage: byId('cardPage'),
  cardFloat: byId('cardFloat'),
  cardBody: byId('cardBody'),
  cardPlan: byId('cardPlan'),
  cardEditor: byId('cardEditor'),
  cardNameField: byId('cardNameField'),
  cardNameInput: byId('cardNameInput'),
  cardText: byId('cardText'),
  cardAttach: byId('cardAttach'),
  cardMediaInput: byId('cardMediaInput'),
  cardCopy: byId('cardCopy'),
  cardDelete: byId('cardDelete'),
  pcBackdrop: byId('pcBackdrop'),
  pcSheet: byId('pcSheet'),
  closePc: byId('closePc'),
  pcHostInput: byId('pcHostInput'),
  pcPortInput: byId('pcPortInput'),
  pcUserInput: byId('pcUserInput'),
  pcTest: byId('pcTest'),
  pcCopyKey: byId('pcCopyKey'),
  pcStatus: byId('pcStatus'),
  pcOutput: byId('pcOutput'),
  toast: byId('toast'),
  messageBackdrop: byId('messageBackdrop'),
  messageMenu: byId('messageMenu'),
  messageCopy: byId('messageCopy'),
  messageRead: byId('messageRead')
};

let toastTimer = null;
/** @type {(text: string) => void} */
let readHandler = () => {};

export function setReadHandler(handler) {
  readHandler = typeof handler === 'function' ? handler : () => {};
}

export function toast(message) {
  els.toast.textContent = message;
  els.toast.classList.remove('hidden');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => els.toast.classList.add('hidden'), 3200);
}

const messageMenu = createMessageMenu({
  elements: {
    backdrop: els.messageBackdrop,
    menu: els.messageMenu,
    copy: els.messageCopy,
    read: els.messageRead
  },
  copyText: (text) => callBridge('copyText', text),
  showToast: toast,
  readText: (text) => readHandler(text),
  vibrate: (ms) => callBridge('vibrate', ms)
});

/** Told after the page under the tabs has changed, so that an open card can take or give up its place. */
let onPageShown = null;
export function whenPageShown(told) {
  onPageShown = told;
}

let onPanesChanged = null;
export function whenPanesChanged(told) {
  onPanesChanged = told;
}

// ── The computer's two panes: the conversation beside the cards, or the cards alone. ─────────
// The choice is kept for the next start. A window too narrow for two readable columns falls
// back to the ordinary one-page layout; widening it brings the chosen panes back.

const PANE_CHOICE_KEY = 'reduction.desktopPanes';
const PANE_SPLIT_MIN = 900;
let paneChoice = 'single';
let appliedPaneLayout = null;
let appliedPaneChoice = null;
let appliedDesktopClient = null;

function isDesktopClient() {
  return document.documentElement.classList.contains('desktop-client');
}

// Both ends say 对话 and 任务; the task plugin offers folder opening and binding on the desktop only.
if (els.tabCards) els.tabCards.textContent = '任务';

/** 'single' is the ordinary tabs, the conversation first; 'split' is the conversation beside the cards. */
export function effectivePaneLayout() {
  if (!isDesktopClient() || paneChoice !== 'split') return 'single';
  return window.matchMedia(`(min-width: ${PANE_SPLIT_MIN}px)`).matches ? 'split' : 'single';
}

/** Whether the cards page belongs on screen, either beside the conversation or as the shown tab. */
export function cardPaneActive() {
  return effectivePaneLayout() !== 'single' || state.page === 'cards';
}

function paintPaneButton() {
  if (!els.paneToggle) return;
  const split = paneChoice === 'split';
  els.paneToggle.title = split ? '收起卡片，只看对话' : '对话和卡片分屏显示';
  els.paneToggle.setAttribute('aria-label', els.paneToggle.title);
  els.paneToggle.setAttribute('aria-pressed', split ? 'true' : 'false');
}

function paintPages() {
  const layout = effectivePaneLayout();
  const split = layout === 'split';
  const cards = state.page === 'cards';
  els.streamPage.classList.toggle('hidden', !split && cards);
  if (!split) els.cardsPage.classList.toggle('hidden', !cards);
  els.tabStream.classList.toggle('active', !cards);
  els.tabCards.classList.toggle('active', cards);

}

/** Applies the chosen panes, after a change of choice, a resize or the page being built. */
export function applyPanes() {
  const layout = effectivePaneLayout();
  const desktopClient = isDesktopClient();
  const changed = layout !== appliedPaneLayout;
  const desktopChanged = desktopClient !== appliedDesktopClient;
  const choiceChanged = paneChoice !== appliedPaneChoice;
  if (!changed && !desktopChanged && !choiceChanged) return;
  appliedPaneLayout = layout;
  appliedPaneChoice = paneChoice;
  appliedDesktopClient = desktopClient;
  if (changed || desktopChanged) {
    const app = document.querySelector('.app');
    if (app) {
      app.classList.toggle('panes-split', layout === 'split');
      app.classList.toggle('panes-single', layout === 'single');
    }
    if (changed) state.page = localStorage.getItem('reduction.lastPage') === 'cards' ? 'cards' : 'stream';
    paintPages();
    if (changed) {
      if (onPanesChanged) onPanesChanged(layout, changed);
      if (onPageShown) onPageShown();
      refreshRenderedDiagnostics();
    }
  }
  if (choiceChanged || changed) paintPaneButton();
}

// ── The space there is to use ────────────────────────────────────────────────────────────────
// The on-screen keyboard can cover the page without shrinking the window it is laid out in. The
// app is kept to the part that can be seen, so the one input stays at the bottom, above it.

function fitUsableHeight() {
  const app = /** @type {HTMLElement|null} */ (document.querySelector('.app'));
  if (!app) return;
  const view = window.visualViewport;
  const windowHeight = window.innerHeight || 0;
  const wholeScreen = document.documentElement.classList.contains('panel-full') ||
    document.fullscreenElement != null;
  // The full-screen switch resizes the window, but the visual viewport can still hold the size
  // from before the switch for a moment; that leaves the input below the window. The window is
  // the one to trust there. Otherwise the visible viewport is the smaller one while a keyboard is
  // up, and it is never larger than the window itself.
  let height = view && view.height > 0
    ? (windowHeight > 0 ? Math.min(view.height, windowHeight) : view.height)
    : windowHeight;
  if (wholeScreen && windowHeight > 0) height = windowHeight;
  if (height > 0) app.style.setProperty('--usable-height', height + 'px');
  else app.style.removeProperty('--usable-height');
  const rawTop = !wholeScreen && view ? view.offsetTop : 0;
  const top = Math.max(0, Math.min(rawTop, Math.max(0, windowHeight - height)));
  app.style.setProperty('--usable-top', top + 'px');
}

let viewportFrame = 0;
let viewportSettle = 0;

/** Applies panes and reads the height once per frame, and reads the height once after settling. */
function scheduleViewport() {
  if (viewportFrame) cancelAnimationFrame(viewportFrame);
  viewportFrame = requestAnimationFrame(() => {
    viewportFrame = 0;
    applyPanes();
    fitUsableHeight();
  });
  clearTimeout(viewportSettle);
  viewportSettle = setTimeout(fitUsableHeight, 120);
}

/** Reads the visible height once, and keeps it right as the keyboard, window or zoom changes it. */
export function initViewport() {
  fitUsableHeight();
  if (window.visualViewport) {
    window.visualViewport.addEventListener('resize', scheduleViewport);
    window.visualViewport.addEventListener('scroll', scheduleViewport);
  }
  window.addEventListener('resize', scheduleViewport);
  window.addEventListener('orientationchange', scheduleViewport);
  window.addEventListener('pageshow', scheduleViewport);
  // The computer's full-screen switch is a class on the page, not a browser full-screen call.
  if (document.documentElement) {
    new MutationObserver(scheduleViewport).observe(document.documentElement, {
      attributes: true,
      attributeFilter: ['class']
    });
  }
  document.addEventListener('fullscreenchange', scheduleViewport);
  document.addEventListener('visibilitychange', () => {
    if (!document.hidden) scheduleViewport();
  });
}

/** Reads the saved choice once, and keeps the panes right as the window changes. */
export function initPanes() {
  try {
    const saved = localStorage.getItem(PANE_CHOICE_KEY);
    if (saved === 'split') paneChoice = saved;
  } catch (_) {}
  applyPanes();
  const query = window.matchMedia(`(min-width: ${PANE_SPLIT_MIN}px)`);
  if (query.addEventListener) query.addEventListener('change', scheduleViewport);
}

export function setPaneChoice(choice) {
  paneChoice = choice === 'split' ? 'split' : 'single';
  try { localStorage.setItem(PANE_CHOICE_KEY, paneChoice); } catch (_) {}
  applyPanes();
}

export function togglePanes() {
  const split = paneChoice !== 'split';
  setPaneChoice(split ? 'split' : 'single');
}

/** Shows one of the two pages: 'stream', what is being said, or 'cards', what is kept. */
export function showPage(name) {
  state.page = name === 'cards' ? 'cards' : 'stream';
  localStorage.setItem('reduction.lastPage',state.page);
  paintPages();
  if (onPageShown) onPageShown();
  paintPaneButton();
  if (state.page === 'stream') restoreChatScroll();
  refreshRenderedDiagnostics();
}

export function setStatus(text) {
  if (els.status.textContent === text) return;
  els.status.textContent = text;
}

export function setPcConnection(state, detail) {
  const desktop = isDesktopClient();
  state = connectionState(state, detail, !desktop);
  const connected = state === 'connected';
  const connecting = ['connecting', 'checking'].includes(state);
  const next = connected ? 'online' : connecting ? 'connecting' : 'offline';
  const classes = ['offline', 'connecting', 'online'];
  if (!els.pcPill.classList.contains(next) || classes.some(name => name !== next && els.pcPill.classList.contains(name))) {
    els.pcPill.classList.remove(...classes);
    els.pcPill.classList.add(next);
  }
  const labels = {'pairing-required':'待配对', 'authorization-required':'待授权', unavailable:'不可用', stopped:'已停止'};
  const text = connected ? (desktop ? '已连接' : '已验证') : connecting ? '检查中' : labels[state] || '未连接';
  if (els.pcPillText.textContent !== text) els.pcPillText.textContent = text;
  const title = connected && !desktop ? '电脑服务最近验证于 ' + new Date(detail.checkedAt).toLocaleTimeString() :
    detail?.message || text;
  if (els.pcPill.title !== title) els.pcPill.title = title;
  return state;
}

const libraryStatus = new Map([
  ['waiting', '等待电脑连接'], ['pairing-required', '已连接电脑，请先配对个人库。'],
  ['syncing', '正在同步个人库…'], ['synced', '个人库已同步'],
  ['retry', '个人库同步暂未完成，应用会重试。']
]);
const emptyCardStatus = new Map([
  ['pairing-required', '配对电脑后，这里会显示电脑上的卡片。'],
  ['syncing', '正在同步电脑上的卡片…'], ['synced', '个人库已同步，当前没有个人卡片。'],
  ['retry', '卡片同步暂未完成，应用会重试。']
]);
let pcLibraryState;
let pcLibraryProgress;

function showSyncStatus(id, text) {
  const target = document.getElementById(id);
  if (!target) return;
  const source = text ?? '';
  if (target.dataset.syncMessage !== source) {
    target.dataset.syncMessage = source;
    target.textContent = source;
  }
  if (target.classList.contains('hidden') !== !text) target.classList.toggle('hidden', !text);
}

function showLibraryProgress(id, visible) {
  const bar = /** @type {HTMLProgressElement} */ (byId(id));
  const count = byId(id + 'Count');
  if (!bar || !count) return;
  const syncing = pcLibraryState === 'syncing';
  const { verifiedOriginals: verified, totalOriginals: total } = pcLibraryProgress ?? {};
  const showCount = visible && syncing && total > 0;
  if (bar.classList.contains('hidden') !== !visible) bar.classList.toggle('hidden', !visible);
  if (count.classList.contains('hidden') !== !showCount) count.classList.toggle('hidden', !showCount);
  const countText = showCount ? verified + ' / ' + total : '';
  const label = /** @type {HTMLElement} */ (count.lastElementChild);
  if (label.textContent !== countText) label.textContent = countText;
  if (visible && pcLibraryState === 'synced') {
    if (bar.max !== 1) bar.max = 1;
    if (bar.value !== 1) bar.value = 1;
  } else if (visible && syncing && verified < total) {
    if (bar.max !== total) bar.max = total;
    if (bar.value !== verified) bar.value = verified;
  } else if (bar.hasAttribute('value')) {
    // The fraction is unavailable before the manifest and while the final transaction commits.
    bar.removeAttribute('value');
  }
}

function committingLibrary() {
  return pcLibraryState === 'syncing' && pcLibraryProgress &&
    pcLibraryProgress.verifiedOriginals === pcLibraryProgress.totalOriginals;
}

export function refreshCardLibrarySync() {
  const hasCards = state.cards.some(card => !card.locked);
  const syncing = pcLibraryState === 'syncing';
  const text = committingLibrary() ? '正在提交个人库…' : emptyCardStatus.get(pcLibraryState);
  showSyncStatus('cardLibrarySyncStatus', (!hasCards || syncing) ? text : undefined);
  showLibraryProgress('cardLibraryProgress', syncing || (!hasCards && pcLibraryState === 'synced'));
}

export function setPcLibraryState(next, progress) {
  pcLibraryState = next;
  const { verifiedOriginals: verified, totalOriginals: total } = progress ?? {};
  pcLibraryProgress = next === 'syncing' && Number.isInteger(verified) && Number.isInteger(total) &&
    verified >= 0 && verified <= total ? progress : null;
  showSyncStatus('pcLibraryStatus', committingLibrary() ? '正在提交个人库…' : libraryStatus.get(next));
  showLibraryProgress('pcLibraryProgress', next === 'syncing' || next === 'synced');
  refreshCardLibrarySync();
}

export function setUpdateState(state, version, progress) {
  const button = /** @type {HTMLButtonElement|null} */ (document.getElementById('settingsUpdate'));
  if (button && /Android/i.test(navigator.userAgent) && window.Android?.checkUpdate) {
    button.classList.remove('hidden');
    button.disabled = ['checking', 'available', 'downloading', 'installing'].includes(state);
    const labels = {
      checking: '正在检查更新…',
      'up-to-date': '已检查，暂无可用更新',
      available: '准备自动下载…',
      downloading: `正在下载 ${progress || 0}%`,
      ready: `安装更新 ${version || ''}`.trim(),
      installing: '正在安装…',
      error: '重试下载更新'
    };
    button.textContent = labels[state] || '检查并自动下载更新';
  }
  const visible = state === 'available' || state === 'downloading' || state === 'ready';
  els.updatePill.classList.toggle('hidden', !visible);
  els.updatePill.classList.remove('available', 'downloading', 'ready');
  if (!visible) return;
  els.updatePill.classList.add(state);
  els.updatePill.disabled = state !== 'ready';
  els.updatePill.title = version ? `Reduction ${version}` : '软件更新';
  els.updatePillText.textContent = state === 'available'
    ? '有新版本'
    : state === 'downloading'
      ? (progress ? `下载中 ${progress}%` : '下载中')
      : '可更新';
}

const chatScrollKey = 'reduction.chatScroll';
let chatOpened = false;
function restoreChatScroll() {
  const box = els.messages;
  // Opening the conversation always starts at the newest message. A saved offset
  // is only for re-renders while the user is already in this page.
  const opening = !chatOpened;
  const stored = opening ? null : localStorage.getItem(chatScrollKey);
  chatOpened = true;
  if (opening) localStorage.removeItem(chatScrollKey);
  requestAnimationFrame(() => {
    if (box.clientHeight) box.scrollTo({top: stored === null ? box.scrollHeight : Number(stored), behavior: 'instant'});
  });
}
els.messages.addEventListener('scroll', () => {
  const box = els.messages;
  if (!box.clientHeight || !box.childElementCount) return;
  if (box.scrollHeight - box.clientHeight - box.scrollTop < 2) localStorage.removeItem(chatScrollKey);
  else localStorage.setItem(chatScrollKey,String(box.scrollTop));
}, {passive:true});

let bottomScrollFrame = 0;
let autoScrollPending = false;
/** @param {boolean} [force] @param {ScrollBehavior} [behavior] */
export function scrollToBottom(force = false, behavior = force ? 'instant' : 'auto') {
  const box = els.messages;
  if (!force && autoScrollPending) return;
  const nearBottom = box.scrollHeight - box.scrollTop - box.clientHeight < 120;
  if (!force && !nearBottom) return;
  if (bottomScrollFrame && !force) return;
  if (bottomScrollFrame) cancelAnimationFrame(bottomScrollFrame);
  bottomScrollFrame = 0;
  if (behavior === 'smooth') {
    const from = box.scrollTop;
    const start = performance.now();
    function advance(now) {
      const progress = Math.min(1, Math.max(0, (now - start) / 480));
      const eased = progress * progress * (3 - 2 * progress);
      const bottom = box.scrollHeight - box.clientHeight;
      box.scrollTo({ top: from + (bottom - from) * eased, behavior: 'instant' });
      bottomScrollFrame = progress < 1 ? requestAnimationFrame(advance) : 0;
    }
    bottomScrollFrame = requestAnimationFrame(advance);
    return;
  }
  autoScrollPending = true;
  requestAnimationFrame(() => {
    autoScrollPending = false;
    box.scrollTo({ top: box.scrollHeight, behavior });
  });
}

function updateEmptyState() {
  const hasMessages = state.messages.length > 0;
  els.emptyState.classList.toggle('hidden', hasMessages);
  els.messages.style.display = hasMessages ? 'block' : 'none';
}

import { assistantConfigured, pairedApiRoute } from '../core/settings-defaults.js';

let hintChanged = () => {};
export function onHintChanged(handler) {
  hintChanged = typeof handler === 'function' ? handler : () => {};
}
export function updateHint() {
  const workspaceOnly = !assistantConfigured(state.settings)
    && pairedApiRoute('orchestrator', state.settings.roleModels.orchestrator) === 'desktop';
  els.composerHint.textContent = workspaceOnly ? '使用 @工作区 提问' : '';
  hintChanged();
}

export function updateControls() {
  els.sendBtn.disabled = state.loadingAttachments || (!els.textInput.value.trim() && !(state.pictures && state.pictures.length));
  els.micBtn.classList.toggle('recording', state.recording);
}

export function showTextMode() {
  state.textMode = true;
  els.voiceMode.classList.add('hidden');
  els.textMode.classList.remove('hidden');
  if (els.textInput.previousElementSibling !== els.voiceLive) els.textInput.before(els.voiceLive);
  updateControls();
  setTimeout(() => {
    try { els.textInput.focus(); } catch (_) {}
  }, 60);
}

export function showVoiceMode() {
  state.textMode = false;
  try { els.textInput.blur(); } catch (_) {}
  els.textMode.classList.add('hidden');
  els.voiceMode.classList.remove('hidden');
  if (els.voiceLive.parentElement !== els.voiceMode) els.voiceMode.insertBefore(els.voiceLive, els.micBtn);
  updateHint();
  updateControls();
}

let activeSheet = null;
let sheetOpener = null;

function handleSheetKey(event) {
  if (event.defaultPrevented || event.altKey || event.ctrlKey || event.metaKey) return;
  if (event.key === 'Escape') {
    event.preventDefault();
    (activeSheet === els.pcSheet ? els.closePc : els.closeSettings).click();
    return;
  }
  if (event.key !== 'Tab') return;
  const candidates = activeSheet.querySelectorAll('button, input, select, textarea, a[href], summary, [tabindex], [contenteditable=true]');
  const stops = Array.from(candidates).filter(el => el.tabIndex >= 0 &&
    !el.matches(':disabled, details:not([open]) > :not(summary), details:not([open]) > :not(summary) *') &&
    !el.closest('[inert]') && el.getClientRects().length && getComputedStyle(el).visibility === 'visible');
  const first = stops[0], last = stops[stops.length - 1];
  if (event.shiftKey ? document.activeElement === first : document.activeElement === last) {
    event.preventDefault();
    (event.shiftKey ? last : first)?.focus();
  }
}

export function openSheet(sheet, backdrop) {
  if (!activeSheet) {
    const opener = document.activeElement;
    sheetOpener = opener && opener !== document.body ? opener : (sheet === els.pcSheet ? els.pcBtn : els.settingsBtn);
  } else {
    activeSheet.removeEventListener('keydown', handleSheetKey);
    activeSheet.classList.add('hidden');
    (activeSheet === els.pcSheet ? els.pcBackdrop : els.settingsBackdrop).classList.add('hidden');
  }
  activeSheet = sheet;
  /** @type {HTMLElement} */ (document.querySelector('.app')).inert = true;
  backdrop.classList.remove('hidden');
  sheet.classList.remove('hidden');
  sheet.addEventListener('keydown', handleSheetKey);
  (sheet === els.pcSheet ? els.closePc : els.closeSettings).focus({preventScroll:true});
}

export function closeSheets() {
  if (activeSheet) {
    activeSheet.removeEventListener('keydown', handleSheetKey);
    activeSheet = null;
    /** @type {HTMLElement} */ (document.querySelector('.app')).inert = false;
  }
  for (const element of [
    els.settingsSheet,
    els.pcSheet,
    els.settingsBackdrop,
    els.pcBackdrop
  ]) {
    element.classList.add('hidden');
  }
  if (sheetOpener?.isConnected) sheetOpener.focus({preventScroll:true});
  sheetOpener = null;
}

export function showRecordingBar(hint) {
  state.recording = true;
  els.recordingBar.classList.remove('hidden');
  els.recordingHint.textContent = hint;
  els.micBtn.classList.add('recording');
}

export function setRecordingTime(text) {
  els.recordingTime.textContent = text;
}

/** Keeps the text node so the settled prefix is not redrawn while only the current sentence changes. */
function setPartialText(element, text) {
  const node = element.firstChild;
  if (node && node.nodeType === Node.TEXT_NODE) {
    if (node.nodeValue !== text) node.nodeValue = text;
  } else {
    element.textContent = text;
  }
}

/**
 * Shows the finalized prefix and the sentence still being heard, in separate style but one line.
 * The area is opened once, empty, when listening starts and keeps one size until it is cleared:
 * words arriving, a sentence being rewritten or settled never move the rest of the page.
 */
export function showVoicePartial(finalized, tentative) {
  setPartialText(els.voicePartialFinal, finalized);
  setPartialText(els.voicePartialTentative, tentative);
  els.voicePartial.classList.toggle('waiting', !finalized && !tentative);
  els.voicePartial.classList.remove('hidden');
  els.voicePartial.scrollLeft = els.voicePartial.scrollWidth;
}

export function clearVoicePartial() {
  els.voicePartial.classList.add('hidden');
  setPartialText(els.voicePartialFinal, '');
  setPartialText(els.voicePartialTentative, '');
  els.voicePartial.scrollLeft = 0;
}

export function hideRecordingBar() {
  state.recording = false;
  clearInterval(state.recTimer);
  state.recTimer = null;
  els.recordingBar.classList.add('hidden');
  els.micBtn.classList.remove('recording');
}

export function setPcStatus(text, kind) {
  if (els.pcStatus.textContent !== text) els.pcStatus.textContent = text;
  if (els.pcStatus.classList.contains('ok') !== (kind === 'ok')) els.pcStatus.classList.toggle('ok', kind === 'ok');
  if (els.pcStatus.classList.contains('err') !== (kind === 'err')) els.pcStatus.classList.toggle('err', kind === 'err');
}

export function setPcOutput(text) {
  els.pcOutput.textContent = text || '';
}

export function setAppInfo(text) {
  els.appInfo.textContent = text || '';
}

const renderedMessages = new WeakMap();
const failedMessageImages = new WeakSet();
const expandedSummaries = new Set();

function createMessageNode(message) {
  const row = document.createElement('div');
  row.className = `msg-row ${message.role}`;
  row.addEventListener('error', event => {
    if (event.target instanceof HTMLImageElement) failedMessageImages.add(event.target);
  }, true);
  row.addEventListener('load', event => {
    if (event.target instanceof HTMLImageElement) failedMessageImages.delete(event.target);
  }, true);

  const bubble = document.createElement('div');
  bubble.className = message.role === 'assistant' ? 'bubble markdown' : 'bubble';
  if (message.role === 'assistant' && typeof message.speech === 'string' && message.speech.trim()) {
    renderAssistantSummary(bubble, message);
  } else if (message.role === 'assistant') {
    renderAssistantContent(bubble, message.content, message.cards, message.undos);
  } else {
    renderText(bubble, message.content);
  }

  const trace = document.createElement('div');
  trace.className = 'tool-trace hidden';

  for (const file of message.attachments || []) {
    const link = document.createElement('a');
    link.href = '/message-original/' + encodeURIComponent(message.id) + '/' + encodeURIComponent(file.id);
    link.download = file.name;
    link.textContent = file.name;
    if (['image/jpeg','image/png','image/webp','image/gif'].includes(file.mime)) {
      const image = document.createElement('img');
      image.src = link.href;
      image.alt = file.name;
      image.loading = 'lazy';
      link.replaceChildren(image);
    }
    link.className = 'message-original';
    bubble.append(link);
  }
  if (message.localPictures?.length) {
    const strip = document.createElement('div');
    strip.className = 'bubble-pictures';
    for (const url of message.localPictures) {
      const image = document.createElement('img');
      image.src = url;
      strip.appendChild(image);
    }
    bubble.append(strip);
  }
  messageMenu.bind(bubble, message);
  if (message.role === 'assistant') row.appendChild(trace);
  row.appendChild(bubble);
  // A send the host refused (localFailed), or a saved message whose turn failed (failed).
  if (message.role === 'user' && (message.localFailed || message.failed)) {
    const retry = document.createElement('button');
    retry.type = 'button';
    retry.className = 'send-retry';
    retry.dataset.retrySend = '';
    retry.textContent = '重试';
    row.append(retry);
  }
  if (message.role === 'user' && message.merged) appendMergedMarker(row, message);
  return { row, bubble, trace };
}

function appendMergedMarker(row, message) {
  let marker = row.querySelector('[data-merged]');
  if (!marker) {
    marker = document.createElement('small');
    marker.dataset.merged = '';
    marker.setAttribute('role', 'status');
    marker.style.color = 'var(--muted)';
    row.append(marker);
  }
  marker.textContent = '已并入正在处理的这一轮';
  row.querySelector('[data-received]')?.remove();
  message.merged = true;
  return marker;
}

/** Updates a user row's merged marker in place while another reply is still streaming. */
export function setUserMerged(messageId, merged) {
  const index = state.messages.findIndex(message => message.id === messageId && message.role === 'user');
  if (index < 0) return;
  const message = state.messages[index];
  const row = els.messages.children[index];
  if (merged) {
    if (row) appendMergedMarker(row, message);
    else message.merged = true;
  } else {
    message.merged = false;
    row?.querySelector('[data-merged]')?.remove();
  }
}

/** Shows what was heard first; the full written reply waits behind an explicit expand. */
export function renderAssistantSummary(bubble, message) {
  const expanded = Boolean(message.id && expandedSummaries.has(message.id));
  const full = String(message.content ?? '');
  const hasFull = full !== '' && full !== String(message.speech ?? '');
  bubble.replaceChildren();
  const speech = document.createElement('div');
  speech.className = 'assistant-speech';
  // The summary is written for the eye and may carry light Markdown, so it renders like the body.
  renderAssistantContent(speech, message.speech);
  bubble.append(speech);
  if (!hasFull) {
    if (message.id) expandedSummaries.delete(message.id);
    renderReplyCardLinks(bubble, message.cards, message.undos, undoReplyCard);
    return;
  }
  const detail = document.createElement('div');
  detail.className = 'assistant-detail hidden';
  detail.id = 'assistant-detail-' + (message.id || Math.random().toString(36).slice(2));
  const toggle = document.createElement('button');
  toggle.type = 'button';
  toggle.className = 'bubble-expand';
  toggle.textContent = '展开';
  toggle.setAttribute('aria-expanded', 'false');
  toggle.setAttribute('aria-controls', detail.id);
  if (expanded) {
    renderAssistantContent(detail, full);
    detail.classList.remove('hidden');
    toggle.setAttribute('aria-expanded', 'true');
    toggle.textContent = '收起';
  } else {
    // Keep the original text in the collapsed row. Format this revision only on first reveal.
    detail.textContent = full;
    toggle.addEventListener('click', () => renderAssistantContent(detail, full), {once:true});
  }
  toggle.addEventListener('click', () => {
    const open = detail.classList.toggle('hidden') === false;
    if (message.id) {
      if (open) expandedSummaries.add(message.id); else expandedSummaries.delete(message.id);
    }
    toggle.setAttribute('aria-expanded', String(open));
    toggle.textContent = open ? '收起' : '展开';
  });
  bubble.append(toggle, detail);
  renderReplyCardLinks(bubble, message.cards, message.undos, undoReplyCard);
}

/** Draws a reply: the text that is read aloud, as Markdown. */
export function renderAssistantContent(bubble, text, cards, undos) {
  if (!bubble) return;
  const scrollable = '.text-table-scroll, pre, .katex-display';
  const offsets = Array.from(bubble.querySelectorAll(scrollable), el => el.scrollLeft);
  renderText(bubble, text, {markdown:true, breaks:true});
  if (offsets.some(Boolean)) {
    bubble.querySelectorAll(scrollable).forEach((el, index) => { if (offsets[index]) el.scrollLeft = offsets[index]; });
  }
  if (cards !== undefined || undos !== undefined) renderReplyCardLinks(bubble, cards, undos, undoReplyCard);
}

// Each element is a block already drawn, in order: its boundary key and the nodes that belong to it.
// scanStart is where the earliest unsettled block begins, so the next update lexes only that block
// and what followed. An unclosed display formula keeps its opening block unsettled across blank lines.
const assistantStreams = new WeakMap();

function scanBlocks(source) {
  const markdown = window.ReductionMarkdown;
  const boundaries = typeof markdown?.blocks === 'function' ? markdown.blocks(source) : [{raw: source, pending: false}];
  const items = [];
  let offset = 0, lastStart = 0, pendingStart = -1, pendingCount = 0;
  for (const boundary of boundaries) {
    const raw = String(boundary?.raw ?? '');
    if (raw.trim()) {
      if (pendingStart < 0 && boundary.pending) {
        pendingStart = offset;
        pendingCount = items.length;
      }
      items.push({raw, key: raw.replace(/\s+$/, ''), nodes: null});
      lastStart = offset;
    }
    offset += raw.length;
  }
  return {
    items,
    lastStart: pendingStart >= 0 ? pendingStart : lastStart,
    stableCount: pendingStart >= 0 ? pendingCount : Math.max(0, items.length - 1),
    total: offset,
  };
}

/** Draws a reply in progress: settled blocks keep their nodes, only the changing tail is redrawn. */
export function renderAssistantStream(bubble, text) {
  if (!bubble) return;
  const source = String(text ?? '');
  let state = assistantStreams.get(bubble);
  // A tool turn or a restored reply can replace the bubble behind this state; start over.
  if (state && (state.scanStart > source.length || state.blocks.some(block => block.nodes.some(node => node.parentNode !== bubble)))) {
    bubble.replaceChildren();
    state = null;
  }
  if (!state) bubble.replaceChildren();
  let base = state ? state.blocks.slice(0, state.stableCount) : [];
  let scanStart = state ? state.scanStart : 0;
  let suffix = source.slice(scanStart);
  let scanned = scanBlocks(suffix);
  if (scanned.total !== suffix.length) {
    state = null; base = []; scanStart = 0; suffix = source; scanned = scanBlocks(suffix);
    bubble.replaceChildren();
  }
  if (!scanned.items.length) return;
  const sequence = [...base, ...scanned.items];
  const drawn = state ? state.blocks : [];
  let shared = 0;
  while (shared < drawn.length && shared < sequence.length && drawn[shared].key === sequence[shared].key) {
    sequence[shared].nodes = drawn[shared].nodes;
    shared++;
  }
  for (let index = shared; index < drawn.length; index++) {
    for (const node of drawn[index].nodes) node.remove();
  }
  for (let index = shared; index < sequence.length; index++) {
    const holder = document.createElement('div');
    renderAssistantContent(holder, sequence[index].raw);
    sequence[index].nodes = [...holder.childNodes];
    for (const node of sequence[index].nodes) bubble.append(node);
  }
  assistantStreams.set(bubble, {
    blocks: sequence,
    stableCount: base.length + scanned.stableCount,
    scanStart: scanStart + scanned.lastStart,
  });
}

export function appendMessage(role, content) {
  const message = { role, content };
  state.messages.push(message);
  const node = createMessageNode(message);
  els.messages.appendChild(node.row);
  updateEmptyState();
  scrollToBottom(true);
  return { message, bubble: node.bubble, trace: node.trace };
}

function formatToolArgs(raw) {
  try {
    const value = JSON.parse(raw || '{}');
    return Object.entries(value)
      .map(([key, item]) => `${key}: ${typeof item === "string" ? item : JSON.stringify(item)}`)
      .join('\n');
  } catch (_) {
    return String(raw || '');
  }
}

function toolSection(label, text) {
  const section = document.createElement('div');
  section.className = 'tool-section';
  const title = document.createElement('div');
  title.className = 'tool-label';
  title.textContent = label;
  const body = document.createElement('div');
  body.className = 'tool-text';
  body.textContent = text;
  section.append(title, body);
  return section;
}

function clock(date) {
  const two = (value) => String(value).padStart(2, '0');
  return two(date.getHours()) + ':' + two(date.getMinutes());
}

/** A tool call begins: one line with its summary. What went in is behind a tap. */
export function addToolTrace(trace, name, summary, argumentsJson) {
  if (!trace) return;
  trace.classList.remove('hidden');
  const line = document.createElement('div');
  line.className = 'tool-line running';
  line.dataset.name = name;
  const head = document.createElement('div');
  head.className = 'tool-head';
  const dot = document.createElement('span');
  dot.className = 'tool-dot';
  const title = document.createElement('span');
  title.className = 'tool-summary';
  title.textContent = summary || name;
  const time = document.createElement('span');
  time.className = 'tool-time';
  time.textContent = '进行中';
  head.append(dot, title, time);
  const body = document.createElement('div');
  body.className = 'tool-body';
  body.appendChild(toolSection('工具', name));
  body.appendChild(toolSection('输入', formatToolArgs(argumentsJson)));
  line.append(head, body);
  head.addEventListener('click', () => line.classList.toggle('open'));
  trace.appendChild(line);
  scrollToBottom();
}

/** The call is over: the line shows when it finished and whether it worked. */
export function finishToolTrace(trace, name, durationMs, success, result, {restored = false} = {}) {
  if (!trace) return;
  const lines = Array.from(trace.querySelectorAll('.tool-line.running'));
  const line = lines.find((item) => item.dataset.name === name);
  if (!line) return;
  line.classList.remove('running');
  line.classList.add(success ? 'done' : 'failed');
  const time = line.querySelector('.tool-time');
  if (time) time.textContent = restored ? (success ? '已完成' : '失败') : (success ? '' : '失败 ') + clock(new Date());
  const body = line.querySelector('.tool-body');
  if (!body) return;
  if (result) body.appendChild(toolSection('输出', String(result)));
  body.appendChild(toolSection('用时', (durationMs / 1000).toFixed(1) + ' 秒'));
}

/** The reply ended: a call still marked as running never finished. */
export function settleToolTrace(trace) {
  if (!trace) return;
  for (const line of trace.querySelectorAll('.tool-line.running')) {
    line.classList.remove('running');
    line.classList.add('failed');
    const time = line.querySelector('.tool-time');
    if (time) time.textContent = '已中断';
  }
}

export function removeMessage(message) {
  const index = state.messages.indexOf(message);
  if (index >= 0) state.messages.splice(index, 1);
  renderAll();
}

export function revealReply(id) {
  const index = state.messages.findIndex(message => message.role === 'assistant' && message.id === id);
  const row = els.messages.children[index];
  if (!row) return false;
  showPage('stream');
  const toggle = row.querySelector('.bubble-expand[aria-expanded="false"]');
  if (toggle instanceof HTMLButtonElement) toggle.click();
  if (bottomScrollFrame) cancelAnimationFrame(bottomScrollFrame);
  bottomScrollFrame = 0;
  requestAnimationFrame(() => row.scrollIntoView({block:'start', behavior:'instant'}));
  return true;
}

export function renderAll() {
  // A message keeps its row while its stable id and rendered data stay the same; anything
  // else (a new library, an edited message) is rebuilt.
  const available = new Map();
  for (const row of els.messages.children) {
    const rendered = renderedMessages.get(row);
    if (rendered === undefined) continue;
    if (!available.has(rendered)) available.set(rendered, []);
    available.get(rendered).push(row);
  }
  const entries = state.messages.map(message => {
    // Include identity, diagnostics and attachment/retry metadata, not just text.
    const key = JSON.stringify([message.id ?? null, message]);
    const row = available.get(key)?.shift() || createMessageNode(message).row;
    renderedMessages.set(row, key);
    for (const image of row.querySelectorAll('img')) {
      if (failedMessageImages.has(image)) {
        failedMessageImages.delete(image);
        image.src = image.currentSrc || image.src;
      }
    }
    return { message, row };
  });
  const retained = new Set(entries.map(entry => entry.row));
  let changed = false;
  for (const row of [...els.messages.childNodes]) {
    if (!retained.has(row)) {
      row.remove();
      changed = true;
    }
  }
  let next = els.messages.firstChild;
  for (const { message, row } of entries) {
    if (row !== next) {
      els.messages.insertBefore(row, next);
      changed = true;
    }
    next = row.nextSibling;
    observeRenderedMessage(message, row);
  }
  updateEmptyState();
  if (changed) restoreChatScroll();
  refreshRenderedDiagnostics();
}
