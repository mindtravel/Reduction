import {importSource} from '../../../support/browser/source-modules.mjs';
import {modelResolutionCases, installModelResolutionFixture} from '../settings/model-resolution-fixture.mjs';
import assert from 'node:assert/strict';
import { setTimeout as delay } from 'node:timers/promises';
const { DEFAULT_SETTINGS } = await importSource('js/core/settings-defaults.js');
import { openPreview } from '../../../support/browser/browser-fixture.mjs';

const fixtureCard = {id:'optional-model-card', name:'Keyless fixture card', purpose:'', label:'',
  chars:12, updatedAt:0, locked:false, prompt:false};
const fixtureModel = 'keyless-fixture-model';
const preview = await openPreview();

async function open(route = '', speechReady = false) {
  const settings = structuredClone(DEFAULT_SETTINGS);
  settings.apiKey = speechReady ? 'fixture-speech-key' : '';
  const assistant = settings.roleModels.assistant;
  assistant.plugin = 'deepseek';
  assistant.deepseek = {baseUrl:route === 'local' ? 'http://model.invalid/v1' : '', model:route ? fixtureModel : '', key:''};
  const pairedFacts = route === 'desktop' ? {roles:{assistant:{profile:'deepseek',model:fixtureModel}}} : null;
  const page = await preview.newPage();
  await page.setViewport({width:390,height:844,isMobile:true,hasTouch:true});
  await page.evaluateOnNewDocument(({settings,route,fixtureCard,speechReady}) => {
    const calls = window.fixtureCalls = {permissionChecks:0, permissionRequests:0, captures:0, stops:0, connect:0, submissions:[]};
    window.Android = {
      loadSettings: () => JSON.stringify(settings),
      loadHistory: () => '[]',
      listCards: () => JSON.stringify([fixtureCard]),
      hasMicPermission: () => { calls.permissionChecks++; return speechReady; },
      requestMicPermission: () => { calls.permissionRequests++; },
      beginCapture: () => { calls.captures++; },
      submitCapture: () => { calls.stops++; },
      voiceState: () => '{"state":"IDLE"}',
      pcConnect: () => { calls.connect++; },
      pcConnected: () => route === 'desktop',
      pcState: () => { calls.pcStateReads = (calls.pcStateReads || 0) + 1; return route === 'desktop' ? 'connected' : 'disconnected'; },
      submitText: text => {
        calls.submissions.push(text);
        if (route) return true;
        window.Native.onError('', '请先配置助手的对话模型');
        return false;
      }
    };
  }, {settings,route,fixtureCard,speechReady});
  await page.evaluateOnNewDocument(installModelResolutionFixture, modelResolutionCases, pairedFacts);
  await page.goto(preview.origin + '/?capture=1', {waitUntil:'load'});
  await page.waitForFunction(() => window.fixtureCalls.permissionChecks === 1 && !!window.Native);
  // The former first-launch setup appeared after a 350 ms timer.
  await delay(500);
  assert.equal(await page.$eval('#settingsSheet', el => el.classList.contains('hidden')), true);
  assert.equal(await page.evaluate(() => window.fixtureCalls.permissionRequests), 0);
  return page;
}

async function holdMicrophone(page, observed) {
  const microphone = await page.$('#micBtn');
  const box = await microphone.boundingBox();
  assert(box);
  await page.mouse.move(box.x + box.width / 2, box.y + box.height / 2);
  await page.mouse.down();
  try { await page.waitForFunction(observed); } finally { await page.mouse.up(); }
}

async function sendText(page, text) {
  await page.click('#micBtn');
  await page.waitForSelector('#textInput', {visible:true});
  await page.type('#textInput', text);
  const submitted = await page.evaluate(() => window.fixtureCalls.submissions.length);
  await page.click('#sendBtn');
  // The bubble is painted first; the host submit happens on the next frame.
  await page.waitForFunction(count => window.fixtureCalls.submissions.length > count, {}, submitted);
  await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => setTimeout(resolve, 0))));
  assert.deepEqual(await page.evaluate(() => window.fixtureCalls.submissions), [text]);
}

try {
  const fresh = await open();
  await fresh.click('#tabCards');
  await fresh.waitForFunction(name => document.querySelector('#cardsPage')?.textContent.includes(name), {}, fixtureCard.name);
  await fresh.click('#pcBtn');
  await fresh.waitForSelector('#pcSheet', {visible:true});
  assert((await fresh.evaluate(() => window.fixtureCalls.pcStateReads)) >= 1);
  await fresh.click('#closePc');
  await fresh.click('#tabStream');

  await holdMicrophone(fresh, () => document.querySelector('#toast').textContent.includes('语音录入需要配置语音 API Key'));
  assert.equal(await fresh.evaluate(() => window.fixtureCalls.captures), 0);
  assert.equal(await fresh.evaluate(() => window.fixtureCalls.permissionRequests), 0);
  assert.equal(await fresh.$eval('#settingsSheet', el => el.classList.contains('hidden')), true);
  await sendText(fresh, 'Preserve this draft');
  assert.equal(await fresh.$eval('#textInput', el => el.value), 'Preserve this draft');
  assert.equal(await fresh.$eval('#toast', el => el.textContent.trim()), '请先配置助手的对话模型');
  assert.equal(await fresh.$eval('#settingsSheet', el => el.classList.contains('hidden')), true);
  assert.deepEqual(fresh.previewErrors, []);
  await fresh.close();

  const speech = await open('', true);
  assert.equal(await speech.evaluate(() => window.fixtureCalls.captures), 0);
  await holdMicrophone(speech, () => window.fixtureCalls.captures === 1);
  assert.equal(await speech.evaluate(() => window.fixtureCalls.stops), 1);
  assert.equal(await speech.evaluate(() => window.fixtureCalls.permissionRequests), 0);
  assert.deepEqual(speech.previewErrors, []);
  await speech.close();

  for (const route of ['local', 'desktop']) {
    const page = await open(route);
    await sendText(page, 'Use the ' + route + ' model');
    assert.equal(await page.$eval('#textInput', el => el.value), '');
    assert.deepEqual(page.previewErrors, []);
    await page.close();
  }
  console.log('PASS optional setup, keyless card/PC access, voice-only notice, draft retention, and text submission');
} finally {
  await preview.close();
}
