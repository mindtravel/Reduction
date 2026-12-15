import assert from 'node:assert/strict';
import {openPreview} from '../../../support/browser/browser-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';

const preview = await openPreview();
try {
  const page = await preview.newPage();
  await page.evaluateOnNewDocument(settings => {
    const fixture = window.__pcFixture = {
      detail: {state:'disconnected', transport:'ssh', sshConnected:false, generation:1, checkedAt:null, validForMs:0},
      library: {state:'waiting'},
      counts: {detail:0, libraryStatus:0, libraryState:0, state:0},
      timer: null
    };
    const realSetInterval = window.setInterval.bind(window);
    window.setInterval = (fn, ms, ...args) => {
      if (ms === 1000) { fixture.timer = fn; return 0; }
      return realSetInterval(fn, ms, ...args);
    };
    window.Android = {
      loadSettings: () => JSON.stringify(settings), loadHistory: () => '[]',
      listCards: () => '[]', hasMicPermission: () => true, chatPageState: () => true,
      beginCapture: () => {}, discardCapture: () => {}, vibrate: () => {},
      pcState: () => { fixture.counts.state++; return fixture.detail.state; },
      pcConnectionStatus: () => { fixture.counts.detail++; return JSON.stringify(fixture.detail); },
      pcLibraryStatus: () => { fixture.counts.libraryStatus++; return JSON.stringify(fixture.library); },
      pcLibraryState: () => { fixture.counts.libraryState++; return fixture.library.state; }
    };
  }, previewSettings({apiKey:'synthetic'}));
  await page.goto(preview.origin + '/?capture=1', {waitUntil:'load'});
  await page.waitForFunction(() => Boolean(window.ReductionChatStream));
  await page.waitForSelector('#splash', {hidden:true});
  const results = await page.evaluate(async () => {
    const pc = await import('/js/features/pc/pc.js');
    const voice = await import('/js/features/voice/voice.js');
    const originalAndroid = {
      pcState: window.Android.pcState,
      pcConnectionStatus: window.Android.pcConnectionStatus,
      pcLibraryStatus: window.Android.pcLibraryStatus,
      pcLibraryState: window.Android.pcLibraryState
    };
    let reads = 0;
    window.Android.pcState = () => { reads++; return 'disconnected'; };
    window.Android.pcLibraryStatus = () => JSON.stringify({state:'waiting'});
    window.Android.pcConnectionStatus = () => JSON.stringify({state:'checking'});
    const detailed = Array.from({length:60}, () => pc.refreshLibraryState());
    const detailedReads = reads;
    window.Android.pcConnectionStatus = () => 'invalid';
    const fallback = pc.refreshLibraryState();

    Object.assign(window.Android, originalAndroid);
    const fixture = window.__pcFixture;
    if (typeof fixture.timer !== 'function') throw new Error('connection timer was not registered');
    fixture.detail = {state:'connected', transport:'ssh', sshConnected:true, generation:7,
      checkedAt:1700000000000, validForMs:15000};
    fixture.library = {state:'synced'};
    pc.refreshLibraryState();
    const foregroundObserver = new MutationObserver(() => {});
    foregroundObserver.observe(document.body, {subtree:true, childList:true, characterData:true, attributes:true});
    const resetPcCounts = () => {
      for (const key of Object.keys(fixture.counts)) fixture.counts[key] = 0;
      foregroundObserver.takeRecords();
    };
    const runTicks = count => {
      resetPcCounts();
      const started = performance.now();
      for (let i = 0; i < count; i++) fixture.timer();
      const elapsedMs = performance.now() - started;
      const mutations = foregroundObserver.takeRecords().length;
      return {ticks:count, elapsedMs, mutations, ...fixture.counts};
    };
    resetPcCounts();
    const foreground60 = runTicks(60);
    const foreground600 = runTicks(600);
    fixture.detail = {state:'unavailable', transport:'ssh', sshConnected:true, generation:7,
      checkedAt:1700000000000, validForMs:0, message:'电脑服务不可用'};
    resetPcCounts();
    fixture.timer();
    const changedRender = {mutations:foregroundObserver.takeRecords().length,
      status:document.getElementById('pcStatus').textContent,
      pill:document.getElementById('pcPillText').textContent, ...fixture.counts};
    fixture.library = {state:'syncing', verifiedOriginals:1, totalOriginals:4};
    resetPcCounts();
    window.Native.onPcLibraryState();
    const libraryEvent = {mutations:foregroundObserver.takeRecords().length,
      status:document.getElementById('pcLibraryStatus').textContent, ...fixture.counts};
    fixture.detail = {state:'connected', transport:'ssh', sshConnected:true, generation:8,
      checkedAt:1700000000000, validForMs:15000};
    fixture.library = {state:'synced'};
    resetPcCounts();
    document.dispatchEvent(new Event('visibilitychange'));
    const foregroundResume = {...fixture.counts, mutations:foregroundObserver.takeRecords().length,
      online:document.getElementById('pcPill').classList.contains('online'),
      libraryText:document.getElementById('pcLibraryStatus').textContent};
    foregroundObserver.disconnect();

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
      return {states:[...new Set(detailed)],detailedReads,fallback,reads,writes,elapsed,reset,afterPause,
        foreground60,foreground600,changedRender,libraryEvent,foregroundResume};
    } finally {
      observer.disconnect();
      Date.now = actualNow;
      window.setInterval = actualInterval;
    }
  });
  console.log(JSON.stringify(results));
  assert.deepEqual(page.previewErrors, []);
  const {states,detailedReads,fallback,reads,writes,elapsed,reset,afterPause,
    foreground60,foreground600,changedRender,libraryEvent,foregroundResume} = results;
  assert.deepEqual({states,detailedReads,fallback,reads,writes,elapsed,reset,afterPause},
    {states:['checking'],detailedReads:0,fallback:'disconnected',reads:1,
      writes:60,elapsed:'01:00',reset:'00:00',afterPause:'00:03'});
  for (const [label,row,ticks] of [['60s',foreground60,60],['10min',foreground600,600]]) {
    assert.equal(row.detail,ticks,label+' connection status reads');
    assert.equal(row.libraryStatus,0,label+' timer must rely on existing library events');
    assert.equal(row.libraryState,0,label+' timer must not fall back to state reads');
    assert.equal(row.state,0,label+' timer must not fall back to raw state reads');
    assert.equal(row.mutations,0,label+' equivalent connection frames must not rewrite the DOM');
  }
  assert.match(changedRender.status,/电脑服务不可用$/);
  assert(changedRender.mutations>0,'a real connection change must still update the DOM');
  assert.equal(changedRender.detail,1);
  assert.equal(libraryEvent.status,'正在同步个人库…');
  assert(libraryEvent.mutations>0,'the existing library event must still render progress');
  assert.equal(libraryEvent.detail,1);
  assert.equal(libraryEvent.libraryStatus,1);
  assert.equal(foregroundResume.online,true,'foreground resume must correct a stale checking state');
  assert.equal(foregroundResume.libraryText,'个人库已同步');
  assert.equal(foregroundResume.detail,1);
  assert.equal(foregroundResume.libraryStatus,1);
} finally {
  await preview.close();
}
