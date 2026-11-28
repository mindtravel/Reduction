import {openGazeCamera} from '../gaze/camera-debug.js';

const calibrationPoints = [0.12, 0.5, 0.88].flatMap(y => [0.12, 0.5, 0.88].map(x => [x, y]));

// The host owns the real camera. The opaque frame sees only copied images and cannot
// read the Reduction page or use its bridge. Removing it also destroys the predictor.
export async function startWebGazer({signal, stream: cameraStream, onPoint, onLost, onStatus, onError, onCalibrating, onCalibrated, fullscreenTest = false}) {
  if (signal.aborted) return () => {};
  if (!cameraStream && !navigator.mediaDevices?.getUserMedia) throw Error('当前面板无法访问摄像头。');

  const frame = document.createElement('iframe');
  frame.src = new URL('./frame.html', import.meta.url);
  frame.setAttribute('sandbox', 'allow-scripts');
  frame.title = 'WebGazer';
  frame.setAttribute('aria-hidden', 'true');
  frame.tabIndex = -1;
  frame.style.cssText = 'position:fixed;inset:0;width:100%;height:100%;border:0;pointer-events:none;opacity:0';

  const overlay = document.createElement('section');
  overlay.setAttribute('role', 'dialog');
  overlay.setAttribute('aria-label', 'WebGazer 九点校准');
  overlay.style.cssText = 'position:fixed;inset:0;z-index:2147483647;background:#101010;color:white';
  if (fullscreenTest) overlay.style.background = '#000';
  const hint = document.createElement('p');
  hint.setAttribute('role', 'status');
  hint.style.cssText = 'position:absolute;bottom:3%;left:0;right:0;text-align:center;margin:0';
  hint.textContent = '正在启动 WebGazer…';
  const target = document.createElement('button');
  target.type = 'button';
  target.style.cssText = 'position:absolute;transform:translate(-50%,-50%);width:32px;height:32px;border-radius:50%;border:2px solid white;background:#dc4f46;cursor:pointer';
  target.hidden = true;
  overlay.append(hint, target);

  const video = document.createElement('video');
  video.playsInline = true;
  video.muted = true;
  const capture = new OffscreenCanvas(1, 1);
  const pixels = capture.getContext('2d', {alpha: false});
  const {port1: port, port2} = new MessageChannel();
  let pointIndex = 0;
  let round = 0;
  let pendingFrame = false;
  let stopped = false;
  let connected = false;
  let capturing = false;
  let frameLoop;
  let startupTimer;
  let stream;
  let cameraRequest;
  let stopping;

  function placeTarget() {
    const [u, v] = calibrationPoints[pointIndex];
    target.style.left = `${u * 100}%`;
    target.style.top = `${v * 100}%`;
    target.hidden = false;
    target.disabled = false;
    target.setAttribute('aria-label', `校准点 ${pointIndex + 1}`);
    hint.textContent = `看向并点击红点（${pointIndex + 1}/${calibrationPoints.length}）`;
  }

  function stop() {
    if (stopping) return stopping;
    stopped = true;
    clearInterval(frameLoop);
    clearTimeout(startupTimer);
    signal.removeEventListener('abort', stop);
    window.removeEventListener('resize', resized);
    window.removeEventListener('keydown', cancel, true);
    port.close();
    port2.close();
    frame.remove();
    overlay.remove();
    releaseCamera();
    stopping = Promise.resolve(cameraRequest).then(releaseCamera, () => releaseCamera());
    return stopping;
  }

  function releaseCamera(camera = stream) {
    if (!cameraStream) camera?.getTracks().forEach(track => track.stop());
    video.srcObject = null;
  }

  function fail(message) {
    if (stopped) return;
    void stop();
    onLost();
    onError(message);
  }

  function cancel(event) {
    if (event.key !== 'Escape' || !overlay.isConnected) return;
    event.preventDefault();
    event.stopImmediatePropagation();
    fail('已取消 WebGazer 校准。');
  }

  function resized() {
    if (!capturing || stopped) return;
    onCalibrating?.();
    if (stopped) return;
    ++round;
    pointIndex = 0;
    onLost();
    port.postMessage({kind: 'reset', round});
    target.hidden = true;
    hint.textContent = '面板尺寸已变化，正在重新开始校准…';
    if (!overlay.isConnected) document.body.append(overlay);
  }

  function sendFrame() {
    if (stopped || pendingFrame || video.readyState < HTMLMediaElement.HAVE_CURRENT_DATA) return;
    pendingFrame = true;
    try {
      if (capture.width !== video.videoWidth) capture.width = video.videoWidth;
      if (capture.height !== video.videoHeight) capture.height = video.videoHeight;
      pixels.drawImage(video, 0, 0);
      const image = capture.transferToImageBitmap();
      port.postMessage({kind: 'frame', image}, [image]);
    } catch {
      if (!stopped) fail('WebGazer 无法读取摄像头画面。');
    }
  }

  async function openCamera() {
    try {
      cameraRequest = cameraStream ? Promise.resolve(cameraStream) : openGazeCamera();
      stream = await cameraRequest;
      if (stopped) { releaseCamera(); return; }
      stream.getVideoTracks().forEach(track => track.addEventListener('ended', () => fail('WebGazer 摄像头已断开。'), {once: true}));
      video.srcObject = stream;
      await video.play();
      if (stopped) return;
      capturing = true;
      port.postMessage({kind: 'begin', round});
      const frameRate = stream.getVideoTracks()[0].getSettings().frameRate || 30;
      frameLoop = setInterval(sendFrame, 1000 / frameRate);
    } catch (error) {
      const message = error.name === 'NotAllowedError' ? 'WebGazer 未获摄像头权限。' : 'WebGazer 无法打开摄像头。';
      fail(message);
    }
  }

  target.onclick = () => {
    target.disabled = true;
    hint.textContent = '请继续看向这个点…';
    const rect = target.getBoundingClientRect();
    port.postMessage({kind: 'sample', x: rect.left + rect.width / 2, y: rect.top + rect.height / 2, round});
  };

  port.onmessage = ({data}) => {
    if (stopped) return;
    if (data.kind === 'loaded') { void openCamera(); return; }
    if (data.kind === 'frame-read') { pendingFrame = false; return; }
    if (data.kind === 'error') { fail(data.message); return; }
    if (data.round !== round) return;
    if (data.kind === 'ready') {
      clearTimeout(startupTimer);
      onStatus('WebGazer 正在进行九点校准');
      placeTarget();
    } else if (data.kind === 'sampled') {
      ++pointIndex;
      if (pointIndex < calibrationPoints.length) placeTarget();
      else {
        overlay.remove();
        port.postMessage({kind: 'track', round});
        if (onCalibrated) onCalibrated();
        else onStatus('WebGazer 校准完成');
      }
    } else if (data.kind === 'sample-missing') {
      target.disabled = false;
      hint.textContent = '当前未看清双眼。请面向摄像头，再点击红点。';
    } else if (pointIndex === calibrationPoints.length && data.kind === 'point') {
      if (Number.isFinite(data.x) && Number.isFinite(data.y)) onPoint(data.x, data.y);
      else onLost();
    } else if (data.kind === 'lost') onLost();
  };

  frame.addEventListener('load', () => {
    if (stopped) return;
    if (connected) { fail('WebGazer 校准页面已离开。'); return; }
    connected = true;
    frame.contentWindow.postMessage({kind: 'connect-webgazer'}, '*', [port2]);
  });
  signal.addEventListener('abort', stop, {once: true});
  window.addEventListener('resize', resized);
  window.addEventListener('keydown', cancel, true);
  document.body.append(frame, overlay);
  startupTimer = setTimeout(() => fail('WebGazer 启动超时，请检查摄像头。'), 30000);
  return stop;
}
