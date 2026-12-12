import assert from 'node:assert/strict';
import {readFile, mkdir, writeFile} from 'node:fs/promises';
import path from 'node:path';
import {openPreview} from '../../support/browser/browser-fixture.mjs';
import {previewSettings} from '../../support/browser/settings-fixture.mjs';

const [traceFile, destination, selectedCase] = process.argv.slice(2);
assert(traceFile && destination, 'Usage: android-update-feedback.mjs <manual-feedback.json> <evidence> [case-id]');
const native = JSON.parse(await readFile(traceFile, 'utf8'));
assert.equal(native.producer, 'UpdateControllerTest');
const cases = native.cases.filter(row => !selectedCase || row.id === selectedCase);
assert(cases.length > 0);
await mkdir(destination, {recursive:true});
const report = {status:'running', source:'actual UpdateControllerTest event receipts',
  viewSetup:'real settingsBtn and settingsUpdate entry', cases:[], errors:[], pageErrorDetails:[]};
const preview = await openPreview();
let activePage;
try {
  for (const width of [390, 1440]) {
    for (const receipt of cases) {
      const page = await preview.newPage();
      activePage = page;
      page.on('pageerror', error => report.pageErrorDetails.push({message:error.message, stack:error.stack}));
      await page.setViewport({width, height:844, isMobile:width === 390, hasTouch:true});
      await page.setUserAgent('Mozilla/5.0 (Linux; Android 16) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36');
      await page.evaluateOnNewDocument(({settings, receipt}) => {
        window.updateFeedback = {receipt, state:receipt.before, checks:0, installs:0, done:false, views:[]};
        const fixture = window.updateFeedback;
        fixture.deliver = () => {
          for (const event of receipt.events) {
            if (event.wire === 'onUpdateState') fixture.state = event.arguments[0];
            window.Native[event.wire](...event.arguments);
            const button = document.getElementById('settingsUpdate');
            fixture.views.push({wire:event.wire, label:button.textContent, disabled:button.disabled});
          }
          fixture.done = true;
        };
        window.Android = {
          loadSettings:() => JSON.stringify(settings),
          listCards:() => '[]', loadHistory:() => '[]',
          hasMicPermission:() => true, setWakeWordEnabled:() => true,
          requestBluetoothPermission:() => {},
          updateState:() => fixture.state,
          updateVersion:() => receipt.version,
          checkUpdate:() => { fixture.checks++; queueMicrotask(fixture.deliver); },
          installUpdate:() => { fixture.installs++; },
        };
      }, {settings:previewSettings({wakeWordEnabled:false}), receipt});
      let navigations = 0;
      page.on('framenavigated', frame => { if (frame === page.mainFrame()) navigations++; });
      await page.goto(preview.origin + '/?capture=1', {waitUntil:'load'});
      await page.waitForSelector('#splash', {hidden:true});
      assert.deepEqual(page.previewErrors, [], 'UI fixture bootstrap');
      await page.evaluate(() => {
        const receipt = window.updateFeedback.receipt;
        window.Native.onUpdateState(receipt.before, receipt.version, 0);
      });
      await page.click('#settingsBtn');
      assert.deepEqual(page.previewErrors, [], 'Opening the settings view');
      await page.waitForSelector('#settingsUpdate', {visible:true});
      await page.$eval('#settingsUpdate', button => button.scrollIntoView({block:'center', behavior:'instant'}));
      const baselineNavigations = navigations;
      let trigger;
      if (!receipt.manual) {
        trigger = 'automatic-native-result';
        await page.evaluate(() => window.updateFeedback.deliver());
      } else if (receipt.before === 'ready') {
        trigger = 'native-recheck-of-ready-package';
        await page.evaluate(() => window.Android.checkUpdate());
      } else {
        trigger = receipt.joined ? 'click-while-automatic-check-is-pending' : 'settings-button-click';
        if (receipt.joined) await page.evaluate(() => { window.updateFeedback.state = 'checking'; });
        await page.click('#settingsUpdate');
      }
      await page.waitForFunction(() => window.updateFeedback.done);
      const observed = await page.evaluate(() => {
        const button = document.getElementById('settingsUpdate');
        const toast = document.getElementById('toast');
        return {
          label:button.textContent, disabled:button.disabled,
          pillHidden:document.getElementById('updatePill').classList.contains('hidden'),
          toast:toast.classList.contains('hidden') ? '' : toast.textContent,
          checks:window.updateFeedback.checks, installs:window.updateFeedback.installs,
          views:window.updateFeedback.views,
        };
      });
      const expected = {
        'up-to-date':'已检查，暂无可用更新',
        idle:'检查并自动下载更新',
        error:'重试下载更新',
        ready:('安装更新 ' + receipt.version).trim(),
      }[receipt.state];
      const sample = {id:receipt.id, width, trigger, ...observed, status:'observed'};
      report.cases.push(sample);
      if (['manual-equal', 'manual-error', 'no-channel', 'joined-current', 'joined-error', 'ready-rechecked'].includes(receipt.id)) {
        await page.screenshot({path:path.join(destination, receipt.id + '-' + width + '.png')});
      }
      assert.equal(observed.label, expected, receipt.id + ' completion feedback');
      assert.equal(observed.disabled, false, receipt.id + ' must allow the next explicit action');
      assert.equal(observed.installs, 0, receipt.id + ' must not install itself');
      assert.equal(observed.checks, receipt.manual ? 1 : 0);
      assert.equal(observed.pillHidden, receipt.state !== 'ready');
      const errors = receipt.events.filter(event => event.wire === 'onUpdateError');
      assert.equal(observed.toast, errors.at(-1)?.arguments[0] ?? '');
      assert.equal(navigations, baselineNavigations, receipt.id + ' must not reload the page');
      assert.deepEqual(page.previewErrors, []);
      if (receipt.id === 'ready-restored') {
        await page.click('#settingsUpdate');
        assert.equal(await page.evaluate(() => window.updateFeedback.installs), 1);
      }
      Object.assign(sample, {status:'passed', reloads:0});
      await page.browserContext().close();
    }
  }
  report.status = 'passed';
  console.log(JSON.stringify({status:report.status, cases:report.cases.length}));
} catch (error) {
  report.status = 'failed';
  report.errors.push(error.message);
  if (activePage && !activePage.isClosed()) {
    report.pageErrors = activePage.previewErrors;
    report.visibleState = await activePage.evaluate(() => ({
      updateButton:document.getElementById('settingsUpdate')?.outerHTML ?? null,
      userAgent:navigator.userAgent,
      nativeCheckType:typeof window.Android?.checkUpdate,
      nativeState:window.updateFeedback?.state,
    }));
    await activePage.screenshot({path:path.join(destination, 'failure.png')});
  }
  throw error;
} finally {
  await preview.close();
  await writeFile(path.join(destination, 'report.json'), JSON.stringify(report, null, 2) + '\n');
}
