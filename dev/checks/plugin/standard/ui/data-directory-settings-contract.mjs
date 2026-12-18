import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { openPreview } from '../../../support/browser/playwright-fixture.mjs';
import { openDesktopSettings } from '../../../support/browser/desktop-settings-fixture.mjs';

const here = path.dirname(fileURLToPath(import.meta.url));
const dir = path.resolve(process.argv[2] || path.join(here, 'screenshots/data-directory-settings'));
await fs.mkdir(dir, { recursive: true });
const report = { schema: 1, status: 'running', negativeControl: null, scenarios: [] };
await fs.writeFile(path.join(dir, 'report.json'), JSON.stringify(report, null, 2));
const preview = await openPreview();
try {
  const page = await openDesktopSettings(preview, { viewport: { width: 1100, height: 950 }, host: () => {
    const state = window.dataUsageFixture = {
      snapshot: { usage: { library: 2097152, history: 1536, diagnostics: 3145728, work: 4194304, exports: 5242880, retired: 6291456 },
        lastCleanupAt: Date.UTC(2026, 11, 16, 1, 2, 3), retainedWork: [{ name: 'kept', reason: 'undelivered' }] },
      dataUsageCalls: 0, cleanupCalls: 0, openFolderCalls: 0,
    };
    Object.assign(window.Android, {
      dataUsage: () => { state.dataUsageCalls++; return JSON.stringify(state.snapshot); },
      cleanupDataNow: () => {
        state.cleanupCalls++;
        state.snapshot = { ...state.snapshot, usage: { ...state.snapshot.usage, retired: 0 },
          lastCleanupAt: Date.UTC(2026, 11, 16, 2, 3, 4), retainedWork: [] };
        return Promise.resolve(JSON.stringify({ status: 'done', firstRun: false,
          actions: [{ class: 'legacy', action: 'moved', count: 2, bytes: 1024 },
            { class: 'retired', action: 'deleted', count: 1, bytes: 2048 }],
          skipped: [], retainedWork: [] }));
      },
      openExportsFolder: () => { state.openFolderCalls++; return true; },
    });
  } });
  await page.waitForSelector('#dataUsageSettings', { visible: true });
  const labels = await page.$$eval('#dataUsageList dt', nodes => nodes.map(node => node.textContent.trim()));
  assert.deepEqual(labels, ['库', '历史', '诊断', '任务工作目录', '导出', '待删除']);
  const values = await page.evaluate(() => ({
    library: document.getElementById('dataUsageLibrary').textContent,
    history: document.getElementById('dataUsageHistory').textContent,
    diagnostics: document.getElementById('dataUsageDiagnostics').textContent,
    work: document.getElementById('dataUsageWork').textContent,
    exports: document.getElementById('dataUsageExports').textContent,
    retired: document.getElementById('dataUsageRetired').textContent,
    last: document.getElementById('dataUsageLastCleanup').textContent,
    note: document.getElementById('dataUsageWorkNote').textContent,
    noteHidden: document.getElementById('dataUsageWorkNote').hidden,
  }));
  assert.equal(values.library, '2.0 MB');
  assert.equal(values.history, '1.5 KB');
  assert.equal(values.diagnostics, '3.0 MB');
  assert.equal(values.work, '4.0 MB');
  assert.equal(values.exports, '5.0 MB');
  assert.equal(values.retired, '6.0 MB');
  assert.match(values.last, /^上次清理：/);
  assert.doesNotMatch(values.last, /尚未清理/);
  assert.equal(values.noteHidden, false);
  assert.match(values.note, /保留 1 个未交付或使用中的工作目录/);
  report.scenarios.push({ id: 'usage', state: 'Ready', values });

  await page.click('#cleanupDataNow');
  await page.waitForFunction(() => document.getElementById('cleanupDataStatus').textContent.includes('已处理'));
  const afterCleanup = await page.evaluate(() => ({
    status: document.getElementById('cleanupDataStatus').textContent,
    toast: document.getElementById('toast').textContent,
    retired: document.getElementById('dataUsageRetired').textContent,
    noteHidden: document.getElementById('dataUsageWorkNote').hidden,
    calls: window.dataUsageFixture.cleanupCalls,
    reads: window.dataUsageFixture.dataUsageCalls,
  }));
  assert.equal(afterCleanup.calls, 1);
  assert(afterCleanup.reads >= 2, 'cleanup must refresh usage through the same read path');
  assert.equal(afterCleanup.retired, '0 B');
  assert.equal(afterCleanup.noteHidden, true);
  assert.match(afterCleanup.status, /已处理 3 项（3\.0 KB）/);
  assert.equal(afterCleanup.toast, afterCleanup.status);
  report.scenarios.push({ id: 'cleanup', state: 'Ready', ...afterCleanup });

  await page.click('#openExportsFolder');
  assert.equal(await page.evaluate(() => window.dataUsageFixture.openFolderCalls), 1);
  report.scenarios.push({ id: 'open-folder', state: 'Ready', calls: 1 });
  assert.deepEqual(page.previewErrors, []);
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
