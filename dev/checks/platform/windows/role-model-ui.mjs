import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
import { verifySettingsAppearance } from './settings-appearance-ui.mjs';

const require = createRequire(new URL('../../package.json', import.meta.url));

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
      await page.select('#' + select, 'dsh');
      await setField(role + 'Base', baseUrl);
      await setField(role + 'Model', model);
      await setField(role + 'Key', key);
    }
    await setField('promptText', 'Fixture assistant instructions');
    await page.select('#orchestratorProfile', 'dot-astra');
    await page.waitForSelector('[data-model-role="orchestrator"] [data-model-api]', {hidden:true});
    await page.select('#orchestratorProfile', 'dsh');
    assert.equal(await page.$eval('#orchestratorModel', input => input.value), 'orchestrator-demo');
    await save();

    let settings = await loadSettings();
    for (const [role, , baseUrl, model, key] of roles) {
      assert.equal(settings.roleModels[role].plugin, 'dsh');
      assert.deepEqual(settings.roleModels[role].dsh, {baseUrl, model, key});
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
    assert.equal(settings.roleModels.assistant.dsh.model, 'assistant-demo-updated');
    assert.equal(settings.roleModels.orchestrator.dsh.model, 'orchestrator-demo');
    assert.equal(settings.roleModels.worker.dsh.model, 'worker-demo');
    assert.equal(settings.promptLibrary.assistantId, assistantVersion);
    await openSettings();
    for (const [, select] of roles) {
      const options = await page.$$eval('#' + select + ' optgroup[label="GPT"] option',
        entries => entries.map(option => option.value));
      assert.deepEqual(options, [
        'chatgpt', 'codex-sol', 'codex-astra', 'codex-6-1-terra', 'codex-6-1-sol',
        'codex-6-astra', 'codex-6-sol', 'codex-6-luna',
        'codex-5-6-sol', 'codex-5-6-terra', 'codex-5-6-luna',
        'dot-astra', 'dot-sol', 'dot-6-astra'
      ]);
    }
    await page.select('#assistantProfile', 'codex-sol');
    await page.select('#orchestratorProfile', 'codex-astra');
    await save();
    const plain = await loadSettings();
    assert.equal(plain.roleModels.assistant.plugin, 'codex-sol');
    assert.equal(plain.roleModels.orchestrator.plugin, 'codex-astra');
    await openSettings();
    for (const [role, select] of roles) {
      await page.select('#' + select, 'dot-6-astra');
      await page.waitForSelector('[data-model-role="' + role + '"] [data-model-api]', {hidden:true});
    }
    await save();
    const legacy = await loadSettings();
    for (const [role] of roles) assert.equal(legacy.roleModels[role].plugin, 'dot-6-astra');
    await openSettings();
    await page.select('#assistantProfile', 'dot-sol');
    await page.select('#orchestratorProfile', 'dot-astra');
    for (const role of ['assistant', 'orchestrator']) {
      await page.waitForSelector('[data-model-role="' + role + '"] [data-model-api]', {hidden:true});
    }
    await page.select('#workerPlugin', 'chatgpt');
    await setField('workerBase', 'https://api.openai.com/v1');
    await setField('workerModel', 'fixture-direct-gpt');
    await setField('workerKey', 'fixture-direct-key');
    await page.select('#workerPlugin', 'dot-sol');
    await page.select('#workerPlugin', 'chatgpt');
    assert.equal(await page.$eval('#workerModel', input => input.value), 'fixture-direct-gpt');
    await save();
    settings = await loadSettings();
    assert.equal(settings.roleModels.assistant.plugin, 'dot-sol');
    assert.equal(settings.roleModels.orchestrator.plugin, 'dot-astra');
    assert.equal(settings.roleModels.worker.plugin, 'chatgpt');
    assert.equal(settings.roleModels.worker.chatgpt.model, 'fixture-direct-gpt');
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
