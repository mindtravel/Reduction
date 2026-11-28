import assert from 'node:assert/strict';
import {existsSync} from 'node:fs';
import {mkdtemp, rm} from 'node:fs/promises';
import {createRequire} from 'node:module';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {test} from 'node:test';
import fixture from '../../support/desktop/isolated-host.cjs';

const require = createRequire(new URL('../../package.json', import.meta.url));

// Run after :platform:windows:installDist. The real desktop host opens a disposable library on its own port.
test('关闭再打开授权窗口，可在真实后端作废同一连接码', async () => {
  const executablePath = [process.env.REDUCTION_TEST_BROWSER, process.env.CHROME_PATH,
    'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe', '/usr/bin/google-chrome', '/usr/bin/chromium']
    .find(file => file && existsSync(file));
  assert.ok(executablePath, '设置 CHROME_PATH 指向 Chromium');
  const home = await mkdtemp(join(tmpdir(), 'reduction-invitation-host-'));
  let host, browser;
  try {
    host = await fixture.open(home, undefined, {...process.env, HOME:home, USERPROFILE:home, CODEX_HOME:join(home, '.codex')});
    browser = await require('puppeteer-core').launch({executablePath, headless:true, pipe:true});
    const page = await browser.newPage();
    await page.goto(host.base, {waitUntil:'domcontentloaded'});
    await page.waitForSelector('#splash', {hidden:true});
    await page.click('#settingsBtn');
    const open = () => page.click('#desktopPhoneAssistant');
    const status = () => host.post('/chief/phone-assistant-settings', {action:'status'});
    await open();
    await page.click('aria/连接手机并共享 Assistant 权限[role="button"]');
    const field = 'dialog[open] input[aria-label="一次性连接码"]';
    await page.waitForFunction(selector => document.querySelector(selector)?.value.length === 32, {}, field);
    const code = await page.$eval(field, el => el.value);
    await page.click('aria/关闭[role="button"]');
    await page.waitForFunction(() => document.querySelector('dialog input[aria-label="一次性连接码"]').value === '');
    const closed = await status();
    assert.equal(closed.invitationPending, true);
    assert.equal(closed.paired, false);
    assert.ok(!JSON.stringify(closed).includes(code), '授权状态不应返回明文连接码');

    await open();
    await page.waitForSelector('aria/作废连接码[role="button"]', {visible:true});
    assert.ok(await page.$eval(field, el => el.hidden && el.value === ''));
    assert.ok(await page.$eval('dialog[open] canvas', el => el.hidden && !el.width && !el.height));
    await page.click('aria/作废连接码[role="button"]');
    await page.waitForFunction(() => document.querySelector('.desktop-phone-invitation [role="status"]').textContent === '连接码已作废');
    assert.equal((await status()).invitationPending, false);
  } finally {
    await Promise.all([browser?.close(), host?.close()]);
    await rm(home, {recursive:true, force:true});
  }
});
