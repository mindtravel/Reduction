import { callBridge, callBridgeAsync } from '../../core/bridge.js';

const instance = globalThis.crypto?.randomUUID?.() || 'page-' + Date.now() + '-' + Math.random().toString(16).slice(2);
export const chatPageInstanceId = instance;
const pending = new Map();
const acknowledged = new Set();
const queue = [];
let active = null;
let pageVisible = false;
let pageGeneration = 0;
let started = false;
let draftQueue = Promise.resolve();

async function sha256(value) {
  const hash = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(value));
  return [...new Uint8Array(hash)].map(byte=>byte.toString(16).padStart(2,'0')).join('');
}

function reportPage(subscribed = true) {
  const visible = subscribed && document.visibilityState === 'visible';
  try {
    callBridge('chatPageState', JSON.stringify({pageInstanceId:instance, subscribed, visible}));
  } catch { /* Diagnostics cannot prevent rendering or close a page. */ }
  if (pageVisible !== visible) {
    pageVisible = visible;
    pageGeneration++;
    if (!visible) {
      for (const entry of queue) entry.queued = false;
      queue.length = 0;
    }
  }
}

export function initializeChatDiagnostics() {
  if (started) return;
  started = true;
  reportPage();
  document.addEventListener('visibilitychange', () => {
    reportPage();
    if (document.visibilityState === 'visible') for (const entry of pending.values()) schedule(entry);
  });
  window.addEventListener('pageshow', () => { reportPage(); for (const entry of pending.values()) schedule(entry); });
  window.addEventListener('pagehide', () => reportPage(false));
}

function visible(entry) {
  return pageVisible && document.visibilityState === 'visible' && entry.row.isConnected &&
    entry.row.getClientRects().length > 0 && entry.message.content === entry.content && entry.row.innerHTML === entry.html;
}

function schedule(entry) {
  if (entry.scheduled || entry.queued || entry.sending || acknowledged.has(entry.key)) return;
  entry.scheduled = true;
  requestAnimationFrame(async () => {
    try {
      if (!visible(entry) || pending.get(entry.key) !== entry || !globalThis.crypto?.subtle) return;
      const digest = await sha256(entry.content);
      if (!visible(entry) || pending.get(entry.key) !== entry || digest !== entry.diagnostic.contentDigest) return;
      if (acknowledged.has(entry.key)) return;
      entry.digest = digest;
      entry.queued = true;
      queue.push(entry);
      pump();
    } catch { /* A failed receipt remains unacknowledged and can be retried on a later render. */ }
    finally { entry.scheduled = false; }
  });
}

function pump() {
  if (active || !pageVisible) return;
  while (queue.length) {
    const entry = queue.shift();
    entry.queued = false;
    if (acknowledged.has(entry.key) || pending.get(entry.key) !== entry || !visible(entry) ||
        entry.digest !== entry.diagnostic.contentDigest) continue;
    const generation = pageGeneration;
    entry.sending = true;
    active = entry;
    callBridgeAsync('acknowledgeChatRender', JSON.stringify({
      messageId:entry.message.id, contentDigest:entry.digest, pageInstanceId:instance,
      conversationId:entry.diagnostic.conversationId, originMessageId:entry.diagnostic.originMessageId,
    })).then(accepted => {
      if (accepted === true && generation === pageGeneration && pageVisible &&
          pending.get(entry.key) === entry && visible(entry)) {
        acknowledged.add(entry.key);
        pending.delete(entry.key);
      }
    }).catch(() => { /* A failed receipt remains unacknowledged and can be retried on a later render. */ })
      .finally(() => {
        entry.sending = false;
        if (active === entry) active = null;
        if (generation !== pageGeneration && pageVisible && pending.get(entry.key) === entry &&
            !acknowledged.has(entry.key)) schedule(entry);
        pump();
      });
    return;
  }
}

/** Called only after the real message node is inserted. Optimistic messages have no host diagnostic identity. */
export function observeRenderedMessage(message, row) {
  const diagnostic = message.diagnostic;
  if (!diagnostic || !message.id || typeof message.content !== 'string') return;
  initializeChatDiagnostics();
  const key = JSON.stringify([instance, diagnostic.conversationId, diagnostic.originMessageId, message.id, diagnostic.contentDigest]);
  if (acknowledged.has(key)) return;
  const entry = {key, message, row, diagnostic, content:message.content, html:row.innerHTML,
    scheduled:false, queued:false, sending:false, digest:null};
  pending.set(key, entry);
  for (const [oldKey, old] of pending) if (!old.row.isConnected) pending.delete(oldKey);
  schedule(entry);
}

export function refreshRenderedDiagnostics() {
  for (const entry of pending.values()) schedule(entry);
}

/** The persisted outbox contains only a digest of business payload and stable metadata, never historical text. */
export function recordDraftObservation(observation) {
  initializeChatDiagnostics();
  draftQueue = draftQueue.catch(()=>false).then(() =>
    callBridge('recordChatDraft', JSON.stringify({...observation,observerPageInstanceId:instance})) === true
  ).catch(()=>false);
  return draftQueue;
}
