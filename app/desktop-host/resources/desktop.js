// The computer's stand-in for the Android app. The page calls `window.Android` exactly as
// it does on the phone; here those calls go to the local server, and the server's events
// come back over one stream. Sound and microphone are this browser's.
(() => {
  window.reductionDesktopPaint = new Promise(resolve => {
    document.addEventListener('DOMContentLoaded', () => {
      requestAnimationFrame(() => requestAnimationFrame(() => post('/startup/painted','{}').then(() => resolve(), () => resolve())));
    },{once:true});
  });
  document.addEventListener('DOMContentLoaded', () => {
    import('./js/features/settings/desktop-phone-assistant.js').then(module=>module.start());
  });
  document.documentElement.classList.add('desktop-client');
  const post = (path, body, type, keepalive = false) => fetch(path, { method: 'POST', headers: { 'X-Reduction': '1', 'Content-Type': type || 'application/json' }, body, keepalive });

  // Chromium refuses a synchronous request while the page is being dismissed and throws, so a
  // call made from a pagehide handler (such as clearing the card pointer) is sent without waiting.
  let dismissing = false;
  window.addEventListener('pagehide', () => { dismissing = true; });
  window.addEventListener('pageshow', () => { dismissing = false; });
  function call(method, args) {
    if (dismissing) {
      post('/bridge/' + method, JSON.stringify(args), undefined, true).catch(() => {});
      return undefined;
    }
    const request = new XMLHttpRequest();
    request.open('POST', '/bridge/' + method, false);
    request.setRequestHeader('X-Reduction', '1');
    request.send(JSON.stringify(args));
    if (request.status === 400) throw new TypeError('桌面调用参数格式有误');
    if (request.status === 500) throw new Error('桌面操作未完成');
    if (request.status !== 200) return undefined;
    const result = JSON.parse(request.responseText).result;
    return result === null ? undefined : result;
  }

  // Sending a message must not hold the page while the host saves the turn and answers: the
  // user keeps typing and scrolling, and the same answer decides E07/E08 or E10/E11.
  // Render acknowledgements likewise wait for the host without blocking the page.
  const asynchronous = new Set(['submitText', 'submitVoice', 'submitPictures', 'retryMessage', 'acknowledgeChatRender', 'cleanupDataNow', 'dataUsage', 'detectModelEndpoint', 'modelAccounts']);
  async function requestAsync(method, args) {
    const response = await fetch('/bridge/' + method, { method: 'POST',
      headers: { 'X-Reduction': '1', 'Content-Type': 'application/json' }, body: JSON.stringify(args) });
    if (response.status === 400) throw new TypeError('桌面调用参数格式有误');
    if (response.status === 500) throw new Error('桌面操作未完成');
    if (response.status !== 200) return undefined;
    const result = JSON.parse(await response.text()).result;
    return result === null ? undefined : result;
  }

  const native = (fn, ...args) => {
    if (window.Native && typeof window.Native[fn] === 'function') window.Native[fn](...args);
  };

  // ── the window: its edges drag it to another size, and a button gives it the whole screen ─────
  // Only where the page is the pet's panel, which has no frame of its own; in a browser the browser has one.
  const host = window.chrome && window.chrome.webview;
  if (host) {
    window.addEventListener('DOMContentLoaded', () => {
      document.documentElement.classList.add('in-panel');
      import('./gaze/panel.js').then(module => module.bindPanelGaze(host));
      for (const edge of ['n', 's', 'e', 'w', 'ne', 'nw', 'se', 'sw']) {
        const grip = document.createElement('div');
        grip.className = 'window-grip grip-' + edge;
        grip.addEventListener('pointerdown', (event) => {
          if (event.button !== 0) return;
          event.preventDefault();
          host.postMessage('resize:' + edge);
        });
        document.body.appendChild(grip);
      }
      const button = document.createElement('button');
      button.className = 'icon-btn window-full';
      button.setAttribute('aria-label', '全屏');
      const draw = (full) => {
        button.title = full ? '退出全屏（Esc）' : '全屏（F11）';
        button.setAttribute('aria-label', full ? '退出全屏' : '全屏');
        button.innerHTML = full
          ? '<svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><path d="M9 4v5H4M15 4v5h5M9 20v-5H4M15 20v-5h5"/></svg>'
          : '<svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"><path d="M4 9V4h5M20 9V4h-5M4 15v5h5M20 15v5h-5"/></svg>';
        document.documentElement.classList.toggle('panel-full', full);
      };
      draw(false);
      /** @type {HTMLElement|null} */
      let pointerReturn = null;
      button.addEventListener('pointerdown', (event) => {
        if (event.button !== 0) return;
        const active = document.activeElement, area = document.querySelector('.app');
        pointerReturn = active && active !== button && active !== document.body && active !== document.documentElement && active !== area ? /** @type {HTMLElement} */ (active) : null;
      });
      button.addEventListener('click', (event) => {
        host.postMessage('fullscreen');
        if (event.detail === 0) return;
        const target = pointerReturn; pointerReturn = null;
        if (target && target.isConnected && typeof target.focus === 'function') { target.focus({preventScroll:true}); return; }
        const area = /** @type {HTMLElement|null} */ (document.querySelector('.app'));
        if (area && typeof area.focus === 'function') { if (!area.hasAttribute('tabindex')) area.tabIndex = -1; area.focus({preventScroll:true}); }
      });
      host.addEventListener('message', (event) => {
        const message = event.data;
        if (typeof message === 'string' && message.startsWith('review:')) {
          native('onOpenCard', message.slice('review:'.length));
        } else if (typeof message === 'string' && message.startsWith('reply:')) {
          window.dispatchEvent(new CustomEvent('reduction-open-reply', {detail:message.slice('reply:'.length)}));
        } else if (message === 'full' || message === 'card') {
          draw(message === 'full');
        }
      });
      const actions = document.querySelector('.header-actions') || document.querySelector('.topbar-right');
      if (actions) actions.insertBefore(button, actions.querySelector("#settingsBtn"));
    });
  }

  // ── sound: PCM pieces played one after another ──────────────────────────
  const RATE = 24000;
  let audio = null;
  let playUntil = 0;
  let sources = [];
  const playbackSessions = new Map();
  const sourceEnds = new Map();
  function playbackSession(session, playbackGeneration) {
    const key = String(playbackGeneration) + '/' + session;
    let value = playbackSessions.get(key);
    if (!value) {
      value = {session, playbackGeneration, sourceCount:0, endedCount:0, inputEnded:false, stopping:false, failed:false,
        sources:new Set(), observation:null, sending:false, acknowledged:false};
      playbackSessions.set(key,value);
    }
    return value;
  }
  function reportPlayback(value) {
    if (!value.observation && value.endedCount === value.sourceCount && (value.inputEnded || value.stopping || value.failed)) {
      value.observation = {session:value.session,playbackGeneration:value.playbackGeneration,kind:value.failed ? 'failed' : value.stopping ? 'stopped' : 'completed',
        sourceCount:value.sourceCount,endedCount:value.endedCount,
        observation:value.sourceCount ? 'audio_buffer_source_onended' : 'empty_audio_queue'};
    }
    if (!value.observation || !value.playbackGeneration || value.sending || value.acknowledged) return;
    value.sending = true;
    post('/audio-observed',JSON.stringify(value.observation)).then(response => { value.acknowledged = response.ok; })
      .catch(()=>{}).finally(()=>{value.sending=false;});
  }
  const context = () => {
    if (!audio) audio = new (window.AudioContext || window.webkitAudioContext)({ sampleRate: RATE });
    if (audio.state === 'suspended') audio.resume();
    return audio;
  };
  // Browsers let a page make sound only after the user has touched it.
  for (const type of ['pointerdown', 'keydown']) window.addEventListener(type, () => context(), { capture: true });

  function play(base64, session, playbackGeneration) {
    const observed = playbackSession(session, playbackGeneration);
    if (observed.inputEnded || observed.stopping || observed.observation) return;
    try {
    const bytes = Uint8Array.from(atob(base64), (c) => c.charCodeAt(0));
    const samples = new Int16Array(bytes.buffer, 0, bytes.length >> 1);
    if (!samples.length) return;
    const ctx = context();
    const buffer = ctx.createBuffer(1, samples.length, RATE);
    const channel = buffer.getChannelData(0);
    for (let i = 0; i < samples.length; i++) channel[i] = samples[i] / 32768;
    const source = ctx.createBufferSource();
    source.buffer = buffer;
    source.connect(ctx.destination);
    const at = Math.max(ctx.currentTime + 0.03, playUntil);
    source.onended = () => {
      if (!observed.sources.delete(source)) return;
      observed.endedCount++;
      sourceEnds.delete(source);
      sources = sources.filter((item) => item !== source);
      reportPlayback(observed);
    };
    source.start(at);
    observed.sourceCount++; observed.sources.add(source);
    sourceEnds.set(source, at + buffer.duration);
    playUntil = at + buffer.duration;
    sources.push(source);
    } catch (error) {
      observed.failed = true;
      reportPlayback(observed);
      throw error;
    }
  }

  function stopSound(session, playbackGeneration) {
    const affected = session === undefined ? [...playbackSessions.values()].filter(value=>!value.observation) : [playbackSession(session,playbackGeneration)];
    for (const value of affected) {
      if (value.observation) continue;
      value.stopping = true;
      for (const source of value.sources) { try { source.stop(); } catch (_) {} }
      reportPlayback(value);
    }
    playUntil = [...playbackSessions.values()].filter(value=>!value.stopping).flatMap(value=>[...value.sources])
      .reduce((latest,source)=>Math.max(latest,sourceEnds.get(source)||0),0);
  }

  /** Existing timing callback; diagnostic completion is separately based on actual source.onended. */
  function whenPlayed(session, playbackGeneration) {
    const observed = playbackSession(session,playbackGeneration);
    observed.inputEnded = true;
    reportPlayback(observed);
    const wait = audio ? Math.max(0, playUntil - audio.currentTime) : 0;
    setTimeout(() => post('/audio-done?session=' + session, '{}'), wait * 1000 + 60);
  }

  /**
   * @typedef {Object} CaptureTake
   * @property {any} id
   * @property {any} owner
   * @property {boolean} ready
   * @property {string|null} source
   * @property {MediaStream|null} stream
   * @property {AudioContext|null} ctx
   * @property {Float32Array[]} chunks
   * @property {boolean} cancelled
   * @property {boolean} [realtime]
   * @property {Promise<void>} [release]
   * @property {boolean} [submitting]
   */

  // ── capture/v2: one leased coordinator for native and browser microphones ──
  /** @type {CaptureTake|null} */
  let recording = null;
  let captureOwner = null, ownerPromise = null, renewal = null, renewing = false;
  let realtimeModel = null, realtimeOwner = null, changingVoice = false;
  const realtimeSession = (lease,action,extra={}) => captureRequest('/capture/v2/realtime/session',
    {ownerId:lease.ownerId,epoch:lease.epoch,token:lease.token,action,...extra});

  document.addEventListener('DOMContentLoaded',async () => {
    const picker = /** @type {HTMLSelectElement} */ (document.getElementById('voiceModelPicker'));
    if (!picker) return;
    const {models=[]} = await captureRequest('/capture/v2/realtime/models',{}).catch(() => ({}));
    if (!models.length) return;
    picker.add(new Option('普通语音',''));
    models.forEach((model,index) => picker.add(new Option(model.label,String(index))));
    picker.hidden = false;
    let previous = '';
    picker.addEventListener('change',async () => {
      if (recording || changingVoice) { picker.value = previous; return; }
      picker.disabled = changingVoice = true;
      const next = picker.value === '' ? null : models[Number(picker.value)];
      try {
        if (next) {
          const lease = await captureConnect();
          try { await realtimeSession(lease,'select',next); }
          catch (error) {
            if (error.captureCode !== 'RealtimeCredentialRequired') throw error;
            throw Error('请先在设置中保存实时语音的 OpenAI 凭据');
          }
          const until = performance.now()+10000;
          let state = await realtimeSession(lease,'status');
          while (!state.ready && !state.failed && performance.now()<until) {
            await new Promise(resolve=>setTimeout(resolve,150));
            state = await realtimeSession(lease,'status');
          }
          if (!state.ready) {
            await realtimeSession(lease,'close');
            throw Error('连接实时语音服务失败，请检查模型和密钥');
          }
          realtimeOwner = lease;
        }
        realtimeModel = next;
        document.documentElement.dataset.realtimeVoice = String(!!next);
        previous = picker.value;
      } catch (error) {
        picker.value = previous;
        native('onVoiceError',error.message);
      } finally {
        if (!realtimeOwner && captureOwner) closeCaptureOwner(captureOwner);
        picker.disabled = changingVoice = false;
      }
    });
  });
  const captureMessage = code => ({ Busy:'已有录音正在进行', NotConfigured:'语音录入需要配置语音 API Key',
    OpenFailed:'无法打开麦克风，请检查连接或更换输入设备', MicrophoneDisconnected:'所选麦克风未连接，请重新连接或更换输入设备',
    EmptyAudio:'没有录到声音', Cancelled:'录音已取消', NotReady:'麦克风还没准备好，请再试一次',
    SpeakerBusy:'扬声器没能停下，请稍后再试', ResourceReleaseFailed:'麦克风没能释放，请再试一次',
    ResourceReleaseUnconfirmed:'麦克风还没能释放，请稍后再试', OwnerExpired:'录音连接已过期，请重新录音' }[code] || code || '录音服务未响应');
  async function captureRequest(path, body, options = {}) {
    const controller = new AbortController(), timeout = setTimeout(() => controller.abort(), 1500);
    try {
      const response = await fetch(path, {method:options.method || 'POST', signal:controller.signal,
        headers:{'X-Reduction':'1','Content-Type':options.audio ? 'audio/wav' : 'application/json', ...(options.headers || {})},
        body:options.audio ? body : JSON.stringify(body), keepalive:!!options.keepalive});
      const value = await response.json();
      if (!response.ok) throw Object.assign(Error(captureMessage(value.error)), {captureCode:value.error});
      return value;
    } finally { clearTimeout(timeout); }
  }
  function captureCommand(action, take, fields = {}, lease = take?.owner || captureOwner, keepalive = false) {
    if (!lease) return Promise.reject(Error('录音连接未建立'));
    const body = {ownerId:lease.ownerId,epoch:lease.epoch,token:lease.token,commandId:crypto.randomUUID(),
      sequence:++lease.sequence,action,...(take ? {captureId:take.id} : {}),...fields};
    const send = () => captureRequest('/capture/v2/commands',body,{keepalive});
    return send().catch(error => { if (error.captureCode) throw error; return send(); });
  }
  async function captureConnect() {
    if (captureOwner) return captureOwner;
    if (ownerPromise) return ownerPromise;
    ownerPromise = captureRequest('/capture/v2/owners',{protocol:2,ownerId:crypto.randomUUID(),kind:'Page'})
      .then(value => {
        const lease = captureOwner = {...value,sequence:0};
        clearInterval(renewal);
        renewal = setInterval(async () => {
          if (renewing || captureOwner !== lease) return;
          renewing = true;
          try {
            const state = await captureRequest('/capture/v2/owners/'+lease.ownerId+'/renew',{epoch:lease.epoch,token:lease.token});
            const take = recording;
            const current = take && state.captures.find(item => item.id === take.id);
            if (take && current?.decision === 'Discarded') {
              take.cancelled = true;
              await releaseBrowser(take);
              if (recording === take) recording = null;
              native('onAsrResult',take.id,false,captureMessage(current.reason));
              closeCaptureOwner(lease);
            }
          } catch (error) {
            if (captureOwner === lease) { captureOwner = null; clearInterval(renewal); }
            const take = recording;
            if (take && take.owner === lease) {
              take.cancelled = true;
              await releaseBrowser(take);
              if (recording === take) recording = null;
              native('onAsrResult',take.id,false,error.message);
            }
            closeCaptureOwner(lease);
          } finally { renewing = false; }
        },1000);
        return lease;
      }).finally(() => { ownerPromise = null; });
    return ownerPromise;
  }
  function closeCaptureOwner(lease, keepalive = false) {
    if (!lease) return;
    if (!keepalive && realtimeOwner === lease) return;
    if (recording && !recording.cancelled && (!recording.owner || recording.owner === lease)) return;
    if (captureOwner === lease) { captureOwner = null; clearInterval(renewal); }
    captureCommand('CloseOwner',null,{},lease,keepalive).catch(() => {});
  }
  async function releaseBrowser(take) {
    if (!take) return;
    if (!take.release) take.release = (async () => {
      take.stream?.getTracks().forEach(track => track.stop());
      if (take.stream?.getTracks().some(track => track.readyState !== 'ended')) throw Error('麦克风资源未能释放');
      if (take.ctx && take.ctx.state !== 'closed') await take.ctx.close();
    })();
    await take.release;
  }
  async function captureState(take) {
    const result = await captureRequest('/capture/v2/owners/'+take.owner.ownerId+'/renew',
      {epoch:take.owner.epoch,token:take.owner.token});
    return result.captures.find(item => item.id === take.id);
  }
  async function beginCapture(id) {
    if (changingVoice) { native('onAsrResult',id,false,'正在切换语音模型'); return; }
    if (recording) { native('onAsrResult',id,false,'已有录音正在进行'); return; }
    /** @type {CaptureTake} */
    const take = recording = {id,owner:null,ready:false,source:null,stream:null,ctx:null,chunks:[],cancelled:false};
    try {
      take.owner = await captureConnect();
      if (take.cancelled) { closeCaptureOwner(take.owner); return; }
      if (!realtimeModel && realtimeOwner) {
        await realtimeSession(realtimeOwner,'close');
        realtimeOwner = null;
      }
      take.realtime = !!realtimeModel;
      if (take.realtime) {
        if (realtimeOwner !== take.owner) throw Error('实时会话已断开，请重新选择模型');
        let ready = (await realtimeSession(take.owner,'status')).ready;
        if (!ready) await realtimeSession(take.owner,'interrupt');
        const deadline = performance.now()+10000;
        while (!ready && !take.cancelled && performance.now()<deadline) {
          await new Promise(resolve=>setTimeout(resolve,100));
          ready = (await realtimeSession(take.owner,'status')).ready;
        }
        if (take.cancelled) return;
        if (!ready) throw Error('实时模型尚未就绪，请检查服务配置');
      }
      take.source = take.owner.sources.includes('HostMicrophone') ? 'HostMicrophone' : 'BrowserStream';
      await captureCommand('Begin',take,{source:take.source,purpose:take.realtime ? 'Realtime' : 'Chat'});
      if (take.cancelled) { await captureCommand('Discard',take); return; }
      if (take.source === 'BrowserStream') {
        const stream = await navigator.mediaDevices.getUserMedia({audio:{channelCount:1,echoCancellation:true,noiseSuppression:true}});
        if (recording !== take || take.cancelled) { stream.getTracks().forEach(track => track.stop()); return; }
        take.stream = stream;
        const ctx = take.ctx = new AudioContext();
        const source = ctx.createMediaStreamSource(stream), tap = ctx.createScriptProcessor(4096,1,1);
        tap.onaudioprocess = event => take.chunks.push(new Float32Array(event.inputBuffer.getChannelData(0)));
        source.connect(tap); tap.connect(ctx.destination);
      } else {
        const until = performance.now()+5000;
        while (performance.now()<until && !take.cancelled) {
          const value = await captureState(take);
          if (value?.state === 'Recording') break;
          if (value?.decision === 'Discarded' || value?.state === 'ReleaseFailed') throw Error(captureMessage(value.reason || value.error));
          await new Promise(resolve => setTimeout(resolve,100));
        }
        if (!take.cancelled && (await captureState(take))?.state !== 'Recording') throw Error('麦克风准备超时');
      }
      if (recording !== take || take.cancelled) { await releaseBrowser(take); return; }
      take.ready = true;
      native('onRecordingStart',id);
    } catch (error) {
      await discardCapture(id);
      native('onAsrResult',id,false,error.message);
    }
  }
  async function discardCapture(id, keepalive = false) {
    const take = recording;
    if (!take || take.id !== id) return;
    take.cancelled = true;
    await releaseBrowser(take);
    if (recording === take) recording = null;
    if (take.owner) {
      try {
        const response = await captureCommand('Discard',take,{},take.owner,keepalive);
        let current = response.capture;
        const until = performance.now()+3000;
        while (!keepalive && current?.state !== 'Released' && performance.now()<until) {
          if (current?.state === 'ReleaseFailed') break;
          await new Promise(resolve => setTimeout(resolve,100)); current = await captureState(take);
        }
        native('onCaptureDiscarded',id,current?.state === 'Released' ? 'Cancelled' : 'Unconfirmed');
      }
      catch (error) { native('onCaptureDiscarded',id,error.captureCode === 'AlreadySubmitted' ? 'AlreadySubmitted' : 'Unconfirmed'); }
      finally { closeCaptureOwner(take.owner,keepalive); }
    } else {
      native('onCaptureDiscarded',id,'Cancelled');
    }
  }
  async function submitCapture(id) {
    const take = recording;
    if (!take || take.id !== id || take.submitting) return;
    take.submitting = true;
    if (!take.ready) { await discardCapture(id); native('onAsrResult',id,false,'麦克风还没准备好，请再试一次'); return; }
    try {
      await releaseBrowser(take);
      if (take.cancelled) return;
      let response = await captureCommand('PrepareSend',take,{resourceStopped:true});
      let current = response.capture;
      const until = performance.now()+4000;
      while (current?.state !== 'Released' && performance.now()<until && !take.cancelled) {
        if (current?.state === 'ReleaseFailed') throw Error('录音资源未能释放');
        await new Promise(resolve => setTimeout(resolve,100)); current = await captureState(take);
      }
      if (take.cancelled) return;
      if (current?.state !== 'Released' || current.decision !== 'Undecided') throw Error(captureMessage(current?.reason || '录音未能结束'));
      if (take.source === 'BrowserStream') {
        const wav = browserWav(take);
        await captureRequest('/capture/v2/audio/'+current.ticket,wav,{method:'PUT',audio:true,
          headers:{'X-Capture-Owner':take.owner.ownerId,'X-Capture-Epoch':take.owner.epoch,'X-Capture-Token':take.owner.token}});
      }
      if (take.cancelled) return;
      await captureCommand('CommitSend',take);
      if (take.realtime) native('onStatus',id,'等待语音回答');
      if (recording === take) recording = null;
      closeCaptureOwner(take.owner);
    } catch (error) { await discardCapture(id); native('onAsrResult',id,false,error.message); }
  }

  function browserWav(done) {
    const rate = done.ctx.sampleRate;
    const length = done.chunks.reduce((sum, chunk) => sum + chunk.length, 0);
    const all = new Float32Array(length);
    let at = 0;
    for (const chunk of done.chunks) { all.set(chunk, at); at += chunk.length; }
    return wav16k(all, rate);
  }

  /** Mono 16 kHz 16-bit WAV, which is what speech recognition is given on the phone too. */
  function wav16k(samples, rate) {
    const count = Math.floor(samples.length * 16000 / rate);
    const view = new DataView(new ArrayBuffer(44 + count * 2));
    const text = (offset, value) => { for (let i = 0; i < value.length; i++) view.setUint8(offset + i, value.charCodeAt(i)); };
    text(0, 'RIFF'); view.setUint32(4, 36 + count * 2, true); text(8, 'WAVE'); text(12, 'fmt ');
    view.setUint32(16, 16, true); view.setUint16(20, 1, true); view.setUint16(22, 1, true);
    view.setUint32(24, 16000, true); view.setUint32(28, 32000, true); view.setUint16(32, 2, true); view.setUint16(34, 16, true);
    text(36, 'data'); view.setUint32(40, count * 2, true);
    const step = rate / 16000;
    for (let i = 0; i < count; i++) {
      // Average the source samples that fall into this one: a plain low-pass, enough for speech.
      const from = Math.floor(i * step);
      const to = Math.max(from + 1, Math.floor((i + 1) * step));
      let sum = 0;
      for (let j = from; j < to; j++) sum += samples[j] || 0;
      view.setInt16(44 + i * 2, Math.max(-1, Math.min(1, sum / (to - from))) * 32767, true);
    }
    return view.buffer;
  }

  // ── what this browser does itself, instead of asking the server ─────────
  // When the computer has its own loudspeakers and microphone in hand, they are the server's business.
  const browserPlayback = call('nativeAudio', []) !== true;
  window.addEventListener('pagehide', () => {
    if (recording) discardCapture(recording.id, true); else closeCaptureOwner(captureOwner,true);
  });
  document.addEventListener('visibilitychange', () => {
    if (document.hidden && recording) discardCapture(recording.id,true);
  });
  const here = {
    beginCapture: (id) => { beginCapture(id); },
    submitCapture: (id) => { submitCapture(id); },
    discardCapture: (id) => { discardCapture(id); },
    ...(browserPlayback ? {
      requestMicPermission: () => { setTimeout(() => native('onMicPermission', !!(navigator.mediaDevices && navigator.mediaDevices.getUserMedia)), 0); },
      stopSpeaking: () => { stopSound(); call('stopSpeaking', []); }
    } : {}),
    copyText: (text) => { if (navigator.clipboard) navigator.clipboard.writeText(text); },
    vibrate: (_ms) => {},
    requestBluetoothPermission: () => {},
    shareDiagnostics: () => {},
    checkUpdate: () => {},
    installUpdate: () => {},
    pcConnect: () => {},
    voiceFinish: () => {},
    voiceCancel: () => {}
  };

  window.Android = new Proxy({}, { get: (_, method) => here[method] || ((...args) => typeof method === 'string' && asynchronous.has(method) ? requestAsync(method, args) : call(method, args)) });

  // ── one non-blocking confirmation box; the pending list can answer the same item ──
  const approvalDialogs = new Map();
  function closeApproval(id) {
    const dialog = approvalDialogs.get(id);
    if (!dialog) return;
    approvalDialogs.delete(id);
    try { dialog.close?.(); } catch (_) {}
    dialog.remove?.();
  }
  function showApproval(event) {
    closeApproval(event.id);
    const dialog = document.createElement('dialog');
    dialog.className = 'approval-dialog';
    dialog.dataset.approvalId = event.id;
    dialog.setAttribute('aria-modal', 'true');
    const title = document.createElement('h2');
    title.textContent = event.title;
    const message = document.createElement('pre');
    message.className = 'approval-message';
    message.textContent = event.message;
    const status = document.createElement('p');
    status.className = 'approval-status';
    status.setAttribute('role', 'status');
    const actions = document.createElement('div');
    actions.className = 'approval-actions';
    const allow = document.createElement('button');
    allow.type = 'button'; allow.className = 'approval-allow'; allow.textContent = '同意';
    const deny = document.createElement('button');
    deny.type = 'button'; deny.className = 'approval-deny'; deny.textContent = '拒绝';
    actions.append(allow, deny);
    dialog.append(title, message, status, actions);
    document.body.append(dialog);
    approvalDialogs.set(event.id, dialog);
    if (typeof dialog.show === 'function') dialog.show();
    const answer = async allowed => {
      allow.disabled = true; deny.disabled = true;
      try {
        const response = await post('/approve', JSON.stringify({id: event.id, allowed}));
        const result = await response.json().catch(() => ({}));
        if (!response.ok) {
          status.textContent = result.error || '处理失败';
          allow.disabled = false; deny.disabled = false;
          return;
        }
        if (result.outcome === 'handled') {
          status.textContent = '已处理';
          return;
        }
        closeApproval(event.id);
      } catch (_) {
        status.textContent = '处理失败';
        allow.disabled = false; deny.disabled = false;
      }
    };
    allow.addEventListener('click', () => answer(true));
    deny.addEventListener('click', () => answer(false));
  }

  // ── what the server tells this page ─────────────────────────────────────
  function listen({decodeDesktopSignal, decodeDesktopNative}) {
    let socket = null;
    let generation = 0;
    let epoch = '';
    let sequence = 0;
    let phase = 'waiting';
    let retryTimer = null;
    let retryDelay = 250;
    let restored = false;
    let hidden = false;
    window.ReductionDesktopStream = Object.freeze({
      get state() { return {phase, generation, epoch, sequence}; }
    });

    // Embedders may run this script without a full browser globals set.
    function cardOnlyPage() {
      const search = typeof location === 'undefined' ? '' : String(location.search || '');
      return /[?&]view=card(?:&|$)/.test(search);
    }
    function connect() {
      // A card deep link reads one card; it never subscribes to the conversation stream.
      if (cardOnlyPage()) return;
      if (socket || hidden || !window.ReductionChatStream || !window.Native) return;
      clearTimeout(retryTimer);
      retryTimer = null;
      const currentGeneration = ++generation;
      const events = socket = new EventSource('/events');
      let snapshotSeen = false;
      if (phase !== 'disconnected') phase = 'waiting';
      const current = () => socket === events && generation === currentGeneration;
      function resync() {
        if (!current()) return;
        socket = null;
        generation++;
        events.close();
        phase = 'disconnected';
        try { window.ReductionChatStream.disconnected(); }
        catch (error) { console.warn('Chat disconnect display failed', error); }
        window.dispatchEvent(new Event('reduction-desktop-disconnected'));
        retryTimer = setTimeout(connect, retryDelay);
        retryDelay = Math.min(4000, retryDelay * 2);
      }
      events.onopen = () => {
        if (!current()) return;
        for (const value of playbackSessions.values()) reportPlayback(value);
      };
      events.onmessage = (message) => {
        if (!current()) return;
        try {
          const wire = JSON.parse(message.data);
          if (Object.hasOwn(wire, 'fn')) {
            const event = decodeDesktopNative(wire, 'desktop event');
            if (!snapshotSeen || event.epoch !== epoch) return resync();
            if (event.sequence <= sequence) return;
            if (event.sequence !== sequence + 1) return resync();
            window.ReductionChatStream.applyEvent(event);
            sequence = event.sequence;
            return;
          }
          let event;
          try { event = decodeDesktopSignal(wire); }
          catch (error) {
            if (wire.signal !== 'gazeSelection') throw error;
            // A binding the panel cannot verify must release its provider immediately.
            event = {signal:'gazeSelection', id:'', epoch:''};
          }
          if (event.signal === 'chatSnapshot') {
            if (snapshotSeen) {
              if (event.epoch === epoch && event.sequence <= sequence) return;
              return resync();
            }
            if (event.epoch === epoch && event.sequence < sequence) return resync();
            window.ReductionChatStream.applySnapshot(event);
            epoch = event.epoch;
            sequence = event.sequence;
            snapshotSeen = true;
            phase = 'live';
            retryDelay = 250;
            if (restored) {
              native('onCardsChanged', '');
              window.dispatchEvent(new Event('reduction-desktop-reconnected'));
            }
            restored = true;
            return;
          }
          if (!snapshotSeen) return resync();
          if (event.signal === 'audio') play(event.pcm,event.session,event.playbackGeneration);
          else if (event.signal === 'audioEnd') whenPlayed(event.session,event.playbackGeneration);
          else if (event.signal === 'audioStop') stopSound(event.session,event.playbackGeneration);
          else if (event.signal === 'gazeSelection') {
            window.dispatchEvent(new CustomEvent('reduction-gaze-selection', {detail:{id:event.id,epoch:event.epoch}}));
          } else if (event.signal === 'approval') {
            showApproval(event);
          } else if (event.signal === 'approvalResolved') {
            closeApproval(event.id);
          }
        } catch (error) {
          console.warn('Chat event stream requires a fresh snapshot', error);
          resync();
        }
      };
      events.onerror = resync;
    }
    window.addEventListener('reduction-chat-ready', connect);
    window.addEventListener('pagehide', () => {
      hidden = true;
      generation++;
      clearTimeout(retryTimer);
      socket?.close();
      socket = null;
      phase = 'disconnected';
    });
    window.addEventListener('pageshow', () => { hidden = false; connect(); });
    connect();
  }
  import('./js/core/host-payload.js').then(listen);
})();

document.addEventListener('DOMContentLoaded', () => {
  const app = /** @type {HTMLElement} */ (document.querySelector('.app'));
  const tasks = /** @type {HTMLElement} */ (document.getElementById('runProgress'));
  const stream = /** @type {HTMLElement} */ (document.getElementById('streamPage'));

  function boundary(axis, pane, apply, label) {
    const vertical = axis === 'columns';
    const key = 'reduction.split.' + axis;
    const zone = document.createElement('div');
    zone.className = 'split-boundary ' + axis;
    zone.setAttribute('role', 'separator');
    zone.setAttribute('aria-label', label);
    zone.setAttribute('aria-orientation', vertical ? 'vertical' : 'horizontal');
    zone.setAttribute('aria-valuemin', '15');
    zone.setAttribute('aria-valuemax', '85');
    zone.tabIndex = 0;

    const size = () => vertical ? app.clientWidth : pane.parentElement.clientHeight;
    const current = () => 100 * (vertical ? pane.offsetWidth : pane.offsetHeight) / size();
    function set(value, save) {
      const percent = Math.max(15, Math.min(85, value));
      apply(percent);
      zone.setAttribute('aria-valuenow', String(Math.round(percent)));
      if (save) localStorage.setItem(key, String(percent));
    }
    const saved = Number(localStorage.getItem(key));
    if (saved >= 15 && saved <= 85) set(saved, false);
    zone.onfocus = () => zone.setAttribute('aria-valuenow', String(Math.round(current())));
    let origin, initial;
    zone.onpointerdown = event => {
      if (event.button !== 0 || !event.isPrimary) return;
      event.preventDefault();
      origin = vertical ? event.clientX : event.clientY;
      initial = current();
      zone.setPointerCapture(event.pointerId);
      app.classList.add('resizing-panes');
    };
    zone.onpointermove = event => {
      if (!zone.hasPointerCapture(event.pointerId)) return;
      const position = vertical ? event.clientX : event.clientY;
      set(initial + (position - origin) * 100 / size(), true);
    };
    zone.onlostpointercapture = () => app.classList.remove('resizing-panes');
    zone.onkeydown = event => {
      const [less, more] = vertical ? ['ArrowLeft', 'ArrowRight'] : ['ArrowUp', 'ArrowDown'];
      if (event.key !== less && event.key !== more) return;
      event.preventDefault();
      event.stopPropagation();
      set(current() + (event.key === more ? 2 : -2), true);
    };
    return zone;
  }

  app.append(boundary('columns', stream, n => {
    app.style.setProperty('--stream-share', n + 'fr');
    app.style.setProperty('--card-share', (100 - n) + 'fr');
  }, '调整对话和卡片宽度'));
  for (const page of document.querySelectorAll('#cardsPage, #cardPage')) {
    const row = boundary('rows', tasks, n => app.style.setProperty('--tasks-height', n + '%'), '调整任务和卡片高度');
    if (tasks.parentElement === page) tasks.after(row);
    else page.prepend(row);
  }
});
