import assert from 'node:assert/strict';
import {mkdir, writeFile} from 'node:fs/promises';
import path from 'node:path';
import {openPreview, previewTaskActivity} from '../../../support/browser/browser-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';

// The real settings page decides which speech group is visible, and the host record is the only
// owner of the choice. The stub keeps that record in the page so a close/reopen reads it back,
// just as the desktop endpoint does.
const output = path.resolve(process.argv[2] ?? 'build/voice-service-choice-ui');
await mkdir(output, {recursive: true});
const report = {status: 'running', negativeControl: null, scenarios: [], skins: []};

const preview = await openPreview();
try {
  const page = await preview.newPage();
  await page.setViewport({width: 1280, height: 900});
  await page.evaluateOnNewDocument(({settings, activity}) => {
    const voice = {service: 'separate', revision: 0, doubaoVoice: '', credential: ''};
    const local = {
      asr: {endpoint: 'https://asr.example', credentialSet: true, revision: 1},
      tts: {endpoint: 'https://tts.example', credentialSet: true, revision: 1}
    };
    window.__voiceService = voice;
    window.__localApi = local;
    const json = (value, status = 200) => new Response(JSON.stringify(value),
      {status, headers: {'Content-Type': 'application/json'}});
    const native = window.fetch.bind(window);
    window.fetch = (input, init) => {
      const url = new URL(typeof input === 'string' ? input : input.url, location.href);
      if (url.pathname === '/chief/voice-service-settings') {
        const body = JSON.parse(init.body);
        if (body.action === 'save') {
          if (body.revision !== voice.revision) return json({error: '配置已改变，请重新读取'}, 400);
          voice.service = body.service;
          voice.doubaoVoice = body.doubaoVoice;
          if (body.credentialAction === 'replace') voice.credential = body.credential;
          if (body.credentialAction === 'clear') voice.credential = '';
          voice.revision++;
        }
        return json({ok: true, service: voice.service, revision: voice.revision,
          doubaoVoice: voice.doubaoVoice, doubaoCredentialSet: Boolean(voice.credential)});
      }
      if (url.pathname === '/chief/local-api-settings') {
        const body = JSON.parse(init.body);
        return json({ok: true, id: body.id, ...local[body.id]});
      }
      if (['/chief/questions', '/chief/topics', '/chief/directory'].includes(url.pathname)) return json([]);
      if (url.pathname === '/chief/tool-plugins' && init?.method === 'POST') return json({plugins: []});
      if (url.pathname === '/task-harness' && init?.method === 'POST') {
        const body = JSON.parse(init.body);
        if (Object.keys(body).length === 0) return json({kind: 'superagent', active: 'superagent',
          providers: [{id: 'superagent', label: 'SuperAgent'}, {id: 'legacy', label: '旧版 Chief'}]});
      }
      return native(input, init);
    };
    const desktop = () => {
      if (!document.documentElement) return false;
      document.documentElement.classList.add('desktop-client');
      return true;
    };
    if (!desktop()) {
      const observer = new MutationObserver(() => { if (desktop()) observer.disconnect(); });
      observer.observe(document, {childList: true});
    }
    window.Android = {
      loadHistory: () => '[]', listCards: () => '[]',
      installedModelProviders: () => '[]', hasMicPermission: () => true, requestMicPermission: () => {},
      pcState: () => 'disconnected', voiceState: () => '{"state":"IDLE"}',
      updateState: () => 'idle', updateVersion: () => '',
      agentActivity: () => activity, agentActivityHistory: () => activity,
      loadSettings: () => JSON.stringify(settings),
      saveSettings: () => JSON.stringify({version: 1, ok: false, code: 'unavailable'}),
      getAppInfo: () => ''
    };
  }, {settings: previewSettings(), activity: previewTaskActivity()});
  await page.goto(preview.origin + '/?capture=1', {waitUntil: 'networkidle0'});
  await page.waitForSelector('#splash', {hidden: true});
  const status = () => page.$eval('#voiceServiceStatus', el => el.textContent);
  const waitReady = async () => {
    await page.waitForSelector('#settingsSheet:not(.hidden)');
    await page.$eval('#advancedSettings', el => el.open = true);
    await page.waitForFunction(() => document.getElementById('voiceServiceStatus')?.textContent === '已读取保存值');
  };
  const openSettings = async () => {
    await page.click('#settingsBtn');
    await waitReady();
  };
  // The person named the two choices; the page shows exactly these.
  const optionNames = () => page.$$eval('#voiceServiceSelect option', all => all.map(option => option.textContent));
  async function groupHidden(selector) {
    return page.$eval(selector, el => el.hidden || getComputedStyle(el).display === 'none');
  }
  async function saveAndWait(text) {
    // The voice-service choice is saved by the page's single save action, not a separate button.
    await page.waitForSelector('#saveSettings:not([disabled])');
    await page.click('#saveSettings');
    await page.waitForFunction(expected => document.getElementById('voiceServiceStatus')?.textContent === expected, {}, text);
  }

  await openSettings();

  assert.deepEqual(await optionNames(), ['语音与朗读', '实时语音']);
  assert.equal(await page.$eval('#voiceServiceSelect', el => el.value), 'separate');
  assert.equal(await groupHidden('[data-voice-service-panel="doubao"]'), true);
  assert.equal(await groupHidden('[data-local-api="asr"]'), false);
  report.scenarios.push('default choice shows the separate groups');

  for (const skin of ['white_minimal', 'black_minimal', 'handwritten_letter']) {
    const style = await page.evaluate(async skin => {
      document.documentElement.dataset.skin = skin;
      await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
      const value = getComputedStyle(document.getElementById('voiceServiceSelect'));
      return {borderStyle: value.borderTopStyle, borderWidth: value.borderTopWidth,
        radius: value.borderTopLeftRadius, background: value.backgroundImage,
        surface: value.backgroundColor};
    }, skin);
    assert.equal(style.borderStyle, 'solid', skin);
    assert.equal(style.borderWidth, '1px', skin);
    assert.equal(style.radius, '6px', skin);
    assert(!style.background.includes('repeating'), skin + ' no control texture');
    assert(!style.background.includes('url('), skin + ' no control image');
    assert(style.surface !== 'rgba(0, 0, 0, 0)', skin + ' solid surface');
    report.skins.push(skin);
  }
  await page.evaluate(() => { document.documentElement.dataset.skin = 'white_minimal'; });
  report.scenarios.push('three shipped skins keep the shared solid control styling');

  await page.select('#voiceServiceSelect', 'doubao');
  assert.equal(await groupHidden('[data-voice-service-panel="doubao"]'), false);
  assert.equal(await groupHidden('[data-local-api="asr"]'), true);
  assert.equal(await groupHidden('[data-local-api="tts"]'), true);
  await page.$eval('#doubaoApiKey', el => el.value = 'doubao-fixture-key');
  await page.$eval('#doubaoVoice', el => el.value = 'zh_female_fixture');
  await saveAndWait('语音服务已保存');
  let stored = await page.evaluate(() => ({...window.__voiceService}));
  assert.equal(stored.service, 'doubao');
  assert.equal(stored.credential, 'doubao-fixture-key');
  assert.equal(stored.doubaoVoice, 'zh_female_fixture');
  assert.equal(await page.$eval('#doubaoApiKey', el => el.value), '');
  assert.equal(await page.$eval('#doubaoApiKey', el => el.placeholder), '已保存，留空保留');
  report.scenarios.push('choosing Doubao hides the separate groups and saves its key and voice');

  await page.click('#closeSettings');
  await openSettings();
  assert.equal(await page.$eval('#voiceServiceSelect', el => el.value), 'doubao');
  assert.equal(await groupHidden('[data-voice-service-panel="doubao"]'), false);
  assert.equal(await page.$eval('#doubaoVoice', el => el.value), 'zh_female_fixture');
  assert.equal(await page.$eval('#doubaoApiKey', el => el.placeholder), '已保存，留空保留');
  report.scenarios.push('reopening the settings page reads the saved Doubao choice');

  await page.select('#voiceServiceSelect', 'separate');
  await saveAndWait('语音服务已保存');
  stored = await page.evaluate(() => ({...window.__voiceService}));
  assert.equal(stored.service, 'separate');
  assert.equal(stored.credential, 'doubao-fixture-key', 'switching providers keeps the saved key');
  assert.equal(await groupHidden('[data-voice-service-panel="doubao"]'), true);
  assert.equal(await groupHidden('[data-local-api="asr"]'), false);
  assert.equal(await page.$eval('#doubaoApiKey', el => el.placeholder), '已保存，留空保留');
  report.scenarios.push('switching back leaves the Doubao credential saved for later');

  for (const [id, endpoint] of [['asr', 'https://asr.example'], ['tts', 'https://tts.example']]) {
    await page.$eval(`[data-local-api="${id}"]`, el => el.open = true);
    await page.waitForFunction(id => {
      const input = document.querySelector(`[data-local-api="${id}"] [name=endpoint]`);
      return input && !input.disabled;
    }, {}, id);
    assert.equal(await page.$eval(`[data-local-api="${id}"] [name=endpoint]`, el => el.value), endpoint);
  }
  report.scenarios.push('the saved recognition and reading addresses survive the round trip');

  await page.select('#voiceServiceSelect', 'doubao');
  assert.equal(await groupHidden('[data-voice-service-panel="doubao"]'), false);
  assert.equal(await page.$eval('#doubaoApiKey', el => el.placeholder), '已保存，留空保留');
  report.scenarios.push('choosing Doubao again shows the retained credential');

  // Real browser: the realtime chain's words appear in the composer, not the status line. The
  // current sentence is replaced whole, and the settled prefix stays in its own style.
  await page.evaluate(() => { document.documentElement.dataset.voiceService = 'doubao'; });
  // Tentative text is shown only while the microphone is open.
  await page.evaluate(() => window.Native.onVoiceState('LISTENING'));
  await page.evaluate(() => window.Native.onVoicePartial('', '我们在讨论'));
  await page.waitForFunction(() => !document.getElementById('voicePartial').classList.contains('hidden'));
  const partialText = () => page.$eval('#voicePartial', el => ({
    finalized: document.getElementById('voicePartialFinal').textContent,
    tentative: document.getElementById('voicePartialTentative').textContent
  }));
  assert.deepEqual(await partialText(), {finalized: '', tentative: '我们在讨论'});
  await page.evaluate(() => window.Native.onVoicePartial('', '我们在讨论报销单'));
  assert.deepEqual(await partialText(), {finalized: '', tentative: '我们在讨论报销单'},
    'a partial replaces the earlier tentative sentence');
  await page.evaluate(() => window.Native.onVoicePartial('我们在讨论报销单。', '下一句'));
  assert.deepEqual(await partialText(), {finalized: '我们在讨论报销单。', tentative: '下一句'});
  await page.evaluate(() => { document.documentElement.dataset.voiceService = 'separate'; });
  await page.evaluate(() => window.Native.onVoiceState('IDLE'));
  report.scenarios.push('real browser shows the tentative sentence in the composer and settles it in place');

  assert(page.previewErrors.length === 0, page.previewErrors.join('\n'));
  report.status = 'passed';
} catch (error) {
  report.status = 'failed';
  report.error = error.stack || error.message;
  throw error;
} finally {
  await writeFile(path.join(output, 'report.json'), JSON.stringify(report, null, 2) + '\n');
  await preview.close();
}
