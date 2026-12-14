import { callBridge } from '../../core/bridge.js';

export const CARD_JOB_TIMEOUT_MS = 90000;
const pending = new Map();

window.addEventListener('reduction-card-job', event => {
  const job = pending.get(event.detail?.id);
  if (!job) return;
  pending.delete(event.detail.id);
  clearTimeout(job.timer);
  job.signal?.removeEventListener('abort', job.abort);
  job.resolve(event.detail.result);
});

export async function waitForCardJob({ start, cancel, input, signal, timeoutMs = CARD_JOB_TIMEOUT_MS,
  timeoutMessage, unavailable, invalid }) {
  signal?.throwIfAborted();
  const id = callBridge(start, JSON.stringify(input));
  if (!id) throw Error(unavailable);
  let result;
  try {
    const raw = await new Promise((resolve, reject) => {
      const job = { resolve, signal };
      const abort = () => {
        if (pending.get(id) !== job) return;
        pending.delete(id);
        clearTimeout(job.timer);
        reject(signal?.reason ?? Error('Aborted'));
      };
      job.abort = abort;
      job.timer = setTimeout(() => {
        if (pending.get(id) !== job) return;
        pending.delete(id);
        signal?.removeEventListener('abort', abort);
        reject(Error(timeoutMessage));
      }, timeoutMs);
      pending.set(id, job);
      signal?.addEventListener('abort', abort, {once: true});
    });
    try { result = JSON.parse(raw); } catch { throw Error(invalid); }
  } finally {
    try { callBridge(cancel, id); } catch { /* The host expires jobs whose connection was lost. */ }
  }
  return result;
}
