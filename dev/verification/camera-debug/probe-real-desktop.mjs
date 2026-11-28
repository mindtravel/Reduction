import { createRequire } from 'node:module';
const puppeteer = createRequire(new URL('../../tools/ui-preview/package.json', import.meta.url))('puppeteer-core');
const browser = await puppeteer.launch({
  executablePath: process.env.CHROME_PATH || '/usr/bin/google-chrome',
  headless: 'new',
  args: ['--no-sandbox','--disable-dev-shm-usage','--use-fake-device-for-media-stream','--use-fake-ui-for-media-stream']
});
const page = await browser.newPage();
await page.setViewport({width:900,height:820});
const errors=[];
page.on('pageerror',e=>errors.push('pageerror: '+e.message));
page.on('console',m=>{ if(m.type()==='error') errors.push('console: '+m.text()); });
await page.goto('http://127.0.0.1:8791/', {waitUntil:'domcontentloaded'});
await new Promise(r=>setTimeout(r,1600));
const before = await page.evaluate(()=>({
  dock: !!document.getElementById('reviewDock'),
  entry: !!document.getElementById('reviewDebug'),
  entryText: document.getElementById('reviewDebug')?.textContent || '',
  reviewApi: !!window.ReductionReview,
  debugApi: !!window.CameraDebug,
  queue: window.ReductionReview?.snapshot() || null
}));
await page.click('#reviewDebug');
await new Promise(r=>setTimeout(r,250));
const opened = await page.evaluate(()=>({
  open: window.CameraDebug?.snapshot().open,
  visible: !document.getElementById('cameraDebugPanel').classList.contains('hidden'),
  source: document.getElementById('cameraDebugSource').textContent
}));
await page.click('#cameraDebugStart');
await new Promise(r=>setTimeout(r,1400));
const live = await page.evaluate(()=>{
  const v=document.getElementById('cameraDebugVideo');
  window.__tracks = v.srcObject ? v.srcObject.getTracks() : [];
  return {
    camera: window.ReductionReview.snapshot().camera,
    badge: document.getElementById('cameraDebugBadge').textContent,
    liveClass: v.classList.contains('live'),
    width: v.videoWidth, height: v.videoHeight,
    tracks: window.__tracks.map(t=>t.readyState),
    gaze: document.getElementById('cameraDebugGaze').textContent,
    gesture: document.getElementById('cameraDebugGesture').textContent,
    queue: document.getElementById('cameraDebugQueue').textContent
  };
});
await page.click('#cameraDebugStop');
await new Promise(r=>setTimeout(r,400));
const stopped = await page.evaluate(()=>({
  camera: window.ReductionReview.snapshot().camera,
  tracks: (window.__tracks||[]).map(t=>t.readyState),
  videoStream: document.getElementById('cameraDebugVideo').srcObject === null,
  notice: document.getElementById('cameraDebugNotice').textContent,
  badge: document.getElementById('cameraDebugBadge').textContent
}));
await page.keyboard.press('Escape');
await new Promise(r=>setTimeout(r,150));
const closed = await page.evaluate(()=>({open:window.CameraDebug.snapshot().open, hidden:document.getElementById('cameraDebugPanel').classList.contains('hidden')}));
console.log(JSON.stringify({before,opened,live,stopped,closed,errors},null,2));
await browser.close();
