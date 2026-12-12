import {bindCameraDebug, openGazeCamera} from './camera-debug.js';
import {bindGazeResults} from './results.js';

// The desktop host owns the camera selection. Only its trusted WebView runs a provider.
const cardSelector = '#cardList button.directory-row[data-key^="card:"]';

function status(id, message, state = 'unverified') {
  window.dispatchEvent(new CustomEvent('reduction-gaze-status', {detail: {id, message, state}}));
}

export function bindGazeTarget(doc) {
  let candidate, selected, lastPoint, since, expires;
  function clear() {
    clearTimeout(expires);
    selected?.removeAttribute('data-gaze-selected');
    candidate = selected = lastPoint = null;
  }
  function point(x, y) {
    const row = Number.isFinite(x) && Number.isFinite(y) && doc.elementFromPoint(x, y)?.closest(cardSelector);
    if (!row) return clear();
    const now = performance.now();
    if (row !== candidate) {
      clear();
      candidate = row;
      since = now;
    }
    lastPoint = {x, y};
    if (!selected && now - since >= 180) {
      selected = row;
      row.setAttribute('data-gaze-selected', '');
    }
    clearTimeout(expires);
    expires = setTimeout(clear, 400);
  }
  function confirm(event) {
    if (event.key !== 'Enter' || event.repeat || event.isComposing || event.ctrlKey || event.altKey ||
        event.metaKey || event.shiftKey || !selected?.isConnected || !lastPoint) return;
    const focus = doc.activeElement;
    if (focus && focus !== doc.body && !focus.closest(cardSelector)) return;
    if (doc.elementFromPoint(lastPoint.x, lastPoint.y)?.closest(cardSelector) !== selected) return clear();
    event.preventDefault();
    event.stopImmediatePropagation();
    const row = selected;
    clear();
    row.click();
  }
  doc.addEventListener('keydown', confirm, true);
  doc.addEventListener('scroll', clear, true);
  return {point, clear, dispose() {
    clear();
    doc.removeEventListener('keydown', confirm, true);
    doc.removeEventListener('scroll', clear, true);
  }};
}

// A switch waits for the old provider's complete teardown, including pending startup.
export function gazeSelection(run, report) {
  let active;
  let queue = Promise.resolve();
  return function select(id, retry = false) {
    if (!retry && (active?.id ?? null) === id) return queue;
    active?.controller.abort();
    active = id ? {id, controller: new AbortController()} : null;
    const next = active;
    queue = queue.then(async () => {
      if (!next || next.controller.signal.aborted) return;
      try { await run(id, next.controller.signal); }
      catch (error) {
        if (!next.controller.signal.aborted) report(id, error?.message || '眼动插件启动失败');
      }
    });
    return queue;
  };
}

// A reloaded WebView can still receive the previous document's final native reply.
let nativeToken = Date.now() * 1024 + (crypto.getRandomValues(new Uint32Array(1))[0] % 1024);

function startNative(host, id, stream, callbacks) {
  const token = String(++nativeToken);
  let stopped = false;
  let stopping = false;
  let ready = false;
  let pending = false;
  let watchdog;
  let finish;
  const finished = new Promise(resolve => { finish = resolve; });
  const video = document.createElement('video');
  video.muted = video.playsInline = true;
  video.srcObject = stream;
  const canvas = document.createElement('canvas');
  const context = /** @type {CanvasRenderingContext2D} */ (canvas.getContext('2d', {alpha:false}));
  if (!context) throw Error('无法读取摄像头画面用于校准。');

  function timeout(message, ms) {
    clearTimeout(watchdog);
    watchdog = setTimeout(() => callbacks.onError(new Error(message)), ms);
  }

  async function frame() {
    if (stopping || callbacks.signal.aborted || !ready || pending || video.readyState < 2) return;
    const width = video.videoWidth;
    const height = video.videoHeight;
    if (!width || !height) return;
    pending = true;
    try {
      if (canvas.width !== width) canvas.width = width;
      if (canvas.height !== height) canvas.height = height;
      context.drawImage(video, 0, 0, width, height);
      const png = await new Promise(resolve => canvas.toBlob(resolve, 'image/png'));
      if (stopping || callbacks.signal.aborted) return;
      if (!png || png.size > 12 * 1024 * 1024) throw Error('摄像头无损画面编码失败或超出单帧上限。');
      const dataUrl = await new Promise((resolve, reject) => {
        const reader = new FileReader();
        reader.onload = () => resolve(reader.result);
        reader.onerror = () => reject(reader.error);
        reader.readAsDataURL(png);
      });
      if (stopping || callbacks.signal.aborted) return;
      host.postMessage('gaze:frame:' + token + ':' + dataUrl.slice(dataUrl.indexOf(',') + 1));
      timeout('眼动插件没有处理摄像头画面。请重新校准。', 5000);
    } catch (error) { callbacks.onError(error); }
  }

  function message({data}) {
    if (data?.type !== 'gaze' || data.token !== token) return;
    if (data.kind === 'stopped') {
      stopped = true;
      finish();
      if (!stopping) callbacks.onError(new Error(data.message || '眼动进程已结束，请重新校准。'));
      return;
    }
    if (stopping || callbacks.signal.aborted) return;
    switch (data.kind) {
      case 'ready':
        ready = true;
        timeout('摄像头没有返回画面。请检查设备。', 5000);
        break;
      case 'frame-ack':
        pending = false;
        timeout('摄像头没有返回画面。请检查设备。', 5000);
        break;
      case 'calibration': callbacks.onCalibration(data); break;
      case 'calibrated': callbacks.onCalibrated(); break;
      case 'point':
        if (Number.isFinite(data.x) && Number.isFinite(data.y) && data.x >= 0 && data.y >= 0 && data.x < 1 && data.y < 1) {
          callbacks.onPoint(data.x * innerWidth, data.y * innerHeight);
        } else callbacks.onLost();
        break;
      case 'lost': callbacks.onLost(); break;
      case 'status': callbacks.onStatus(data.message); break;
      case 'error': callbacks.onError(new Error(data.message)); break;
    }
  }

  host.addEventListener('message', message);
  try { host.postMessage('gaze:start:' + id + ':' + token); }
  catch (error) {
    host.removeEventListener('message', message);
    video.srcObject = null;
    throw error;
  }
  timeout('眼动模型启动超时，请检查运行环境后重试。', 45000);
  const timer = setInterval(frame, 70);
  video.play().catch(error => { if (!stopping) callbacks.onError(error); });
  return {
    targetShown(step) {
      if (!stopping && !callbacks.signal.aborted) host.postMessage('gaze:shown:' + token + ':' + step);
    },
    async stop() {
      stopping = true;
      clearTimeout(watchdog);
      clearInterval(timer);
      video.srcObject = null;
      try {
        if (!stopped) {
          host.postMessage('gaze:stop:' + token);
          await finished;
        }
      } finally { host.removeEventListener('message', message); }
    }
  };
}

function cameraError(error) {
  switch (error?.name) {
    case 'NotAllowedError': return '摄像头权限被拒绝。请在 Windows 设置中允许桌面应用访问摄像头。';
    case 'NotReadableError': return '摄像头无法读取。请关闭其他正在使用摄像头的应用后重试。';
    case 'NotFoundError':
    case 'OverconstrainedError': return '找不到所选摄像头。请接好设备并重新选择。';
    default: return error?.message || '摄像头启动失败。';
  }
}

/**
 * @typedef {(host: any, id: string, callbacks: any, provider: any) => Promise<any>} ProviderRuntime
 */
const providerRuntimes = new Map([
  ['wasm-gaze', async (_host, _id, callbacks, provider) => {
    const {startWasmGaze} = await import('./wasm-gaze.js');
    return startWasmGaze(provider,callbacks);
  }],
  ['native-gaze', async (host, id, callbacks) => startNative(host,id,callbacks.stream,callbacks)],
  ['webgazer', async (_host, _id, callbacks) => {
    const {startWebGazer} = await import('../gaze-webgazer/provider.js');
    return {stop: callbacks.signal.aborted ? undefined : await startWebGazer(callbacks)};
  }]
]);

/**
 * @typedef {Object} TestState
 * @property {HTMLElement} screen
 * @property {string} deviceId
 * @property {string} id
 * @property {string} token
 * @property {HTMLElement|null} focus
 * @property {HTMLElement} point
 * @property {HTMLElement} label
 * @property {boolean} [closing]
 * @property {boolean} [waiting]
 * @property {ReturnType<typeof setTimeout>} [openTimeout]
 * @property {ReturnType<typeof setTimeout>} [expiry]
 */

export function bindPanelGaze(host) {
  const section = /** @type {HTMLElement} */ (document.getElementById('cameraDebugSettings'));
  const sheet = /** @type {HTMLElement} */ (document.getElementById('settingsSheet'));
  if (!section || !sheet) return;
  const target = bindGazeTarget(document);
  const results = bindGazeResults(host);
  let selectedId = null;
  let providers = new Map();
  let requested = null;
  let revision = 0;
  let fetching = false;
  let disposed = false;
  let panelVisible = true;
  let debugVisible = false;
  let notice = 0;
  /** @type {TestState|null} */
  let test = null;
  let testWindowTokens = false;
  let pendingLegacyWindowReplies = 0;

  function clearTestPoint() {
    if (!test?.point) return;
    clearTimeout(test.expiry);
    test.point.hidden = true;
  }

  function resetTestView() {
    if (!test) return;
    clearTimeout(test.openTimeout);
    clearTestPoint();
    const {screen, focus} = test;
    test = null;
    screen.remove();
    results.suspend(false);
    focus?.focus({preventScroll:true});
  }

  function requestTestWindow(action, current) {
    host.postMessage('gaze:test:' + action + (current.token ? ':' + current.token : ''));
  }

  async function closeTest() {
    if (!test || test.closing) return;
    const current = test;
    current.closing = true;
    clearTimeout(current.openTimeout);
    clearTestPoint();
    await stop(undefined, 'paused');
    if (test !== current) return;
    requestTestWindow('close', current);
  }

  async function startTest(deviceId) {
    if (test || !debugVisible || !selectedId) return;
    if (pendingLegacyWindowReplies) {
      debug.setInactive();
      debug.setStatus('正在等待上一次全屏测试关闭，请稍后重试。');
      return;
    }
    const screen = document.createElement('section');
    screen.setAttribute('data-gaze-test-screen', '');
    screen.setAttribute('aria-label', '全屏眼动测试');
    screen.className = 'gaze-test-screen';
    screen.innerHTML = '<p class="gaze-test-status" role="status">正在进入全屏…</p>' +
      '<button type="button" class="gaze-test-exit" data-gaze-test-exit>退出（Esc）</button>' +
      '<span class="gaze-test-point" data-gaze-test-point hidden aria-hidden="true"></span>';
    /** @type {TestState} */
    const current = test = {
      screen, deviceId, id:selectedId, token:testWindowTokens ? String(++nativeToken) : '', focus:/** @type {HTMLElement|null} */ (document.activeElement),
      point:/** @type {HTMLElement} */ (screen.querySelector('[data-gaze-test-point]')),
      label:/** @type {HTMLElement} */ (screen.querySelector('[role="status"]'))
    };
    const exit = /** @type {HTMLButtonElement} */ (screen.querySelector('button'));
    exit.onclick = closeTest;
    results.suspend(true);
    document.body.append(screen);
    exit.focus({preventScroll:true});
    target.clear();
    await stop();
    if (test !== current || current.closing) return;
    current.waiting = true;
    current.openTimeout = setTimeout(() => {
      if (test !== current || !current.waiting) return;
      // The old shell replies to both open and close. Either reply can say "closed".
      if (!current.token) pendingLegacyWindowReplies = 2;
      requestTestWindow('close', current);
      resetTestView();
      debug.setInactive();
      debug.setStatus('全屏测试未收到窗口响应。');
    }, 3000);
    requestTestWindow('open', current);
  }

  function testKey(event) {
    if (!test || event.key !== 'Escape') return;
    event.preventDefault();
    event.stopImmediatePropagation();
    void closeTest();
  }

  function report(id, message, state) {
    debug.setStatus(message, id === 'preview');
    if (test) test.label.textContent = message;
    if (id !== 'preview') status(id, message, state);
  }

  function stop(message = '摄像头已停止。', resultState = 'idle') {
    const operation = requested;
    const id = operation?.id || selectedId || 'preview';
    const version = ++notice;
    requested = null;
    clearTestPoint();
    results.setState(selectedId, resultState);
    const finished = select(null);
    debug.clearCalibration();
    debug.setInactive();
    if (!operation) report(id, message, resultState);
    return finished.then(() => {
      if (!disposed && operation && version === notice) report(id, message, resultState);
    });
  }

  function start(id, deviceId) {
    if (!debugVisible) return;
    const provider = id === 'preview' ? null : providers.get(id);
    if (id !== 'preview' && (id !== selectedId || !provider)) { debug.setStatus('请选择眼动插件。'); return; }
    notice++;
    requested = {id, provider, deviceId, calibrated: false, targetShown: null};
    results.setState(id, id === 'preview' ? 'preview' : 'calibrating');
    debug.clearCalibration();
    select(id, true);
  }

  async function runProvider(id, signal) {
    const operation = requested;
    if (!operation || operation.id !== id) return;
    if (!navigator.locks) throw Error('当前 WebView2 无法独占摄像头，请更新后重试。');
    if (!navigator.mediaDevices?.getUserMedia) throw Error('当前面板无法访问摄像头。');
    report(id, '正在等待摄像头…');
    await navigator.locks.request('reduction-gaze-camera', {signal}, async () => {
      const session = new AbortController();
      let end;
      const ended = new Promise(resolve => { end = resolve; });
      const finish = () => { session.abort(); target.clear(); end(); };
      signal.addEventListener('abort', finish, {once:true});
      let stream, cleanup;
      try {
        if (signal.aborted) return;
        report(id, '正在打开摄像头…');
        stream = await openGazeCamera(operation.deviceId);
        if (session.signal.aborted) return;
        const fail = error => {
          if (session.signal.aborted) return;
          if (requested === operation) stop(cameraError(error), 'error');
          finish();
        };
        for (const track of stream.getVideoTracks()) {
          track.addEventListener('ended', () => fail(Error('摄像头已断开，请重新选择设备。')), {once:true});
        }
        debug.setStream(stream);
        const callbacks = {
          signal:session.signal,
          stream,
          fullscreenTest: Boolean(test),
          onPoint(x, y) {
            if (session.signal.aborted || !operation.calibrated) return;
            if (test) {
              if (!test.closing && Number.isFinite(x) && Number.isFinite(y) &&
                  x >= 0 && x < innerWidth && y >= 0 && y < innerHeight) {
                test.point.style.left = x + 'px';
                test.point.style.top = y + 'px';
                test.point.hidden = false;
                test.label.textContent = '跟踪中';
                clearTimeout(test.expiry);
                test.expiry = setTimeout(() => {
                  if (!test) return;
                  clearTestPoint();
                  test.label.textContent = '跟踪丢失';
                }, 800);
              }
              return;
            }
            results.showPoint(id, x / innerWidth, y / innerHeight);
            if (document.hasFocus() && sheet.classList.contains('hidden')) target.point(x,y);
          },
          onLost() {
            if (session.signal.aborted) return;
            target.clear();
            if (test) {
              clearTestPoint();
              if (operation.calibrated) test.label.textContent = '跟踪丢失';
            }
            if (operation.calibrated) results.setState(id, 'lost');
          },
          onStatus(message) { if (!session.signal.aborted) report(id, String(message)); },
          onError:fail,
          onCalibration(point) {
            if (!session.signal.aborted && debugVisible) debug.showCalibration(point);
          },
          onCalibrating() {
            operation.calibrated = false;
            clearTestPoint();
            results.setState(id, 'calibrating');
            if (!debugVisible) fail(Error('面板尺寸已变化。请回到摄像头调试重新校准。'));
          },
          onCalibrated() {
            if (session.signal.aborted) return;
            operation.calibrated = true;
            results.setState(id, 'lost');
            debug.clearCalibration();
            report(id, test ? '校准完成，移动视线查看注视点。' : '校准完成。关闭设置后可注视卡片，按回车打开。', 'available');
          }
        };
        if (id !== 'preview') {
          const provider = /** @type {ProviderRuntime} */ (providerRuntimes.get(operation.provider.deviceProvider));
          report(id, '正在加载' + operation.provider.name + '…');
          const running = await provider(host, id, callbacks, operation.provider);
          cleanup = running.stop;
          operation.targetShown = running.targetShown;
        }
        await ended;
      } catch (error) {
        if (!session.signal.aborted && requested === operation) stop(cameraError(error), 'error');
      } finally {
        signal.removeEventListener('abort', finish);
        finish();
        operation.targetShown = null;
        if (stream) {
          stream.getTracks().forEach(track => track.stop());
          debug.setStream(null);
        }
        await cleanup?.();
      }
    });
  }

  const select = gazeSelection(runProvider, (id,message) => stop(message, 'error'));
  const debug = bindCameraDebug(section, {
    startPreview: deviceId => start('preview', deviceId),
    startCalibration: deviceId => start(selectedId, deviceId),
    startTest,
    stop: () => test ? closeTest() : stop(undefined, requested?.id === 'preview' ? 'idle' : 'paused'),
    selectProvider,
    resultVisible: results.visible,
    setResultVisible: value => results.setVisible(value),
    targetShown: step => requested?.targetShown?.(step)
  });

  function apply(entries) {
    const supported = entries.filter(p => !p.sharedOnly && p.supported !== false && p.kind === 'device' && p.exclusiveGroup === 'gaze' &&
      typeof p.id === 'string' && typeof p.name === 'string' && providerRuntimes.has(p.deviceProvider));
    const enabled = supported.filter(p => p.enabled);
    const next = enabled.length === 1 ? enabled[0].id : null;
    const changed = next !== selectedId || providers.get(next)?.deviceProvider !== enabled[0]?.deviceProvider ||
      providers.get(next)?.epoch !== enabled[0]?.epoch;
    providers = new Map(supported.map(p => [p.id, p]));
    selectedId = next;
    debug.setProviders(supported, next);
    if (changed) {
      const message = next ? '已选择眼动插件，请在摄像头调试中开始校准。' : '眼动插件已停用。';
      if (test) void closeTest();
      else if (requested?.id !== 'preview') stop(message);
      else if (next) status(next, message);
    }
  }

  function received(event) {
    if (Array.isArray(event.detail)) { revision++; apply(event.detail); }
  }

  function hostSelection({detail}) {
    const id = typeof detail === 'string' ? detail : detail?.id;
    if (typeof id !== 'string') return;
    revision++;
    if (selectedId !== id) {
      selectedId = providers.has(id) ? id : null;
      debug.setSelection(selectedId);
    }
    const changed = requested?.id !== id || typeof detail === 'object' &&
      (requested?.provider?.epoch || '') !== detail.epoch;
    if (requested && requested.id !== 'preview' && changed) {
      if (test) void closeTest();
      else void stop('眼动插件已切换。');
    }
    void refresh();
  }

  function disconnected() {
    revision++;
    if (test) void closeTest();
    else if (requested?.id !== 'preview') void stop('电脑连接中断，已停止眼动。', 'paused');
  }

  async function readPlugins(change = {}) {
    const response = await fetch('/chief/tool-plugins', {method:'POST', cache:'no-store',
      headers:{'X-Reduction':'1','Content-Type':'application/json'}, body:JSON.stringify(change)});
    if (!response.ok) throw Error('无法保存或读取眼动插件设置。');
    const {plugins} = await response.json();
    if (!Array.isArray(plugins)) throw Error('眼动插件清单格式无效。');
    return plugins;
  }

  async function selectProvider(id) {
    if (disposed || id === (selectedId || '')) return;
    const old = selectedId;
    if (!providers.has(id) && (id || !old)) return;
    try {
      revision++;
      const plugins = await readPlugins({id: id || old, enabled: Boolean(id)});
      window.dispatchEvent(new CustomEvent('reduction-plugins-updated', {detail:plugins}));
    } catch (error) {
      debug.setSelection(selectedId);
      debug.setStatus(cameraError(error));
    }
  }

  async function refresh() {
    if (fetching || disposed || document.hidden || !panelVisible) return;
    const before = revision;
    fetching = true;
    try {
      const plugins = await readPlugins();
      if (!disposed && revision === before) apply(plugins);
    } catch {
      if (!disposed && revision === before && requested?.id !== 'preview') stop('无法确认插件状态，已暂停眼动。', 'paused');
    } finally { fetching = false; }
  }

  function visibility() {
    const visible = !document.hidden && panelVisible;
    const next = visible && !section.hidden && !sheet.classList.contains('hidden');
    if (next !== debugVisible) {
      debugVisible = next;
      debug.setVisible(next);
      if (next) refresh();
    }
    if (requested && (!visible || (!next && !requested.calibrated))) stop(undefined, visible ? 'idle' : 'paused');
    if (!sheet.classList.contains('hidden')) target.clear();
  }

  function hostChanged({data}) {
    if (data?.type !== 'gaze') return;
    if (data.kind === 'visibility' && data.testWindowTokens === true) testWindowTokens = true;
    if (data.kind === 'test-window' || data.kind === 'test-exit') {
      const token = data.token ?? '';
      if (data.kind === 'test-window' && token === '' && pendingLegacyWindowReplies) {
        pendingLegacyWindowReplies--;
        return;
      }
      if (!test || test.token !== token) return;
    }
    if (data.kind === 'results-close') {
      if (!results.visible || test) return;
      debug.setResultVisible(false);
      try {
        results.setVisible(false);
      } finally {
        void stop();
      }
    } else if (data.kind === 'test-exit') {
      void closeTest();
    } else if (data.kind === 'test-window' && test) {
      const current = test;
      clearTimeout(current.openTimeout);
      if (!data.open) {
        const failed = current.waiting && !current.closing;
        if (!current.closing) void stop(failed ? '无法打开全屏眼动测试。' : '摄像头已停止。', failed ? 'error' : 'paused');
        resetTestView();
      } else if (current.waiting && !current.closing) {
        current.waiting = false;
        requestAnimationFrame(() => requestAnimationFrame(() => {
          if (test !== current || current.closing) return;
          if (debugVisible && selectedId === current.id) start(current.id, current.deviceId);
          else void closeTest();
        }));
      }
    } else if (data.kind === 'visibility' && typeof data.visible === 'boolean' && panelVisible !== data.visible) {
      panelVisible = data.visible;
      revision++;
      visibility();
      if (panelVisible) refresh();
    } else if (data.kind === 'restart' && data.id === selectedId) {
      report(selectedId, '运行环境已就绪。返回摄像头调试开始校准。');
    } else if (data.kind === 'setup-status' && data.id === selectedId) {
      report(selectedId, data.message);
    }
  }

  const observer = new MutationObserver(visibility);
  observer.observe(sheet, {attributes:true, attributeFilter:['class']});
  observer.observe(section, {attributes:true, attributeFilter:['hidden']});
  function close() {
    disposed = true;
    clearInterval(timer);
    observer.disconnect();
    window.removeEventListener('reduction-plugins-updated', received);
    window.removeEventListener('reduction-gaze-selection', hostSelection);
    window.removeEventListener('reduction-desktop-reconnected', refresh);
    window.removeEventListener('reduction-desktop-disconnected', disconnected);
    document.removeEventListener('visibilitychange', visibility);
    window.removeEventListener('keydown', testKey, true);
    host.removeEventListener('message', hostChanged);
    stop();
    resetTestView();
    results.dispose();
    debug.dispose();
    target.dispose();
  }
  window.addEventListener('reduction-plugins-updated', received);
  window.addEventListener('reduction-gaze-selection', hostSelection);
  window.addEventListener('reduction-desktop-reconnected', refresh);
  window.addEventListener('reduction-desktop-disconnected', disconnected);
  document.addEventListener('visibilitychange', visibility);
  window.addEventListener('keydown', testKey, true);
  host.addEventListener('message', hostChanged);
  window.addEventListener('pagehide', close, {once:true});
  const timer = setInterval(refresh, 4500);
  host.postMessage('gaze:panel');
  visibility();
  refresh();
}
