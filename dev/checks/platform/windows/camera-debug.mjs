import {repositoryRoot} from '../../support/repository.cjs';
import {currentAssets} from '../../support/browser/read-asset.mjs';
import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import {once} from 'node:events';
import {existsSync, readFileSync} from 'node:fs';
import {createServer} from 'node:http';
import {createRequire} from 'node:module';
import {join} from 'node:path';
import {fileURLToPath} from 'node:url';

const repo = process.env.REDUCTION_TEST_REPO || repositoryRoot(import.meta.url);
const require = createRequire(join(repo, 'dev/checks/package.json'));
const puppeteer = require('puppeteer-core');
const executablePath = [process.env.REDUCTION_TEST_BROWSER, process.env.CHROME_PATH, process.env.CHROME,
  'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe', '/usr/bin/google-chrome', '/usr/bin/chromium']
  .find(path => path && existsSync(path));
assert(executablePath, 'Set CHROME_PATH to a Chromium executable.');
const assets = await currentAssets();
const catalog = JSON.parse(assets.get('plugins/device-catalog.json').toString('utf8'));
let selectedProvider = null;

const pageFixture = `<!doctype html><html lang="zh-CN" class="desktop-client">
<meta charset="utf-8">
<link rel="stylesheet" href="/css/settings-pages.css">
<link rel="stylesheet" href="/desktop.css">
<style>.hidden,[hidden]{display:none}</style>
<button id="settingsBtn">设置</button>
<section id="settingsSheet" class="hidden">
  <button id="closeSettings">关闭</button>
  <div class="sheet-body"><section id="skinPlugin"></section></div>
</section>
<script>
document.getElementById('settingsBtn').onclick = () => document.getElementById('settingsSheet').classList.remove('hidden');
document.getElementById('closeSettings').onclick = () => document.getElementById('settingsSheet').classList.add('hidden');
</script>
<script type="module" src="/js/features/settings/settings-pages.js"></script>
<script type="module">
import {bindPanelGaze} from '/gaze/panel.js';
if (window.chrome?.webview) bindPanelGaze(window.chrome.webview);
</script>`;

const server = createServer(async (request, response) => {
  const pathname = new URL(request.url, 'http://localhost').pathname;
  if (pathname === '/') return response.writeHead(200, {'Content-Type':'text/html; charset=utf-8'}).end(pageFixture);
  if (pathname === '/chief/tool-plugins') {
    let body = '';
    for await (const chunk of request) body += chunk;
    const {id, enabled} = JSON.parse(body || '{}');
    if (id && enabled) selectedProvider = id;
    else if (id === selectedProvider) selectedProvider = null;
    const plugins = catalog.map(plugin => ({...plugin, kind:'device', enabled:selectedProvider === plugin.id}));
    return response.writeHead(200, {'Content-Type':'application/json'}).end(JSON.stringify({plugins}));
  }
  const stylesheet = pathname === '/css/settings-pages.css' || pathname === '/desktop.css';
  if ((!stylesheet && !/^\/(?:js|gaze|plugins\/card)\/[\w./-]+\.js$/.test(pathname)) || pathname.includes('..')) {
    return response.writeHead(404).end();
  }
  const type = stylesheet ? 'text/css; charset=utf-8' : 'text/javascript; charset=utf-8';
  if (pathname.startsWith('/gaze/') || pathname === '/desktop.css') {
    const source = join(repo, 'app/desktop-host/resources', pathname);
    if (!existsSync(source)) return response.writeHead(404).end();
    return response.writeHead(200, {'Content-Type':type}).end(readFileSync(source));
  }
  const bytes = assets.get(pathname.replace(/^\/+/, ''));
  if (!bytes) return response.writeHead(404).end();
  response.writeHead(200, {'Content-Type':type}).end(bytes);
});
server.listen(0, '127.0.0.1');
await once(server, 'listening');

let browser;
try {
  browser = await puppeteer.launch({executablePath, headless:true, pipe:true, args:[
    '--no-sandbox', '--use-fake-ui-for-media-stream', '--use-fake-device-for-media-stream',
    '--autoplay-policy=no-user-gesture-required',
  ]});
  const page = await browser.newPage();
  page.setDefaultTimeout(8000);
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  await page.evaluateOnNewDocument(() => {
    const host = new EventTarget();
    const fixture = window.cameraFixture = {requests:[], tracks:[], next:null, release:null, commands:[], autoAck:false};
    fixture.send = data => host.dispatchEvent(new MessageEvent('message', {data:{type:'gaze',...data}}));
    host.postMessage = message => {
      if (typeof message !== 'string' || !message.startsWith('gaze:')) return;
      const [, action, first, second] = message.split(':', 4);
      fixture.commands.push([action, first, action === 'frame' ? second?.length : second]);
      if (action === 'frame' && fixture.retainFrame) {
        fixture.firstPng = second;
        fixture.retainFrame = false;
      }
      if (action === 'test' && first === 'close') {
        fixture.testClosedWithCamera = fixture.tracks.some(track => track.readyState === 'live');
      }
      queueMicrotask(() => {
        if (action === 'panel') fixture.send({kind:'visibility',visible:true,
          testWindowTokens: !new URL(location.href).searchParams.has('legacy')});
        else if (action === 'start') {
          fixture.token = second;
          fixture.send({token:second,kind:'ready'});
          fixture.send({token:second,kind:'calibration',x:0.5,y:0.5,step:1,total:9});
        } else if (action === 'stop') fixture.send({token:first,kind:'stopped'});
        else if (action === 'frame' && fixture.autoAck) fixture.send({token:first,kind:'frame-ack'});
        else if (action === 'test') {
          const reply = {kind:'test-window',open:first === 'open',token:second};
          if (fixture.heldWindowReplies) fixture.heldWindowReplies.push(reply);
          else fixture.send(reply);
        }
      });
    };
    window.chrome ??= {};
    window.chrome.webview = host;
    const getCamera = navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices);
    navigator.mediaDevices.enumerateDevices = async () => [
      {kind:'audioinput', deviceId:'test-mic', label:'测试麦克风'},
      {kind:'videoinput', deviceId:'test-camera-a', label:'测试摄像头 A'},
      {kind:'videoinput', deviceId:'test-camera-b', label:'测试摄像头 B'},
    ];
    navigator.mediaDevices.getUserMedia = async constraints => {
      fixture.requests.push(constraints);
      const next = fixture.next;
      fixture.next = null;
      if (next === 'deny') throw new DOMException('Fake permission denial', 'NotAllowedError');
      if (next === 'pattern') {
        // A stationary, incompressible source exercises the full-size panel transport.
        const canvas = document.createElement('canvas');
        canvas.width = 1920;
        canvas.height = 1080;
        const context = canvas.getContext('2d');
        const pattern = context.createImageData(canvas.width, canvas.height);
        let seed = 127;
        for (let i = 0; i < pattern.data.length; i += 4) {
          seed ^= seed << 13;
          seed ^= seed >>> 17;
          seed ^= seed << 5;
          pattern.data[i] = seed & 255;
          pattern.data[i + 1] = (seed >>> 8) & 255;
          pattern.data[i + 2] = (seed >>> 16) & 255;
          pattern.data[i + 3] = 255;
        }
        context.putImageData(pattern, 0, 0);
        const stream = canvas.captureStream(15);
        const [track] = stream.getVideoTracks();
        const timer = setInterval(() => {
          if (track.readyState === 'ended') clearInterval(timer);
          else context.putImageData(pattern, 0, 0);
        }, 65);
        fixture.tracks.push(track);
        fixture.retainFrame = true;
        const encode = HTMLCanvasElement.prototype.toBlob;
        HTMLCanvasElement.prototype.toBlob = function (...args) {
          // Snapshot the exact browser-decoded frame supplied to the encoder.
          fixture.firstPixels = this.getContext('2d').getImageData(0, 0, this.width, this.height);
          HTMLCanvasElement.prototype.toBlob = encode;
          return encode.apply(this, args);
        };
        return stream;
      }
      const video = typeof constraints.video === 'object' ? {...constraints.video} : constraints.video;
      if (typeof video === 'object') delete video.deviceId;
      const stream = await getCamera({...constraints, video});
      fixture.tracks.push(...stream.getTracks());
      if (next === 'hold') await new Promise(resolve => { fixture.release = resolve; });
      return stream;
    };
  });
  const address = `http://127.0.0.1:${server.address().port}/`;
  const legacyHost = process.argv.includes('--legacy-fullscreen');
  await page.goto(legacyHost ? address + '?legacy' : address);
  await page.click('#settingsBtn');
  await page.waitForSelector('#settingsSheet [role=tab]', {visible:true});

  const tab = await page.$$eval('[role=tab]', buttons => buttons.find(node => {
    const panel = document.getElementById(node.getAttribute('aria-controls'));
    return panel?.querySelector('[data-gaze-preview-start]');
  })?.id);
  assert(tab, 'Expected the Camera Debug tab in the desktop pet');
  const previewStart = '[data-gaze-preview-start]';
  const previewStop = '[data-gaze-preview-stop]';
  const cameraDevice = '[data-gaze-device]';
  const video = '[data-gaze-video]';
  const status = '[data-gaze-preview-status]';
  const showResult = '[data-gaze-show-result]';
  const openCameraTab = async () => {
    await page.click('#' + tab);
    await page.waitForSelector(previewStart, {visible:true});
  };
  const waitForPreview = () => page.waitForFunction(selector => {
    const preview = document.querySelector(selector);
    return preview?.videoWidth > 0 && preview.srcObject?.getVideoTracks()[0]?.readyState === 'live';
  }, {}, video);
  const waitForRelease = () => page.waitForFunction(selector => {
    return window.cameraFixture.tracks.every(track => track.readyState === 'ended') &&
      !document.querySelector(selector)?.srcObject;
  }, {}, video);
  const requestCount = () => page.evaluate(() => window.cameraFixture.requests.length);
  const waitForHiddenResult = () => page.waitForFunction(() => window.cameraFixture.commands
    .findLast(([action]) => action === 'results')?.[1] === 'hide');
  const nextRequest = mode => page.evaluate(value => { window.cameraFixture.next = value; }, mode);
  const waitForResult = (state, x = null, y = null, id = 'eyetrax') => page.waitForFunction((expected, nextX, nextY, id) => {
    const result = window.cameraFixture.commands.findLast(([action]) => action === 'results');
    if (result?.[1] !== 'show') return false;
    const [plugin, state, x, y] = result[2].split('|');
    if (plugin !== id || state !== expected) return false;
    return nextX === null ? x === '' && y === '' :
      x !== '' && y !== '' && Math.abs(Number(x) - nextX) < .001 && Math.abs(Number(y) - nextY) < .001;
  }, {}, state, x, y, id);
  const sendGaze = (kind, x, y) => page.evaluate((sample) => {
    const {send,token} = window.cameraFixture;
    send({token,...sample});
  }, {kind,x,y});
  const closePinnedResults = () => page.evaluate(() => window.cameraFixture.send({kind:'results-close'}));
  const checkUnpinned = async () => {
    assert.equal(await page.$eval(showResult, control => control.checked), false,
      'Closing pinned results must uncheck the setting, including while Settings is closed');
    assert.equal(await page.evaluate(() => localStorage.getItem('reduction.gaze.resultOverlay.v1')), '0');
    await waitForHiddenResult();
  };

  await openCameraTab();
  assert.equal(await requestCount(), 0, 'Opening the tab must not start camera capture');
  await page.waitForSelector(showResult, {visible:true});
  assert.equal(await page.$eval(showResult, control => control.checked), false);
  await page.click(showResult);
  await waitForResult('idle', null, null, '');
  assert.equal(await requestCount(), 0, 'Showing results must not start camera capture');
  await closePinnedResults();
  await checkUnpinned();
  assert.equal(await requestCount(), 0, 'Closing an idle result window must not open the camera');
  await page.click(showResult);
  await waitForResult('idle', null, null, '');
  await page.waitForFunction(selector => document.querySelector(selector)?.options.length === 3, {}, cameraDevice);
  assert.deepEqual(await page.$eval(cameraDevice, select => [...select.options].map(option => option.value)),
    ['', 'test-camera-a', 'test-camera-b']);
  await page.select(cameraDevice, 'test-camera-b');
  await page.click(previewStart);
  await waitForPreview();
  assert.equal(await requestCount(), 1);
  assert(await page.evaluate(() => window.cameraFixture.requests.every(request => request.video && !request.audio)));
  assert.equal(await page.evaluate(() => window.cameraFixture.requests[0].video.deviceId.exact), 'test-camera-b');
  const originalSize = '.gaze-debug-preview input[type=checkbox]';
  const previewGeometry = () => page.$eval(video, node => {
    const box = node.getBoundingClientRect();
    const viewport = node.parentElement;
    return {width:box.width, height:box.height, cameraWidth:node.videoWidth, cameraHeight:node.videoHeight,
      scrollable:viewport.scrollWidth > viewport.clientWidth && getComputedStyle(viewport).overflowX === 'auto'};
  });
  const fit = await previewGeometry();
  assert(fit.width < fit.cameraWidth);
  await page.click(originalSize);
  const full = await previewGeometry();
  assert.equal(full.width, full.cameraWidth);
  assert.equal(full.height, full.cameraHeight);
  assert(full.scrollable, 'The full-size preview must be scrollable');
  await page.click(originalSize);
  assert.deepEqual(await previewGeometry(), fit);
  await page.click(previewStop);
  await waitForRelease();

  await nextRequest('deny');
  await page.click(previewStart);
  await page.waitForFunction((button, response) => {
    return !document.querySelector(button).disabled &&
      /权限|拒绝|无法|失败|未能|permission/i.test(document.querySelector(response).textContent);
  }, {}, previewStart, status);
  await page.click(previewStart);
  await waitForPreview();
  await page.click('#settings-page-tab-0');
  await waitForRelease();
  await openCameraTab();
  assert.equal(await requestCount(), 3, 'Returning to the tab must wait for a fresh start');

  await nextRequest('hold');
  await page.click(previewStart);
  await page.waitForFunction(() => Boolean(window.cameraFixture.release));
  await page.click('#closeSettings');
  await page.evaluate(() => window.cameraFixture.release());
  await waitForRelease();
  assert.equal(await requestCount(), 4, 'Closing Settings must not reacquire the camera');

  await page.click('#settingsBtn');
  await openCameraTab();
  const provider = '[data-gaze-provider]';
  await page.waitForFunction(selector => document.querySelector(selector)?.options.length >= 4, {}, provider);
  await page.select(provider, 'eyetrax');
  await page.waitForFunction(() => !document.querySelector('[data-gaze-start]').disabled);
  assert.equal(await requestCount(), 4, 'Selecting a provider must wait for the calibration button');
  await nextRequest('pattern');
  await page.click('[data-gaze-start]');
  await page.waitForSelector('[data-gaze-calibration-step]', {visible:true});
  await page.waitForFunction(() => window.cameraFixture.commands.some(([action, token, step]) =>
    action === 'shown' && token === window.cameraFixture.token && step === '1'));
  await waitForResult('calibrating');
  const waitForFrames = count => page.waitForFunction(expected => window.cameraFixture.commands
    .filter(([action, token, length]) => action === 'frame' && token === window.cameraFixture.token && length > 0).length === expected, {}, count);
  await waitForFrames(1);
  assert.match(await page.$eval(status, node => node.textContent), /1920×1080/);
  const losslessFrame = await page.evaluate(async () => {
    const encoded = window.cameraFixture.firstPng;
    const pixels = window.cameraFixture.firstPixels;
    delete window.cameraFixture.firstPng;
    delete window.cameraFixture.firstPixels;
    const decoded = await createImageBitmap(new Blob([Uint8Array.from(atob(encoded), c => c.charCodeAt(0))]));
    async function rgbHash({data:rgba, width, height}) {
      const rgb = new Uint8Array(width * height * 3);
      for (let i = 0, j = 0; i < rgba.length; i += 4) {
        rgb[j++] = rgba[i];
        rgb[j++] = rgba[i + 1];
        rgb[j++] = rgba[i + 2];
      }
      const digest = new Uint8Array(await crypto.subtle.digest('SHA-256', rgb));
      return [...digest].map(value => value.toString(16).padStart(2, '0')).join('');
    }
    try {
      const canvas = document.createElement('canvas');
      canvas.width = decoded.width;
      canvas.height = decoded.height;
      const context = canvas.getContext('2d', {alpha:false});
      context.drawImage(decoded, 0, 0);
      return {encoded, width:decoded.width, height:decoded.height,
        expected:await rgbHash(pixels),
        received:await rgbHash(context.getImageData(0, 0, decoded.width, decoded.height))};
    } finally { decoded.close(); }
  });
  assert.equal(losslessFrame.width, 1920);
  assert.equal(losslessFrame.height, 1080);
  assert.equal(losslessFrame.received, losslessFrame.expected);
  assert(losslessFrame.encoded.startsWith('iVBORw0KGgo'), 'The panel sends PNG camera frames');
  assert(losslessFrame.encoded.length > 1024 * 1024, 'Exercise the former 1 MiB bridge limit');
  await page.evaluate(async () => {
    const probe = document.createElement('video');
    probe.muted = true;
    probe.srcObject = new MediaStream([window.cameraFixture.tracks.at(-1)]);
    try {
      await probe.play();
      for (let index = 0; index < 6; index++) {
        await new Promise(resolve => probe.requestVideoFrameCallback(resolve));
      }
    } finally {
      probe.pause();
      probe.srcObject = null;
    }
  });
  assert.equal(await page.evaluate(() => window.cameraFixture.commands.filter(([action]) => action === 'frame').length),
    1, 'A native frame must be acknowledged before sending another');
  await page.evaluate(() => {
    const {send,token} = window.cameraFixture;
    send({token,kind:'frame-ack'});
  });
  await waitForFrames(2);
  await page.evaluate(() => {
    const {send,token} = window.cameraFixture;
    send({token,kind:'frame-ack'});
    send({token,kind:'calibrated'});
  });
  await page.waitForSelector('[data-gaze-calibration-step]', {hidden:true});
  await page.click('#closeSettings');
  const framesAtClose = await page.evaluate(() => {
    const {commands,send,token} = window.cameraFixture;
    const count = commands.filter(([action]) => action === 'frame').length;
    send({token,kind:'frame-ack'});
    return count;
  });
  await waitForFrames(framesAtClose + 1);
  assert.equal(await page.evaluate(() => window.cameraFixture.tracks.at(-1).readyState), 'live',
    'Closing Settings keeps calibration active for use outside Settings');
  await page.evaluate(() => {
    const fixture = window.cameraFixture;
    fixture.autoAck = true;
    fixture.send({token:fixture.token,kind:'frame-ack'});
  });
  await sendGaze('point', .25, .6);
  await waitForResult('tracking', .25, .6);
  await sendGaze('point', .7, .2);
  await waitForResult('tracking', .7, .2);
  await sendGaze('lost');
  await waitForResult('lost');
  assert.equal(await page.evaluate(() => {
    const {commands,send,token} = window.cameraFixture;
    send({token:token + '-retired',kind:'point',x:.95,y:.95});
    return commands.findLast(([action]) => action === 'results')?.[2];
  }), 'eyetrax|lost||', 'Samples from retired calibration sessions must stay cleared');
  await sendGaze('point', .4, .3);
  await waitForResult('tracking', .4, .3);
  await waitForResult('lost');

  await page.click('#settingsBtn');
  await openCameraTab();
  const captureRequests = await requestCount();
  await page.click(showResult);
  await waitForHiddenResult();
  assert.equal(await requestCount(), captureRequests);
  assert.equal(await page.evaluate(() => window.cameraFixture.tracks.at(-1).readyState), 'live',
    'Turning off the result display does not end camera tracking');
  await page.click(showResult);
  await page.waitForFunction(selector => document.querySelector(selector)?.checked, {}, showResult);
  await page.click('#closeSettings');
  await sendGaze('point', .65, .55);
  await waitForResult('tracking', .65, .55);
  await page.evaluate(() => window.cameraFixture.send({kind:'visibility',visible:false}));
  await waitForRelease();
  await waitForHiddenResult();
  await page.waitForFunction(() => window.cameraFixture.commands.some(([action, token]) =>
    action === 'stop' && token === window.cameraFixture.token));

  await page.evaluate(() => window.cameraFixture.send({kind:'visibility',visible:true}));
  await page.click('#settingsBtn');
  await openCameraTab();
  assert.equal(await page.$eval(showResult, control => control.checked), true);
  await waitForHiddenResult();
  const requestsBeforeReopening = await requestCount();
  await page.click(showResult);
  await page.click(showResult);
  await waitForResult('paused');
  await waitForRelease();
  assert.equal(await requestCount(), requestsBeforeReopening, 'Explicitly reopening paused results is display-only');
  await page.click('[data-gaze-start]');
  await waitForResult('calibrating');

  await page.reload();
  await page.click('#settingsBtn');
  await openCameraTab();
  await page.waitForFunction(selector => document.querySelector(selector)?.checked, {}, showResult);
  assert.equal(await requestCount(), 0, 'Restoring display preference must not restart camera capture');

  // A camera permission request can finish after the result window was closed.
  await nextRequest('hold');
  await page.click('[data-gaze-start]');
  await page.waitForFunction(() => Boolean(window.cameraFixture.release));
  await closePinnedResults();
  await checkUnpinned();
  await page.evaluate(() => window.cameraFixture.release());
  await waitForRelease();
  assert.equal(await page.evaluate(() => window.cameraFixture.commands.some(([action]) => action === 'start')), false);

  // A delayed duplicate from a closed result window must leave the next unpinned preview alone.
  await page.click(previewStart);
  await waitForPreview();
  await closePinnedResults();
  assert.equal(await page.evaluate(() => window.cameraFixture.tracks.at(-1).readyState), 'live');
  await page.click(showResult);
  await waitForResult('preview', null, null, '');
  await closePinnedResults();
  await waitForRelease();
  await checkUnpinned();

  await page.click(showResult);
  await waitForResult('idle');
  await page.click('[data-gaze-start]');
  await page.waitForSelector('[data-gaze-calibration-step]', {visible:true});
  await sendGaze('calibrated');
  await page.waitForSelector('[data-gaze-calibration-step]', {hidden:true});
  await page.click('#closeSettings');
  await sendGaze('point', .25, .6);
  await waitForResult('tracking', .25, .6);
  await closePinnedResults();
  await closePinnedResults();
  await waitForRelease();
  await page.waitForFunction(() => window.cameraFixture.commands.some(([action,token]) =>
    action === 'stop' && token === window.cameraFixture.token));
  assert.equal(await page.evaluate(() => window.cameraFixture.commands.filter(([action]) => action === 'stop').length), 1);
  await sendGaze('point', .9, .9);
  await checkUnpinned();
  assert.equal(await requestCount(), 3);

  await page.reload();
  await page.click('#settingsBtn');
  await openCameraTab();
  assert.equal(await page.$eval(showResult, control => control.checked), false);
  assert.equal(await requestCount(), 0, 'The closed window must stay closed across a reload');
  await page.click(showResult);

  const testButton = '[data-gaze-test]';
  const testScreen = '[data-gaze-test-screen]';
  const testPoint = '[data-gaze-test-point]';
  await page.waitForFunction(selector => {
    const button = document.querySelector(selector);
    return button && !button.disabled;
  }, {}, testButton);
  await page.click(testButton);
  await page.waitForSelector('[data-gaze-calibration-step]', {visible:true});
  await page.keyboard.press('Escape');
  await page.waitForSelector(testScreen, {hidden:true});
  await waitForRelease();
  const previousRequests = await requestCount();
  assert.equal(previousRequests, 1, 'A normal full-screen test starts one camera stream');
  await page.evaluate(() => {
    window.cameraFixture.heldWindowReplies = [];
    window.cameraFixture.autoAck = true;
  });
  await page.click(testButton);
  await page.waitForFunction(() => window.cameraFixture.heldWindowReplies.length === 2);
  await page.waitForSelector(testScreen, {hidden:true});
  assert.equal(await requestCount(), previousRequests, 'A timed-out full-screen request must not open the camera');
  if (legacyHost) {
    // An unsuccessful open and its following close both return open:false on the old shell.
    await page.evaluate(() => {
      const failedOpen = window.cameraFixture.heldWindowReplies.shift();
      window.cameraFixture.send({...failedOpen, open:false});
    });
    await page.click(testButton);
    assert.equal(await page.$(testScreen), null, 'Legacy retries must wait for the untagged close reply');
    await page.evaluate(() => window.cameraFixture.heldWindowReplies.splice(0).forEach(window.cameraFixture.send));
  }
  await page.click(testButton);
  const expectedReplies = legacyHost ? 1 : 3;
  await page.waitForFunction(count => window.cameraFixture.heldWindowReplies.length === count, {}, expectedReplies);
  assert.equal(await requestCount(), previousRequests, 'Full-screen test waits for the host window before starting capture');
  const replies = await page.evaluate(() => {
    const replies = window.cameraFixture.heldWindowReplies;
    delete window.cameraFixture.heldWindowReplies;
    return replies;
  });
  const currentReply = replies.pop();
  if (!legacyHost) assert.match(currentReply.token, /^\d+$/);
  if (replies.length) {
    assert.deepEqual(replies.map(reply => reply.open), [true, false]);
    assert.equal(replies[0].token, replies[1].token);
    assert.notEqual(replies[0].token, currentReply.token);
    await page.evaluate(async stale => {
      stale.forEach(window.cameraFixture.send);
      await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
    }, replies);
    assert.ok(await page.$(testScreen), 'An earlier close must not remove the retried test screen');
    assert.equal(await requestCount(), previousRequests, 'An earlier open must not start capture for the retry');
  }
  await page.evaluate(reply => window.cameraFixture.send(reply), currentReply);
  await page.waitForSelector(testScreen, {visible:true});
  assert(await page.$eval(testScreen, screen => {
    const {left, top, width, height} = screen.getBoundingClientRect();
    const styles = getComputedStyle(screen);
    return left === 0 && top === 0 && width === innerWidth && height === innerHeight &&
      styles.backgroundColor === 'rgb(0, 0, 0)';
  }), 'The black test surface covers the entire full-screen WebView');
  await page.waitForFunction(() => window.cameraFixture.commands.some(([action,token,step]) =>
    action === 'shown' && token === window.cameraFixture.token && step === '1'));
  assert.equal(await requestCount(), previousRequests + 1, 'The retried full-screen test starts exactly one camera stream');
  await sendGaze('calibrated');
  await sendGaze('point', .82, .19);
  await page.waitForSelector(testPoint, {visible:true});
  if (replies.length) {
    await page.evaluate(({stale, current}) => {
      const {send} = window.cameraFixture;
      send(stale[1]);
      send({kind:'test-exit',token:stale[0].token});
      send(stale[0]);
      send(current);
    }, {stale:replies, current:currentReply});
    assert.ok(await page.$(testScreen), 'Late or duplicated replies must not close the active test');
    assert.equal(await requestCount(), previousRequests + 1);
    assert.equal(await page.evaluate(() => window.cameraFixture.tracks.at(-1).readyState), 'live');
  }
  await closePinnedResults();
  assert.equal(await page.$eval(showResult, control => control.checked), true,
    'A stale close from the suppressed overlay must leave the full-screen test alone');
  assert.equal(await page.evaluate(() => window.cameraFixture.tracks.at(-1).readyState), 'live');
  assert(await page.$eval(testPoint, point => {
    const {left, top, width, height} = point.getBoundingClientRect();
    return Math.abs(left + width / 2 - .82 * innerWidth) <= 2 &&
      Math.abs(top + height / 2 - .19 * innerHeight) <= 2;
  }), 'The live test point uses the full-screen coordinate space');
  await sendGaze('lost');
  await page.waitForSelector(testPoint, {hidden:true});
  await page.keyboard.press('Escape');
  await page.waitForSelector(testScreen, {hidden:true});
  await waitForRelease();
  await waitForHiddenResult();
  assert.equal(await page.evaluate(() => window.cameraFixture.testClosedWithCamera), false,
    'Exiting the test releases the camera before asking the host to restore the panel');
  await page.waitForSelector(testButton, {visible:true});

  await page.waitForFunction(() => !document.querySelector('[data-gaze-start]').disabled);
  await page.click('[data-gaze-start]');
  await page.waitForFunction(() => window.cameraFixture.tracks.at(-1)?.readyState === 'live');
  await waitForResult('calibrating');
  // A different window changes the selection. Hold the poll response to prove the push is sufficient.
  await page.setRequestInterception(true);
  let blockedRefresh;
  page.on('request', request => {
    if (request.url().endsWith('/chief/tool-plugins')) {
      blockedRefresh = request;
      return;
    }
    return request.continue();
  });
  const activeId = await page.$eval(provider,select => select.value);
  await page.evaluate(id => window.dispatchEvent(new CustomEvent('reduction-gaze-selection',{detail:{id,epoch:''}})),activeId);
  assert.equal(await page.evaluate(()=>window.cameraFixture.tracks.at(-1).readyState),'live');
  await page.evaluate(id => window.dispatchEvent(new CustomEvent('reduction-gaze-selection',{detail:{id,epoch:'new-binding'}})),activeId);
  await waitForRelease();
  selectedProvider = null;
  await page.evaluate(() => window.dispatchEvent(new CustomEvent('reduction-gaze-selection',{detail:{id:'',epoch:''}})));
  assert.equal(await page.$eval(provider,select => select.value), '');
  await page.waitForFunction(() => window.cameraFixture.commands.some(([action,token]) =>
    action === 'stop' && token === window.cameraFixture.token));
  await blockedRefresh?.respond({status:200,contentType:'application/json',
    body:JSON.stringify({plugins:catalog.map(entry=>({...entry,kind:'device',enabled:false}))})});

  const ordinaryBrowser = await browser.newPage();
  await ordinaryBrowser.goto(address);
  await ordinaryBrowser.click('#settingsBtn');
  await ordinaryBrowser.waitForSelector('#settingsSheet [role=tab]', {visible:true});
  assert.equal(await ordinaryBrowser.$(previewStart), null);
  assert.deepEqual(errors, []);
  const installedPython = process.env.LOCALAPPDATA &&
    join(process.env.LOCALAPPDATA, 'Reduction/gaze-python/eyetrax/Scripts/python.exe');
  const gazePython = process.env.REDUCTION_TEST_GAZE_PYTHON || (installedPython && existsSync(installedPython) && installedPython);
  if (gazePython) {
    const decoder = spawnSync(gazePython, ['-B', '-c', [
      'import cv2, hashlib, numpy, runpy, sys',
      'decode = runpy.run_path(sys.argv[1])["decode_frame"]',
      'bgr = decode(sys.stdin.read(), cv2, numpy)',
      'assert bgr is not None and bgr.shape == (1080, 1920, 3)',
      'print(hashlib.sha256(cv2.cvtColor(bgr, cv2.COLOR_BGR2RGB).tobytes()).hexdigest())',
    ].join('\n'), join(repo, 'platform/windows/gaze-provider.py')], {input:losslessFrame.encoded, encoding:'utf8'});
    if (decoder.error) throw decoder.error;
    assert.equal(decoder.status, 0, decoder.stderr);
    assert.equal(decoder.stdout.trim(), losslessFrame.expected, 'The worker must recover every browser RGB channel');
    console.log('PASS 1080p lossless panel-to-OpenCV round trip (' + losslessFrame.encoded.length + ' base64 bytes)');
  }
  console.log('PASS camera settings, opt-in media, calibration, persistent results, full-screen test and pushed revocation');
} finally {
  await browser?.close();
  server.close();
}
