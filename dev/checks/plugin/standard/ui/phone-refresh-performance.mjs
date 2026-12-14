import assert from 'node:assert/strict';
import {openPreview} from '../../../support/browser/browser-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';

const preview = await openPreview();
try {
  const page = await preview.newPage();
  await page.evaluateOnNewDocument(settings => {
    window.Android = {
      loadSettings: () => JSON.stringify(settings), loadHistory: () => '[]',
      listCards: () => '[]', hasMicPermission: () => true, chatPageState: () => true,
      beginCapture: () => {}, discardCapture: () => {}, vibrate: () => {}
    };
  }, previewSettings({apiKey:'synthetic'}));
  await page.goto(preview.origin + '/?capture=1', {waitUntil:'load'});
  await page.waitForFunction(() => Boolean(window.ReductionChatStream));
  await page.waitForSelector('#splash', {hidden:true});
  const results = await page.evaluate(async () => {
    const pc = await import('/js/features/pc/pc.js');
    const voice = await import('/js/features/voice/voice.js');
    let reads = 0;
    window.Android.pcState = () => { reads++; return 'disconnected'; };
    window.Android.pcLibraryStatus = () => JSON.stringify({state:'waiting'});
    window.Android.pcConnectionStatus = () => JSON.stringify({state:'checking'});
    const detailed = Array.from({length:60}, () => pc.refreshLibraryState());
    const detailedReads = reads;
    window.Android.pcConnectionStatus = () => 'invalid';
    const fallback = pc.refreshLibraryState();

    const timer = document.getElementById('recordingTime');
    const observer = new MutationObserver(() => {});
    observer.observe(timer, {childList:true, characterData:true, subtree:true});
    const actualNow = Date.now;
    const actualInterval = window.setInterval;
    let now = actualNow(), tick;
    try {
      // Advance a minute of recording synchronously, without a real microphone.
      Date.now = () => now;
      window.setInterval = (fn, ms) => {
        if (ms === 200) tick = fn;
        return actualInterval(fn, ms);
      };
      voice.startRecording();
      observer.takeRecords();
      for (let i = 0; i < 300; i++) { now += 200; tick(); }
      const writes = observer.takeRecords().length;
      const elapsed = timer.textContent;
      voice.cancelRecording();
      voice.startRecording();
      const reset = timer.textContent;
      now += 3150;
      tick();
      const afterPause = timer.textContent;
      voice.cancelRecording();
      return {states:[...new Set(detailed)],detailedReads,fallback,reads,writes,elapsed,reset,afterPause};
    } finally {
      observer.disconnect();
      Date.now = actualNow;
      window.setInterval = actualInterval;
    }
  });
  console.log(JSON.stringify(results));
  assert.deepEqual(page.previewErrors, []);
  assert.deepEqual(results, {states:['checking'],detailedReads:0,fallback:'disconnected',reads:1,
    writes:60,elapsed:'01:00',reset:'00:00',afterPause:'00:03'});
} finally {
  await preview.close();
}
