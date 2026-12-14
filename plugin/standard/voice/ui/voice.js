import { callBridge } from '../../core/bridge.js';
import * as chat from '../chat/chat.js';
import { LONG_PRESS_MS, state, uid } from '../../core/state.js';
import * as ui from '../../ui/ui.js';

// ── Hands-free: the app owns the state machine; this only draws it. ─────────

const LISTENING_HINT = '说完请说：完毕';

export function isHandsFree() {
  return state.voice !== 'IDLE';
}

export function applyVoiceState(name) {
  const previous = state.voice;
  state.voice = name;

  if (name === 'PREPARING' || name === 'LISTENING') {
    ui.showVoiceMode();
    ui.showRecordingBar(LISTENING_HINT);
    ui.setRecordingTime('听');
    if (name === 'LISTENING' && previous !== 'LISTENING' && showsPartialInComposer()) ui.showVoicePartial('', '');
  } else if (previous === 'PREPARING' || previous === 'LISTENING') {
    ui.hideRecordingBar();
    ui.clearVoicePartial();
  }

  if (name === 'PREPARING') {
    callBridge('vibrate', 30);
    ui.setStatus('准备中…');
  } else if (name === 'LISTENING') {
    ui.setStatus('正在听…');
  } else if (name === 'TURN_ACK') {
    ui.setStatus('好的');
  } else if (name === 'IDLE' && previous !== 'IDLE' && !state.busy && !state.speaking) {
    ui.setStatus('');
  }
}

/** True for the Doubao realtime chain, whose tentative words belong in the composer, not the status line. */
function showsPartialInComposer() {
  return document.documentElement.dataset.voiceService === 'doubao';
}

export function showPartial(finalized, tentative) {
  // Realtime dictation shows the current sentence's whole tentative text; a later partial
  // replaces it rather than being appended. Finalized sentences stay still above it.
  const settled = String(finalized || '');
  const current = String(tentative || '');
  if (showsPartialInComposer()) {
    // Only while the microphone is open: a late partial after release must not paint over the sent message.
    if (state.recording || state.voice === 'LISTENING') ui.showVoicePartial(settled, current);
    return;
  }
  if (state.voice === 'LISTENING' || state.recording) ui.setStatus(settled + current || '正在听…');
}

function pointerHold(held) {
  window.dispatchEvent(new CustomEvent('reduction-pointer-hold', {detail: held}));
}

export function showVoiceError(message) {
  ui.clearVoicePartial();
  pointerHold(false);
  ui.toast(message || '免按住录音失败');
}

export function finishTurn() {
  callBridge('voiceFinish');
}

export function leaveHandsFree() {
  callBridge('voiceCancel');
}

// ── Push-to-talk ────────────────────────────────────────────────────────────

function formatElapsed() {
  const seconds = Math.max(0, Math.floor((Date.now() - state.recStartedAt) / 1000));
  const mm = String(Math.floor(seconds / 60)).padStart(2, '0');
  const ss = String(seconds % 60).padStart(2, '0');
  const elapsed = `${mm}:${ss}`;
  if (ui.els.recordingTime.textContent !== elapsed) ui.setRecordingTime(elapsed);
}

export function handleMicPermission(granted) {
  state.micGranted = !!granted;
  ui.updateHint();
  if (granted) ui.toast('麦克风已就绪');
}

export function onMicDown(event) {
  if (event) event.preventDefault();
  if (state.recording) {
    if (isHandsFree()) finishTurn();
    else endRecording(event);
    return;
  }
  if (isHandsFree()) leaveHandsFree();
  if (state.speaking) chat.stopSpeaking();

  state.micPressed = true;
  state.longPressTriggered = false;
  clearTimeout(state.longPressTimer);
  state.longPressTimer = setTimeout(() => {
    state.longPressTriggered = true;
    startRecording();
  }, LONG_PRESS_MS);
}

export function onMicUp(event) {
  if (!state.micPressed) return;
  state.micPressed = false;
  if (event) event.preventDefault();
  clearTimeout(state.longPressTimer);
  state.longPressTimer = null;

  if (state.longPressTriggered) {
    state.longPressTriggered = false;
    if (state.recording) endRecording(event);
  } else {
    ui.showTextMode();
  }
}

export function onMicCancel() {
  if (!state.micPressed && !state.recording) return;
  if (isHandsFree()) return;
  state.micPressed = false;
  clearTimeout(state.longPressTimer);
  state.longPressTimer = null;
  state.longPressTriggered = false;
  if (state.recording) cancelRecording();
}

export function startRecording() {
  if (state.busy) {
    ui.toast('请等待当前回复完成');
    return;
  }
  const realtime = document.documentElement.dataset.realtimeVoice === 'true';
  const streaming = !realtime && document.documentElement.dataset.voiceService === 'doubao';
  if ((realtime || streaming) && state.pictures?.length) {
    ui.toast('请切换到普通语音发送所选附件');
    return;
  }
  if (!realtime && !streaming && !state.settings.apiKey.trim()) {
    ui.toast('语音录入需要配置语音 API Key');
    return;
  }
  if (!state.micGranted) {
    callBridge('requestMicPermission');
    ui.toast('请允许麦克风权限');
    return;
  }

  state.recId = crypto.randomUUID();
  state.recStartedAt = Date.now();
  ui.clearVoicePartial();
  ui.showRecordingBar('松开发送');
  ui.setRecordingTime('00:00');
  if (showsPartialInComposer()) ui.showVoicePartial('', '');
  clearInterval(state.recTimer);
  state.recTimer = setInterval(formatElapsed, 200);
  ui.setStatus('正在录音…');
  callBridge('vibrate', 18);
  pointerHold(true);
  callBridge('beginCapture', state.recId);
}

export function endRecording(event) {
  if (event) event.preventDefault();
  if (!state.recording) return;
  pointerHold(false);
  const realtime = document.documentElement.dataset.realtimeVoice === 'true';
  const streaming = !realtime && document.documentElement.dataset.voiceService === 'doubao';
  ui.hideRecordingBar();
  ui.clearVoicePartial();
  // Realtime speech has no "识别中" step: the final text goes straight out.
  if (!streaming) ui.setStatus(realtime ? '等待语音回答' : '识别中…');
  callBridge('submitCapture', state.recId);
}

export function cancelRecording() {
  if (isHandsFree()) {
    leaveHandsFree();
    return;
  }
  state.micPressed = false;
  clearTimeout(state.longPressTimer);
  state.longPressTimer = null;
  state.longPressTriggered = false;
  pointerHold(false);
  ui.hideRecordingBar();
  ui.clearVoicePartial();
  const id = state.recId;
  ui.setStatus('正在取消…');
  if (id) callBridge('discardCapture', id);
  if (!document.documentElement.classList.contains('desktop-client')) handleDiscarded(id, 'Cancelled');
}

export function handleDiscarded(id, outcome) {
  if (id !== state.recId) return;
  pointerHold(false);
  state.recId = '';
  ui.hideRecordingBar();
  ui.clearVoicePartial();
  const streaming = document.documentElement.dataset.voiceService === 'doubao';
  if (outcome === 'Cancelled') ui.setStatus('已取消');
  else if (outcome === 'AlreadySubmitted') ui.setStatus(streaming ? '' : '识别中…');
  else ui.setStatus('取消未确认，录音连接将自动回收');
}

let pendingSubmission = '';
export function handleCaptureText(id, submission, text) {
  if (id !== state.recId || pendingSubmission === id) return;
  ui.hideRecordingBar();
  ui.clearVoicePartial();
  const sending = chat.sendText(text, submission);
  if (!sending) return;
  pendingSubmission = id;
  sending.then(accepted => {
    if (pendingSubmission === id) pendingSubmission = '';
    if (accepted) state.recId = '';
  });
}

export function handleRecordingStart(id) {
  if (id !== state.recId || !state.recording) return;
  ui.showRecordingBar('松开发送');
  ui.setStatus('正在录音…');
}

export function handleRecordingLimit(id) {
  if (id !== state.recId) return;
  ui.hideRecordingBar();
  if (showsPartialInComposer()) ui.clearVoicePartial();
  else ui.setStatus('识别中…');
}

export function handleAsrResult(id, ok, text) {
  if (id !== state.recId) return;
  pointerHold(false);
  ui.hideRecordingBar();
  ui.clearVoicePartial();
  if (ok && text) {
    chat.sendText(text, id);
    return;
  }
  ui.toast(text || '没有识别到文字');
  ui.setStatus('');
}
