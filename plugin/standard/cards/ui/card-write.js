import { callBridge } from '../../core/bridge.js';

const PREFIX = 'reduction.card.write:';
const scopePattern = /^[0-9a-f]{64}$/;
const successful = new Set(['created', 'saved', 'saved-move-rejected', 'moved', 'deleted', 'restored']);
const known = new Set([
  ...successful, 'version_conflict', 'path_conflict', 'scope_changed', 'operation_conflict', 'not_found', 'invalid', 'limit',
]);

export function currentCardWriteScope() {
  try {
    const scope = callBridge('cardWriteScope');
    if (typeof scope === 'string' && scopePattern.test(scope)) return scope;
  } catch { /* The desktop bridge can disconnect while the user is editing locally. */ }
  return undefined;
}

export function pendingCardWrite(key) {
  try {
    const stored = localStorage.getItem(PREFIX + key);
    return stored ? JSON.parse(stored) : null;
  } catch {
    return null;
  }
}

export function pendingLifecycleWrites() {
  const pending = [];
  for (let index = 0; index < localStorage.length; index++) {
    const storedKey = localStorage.key(index);
    if (!storedKey?.startsWith(PREFIX + 'lifecycle:')) continue;
    const key = storedKey.slice(PREFIX.length);
    const request = pendingCardWrite(key);
    if (request) pending.push({key, request});
  }
  return pending;
}

/** Keep the exact request until the caller has applied its receipt to the local draft. */
export function runCardWrite(key, input, expectedScope) {
  const storageKey = PREFIX + key;
  let request, serialized;
  try {
    serialized = localStorage.getItem(storageKey);
    request = serialized ? JSON.parse(serialized) : null;
    if (serialized && (!request?.operationId || !request.scope)) return {status: 'storage_error'};
  } catch {
    return {status: 'storage_error'};
  }

  try {
    const scope = currentCardWriteScope();
    if (!scope) return {status: request ? 'pending' : 'unavailable', request};
    if ((request?.scope || expectedScope) && (request?.scope || expectedScope) !== scope)
      return {status: 'scope_changed', request};
    if (!request) {
      if (!input) return {status: 'not_found'};
      request = {...input, scope, operationId: crypto.randomUUID()};
      serialized = JSON.stringify(request);
      try {
        localStorage.setItem(storageKey, serialized);
      } catch {
        return {status: 'storage_error'};
      }
    }
    const result = JSON.parse(callBridge('submitCardWrite', serialized));
    if (!known.has(result?.status) || successful.has(result.status) && typeof result.cardId !== 'string')
      return {status: 'pending', request};
    return {...result, request};
  } catch {
    return {status: request ? 'pending' : 'unavailable', request};
  }
}

export function readEditorSnapshot(cardId) {
  try {
    const value = JSON.parse(callBridge('cardEditorSnapshot', cardId));
    if (value?.cardId === cardId && typeof value.content === 'string' &&
        typeof value.path === 'string' && scopePattern.test(value.scope) && /^[0-9a-f]{64}$/.test(value.revision)) return value;
  } catch { /* The editor must keep its recorded baseline until the host is available. */ }
  return null;
}

export function forgetCardWrite(key, request) {
  if (request && pendingCardWrite(key)?.operationId === request.operationId)
    localStorage.removeItem(PREFIX + key);
}
