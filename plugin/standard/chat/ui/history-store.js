import { callBridge } from '../../core/bridge.js';
import { decodeHistory } from '../../core/host-payload.js';

export function loadHistory() {
  const raw = callBridge('loadHistory');
  if (raw === undefined) return [];
  return decodeHistory(JSON.parse(raw)).slice(-100);
}
export function clearHistory() { return callBridge('clearHistory') === true; }
