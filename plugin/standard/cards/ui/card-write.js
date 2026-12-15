import { callBridge } from '../../core/bridge.js';
import { CardWriteQueue } from './card-write-queue.js';

/** Browser/native transport adapter. Operation identity and retry decisions belong to CardWriteQueue. */
export const cardWriteQueue = new CardWriteQueue({
  storage: () => localStorage,
  scope: () => callBridge('cardWriteScope'),
  submit: raw => callBridge('submitCardWrite',raw),
});
export const currentCardWriteScope = () => cardWriteQueue.currentScope();
export const pendingCardWrite = key => cardWriteQueue.pending(key);
export const pendingLifecycleWrites = () => cardWriteQueue.lifecycle();
export const runCardWrite = (key,input,expectedScope) => cardWriteQueue.run(key,input,expectedScope);
export const forgetCardWrite = (key,request) => cardWriteQueue.forget(key,request);

/** The one browser entry for undo: the open-card button and reply entry both call this. */
export function undoCardChange(cardId, revision, content) {
  const request = {cardId, revision, operationId: crypto.randomUUID()};
  if (content !== undefined) request.content = content;
  try {
    const raw = callBridge('undoCard', JSON.stringify(request));
    return raw ? JSON.parse(raw) : {status:'unavailable'};
  } catch {
    return {status:'unavailable'};
  }
}

export function readEditorSnapshot(cardId) {
  try {
    const value = JSON.parse(callBridge('cardEditorSnapshot', cardId));
    if (value?.cardId === cardId && typeof value.content === 'string' &&
        typeof value.path === 'string' && /^[0-9a-f]{64}$/.test(value.scope) && /^[0-9a-f]{64}$/.test(value.revision)) return value;
  } catch { /* Keep the recorded baseline until the host is available. */ }
  return null;
}
