(() => {
  const canvas = document.createElement('canvas');
  const context = canvas.getContext('2d', {alpha: false, willReadFrequently: true});
  let port;
  let stream;
  let tracker;
  let latestImage;
  let startupContext;
  let round = 0;
  let tracking = false;
  let sampling = false;
  let lastValid = false;
  let facePresent = false;

  function publish(kind, fields = {}) {
    port.postMessage({kind, round, ...fields});
  }

  async function begin() {
    // WebGazer requires a video to start. Only this blank stream enters its video element.
    const placeholder = document.createElement('canvas');
    placeholder.width = placeholder.height = 2;
    startupContext = placeholder.getContext('2d');
    stream = placeholder.captureStream();
    Object.defineProperty(navigator, 'mediaDevices', {value: {
      getUserMedia: async () => stream,
      enumerateDevices: async () => []
    }});
    tracker.saveDataAcrossSessions(false);
    tracker.params.faceMeshSolutionPath = './vendor/mediapipe/face_mesh';
    const detector = tracker.getTracker();
    const getEyePatches = detector.getEyePatches.bind(detector);
    detector.getEyePatches = async () => {
      if (latestImage) {
        if (canvas.width !== latestImage.width) canvas.width = latestImage.width;
        if (canvas.height !== latestImage.height) canvas.height = latestImage.height;
        context.drawImage(latestImage, 0, 0);
        latestImage.close();
        latestImage = null;
      }
      // WebGazer awaits detection before reading the eye patches. Keep both on the
      // same RGB snapshot while newer camera frames arrive in the message handler.
      const eyes = await getEyePatches(canvas, canvas, canvas.width, canvas.height);
      facePresent = Boolean(eyes);
      return eyes;
    };
    tracker.setGazeListener(prediction => {
      if (!tracking) return;
      if (facePresent && Number.isFinite(prediction?.x) && Number.isFinite(prediction?.y)) {
        lastValid = true;
        publish('point', {x: prediction.x, y: prediction.y});
      } else if (lastValid) {
        lastValid = false;
        publish('lost');
      }
    });
    tracker.showVideo(false).showFaceOverlay(false).showFaceFeedbackBox(false).showPredictionPoints(false);
    // The upstream HTTPS test excludes the numeric loopback address, but Chromium
    // grants trusted-context access to our parent there. The frame uses a virtual camera.
    if (location.hostname === '127.0.0.1' || location.hostname === '[::1]') window.alert = () => {};
    await tracker.begin();
    startupContext = null;
    tracker.removeMouseEventListeners?.();
    publish('ready');
  }

  async function sample({round: sampleRound, x, y}) {
    if (sampling || tracking || sampleRound !== round) return;
    sampling = true;
    let captured = 0;
    for (let count = 0; count < 7; ++count) {
      await new Promise(resolve => setTimeout(resolve, count === 0 ? 250 : 65));
      if (sampleRound !== round) return;
      if (facePresent) {
        tracker.recordScreenPosition(x, y, 'click');
        ++captured;
      }
    }
    sampling = false;
    publish(captured >= 3 ? 'sampled' : 'sample-missing');
  }

  async function handle({data}) {
    try {
      if (data.kind === 'frame') {
        latestImage?.close();
        latestImage = data.image;
        startupContext?.fillRect(0, 0, 2, 2);
        publish('frame-read');
      } else if (data.kind === 'begin') {
        round = data.round;
        await begin();
      } else if (data.kind === 'reset') {
        tracking = false;
        sampling = false;
        lastValid = false;
        round = data.round;
        for (const regression of tracker.getRegression()) regression.init();
        if (round === data.round) publish('ready');
      } else if (data.kind === 'sample') {
        await sample(data);
      } else if (data.kind === 'track' && data.round === round) {
        tracking = true;
      }
    } catch (error) {
      console.error('WebGazer runtime:', error?.stack || String(error));
      publish('error', {message: 'WebGazer 无法初始化追踪或完成校准。'});
    }
  }

  window.addEventListener('message', function connect(event) {
    if (event.source !== parent || event.data?.kind !== 'connect-webgazer' || event.ports.length !== 1) return;
    window.removeEventListener('message', connect);
    port = event.ports[0];
    port.onmessage = handle;
    tracker = window.webgazer;
    if (tracker) publish('loaded');
    else publish('error', {message: '无法加载 WebGazer 3.5.3。请检查安装包中的 WebGazer 组件。'});
  });
  window.addEventListener('pagehide', () => {
    latestImage?.close();
    stream?.getTracks().forEach(track => track.stop());
    port?.close();
  });
})();
