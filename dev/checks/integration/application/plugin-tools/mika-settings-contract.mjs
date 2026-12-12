import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {openPreview} from '../../../support/browser/browser-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';

const baseUrl = 'http://127.0.0.1:8765';
const token = 'synthetic-ui-test-only';
const row = '[data-tool-plugin="mika-phone"]';
const control = row + ' [role="switch"]';
const field = row + ' [name=token]';
const status = row + ' [data-mika-status]';

function installBridge({settings, baseUrl, token, legacy, rejectToggle}) {
  window.Android = {
    loadSettings: () => JSON.stringify(settings),
    listCards: () => '[]', loadHistory: () => '[]',
    publicCardPrivacy: () => 'redact-private', capabilitySettings: () => '[]',
    getPetLongPressSettings: () => '{"selected":"","options":[]}'
  };
  if (legacy) return;
  const empty = {configured:false, enabled:false, baseUrl, checking:false};
  const state = {...empty};
  const actions = [];
  let checks = 0, polls = 0;
  window.Android.mikaPhoneSettings = raw => {
    const change = JSON.parse(raw);
    actions.push(change.action);
    switch (change.action) {
      case 'status':
        if (state.checking && ++polls === 2) {
          state.checking = false;
          if (checks === 1) state.error = '无法连接本机 Mika';
          else state.message = '已连接 Mika，手机控制助手已就绪';
        }
        break;
      case 'save':
        if (change.baseUrl !== baseUrl || change.token !== token) throw Error('Unexpected synthetic connection payload');
        state.configured = true;
        break;
      case 'check':
        if (!state.configured || state.checking) throw Error('Unexpected duplicate or unconfigured check');
        delete state.error;
        delete state.message;
        state.checking = true;
        checks++;
        polls = 0;
        break;
      case 'toggle':
        if (!state.configured || typeof change.enabled !== 'boolean') throw Error('Unexpected toggle payload');
        if (!rejectToggle) state.enabled = change.enabled;
        break;
      case 'clear':
        delete state.message;
        delete state.error;
        Object.assign(state, empty);
        break;
      default:
        throw Error('Unexpected synthetic Mika action');
    }
    return JSON.stringify(state);
  };
  window.readMikaFixture = () => ({state, actions, checks, polls});
}

async function runSurface(preview, dir, report, legacy, rejectToggle) {
  const name = legacy ? 'legacy' : 'current';
  const result = {id:name, steps:[], screenshots:[], errors:[], status:'running'};
  report.scenarios.push(result);
  const page = await preview.newPage();
  const context = page.browserContext();
  result.errors = page.previewErrors;
  page.setDefaultTimeout(10000);
  page.setDefaultNavigationTimeout(30000);
  const capture = async suffix => {
    const file = name + '-' + suffix + '.png';
    await page.screenshot({path:path.join(dir, file)});
    result.screenshots.push(file);
  };
  const step = async (label, fn) => {
    const record = {label,status:'running'};
    result.steps.push(record);
    try {
      await fn();
      assert.deepEqual(result.errors, []);
      record.status = 'passed';
    } catch (error) {
      record.status = 'failed';
      throw new Error(label + ' — ' + error.message, {cause:error});
    }
  };
  try {
    await page.setViewport({width:390, height:844, deviceScaleFactor:1, isMobile:true, hasTouch:true});
    await page.emulateMediaFeatures([{name:'prefers-reduced-motion', value:'reduce'}]);
    await page.evaluateOnNewDocument(installBridge, {settings:previewSettings(), baseUrl, token, legacy, rejectToggle});
    await page.goto(preview.origin + '/index.html?capture=1', {waitUntil:'load'});
    const tap = async selector => {
      await page.waitForSelector(selector, {visible:true});
      await page.tap(selector);
    };
    const disabled = selector => page.$eval(selector, node => node.disabled);
    const checked = expected => page.waitForFunction((selector, value) =>
      document.querySelector(selector)?.getAttribute('aria-checked') === String(value), {}, control, expected);
    const waitMessage = expected => page.waitForFunction((selector, value) =>
      document.querySelector(selector)?.textContent.includes(value), {}, status, expected);
    const fixture = () => page.evaluate(() => window.readMikaFixture());

    await step('Open Settings and reach Mika from the plugins tab', async () => {
      await tap('#settingsBtn');
      await tap('#settings-page-tab-1');
      await tap('input[name="pluginGroup"][value="agent"]');
      await page.waitForSelector(row + ' h3', {visible:true});
      assert.match(await page.$eval(row + ' h3', heading => heading.innerText), /Mika/);
    });
    if (legacy) {
      await step('Keep the installation guide and other plugins available on older hosts', async () => {
        assert.equal(await page.$(control), null);
        assert.equal(await page.$(field), null);
        const guide = await page.$eval(row + ' a', link => ({text:link.innerText, url:link.href}));
        assert.match(guide.text, /安装与连接指南/);
        assert.match(guide.url, /^https:\/\/github\.com\/wangzan101\/Mika\//);
        assert.equal(await page.$eval('[data-tool-plugin="redact-private"] [role=switch]',
          node => node.getAttribute('aria-checked')), 'true');
        await page.$eval(row, node => node.scrollIntoView({block:'center'}));
        await capture('catalog');
      });
    } else {
      const checkButton = row + ' [data-mika-check]';
      await step('Save the local connection without enabling it or exposing the bearer', async () => {
        await tap(row + ' .plugin-config summary');
        const help = await page.$eval(row + ' .settings-help', node => node.innerText);
        assert.match(help, /设置\s*→\s*高级\s*→\s*连接电脑\s*→\s*Wi-Fi \/ VPN/, 'Show the path to computer access in Mika');
        assert.equal(await page.$eval(row + ' [name=baseUrl]', node => node.value), baseUrl);
        assert.equal(await page.$eval(field, node => node.type), 'password');
        assert(await disabled(checkButton));
        assert(await disabled(control));
        await page.type(field, token);
        await tap(row + ' [data-mika-save]');
        await waitMessage('已保存');
        assert.equal(await page.$eval(field, node => node.value), '');
        assert.equal(await page.$eval(row, (node, value) => node.innerText.includes(value), token), false);
        await checked(false);
        assert.equal(await disabled(checkButton), false);
        assert.equal((await fixture()).state.configured, true);
      });
      await step('Show a failed check, unlock retry and confirm the next check succeeds', async () => {
        await tap(checkButton);
        await waitMessage('正在检查');
        assert(await disabled(checkButton));
        assert(await disabled(control));
        await waitMessage('无法连接本机 Mika');
        assert.equal(await disabled(checkButton), false);
        await capture('failed-check');
        await tap(checkButton);
        await waitMessage('控制助手已就绪');
        const observed = await fixture();
        assert.equal(observed.checks, 2);
        assert.equal(observed.polls, 2);
      });
      await step('Enable Mika and read its state back after revisiting the plugins tab', async () => {
        await tap(control);
        assert.equal((await fixture()).state.enabled, true, 'Host did not retain enablement');
        await checked(true);
        await tap('#settings-page-tab-0');
        const priorReads = (await fixture()).actions.filter(action => action === 'status').length;
        await tap('#settings-page-tab-1');
        await page.waitForFunction(count =>
          window.readMikaFixture().actions.filter(action => action === 'status').length > count, {}, priorReads);
        await checked(true);
        assert.equal(await page.$eval(field, node => node.value), '');
        await page.$eval(control, node => node.scrollIntoView({block:'center'}));
        await capture('enabled');
      });
      await step('Clear the saved connection and revoke further use', async () => {
        await tap(row + ' [data-mika-clear]');
        await waitMessage('已清除');
        await checked(false);
        assert(await disabled(control));
        assert(await disabled(checkButton));
        const observed = await fixture();
        assert.deepEqual(observed.state, {configured:false, enabled:false, baseUrl, checking:false});
        assert.deepEqual(observed.actions.filter(action => action !== 'status'), ['save','check','check','toggle','clear']);
        result.bridge = observed;
      });
    }
    result.status = 'passed';
  } catch (error) {
    result.status = 'failed';
    result.error = error.message;
    await capture('failure').catch(() => {});
    throw error;
  } finally {
    await context.close();
  }
}

const [destination, mode, ...extra] = process.argv.slice(2);
if (extra.length || mode && mode !== '--reject-toggle') throw Error('Usage: node mika-settings-contract.mjs [evidence-dir] [--reject-toggle]');
const dir = destination ? path.resolve(destination) : await fs.mkdtemp(path.join(os.tmpdir(), 'reduction-mika-contract-'));
await fs.mkdir(dir, {recursive:true});
assert.equal((await fs.readdir(dir)).length, 0, 'Use a new or empty evidence directory');
const reportPath = path.join(dir, 'report.json');
const report = {schema:1, fixture:'synthetic Android bridge', negativeControl:mode || null, status:'running', scenarios:[]};
await fs.writeFile(reportPath, JSON.stringify(report), {flag:'wx'});
console.log('Mika settings evidence: ' + dir);
let preview;
try {
  preview = await openPreview();
  report.browser = await preview.browser.version();
  for (const legacy of [false, true]) await runSurface(preview, dir, report, legacy, mode === '--reject-toggle');
  report.status = 'passed';
  console.log('PASS Mika settings, failed check/retry, enablement, revocation and legacy host');
} catch (error) {
  report.status = 'failed';
  report.error = error.message;
  throw error;
} finally {
  try { await preview?.close(); }
  finally { await fs.writeFile(reportPath, JSON.stringify(report, null, 2) + '\n'); }
}
