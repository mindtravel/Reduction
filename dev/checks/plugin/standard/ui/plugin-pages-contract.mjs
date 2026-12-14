import assert from 'node:assert/strict';
import {openPreview, previewTaskActivity} from '../../../support/browser/browser-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';

const skins = ['handwritten_letter', 'white_minimal', 'black_minimal'];
const viewports = [[390, 844], [1280, 900]];
const preview = await openPreview();
try {
  for (const skin of skins) for (const [width, height] of viewports) {
    const page = await preview.newPage();
    try {
      await page.setViewport({width, height});
      await page.emulateMediaFeatures([{name: 'prefers-reduced-motion', value: 'reduce'}]);
      await page.evaluateOnNewDocument(({settings, activity, skin}) => {
        localStorage.setItem('reduction.skin', skin);
        localStorage.setItem('reduction.lang', 'zh');
        const response = value => new Response(JSON.stringify(value), {headers: {'Content-Type': 'application/json'}});
        const originalFetch = window.fetch.bind(window);
        window.fetch = async (input, init) => {
          const path = new URL(typeof input === 'string' ? input : input.url, location.href).pathname;
          if (path === '/chief/tool-plugins') return response({plugins: []});
          if (path === '/task-harness') return response({kind: 'selected', active: null,
            providers: [{id: 'selected', label: '当前任务'}], configuration: {roles: {}, tools: []}});
          if (path === '/capture/v2/microphones') return response({selected: 'system', devices: [{id: 'system', name: '系统默认'}]});
          if (path === '/chief/voice-service-settings') return response({ok: true, service: 'separate', revision: 0, doubaoVoice: '', doubaoCredentialSet: false});
          if (['/chief/directory', '/chief/questions', '/chief/topics'].includes(path)) return response([]);
          if (path.startsWith('/plugins/')) return response([]);
          return originalFetch(input, init);
        };
        window.Android = {
          loadSettings: () => JSON.stringify(settings), loadAppearance: () => JSON.stringify({language: {value: 'zh'}, skin: {value: skin}}),
          setAppearance: () => true, saveSettings: () => false, loadHistory: () => '[]', listCards: () => '[]',
          cardSourceShortcuts: () => '[]', agentActivity: () => activity, agentActivityHistory: () => activity,
          installedModelProviders: () => '[]', voiceState: () => '{"state":"IDLE"}', updateState: () => 'idle',
          updateVersion: () => '', pcState: () => 'disconnected', requestMicPermission: () => {}, hasMicPermission: () => false,
          publicCardPrivacy: () => 'redact-private', capabilitySettings: () => '[]', serviceSettings: () => '{}',
          mikaPhoneSettings: () => JSON.stringify({enabled: false, configured: false, baseUrl: ''}), taskRead: () => {}
        };
        const mark = () => {
          if (!document.documentElement) return false;
          document.documentElement.classList.add('desktop-client');
          return true;
        };
        if (!mark()) {
          const observer = new MutationObserver(() => { if (mark()) observer.disconnect(); });
          observer.observe(document, {childList: true});
        }
      }, {settings: previewSettings(), activity: previewTaskActivity(), skin});
      await page.goto(preview.origin + '/?capture=1', {waitUntil: 'load'});
      await page.waitForSelector('#settingsBtn', {visible: true});
      await page.click('#settingsBtn');
      await page.waitForSelector('#settingsSheet [role="tab"]', {visible: true});

      const tabs = await page.$$eval('#settingsSheet [role="tab"]', nodes => nodes.map(node => node.textContent.trim()));
      assert.deepEqual(tabs, ['常规', '插件', '作者'], `${skin} ${width}`);
      const checkPanel = async () => {
        const state = await page.$$eval('#settingsSheet [role="tab"]', nodes => nodes.map(node => {
          const panel = document.getElementById(node.getAttribute('aria-controls'));
          return {selected: node.getAttribute('aria-selected'), focusable: node.tabIndex === 0,
            panelVisible: Boolean(panel && !panel.hidden && panel.getClientRects().length)};
        }));
        assert.equal(state.filter(item => item.selected === 'true').length, 1, 'one selected tab');
        assert.equal(state.filter(item => item.focusable).length, 1, 'one tab stop');
        assert.equal(state.filter(item => item.panelVisible).length, 1, 'one visible panel');
        assert.equal(state.find(item => item.selected === 'true').panelVisible, true, 'selected panel is visible');
      };
      await checkPanel();
      for (const [index, title] of tabs.entries()) {
        await page.click(`#settings-page-tab-${index}`);
        assert.equal(await page.evaluate(() => document.activeElement?.textContent.trim()), title);
        await checkPanel();
      }
      await page.click('#settings-page-tab-0');
      await page.keyboard.press('ArrowRight');
      assert.equal(await page.evaluate(() => document.activeElement?.textContent.trim()), '插件');
      await page.keyboard.press('End');
      assert.equal(await page.evaluate(() => document.activeElement?.textContent.trim()), '作者');
      await page.keyboard.press('Home');
      assert.equal(await page.evaluate(() => document.activeElement?.textContent.trim()), '常规');
      await page.click('#settings-page-tab-1');
      assert.equal(await page.$eval('input[name="pluginGroup"]:checked', node => node.value), 'all');
      assert.deepEqual(await page.$$eval('.catalog-switch label', nodes => nodes.map(node => node.textContent.trim())),
        ['全部', '交互', '工具', 'Agent'], `${skin} ${width}`);
      assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1), true, `${skin} ${width} overflow`);
      assert.deepEqual(page.previewErrors, []);
    } finally {
      await page.browserContext().close();
    }
  }
  console.log('PASS 设置顶层页保持 常规 / 插件 / 作者');
} finally {
  await preview.close();
}
