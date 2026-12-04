const preferenceKey = 'reduction.gaze.resultOverlay.v1';
const staleAfter = 800;

// Only the display preference persists. A fresh session always starts without gaze data.
export function bindGazeResults(host) {
  let visible = false;
  try { visible = localStorage.getItem(preferenceKey) === '1'; } catch { /* Keep this session's preference. */ }
  let provider = '';
  let state = 'idle';
  let point = '|';
  let lastMessage;
  let lastSentAt = -Infinity;
  let suspended = false;
  let dismissedOnPause = false;
  let expiry;

  function publish() {
    const show = visible && !suspended && !dismissedOnPause;
    const message = show ? 'gaze:results:show:' + provider + '|' + state + '|' + point : 'gaze:results:hide';
    const now = performance.now();
    if (message === lastMessage && !(show && state === 'tracking' && now - lastSentAt >= 350)) return;
    host.postMessage(message);
    lastMessage = message;
    lastSentAt = now;
  }

  function setState(id, next) {
    clearTimeout(expiry);
    provider = id === 'preview' ? '' : (id || '');
    if (state !== next) dismissedOnPause = next === 'paused';
    state = next;
    point = '|';
    if (visible) publish();
  }

  function showPoint(id, x, y) {
    const valid = n => Number.isFinite(n) && n >= 0 && n <= 1;
    if (!valid(x) || !valid(y)) { setState(id, 'lost'); return; }
    clearTimeout(expiry);
    provider = id;
    state = 'tracking';
    dismissedOnPause = false;
    point = x.toFixed(4) + '|' + y.toFixed(4);
    if (visible) publish();
    expiry = setTimeout(() => setState(id, 'lost'), staleAfter);
  }

  if (visible) setState('', 'idle');
  return {
    get visible() { return visible; },
    setVisible(value) {
      visible = Boolean(value);
      dismissedOnPause = false;
      try { localStorage.setItem(preferenceKey, visible ? '1' : '0'); } catch { /* The overlay still works. */ }
      publish();
    },
    setState,
    showPoint,
    suspend(value) {
      suspended = value;
      if (visible) publish();
    },
    dispose() {
      clearTimeout(expiry);
      if (visible) {
        visible = false;
        publish();
      }
    }
  };
}
