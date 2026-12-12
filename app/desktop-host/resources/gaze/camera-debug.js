export function openGazeCamera(deviceId) {
  // Prefer the camera's native Full HD mode; lower-resolution devices can still open.
  const video = {width: {ideal: 1920}, height: {ideal: 1080}, resizeMode: {ideal: 'none'}};
  if (deviceId) video.deviceId = {exact: deviceId};
  return navigator.mediaDevices.getUserMedia({video, audio: false});
}

export function bindCameraDebug(section, controller) {
  const find = attribute => section.querySelector('[' + attribute + ']');
  const device = find('data-gaze-device');
  const refresh = find('data-gaze-device-refresh');
  const preview = find('data-gaze-preview-start');
  const stopPreview = find('data-gaze-preview-stop');
  const video = find('data-gaze-video');
  const previewStatus = find('data-gaze-preview-status');
  const provider = find('data-gaze-provider');
  const start = find('data-gaze-start');
  const test = find('data-gaze-test');
  const stop = find('data-gaze-stop');
  const showResult = find('data-gaze-show-result');
  const status = find('data-gaze-debug-status');
  const media = navigator.mediaDevices;
  let visible = false;
  let disposed = false;
  let selection = '';
  let providers = new Map();
  let choosing = false;
  let resultVisible = false;
  let stopping = false;
  let selectionVersion = 0;
  let requestVersion = 0;
  let deviceVersion = 0;
  let readingDevices = false;
  let preferredDevice = '';
  try { preferredDevice = localStorage.getItem('reduction.gaze.camera.v1') || ''; } catch { /* session-only selection */ }
  let mode;
  let stream;
  let calibration;
  let targetVersion = 0;

  function updateControls() {
    refresh.disabled = !visible || !media?.enumerateDevices || readingDevices;
    preview.disabled = !visible || stopping || mode === 'preview';
    stopPreview.disabled = !visible || mode !== 'preview';
    provider.disabled = !visible || choosing || !controller.selectProvider || providers.size === 0;
    showResult.disabled = !visible || !controller.setResultVisible;
    start.disabled = !visible || choosing || stopping || !selection;
    test.disabled = start.disabled || mode === 'test';
    start.textContent = mode === 'gaze' || (stream && selection && mode !== 'preview') ? '重新校准' : '开始校准';
    stop.disabled = !visible || stopping || (mode !== 'gaze' && !(stream && selection && mode !== 'preview'));
  }

  async function listDevices() {
    if (!visible || !media?.enumerateDevices) return;
    const version = ++deviceVersion;
    readingDevices = true;
    updateControls();
    try {
      const devices = await media.enumerateDevices();
      if (version !== deviceVersion || !visible) return;
      const cameras = devices.filter(item => item.kind === 'videoinput' && item.deviceId && item.deviceId !== 'default');
      const prior = preferredDevice || device.value;
      device.options.length = 1;
      cameras.forEach((item, index) => {
        device.add(new Option(item.label || '摄像头 ' + (index + 1), item.deviceId));
      });
      if (prior) {
        if (!cameras.some(item => item.deviceId === prior)) device.add(new Option('已选摄像头（未连接）',prior));
        device.value = prior;
      }
      if (!devices.some(item => item.kind === 'videoinput') && !stream && !mode) {
        previewStatus.textContent = '未检测到摄像头';
      } else if (!stream && !mode) {
        previewStatus.textContent = '摄像头预览已关闭';
      }
    } catch {
      if (version === deviceVersion && visible && !stream && !mode) {
        previewStatus.textContent = '无法读取摄像头设备';
      }
    } finally {
      if (version === deviceVersion) {
        readingDevices = false;
        updateControls();
      }
    }
  }

  function showStream() {
    const displayed = visible ? stream : null;
    if (video.srcObject !== displayed) {
      video.srcObject = displayed || null;
      if (displayed) void video.play().catch(() => {
        if (video.srcObject === displayed) previewStatus.textContent = '无法显示本地画面';
      });
    }
    video.hidden = !displayed;
  }

  function setStream(value) {
    stream = value || null;
    const settings = stream?.getVideoTracks()[0]?.getSettings?.();
    const size = settings?.width && settings.height ? ` · ${settings.width}×${settings.height}` : '';
    const rate = settings?.frameRate ? ` · ${Math.round(settings.frameRate * 10) / 10} 帧/秒` : '';
    previewStatus.textContent = stream ? '摄像头已开启' + size + rate : '摄像头预览已关闭';
    showStream();
    if (stream) void listDevices();
    updateControls();
  }

  function setStatus(message, isPreview = false) {
    if (isPreview) previewStatus.textContent = message;
    else {
      status.textContent = message || '眼动调试已停止';
      if (calibration) calibration.hint.textContent = message || '';
    }
  }

  function setResultVisible(checked) {
    resultVisible = checked === true;
    showResult.checked = resultVisible;
  }

  function changeResultVisible() {
    const checked = showResult.checked;
    try {
      controller.setResultVisible(checked);
      setResultVisible(checked);
    } catch (error) {
      showResult.checked = resultVisible;
      setStatus(error?.message || '无法更改眼动结果显示');
    }
  }

  function setInactive() {
    mode = null;
    updateControls();
  }

  function setSelection(id) {
    const next = providers.has(id) ? id : '';
    if (next !== selection) {
      if (mode === 'gaze' || mode === 'test') mode = null;
      clearCalibration();
      setStatus();
    }
    selectionVersion++;
    selection = next;
    provider.value = selection;
    updateControls();
  }

  function setProviders(entries, selected) {
    const next = new Map(entries.map(item => [item.id, item.name]));
    if (providers.size !== next.size || [...next].some(([id,name]) => providers.get(id) !== name)) {
      providers = next;
      provider.options.length = 1;
      for (const [id,name] of providers) provider.add(new Option(name,id));
    }
    setSelection(selected);
  }

  async function chooseProvider() {
    const requested = provider.value;
    const priorVersion = selectionVersion;
    choosing = true;
    updateControls();
    try {
      await controller.selectProvider(requested);
      if (selectionVersion === priorVersion) setSelection(requested);
    } catch (error) {
      provider.value = selection;
      setStatus(error?.message || '无法切换眼动插件');
    } finally {
      choosing = false;
      updateControls();
    }
  }

  async function run(kind) {
    if (!visible) return;
    const version = ++requestVersion;
    mode = kind;
    if (kind === 'preview') previewStatus.textContent = '正在打开摄像头…';
    else setStatus('正在准备校准…');
    updateControls();
    try {
      const action = kind === 'preview' ? controller.startPreview :
        kind === 'test' ? controller.startTest : controller.startCalibration;
      await action(device.value);
    } catch (error) {
      if (version !== requestVersion) return;
      mode = null;
      const message = error?.message || '无法打开摄像头';
      if (kind === 'preview') previewStatus.textContent = message;
      else setStatus(message);
      updateControls();
    }
  }

  async function stopCurrent() {
    if (stopping) return;
    stopping = true;
    const version = ++requestVersion;
    const previous = mode;
    mode = null;
    clearCalibration();
    if (previous === 'preview') previewStatus.textContent = '正在关闭摄像头预览…';
    else setStatus('正在停止眼动…');
    updateControls();
    try {
      await controller.stop();
      if (version !== requestVersion) return;
      if (previous === 'preview') previewStatus.textContent = '摄像头预览已关闭';
      else setStatus();
    } catch (error) {
      if (version !== requestVersion) return;
      mode = previous;
      const message = error?.message || '无法停止摄像头';
      if (previous === 'preview') previewStatus.textContent = message;
      else setStatus(message);
    } finally {
      stopping = false;
      updateControls();
    }
  }

  function clearCalibration() {
    targetVersion++;
    if (!calibration) return;
    const {layer, previousFocus} = calibration;
    calibration = null;
    layer.remove();
    if (visible && previousFocus?.isConnected) previousFocus.focus({preventScroll: true});
  }

  function keydown(event) {
    if (!calibration) return;
    if (event.key === 'Escape' || event.key === 'Tab') {
      event.preventDefault();
      event.stopImmediatePropagation();
      if (event.key === 'Escape') void stopCurrent();
      else calibration.cancel.focus();
    }
  }

  function showCalibration(point) {
    if (!visible || !Number.isFinite(point?.x) || !Number.isFinite(point?.y)) return;
    if (!calibration) {
      const layer = document.createElement('div');
      layer.className = 'gaze-calibration-layer';
      layer.setAttribute('data-gaze-calibration', '');
      layer.setAttribute('role', 'dialog');
      layer.setAttribute('aria-modal', 'true');
      layer.setAttribute('aria-label', '眼动校准');
      layer.innerHTML = '<span class="gaze-calibration-dot" data-gaze-calibration-target aria-hidden="true"></span>' +
        '<div class="gaze-calibration-actions"><div><p role="status" data-gaze-calibration-step></p>' +
        '<p role="status" data-gaze-calibration-status></p></div>' +
        '<button type="button" class="catalog-action" data-gaze-calibration-cancel>取消校准</button></div>';
      const cancel = /** @type {HTMLButtonElement} */ (layer.querySelector('[data-gaze-calibration-cancel]'));
      calibration = {layer, cancel, previousFocus: document.activeElement,
        target: layer.querySelector('[data-gaze-calibration-target]'),
        label: layer.querySelector('[data-gaze-calibration-step]'),
        hint: layer.querySelector('[data-gaze-calibration-status]')};
      cancel.onclick = () => void stopCurrent();
      document.body.append(layer);
      cancel.focus({preventScroll: true});
    }
    const {layer, target, label, hint} = calibration;
    layer.classList.toggle('gaze-calibration-actions-top', point.y > .6);
    target.style.left = (point.x * 100) + '%';
    target.style.top = (point.y * 100) + '%';
    label.textContent = '请注视红点 ' + point.step + '/' + point.total;
    label.dataset.gazeCalibrationStep = String(point.step);
    hint.textContent = '';
    const version = ++targetVersion;
    // The first animation frame lets layout paint the target before sampling.
    requestAnimationFrame(() => requestAnimationFrame(() => {
      if (visible && version === targetVersion) controller.targetShown?.(point.step);
    }));
  }

  function setVisible(value) {
    if (disposed || visible === value) return;
    visible = value;
    showStream();
    if (visible) void listDevices();
    else {
      requestVersion++;
      deviceVersion++;
      readingDevices = false;
      mode = null;
      clearCalibration();
    }
    updateControls();
  }

  device.onchange = () => {
    preferredDevice = device.value;
    try { localStorage.setItem('reduction.gaze.camera.v1',preferredDevice); } catch { /* session-only selection */ }
    if (mode || stream) void stopCurrent();
  };
  refresh.onclick = () => void listDevices();
  showResult.onchange = changeResultVisible;
  provider.onchange = () => void chooseProvider();
  preview.onclick = () => void run('preview');
  start.onclick = () => void run('gaze');
  test.onclick = () => void run('test');
  stopPreview.onclick = stop.onclick = () => void stopCurrent();
  media?.addEventListener('devicechange', listDevices);
  document.addEventListener('keydown', keydown, true);
  setResultVisible(controller.resultVisible);
  setSelection(controller.selection);

  return {setVisible, setSelection, setProviders, setStream, setStatus, setResultVisible, setInactive, showCalibration, clearCalibration, dispose() {
    setVisible(false);
    disposed = true;
    device.onchange = refresh.onclick = showResult.onchange = provider.onchange = preview.onclick = start.onclick = test.onclick = stopPreview.onclick = stop.onclick = null;
    media?.removeEventListener('devicechange', listDevices);
    document.removeEventListener('keydown', keydown, true);
  }};
}

