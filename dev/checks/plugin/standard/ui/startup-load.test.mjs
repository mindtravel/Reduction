import assert from 'node:assert/strict';
import test from 'node:test';
import {openPreview} from '../../../support/browser/browser-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';

// Libraries that only a formula, a PDF, a pair code or a camera screen needs. Opening the app
// must not download them for the first screen.
const deferred = Object.freeze([
  /^\/vendor\/katex\/katex\.min\.js$/,
  /^\/vendor\/pdfjs\//,
  /^\/vendor\/pdf-lib\//,
  /^\/vendor\/qrcode-generator\//,
  /^\/vendor\/mediapipe-hands\//,
  /gaze/i,
  /webgazer/i,
]);

function installHost({settings}) {
  window.Android = {
    loadSettings:() => JSON.stringify(settings),
    loadHistory:() => '[]',
    listCards:() => '[]',
    hasMicPermission:() => true,
    voiceState:() => '{"state":"IDLE"}',
    pcState:() => 'disconnected',
    updateState:() => 'idle',
    updateVersion:() => '',
    chatPageState:() => true,
    acknowledgeChatRender:() => true,
    recordChatDraft:() => true,
    submitText:() => false,
  };
}

test('the first screen leaves formula, PDF, pairing and camera libraries unloaded', async t => {
  const preview = await openPreview({sourceAssets: process.env.REDUCTION_TEST_SOURCE_ASSETS === '1'});
  try {
    const page = await preview.newPage();
    const requests = [];
    page.on('request', request => requests.push(new URL(request.url()).pathname));
    await page.setViewport({width:1050, height:780});
    await page.evaluateOnNewDocument(installHost, {settings:previewSettings()});
    const started = performance.now();
    await page.goto(preview.origin + '/', {waitUntil:'load'});
    // The opening animation is part of the design; the page's own work is what happens under it.
    await page.waitForFunction(() => !!window.ReductionChatStream, {timeout:15000});
    const readyMs = Math.round(performance.now() - started);
    await page.waitForSelector('#splash', {hidden:true, timeout:15000});
    if (!await page.$eval('#textInput', element => element.checkVisibility())) await page.click('#micBtn');
    await page.waitForSelector('#textInput', {visible:true});
    const elapsedMs = Math.round(performance.now() - started);
    await new Promise(resolve => setTimeout(resolve, 150));
    const local = requests.filter(url => url !== '/favicon.ico');
    const bytes = await page.evaluate(() => {
      const navigation = performance.getEntriesByType('navigation')[0]?.transferSize || 0;
      return navigation + performance.getEntriesByType('resource')
        .reduce((sum, entry) => sum + (entry.transferSize || 0), 0);
    });
    const hits = local.filter(url => deferred.some(pattern => pattern.test(url)));
    t.diagnostic('first screen ' + JSON.stringify({requests:local.length, bytes, readyMs, afterAnimationMs:elapsedMs, deferred:hits}));
    assert.deepEqual(page.previewErrors, [], 'the first screen reported page errors');
    assert.deepEqual(hits, [], 'the first screen fetched a library only later screens use');
  } finally {
    await preview.close();
  }
});
