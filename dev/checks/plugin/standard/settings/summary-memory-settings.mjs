import assert from 'node:assert/strict';
import {openPreview, previewTaskActivity} from '../../../support/browser/playwright-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';

const preview = await openPreview();
try {
  const page = await preview.newPage({viewport: {width: 1000, height: 800}});
  page.setDefaultTimeout(5500);
  await page.addInitScript(({settings, activity}) => {
    const observer = new MutationObserver(() => {
      if (document.documentElement) {
        document.documentElement.classList.add('desktop-client');
        observer.disconnect();
      }
    });
    observer.observe(document, {childList: true});
    window.Android = {
      loadSettings: () => settings,
      saveSettings: raw => {
        window.savedSettings = raw;
        const parsed = JSON.parse(raw);
        const base = JSON.parse(settings);
        return JSON.stringify({version: 1, ok: true,
          settings: {...base, ...parsed.settings, settingsContext: base.settingsContext, modelSettings: base.modelSettings}});
      },
      loadHistory: () => '[]', agentActivity: () => activity, listCards: () => '[]',
      publicCardPrivacy: () => 'redact-private', voiceState: () => '{"state":"IDLE"}',
      updateState: () => 'idle', getAppInfo: () => '', pcConnected: () => true, requestMicPermission: () => {},
    };
  }, {settings: JSON.stringify(previewSettings()), activity: previewTaskActivity()});
  for (const [pattern, body] of [
    ['**/chief/tool-plugins', {plugins: []}],
    ['**/task-harness', {kind: 'selected', active: null, providers: [], configuration: {roles: {}, tools: []}}],
    ['**/chief/voice-service-settings', {ok: true, service: 'separate', revision: 0, doubaoVoice: '', doubaoCredentialSet: false}],
    ['**/chief/directory', []],
    ['**/chief/questions', []],
    ['**/chief/topics', []],
  ]) await page.route(pattern, route => route.fulfill({json: body}));
  await page.goto(preview.origin, {waitUntil: 'networkidle'});
  await page.click('#settingsBtn');
  await page.click('#settings-page-tab-1');
  await page.click('input[name="pluginGroup"][value="agent"]');
  await page.locator('#summaryMemorySettings').waitFor({state: 'visible'});
  assert.equal(await page.isChecked('#summaryBeforeCut'), true);
  assert.equal(await page.inputValue('#summaryFolder'), '助手记忆');
  await page.uncheck('#summaryBeforeCut');
  await page.fill('#summaryFolder', '我的记忆');
  await page.click('#saveSettings');
  await page.waitForSelector('#settingsSheet', {state: 'hidden'});
  const saved = await page.evaluate(() => JSON.parse(window.savedSettings));
  assert.equal(saved.settings.summaryBeforeCut, false);
  assert.equal(saved.settings.summaryFolder, '我的记忆');
  assert.equal(saved.original.summaryBeforeCut, true);
  assert.equal(saved.original.summaryFolder, '助手记忆');

  const phone = await preview.newPage({viewport: {width: 390, height: 844}, isMobile: true, hasTouch: true});
  await phone.addInitScript(({settings, activity}) => {
    window.Android = {
      loadSettings: () => settings, loadHistory: () => '[]', agentActivity: () => activity, listCards: () => '[]',
      publicCardPrivacy: () => 'redact-private', voiceState: () => '{"state":"IDLE"}',
      updateState: () => 'idle', getAppInfo: () => '', pcConnected: () => true, requestMicPermission: () => {},
    };
  }, {settings: JSON.stringify(previewSettings()), activity: previewTaskActivity()});
  for (const [pattern, body] of [
    ['**/chief/tool-plugins', {plugins: []}],
    ['**/task-harness', {kind: 'selected', active: null, providers: [], configuration: {roles: {}, tools: []}}],
  ]) await phone.route(pattern, route => route.fulfill({json: body}));
  await phone.goto(preview.origin, {waitUntil: 'networkidle'});
  await phone.click('#settingsBtn');
  await phone.click('#settings-page-tab-1');
  await phone.click('input[name="pluginGroup"][value="agent"]');
  assert.equal(await phone.locator('#summaryMemorySettings').isVisible(), false);
  console.log('PASS 摘要设置页开关、文件夹与桌面独占');
} finally {
  await preview.close();
}
