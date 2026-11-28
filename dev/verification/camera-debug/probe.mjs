import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import os from 'node:os';
import { createRequire } from 'node:module';
const puppeteer = createRequire(new URL('../../tools/ui-preview/package.json', import.meta.url))('puppeteer-core');

const appRoot = fileURLToPath(new URL('../../app/src/main/assets/', import.meta.url));
const desktopRoot = fileURLToPath(new URL('../../desktop/src/main/resources/', import.meta.url));
const outDir = process.env.REDUCTION_RESULT_DIR || path.join(os.homedir(), '.reduction-result');
fs.mkdirSync(outDir, { recursive: true });
const mime = {
  '.html': 'text/html; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.png': 'image/png',
  '.woff': 'font/woff',
  '.woff2': 'font/woff2',
  '.ttf': 'font/ttf',
  '.json': 'application/json; charset=utf-8'
};

const server = http.createServer((req, res) => {
  const requestPath = decodeURIComponent((req.url || '/').split('?')[0]);
  let file;
  if (requestPath === '/desktop.css' || requestPath === '/desktop.js') {
    file = path.join(desktopRoot, requestPath.slice(1));
  } else {
    file = path.resolve(appRoot, '.' + (requestPath === '/' ? '/index.html' : requestPath));
  }
  if (!file.startsWith(appRoot) && !file.startsWith(desktopRoot)) {
    res.writeHead(403).end();
    return;
  }
  fs.readFile(file, (error, data) => {
    if (error) {
      res.writeHead(404).end('not found');
      return;
    }
    res.writeHead(200, { 'Content-Type': mime[path.extname(file)] || 'application/octet-stream' });
    res.end(data);
  });
});
await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
const origin = `http://127.0.0.1:${server.address().port}`;

const chrome = process.env.CHROME_PATH || '/usr/bin/google-chrome';
const browser = await puppeteer.launch({
  executablePath: chrome,
  headless: 'new',
  args: [
    '--no-sandbox',
    '--disable-dev-shm-usage',
    '--use-fake-device-for-media-stream',
    '--use-fake-ui-for-media-stream'
  ]
});

const results = {};

async function newPage() {
  const page = await browser.newPage();
  await page.setViewport({ width: 900, height: 820, deviceScaleFactor: 1 });
  const errors = [];
  page.on('pageerror', (error) => errors.push('pageerror: ' + error.message));
  page.on('console', (message) => {
    if (message.type() === 'error') errors.push('console: ' + message.text());
  });
  await page.evaluateOnNewDocument(() => {
    window.__spoken = [];
    window.__replies = 0;
    window.__cards = {
      '待审甲': { purpose: '甲的目的', text: '甲的正文，供调试界面显示。' },
      '待审乙': { purpose: '乙的目的', text: '乙的正文，供调试界面显示。' },
      '待审丙': { purpose: '丙的目的', text: '丙的正文，供调试界面显示。' }
    };
    window.Android = {
      loadSettings: () => JSON.stringify({
        apiKey: 'preview-key',
        model: 'deepseek-flash',
        voice: 'stella',
        autoSpeak: true,
        webSearchEnabled: false,
        calculatorEnabled: false,
        wakeWordEnabled: false
      }),
      saveSettings: (raw) => { window.__savedSettings = JSON.parse(raw); return true; },
      listCards: () => JSON.stringify(Object.entries(window.__cards).map(([name, card]) => ({
        name, purpose: card.purpose, chars: card.text.length, updatedAt: 0, prompt: card.prompt === true
      }))),
      readCard: (name) => (window.__cards[name] || {}).text || '',
      cardPurpose: (name) => (window.__cards[name] || {}).purpose || '',
      autosaveCard: (name, purpose, text, creating, oldPurpose, oldText) => {
        const card = window.__cards[name];
        const changingPurpose = purpose !== oldPurpose;
        if (creating ? !!card : !card || card.text !== oldText || (changingPurpose && card.purpose !== oldPurpose)) return 'conflict';
        window.__cards[name] = { ...card, purpose, text };
        return 'saved';
      },
      saveCard: (name, purpose, text) => { window.__cards[name] = { purpose, text }; return true; },
      deleteCard: (name) => { delete window.__cards[name]; return true; },
      renameCard: (from, to) => { if (window.__cards[to] || !window.__cards[from]) return false; window.__cards[to] = window.__cards[from]; delete window.__cards[from]; return true; },
      lockCard: (name, locked) => { if (!window.__cards[name]) return false; window.__cards[name].prompt = locked; return true; },
      floatingCard: () => '',
      floatCard: () => true,
      loadHistory: () => '[]',
      clearHistory: () => {},
      requestMicPermission: () => setTimeout(() => window.Native && window.Native.onMicPermission(true), 10),
      startRecording: (id) => setTimeout(() => window.Native && window.Native.onRecordingStart(id), 10),
      stopAndTranscribe: (id) => setTimeout(() => window.Native && window.Native.onAsrResult(id, true, '你好'), 10),
      cancelRecording: () => {},
      voiceState: () => JSON.stringify({ state: 'IDLE' }),
      voiceFinish: () => {},
      voiceCancel: () => {},
      setWakeWordEnabled: () => true,
      submitPictures: () => true,
      submitText: () => true,
      speak: () => {},
      copyText: () => {},
      canShareCard: () => false,
      stopSpeaking: () => {},
      clearAudioCache: () => '',
      vibrate: () => {},
      getAppInfo: () => JSON.stringify({ version: 'test', android: '15', sdk: 35, device: 'test', hasKey: true, cacheMb: 0 }),
      shareDiagnostics: () => {},
      pcState: () => 'disconnected',
      pcConnected: () => false,
      memoView: () => '{}',
      updateState: () => 'idle',
      updateVersion: () => ''
    };
  });
  return { page, errors };
}

async function load(page, { review = true, debug = true } = {}) {
  await page.goto(origin + '/index.html', { waitUntil: 'networkidle0' });
  await page.evaluate(() => {
    document.getElementById('splash')?.remove();
    document.querySelector('.splash')?.remove();
    if (!document.querySelector('link[href="/desktop.css"]')) {
      const link = document.createElement('link');
      link.rel = 'stylesheet';
      link.href = '/desktop.css';
      document.head.append(link);
    }
  });
  await new Promise((r) => setTimeout(r, 400));
  await page.evaluate(async ({ review, debug }) => {
    if (review) {
      const module = await import('/js/features/review/review.js');
      window.ReductionReview = module.start();
    }
    if (debug) {
      const module = await import('/js/features/review/camera-debug.js');
      window.CameraDebug = module.start();
    }
  }, { review, debug });
  await new Promise((r) => setTimeout(r, 300));
}

const wait = (ms) => new Promise((r) => setTimeout(r, ms));

async function normalEntry() {
  const { page, errors } = await newPage();
  await load(page);
  results.entry = await page.evaluate(() => ({
    dock: !!document.getElementById('reviewDock'),
    entry: !!document.getElementById('reviewDebug'),
    entryText: document.getElementById('reviewDebug')?.textContent || '',
    queue: window.ReductionReview?.snapshot() || null
  }));
  await page.click('#reviewDebug');
  await wait(200);
  results.open = await page.evaluate(() => ({
    open: window.CameraDebug.snapshot().open,
    visible: !document.getElementById('cameraDebugPanel').classList.contains('hidden'),
    badge: document.getElementById('cameraDebugBadge').textContent,
    placeholder: document.getElementById('cameraDebugPlaceholder').textContent,
    source: document.getElementById('cameraDebugSource').textContent,
    logEmpty: (document.getElementById('cameraDebugRows').textContent || '').includes('还没有识别记录')
  }));
  await page.click('#cameraDebugStart');
  await wait(1200);
  results.live = await page.evaluate(() => {
    const video = document.getElementById('cameraDebugVideo');
    const tracks = video.srcObject ? video.srcObject.getTracks() : [];
    window.__debugTracks = tracks;
    return {
      camera: window.ReductionReview.snapshot().camera,
      badge: document.getElementById('cameraDebugBadge').textContent,
      liveClass: video.classList.contains('live'),
      width: video.videoWidth,
      height: video.videoHeight,
      trackStates: tracks.map((track) => track.readyState),
      placeholderHidden: document.getElementById('cameraDebugPlaceholder').hidden,
      gaze: document.getElementById('cameraDebugGaze').textContent,
      gesture: document.getElementById('cameraDebugGesture').textContent,
      queue: document.getElementById('cameraDebugQueue').textContent
    };
  });
  await page.evaluate(() => window.ReductionReview.gesture('look'));
  await wait(180);
  await page.evaluate(() => {
    document.getElementById('reviewStatus').textContent = '捏合：打开';
    window.ReductionReview.gesture('pinch');
  });
  await wait(220);
  await page.evaluate(() => {
    document.getElementById('reviewStatus').textContent = '挥右：下一张';
    window.ReductionReview.gesture('wave-right');
  });
  await wait(220);
  await page.evaluate(() => {
    document.getElementById('reviewStatus').textContent = '挥左：上一张';
    window.ReductionReview.gesture('wave-left');
  });
  await wait(220);
  await page.evaluate(() => {
    document.getElementById('reviewStatus').textContent = '张掌：收起';
    window.ReductionReview.gesture('palm');
  });
  await wait(400);
  results.events = await page.evaluate(() => ({
    gaze: document.getElementById('cameraDebugGaze').textContent,
    gesture: document.getElementById('cameraDebugGesture').textContent,
    queue: document.getElementById('cameraDebugQueue').textContent,
    rows: Array.from(document.querySelectorAll('#cameraDebugRows li')).map((li) => ({
      time: li.querySelector('.time')?.textContent,
      what: li.querySelector('.what')?.textContent,
      act: li.querySelector('.act')?.textContent,
      queue: li.querySelector('.queue')?.textContent
    })),
    snapshot: window.CameraDebug.snapshot()
  }));
  await page.screenshot({ path: path.join(outDir, 'camera-debug-live.png') });
  await page.click('#cameraDebugStop');
  await wait(400);
  results.stopped = await page.evaluate(() => ({
    camera: window.ReductionReview.snapshot().camera,
    badge: document.getElementById('cameraDebugBadge').textContent,
    placeholder: document.getElementById('cameraDebugPlaceholder').textContent,
    videoStream: document.getElementById('cameraDebugVideo').srcObject === null,
    reviewVideoStream: document.getElementById('reviewVideo')?.srcObject === null,
    tracks: (window.__debugTracks || []).map((track) => track.readyState),
    notice: document.getElementById('cameraDebugNotice').textContent
  }));
  await page.screenshot({ path: path.join(outDir, 'camera-debug-stopped.png') });
  await page.keyboard.press('Escape');
  await wait(150);
  results.closed = await page.evaluate(() => ({
    open: window.CameraDebug.snapshot().open,
    hidden: document.getElementById('cameraDebugPanel').classList.contains('hidden')
  }));
  results.errors = errors;
  await page.close();
}

async function rejected(kind) {
  const { page, errors } = await newPage();
  await load(page);
  await page.evaluate(() => {
    window.CameraDebug.open();
  });
  await page.evaluate((name) => {
    navigator.mediaDevices.getUserMedia = () => Promise.reject(new DOMException('test', name));
  }, kind);
  await page.click('#cameraDebugStart');
  await wait(500);
  const state = await page.evaluate(() => ({
    camera: window.ReductionReview.snapshot().camera,
    badge: document.getElementById('cameraDebugBadge').textContent,
    notice: document.getElementById('cameraDebugNotice').textContent,
    noticeHidden: document.getElementById('cameraDebugNotice').hidden,
    placeholder: document.getElementById('cameraDebugPlaceholder').textContent,
    gaze: document.getElementById('cameraDebugGaze').textContent,
    startDisabled: document.getElementById('cameraDebugStart').disabled,
    stopDisabled: document.getElementById('cameraDebugStop').disabled
  }));
  return { state, errors, page };
}

async function permissionDenied() {
  const { state, errors, page } = await rejected('NotAllowedError');
  results.permission = state;
  results.permissionErrors = errors;
  await page.screenshot({ path: path.join(outDir, 'camera-debug-no-permission.png') });
  await page.close();
}

async function noCamera() {
  const { state, errors, page } = await rejected('NotFoundError');
  results.noCamera = state;
  results.noCameraErrors = errors;
  await page.screenshot({ path: path.join(outDir, 'camera-debug-no-camera.png') });
  await page.close();
}

async function noReview() {
  const { page, errors } = await newPage();
  await load(page, { review: false, debug: true });
  await wait(3400);
  const entry = await page.evaluate(() => ({
    fallback: !!document.getElementById('reviewDebugFallback'),
    dock: !!document.getElementById('reviewDock')
  }));
  await page.evaluate(() => window.CameraDebug.open());
  await wait(300);
  results.noReview = await page.evaluate(() => ({
    source: document.getElementById('cameraDebugSource').textContent,
    gaze: document.getElementById('cameraDebugGaze').textContent,
    gesture: document.getElementById('cameraDebugGesture').textContent,
    queue: document.getElementById('cameraDebugQueue').textContent,
    startDisabled: document.getElementById('cameraDebugStart').disabled,
    logEmpty: (document.getElementById('cameraDebugRows').textContent || '').includes('还没有识别记录')
  }));
  results.noReviewEntry = entry;
  results.noReviewErrors = errors;
  await page.close();
}

try {
  await normalEntry();
  await permissionDenied();
  await noCamera();
  await noReview();
} finally {
  console.log(JSON.stringify(results, null, 2));
  await browser.close();
  server.close();
}
