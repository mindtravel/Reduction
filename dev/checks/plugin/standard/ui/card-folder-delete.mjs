// Deleting a whole card folder: the menu, the confirmation, the one-transaction delete and retry.
// Diagram and edge numbers: docs/data/storage/card-management.md (删除文件夹).
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import path from 'node:path';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';
import {installPreviewCardWrites} from '../../../support/browser/card-write-fixture.mjs';
import {openPreview} from '../../../support/browser/playwright-fixture.mjs';

const diagram = await readDocumentedMachine(new URL('../../../../../docs/data/storage/card-management.md', import.meta.url), {
  section: '删除文件夹', labels: {
    DF01: '打开文件夹菜单', DF02: '关闭菜单', DF03: '选择删除文件夹', DF04: '取消删除',
    DF05: '确认后删除成功', DF06: '确认后明确拒绝', DF07: '未取得有效回执',
    DF08: '同一操作 ID 重试成功', DF09: '同一操作 ID 重试返回原拒绝',
  },
});

const cards = {
  '旧项目/需求': {purpose: '', text: '<p>需求</p>'},
  '旧项目/资料/术语': {purpose: '', text: '<p>术语</p>'},
  '锁定项目/普通': {purpose: '', text: '<p>普通</p>'},
  '锁定项目/计划': {purpose: '', text: '<p>计划</p>', locked: true},
  '待核对/一张': {purpose: '', text: '<p>一张</p>'},
  '待重试拒绝/一张': {purpose: '', text: '<p>一张</p>'},
  保留: {purpose: '', text: '<p>不动</p>'},
};
const activity = JSON.stringify({total: 0, kinds: [], workflows: [], runs: [],
  backlog: {counts: {}, open: {}, attempts: 0, unclassifiedLegacyParents: []}});

const output = process.argv[2] ? path.resolve(process.argv[2]) : null;
const report = {schema: 1, status: 'running', negativeControl: null,
  specification: 'docs/data/storage/card-management.md', edges: [], scenarios: []};
const preview = await openPreview();
try {
  const page = await preview.newPage({viewport: {width: 1180, height: 800}});
  page.setDefaultTimeout(7000);
  await page.addInitScript(({settings, cards, activity}) => {
    window.__cards = cards;
    window.Android = {
      loadSettings: () => JSON.stringify(settings), loadHistory: () => '[]', canShareCard: () => true,
      copyText: () => {}, voiceState: () => '{"state":"IDLE"}', requestMicPermission: () => {},
      submitText: () => true, agentActivity: () => activity, pcConnected: () => true,
      updateState: () => 'idle', getAppInfo: () => '',
      cardSourceShortcuts: () => JSON.stringify([{folder: '挂载', label: '挂载'}]),
    };
  }, {settings: previewSettings({pcHost: 'desktop', webSearchEnabled: false, calculatorEnabled: false}), cards, activity});
  await page.addInitScript(installPreviewCardWrites);
  const errors = page.previewErrors;

  await page.goto(preview.origin, {waitUntil: 'domcontentloaded'});
  await page.evaluate(() => document.getElementById('tabCards').click());
  await page.waitForFunction(() => document.querySelector('#cardList .card-folder[data-folder="旧项目"]'));

  const row = folder => '#cardList .card-folder[data-folder="' + folder + '"]';
  const menu = () => page.$('.card-folder-actions');
  const dialog = () => page.$('.card-lifecycle-dialog');
  const clickDialog = text => page.evaluate(label => {
    const open = [...document.querySelectorAll('.card-lifecycle-dialog')].find(item => item.open);
    [...open.querySelectorAll('button')].find(button => button.textContent === label).click();
  }, text);
  const state = folder => page.evaluate(folderName => {
    const pending = localStorage.getItem('reduction.card.folderDelete:' + folderName);
    const remaining = JSON.parse(window.Android.listCards())
      .filter(card => card.name === folderName || card.name.startsWith(folderName + '/'));
    return pending ? 'Pending' : remaining.length ? 'Rejected' : 'Deleted';
  }, folder);
  const openMenu = async folder => {
    await page.click(row(folder), {button: 'right'});
    await page.waitForSelector('.card-folder-actions');
    return 'Menu';
  };
  const closeMenu = async () => {
    await page.keyboard.press('Escape');
    await page.waitForFunction(() => !document.querySelector('.card-folder-actions'));
    return 'Directory';
  };
  const cancelDelete = async () => {
    await clickDialog('关闭');
    await page.waitForFunction(() => !document.querySelector('.card-lifecycle-dialog'));
    return 'Directory';
  };
  const confirmDelete = async (folder, mode) => {
    await page.evaluate(value => { window.__folderDelete = {mode: value}; }, mode || '');
    await clickDialog('删除');
    await page.waitForFunction(() => !document.querySelector('.card-lifecycle-dialog'));
    return state(folder);
  };

  // The menu label depends on the stored request: read it from the page before clicking.
  const choose = async folder => {
    const pending = await page.evaluate(name =>
      Boolean(localStorage.getItem('reduction.card.folderDelete:' + name)), folder);
    const label = await page.$eval('.card-folder-actions button', button => button.textContent);
    assert.equal(label, pending ? '重试删除文件夹' : '删除文件夹');
    await page.click('.card-folder-actions button');
    await page.waitForSelector('.card-lifecycle-dialog');
    return 'Confirm';
  };

  // DF01 / DF02: keyboard reaches the folder menu and Escape closes it.
  await page.evaluate(selector => document.querySelector(selector).focus(), row('旧项目'));
  await page.keyboard.press('Shift+F10');
  await page.waitForSelector('.card-folder-actions');
  const keyboardMenu = await page.$eval('.card-folder-actions button', button => button.textContent);
  assert.equal(keyboardMenu, '删除文件夹');
  const traceClose = [{event: 'DF01', state: 'Menu'}, {event: 'DF02', state: await closeMenu()}];

  // A mounted source folder (cardSourceShortcuts) gets no folder action menu.
  const sourceRow = '#cardList .directory-row[data-key^="source:"]';
  await page.waitForSelector(sourceRow);
  await page.click(sourceRow, {button: 'right'});
  assert.equal(await menu(), null, 'a mounted source folder must not offer the delete menu');
  await page.keyboard.press('Escape');

  // A touch long press opens the same menu without expanding the folder.
  await page.evaluate(selector => {
    document.querySelector(selector).dispatchEvent(new PointerEvent('pointerdown',
      {bubbles: true, pointerType: 'touch', button: 0, clientX: 24, clientY: 24}));
  }, row('旧项目'));
  await page.waitForTimeout(500);
  await page.waitForSelector('.card-folder-actions');
  assert.equal(await page.$eval(row('旧项目'), r => r.getAttribute('aria-expanded')), 'false');
  await page.keyboard.press('Escape');
  await page.waitForFunction(() => !document.querySelector('.card-folder-actions'));

  // DF03 / DF04: the confirmation names the folder and its card count, then cancels.
  await openMenu('旧项目');
  const cancelState = await choose('旧项目');
  assert.equal(await page.$eval('.card-lifecycle-dialog p', p => p.textContent),
    '删除「旧项目」及其中 2 张卡片？可在回收站恢复。');
  const traceCancel = [{event: 'DF01', state: 'Menu'}, {event: 'DF03', state: cancelState},
    {event: 'DF04', state: await cancelDelete()}];

  // DF03 / DF05: one transaction moves both cards (including the subfolder) to the trash.
  await openMenu('旧项目');
  const traceDelete = [{event: 'DF01', state: 'Menu'}, {event: 'DF03', state: await choose('旧项目')},
    {event: 'DF05', state: await confirmDelete('旧项目')}];
  assert.equal(await page.$(row('旧项目')), null, 'the folder row disappears');
  const trashed = await page.evaluate(() => JSON.parse(window.Android.listTrashedCards())
    .filter(item => item.path === '旧项目/需求' || item.path === '旧项目/资料/术语'));
  assert.equal(trashed.length, 2, 'both cards go to the trash');
  assert.equal(await page.$eval('#cardList', list => list.textContent.includes('旧项目')), false);

  // Restoring one card brings its folder back.
  await page.click('.card-library-more summary');
  await page.click('#openCardTrash');
  await page.waitForSelector('.card-lifecycle-dialog');
  await page.evaluate(() => {
    const open = [...document.querySelectorAll('.card-lifecycle-dialog')].find(item => item.open);
    [...open.querySelectorAll('button')].find(button =>
      button.textContent === '恢复' && button.parentElement.textContent.includes('旧项目/需求')).click();
  });
  await page.waitForFunction(() => document.querySelector('#cardList .card-folder[data-folder="旧项目"]'));
  await clickDialog('关闭');
  await page.waitForFunction(() => !document.querySelector('.card-lifecycle-dialog'));
  assert.equal(await page.$eval(row('旧项目') + ' .count', count => count.textContent), '1');
  await page.evaluate(() => window.Native.onCardsChanged(''));

  // DF03 / DF06: a program-written (locked) card rejects the whole delete.
  await openMenu('锁定项目');
  const traceRejected = [{event: 'DF01', state: 'Menu'}, {event: 'DF03', state: await choose('锁定项目')},
    {event: 'DF06', state: await confirmDelete('锁定项目')}];
  assert.equal(traceRejected.at(-1).state, 'Rejected');
  assert.equal(await page.$eval('#cardList', list => list.textContent.includes('锁定项目/'.slice(0, -1))), true);

  // DF07 / DF08: a lost receipt is retried with the same operation ID and deletes once.
  await openMenu('待核对');
  const traceLost = [{event: 'DF01', state: 'Menu'}, {event: 'DF03', state: await choose('待核对')}];
  traceLost.push({event: 'DF07', state: await confirmDelete('待核对', 'fail')});
  assert.equal(traceLost.at(-1).state, 'Pending');
  await openMenu('待核对');
  traceLost.push({event: 'DF08', state: await (async () => {
    await choose('待核对');
    return confirmDelete('待核对', '');
  })()});
  const sent = await page.evaluate(name => JSON.parse(localStorage.getItem('reduction.card.folderDelete:' + name)),
    '待核对').catch(() => null);
  assert.equal(sent, null, 'the saved request is cleared after success');

  // DF07 / DF09: a retry that gets the original rejection leaves the cards in place.
  await openMenu('待重试拒绝');
  const traceRejectedRetry = [{event: 'DF01', state: 'Menu'}, {event: 'DF03', state: await choose('待重试拒绝')}];
  traceRejectedRetry.push({event: 'DF07', state: await confirmDelete('待重试拒绝', 'fail')});
  await openMenu('待重试拒绝');
  traceRejectedRetry.push({event: 'DF09', state: await (async () => {
    await choose('待重试拒绝');
    return confirmDelete('待重试拒绝', 'locked');
  })()});
  assert.equal(traceRejectedRetry.at(-1).state, 'Rejected');
  assert.equal(await page.$eval('#cardList', list => list.textContent.includes('待重试拒绝/'.slice(0, -1))), true);

  // The check would catch a wrong observation at the documented edge.
  let negativeControl = null;
  try { diagram.machine.verifyTrace([{event: 'DF01', state: 'Directory'}], {}); }
  catch (error) { negativeControl = error.message; }
  assert.match(negativeControl ?? '', /card-management\.md:\d+ \[DF01\]/,
    'a wrong observation must name the document and edge');

  if (errors.length) throw new Error('page errors: ' + errors.join(' | '));
  report.scenarios = [...traceClose, ...traceCancel, ...traceDelete, ...traceRejected,
    ...traceLost, ...traceRejectedRetry];
  const covered = diagram.machine.verifyCoverage([traceClose, traceCancel, traceDelete, traceRejected,
    traceLost, traceRejectedRetry]).sort();
  assert.deepEqual(covered, ['DF01', 'DF02', 'DF03', 'DF04', 'DF05', 'DF06', 'DF07', 'DF08', 'DF09']);
  report.status = 'passed'; report.edges = covered; report.negativeControl = null;
  console.log('PASS card folder delete ' + covered.join(' '));
} catch (error) {
  report.status = 'failed'; report.error = String(error?.message ?? error);
  throw error;
} finally {
  await preview.close();
  if (output) {
    await fs.mkdir(output, {recursive: true});
    await fs.writeFile(path.join(output, 'report.json'), JSON.stringify(report, null, 2));
  }
}
