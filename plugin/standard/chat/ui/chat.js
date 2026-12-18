import { callBridge, callBridgeAsync } from '../../core/bridge.js';
import { loadHistory } from './history-store.js';
import { state, uid } from '../../core/state.js';
import * as ui from '../../ui/ui.js';
import * as pictures from './pictures.js';

// Draws the conversation. The app owns it: it keeps the history, builds the request and
// speaks the reply. This page is told what happens and shows it.

let renderScheduled = false;
let lastRenderAt = 0;

function scheduleAssistantRender() {
  if (renderScheduled) return;
  renderScheduled = true;
  const delay = Math.max(0, 60 - (performance.now() - lastRenderAt));
  setTimeout(() => {
    renderScheduled = false;
    lastRenderAt = performance.now();
    renderAssistantBubble();
  }, delay);
}

function renderAssistantBubble() {
  const message = state.assistantMsg, bubble = state.assistantBubble;
  if (!message || !bubble) return;
  if (message.speech) {
    ui.renderAssistantSummary(bubble, message);
  } else {
    ui.renderAssistantStream(bubble, message.content);
  }
}

function attachPictures(bubble, urls) {
  if (!urls?.length || typeof document === 'undefined' || !bubble?.querySelector) return;
  if (bubble.querySelector('.bubble-pictures')) return;
  const strip = document.createElement('div');
  strip.className = 'bubble-pictures';
  for (const url of urls) {
    const image = document.createElement('img');
    image.src = url;
    strip.appendChild(image);
  }
  bubble.appendChild(strip);
}

const pendingOrigins = [];
function queueOrigin(message) {
  if (!pendingOrigins.includes(message)) pendingOrigins.push(message);
}
function dropOrigin(message) {
  const index = pendingOrigins.indexOf(message);
  if (index >= 0) pendingOrigins.splice(index, 1);
}
function takePendingOrigin() {
  while (pendingOrigins.length) {
    const message = pendingOrigins.shift();
    if (state.messages.includes(message) && message.localPending && !message.localFailed) return message;
  }
  return null;
}

/** Draws the user's message at once. A host acknowledgement later reuses this bubble. */
function showLocalMessage(text, urls, submissionId = '') {
  const said = ui.appendMessage('user', text);
  said.message.id = 'local-' + uid();
  said.message.localPending = true;
  queueOrigin(said.message);
  if (submissionId) said.message.localSubmission = submissionId;
  if (urls.length) said.message.localPictures = urls;
  attachPictures(said.bubble, urls);
  return said;
}

function bubbleOf(message) {
  const index = state.messages.indexOf(message);
  const row = index >= 0 ? ui.els?.messages?.children?.[index] : null;
  return row?.querySelector?.('.bubble') ?? null;
}

function findLocalMessage(key) {
  if (!key) return null;
  return state.messages.find(message => message.role === 'user' &&
    (message.id === key || message.localSubmission === key)) || null;
}

export function handleUserMessageEcho(submissionId, text) {
  const existing = findLocalMessage(submissionId);
  if (existing) return existing;
  return showLocalMessage(String(text || '').trim(), [], submissionId).message;
}

export function handleUserMessageAccepted(submissionId, messageId) {
  const message = findLocalMessage(submissionId) || findLocalMessage(messageId);
  if (!message) return false;
  if (messageId) message.id = messageId;
  delete message.localPending;
  dropOrigin(message);
  const bubble = bubbleOf(message);
  if (bubble) markReceived(bubble);
  return true;
}

export function handleSubmissionError(id) {
  const message = state.messages.find(item => item.role === 'user' &&
    item.localPending && (item.localSubmission === id || item.id === id));
  if (!message) return false;
  discardLocalMessage(message);
  return true;
}

function localFor(text, urls, submissionId = '') {
  const existing = submissionId ? findLocalMessage(submissionId) : null;
  if (existing) return { message: existing, bubble: bubbleOf(existing) };
  return showLocalMessage(text, urls, submissionId);
}

/** Removes a message the host refused, so a failed send leaves no one behind. */
function discardLocalMessage(message) {
  if ((!message.localPending && !message.localFailed) || !state.messages.includes(message)) return;
  delete message.localPending;
  delete message.localFailed;
  delete message.localPictures;
  delete message.localSubmission;
  dropOrigin(message);
  retryableMessages.delete(message);
  ui.removeMessage(message);
}

// An accepted message can wait behind a different reply. Clear only its own receipt.
let activeReceipt;
function markReceived(bubble) {
  const row = bubble?.closest?.('.msg-row.user');
  if (!row) return;
  const receipt = row.querySelector('[data-received]') || document.createElement('small');
  if (!receipt.parentElement) {
    receipt.dataset.received = '';
    receipt.setAttribute('role', 'status');
    receipt.style.color = 'var(--muted)';
    receipt.textContent = '已收到';
    row.append(receipt);
  }
  return receipt;
}

function clearReceipt() {
  activeReceipt?.remove();
  activeReceipt = null;
}

function drawUserMessage(text, originMessageId) {
  const existing = originMessageId ? state.messages.findIndex(message => message.role === 'user' &&
    (message.id === originMessageId || message.localSubmission === originMessageId)) : -1;
  let said;
  if (existing >= 0) {
    const message = state.messages[existing];
    dropOrigin(message);
    said = { message, bubble: ui.els.messages.children[existing].querySelector('.bubble') };
  } else {
    const message = takePendingOrigin();
    if (!message) {
      said = ui.appendMessage('user', text);
    } else {
      const index = state.messages.indexOf(message);
      said = { message, bubble: ui.els.messages.children[index].querySelector('.bubble') };
      delete message.localPending;
      const pictures = message.localPictures || [];
      delete message.localPictures;
      if (message.content !== text) {
        message.content = text;
        ui.renderAll();
        said.bubble = ui.els.messages.children[state.messages.indexOf(message)]?.querySelector('.bubble');
      }
      attachPictures(said.bubble, pictures);
    }
  }
  if (originMessageId) said.message.id = originMessageId;
  return said;
}

/**
 * Hands what the user typed, or said into push-to-talk, to the app. The app answers with onReplyBegin.
 * The bubble is drawn and the composer released before the host call, and the host's acceptance
 * arrives later, so the page never waits on it. Returns false when there is nothing to send,
 * otherwise a Promise of acceptance.
 */
let submissionQueue = Promise.resolve();
const retryableMessages = new WeakMap();
function submitLocal(local, request, onRejected) {
  // One submission at a time keeps two quick sends in the order the user typed them.
  const sending = submissionQueue.then(async () => {
    let accepted;
    try {
      accepted = !request.going.length
        ? await (request.voiceId ? callBridgeAsync('submitVoice', request.voiceId, request.text, '[]') : callBridgeAsync('submitText', request.text))
        : await (request.voiceId ? callBridgeAsync('submitVoice', request.voiceId, request.text, request.payload) : callBridgeAsync('submitPictures', request.text, request.payload));
    } catch (_) {
      accepted = undefined;
    }
    // A rejection from the host already reports the actual route or storage error.
    if (typeof accepted !== 'boolean') ui.toast('消息发送失败');
    if (accepted === true) {
      if (state.messages.includes(local.message)) markReceived(bubbleOf(local.message) || local.bubble);
      return true;
    }
    if (onRejected(request.going) !== true) {
      discardLocalMessage(local.message);
      return false;
    }
    dropOrigin(local.message);
    local.message.localPending = false;
    local.message.localFailed = true;
    retryableMessages.set(local.message, () => {
      if (!state.messages.includes(local.message) || !local.message.localFailed) return Promise.resolve(false);
      retryableMessages.delete(local.message);
      delete local.message.localFailed;
      local.message.localPending = true;
      queueOrigin(local.message);
      ui.renderAll();
      return submitLocal(local, request, onRejected);
    });
    ui.renderAll();
    return false;
  });
  submissionQueue = sending.catch(() => {});
  return sending;
}

export function sendText(raw, voiceId = '', options = {}) {
  const text = String(raw || '').trim();
  if (state.loadingAttachments) return false;
  if (!text && !state.pictures.length) return false;
  const going = pictures.take();
  const picturesToShow = going.filter(attachment => attachment.url).map(attachment => attachment.url);
  // The message shows before the host answers, so a slow or queued reply never looks like a lost send.
  const local = localFor(text, picturesToShow, voiceId || '');
  const payload = going.length ? JSON.stringify(going.map(({ name, mediaType, base64 }) => ({ name, mediaType, base64 }))) : null;
  const onRejected = typeof options.onRejected === 'function'
    ? options.onRejected
    : attachments => { pictures.restore(attachments); return false; };
  return submitLocal(local, {text, voiceId, going, payload}, onRejected);
}

export function retryMessage(message) {
  const retry = retryableMessages.get(message);
  if (retry) return retry();
  // A saved message whose turn failed: the host answers it again through its normal reply path.
  if (!message?.failed || !message.id || !state.messages.includes(message)) return Promise.resolve(false);
  delete message.failed;
  ui.renderAll();
  const restore = () => {
    if (state.messages.includes(message)) { message.failed = true; ui.renderAll(); }
    return false;
  };
  return callBridgeAsync('retryMessage', message.id).then(started => started === true || restore(), restore);
}

/** A new exchange has begun, typed or spoken: draw what was said and a place for the reply. */
export function handleBegin(id, text, originMessageId = '') {
  if (state.busy) closeReply();
  activeReceipt = markReceived(drawUserMessage(text, originMessageId).bubble);
  startAssistantReply(id, originMessageId);
}

// Status notices were already persisted on the assistant side. Only the reply streams here.
export function handleReportBegin(id, originMessageId = '') {
  if (state.busy) closeReply();
  replaceHistory(loadHistory());
  ui.renderAll();
  startAssistantReply(id, originMessageId);
}

function placeAssistantAfterOrigin(assistant, originMessageId) {
  if (!originMessageId) return;
  const origin = state.messages.findIndex(message => message.id === originMessageId && message.role === 'user');
  if (origin < 0 || state.messages.indexOf(assistant.message) === origin + 1) return;
  state.messages.splice(state.messages.indexOf(assistant.message), 1);
  state.messages.splice(origin + 1, 0, assistant.message);
  ui.els.messages.insertBefore(assistant.bubble.parentElement, ui.els.messages.children[origin + 1]);
}

let replyOriginId = '';

function startAssistantReply(id, originMessageId = '') {
  replyOriginId = originMessageId;
  state.busy = true;
  ui.updateControls();

  const assistant = ui.appendMessage('assistant', '');
  assistant.message.id = id;
  placeAssistantAfterOrigin(assistant, originMessageId);
  assistant.bubble.dataset.phase = 'thinking';
  state.assistantMsg = assistant.message;
  state.assistantBubble = assistant.bubble;
  state.assistantTrace = assistant.trace;
  state.chatId = id;
  ui.setStatus('思考中…');
}

function reconcileHistory(history) {
  const previous = state.messages;
  const knownPersisted = new Set(previous.filter(message => message.role === 'user' &&
    !message.localPending && !message.localSubmission && !message.localFailed).map(message => message.id));
  const remaining = previous.filter(message => message.role === 'user' &&
    (message.localPending || message.localSubmission || message.localFailed));
  const rows = history.slice(-100).map(row => {
    if (row.role !== 'user') return row;
    let index = remaining.findIndex(local => local.id === row.id || local.localSubmission === row.id);
    if (index < 0 && !knownPersisted.has(row.id)) {
      const queued = takePendingOrigin();
      if (queued) index = remaining.indexOf(queued);
      if (index < 0) index = remaining.findIndex(local => local.localPending && !local.localFailed);
    }
    if (index < 0) return row;
    const local = remaining.splice(index, 1)[0];
    Object.assign(local, row);
    delete local.localPending;
    delete local.localPictures;
    delete local.localSubmission;
    delete local.localFailed;
    dropOrigin(local);
    return local;
  });
  return rows.concat(remaining);
}

export function replaceHistory(history) {
  state.messages = reconcileHistory(history);
}

/** Replace only the transcript from the host's atomic display snapshot. Drafts and uploads stay local. */
export function restoreSnapshot(snapshot) {
  clearReceipt();
  const box = ui.els.messages;
  const top = box.scrollTop;
  const atBottom = box.scrollHeight - top - box.clientHeight < 120;
  state.assistantBubble?.classList.remove('streaming');
  state.assistantMsg = null;
  state.assistantBubble = null;
  state.assistantTrace = null;
  // Match loadHistory's existing display window; the active reply is added separately.
  state.messages = reconcileHistory(snapshot.history);
  state.chatId = snapshot.active?.id ?? null;
  state.busy = snapshot.active !== null;
  state.playingId = snapshot.playingId;
  ui.renderAll();
  const active = snapshot.active;
  if (active) {
    if (active.phase === 'thinking' && active.originMessageId && !active.tools.length && !active.content) {
      const origin = state.messages.findIndex(message => message.id === active.originMessageId && message.role === 'user');
      if (origin >= 0) activeReceipt = markReceived(box.children[origin]?.querySelector('.bubble'));
    }
    const assistant = ui.appendMessage('assistant', active.content);
    placeAssistantAfterOrigin(assistant, active.originMessageId);
    state.assistantMsg = assistant.message;
    state.assistantBubble = assistant.bubble;
    state.assistantTrace = assistant.trace;
    assistant.bubble.dataset.phase = active.phase;
    assistant.bubble.classList.toggle('streaming', active.phase === 'text');
    for (const tool of active.tools) {
      ui.addToolTrace(assistant.trace, tool.name, tool.summary, tool.argumentsJson);
      if (tool.state !== 'running') ui.finishToolTrace(assistant.trace, tool.name, tool.durationMs, tool.state === 'done', tool.result, {restored:true});
    }
  }
  ui.updateControls();
  ui.setStatus(active ? active.status : state.speaking ? '播放中…' : '');
  requestAnimationFrame(() => {
    box.scrollTop = atBottom ? box.scrollHeight : Math.min(top, Math.max(0, box.scrollHeight - box.clientHeight));
  });
}

export function handleDisconnected() {
  state.assistantBubble?.classList.remove('streaming');
  ui.setStatus('连接已断开，正在恢复…');
}

export function handleStatus(id, status) {
  if (state.busy && id !== state.chatId) return;
  ui.setStatus(status === '识别中' || status === '思考中' ? status + '…' : status);
}

/** Ends the reply being drawn. An empty assistant bubble is removed. */
function closeReply() {
  clearReceipt();
  if (state.assistantBubble) state.assistantBubble.classList.remove('streaming');
  ui.settleToolTrace(state.assistantTrace);
  if (state.assistantMsg && !state.assistantMsg.content.trim()) {
    ui.removeMessage(state.assistantMsg);
  }
  state.assistantMsg = null;
  state.assistantBubble = null;
  state.assistantTrace = null;
  state.busy = false;
  ui.updateControls();
}

function cleanLeadingNullToken(text, hasContent) {
  if (hasContent) return text;
  if (/^(?:null)+$/i.test(text)) return '';
  const match = text.match(/^(?:null)+(?=\S)/i);
  return match ? text.slice(match[0].length) : text;
}

export function handleToken(id, token) {
  if (id !== state.chatId || !state.assistantMsg) return;
  const text = cleanLeadingNullToken(token, state.assistantMsg.content.length > 0);
  if (!text) return;
  clearReceipt();
  state.assistantMsg.content += text;
  if (state.assistantBubble) {
    state.assistantBubble.classList.add('streaming');
    state.assistantBubble.dataset.phase = 'text';
  }
  scheduleAssistantRender();
  ui.setStatus(state.speaking ? '播放中…' : '回复中…');
  ui.scrollToBottom();
}

export function handleToolStarted(id, name, summary, argumentsJson) {
  if (id !== state.chatId) return;
  clearReceipt();
  // What came before a tool call is a preamble; the answer starts over after the tool.
  if (state.assistantMsg) {
    state.assistantMsg.content = '';
    if (state.assistantBubble) {
      state.assistantBubble.innerHTML = '';
      state.assistantBubble.classList.remove('streaming');
      state.assistantBubble.dataset.phase = 'tools';
    }
  }
  ui.addToolTrace(state.assistantTrace, name, summary, argumentsJson);
  const label = name === 'web_search' ? '联网搜索中…' : '使用工具…';
  ui.setStatus(label);
}

export function handleToolFinished(id, name, durationMs, success, result) {
  if (id !== state.chatId) return;
  ui.finishToolTrace(state.assistantTrace, name, durationMs, success, result);
  ui.setStatus(success ? '工具完成，继续回答…' : '工具失败，继续回答…');
}

export function handleSpeech(id, summary, spoken) {
  if (id !== state.chatId || !state.assistantMsg) return;
  clearReceipt();
  state.assistantMsg.speech = String(summary || '');
  state.assistantMsg.spoken = String(spoken || '');
  if (state.assistantBubble) ui.renderAssistantSummary(state.assistantBubble, state.assistantMsg);
  ui.scrollToBottom();
}

export function handleDone(id, full) {
  if (id !== state.chatId) {
    // A reply that began before this page was showing: take it from the app's history.
    if (!state.busy) {
      replaceHistory(loadHistory());
      ui.renderAll();
    }
    return;
  }
  const text = cleanLeadingNullToken(String(full || ''), false);
  if (state.assistantMsg) {
    state.assistantMsg.content = text;
    // The settled reply is drawn once, exactly as a one-shot render would draw it.
    if (state.assistantBubble && text) {
      if (state.assistantMsg.speech) ui.renderAssistantSummary(state.assistantBubble, state.assistantMsg);
      else ui.renderAssistantContent(state.assistantBubble, text);
    }
  }
  closeReply();
  // Only host-persisted messages carry identities eligible for a render acknowledgement.
  // The history owner already took the app's copy in onHistoryChanged; the page keeps it here.
  const persisted = state.messages;
  if (persisted.some(message => message.role === 'assistant' && message.content === text && message.diagnostic)) {
    ui.renderAll();
  }
  if (!state.speaking) ui.setStatus('');
}

export function handleError(id, message) {
  if (id !== state.chatId) return;
  closeReply();
  // The host saved this message as failed; offer the same 「重试」 as after a reload.
  const origin = state.messages.find(line => line.role === 'user' && replyOriginId && line.id === replyOriginId &&
    !line.localPending && !line.localSubmission && !line.localFailed && !line.merged);
  if (origin) { origin.failed = true; ui.renderAll(); }
  ui.setStatus('');
  ui.toast(message || '请求失败');
}

/** The app abandoned this reply (the user interrupted it). What was drawn so far stays. */
export function handleAborted(id) {
  if (id !== state.chatId) return;
  state.chatId = null;
  closeReply();
}

export function handleTtsStart(id) {
  if (typeof id === 'string' && id) state.playingId = id;
  ui.setStatus('播放中…');
}

export function handleTtsDone(id) {
  if (!id || state.playingId === id) state.playingId = null;
  if (!state.busy) ui.setStatus('');
}

export function handleTtsError(id, message) {
  if (!id || state.playingId === id) state.playingId = null;
  if (!state.busy) ui.setStatus('');
  ui.toast(message || '朗读失败');
}

export function handleTtsStopped(id) {
  if (!id || state.playingId === id) state.playingId = null;
  ui.setStatus('已停止朗读');
}

/** Reads a message aloud on request. */
export function speakText(text) {
  if (!String(text || '').trim()) return;
  callBridge('speak', uid(), text);
}

export function stopSpeaking() {
  callBridge('stopSpeaking');
}


/** The host persisted that this user message joined the turn already in progress. */
export function handleMerged(messageId, text) {
  let message = state.messages.find(item => item.role === 'user' &&
    (item.id === messageId || item.localSubmission === messageId));
  if (!message) {
    message = takePendingOrigin();
    if (!message) return;
    message.id = messageId;
    delete message.localPending;
  }
  message.merged = true;
  ui.setUserMerged(messageId, true);
}
