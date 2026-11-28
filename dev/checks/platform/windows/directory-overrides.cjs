const {saveSettings} = require('../../support/desktop/settings-fixture.cjs');
const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const path = require('node:path');
const {chromium} = require('playwright');

module.exports = async function verifyDirectoryOverrides(profile, open) {
  const root = path.join(profile, 'project');
  const leaf = path.join(root, 'drafts');
  const second = path.join(profile, 'project-notes');
  for (const dir of [leaf, second]) await fs.mkdir(dir, {recursive:true});
  const browser = await chromium.launch({headless:true, executablePath:process.env.REDUCTION_TEST_BROWSER});
  let host;
  try {
    host = await open(profile);
    const settings = JSON.parse(await host.call('loadSettings', []));
    settings.agentDirectories = [{path:root, projectId:'project', writable:false}];
    assert(await saveSettings(host.call.bind(host), settings));
    const page = await browser.newPage();
    const choices = [leaf, second];
    await page.route('**/chief/choose-folder', route => {
      assert(choices.length, 'Unexpected folder picker');
      return route.fulfill({json:{path:choices.shift()}});
    });
    async function showSettings() {
      await page.goto(host.base);
      await page.locator('#splash').waitFor({state:'hidden'});
      if (!await page.locator('#settingsSheet').isVisible()) await page.locator('#settingsBtn').click();
      const group = page.locator('details.settings-directories');
      await page.locator('#settings-page-tab-0').click();
      const parents = group.locator('xpath=ancestor-or-self::details');
      for (const panel of await parents.all()) {
        if (!await panel.evaluate(el => el.open)) await panel.locator(':scope > summary').click();
      }
    }
    await showSettings();
    const rows = page.locator('#agentDirectories .agent-directory');
    await page.locator('#addAgentDirectory').click();
    await rows.nth(1).waitFor();
    assert.equal(await rows.nth(1).locator('.directory-project').inputValue(), '', 'A permission override became an independent workspace');
    await rows.nth(1).getByLabel('目录权限').selectOption('write');
    await page.locator('#addAgentDirectory').click();
    await rows.nth(2).waitFor();
    assert.equal(await rows.nth(2).locator('.directory-project').inputValue(), 'project-notes');
    await page.locator('#saveSettings').click();
    await page.locator('#settingsSheet').waitFor({state:'hidden'});
    const expected = [[root, 'project', false], [leaf, '', true], [second, 'project-notes', false]];
    const saved = async () => JSON.parse(await host.call('loadSettings', [])).agentDirectories.map(
      r => [r.path, r.projectId || '', r.writable]);
    assert.deepEqual(await saved(), expected);
    await host.close();
    host = await open(profile);
    assert.deepEqual(await saved(), expected);
    await showSettings();
    assert.deepEqual(await rows.evaluateAll(items => items.map(row => [
      row.querySelector('[data-bound-path]').dataset.boundPath, row.querySelector('.directory-project').value,
      row.querySelector('select').value === 'write'
    ])), expected);
    console.log('PASS two workspace roots and a nested writable directory retained their distinct grants after restart');
  } finally {
    await browser.close();
    if (host) await host.close();
  }
};
