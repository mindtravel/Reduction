// The card directory shows a first-level folder that is bound to a workspace as that workspace's
// row. Diagram and edge numbers: docs/plugin/standard/cards/card-directory.md (绑定了磁盘目录的文件夹行).
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import path from 'node:path';
import {openPreview, previewTaskActivity} from '../../../support/browser/browser-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';
import {installPreviewCardWrites} from '../../../support/browser/card-write-fixture.mjs';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const diagram = await readDocumentedMachine(new URL('../../../../../docs/plugin/standard/cards/card-directory.md', import.meta.url),
  {section: '绑定了磁盘目录的文件夹行', labels: {
    FD01: '画出绑定了磁盘目录的文件夹', FD02: '绑定但未报告四个数', FD03: '匹配到没有可用目录的工作区',
    FD04: '展开', FD05: '收起', FD06: '计数变为未知', FD07: '计数到达', FD08: '目录变为不可用', FD09: '目录恢复',
    FD10: '点管理打开这个文件夹的管理', FD11: '关闭管理回到卡片目录'}});

const output = process.argv[2] ? path.resolve(process.argv[2]) : null;
if (output) await fs.mkdir(output, {recursive: true});
const sourceAssets = process.argv.includes('--source') || process.env.REDUCTION_TEST_SOURCE_ASSETS === '1';
const report = {schema: 1, status: 'running', negativeControl: null,
  specification: 'docs/plugin/standard/cards/card-directory.md', edges: [], scenarios: [], screenshots: []};

const cards = {
  'reduction/plan': {purpose: '', text: '<p>计划</p>'},
  'study/readme': {purpose: '', text: '<p>阅读</p>'},
  'notes/todo': {purpose: '', text: '<p>待办</p>'},
  'personal/me': {purpose: '', text: '<p>我</p>'},
  'offline/old': {purpose: '', text: '<p>旧</p>'},
  'unknown/one': {purpose: '', text: '<p>一</p>'},
};
const counts = (a, b, c, d) => ({succeeded: a, inProgress: b, waiting: c, interrupted: d});
const envelope = workspaces => ({protocol: 'superagent-workspace-v1', workspaces});
const bound = (name, extra = {}) => ({project: name, name, scope: 'scope-' + name, writable: true, ...extra});

// Host data only: the loaded application owns every row, control and interaction handler.
function installHost({settings, cards, directory, activity}) {
  const state = {directory, calls: [], opened: []};
  const copy = value => structuredClone(value);
  const respond = (action, args = {}) => {
    state.calls.push({action, args: copy(args)});
    if (action === 'directory') return copy(state.directory);
    if (action === 'open-folder') { state.opened.push(copy(args)); return {ok: true}; }
    if (action === 'panel') return {workspaceId: String(args.workspaceId ?? ''),
      workspaceBinding: String(args.workspaceBinding ?? ''), status: 200, body: '{}'};
    if (action === 'questions') return [];
    if (action === 'topics') return {};
    if (action === 'tasks') return {protocol: 'superagent-workspace-v1', tickets: [], tickets_total: 0, offset: 0, has_more: false};
    return {};
  };
  const original = window.fetch.bind(window);
  window.fetch = async (input, init) => {
    const url = new URL(typeof input === 'string' ? input : input.url, location.href);
    if (url.pathname.startsWith('/chief/')) {
      const value = respond(url.pathname.slice(7), JSON.parse(init?.body || '{}'));
      return new Response(JSON.stringify(value), {status: 200, headers: {'Content-Type': 'application/json'}});
    }
    if (url.pathname === '/account-client') return new Response('{"status":"signed-out"}');
    return original(input, init);
  };
  window.__cards = cards;
  window.workspaceFixture = {
    configure(values) { Object.assign(state, values); },
    snapshot() { return copy(state); },
  };
  window.Android = {
    loadSettings: () => JSON.stringify(settings),
    loadAppearance: () => '{"language":{"value":"zh"},"skin":{"value":"white_minimal"}}',
    setAppearance: () => true,
    loadHistory: () => '[]',
    installedModelProviders: () => '[]',
    hasMicPermission: () => false,
    pcState: () => 'connected',
    pcConnectionStatus: () => JSON.stringify({state: 'connected', transport: 'ssh', sshConnected: true,
      checkedAt: Date.now(), validForMs: 60000}),
    voiceState: () => '{"state":"IDLE"}',
    updateState: () => 'idle',
    updateVersion: () => '',
    agentActivity: () => activity,
    agentActivityHistory: () => activity,
    publicCardPrivacy: () => 'redact-private',
    mikaPhoneSettings: () => '{"enabled":false,"configured":false,"baseUrl":""}',
    copyText: () => {},
    canShareCard: () => true,
    memoView: () => '{}',
    setMemoDone: () => false,
  };
  try {
    localStorage.setItem('reduction.skin', 'white_minimal');
    localStorage.setItem('reduction.lang', 'zh');
  } catch (_) {}
  const mark = () => {
    if (!document.documentElement) return false;
    document.documentElement.classList.add('desktop-client');
    return true;
  };
  if (!mark()) {
    const observer = new MutationObserver(() => { if (mark()) observer.disconnect(); });
    observer.observe(document, {childList: true});
  }
}

let preview;
async function open(directory) {
  const page = await preview.newPage();
  page.setDefaultTimeout(7000);
  await page.setViewport({width: 1440, height: 1000, deviceScaleFactor: 1});
  await page.emulateMediaFeatures([{name: 'prefers-reduced-motion', value: 'reduce'}]);
  await page.evaluateOnNewDocument(installHost, {settings: previewSettings(), cards, directory, activity: previewTaskActivity()});
  await page.evaluateOnNewDocument(installPreviewCardWrites);
  // The management view itself is the SuperAgent panel's own contract. This check only needs the
  // dialog to appear for the folder, so keep the fixture from booting the real panel inside it.
  await page.evaluateOnNewDocument(() => {
    const stop = frame => {
      if (frame.dataset.cardDirectoryStub) return;
      frame.dataset.cardDirectoryStub = '1';
      frame.src = 'about:blank';
    };
    new MutationObserver(records => {
      for (const record of records) for (const node of record.addedNodes) {
        if (node.nodeType !== 1) continue;
        if (node.matches?.('.superagent-panel-frame')) stop(node);
        else node.querySelectorAll?.('.superagent-panel-frame').forEach(stop);
      }
    }).observe(document, {childList: true, subtree: true});
  });
  await page.goto(preview.origin + '/?capture=1', {waitUntil: 'domcontentloaded'});
  await page.waitForSelector('#splash', {hidden: true});
  await page.click('#tabCards');
  await page.waitForSelector('#cardList .card-folder[data-folder="reduction"]');
  return page;
}
const row = (page, name) => '#cardList .card-folder[data-folder="' + name + '"]';
async function waitState(page, name, expected) {
  await page.waitForFunction((name, expected) => {
    const el = document.querySelector('#cardList .card-folder[data-folder="' + name + '"]');
    if (!el) return expected === 'Missing';
    if (!el.classList.contains('directory-workspace')) return expected === 'Plain';
    if (el.getAttribute('aria-expanded') === 'true') return expected === 'Expanded';
    if (el.querySelector('.directory-access')?.textContent === '目录不可用') return expected === 'DirectoryUnavailable';
    if (el.querySelector('.directory-unknown')) return expected === 'CountsUnknown';
    return expected === 'Decorated';
  }, {}, name, expected);
}
// What the page itself shows: rendered text, rendered task counts, and the old panel.
async function pageFacts(page) {
  return page.evaluate(() => {
    const shown = element => {
      if (!element) return false;
      if (typeof element.checkVisibility === 'function')
        return element.checkVisibility({checkOpacity: true, checkVisibilityCSS: true});
      const rect = element.getBoundingClientRect();
      return rect.width > 0 && rect.height > 0;
    };
    const folderOf = element => element.closest('.card-folder')?.dataset.folder ?? null;
    const counts = [...document.querySelectorAll('[data-task-count]')]
      .filter(shown).map(element => ({folder: folderOf(element), key: element.dataset.taskCount}));
    const bind = document.getElementById('cardBindFolder');
    return {
      text: document.body.innerText,
      panelShown: shown(document.getElementById('runProgress')),
      counts,
      bind: bind ? {hidden: bind.hidden, shown: shown(bind), text: bind.textContent.trim()} : null,
    };
  });
}
async function managing(page) {
  return page.evaluate(() => Boolean(document.querySelector('.superagent-panel-shell')?.open));
}
async function capture(page, name) {
  if (!output) return;
  const file = name + '.png';
  await page.screenshot({path: path.join(output, file), fullPage: true});
  report.screenshots.push(file);
}
async function reconfigure(page, directory) {
  await page.evaluate(directory => {
    window.workspaceFixture.configure({directory});
    window.dispatchEvent(new Event('reduction-tasks-changed'));
  }, directory);
}
// waitForFunction runs in an isolated world; this reads the page's own fixture from the main world.
async function waitUntil(page, predicate, value) {
  const deadline = Date.now() + 7000;
  while (Date.now() < deadline) {
    if (await page.evaluate(predicate, value)) return;
    await new Promise(resolve => setTimeout(resolve, 50));
  }
  throw new Error('waitUntil timed out');
}
try {
  preview = await openPreview({sourceAssets});

  const scenarioA = [];
  const pageA = await open(envelope([
    bound('reduction', {taskCounts: counts(2, 1, 3, 4)}),
    {project: 'study', name: 'study', scope: 'scope-study', writable: false, taskCounts: counts(0, 0, 0, 0)},
    bound('empty', {taskCounts: counts(0, 0, 0, 0)}),
    {project: 'personal', name: 'personal', scope: 'scope-personal', writable: true, taskCounts: counts(7, 7, 7, 7)},
  ]));
  try {
    await waitState(pageA, 'reduction', 'Decorated');
    const facts = await pageA.$eval(row(pageA, 'reduction'), el => ({
      permission: el.querySelector('.directory-access')?.textContent,
      counts: [...el.querySelectorAll('[data-task-count]')].map(counter => {
        const dot = counter.querySelector('[role="img"]');
        return {key: counter.dataset.taskCount, label: dot?.getAttribute('aria-label'),
          value: Number(counter.textContent.trim()), color: getComputedStyle(dot).backgroundColor};
      }),
      folder: Boolean(el.querySelector('.directory-folder-button')),
      manage: el.querySelector('.directory-manage')?.textContent,
      workspace: el.dataset.folderWorkspace,
      text: el.textContent,
    }));
    assert.equal(facts.permission, '读写');
    assert.equal(facts.workspace, 'reduction');
    assert.equal(facts.folder, true);
    assert.equal(facts.manage, '管理');
    assert(!facts.text.includes('工作区'), 'the folder row must not say 工作区');
    assert.deepEqual(facts.counts.map(({key, label, value}) => [key, label, value]),
      [['succeeded', '成功', 2], ['inProgress', '进行中', 1], ['waiting', '等你', 3], ['interrupted', '中断', 4]]);
    assert.equal(new Set(facts.counts.map(item => item.color)).size, 4, 'the four counts keep four colours');
    assert.equal(await pageA.$eval(row(pageA, 'study') + ' .directory-access', el => el.textContent), '只读');
    const plain = await pageA.$eval(row(pageA, 'notes'), el => ({
      decorated: el.classList.contains('directory-workspace'), count: el.querySelector('.count')?.textContent}));
    assert.deepEqual(plain, {decorated: false, count: '1'}, 'a folder without a workspace stays plain');
    const personal = await pageA.$eval(row(pageA, 'personal'), el => ({
      decorated: el.classList.contains('directory-workspace'), count: el.querySelector('.count')?.textContent,
      counts: el.querySelectorAll('[data-task-count]').length}));
    assert.deepEqual(personal, {decorated: false, count: '1', counts: 0}, 'the built-in personal folder stays plain');
    assert(!(await pageA.$eval('#cardList', el => el.textContent)).includes('工作区'));

    // The cards tab shows the card directory alone: nothing drawn twice, no 工作区 wording.
    const closed = await pageFacts(pageA);
    assert.equal(closed.panelShown, false, 'the old workspace panel is not shown on the cards tab');
    assert(!closed.text.includes('工作区'), 'the visible cards page must not say 工作区');
    const boundFolders = ['reduction', 'study', 'empty'];
    for (const name of boundFolders)
      assert.equal(closed.counts.filter(count => count.folder === name).length, 4,
        'every count of ' + name + ' is drawn exactly once');
    assert.equal(closed.counts.length, boundFolders.length * 4,
      'bound folder counts are not duplicated by another panel');
    assert(closed.bind?.shown, 'the card directory offers binding a disk folder');
    assert(!closed.bind.text.includes('工作区'), 'the bind control does not say 工作区');
    assert.equal(closed.bind.hidden, false);
    // The control starts the same new-folder flow the old panel's 新增工作区 button uses.
    const started = await pageA.evaluate(() => new Promise(resolve => {
      let seen = 0;
      window.addEventListener('new-workspace', () => seen++, {once: true});
      document.getElementById('cardBindFolder').click();
      setTimeout(() => resolve(seen), 150);
    }));
    assert.equal(started, 1, 'the card control dispatches the existing new-workspace flow');
    await capture(pageA, 'cards-panel-closed');

    const empty = await pageA.$eval(row(pageA, 'empty'), el => ({
      decorated: el.classList.contains('directory-workspace'), count: el.querySelector('.count')}));
    assert.deepEqual(empty, {decorated: true, count: null}, 'a bound folder with no cards still shows its row');
    await pageA.click(row(pageA, 'empty') + ' .directory-label');
    await waitState(pageA, 'empty', 'Expanded');
    assert.equal(await pageA.$$eval('#cardList .directory-row[data-depth="1"]', rows => rows.length), 0,
      'an empty bound folder expands to no rows');
    await pageA.click(row(pageA, 'empty') + ' .directory-label');
    await waitState(pageA, 'empty', 'Decorated');
    scenarioA.push({event: 'FD01', state: 'Decorated'});

    await pageA.click(row(pageA, 'reduction') + ' .directory-label');
    await waitState(pageA, 'reduction', 'Expanded');
    assert(await pageA.$(row(pageA, 'reduction') + ' .card-row') || await pageA.$('#cardList [data-depth="1"]'),
      'the expanded folder shows its cards');
    scenarioA.push({event: 'FD04', state: 'Expanded'});
    await pageA.click(row(pageA, 'reduction') + ' .directory-label');
    await waitState(pageA, 'reduction', 'Decorated');
    scenarioA.push({event: 'FD05', state: 'Decorated'});

    const openedBefore = (await pageA.evaluate(() => window.workspaceFixture.snapshot())).opened.length;
    await pageA.click(row(pageA, 'reduction') + ' .directory-folder-button');
    await waitUntil(pageA, before => window.workspaceFixture.snapshot().opened.length === before + 1, openedBefore);
    const opened = (await pageA.evaluate(() => window.workspaceFixture.snapshot())).opened;
    assert.deepEqual(opened.at(-1), {project: 'reduction'});
    assert.equal(await pageA.$eval(row(pageA, 'reduction'), el => el.getAttribute('aria-expanded')), 'false',
      'the folder icon does not expand the row');

    // 管理 opens this folder's management without the old directory appearing above the cards.
    await pageA.click(row(pageA, 'reduction') + ' .directory-manage');
    await pageA.waitForFunction(() => document.querySelector('#runRows')?.dataset.screen === 'management');
    await pageA.waitForSelector('.superagent-panel-shell', {visible: true});
    assert.equal(await managing(pageA), true);
    const title = await pageA.$eval('.superagent-panel-title h2', el => el.textContent);
    assert(title.includes('reduction'), 'management names the folder it was opened from: ' + title);
    assert.equal((await pageFacts(pageA)).panelShown, false,
      'opening management does not bring back the old workspace directory');
    await capture(pageA, 'cards-management-open');
    scenarioA.push({event: 'FD10', state: 'Managing'});
    await pageA.evaluate(() => document.querySelector('.superagent-panel-shell .secondary-btn')?.click());
    await pageA.waitForFunction(() => !document.querySelector('.superagent-panel-shell'));
    await waitState(pageA, 'reduction', 'Decorated');
    const restored = await pageFacts(pageA);
    assert.equal(restored.panelShown, false, 'closing management returns to the plain card directory');
    assert(!restored.text.includes('工作区'), 'the restored card directory must not say 工作区');
    assert.equal(restored.counts.filter(count => count.folder === 'reduction').length, 4,
      'closing management does not duplicate the folder counts');
    scenarioA.push({event: 'FD11', state: 'Decorated'});

    // The row is still one tree item: Space opens it, ArrowDown enters its first card.
    await pageA.focus(row(pageA, 'reduction'));
    await pageA.keyboard.press('Space');
    await waitState(pageA, 'reduction', 'Expanded');
    await pageA.keyboard.press('ArrowDown');
    assert.equal(await pageA.evaluate(() => document.activeElement?.classList.contains('card-row')), true,
      'keyboard navigation reaches the card inside the decorated folder');
    await pageA.keyboard.press('ArrowUp');
    await pageA.keyboard.press('Enter');
    await waitState(pageA, 'reduction', 'Decorated');
    // A narrow desktop window keeps the counts on the row and does not overflow the list.
    await pageA.setViewport({width: 390, height: 844, deviceScaleFactor: 1});
    const narrow = await pageA.$eval(row(pageA, 'reduction'), el => ({
      counts: el.querySelectorAll('[data-task-count]').length,
      inside: el.getBoundingClientRect().right <= innerWidth + 0.5,
      overflow: document.getElementById('cardList').scrollWidth > document.getElementById('cardList').clientWidth + 1,
    }));
    assert.deepEqual(narrow, {counts: 4, inside: true, overflow: false});
    assert.deepEqual(pageA.previewErrors, []);
  } finally { await pageA.browserContext().close(); }

  const scenarioB = [];
  const pageB = await open(envelope([
    {project: 'study', name: 'study', scope: 'scope-study', writable: false},
    bound('reduction', {taskCounts: counts(0, 0, 0, 0)}),
  ]));
  try {
    await waitState(pageB, 'study', 'CountsUnknown');
    assert.equal(await pageB.$eval(row(pageB, 'study'), el => el.querySelectorAll('[data-task-count]').length), 0);
    assert.equal(await pageB.$eval(row(pageB, 'study') + ' .directory-unknown', el => el.textContent), '任务数未知');
    scenarioB.push({event: 'FD02', state: 'CountsUnknown'});
    await reconfigure(pageB, envelope([
      {project: 'study', name: 'study', scope: 'scope-study', writable: false, taskCounts: counts(5, 0, 2, 1)},
      bound('reduction', {taskCounts: counts(0, 0, 0, 0)}),
    ]));
    await waitState(pageB, 'study', 'Decorated');
    scenarioB.push({event: 'FD07', state: 'Decorated'});
    await reconfigure(pageB, envelope([
      {project: 'study', name: 'study', scope: 'scope-study', writable: false},
      bound('reduction', {taskCounts: counts(0, 0, 0, 0)}),
    ]));
    await waitState(pageB, 'study', 'CountsUnknown');
    scenarioB.push({event: 'FD06', state: 'CountsUnknown'});
    assert.deepEqual(pageB.previewErrors, []);
  } finally { await pageB.browserContext().close(); }

  const scenarioC = [];
  const pageC = await open(envelope([
    {project: 'offline', name: 'offline', scope: '', writable: false, taskCounts: counts(1, 0, 0, 0)},
  ]));
  try {
    await waitState(pageC, 'offline', 'DirectoryUnavailable');
    const missing = await pageC.$eval(row(pageC, 'offline'), el => ({
      permission: el.querySelector('.directory-access')?.textContent,
      folder: Boolean(el.querySelector('.directory-folder-button')),
      manage: Boolean(el.querySelector('.directory-manage'))}));
    assert.deepEqual(missing, {permission: '目录不可用', folder: false, manage: true});
    scenarioC.push({event: 'FD03', state: 'DirectoryUnavailable'});
    await reconfigure(pageC, envelope([
      {project: 'offline', name: 'offline', scope: 'scope-offline', writable: false, taskCounts: counts(1, 0, 0, 0)},
    ]));
    await waitState(pageC, 'offline', 'Decorated');
    assert.equal(await pageC.$eval(row(pageC, 'offline') + ' .directory-access', el => el.textContent), '只读');
    assert.equal(await pageC.$eval(row(pageC, 'offline'), el => Boolean(el.querySelector('.directory-folder-button'))), true);
    scenarioC.push({event: 'FD09', state: 'Decorated'});
    await reconfigure(pageC, envelope([
      {project: 'offline', name: 'offline', scope: '', writable: false, taskCounts: counts(1, 0, 0, 0)},
    ]));
    await waitState(pageC, 'offline', 'DirectoryUnavailable');
    scenarioC.push({event: 'FD08', state: 'DirectoryUnavailable'});
    assert.deepEqual(pageC.previewErrors, []);
  } finally { await pageC.browserContext().close(); }

  const covered = diagram.machine.verifyCoverage([scenarioA, scenarioB, scenarioC]).sort();
  const tampered = structuredClone(scenarioA);
  tampered[0].state = 'Plain';
  assert.throws(() => diagram.machine.verifyTrace(tampered), /FD01/);
  const missing = [scenarioA.filter(item => !['FD05', 'FD10', 'FD11'].includes(item.event)), scenarioB, scenarioC];
  assert.throws(() => diagram.machine.verifyCoverage(missing), /FD05/);
  const missingManagement = [scenarioA.filter(item => item.event !== 'FD11'), scenarioB, scenarioC];
  assert.throws(() => diagram.machine.verifyCoverage(missingManagement), /FD11/);
  report.negativeChecks = {tamperedState: 'rejected at FD01', missingEdge: 'rejected at FD05',
    missingManagementEdge: 'rejected at FD11'};
  report.status = 'passed';
  report.edges = covered;
  report.scenarios = [scenarioA, scenarioB, scenarioC];
  console.log('PASS card directory workspace rows ' + covered.join(' '));
} catch (error) {
  report.status = 'failed';
  report.error = String(error?.message ?? error);
  throw error;
} finally {
  await preview?.close();
  if (output) {
    await fs.mkdir(output, {recursive: true});
    await fs.writeFile(path.join(output, 'report.json'), JSON.stringify(report, null, 2) + '\n');
  }
}
