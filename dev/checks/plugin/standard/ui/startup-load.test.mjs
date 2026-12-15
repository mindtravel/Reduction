import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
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

function installHost({settings,history = [],deferAck = false}) {
  const fixture = window.renderAckFixture = {acks:[],pages:[],resolvers:[],order:[]};
  window.Android = {
    loadSettings:() => JSON.stringify(settings),
    loadHistory:() => JSON.stringify(history),
    listCards:() => '[]',
    hasMicPermission:() => true,
    voiceState:() => '{"state":"IDLE"}',
    pcState:() => 'disconnected',
    updateState:() => 'idle',
    updateVersion:() => '',
    chatPageState:raw => {fixture.pages.push(JSON.parse(raw));fixture.order.push('page');return true;},
    acknowledgeChatRender:raw => {
      fixture.acks.push(JSON.parse(raw));fixture.order.push('ack');
      if(!deferAck)return true;
      return new Promise(resolve => fixture.resolvers.push(resolve));
    },
    recordChatDraft:() => true,
    submitText:() => false,
  };
}

test('the first screen leaves formula, PDF, pairing and camera libraries unloaded', async t => {
  const preview = await openPreview();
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

test('history render acknowledgements use the async bridge while the first screen stays interactive', async () => {
  const digest = text => createHash('sha256').update(text,'utf8').digest('hex');
  const history = Array.from({length:70},(_,index) => {
    const content = '历史消息 ' + index + ' ' + 'abcdef '.repeat(40);
    return {id:'startup-history-' + index,at:index + 1,role:index % 2 ? 'assistant' : 'user',content,
      diagnostic:{conversationId:'startup-chat',originMessageId:'startup-origin-' + index,contentDigest:digest(content)}};
  });
  const preview = await openPreview();
  try {
    const page = await preview.newPage();
    await page.setViewport({width:1050,height:780});
    await page.evaluateOnNewDocument(installHost,{settings:previewSettings(),history,deferAck:true});
    await page.goto(preview.origin + '/',{waitUntil:'load'});
    await page.waitForFunction(() => window.renderAckFixture.acks.length === 1,{timeout:15000});
    await page.waitForFunction(count => document.querySelectorAll('#messages .msg-row').length === count,{},history.length);
    assert.deepEqual(await page.evaluate(() => window.renderAckFixture.order.slice(0,2)),['page','ack'],
      'docs/logging/diagnostics/README.md RA01: page registration must precede the acknowledgement');
    const pendingState = await page.evaluate(() => ({
      resolvers:window.renderAckFixture.resolvers.length,
      visiblePage:window.renderAckFixture.pages.at(-1)?.visible,
      loaded:document.querySelector('#messages').textContent.includes('历史消息 0')
    }));
    assert.equal(pendingState.resolvers,1,'At most one render acknowledgement may be in flight');
    assert.equal(pendingState.visiblePage,true);
    assert.equal(pendingState.loaded,true);
    await page.waitForSelector('#splash',{hidden:true,timeout:15000});
    if (!await page.$eval('#textInput',element => element.checkVisibility())) await page.click('#micBtn');
    await page.waitForSelector('#textInput',{visible:true});
    assert.equal(await page.evaluate(() => window.renderAckFixture.acks.length),1,
      'The first screen must stay interactive while the render acknowledgement is pending');
    for (let count = 0; count < history.length; count++) {
      await page.waitForFunction(expected => window.renderAckFixture.acks.length > expected,{},count);
      await page.evaluate(() => {
        const resolve = window.renderAckFixture.resolvers.shift();
        if (!resolve) throw new Error('Missing pending render acknowledgement resolver');
        resolve(true);
      });
    }
    await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
    const result = await page.evaluate(() => ({acks:window.renderAckFixture.acks.map(row => row.messageId),pages:window.renderAckFixture.pages}));
    assert.equal(result.acks.length,history.length);
    assert.equal(new Set(result.acks).size,history.length);
    assert.ok(result.pages.some(row => row.visible && row.subscribed));
    assert.deepEqual(page.previewErrors,[]);
  } finally {
    await preview.close();
  }
});
