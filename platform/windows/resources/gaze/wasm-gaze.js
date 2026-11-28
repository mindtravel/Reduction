const targets = [[.5,.5],[.12,.12],[.5,.12],[.88,.12],[.88,.5],[.88,.88],[.5,.88],[.12,.88],[.12,.5]];

export async function startWasmGaze({id,epoch}, callbacks) {
  const response = await fetch('/chief/tool-plugins', {method:'POST', headers:{'Content-Type':'application/json','X-Reduction':'1'},
    signal:callbacks.signal, body:JSON.stringify({action:'gaze-module',id,epoch})});
  if (!response.ok) throw Error('眼动扩展已停用或更换');
  const bytes = Uint8Array.from(atob((await response.json()).wasm), c => c.charCodeAt(0));
  const video = document.createElement('video');
  video.muted = video.playsInline = true;
  video.srcObject = callbacks.stream;
  const canvas = document.createElement('canvas');
  canvas.width = 64; canvas.height = 48;
  const context = canvas.getContext('2d', {willReadFrequently:true});
  if (!context) throw Error('无法读取摄像头画面');
  const worker = new Worker(new URL('wasm-gaze-worker.js',import.meta.url));
  let pending = true, shown = Infinity, step = 0, timer, timeout, closed = false;
  function stop() {
    closed = true;
    clearInterval(timer); clearTimeout(timeout);
    worker.terminate(); video.pause(); video.srcObject = null;
    callbacks.signal.removeEventListener('abort',stop);
  }
  function fail(error) { if (!closed) { stop(); callbacks.onError(error); } }
  function watch() { clearTimeout(timeout); timeout = setTimeout(() => fail(Error('眼动模块处理超时')),2000); }
  function target() {
    shown = Infinity;
    if (step === targets.length) callbacks.onCalibrated();
    else callbacks.onCalibration({step:step+1,total:targets.length,x:targets[step][0],y:targets[step][1]});
  }
  worker.onmessage = ({data}) => {
    clearTimeout(timeout);
    if (closed) return;
    pending = false;
    if (data.error) return fail(Error(data.error));
    if (data.ready) target();
    else if (data.calibrated === step + 1 && step < targets.length) { step++; target(); }
    else if (Number.isFinite(data.x) && Number.isFinite(data.y) && data.x >= 0 && data.x < 1 && data.y >= 0 && data.y < 1)
      callbacks.onPoint(data.x * innerWidth,data.y * innerHeight);
    else callbacks.onLost();
  };
  worker.onerror = () => fail(Error('眼动模块已退出'));
  callbacks.signal.addEventListener('abort',stop,{once:true});
  if (callbacks.signal.aborted) { stop(); return {stop}; }
  worker.postMessage({module:bytes.buffer},[bytes.buffer]); watch();
  try { await video.play(); } catch (error) { stop(); throw error; }
  if (closed) return {stop};
  timer = setInterval(() => {
    if (closed || pending || video.readyState < 2 || step < targets.length && performance.now() < shown + 800) return;
    try {
      context.drawImage(video,0,0,64,48);
      const rgba = context.getImageData(0,0,64,48).data;
      const gray = new Uint8Array(64*48);
      for (let i=0; i<gray.length; i++) gray[i]=(rgba[4*i]*77+rgba[4*i+1]*150+rgba[4*i+2]*29)>>8;
      const calibration = step < targets.length ? {step:step+1,x:targets[step][0],y:targets[step][1]} : undefined;
      pending = true;
      worker.postMessage({frame:gray.buffer,target:calibration},[gray.buffer]); watch();
    } catch (error) { fail(error); }
  },75);
  return {stop,targetShown: value => { if (value === step+1) shown=performance.now(); }};
}
