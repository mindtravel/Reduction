import { fitTextArea } from './components/text-field.js';
import { decodeVoice } from "./core/host-payload.js";
import { bindNativeEvents } from './core/native-events.js';
import * as pictures from './features/chat/pictures.js';
import { callBridge } from './core/bridge.js';
import * as agentActivity from './features/agents/activity.js';
import * as cards from './features/cards/cards.js';
import { createCardReferenceRenderer } from './features/cards/card-reference-renderer.js';
import * as chat from './features/chat/chat.js';
import { registerReferenceRenderer } from './rendering/references.js';
import * as pc from './features/pc/pc.js';
import * as settings from './features/settings/settings.js';
import { state } from './core/state.js';
import { loadHistory } from './features/chat/history-store.js';
import { ComposerDrafts } from './features/chat/composer-drafts.js';
import { initializeChatDiagnostics, recordDraftObservation, chatPageInstanceId } from './features/chat/diagnostics.js';
import { prepareUpdateInstall } from './features/chat/update-install.js';
import { loadSettings } from './features/settings/settings-store.js';
import { refreshConnectSummary, readConnectSummary } from './features/settings/tool-plugins.js';
import { modelResolution } from './core/settings-defaults.js';
import * as ui from './ui/ui.js';
import * as voice from './features/voice/voice.js';
import { playSplash } from './ui/splash.js';

import { previewSkin, restoreAppearance } from './core/appearance.js';
import { restoreTextSize, resizeText } from './core/text-size.js';

registerReferenceRenderer(createCardReferenceRenderer());
restoreTextSize();
window.addEventListener('keydown', resizeText, true);

let lastPcWorkspaceConnection;
let incomingReplyOrigin = '';

window.Native = bindNativeEvents({
  onAppearanceChanged(json) { restoreAppearance(json); },
  onMicPermission(granted) {
    voice.handleMicPermission(granted);
  },

  onCaptureDiscarded(id, outcome) {
    voice.handleDiscarded(id, outcome);
  },
  onCaptureText(id, submission, text) {
    voice.handleCaptureText(id, submission, text);
  },

  onRecordingStart(id) {
    voice.handleRecordingStart(id);
  },

  onRecordingLimit(id) {
    voice.handleRecordingLimit(id);
  },

  onAsrResult(id, ok, text) {
    voice.handleAsrResult(id, ok, text);
  },

  onVoiceState(name) {
    voice.applyVoiceState(name);
  },

  onVoicePartial(finalized, tentative) {
    voice.showPartial(finalized, tentative);
  },

  onVoiceError(message) {
    voice.showVoiceError(message);
  },

  onStatus(id, status) {
    chat.handleStatus(id, status);
  },

  onReplyBegin(id, text) {
    composerHistoryChanged = true;
    chat.handleBegin(id, text, incomingReplyOrigin);
  },

  onAgentReplyBegin(id) {
    chat.handleReportBegin(id, incomingReplyOrigin);
    refreshComposerHistory(state.messages);
  },

  onMessageMerged(id, text) {
    chat.handleMerged(id, text);
  },

  onUserMessageEcho(submissionId, text) {
    chat.handleUserMessageEcho(submissionId, text);
  },

  onUserMessageAccepted(submissionId, messageId) {
    chat.handleUserMessageAccepted(submissionId, messageId);
  },

  onChatToken(id, token) {
    chat.handleToken(id, token);
  },

  onToolStarted(id, name, summary, argumentsJson) {
    chat.handleToolStarted(id, name, summary, argumentsJson);
  },

  onToolFinished(id, name, durationMs, success, result) {
    chat.handleToolFinished(id, name, durationMs, success, result);
  },

  onChatSpeech(id, summary, spoken) {
    chat.handleSpeech(id, summary, spoken);
  },

  onChatDone(id, full) {
    chat.handleDone(id, full);
    composerHistoryChanged = true;
  },

  onChatError(id, message) {
    chat.handleError(id, message);
  },

  onChatAborted(id) {
    chat.handleAborted(id);
  },

  onTtsStart(id) {
    chat.handleTtsStart(id);
  },

  onTtsDone(id) {
    chat.handleTtsDone(id);
  },

  onTtsError(id, message) {
    chat.handleTtsError(id, message);
  },

  onTtsStopped(id) {
    chat.handleTtsStopped(id);
  },

  onUpdateState(state, version, progress) {
    ui.setUpdateState(state, version, progress);
  },

  onTaskRead(id, payload) {
    window.dispatchEvent(new CustomEvent('reduction-task-read',{detail:{id,payload}}));
  },
  onPersonalConflict(count) { ui.toast(`同步发现 ${count} 处冲突，已保留编辑内容和可恢复版本。`); },

  onCardExport(message) { ui.toast(message); },

  onCardJobDone(id, result) {
    window.dispatchEvent(new CustomEvent('reduction-card-job', {detail:{id, result}}));
  },

  onCardsChanged(name) {
    cards.onChanged(name);
    if (!state.busy && state.messages.some(message => message.undos?.length)) {
      state.messages = loadHistory();
      refreshComposerHistory(state.messages);
      ui.renderAll();
    }
  },

  onAgentActivity(payload) {
    agentActivity.update(payload);
  },

  onTasksChanged() {
    window.dispatchEvent(new Event('reduction-tasks-changed'));
  },

  onOpenCard(name) {
    cards.openLinkedCard(name);
  },

  onOpenSettings(target) {
    settings.openSettingsAt(typeof target === 'string' ? target : 'connect');
  },

  // The conversation took in lines from the user's other device: drawn again, unless a reply is being written.
  onHistoryChanged() {
    composerHistoryChanged = true;
    if (state.busy) return;
    chat.replaceHistory(loadHistory());
    refreshComposerHistory(state.messages);
    ui.renderAll();
  },
  onMemosChanged() {
    cards.onMemosChanged();
  },

  onAssetsUpdated(version) {
    ui.toast('界面资源已更新，重启 App 生效');
  },

  onPcConnection(state) {
    const connection = pc.refreshAll(state);
    if (document.documentElement.classList.contains('desktop-client') ||
        connection === lastPcWorkspaceConnection ||
        ['connecting', 'checking'].includes(connection)) return;
    lastPcWorkspaceConnection = connection;
    window.dispatchEvent(new Event('reduction-phone-workspace-access-changed'));
  },

  onPcLibraryState() { pc.refreshLibraryState(); },
  onPcTaskModelsChanged() { window.dispatchEvent(new Event('reduction-phone-workspace-access-changed')); },

  onUpdateError(message) {
    ui.toast(message || '自动更新失败');
  },

  onPcHostVerified(id) { pc.hostVerified(id); },

  onPcInfo(id, json) {
    pc.handlePcInfo(id, json);
  },

  onPcStatus(id, text) {
    pc.handlePcStatus(id, text);
  },

  onPcError(id, message) {
    pc.handlePcError(id, message);
  },

  onPointerHold(held) {
    window.dispatchEvent(new CustomEvent('reduction-pointer-hold', {detail: held}));
  },

  onError(id, message) {
    if (id === 'diagnostic-storage') {
      ui.toast(message || '诊断日志保存异常，请检查磁盘并迁移日志。');
      return;
    }
    if (state.recording) voice.cancelRecording();
    chat.handleSubmissionError(id);
    ui.toast(message || '出错了');
    ui.setStatus('');
  }
});

window.onAndroidBack = function () {
  if (!ui.els.pcSheet.classList.contains('hidden')) {
    pc.closePc();
    return true;
  }
  if (!ui.els.settingsSheet.classList.contains('hidden')) {
    ui.closeSheets();
    return true;
  }
  if (cards.back()) return true;
  if (state.page === 'cards') {
    ui.showPage('stream');
    return true;
  }
  return false;
};

pictures.bind();

const textInput = ui.els.textInput;
initializeChatDiagnostics();
const composerDrafts = new ComposerDrafts(localStorage, recordDraftObservation, chatPageInstanceId, {recover:true, defer:true});
if(composerDrafts.warning)ui.toast(composerDrafts.warning);

let exitWorkTimer = null;
function exitWorkItems() {
  const items = [];
  try { items.push(...cards.exitWork()); } catch (_) {}
  if (composerDrafts.text.trim()) items.push('输入框有草稿');
  return items;
}
async function reportExitWork() {
  if (!document.documentElement.classList.contains('desktop-client')) return;
  try {
    await fetch('/exit/work', {method:'POST', headers:{'X-Reduction':'1','Content-Type':'application/json'},
      body:JSON.stringify({items: exitWorkItems()}), cache:'no-store'});
  } catch (_) {}
}
function scheduleExitWork() {
  clearTimeout(exitWorkTimer);
  exitWorkTimer = setTimeout(reportExitWork, 80);
}
window.addEventListener('reduction-exit-work-changed', scheduleExitWork);
function flushLocalDrafts() {
  try { composerDrafts.flushSave(); } catch (_) {}
  try { cards.flushExitDrafts(); } catch (_) {}
}
/** @type {any} */ (window).ReductionFlushExitDrafts = flushLocalDrafts;
async function confirmExitDialog(items) {
  const dialog = document.createElement('dialog');
  dialog.className = 'approval-dialog';
  dialog.setAttribute('aria-modal', 'true');
  const title = document.createElement('h2');
  title.textContent = '退出 Reduction';
  const message = document.createElement('p');
  message.className = 'approval-message';
  message.textContent = '还有 ' + items.length + ' 件事在进行：' + items.join('、');
  const actions = document.createElement('div');
  actions.className = 'approval-actions';
  const cancel = document.createElement('button');
  cancel.type = 'button'; cancel.textContent = '取消';
  const exit = document.createElement('button');
  exit.type = 'button'; exit.textContent = '仍然退出';
  actions.append(cancel, exit);
  dialog.append(title, message, actions);
  document.body.append(dialog);
  let resolve;
  const answer = new Promise(done => { resolve = done; });
  const close = value => { try { dialog.close(); } catch (_) {} dialog.remove(); resolve(value); };
  cancel.addEventListener('click', () => close(false));
  exit.addEventListener('click', () => close(true));
  dialog.addEventListener('cancel', event => { event.preventDefault(); close(false); });
  if (typeof dialog.showModal === 'function') dialog.showModal(); else dialog.setAttribute('open','');
  return answer;
}
async function requestFullExit() {
  flushLocalDrafts();
  await reportExitWork();
  const host = window.chrome && window.chrome.webview;
  if (host) {
    host.postMessage('exit');
    return;
  }
  const postJson = (body) => fetch('/exit', {method:'POST',
    headers:{'X-Reduction':'1','Content-Type':'application/json'}, body:JSON.stringify(body), cache:'no-store'});
  try {
    const response = await postJson({});
    if (!response.ok) throw Error();
    const answer = await response.json();
    if (answer.status === 'confirm') {
      const items = Array.isArray(answer.items) ? answer.items.map(String) : [];
      if (!(await confirmExitDialog(items))) return;
      const confirmed = await postJson({confirm:true});
      if (!confirmed.ok) throw Error();
    } else if (answer.status !== 'exiting') throw Error();
    ui.closeSheets();
    ui.toast('正在退出…');
  } catch (_) {
    ui.toast('未能退出，请重试');
  }
}
window.addEventListener('reduction-open-reply', event => {
  const id = /** @type {CustomEvent} */ (event).detail;
  if (!id || typeof id !== 'string') return;
  // The live conversation snapshot already holds the saved reply: expanding must not block on a host read.
  if (!ui.revealReply(id)) ui.toast(state.busy ? '请等当前回复完成后再展开' : '这条回复已不在当前对话中');
});

window.addEventListener('reduction-desktop-reconnected',()=>composerDrafts.flushNow());
document.addEventListener('visibilitychange',()=>{
  if(document.visibilityState==='visible')composerDrafts.flushDiagnostics();
  else composerDrafts.flushNow();
});
window.addEventListener('pagehide',()=>{composerDrafts.flushNow();reportExitWork();});
window.prepareUpdateInstall = () => prepareUpdateInstall({
  attachments: state.pictures, loading: state.loadingAttachments,
  saveDraft: () => composerDrafts.edit(textInput.value)
});
let composerHistoryChanged = false;
let inputComposing = false;

/** Keeps the one-line input compact and lets a pasted body grow, up to a point. */
function fitTextInput() {
  fitTextArea(textInput, 160);
}

let fitScheduled = false;
function scheduleFitTextInput() {
  if (fitScheduled) return;
  fitScheduled = true;
  requestAnimationFrame(() => { fitScheduled = false; fitTextInput(); });
}

// A restored draft may first be loaded while the composer is hidden.
let measuredInputWidth = 0;
new ResizeObserver(() => {
  const width = textInput.clientWidth;
  if (width === measuredInputWidth) return;
  measuredInputWidth = width;
  fitTextInput();
}).observe(textInput);

function refreshComposerHistory(messages) {
  composerDrafts.setHistory(messages);
  composerHistoryChanged = false;
  if (textInput.value !== composerDrafts.text) showInInput(composerDrafts.text);
}

function showInInput(text) {
  textInput.value = text;
  fitTextInput();
  ui.updateControls();
  const end = text.length;
  try { textInput.setSelectionRange(end, end); } catch (_) {}
}

let caretMirror = null;

function caretLineMetrics() {
  const style = getComputedStyle(textInput);
  if (!caretMirror) {
    caretMirror = document.createElement('div');
    caretMirror.setAttribute('aria-hidden', 'true');
    caretMirror.style.position = 'absolute';
    caretMirror.style.top = '-10000px';
    caretMirror.style.left = '-10000px';
    caretMirror.style.visibility = 'hidden';
    caretMirror.style.pointerEvents = 'none';
    caretMirror.style.whiteSpace = 'pre-wrap';
    caretMirror.style.wordWrap = 'break-word';
    caretMirror.style.overflowWrap = 'break-word';
    caretMirror.style.boxSizing = 'content-box';
    document.body.appendChild(caretMirror);
  }
  for (const prop of ['fontFamily', 'fontSize', 'fontWeight', 'fontStyle', 'fontVariant', 'letterSpacing', 'lineHeight', 'textTransform', 'textIndent', 'tabSize']) {
    caretMirror.style[prop] = style[prop];
  }
  const padLeft = parseFloat(style.paddingLeft) || 0;
  const padRight = parseFloat(style.paddingRight) || 0;
  const padTop = parseFloat(style.paddingTop) || 0;
  const padBottom = parseFloat(style.paddingBottom) || 0;
  caretMirror.style.width = Math.max(0, textInput.clientWidth - padLeft - padRight) + 'px';
  caretMirror.style.paddingTop = padTop + 'px';
  caretMirror.style.paddingRight = padRight + 'px';
  caretMirror.style.paddingBottom = padBottom + 'px';
  caretMirror.style.paddingLeft = padLeft + 'px';

  const value = textInput.value;
  const caret = textInput.selectionStart === null ? value.length : textInput.selectionStart;
  caretMirror.textContent = value.slice(0, caret);
  const marker = document.createElement('span');
  marker.textContent = value.slice(caret, caret + 1) || '\u200b';
  caretMirror.appendChild(marker);
  caretMirror.appendChild(document.createTextNode(value.slice(caret + 1)));

  const lineHeight = parseFloat(style.lineHeight) || (parseFloat(style.fontSize) || 15) * 1.5;
  return {
    lineTop: marker.offsetTop,
    height: caretMirror.scrollHeight,
    lineHeight,
    padTop,
    padBottom
  };
}

function onFirstVisualLine() {
  const metrics = caretLineMetrics();
  return metrics.lineTop - metrics.padTop < metrics.lineHeight / 2;
}

function onLastVisualLine() {
  const metrics = caretLineMetrics();
  return metrics.lineTop + metrics.lineHeight >= metrics.height - metrics.padBottom - 1;
}

function moveHistory(direction) {
  // Streamed bubbles arrive before a screen refresh and carry no stored message ID.
  // Read the accepted history once when it changes, keeping equal-text entries distinct.
  if (composerHistoryChanged) refreshComposerHistory(loadHistory());
  if (!composerDrafts.move(direction)) return false;
  showInInput(composerDrafts.text);
  return true;
}

async function sendFromInput() {
  if (state.loadingAttachments) return;
  if (!composerDrafts.text.trim() && !state.pictures?.length) return;
  const draft = composerDrafts.take();
  showInInput(composerDrafts.text);
  const sending = chat.sendText(draft.text, '', {
    onRejected: attachments => {
      if (!composerDrafts.matches(draft) || state.pictures?.length) return true;
      composerDrafts.restore(draft);
      pictures.restore(attachments);
      showInInput(composerDrafts.text);
      return false;
    }
  });
  const accepted = await sending;
  if (accepted) composerHistoryChanged = true;
  // The send button becomes disabled. Keep keyboard input on the next message.
  if (state.textMode && (document.activeElement === document.body || document.activeElement === ui.els.sendBtn)) {
    textInput.focus({preventScroll: true});
  }
}

ui.els.sendBtn.addEventListener('click', sendFromInput);
document.addEventListener('click', (event) => {
  const button = event.target instanceof Element ? event.target.closest('[data-retry-send]') : null;
  if (!button) return;
  const row = button.closest('.msg-row');
  const index = row ? Array.from(ui.els.messages.children).indexOf(row) : -1;
  if (index >= 0) chat.retryMessage(state.messages[index]);
});

document.addEventListener('click', (event) => {
  if (event.defaultPrevented || !(event.target instanceof Element)) return;
  const link = event.target.closest('a[href^="#card="],a[href^="#workspace-report="],a[href^="#chief-report="],a[href^="#task-original="]');
  if (!link) return;
  event.preventDefault();
  const href = /** @type {string} */ (link.getAttribute('href'));
  if (href.startsWith('#card=')) cards.openReference(href);
  else if (event.isTrusted) window.dispatchEvent(new CustomEvent(
    href.startsWith('#workspace-report=') || href.startsWith('#chief-report=') ? 'open-workspace-report' : 'open-task-original', {detail:href}));
});

textInput.addEventListener('input', () => {
  composerDrafts.edit(textInput.value);
  scheduleExitWork();
  scheduleFitTextInput();
  ui.updateControls();
});
textInput.addEventListener('compositionstart', () => { inputComposing = true; });
textInput.addEventListener('compositionend', () => { inputComposing = false; });
textInput.addEventListener('blur', () => { inputComposing = false; });
// Enter sends, as it did when the input held one line; Shift+Enter keeps a line break.
textInput.addEventListener('keydown', (event) => {
  if (event.key === 'Enter' && !event.shiftKey) {
    if (event.isComposing || event.keyCode === 229 || inputComposing) return;
    event.preventDefault();
    sendFromInput();
    return;
  }
  if (event.key !== 'ArrowUp' && event.key !== 'ArrowDown') return;
  if (event.isComposing || event.keyCode === 229 || inputComposing) return;
  if (event.shiftKey || event.ctrlKey || event.altKey || event.metaKey) return;
  const start = textInput.selectionStart;
  const end = textInput.selectionEnd;
  const before = start === null ? '' : textInput.value.slice(0, start);
  const after = end === null ? '' : textInput.value.slice(end);
  if (start !== end) return;
  if (event.key === 'ArrowUp') {
    if (before.includes('\n') || !onFirstVisualLine()) return;
    if (moveHistory('up')) event.preventDefault();
  } else {
    if (after.includes('\n') || !onLastVisualLine()) return;
    if (moveHistory('down')) event.preventDefault();
  }
});

ui.els.micBtn.addEventListener('pointerdown', voice.onMicDown);
window.addEventListener('pointerup', voice.onMicUp);
window.addEventListener('pointercancel', voice.onMicCancel);
ui.els.micBtn.addEventListener('click', (event) => {
  event.preventDefault();
  // Pointer presses already handle tap and hold. Keyboard and assistive activation send a click without a pointer.
  if (event.detail === 0) {
    voice.onMicDown();
    voice.onMicUp();
  }
});
ui.els.micBtn.addEventListener('contextmenu', (event) => event.preventDefault());
ui.els.voiceBtn.addEventListener('click', ui.showVoiceMode);

ui.els.cancelRecording.addEventListener('click', (event) => {
  event.preventDefault();
  voice.cancelRecording();
});

ui.els.settingsBtn.addEventListener('click', settings.openSettings);
window.addEventListener('open-settings', event => {
  if (/** @type {CustomEvent} */ (event).detail) settings.openSettingsAt(/** @type {CustomEvent} */ (event).detail);
  else settings.openSettings();
});
ui.els.closeSettings.addEventListener('click', ui.closeSheets);
ui.els.settingsBackdrop.addEventListener('click', ui.closeSheets);
ui.els.saveSettings.addEventListener('click', settings.saveSettingsForm);
ui.els.testTts.addEventListener('click', settings.testTts);
ui.els.clearAudioCache.addEventListener('click', settings.clearAudioCache);
ui.els.clearHistory.addEventListener('click', () => {
  settings.clearChatHistory();
  if (!state.messages.length) refreshComposerHistory(state.messages);
});
ui.els.shareDiagnostics.addEventListener('click', settings.shareDiagnostics);
document.getElementById('exitReduction')?.addEventListener('click', requestFullExit);

/** @type {HTMLElement} */ (document.getElementById('settingsPc')).addEventListener('click', pc.openPc);
ui.els.pcBtn.addEventListener('click', pc.openPc);
ui.els.pcPill.addEventListener('click', pc.openPc);
/** @type {HTMLElement} */ (document.getElementById('settingsUpdate')).addEventListener('click', () => {
  callBridge(callBridge('updateState') === 'ready' ? 'installUpdate' : 'checkUpdate');
});
ui.els.updatePill.addEventListener('click', () => callBridge('installUpdate'));
ui.els.closePc.addEventListener('click', pc.closePc);
ui.els.pcBackdrop.addEventListener('click', pc.closePc);
ui.els.pcTest.addEventListener('click', pc.testPc);
/** @type {HTMLElement} */ (document.getElementById('pcPair')).addEventListener('click', pc.pairHost);
ui.els.pcCopyKey.addEventListener('click', pc.copyPublicKey);
ui.els.tabStream.addEventListener('click', () => {
  ui.showPage('stream');
  ui.scrollToBottom(true, 'smooth');
});
// The two tabs only change which page shows. What is open on each — a card, its folders, what is being typed — stays as it was.
ui.els.tabCards.addEventListener('click', () => ui.showPage('cards'));
ui.els.paneToggle.addEventListener('click', ui.togglePanes);
ui.whenPageShown(cards.onPage);
ui.whenPanesChanged(cards.onPanesChanged);
ui.els.cardNew.addEventListener('click', cards.newCard);
/** @type {HTMLElement} */ (document.getElementById('cardBackToDirectory')).addEventListener('click', cards.back);
ui.els.cardFloat.addEventListener('click', cards.toggleFloat);
ui.els.cardBody.addEventListener('click', (event) => {
  const target = event.target;
  if (!(target instanceof Element)) return;
  if (target.closest('a, button, input, img, video, audio, .pdf-pages, .card-margin-notes') || window.getSelection()?.toString()) return;
  cards.editCard();
});
ui.els.cardEditor.addEventListener('keydown', (event) => {
  if (event.ctrlKey && !event.altKey && !event.shiftKey && !event.isComposing && event.key.toLowerCase() === 'z') {
    event.preventDefault();
    cards.undoEdit();
  }
});
ui.els.cardAttach.addEventListener('click', () => { cards.editCard(); ui.els.cardMediaInput.click(); });
ui.els.cardMediaInput.addEventListener('change', cards.attachMedia);
ui.els.cardCopy.addEventListener('click', cards.copyCard);
ui.els.cardDelete.addEventListener('click', cards.deleteCard);

const connectHint = document.getElementById('connectHint');
let taskConfiguration = null;
let connectSummary = readConnectSummary();
function updateConnectHint() {
  if (!connectHint) return;
  let modelUnavailable = false;
  try {
    const resolution = modelResolution('assistant', state.settings.roleModels.assistant);
    modelUnavailable = resolution.known === true && resolution.route === 'none' &&
      resolution.reason !== 'host_unavailable';
  } catch (_) {}
  if (!modelUnavailable && taskConfiguration?.roles?.assistant?.configured === false) modelUnavailable = true;
  const noneConnected = Boolean(connectSummary && connectSummary.total > 0 && connectSummary.ready === 0);
  const text = modelUnavailable ? '所选模型不可用，点此设置'
    : noneConnected ? '还没有连接账号，点此连接' : '';
  connectHint.textContent = text;
  connectHint.classList.toggle('hidden', !text);
}
if (connectHint) connectHint.addEventListener('click', () => settings.openSettingsAt('connect'));
window.addEventListener('reduction-connect-summary', event => {
  connectSummary = /** @type {CustomEvent} */ (event).detail ?? null;
  updateConnectHint();
});
window.addEventListener('reduction-task-models', event => {
  taskConfiguration = /** @type {CustomEvent} */ (event).detail ?? null;
  updateConnectHint();
});
ui.onHintChanged(updateConnectHint);
if (ui.els.settingsSheet) {
  new MutationObserver(() => {
    if (ui.els.settingsSheet.classList.contains('hidden') &&
        document.documentElement.classList.contains('desktop-client') && !state.busy) {
      void refreshConnectSummary();
    }
  }).observe(ui.els.settingsSheet, {attributes:true, attributeFilter:['class']});
}

function init() {
  state.settings = loadSettings();
  state.messages = loadHistory();
  composerDrafts.setHistory(state.messages);
  textInput.value = composerDrafts.text;
  fitTextInput();
  cards.loadCards();
  if (document.documentElement.classList.contains('desktop-client')) agentActivity.refresh();
  cards.restoreView();
  cards.openReference(location.hash);
  window.addEventListener('hashchange',()=>cards.openReference(location.hash));
  ui.initViewport();
  ui.initPanes();
  ui.setReadHandler((text) => chat.speakText(text));
  ui.renderAll();
  ui.updateHint();
  ui.updateControls();
  ui.setStatus('');
  updateConnectHint();
  if (document.documentElement.classList.contains('desktop-client')) void refreshConnectSummary();

  if (document.documentElement.classList.contains('desktop-client')) {
    callBridge('requestMicPermission');
  } else {
    state.micGranted = callBridge('hasMicPermission') === true;
  }

  try {
    const voiceNow = decodeVoice(JSON.parse(String(callBridge('voiceState'))), 'voiceState');
    if (voiceNow.state) voice.applyVoiceState(voiceNow.state);
  } catch (_) {}

  const pcConnection = callBridge('pcState');
  lastPcWorkspaceConnection = pcConnection;
  pc.refreshAll(pcConnection);
  ui.setUpdateState(callBridge('updateState'), callBridge('updateVersion'), 0);
  reportExitWork();
}

try {
  init();
  window.ReductionChatStream = Object.freeze({
    applyEvent(event) {
      const handler = window.Native[event.fn];
      if (typeof handler !== 'function') throw new TypeError('Unknown native event ' + event.fn);
      const previous = incomingReplyOrigin;
      incomingReplyOrigin = ['onReplyBegin', 'onAgentReplyBegin'].includes(event.fn) ? event.originMessageId ?? '' : '';
      if (Object.hasOwn(event, 'playingId')) state.playingId = event.playingId;
      try { handler(...event.args); } finally { incomingReplyOrigin = previous; }
    },
    applySnapshot(snapshot) {
      chat.restoreSnapshot(snapshot);
      refreshComposerHistory(state.messages);
    },
    disconnected:chat.handleDisconnected,
  });
  // A card deep link is a reader, not a second conversation window: it must not open
  // another chat event stream, which would outlive the page on the host by a heartbeat.
  if (new URLSearchParams(location.search).get('view') !== 'card')
    window.dispatchEvent(new Event('reduction-chat-ready'));
} finally { requestAnimationFrame(playSplash); }

// A named view, for the desktop capture tool: it loads this very page and asks for one part
// of it. An ordinary visit has no view and starts as it always has.
try {
  const asked = new URLSearchParams(location.search);
  // A capture asks for the settled window, not the opening animation.
  if (asked.has('capture')) document.getElementById('splash')?.remove();
  previewSkin(asked.get('skin'));
  const view = asked.get('view');
  if (view === 'cards' || view === 'card') ui.showPage('cards');
  else if (view === 'stream') ui.showPage('stream');
  if (view === 'card') {
    const card = asked.get('card');
    if (card) {
      // The page applies its panes once more when it has loaded; open the card after that,
      // so the list does not replace it again.
      // A link to a card is a request to see it; show the cards page even when the
      // desktop opened on the conversation alone.
      const open = () => cards.openLinkedCard(card, { activatePage: true });
      if (document.readyState === 'complete') setTimeout(open, 0);
      else window.addEventListener('load', () => setTimeout(open, 0), { once: true });
    }
  }
} catch (_) {}
document.addEventListener('DOMContentLoaded', () => ui.applyPanes());
window.addEventListener('load', () => ui.applyPanes());
