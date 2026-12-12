import assert from 'node:assert/strict';
import {createRequire} from 'node:module';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {openPreview} from '../../../support/browser/browser-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';

const [destination, negativeControl, ...extra] = process.argv.slice(2);
if (extra.length || (negativeControl && negativeControl !== '--remove-settings-name')) {
  throw Error('Usage: node accessibility-contract.mjs [evidence-directory] [--remove-settings-name]');
}
const dir = destination ? path.resolve(destination) : await fs.mkdtemp(path.join(os.tmpdir(), 'reduction-a11y-'));
await fs.mkdir(dir, {recursive:true});
const axePath = createRequire(import.meta.url).resolve('axe-core/axe.min.js');
const tags = ['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa', 'wcag22a', 'wcag22aa'];
const report = {status:'running', negativeControl:negativeControl || null, tags, scenarios:[], pageErrors:[]};
let preview, page, current;

function scenario(id) {
  current = {id, status:'running', names:[], focus:[], violations:[], failures:[]};
  report.scenarios.push(current);
}

async function scan() {
  const result = await page.evaluate(async tags => {
    const audit = await window.axe.run(document, {runOnly:{type:'tag', values:tags}});
    const rules = entries => entries.map(({id, impact, helpUrl, nodes}) => ({
      id, impact, helpUrl, nodes:nodes.map(({target, failureSummary}) => ({target, failureSummary}))
    }));
    return {engine:audit.testEngine, violations:rules(audit.violations), incomplete:rules(audit.incomplete),
      passedRules:audit.passes.map(rule => rule.id)};
  }, tags);
  Object.assign(current, result);
  assert(result.passedRules.length, 'axe found no applicable passing rules');
  if (result.violations.length) {
    current.failures.push('WCAG violations: ' + result.violations.map(rule => rule.id).join(', '));
    await screenshotFailure();
  }
}

async function accessible(id, role, expected) {
  const el = await page.waitForSelector('#' + id, {visible:true});
  const ax = await page.accessibility.snapshot({root:el, interestingOnly:false});
  await el.dispose();
  current.names.push({id, role:ax?.role, name:ax?.name});
  if (ax?.role !== role || ax?.name !== expected) {
    current.failures.push('#' + id + ' expected ' + role + ' "' + expected + '", got ' + JSON.stringify([ax?.role, ax?.name]));
    await screenshotFailure();
  }
}

async function pressTab(back = false) {
  if (back) await page.keyboard.down('Shift');
  try { await page.keyboard.press('Tab'); }
  finally { if (back) await page.keyboard.up('Shift'); }
}

async function tabTo(id, back = false) {
  for (let i = 0; i < 40; i++) {
    if (await page.evaluate(id => document.activeElement.id === id, id)) return;
    await pressTab(back);
  }
  throw Error('Cannot reach #' + id + ' using ' + (back ? 'Shift+Tab' : 'Tab'));
}

async function focus(label, expected) {
  const state = await page.evaluate(() => {
    const el = document.activeElement, css = getComputedStyle(el), bounds = el.getBoundingClientRect();
    return {id:el.id, insideSettings:!!el.closest('#settingsSheet'), focusVisible:el.matches(':focus-visible'),
      outline:css.outline, paintedOutline:parseFloat(css.outlineWidth) > 0 && !['none','hidden'].includes(css.outlineStyle) &&
        !/^(transparent|rgba\([^)]*,\s*0\))$/.test(css.outlineColor),
      inViewport:bounds.bottom > 0 && bounds.top < innerHeight && bounds.left < innerWidth && bounds.right > 0};
  });
  current.focus.push({label,...state});
  if (expected) assert.equal(state.id, expected, label);
  assert(state.focusVisible && state.paintedOutline && state.inViewport, 'Keyboard focus indicator missing: ' + label);
  return state;
}

async function screenshotFailure() {
  if (page && current && !current.screenshot) {
    const filename = current.id + '-failure.png';
    await page.screenshot({path:path.join(dir, filename)});
    current.screenshot = filename;
  }
}

async function finishScenario() {
  current.status = current.failures.length ? 'failed' : 'passed';
  if (current.failures.length) await screenshotFailure();
}

try {
  preview = await openPreview();
  report.browser = await preview.browser.version();
  page = await preview.newPage();
  report.pageErrors = page.previewErrors;
  page.setDefaultTimeout(10000);
  page.setDefaultNavigationTimeout(30000);
  await page.setViewport({width:390, height:844, deviceScaleFactor:1});
  await page.emulateMediaFeatures([{name:'prefers-reduced-motion', value:'reduce'}]);
  await page.evaluateOnNewDocument(settings => {
    window.Android = {
      loadSettings:() => JSON.stringify(settings), listCards:() => '[]', loadHistory:() => '[]',
      publicCardPrivacy:() => 'redact-private', capabilitySettings:() => '[]',
      getPetLongPressSettings:() => '{"selected":"","options":[]}'
    };
  }, previewSettings());

  scenario('chat');
  await page.goto(preview.origin + '/index.html?capture=1', {waitUntil:'load'});
  await page.waitForSelector('#splash', {hidden:true});
  await page.addScriptTag({path:axePath});
  if (negativeControl === '--remove-settings-name') {
    await page.$eval('#settingsBtn', button => button.removeAttribute('aria-label'));
  }
  await scan();
  await accessible('settingsBtn', 'button', '设置');
  await accessible('micBtn', 'button', '长按说话，轻点出键盘');
  await accessible('pcPill', 'button', '未连接 电脑连接状态');
  await page.evaluate(() => {
    window.Native.onPcConnection('connected');
    window.Native.onUpdateState('ready', '1.0', 100);
  });
  await accessible('pcPill', 'button', '检查中 电脑连接状态');
  await page.evaluate(() => {
    window.__pcCheck = {state:'connected', transport:'ssh', sshConnected:true,
      generation:1, checkedAt:Date.now(), message:''};
    window.__pcCheckExpiry = performance.now() + 15000;
    window.Android.pcState = () => window.__pcCheck.state;
    window.Android.pcConnectionStatus = () => JSON.stringify({...window.__pcCheck,
      validForMs:Math.max(0, window.__pcCheckExpiry - performance.now())});
    window.Native.onPcConnection('connected');
  });
  await accessible('pcPill', 'button', '已验证 电脑连接状态');
  await page.evaluate(() => {
    window.__pcCheckExpiry = performance.now() - 1;
    window.Native.onPcConnection('connected');
  });
  await accessible('pcPill', 'button', '检查中 电脑连接状态');
  await accessible('updatePill', 'button', '可更新 软件更新');
  await page.evaluate(() => {
    window.__pcCheck = {state:'disconnected', transport:'ssh', sshConnected:false,
      generation:2, checkedAt:null, message:''};
    window.Native.onPcConnection('offline');
    window.Native.onUpdateState('idle', '', 0);
  });
  await tabTo('micBtn');
  await focus('Tab to microphone', 'micBtn');
  await page.keyboard.press('Enter');
  await page.waitForFunction(() => document.activeElement.id === 'textInput');
  await focus('Keyboard activation opens the composer', 'textInput');
  await tabTo('settingsBtn', true);
  await focus('Return to settings button', 'settingsBtn');
  await finishScenario();

  scenario('settings');
  await page.keyboard.press('Enter');
  await page.waitForSelector('#settingsSheet', {visible:true});
  await focus('Opening the modal transfers focus inside', 'closeSettings');
  await scan();
  await accessible('settingsSheet', 'dialog', '设置');
  await accessible('closeSettings', 'button', '关闭');
  await accessible('saveSettings', 'button', '保存');
  await accessible('languageSelect', 'combobox', '界面语言');
  await pressTab(true);
  await focus('Move to first modal control', 'saveSettings');
  await pressTab(true);
  const last = await focus('Reverse Tab stays inside the modal');
  assert(last.insideSettings && last.id !== 'saveSettings', 'Reverse Tab escaped the settings modal');
  await pressTab();
  await focus('Forward Tab wraps to first modal control', 'saveSettings');
  await tabTo('settings-page-tab-0');
  await page.keyboard.press('ArrowRight');
  await focus('ArrowRight activates Plugins', 'settings-page-tab-1');
  await accessible('settings-page-tab-1', 'tab', '插件');
  assert(await page.$eval('#settings-page-tab-1', tab => tab.getAttribute('aria-selected') === 'true' &&
    !document.getElementById(tab.getAttribute('aria-controls')).hidden), 'Plugins tab must reveal its associated panel');
  await page.keyboard.press('ArrowLeft');
  await tabTo('settingsPc');
  await page.keyboard.press('Enter');
  await page.waitForSelector('#pcSheet', {visible:true});
  await focus('Opening computer connection moves focus into its sheet', 'closePc');
  await accessible('closePc', 'button', '返回设置');
  await page.keyboard.press('Escape');
  await page.waitForSelector('#settingsSheet', {visible:true});
  await focus('Returning to settings restores its connection control', 'settingsPc');
  await page.keyboard.press('Escape');
  await page.waitForSelector('#settingsSheet', {hidden:true});
  await focus('Dismissal restores focus to the opener', 'settingsBtn');
  assert.deepEqual(page.previewErrors, [], 'Page or asset errors');
  await finishScenario();
  report.status = report.scenarios.some(s => s.status === 'failed') ? 'failed' : 'passed';
} catch (error) {
  report.status = 'failed';
  report.error = error.message;
  if (current) {
    current.status = 'failed';
    current.failures.push(error.message);
    await screenshotFailure().catch(err => { current.screenshotError = err.message; });
  }
} finally {
  try { await preview?.close(); }
  finally { await fs.writeFile(path.join(dir, 'report.json'), JSON.stringify(report, null, 2) + '\n'); }
}
console.log('Accessibility ' + report.status + ' — ' + dir);
if (report.status !== 'passed') {
  console.error(report.error || report.scenarios.flatMap(s => s.failures).join('\n'));
  process.exitCode = 1;
}
