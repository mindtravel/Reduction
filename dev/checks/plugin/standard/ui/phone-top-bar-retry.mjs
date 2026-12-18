// The phone top bar says 对话 and 任务 like the desktop, its task pane offers no folder opening or
// binding, and a saved message whose turn failed shows the same 「重试」 as a refused send.
import assert from 'node:assert/strict';
import {openPreview} from '../../../support/browser/browser-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';

const preview = await openPreview();
const history = [
  {id:'m1', at:1000, role:'user', content:'第一句'},
  {id:'r1', at:1001, role:'assistant', content:'答复'},
  {id:'m2', at:1002, role:'user', content:'没答上的一句', failed:true},
];

async function newPhone(retryAnswer) {
  const page = await preview.newPage();
  page.setDefaultTimeout(7000);
  await page.setViewport({width:390,height:844,deviceScaleFactor:1,isMobile:true,hasTouch:true});
  await page.emulateMediaFeatures([{name:'prefers-reduced-motion',value:'reduce'}]);
  await page.evaluateOnNewDocument((settings, history, retryAnswer) => {
    window.retried = [];
    window.Android = {
      loadSettings:() => JSON.stringify(settings),
      loadHistory:() => JSON.stringify(history),
      publicCardPrivacy:() => 'redact-private',
      pcState:() => 'disconnected',
      mikaPhoneSettings:() => JSON.stringify({enabled:false,configured:false,baseUrl:'http://127.0.0.1:8765'}),
      retryMessage(id) { window.retried.push(id); return retryAnswer; },
    };
  }, previewSettings(), history, retryAnswer);
  await page.goto(preview.origin + '/?capture=1', {waitUntil:'load'});
  await page.waitForSelector('#splash', {hidden:true});
  return page;
}

try {
  const page = await newPhone(true);
  try {
    const tabs = await page.$$eval('.topbar .tabs .tab', nodes => nodes.map(node => node.textContent.trim()));
    assert.deepEqual(tabs, ['对话', '任务'], 'the phone top bar is 对话 and 任务');

    await page.waitForSelector('[data-retry-send]');
    const rows = await page.$$eval('.msg-row', nodes => nodes.map(node => Boolean(node.querySelector('[data-retry-send]'))));
    assert.deepEqual(rows, [false, false, true], 'only the saved failed message offers 重试');
    await page.tap('[data-retry-send]');
    await page.waitForFunction(() => window.retried.length === 1);
    assert.deepEqual(await page.evaluate(() => window.retried), ['m2']);
    await page.waitForSelector('[data-retry-send]', {hidden:true});

    await page.tap('#tabCards');
    await page.waitForSelector('#cardsPage:not(.hidden)');
    assert.equal(await page.$eval('#cardBindFolder', node => node.hidden), true, 'the phone cannot bind a new folder');
    assert.equal(await page.$('.directory-folder-button'), null, 'the phone cannot open a folder');
    assert.deepEqual(page.previewErrors, []);
  } finally { await page.close(); }

  const refused = await newPhone(false);
  try {
    await refused.waitForSelector('[data-retry-send]');
    await refused.tap('[data-retry-send]');
    await refused.waitForFunction(() => window.retried.length === 1);
    await refused.waitForSelector('[data-retry-send]');
    assert.equal(await refused.$$eval('[data-retry-send]', nodes => nodes.length), 1, 'a refused retry keeps its button');
  } finally { await refused.close(); }
  console.log('phone top bar and saved-message retry: ok');
} finally {
  await preview.close();
}
