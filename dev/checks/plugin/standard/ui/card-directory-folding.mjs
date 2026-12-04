// The card directory starts collapsed and unfolds one level at a time.
// Diagram and edge numbers: docs/plugin/standard/cards/card-directory.md.
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import path from 'node:path';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';
import {installPreviewCardWrites} from '../../../support/browser/card-write-fixture.mjs';
import {openPreview, previewTaskActivity} from '../../../support/browser/playwright-fixture.mjs';
import {installTaskPreviewFixture} from '../tasks/task-preview-fixture.mjs';

const diagram = await readDocumentedMachine(new URL('../../../../../docs/plugin/standard/cards/card-directory.md', import.meta.url),
  {section: '目录折叠状态', labels: {CD01: '点文件夹', CD02: '再点一次', CD03: '回到目录或点路径上的文件夹',
    CD04: '重新载入页面', CD05: '新出现的文件夹或重新载入页面'}});

// The UI pipeline passes a directory and reads report.json from it; run alone, nothing is written.
const output = process.argv[2] ? path.resolve(process.argv[2]) : null;
const report = {schema: 1, status: 'running', negativeControl: null, specification: 'docs/plugin/standard/cards/card-directory.md', edges: [], scenarios: []};
const preview = await openPreview();
try {
  const page = await preview.newPage({viewport:{width:412, height:915}, deviceScaleFactor:2, isMobile:true, hasTouch:true});
  await page.addInitScript(({settings, activity}) => {
    const stored = sessionStorage.getItem('fixture-cards');
    window.__cards = stored ? JSON.parse(stored) : {
      备忘: {purpose: '', text: '<p>顶层</p>'},
      '科研/检索': {purpose: '', text: '<p>一</p>'}, '科研/基准/综述': {purpose: '', text: '<p>二</p>'},
      '科研/基准/代码/SWE': {purpose: '', text: '<p>三</p>'}, '个人/日记': {purpose: '', text: '<p>四</p>'}};
    window.Android = {loadSettings: () => JSON.stringify(settings), saveSettings: () => JSON.stringify({version: 1, ok: true, settings}),
      loadHistory: () => '[]', canShareCard: () => true, copyText: () => {}, voiceState: () => '{"state":"IDLE"}',
      requestMicPermission: () => {}, submitText: () => true, agentActivity: () => activity, pcConnected: () => true,
      updateState: () => 'idle', getAppInfo: () => ''};
  }, {settings:previewSettings({pcHost: 'desktop', webSearchEnabled: false, calculatorEnabled: false}), activity:previewTaskActivity()});
  await page.addInitScript(installPreviewCardWrites);
  await page.addInitScript(installTaskPreviewFixture);
  const errors = page.previewErrors;

  const open = async () => {
    await page.goto(preview.origin, {waitUntil: 'networkidle'});
    await page.evaluate(() => document.getElementById('tabCards').click());
    await page.waitForFunction(() => document.querySelector('#cardList .directory-row'));
  };
  /** What the page shows: each visible row, and each folder's aria-expanded. */
  const read = () => page.evaluate(() => ({
    rows: [...document.querySelectorAll('#cardList .directory-row')].map(row => row.dataset.folder ?? row.textContent),
    folders: Object.fromEntries([...document.querySelectorAll('#cardList .card-folder')].map(row => [row.dataset.folder, row.getAttribute('aria-expanded')])),
    inView: Object.fromEntries([...document.querySelectorAll('#cardList .card-folder')].map(row => {
      const box = row.getBoundingClientRect(), list = document.getElementById('cardList').getBoundingClientRect();
      return [row.dataset.folder, box.top >= list.top - 1 && box.bottom <= list.bottom + 1];
    }))}));
  const click = folder => page.evaluate(name => document.querySelector('#cardList .card-folder[data-folder="' + name + '"]').click(), folder);
  const where = id => diagram.location(id);

  await open();
  let seen = await read();
  assert.deepEqual(seen.folders, {个人: 'false', 科研: 'false'}, where('CD05') + ' top-level folders must start collapsed');
  assert.deepEqual(seen.rows.sort(), ['个人', '备忘', '科研'].sort(), where('CD05') + ' only the top level may be drawn');
  const collapsedTrace = [{event: 'CD05', state: 'Collapsed'}];

  await click('科研'); seen = await read();
  assert.equal(seen.folders.科研, 'true', where('CD01'));
  assert(seen.rows.includes('检索') && seen.rows.includes('科研/基准'), where('CD01') + ' direct children must appear');
  assert.equal(seen.folders['科研/基准'], 'false', where('CD01') + ' a child folder stays collapsed');
  assert(!seen.rows.includes('综述'), where('CD01') + ' grandchildren must not appear');

  await page.evaluate(() => {
    window.__cards['新建/条目'] = {purpose: '', text: '<p>新</p>'};
    sessionStorage.setItem('fixture-cards', JSON.stringify(window.__cards));
    window.Native.onCardsChanged('');
  });
  await page.waitForFunction(() => document.querySelector('#cardList .card-folder[data-folder="新建"]'));
  seen = await read();
  assert.equal(seen.folders.新建, 'false', where('CD05') + ' a folder that appears later starts collapsed');
  assert.equal(seen.folders.科研, 'true', where('CD04') + ' redrawing must keep an opened folder open');

  await open(); seen = await read();
  assert.equal(seen.folders.科研, 'true', where('CD04') + ' an opened folder must survive a reload');
  assert.equal(seen.folders.个人, 'false', where('CD05') + ' an untouched folder must stay collapsed after a reload');
  const openedTrace = [{event: 'CD01', state: 'Expanded'}, {event: 'CD04', state: 'Expanded'}];

  await click('科研/基准'); await click('科研'); seen = await read();
  assert.equal(seen.folders.科研, 'false', where('CD02'));
  assert(!seen.rows.includes('检索') && !('科研/基准' in seen.folders), where('CD02') + ' every level beneath must be removed');
  openedTrace.push({event: 'CD02', state: 'Collapsed'});

  await page.evaluate(() => localStorage.removeItem('reduction.openCardFolders'));
  await open();
  await page.evaluate(async () => {
    const cards = await import('/js/features/cards/cards.js');
    cards.openDocument({kind: 'card', name: window.Android.resolveCardLink('科研/基准/代码/SWE')});
  });
  await page.waitForFunction(() => !document.getElementById('cardPage').classList.contains('hidden'));
  await page.evaluate(() => document.getElementById('cardBackToDirectory').click());
  await page.waitForFunction(() => document.querySelector('#cardList .card-folder[data-folder="科研/基准/代码"]'));
  seen = await read();
  for (const folder of ['科研', '科研/基准', '科研/基准/代码'])
    assert.equal(seen.folders[folder], 'true', where('CD03') + ' ' + folder + ' must be open on the way back');
  assert.equal(seen.inView['科研/基准/代码'], true, where('CD03') + ' the folder must be scrolled into view');
  assert.equal(seen.folders.个人, 'false', where('CD03') + ' unrelated folders stay collapsed');
  const returnTrace = [{event: 'CD03', state: 'Expanded'}];

  const legacy = await page.evaluate(() => {
    localStorage.setItem('reduction_closed_folders', JSON.stringify(['个人']));
    document.querySelector('#cardList .card-folder[data-folder="个人"]').click();
    return localStorage.getItem('reduction_closed_folders');
  });
  assert.equal(legacy, '["个人"]', 'the earlier version\'s folding record must be left untouched');

  if (errors.length) throw new Error('page errors: ' + errors.join(' | '));
  const covered = diagram.machine.verifyCoverage([collapsedTrace, openedTrace, returnTrace]).sort();
  report.status = 'passed'; report.edges = covered;
  report.scenarios = [...collapsedTrace, ...openedTrace, ...returnTrace];
  console.log('PASS card directory folding ' + covered.join(' '));
} catch (error) {
  report.status = 'failed'; report.error = String(error?.message ?? error);
  throw error;
} finally {
  await preview.close();
  if (output) { await fs.mkdir(output, {recursive: true}); await fs.writeFile(path.join(output, 'report.json'), JSON.stringify(report, null, 2)); }
}
