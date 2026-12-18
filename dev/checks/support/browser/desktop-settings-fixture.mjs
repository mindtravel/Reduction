// Opens the desktop client's settings sheet on its first page, with the desktop's own routes
// answered empty. `host` runs in the page after the shared bridge is in place and may extend it.
import { previewTaskActivity } from './playwright-fixture.mjs';
import { previewSettings } from './settings-fixture.mjs';

function installSettingsShell({ settings, activity }) {
  const mark = () => {
    if (!document.documentElement) return false;
    document.documentElement.classList.add('desktop-client');
    return true;
  };
  if (!mark()) {
    const observer = new MutationObserver(() => { if (mark()) observer.disconnect(); });
    observer.observe(document, { childList: true });
  }
  class FakeEventSource { constructor() { this.closed = false; } close() { this.closed = true; } }
  window.EventSource = FakeEventSource;
  window.Android = {
    loadSettings: () => JSON.stringify(settings), loadHistory: () => '[]', agentActivity: () => activity,
    voiceState: () => '{"state":"IDLE"}', updateState: () => 'idle', updateVersion: () => '',
    pcState: () => 'connected', pcConnected: () => true, requestMicPermission: () => {}, getAppInfo: () => '',
    listCards: () => '[]', cardWriteScope: () => '0'.repeat(64), submitCardWrite: () => JSON.stringify({ status: 'saved' }),
    memoView: () => '{"today":[],"future":[],"undated":[],"reminders":null}', setMemoDone: () => true,
  };
}

export async function openDesktopSettings(preview, { viewport, host }) {
  const page = await preview.newPage({ viewport });
  page.setDefaultTimeout(7000);
  await page.route('**/task-harness', route => route.fulfill({ json: { providers: [] } }));
  await page.route('**/chief/directory', route => route.fulfill({ json: { protocol: 'superagent-workspace-v1', workspaces: [] } }));
  await page.route('**/chief/voice-service-settings', route => route.fulfill({ json: {} }));
  await page.route('**/chief/tool-plugins', route => route.fulfill({ json: { plugins: [] } }));
  await page.route('**/capture/v2/microphones', route => route.fulfill({ json: { selected: 'system', devices: [{ id: 'system', name: '系统默认' }] } }));
  await page.addInitScript(installSettingsShell, { settings: previewSettings(), activity: previewTaskActivity() });
  await page.addInitScript(host);
  await page.goto(preview.origin + '/?capture=1', { waitUntil: 'domcontentloaded' });
  await page.waitForFunction(() => { const node = document.getElementById('splash'); return !node || !node.getClientRects().length; });
  await page.click('#settingsBtn');
  await page.waitForSelector('#settingsSheet', { visible: true });
  await page.click('#settings-page-tab-0');
  return page;
}
