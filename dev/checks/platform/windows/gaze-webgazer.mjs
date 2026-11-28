import {repositoryRoot} from '../../support/repository.cjs';
import assert from 'node:assert/strict';
import {once} from 'node:events';
import {existsSync, readFileSync} from 'node:fs';
import {createServer} from 'node:http';
import {createRequire} from 'node:module';
import {join} from 'node:path';
import {fileURLToPath} from 'node:url';

const workspace = repositoryRoot(import.meta.url);
const dependencies = process.env.REDUCTION_TEST_REPO || workspace;
const require = createRequire(join(dependencies, 'dev/checks/package.json'));
const puppeteer = require('puppeteer-core');
const resources = join(workspace, 'platform/windows/resources');
const executablePath = [process.env.REDUCTION_TEST_BROWSER, process.env.CHROME_PATH, process.env.CHROME,
  'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe', '/usr/bin/chromium']
  .find(path => path && existsSync(path));
assert(executablePath, 'Set CHROME_PATH to a Chromium executable.');

const fixture = `<meta charset="utf-8"><script type="module">
  import {startWebGazer} from '/gaze-webgazer/provider.js';
  const getCamera = navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices);
  window.start = async (hold, stream) => {
    window.track = null;
    window.failure = null;
    window.stopped = false;
    window.release = null;
    navigator.mediaDevices.getUserMedia = async constraints => {
      const stream = await getCamera(constraints);
      window.track = stream.getVideoTracks()[0];
      if (hold) await new Promise(resolve => { window.release = resolve; });
      return stream;
    };
    const controller = new AbortController();
    const close = await startWebGazer({signal: controller.signal, stream, onPoint() {}, onLost() {},
      onStatus() {}, onError: message => { window.failure = message; }});
    window.stop = async () => {
      controller.abort();
      await close();
      window.stopped = true;
    };
  };
</script>`;

const errors = [];
const requests = [];
const server = createServer((request, response) => {
  const file = request.url.slice(1);
  if (!file) return response.writeHead(200, {'Content-Type': 'text/html'}).end(fixture);
  if (!/^(gaze\/camera-debug\.js|gaze-webgazer\/(provider\.js|frame\.html|engine\.js|vendor\/[\w./-]+))$/.test(file) || file.includes('..')) {
    return response.writeHead(404).end();
  }
  const path = join(resources, file);
  if (!existsSync(path)) return response.writeHead(404).end();
  requests.push(file);
  const type = {js: 'text/javascript', html: 'text/html', wasm: 'application/wasm'}[file.split('.').pop()];
  const headers = {'Content-Type': type || 'application/octet-stream'};
  if (file.startsWith('gaze-webgazer/vendor/')) headers['Access-Control-Allow-Origin'] = '*';
  response.writeHead(200, headers);
  if (file === 'gaze-webgazer/engine.js') {
    // Observe the actual arguments delivered to the vendored detector before the adapter wraps it.
    response.write(`{
      const detector = window.webgazer.getTracker();
      const getEyePatches = detector.getEyePatches;
      detector.getEyePatches = function(image, patches, ...args) {
        window.inferenceImage = image;
        window.patchImage = patches;
        return getEyePatches.call(this, image, patches, ...args);
      };
    }
    `);
  }
  response.end(readFileSync(path));
});
server.listen(0, '127.0.0.1');
await once(server, 'listening');

let browser;
try {
  browser = await puppeteer.launch({executablePath, headless: true, pipe: true, dumpio: true, args: [
    '--use-fake-ui-for-media-stream', '--use-fake-device-for-media-stream',
    '--autoplay-policy=no-user-gesture-required', '--enable-webgl', '--use-gl=angle', '--no-first-run',
    '--use-angle=swiftshader', '--enable-unsafe-swiftshader'
  ]});
  const page = await browser.newPage();
  page.on('console', event => { if (event.type() === 'error') errors.push(event.text()); });
  page.on('pageerror', error => errors.push(error.message));
  page.on('requestfailed', request => errors.push(request.url() + ' ' + request.failure()?.errorText));
  await page.goto(`http://127.0.0.1:${server.address().port}/`);
  await page.evaluate(() => window.start(false));
  const first = 'button[aria-label="校准点 1"]:not([disabled])';
  await page.waitForFunction(selector => document.querySelector(selector)?.getBoundingClientRect().width > 0 || window.failure, {}, first);
  assert.equal(await page.evaluate(() => window.failure), null, [...errors, ...requests].join('\n'));
  assert(requests.some(file => file.endsWith('.wasm')), requests.join('\n'));
  assert(requests.includes('gaze-webgazer/vendor/webgazer.js'));
  const cameraSize = await page.evaluate(() => {
    const {width, height} = window.track.getSettings();
    return [width, height];
  });
  assert(cameraSize[0] > 640 && cameraSize[1] > 480, 'The fake camera should negotiate HD or higher');
  const detectorSize = await page.frames()[1].evaluate(() => {
    const canvas = window.inferenceImage;
    return [canvas.width, canvas.height];
  });
  assert.deepEqual(detectorSize, cameraSize, 'WebGazer should receive native camera pixels');
  const isolated = await page.frames()[1].evaluate(() => {
    try { void parent.document; return false; } catch { return true; }
  });
  assert(isolated);
  await page.click(first);
  await page.waitForFunction(() => document.querySelector('[role=status]')?.textContent.includes('未看清'));
  const trackState = () => page.evaluate(() => window.track.readyState);
  assert.equal(await trackState(), 'live');
  await page.evaluate(() => window.stop());
  assert.equal(await trackState(), 'ended');
  assert.equal(await page.$('iframe'), null);

  // A static pattern makes every decoded video frame comparable. Fine variations in chroma
  // expose additional video or JPEG conversions even if frame dimensions stay the same.
  await page.evaluate(async () => {
    const canvas = document.createElement('canvas');
    canvas.width = 1920;
    canvas.height = 1080;
    const ctx = canvas.getContext('2d');
    const pattern = ctx.createImageData(canvas.width, canvas.height);
    for (let i = 0; i < pattern.data.length; i += 4) {
      const x = (i / 4) % canvas.width, y = Math.floor(i / 4 / canvas.width);
      pattern.data.set([(x * 31 + y * 17) % 256, (x * 3 + y * 61) % 256, (x * 97 + y * 7) % 256, 255], i);
    }
    ctx.putImageData(pattern, 0, 0);
    const stream = canvas.captureStream(15);
    const repaint = setInterval(() => ctx.putImageData(pattern, 0, 0), 65);
    const video = document.createElement('video');
    video.muted = true;
    video.srcObject = stream;
    await video.play();
    window.decodedReference = new OffscreenCanvas(video.videoWidth, video.videoHeight);
    const reference = window.decodedReference.getContext('2d', {alpha: false});
    reference.drawImage(video, 0, 0);
    if (new Set(reference.getImageData(0, 0, 64, 1).data).size < 16) throw Error('Missing camera test pattern');
    window.stopPattern = () => {
      clearInterval(repaint);
      stream.getTracks().forEach(track => track.stop());
      video.srcObject = null;
    };
    await window.start(false, stream);
  });
  await page.waitForSelector(first, {visible:true});
  const sandbox = page.frames()[1];
  assert(await sandbox.evaluate(() => window.patchImage === window.inferenceImage));
  async function fingerprint(frame, name) {
    return frame.evaluate(async name => {
      const canvas = window[name];
      const bytes = canvas.getContext('2d').getImageData(0, 0, canvas.width, canvas.height).data;
      const hash = await crypto.subtle.digest('SHA-256', bytes);
      return [canvas.width, canvas.height, ...new Uint8Array(hash)];
    }, name);
  }
  assert.deepEqual(await fingerprint(sandbox, 'inferenceImage'), await fingerprint(page, 'decodedReference'),
    'Face detection and eye-patch sampling should see every original decoded RGB value');
  await page.evaluate(async () => { await window.stop(); window.stopPattern(); });

  await page.evaluate(() => window.start(true));
  await page.waitForFunction(() => Boolean(window.release));
  await page.evaluate(() => { void window.stop(); });
  assert.equal(await page.evaluate(() => window.stopped), false);
  await page.evaluate(() => window.release());
  await page.waitForFunction(() => window.stopped);
  assert.equal(await trackState(), 'ended');
  console.log('PASS WebGazer native input ' + cameraSize.join('×') + ', pixel-identical RGB for detection and eye patches, sandbox isolation, calibration without a face, and camera cleanup');
} finally {
  await browser?.close();
  server.close();
}
