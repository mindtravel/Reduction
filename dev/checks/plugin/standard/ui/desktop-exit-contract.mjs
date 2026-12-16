// Settings-page exit entry: flushes local drafts, asks once with backend pending items, and
// sends the same POST /exit path. Specification: docs/app/desktop.md (完整退出).
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { openPreview, previewTaskActivity } from '../../../support/browser/playwright-fixture.mjs';
import { previewSettings } from '../../../support/browser/settings-fixture.mjs';
import { readDocumentedMachine } from '../../../support/model/documented-machine.mjs';

const here = path.dirname(fileURLToPath(import.meta.url));
const dir = path.resolve(process.argv[2] || path.join(here, 'screenshots/desktop-exit'));
await fs.mkdir(dir, { recursive: true });
const report = { schema: 1, status: 'running', negativeControl: null,
  specification: 'docs/app/desktop.md', scenarios: [] };
await fs.writeFile(path.join(dir, 'report.json'), JSON.stringify(report, null, 2));

const labels = { EX01: '没有待处理工作时收到退出请求', EX02: '有任务、待核对写入或录音时收到退出请求',
  EX03: '用户取消退出', EX04: '用户选择仍然退出', EX05: '正常关闭信号或启动器停止命令',
  EX06: '还有子进程或数据库未收尾', EX07: '子进程退出、数据库关闭并释放目录锁',
  EX08: '后台超时由启动器结束自己记录的进程' };
const { machine } = await readDocumentedMachine(new URL('../../../../../docs/app/desktop.md', import.meta.url),
  { section: '退出状态机', labels });

const preview = await openPreview();
try {
  const page = await preview.newPage({ viewport: { width: 1100, height: 900 } });
  page.setDefaultTimeout(7000);
  await page.route('**/task-harness', route => route.fulfill({ json: { providers: [] } }));
  await page.route('**/chief/directory', route => route.fulfill({ json: { protocol: 'superagent-workspace-v1', workspaces: [] } }));
  await page.route('**/chief/voice-service-settings', route => route.fulfill({ json: {} }));
  await page.route('**/chief/tool-plugins', route => route.fulfill({ json: { plugins: [] } }));
  await page.route('**/capture/v2/microphones', route => route.fulfill({ json: { selected: 'system', devices: [{ id: 'system', name: '系统默认' }] } }));
  await page.addInitScript(({ settings, activity }) => {
    const mark = () => {
      if (!document.documentElement) return false;
      document.documentElement.classList.add('desktop-client');
      return true;
    };
    if (!mark()) {
      const observer = new MutationObserver(() => { if (mark()) observer.disconnect(); });
      observer.observe(document, { childList: true });
    }
    const state = window.exitFixture = { calls: [], pending: ['正在处理对话', '输入框有草稿'], confirm: true };
    const original = window.fetch.bind(window);
    window.fetch = async (input, init) => {
      const url = new URL(typeof input === 'string' ? input : input.url, location.href);
      if (url.pathname === '/exit/work') {
        state.calls.push({ path: '/exit/work', body: JSON.parse(init?.body || '{}') });
        return new Response(JSON.stringify({ ok: true }), { status: 200, headers: { 'Content-Type': 'application/json' } });
      }
      if (url.pathname === '/exit') {
        const body = JSON.parse(init?.body || '{}');
        state.calls.push({ path: '/exit', body });
        if (!body.confirm && state.confirm) return new Response(JSON.stringify({ status: 'confirm',
          count: state.pending.length, items: state.pending }), { status: 200, headers: { 'Content-Type': 'application/json' } });
        return new Response(JSON.stringify({ status: 'exiting' }), { status: 200, headers: { 'Content-Type': 'application/json' } });
      }
      return original(input, init);
    };
    class FakeEventSource { constructor() { this.closed = false; } close() { this.closed = true; } }
    window.EventSource = FakeEventSource;
    window.Android = {
      loadSettings: () => JSON.stringify(settings), loadHistory: () => '[]', agentActivity: () => activity,
      voiceState: () => '{"state":"IDLE"}', updateState: () => 'idle', updateVersion: () => '',
      pcState: () => 'connected', pcConnected: () => true, requestMicPermission: () => {}, getAppInfo: () => '',
      listCards: () => '[]', cardWriteScope: () => '0'.repeat(64), submitCardWrite: () => JSON.stringify({ status: 'saved' }),
      memoView: () => '{"today":[],"future":[],"undated":[],"reminders":null}', setMemoDone: () => true
    };
  }, { settings: previewSettings(), activity: previewTaskActivity() });
  await page.goto(preview.origin + '/?capture=1', { waitUntil: 'domcontentloaded' });
  await page.waitForFunction(() => { const node = document.getElementById('splash'); return !node || !node.getClientRects().length; });
  await page.click('#settingsBtn');
  await page.waitForSelector('#settingsSheet', { visible: true });
  await page.click('#settings-page-tab-0');

  const entry = await page.evaluate(() => {
    const button = document.getElementById('exitReduction');
    const general = document.getElementById('settings-page-0');
    const last = general?.lastElementChild;
    return { text: button?.textContent.trim(), visible: !!button && button.getClientRects().length > 0,
      bottom: !!button && last?.contains(button) };
  });
  assert.equal(entry.text, '退出 Reduction');
  assert.equal(entry.visible, true, 'desktop settings must show the exit entry');
  assert.equal(entry.bottom, true, 'exit entry must sit at the bottom of the general settings page');

  // A typed draft is persisted locally and reported before the backend confirmation is requested.
  await page.click('#closeSettings');
  await page.click('#micBtn');
  await page.waitForSelector('#textInput', { visible: true });
  await page.type('#textInput', '还没发出的草稿');
  await new Promise(resolve => setTimeout(resolve, 250));
  const reported = await page.evaluate(() => window.exitFixture.calls.filter(call => call.path === '/exit/work').at(-1)?.body);
  assert(reported?.items.includes('输入框有草稿'), 'page must report its local draft to the backend');

  await page.click('#settingsBtn');
  await page.waitForSelector('#settingsSheet', { visible: true });
  await page.click('#settings-page-tab-0');
  await page.click('#exitReduction');
  await page.waitForSelector('.approval-dialog');
  const dialog = await page.evaluate(() => {
    const box = document.querySelector('.approval-dialog');
    return { text: box.querySelector('.approval-message')?.textContent,
      buttons: [...box.querySelectorAll('button')].map(button => button.textContent) };
  });
  assert.equal(dialog.text, '还有 2 件事在进行：正在处理对话、输入框有草稿');
  assert.deepEqual(dialog.buttons, ['取消', '仍然退出']);
  const storedDraft = await page.evaluate(() => localStorage.getItem('reduction.chatComposer.v2'));
  assert(storedDraft?.includes('还没发出的草稿'), 'the composer draft must be flushed to local storage first');
  assert.equal(await page.evaluate(() => window.exitFixture.calls.some(call => call.path === '/exit' && call.body.confirm === true)), false);

  // Cancel leaves the page and backend request flow untouched.
  await page.evaluate(() => [...document.querySelectorAll('.approval-dialog button')].find(b => b.textContent === '取消').click());
  await page.waitForFunction(() => !document.querySelector('.approval-dialog'));
  assert.equal(await page.$eval('#settingsSheet', el => el.classList.contains('hidden')), false);
  assert.equal(await page.evaluate(() => window.exitFixture.calls.filter(call => call.path === '/exit').length), 1);
  report.scenarios.push({ id: 'EX02', state: 'Confirm', items: dialog.buttons, draftFlushed: true });
  report.scenarios.push({ id: 'EX03', state: 'Running' });

  // Confirm sends the same endpoint with confirm: true and closes the settings sheet.
  await page.click('#exitReduction');
  await page.waitForSelector('.approval-dialog');
  await page.evaluate(() => [...document.querySelectorAll('.approval-dialog button')].find(b => b.textContent === '仍然退出').click());
  await page.waitForFunction(() => !document.querySelector('.approval-dialog'));
  await page.waitForFunction(() => document.getElementById('settingsSheet').classList.contains('hidden'));
  const calls = await page.evaluate(() => window.exitFixture.calls);
  assert.deepEqual(calls.filter(call => call.path === '/exit').at(-1), { path: '/exit', body: { confirm: true } });
  assert.equal(await page.$eval('#toast', el => el.textContent.trim()), '正在退出…');
  report.scenarios.push({ id: 'EX04', state: 'Stopping' });

  // With no pending work the same entry exits directly without a dialog.
  await page.evaluate(() => { window.exitFixture.confirm = false; window.exitFixture.calls.length = 0; });
  await page.click('#settingsBtn');
  await page.waitForSelector('#settingsSheet', { visible: true });
  await page.click('#exitReduction');
  await page.waitForFunction(() => !document.querySelector('.approval-dialog') &&
    window.exitFixture.calls.some(call => call.path === '/exit' && call.body.confirm !== true));
  await page.waitForFunction(() => document.getElementById('settingsSheet')?.classList.contains('hidden'));
  assert.equal(await page.$eval('#settingsSheet', el => el.classList.contains('hidden')), true);
  report.scenarios.push({ id: 'EX01', state: 'Stopping' });

  assert.deepEqual(page.previewErrors, []);
  // The observed interface traces are checked against the documented machine, and a wrong state is refused.
  machine.verifyTrace([{ event: 'EX01', state: 'Stopping' }]);
  machine.verifyTrace([{ event: 'EX02', state: 'Confirm' }, { event: 'EX03', state: 'Running' }]);
  machine.verifyTrace([{ event: 'EX02', state: 'Confirm' }, { event: 'EX04', state: 'Stopping' }]);
  assert.throws(() => machine.verifyTrace([{ event: 'EX01', state: 'Closed' }]),
    /expected Stopping, observed "Closed"/);
  report.status = 'passed';
} catch (error) {
  report.status = 'failed';
  report.error = error.message;
  console.error(error);
  process.exitCode = 1;
} finally {
  await fs.writeFile(path.join(dir, 'report.json'), JSON.stringify(report, null, 2) + '\n');
  await preview.close();
}
