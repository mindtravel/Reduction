import assert from 'node:assert/strict';
import {existsSync} from 'node:fs';
import {createRequire} from 'node:module';
import test from 'node:test';
import {currentAssets} from '../../../support/browser/read-asset.mjs';

const assets = await currentAssets();
const require = createRequire(new URL('../../../package.json', import.meta.url));
const origin = 'http://phone-invitation-audit.invalid';
const modulePath = '/js/features/settings/desktop-phone-assistant.js';
const modules = new Set([modulePath, '/js/ui/device-status.js', '/js/features/settings/desktop-phone-invitation.js',
  '/js/features/settings/pairing-qr.js', '/vendor/qrcode-generator/qrcode.mjs']);
const entry = assets.get('index.html').toString('utf8')
  .match(/<button\b[^>]*\bid="desktopPhoneAssistant"[^>]*>[\s\S]*?<\/button>/)?.[0];

test('Windows 手机连接码在授权窗口关闭后仍可作废', async t => {
  assert.ok(entry, '正式设置页的手机委派授权入口应存在');
  const puppeteer = require('puppeteer-core');
  const executablePath = [process.env.REDUCTION_TEST_BROWSER, process.env.CHROME_PATH, process.env.CHROME,
    'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe', '/usr/bin/google-chrome', '/usr/bin/chromium']
    .find(path => path && existsSync(path));
  assert.ok(executablePath, '设置 CHROME_PATH 指向 Chromium，或安装 Microsoft Edge');
  const browser = await puppeteer.launch({executablePath, headless:true, pipe:true});
  t.after(() => browser.close());
  const page = await browser.newPage();
  page.setDefaultTimeout(5000);
  const errors = [];
  page.on('pageerror', e => errors.push(e.message));
  let sequence = 0;
  let invitation;
  const actions = [];
  const live = () => Boolean(invitation && invitation.expires > Date.now());

  // Intercept every browser request. Only the UI modules are real; the host's five-minute
  // invitation and cancel operation live entirely in this test process.
  await page.setRequestInterception(true);
  page.on('request', async request => {
    try {
      const {origin: requestedOrigin, pathname} = new URL(request.url());
      if (requestedOrigin !== origin) throw Error('unexpected origin');
      if (pathname === '/') {
        const body = '<!doctype html><meta charset="utf-8">' + entry +
          '<script type="module">import {start} from "' + modulePath + '";start()</script>';
        return await request.respond({status:200, contentType:'text/html; charset=utf-8', body});
      }
      if (modules.has(pathname)) {
        const body = assets.get(pathname.slice(1));
        return await request.respond({status:200, contentType:'text/javascript; charset=utf-8', body});
      }
      if (pathname === '/favicon.ico') return await request.respond({status:204});
      assert.equal(request.method(), 'POST');
      assert.equal(request.headers()['x-reduction'], '1');
      const {action} = JSON.parse(request.postData());
      let result;
      if (pathname === '/chief/phone-assistant-settings' && action === 'status') {
        result = {paired:false, peer:'', invitationPending:live()};
      } else if (pathname === '/chief/phone-invitation' && action === 'create') {
        const code = (++sequence).toString(16).padStart(32, '0');
        invitation = {code, expires:Date.now() + 300_000};
        actions.push(action);
        result = {code};
      } else if (pathname === '/chief/phone-invitation' && action === 'cancel') {
        invitation = undefined;
        actions.push(action);
        result = {ok:true};
      } else {
        throw Error('unsupported fixture request ' + pathname + ' ' + action);
      }
      await request.respond({status:200, contentType:'application/json', body:JSON.stringify(result)});
    } catch (error) {
      errors.push(error.message);
      await request.abort().catch(() => {});
    }
  });
  await page.goto(origin);
  await page.waitForSelector('#desktopPhoneAssistantDialog');

  async function open() {
    await page.click('#desktopPhoneAssistant');
    await page.waitForFunction(() => {
      const dialog = document.querySelector('#desktopPhoneAssistantDialog[open]');
      const status = dialog?.querySelector('[role="status"]');
      return status?.textContent === '请先配对手机的个人库';
    });
  }
  async function issue() {
    await page.click('aria/连接手机并共享 Assistant 权限[role="button"]');
    await page.waitForFunction(() => Boolean(document.querySelector('input[aria-label="一次性连接码"]')?.value));
    assert.ok(live());
  }
  async function cancel() {
    await page.click('aria/作废连接码[role="button"]');
    await page.waitForFunction(() => document.querySelector('.desktop-phone-invitation [role="status"]')
      ?.textContent === '连接码已作废');
    assert.equal(live(), false, '服务应已撤销邀请');
  }
  async function close() {
    await Promise.all([
      page.evaluate(() => new Promise(resolve => document.querySelector('dialog')
        .addEventListener('close', () => resolve(true), {once:true}))),
      page.click('aria/关闭[role="button"]')
    ]);
  }
  await t.test('正对照 · 在生成窗口直接作废', async () => {
    await open();
    await issue();
    await cancel();
    await close();
    assert.deepEqual(actions, ['create', 'cancel']);
    assert.deepEqual(errors, []);
  });
  await t.test('重新打开 · 可结束同一份尚未过期的邀请', async context => {
    await open();
    await issue();
    const issuedCode = invitation.code;
    await close();
    await open();
    async function assertSecretCleared() {
      const cleared = await page.evaluate(() => {
        const dialog = document.querySelector('dialog[open]');
        const field = dialog.querySelector('[aria-label="一次性连接码"]');
        const qr = dialog.querySelector('canvas');
        return field.hidden && field.value === '' && qr.hidden && qr.width === 0 && qr.height === 0;
      });
      assert.ok(cleared, '已关闭窗口的连接码及二维码不得重新显示');
    }
    await assertSecretCleared();
    await page.reload();
    await page.waitForSelector('#desktopPhoneAssistantDialog');
    await open();
    await assertSecretCleared();
    const cancelAvailable = await page.evaluate(() => Array.from(document.querySelectorAll('dialog[open] button'))
      .some(button => button.textContent.trim() === '作废连接码' && button.checkVisibility() && !button.disabled));
    const outstanding = live();
    context.diagnostic(JSON.stringify({actions:[...actions], invitationActiveAfterReopen:outstanding, cancelAvailable}));
    assert.deepEqual(errors, []);
    assert.ok(outstanding, '收起授权窗口后，已生成的连接码应继续有效至作废、兑换或过期');
    assert.equal(invitation.code, issuedCode, '重开窗口不应生成另一份邀请');
    assert.ok(cancelAvailable, '模拟服务仍持有原邀请，但重新打开的授权窗口无法作废该邀请');
    await cancel();
    await close();
    await open();
    assert.equal(await page.$('aria/作废连接码[role="button"]'), null);
    assert.equal(sequence, 2, '撤销不应依赖生成新码');
    assert.deepEqual(actions, ['create', 'cancel', 'create', 'cancel']);
  });
});
