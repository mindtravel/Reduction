import { callBridge } from '../../core/bridge.js';
import { CardWriteQueue } from './card-write-queue.js';

/** Browser/native transport adapter. Operation identity and retry decisions belong to CardWriteQueue. */
export const cardWriteQueue = new CardWriteQueue({
  storage: () => localStorage,
  scope: () => callBridge('cardWriteScope'),
  submit: raw => {
    const request = JSON.parse(raw);
    return callBridge(request.action === 'rename' ? 'renameCard' : 'submitCardWrite', raw);
  },
});
export const currentCardWriteScope = () => cardWriteQueue.currentScope();
export const pendingCardWrite = key => cardWriteQueue.pending(key);
export const pendingLifecycleWrites = () => cardWriteQueue.lifecycle();
export const runCardWrite = (key,input,expectedScope) => {
  const result = cardWriteQueue.run(key,input,expectedScope);
  if (typeof window !== 'undefined' && typeof window.dispatchEvent === 'function') window.dispatchEvent(new Event('reduction-exit-work-changed'));
  return result;
};
export const forgetCardWrite = (key,request) => {
  cardWriteQueue.forget(key,request);
  if (typeof window !== 'undefined' && typeof window.dispatchEvent === 'function') window.dispatchEvent(new Event('reduction-exit-work-changed'));
};

/** The one browser entry for undo: the open-card button and reply entry both call this. */
export function undoCardChange(cardId, revision, content) {
  const request = content === undefined
    ? {cardId, beforeRevision: revision, operationId: crypto.randomUUID()}
    : {cardId, revision, content, operationId: crypto.randomUUID()};
  try {
    const raw = callBridge('undoCard', JSON.stringify(request));
    return raw ? JSON.parse(raw) : {status:'unavailable'};
  } catch {
    return {status:'unavailable'};
  }
}

const revisionPattern = /^[0-9a-f]{64}$/;
const snapshots = new Map();

function parseSnapshot(cardId, raw) {
  try {
    const value = JSON.parse(raw);
    if (value?.cardId === cardId && typeof value.content === 'string' &&
        (value.display === undefined || typeof value.display === 'string') &&
        typeof value.path === 'string' && revisionPattern.test(value.scope) &&
        revisionPattern.test(value.revision)) return value;
  } catch { /* An unavailable or damaged answer is not a card version. */ }
  return null;
}

/** One stored version with its raw body and optional phone display body. */
export function cardSnapshot(cardId) {
  return snapshots.get(cardId) ?? null;
}

export function rememberCardSnapshot(snapshot) {
  const entry = {...snapshot, display: typeof snapshot.display === 'string' ? snapshot.display : null, stale: false};
  snapshots.set(snapshot.cardId, entry);
  return entry;
}

function phoneDisplay() {
  return typeof document !== 'undefined' && !document.documentElement.classList.contains('desktop-client') &&
    typeof window?.Android?.readCardForPhone === 'function';
}

export function needsCardDisplay(cardId) {
  return phoneDisplay() && snapshots.get(cardId)?.display == null;
}

export function markAllCardsStale() {
  for (const entry of snapshots.values()) entry.stale = true;
}

export function forgetCardSnapshot(cardId) {
  snapshots.delete(cardId);
}

/** Reads one versioned snapshot from the host, with the phone display body when asked. */
export function fetchCardSnapshot(cardId, {display = false} = {}) {
  let value = null;
  if (display && phoneDisplay()) {
    try { value = parseSnapshot(cardId, callBridge('readCardForPhone', cardId)); }
    catch { /* Fall through to the raw snapshot below. */ }
  }
  if (!value) {
    try { value = parseSnapshot(cardId, callBridge('cardEditorSnapshot', cardId)); }
    catch { value = null; }
  }
  if (!value) { const current = snapshots.get(cardId); if (current) current.stale = true; return null; }
  return rememberCardSnapshot(value);
}

/** Host notifications: empty string invalidates all cards; otherwise an object of ID to version. */
export function decodeCardChanges(payload) {
  if (payload === '') return {all: true, revisions: new Map()};
  const value = JSON.parse(payload);
  if (!value || typeof value !== 'object' || Array.isArray(value)) throw new TypeError('Invalid card changes');
  const revisions = new Map();
  for (const [id, revision] of Object.entries(value)) {
    if (typeof revision !== 'string') throw new TypeError('Invalid card revision');
    revisions.set(id, revision);
  }
  return {all: false, revisions};
}
