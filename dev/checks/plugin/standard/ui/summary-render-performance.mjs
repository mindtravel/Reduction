import assert from 'node:assert/strict';
import {openPreview} from '../../../support/browser/browser-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';

// Count actual formatting work rather than making machine speed a pass condition.
const preview = await openPreview();
try {
  const page = await preview.newPage();
  await page.evaluateOnNewDocument(settings => {
    window.Android = {
      loadSettings: () => JSON.stringify(settings), loadHistory: () => '[]',
      listCards: () => '[]', hasMicPermission: () => true, chatPageState: () => true,
      recordChatDraft: () => true, acknowledgeChatRender: () => true
    };
  }, previewSettings({autoSpeak:false}));
  await page.goto(preview.origin + '/?capture=1', {waitUntil:'load'});
  await page.waitForFunction(() => Boolean(window.ReductionChatStream));
  await page.waitForSelector('#splash', {hidden:true});
  const result = await page.evaluate(async () => {
    const {state} = await import('/js/core/state.js');
    const ui = await import('/js/ui/ui.js');
    const table = '| 时间 | 说明 |\n| --- | --- |\n' + '| 周一 | **正文** |\n'.repeat(20);
    const samples = [];
    for (let run = 0; run < 6; run++) {
      state.messages = Array.from({length:100}, (_, index) => ({
        id:'history-' + run + '-' + index, role:'assistant', speech:'**摘要** ' + index,
        content:'## 报告 ' + index + '\n\n' + table
      }));
      const start = performance.now();
      ui.renderAll();
      samples.push(performance.now() - start);
    }
    const summaries = document.querySelectorAll('#messages .assistant-speech strong').length;
    const count = () => document.querySelectorAll('#messages .assistant-detail table').length;
    const collapsed = count();
    const target = state.messages[50];
    const start = performance.now();
    ui.revealReply(target.id);
    const expandMs = performance.now() - start;
    const detail = document.getElementById('assistant-detail-' + target.id);
    const original = detail.querySelector('table');
    const toggle = detail.parentElement.querySelector('.bubble-expand');
    toggle.click();
    toggle.click();
    const reused = !!original && original === detail.querySelector('table');
    target.content = '## 更新后的报告\n\n' + table;
    ui.renderAll();
    const title = document.querySelector('#messages .assistant-detail:not(.hidden) h2')?.textContent;
    return {samples,expandMs,summaries,collapsed,reused,title,afterRefresh:count()};
  });
  console.log(JSON.stringify(result));
  assert.deepEqual(page.previewErrors, []);
  assert.equal(result.summaries, 100);
  assert.equal(result.collapsed, 0);
  assert.equal(result.reused, true);
  assert.equal(result.title, '更新后的报告');
  assert.equal(result.afterRefresh, 1);
} finally {
  await preview.close();
}
