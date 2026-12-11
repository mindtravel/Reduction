import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
import { verifySettingsAppearance } from './settings-appearance-ui.mjs';
import { MODEL_PLUGIN_CATALOG } from '../../../../build/generated/webAssets/js/core/settings-template.js';

const require = createRequire(new URL('../../package.json', import.meta.url));
const providerIds = [...MODEL_PLUGIN_CATALOG.providers.flatMap(({ profiles }) => profiles).map(profile => profile.id), 'custom'];

export async function verifyRoleModelSettings(host, loadSettings, screenshot) {
  const puppeteer = require('puppeteer-core');
  const browser = await puppeteer.launch({
    executablePath: process.env.REDUCTION_TEST_BROWSER || process.env.CHROME_PATH || '/usr/bin/google-chrome',
    headless: true,
    args: ['--no-sandbox', '--disable-dev-shm-usage']
  });
  const roles = [
    ['assistant', 'assistantProfile', 'https://same.example/v1', 'assistant-demo', 'fixture-assistant-key'],
    ['orchestrator', 'orchestratorProfile', 'https://same.example/v1', 'orchestrator-demo', 'fixture-orchestrator-key'],
    ['worker', 'workerPlugin', 'https://worker.example/v1', 'worker-demo', 'fixture-worker-key']
  ];
  try {
    const page = await browser.newPage();
    await page.setViewport({width: 1120, height: 1600, deviceScaleFactor: 1});
    const failures = [];
    page.on('pageerror', error => failures.push(error.message));
    await page.goto(host, {waitUntil:'domcontentloaded'});
    async function openSettings() {
      await page.waitForSelector('#splash', {hidden:true});
      await page.waitForSelector('#settingsBtn', {visible:true});
      await page.click('#settingsBtn');
      await page.waitForSelector('#settingsSheet', {visible:true});
      await page.$$eval('[data-model-role]', panels => panels.forEach(panel => { panel.open = true; }));
    }
    async function setField(id, value) {
      const input = await page.waitForSelector('#' + id, {visible:true});
      await input.click({clickCount:3});
      await input.press('Backspace');
      await input.type(value);
    }
    async function save() {
      await page.click('#saveSettings');
      await page.waitForSelector('#settingsSheet', {hidden:true});
    }

    await openSettings();
    await page.click('#advancedSettings > summary');
    for (const [role, select, baseUrl, model, key] of roles) {
      await page.select('#' + select, 'deepseek');
      await setField(role + 'Base', baseUrl);
      await setField(role + 'Model', model);
      await setField(role + 'Key', key);
    }
    await setField('promptText', 'Fixture assistant instructions');
    await page.select('#orchestratorProfile', 'deepseek');
    assert.equal(await page.$eval('#orchestratorModel', input => input.value), 'orchestrator-demo');
    await save();

    let settings = await loadSettings();
    for (const [role, , baseUrl, model, key] of roles) {
      assert.equal(settings.roleModels[role].plugin, 'deepseek');
      assert.deepEqual(settings.roleModels[role].deepseek, {baseUrl, model, key});
    }
    const assistantVersion = settings.promptLibrary.assistantId;
    assert(assistantVersion);
    await page.reload({waitUntil:'domcontentloaded'});
    await openSettings();
    for (const [role, , baseUrl, model, key] of roles) {
      assert.deepEqual(await page.$$eval([role + 'Base', role + 'Model', role + 'Key'].map(id => '#' + id).join(','),
        inputs => inputs.map(input => input.value)), [baseUrl, model, key]);
    }
    await setField('assistantModel', 'assistant-demo-updated');
    assert.equal(await page.$eval('#promptVersion', select => select.value), assistantVersion);
    await save();
    settings = await loadSettings();
    assert.equal(settings.roleModels.assistant.deepseek.model, 'assistant-demo-updated');
    assert.equal(settings.roleModels.orchestrator.deepseek.model, 'orchestrator-demo');
    assert.equal(settings.roleModels.worker.deepseek.model, 'worker-demo');
    assert.equal(settings.promptLibrary.assistantId, assistantVersion);
    await openSettings();
    for (const [role, select] of roles) {
      const options = await page.$$eval('#' + select + ' option', entries => entries.map(option => option.value));
      assert.deepEqual(options, providerIds);
      await page.select('#' + select, 'deepseek');
    }
    await save();
    const plain = await loadSettings();
    for (const [role] of roles) assert.equal(plain.roleModels[role].plugin, 'deepseek');
    assert.deepEqual(failures, []);
    if (screenshot) {
      await openSettings();
      await page.$eval('[data-model-role="assistant"]', el => el.scrollIntoView({block:'center'}));
      await page.evaluate(() => document.fonts.ready);
      await page.screenshot({path:screenshot});
      await page.close();
      await verifySettingsAppearance(browser, host, loadSettings, screenshot);
    }
    console.log('PASS browser settings independently saved GPT API, GPT-Dot Astra and GPT-Dot Sol and retained the selected Assistant prompt');
  } finally {
    await browser.close();
  }
}
