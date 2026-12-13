// The 等你 count on 全部任务 opens the waiting-question list. Diagram and edge numbers:
// docs/plugin/standard/cards/card-directory.md (等你回答的问题).
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import path from 'node:path';
import {openPreview, previewTaskActivity} from '../../../support/browser/browser-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';
import {installPreviewCardWrites} from '../../../support/browser/card-write-fixture.mjs';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const diagram = await readDocumentedMachine(new URL('../../../../../docs/plugin/standard/cards/card-directory.md', import.meta.url),
  {section: '等你回答的问题', labels: {
    WQ01: '点行上的「等你」打开待回答列表', WQ02: '从全部任务的「回答」进入并定位这一条',
    WQ03: '在一条问题上写回答', WQ11: '刷新时保留正在写的字', WQ04: '点发送',
    WQ05: '宿主接受这条消息', WQ06: '宿主拒绝这条消息', WQ07: '保留输入后再次发送',
    WQ08: '刷新时这一条仍在，保持已发送', WQ09: '刷新后这一条消失，其他问题还在',
    WQ10: '刷新后最后一个问题消失', WQ12: '回到全部任务或关闭', WQ13: '关闭待回答列表'}});

const output = process.argv[2] ? path.resolve(process.argv[2]) : null;
if (output) await fs.mkdir(output, {recursive: true});
const sourceAssets = process.argv.includes('--source') || process.env.REDUCTION_TEST_SOURCE_ASSETS === '1';
const report = {schema: 1, status: 'running', negativeControl: null,
  specification: 'docs/plugin/standard/cards/card-directory.md', edges: [], scenarios: [], screenshots: []};

const cards = {'reduction/plan': {purpose: '', text: '<p>计划</p>'}};
const counts = (a, b, c, d) => ({succeeded: a, inProgress: b, waiting: c, interrupted: d});
const envelope = rows => ({protocol: 'superagent-workspace-v1', workspaces: rows});
const directoryFor = waiting => envelope([
  {project: 'reduction', name: 'reduction', writable: true, available: true, folderOnly: true, taskCounts: null},
  {project: 'beta', name: '全部任务', scope: 'scope-beta', writable: true,
    allTasks: true, taskCounts: counts(0, 1, waiting, 0)},
]);
const shortQuestion = '先整理哪一类卡片？';
const longQuestion = '周会放在上午还是下午？请按上个月的排期、参会人的空闲时间和会议室的可用来给出理由。'.repeat(6);
const longPreview = longQuestion.slice(0, 12);
const waitingPair = () => [
  {ticket_id: 't1', title: '核对目录任务', question: shortQuestion, chars: shortQuestion.length, read: 'ticket/t1/attention'},
  {ticket_id: 't2', title: '准备周会', question: longPreview, chars: longQuestion.length, read: 'ticket/t2/attention'},
];
const meetingTicket = {ticket_id: 'tc', title: '整理会议记录', state: 'person/answer',
  attention: {question: '会议记录按项目分还是按日期分？'}, worker: {running: false, exists: true}};

// Host data only: the loaded application owns every row, control and interaction handler.
function installHost({settings, cards, directory, activity, waiting, tickets, skin, longQuestion}) {
  const state = {directory, cards, activity, waiting, tickets, submissions: [], accept: true,
    calls: [], opened: [], longPages: {
      'ticket/t2/attention': {protocol: 'superagent-workspace-v1', text: longQuestion.slice(0, 20),
        offset: 0, next_query: 'ticket/t2/attention#20@rev', nextReference: null},
      'ticket/t2/attention#20@rev': {protocol: 'superagent-workspace-v1', text: longQuestion.slice(20),
        offset: 20, next_query: null, nextReference: null},
    }};
  const copy = value => structuredClone(value);
  const syncWaitingCount = () => {
    const row = state.directory?.workspaces?.find(item => item.project === 'beta');
    if (row?.taskCounts) row.taskCounts.waiting = state.waiting.length;
  };
  const respond = (action, args = {}) => {
    state.calls.push({action, args: copy(args)});
    if (action === 'directory') return copy(state.directory);
    if (action === 'open-folder') { state.opened.push(copy(args)); return {ok: true}; }
    if (action === 'panel') return {workspaceId: String(args.workspaceId ?? ''),
      workspaceBinding: String(args.workspaceBinding ?? ''), status: 200, body: '{}'};
    if (action === 'questions') return [];
    if (action === 'topics') return {};
    if (action === 'tasks') {
      if (args.query === 'waiting') return copy({protocol: 'superagent-workspace-v1',
        waiting: state.waiting, waiting_total: state.waiting.length});
      if (args.query) return copy(state.longPages[args.query] ||
        {protocol: 'superagent-workspace-v1', text: '', next_query: null});
      return copy({protocol: 'superagent-workspace-v1', tickets: state.tickets,
        tickets_total: state.tickets.length, offset: 0, has_more: false});
    }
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
    configure(values) { Object.assign(state, values); syncWaitingCount(); },
    snapshot() { return copy(state); },
  };
  window.Android = {
    loadSettings: () => JSON.stringify(settings),
    loadAppearance: () => JSON.stringify({language: {value: 'zh'}, skin: {value: skin}}),
    setAppearance: () => true,
    loadHistory: () => '[]',
    submitText: text => { state.submissions.push(text); return state.accept; },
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
    localStorage.setItem('reduction.skin', skin);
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
async function openDirectory({directory, waiting, tickets = [], skin = 'white_minimal'} = {}) {
  const page = await preview.newPage();
  page.setDefaultTimeout(7000);
  await page.setViewport({width: 1440, height: 1000, deviceScaleFactor: 1});
  await page.emulateMediaFeatures([{name: 'prefers-reduced-motion', value: 'reduce'}]);
  await page.evaluateOnNewDocument(installHost, {settings: previewSettings(), cards, directory,
    activity: previewTaskActivity(), waiting, tickets, skin, longQuestion});
  await page.evaluateOnNewDocument(installPreviewCardWrites);
  await page.goto(preview.origin + '/?capture=1', {waitUntil: 'domcontentloaded'});
  await page.waitForSelector('#splash', {hidden: true});
  await page.click('#tabCards');
  await page.waitForFunction(() => document.querySelector('#allTasksRow')?.hidden === false);
  return page;
}
const waitingRow = '#allTasksRow [data-task-count="waiting"]';
const entry = (id, part = '') => '#runRows [data-waiting-ticket="' + id + '"]' + part;
async function pageState(page) {
  return page.evaluate(() => {
    const rows = document.getElementById('runRows'), panel = document.getElementById('runProgress');
    if (!rows || panel?.classList.contains('hidden') || rows.dataset.screen !== 'waiting') return 'Closed';
    const items = [...rows.querySelectorAll('[data-waiting-ticket]')];
    if (!items.length) return 'Empty';
    if (items.some(item => item.dataset.waitingStatus === 'sending')) return 'Sending';
    if (items.some(item => item.dataset.waitingStatus === 'sent')) return 'Sent';
    if (items.some(item => item.dataset.waitingStatus === 'failed')) return 'Failed';
    if (items.some(item => item.querySelector('.waiting-answer')?.value.trim())) return 'Writing';
    return 'Open';
  });
}
async function waitState(page, expected) {
  await page.waitForFunction(expected => {
    const rows = document.getElementById('runRows'), panel = document.getElementById('runProgress');
    if (!rows || panel?.classList.contains('hidden') || rows.dataset.screen !== 'waiting') return expected === 'Closed';
    const items = [...rows.querySelectorAll('[data-waiting-ticket]')];
    if (!items.length) return expected === 'Empty';
    if (items.some(item => item.dataset.waitingStatus === 'sending')) return expected === 'Sending';
    if (items.some(item => item.dataset.waitingStatus === 'sent')) return expected === 'Sent';
    if (items.some(item => item.dataset.waitingStatus === 'failed')) return expected === 'Failed';
    if (items.some(item => item.querySelector('.waiting-answer')?.value.trim())) return expected === 'Writing';
    return expected === 'Open';
  }, {}, expected);
}
async function facts(page) {
  return page.evaluate(() => ({
    state: (() => {
      const rows = document.getElementById('runRows'), panel = document.getElementById('runProgress');
      if (!rows || panel?.classList.contains('hidden') || rows.dataset.screen !== 'waiting') return 'Closed';
      const items = [...rows.querySelectorAll('[data-waiting-ticket]')];
      if (!items.length) return 'Empty';
      if (items.some(item => item.dataset.waitingStatus === 'sending')) return 'Sending';
      if (items.some(item => item.dataset.waitingStatus === 'sent')) return 'Sent';
      if (items.some(item => item.dataset.waitingStatus === 'failed')) return 'Failed';
      if (items.some(item => item.querySelector('.waiting-answer')?.value.trim())) return 'Writing';
      return 'Open';
    })(),
    screen: document.getElementById('runRows')?.dataset.screen ?? '',
    entries: [...document.querySelectorAll('#runRows [data-waiting-ticket]')].map(item => ({
      id: item.dataset.waitingTicket,
      title: item.querySelector('.waiting-question-title')?.textContent ?? '',
      question: item.querySelector('.waiting-question-text')?.textContent ?? '',
      status: item.dataset.waitingStatus ?? '',
      text: item.querySelector('.waiting-answer')?.value ?? '',
      sendDisabled: item.querySelector('.waiting-send')?.disabled ?? null,
      statusText: item.querySelector('.waiting-status')?.textContent ?? '',
    })),
    empty: document.querySelector('#runRows .waiting-empty')?.textContent ?? '',
    back: [...document.querySelectorAll('#runRows button')].some(button => button.textContent === '回到全部任务'),
  }));
}
async function capture(page, name) {
  if (!output) return;
  const file = name + '.png';
  await page.screenshot({path: path.join(output, file), fullPage: true});
  report.screenshots.push(file);
}
async function waitUntil(page, predicate, value) {
  const deadline = Date.now() + 7000;
  while (Date.now() < deadline) {
    if (await page.evaluate(predicate, value)) return;
    await new Promise(resolve => setTimeout(resolve, 50));
  }
  throw new Error('waitUntil timed out');
}
async function refreshWaiting(page) {
  const before = await page.evaluate(() => window.workspaceFixture.snapshot().calls
    .filter(call => call.action === 'tasks' && call.args.query === 'waiting').length);
  await page.evaluate(() => window.dispatchEvent(new Event('reduction-tasks-changed')));
  await waitUntil(page, before => window.workspaceFixture.snapshot().calls
    .filter(call => call.action === 'tasks' && call.args.query === 'waiting').length > before, before);
  await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => setTimeout(resolve, 0))));
}
function configureWaiting(page, waiting, tickets) {
  return page.evaluate(({waiting, tickets}) => {
    window.workspaceFixture.configure(tickets === undefined ? {waiting} : {waiting, tickets});
    window.dispatchEvent(new Event('reduction-tasks-changed'));
  }, {waiting, tickets});
}
try {
  preview = await openPreview({sourceAssets});

  const scenarioA = [];
  const pageA = await openDirectory({directory: directoryFor(2), waiting: waitingPair()});
  try {
    const initialRow = await pageA.$eval(waitingRow, element => ({
      tag: element.tagName, label: element.getAttribute('aria-label'), text: element.textContent.trim(),
      tabIndex: element.tabIndex,
    }));
    assert.equal(initialRow.tag, 'BUTTON', 'the 等你 count is an entry when it is not zero');
    assert.equal(initialRow.label, '等你回答 2 个问题');
    assert.equal(initialRow.text, '2');
    assert.equal(initialRow.tabIndex, 0, 'the entry can be reached from the keyboard');

    await pageA.focus(waitingRow);
    await pageA.keyboard.press('Enter');
    await pageA.waitForFunction(() => document.querySelector('#runRows')?.dataset.screen === 'waiting');
    await pageA.waitForSelector('#runRows [data-waiting-ticket]');
    let current = await facts(pageA);
    assert.equal(current.state, 'Open');
    assert.equal(current.entries.length, 2, 'the list has every waiting ticket, no paging');
    assert.deepEqual(current.entries.map(item => item.id), ['t1', 't2']);
    assert.deepEqual(current.entries.map(item => item.title), ['核对目录任务', '准备周会']);
    assert.equal(current.entries[0].question, shortQuestion);
    await pageA.waitForFunction(text => [...document.querySelectorAll('[data-waiting-question="t2"]')]
      .some(element => element.textContent === text), {}, longQuestion);
    current = await facts(pageA);
    assert.equal(current.entries[1].question, longQuestion, 'a long question is read in full through the existing attention page');
    const rowFacts = await pageA.$eval('#allTasksRow', element => [...element.querySelectorAll('[data-task-count]')]
      .map(counter => ({key: counter.dataset.taskCount, value: Number(counter.textContent.trim())})));
    assert.equal(rowFacts.find(item => item.key === 'waiting').value, current.entries.length,
      'the list length is the number on the row');
    await capture(pageA, 'waiting-list-open');
    scenarioA.push({event: 'WQ01', state: 'Open'});

    await pageA.type(entry('t1') + ' .waiting-answer', '先整理学习卡');
    await pageA.type(entry('t2') + ' .waiting-answer', '放在下午');
    await pageA.focus(entry('t2') + ' .waiting-answer');
    assert.equal(await pageState(pageA), 'Writing');
    scenarioA.push({event: 'WQ03', state: 'Writing'});

    await pageA.evaluate(() => { window.__typingBox = document.querySelector('[data-waiting-ticket="t2"] .waiting-answer'); });
    await refreshWaiting(pageA);
    await waitState(pageA, 'Writing');
    assert.equal(await pageA.evaluate(() => window.__typingBox ===
      document.querySelector('[data-waiting-ticket="t2"] .waiting-answer')), true,
      'an unchanged list keeps the very box being typed in, so an input method is not interrupted');
    const preserved = await pageA.evaluate(() => ({
      t1: document.querySelector('[data-waiting-ticket="t1"] .waiting-answer')?.value,
      t2: document.querySelector('[data-waiting-ticket="t2"] .waiting-answer')?.value,
      focused: document.activeElement?.closest?.('[data-waiting-ticket]')?.dataset.waitingTicket,
    }));
    assert.deepEqual(preserved, {t1: '先整理学习卡', t2: '放在下午', focused: 't2'},
      'refresh keeps every draft and does not take focus');
    scenarioA.push({event: 'WQ11', state: 'Writing'});
    await pageA.evaluate(() => {
      const input = document.querySelector('[data-waiting-ticket="t2"] .waiting-answer');
      input.value = '';
      input.dispatchEvent(new Event('input', {bubbles: true}));
    });
    assert.equal(await pageState(pageA), 'Writing');

    const sending = await pageA.evaluate(() => {
      document.querySelector('[data-waiting-ticket="t1"] .waiting-send').click();
      return document.querySelector('[data-waiting-ticket="t1"]')?.dataset.waitingStatus;
    });
    assert.equal(sending, 'sending', 'the entry shows it is sending before the host answers');
    scenarioA.push({event: 'WQ04', state: 'Sending'});
    await waitState(pageA, 'Sent');
    const afterSend = await facts(pageA);
    const submission = (await pageA.evaluate(() => window.workspaceFixture.snapshot())).submissions;
    assert.deepEqual(submission, ['回答「核对目录任务」的问题：先整理学习卡'],
      'the host receives the ordinary user message with the task title, not a ticket id');
    assert.equal(afterSend.entries[0].text, '', 'an accepted answer clears that entry only');
    assert.equal(afterSend.entries[0].statusText, '已发送，等待处理');
    assert.equal(afterSend.entries[0].sendDisabled, true);
    scenarioA.push({event: 'WQ05', state: 'Sent'});
    await pageA.evaluate(() => document.querySelector('[data-waiting-ticket="t1"] .waiting-send').click());
    assert.equal((await pageA.evaluate(() => window.workspaceFixture.snapshot())).submissions.length, 1,
      'an accepted answer is not sent again');
    await capture(pageA, 'waiting-answer-sent');

    await refreshWaiting(pageA);
    await waitState(pageA, 'Sent');
    const refreshedSent = await facts(pageA);
    assert.equal(refreshedSent.entries.length, 2);
    assert.equal(refreshedSent.entries[0].statusText, '已发送，等待处理');
    assert.equal((await pageA.evaluate(() => window.workspaceFixture.snapshot())).submissions.length, 1);
    scenarioA.push({event: 'WQ08', state: 'Sent'});

    await configureWaiting(pageA, waitingPair().filter(item => item.ticket_id !== 't1'));
    await waitState(pageA, 'Open');
    current = await facts(pageA);
    assert.deepEqual(current.entries.map(item => item.id), ['t2'], 'a handled question leaves the list');
    scenarioA.push({event: 'WQ09', state: 'Open'});

    await configureWaiting(pageA, []);
    await waitState(pageA, 'Empty');
    current = await facts(pageA);
    assert.equal(current.empty, '没有等你回答的问题');
    assert.equal(current.back, true, 'the empty list still leads back to all tasks');
    await capture(pageA, 'waiting-list-empty');
    scenarioA.push({event: 'WQ10', state: 'Empty'});

    await pageA.click('#runRows button::-p-text(回到全部任务)');
    await pageA.waitForFunction(() => document.querySelector('#runRows')?.dataset.screen === 'tasks');
    scenarioA.push({event: 'WQ12', state: 'Closed'});

    const meetingQuestion = meetingTicket.attention.question;
    await configureWaiting(pageA, [{ticket_id: 'tc', title: '整理会议记录', question: meetingQuestion,
      chars: meetingQuestion.length, read: 'ticket/tc/attention'}], [meetingTicket]);
    await pageA.waitForSelector('#runRows [data-native-ticket="tc"] button::-p-text(回答)', {visible: true});
    await pageA.click('#runRows [data-native-ticket="tc"] button::-p-text(回答)');
    await pageA.waitForFunction(() => document.querySelector('#runRows')?.dataset.screen === 'waiting');
    await pageA.waitForSelector('#runRows [data-waiting-ticket="tc"]');
    const located = await pageA.evaluate(() => ({
      focused: document.activeElement?.closest?.('[data-waiting-ticket]')?.dataset.waitingTicket,
      forms: document.querySelectorAll('#runRows textarea').length,
    }));
    assert.equal(located.focused, 'tc', 'the 回答 entry opens the same list at this question');
    assert.equal(located.forms, 1, 'there is one form, not a second waiting UI');
    scenarioA.push({event: 'WQ02', state: 'Open'});

    await pageA.click('#runRows button::-p-text(关闭)');
    await pageA.waitForFunction(() => document.querySelector('#runProgress')?.classList.contains('hidden'));
    assert.equal(await pageState(pageA), 'Closed');
    scenarioA.push({event: 'WQ13', state: 'Closed'});
    assert.deepEqual(pageA.previewErrors, []);
  } finally { await pageA.browserContext().close(); }

  const scenarioB = [];
  const rejectedQuestion = {ticket_id: 'd1', title: '整理学习计划', question: '先做数学还是英语？',
    chars: '先做数学还是英语？'.length, read: 'ticket/d1/attention'};
  const pageB = await openDirectory({directory: directoryFor(1), waiting: [rejectedQuestion]});
  try {
    await pageB.focus(waitingRow);
    await pageB.keyboard.press('Enter');
    await pageB.waitForFunction(() => document.querySelector('#runRows')?.dataset.screen === 'waiting');
    await pageB.waitForSelector('#runRows [data-waiting-ticket="d1"]');
    scenarioB.push({event: 'WQ01', state: 'Open'});
    await pageB.type(entry('d1') + ' .waiting-answer', '先做数学');
    scenarioB.push({event: 'WQ03', state: 'Writing'});

    await pageB.evaluate(() => window.workspaceFixture.configure({accept: false}));
    const failing = await pageB.evaluate(() => {
      document.querySelector('[data-waiting-ticket="d1"] .waiting-send').click();
      return document.querySelector('[data-waiting-ticket="d1"]')?.dataset.waitingStatus;
    });
    assert.equal(failing, 'sending');
    scenarioB.push({event: 'WQ04', state: 'Sending'});
    await waitState(pageB, 'Failed');
    const rejected = await facts(pageB);
    assert.equal(rejected.entries[0].text, '先做数学', 'a rejected answer stays in the input');
    assert.equal(rejected.entries[0].statusText, '发送失败，请重试');
    assert.equal(rejected.entries[0].sendDisabled, false, 'a rejected answer can be sent again');
    scenarioB.push({event: 'WQ06', state: 'Failed'});

    await pageB.evaluate(() => window.workspaceFixture.configure({accept: true}));
    const retrying = await pageB.evaluate(() => {
      document.querySelector('[data-waiting-ticket="d1"] .waiting-send').click();
      return document.querySelector('[data-waiting-ticket="d1"]')?.dataset.waitingStatus;
    });
    assert.equal(retrying, 'sending');
    scenarioB.push({event: 'WQ07', state: 'Sending'});
    await waitState(pageB, 'Sent');
    assert.deepEqual((await pageB.evaluate(() => window.workspaceFixture.snapshot())).submissions,
      ['回答「整理学习计划」的问题：先做数学', '回答「整理学习计划」的问题：先做数学']);
    scenarioB.push({event: 'WQ05', state: 'Sent'});
    assert.deepEqual(pageB.previewErrors, []);
  } finally { await pageB.browserContext().close(); }

  // The count stays a plain, unclickable number at zero, and the three official skins keep the
  // shared form-control surface for the answer box.
  const zeroPage = await openDirectory({directory: directoryFor(0), waiting: []});
  try {
    const zero = await zeroPage.$eval(waitingRow, element => ({
      tag: element.tagName, label: element.getAttribute('aria-label'), tabIndex: element.tabIndex,
    }));
    assert.deepEqual(zero, {tag: 'SPAN', label: null, tabIndex: -1});
    await zeroPage.click('#allTasksRow .directory-label');
    await zeroPage.waitForFunction(() => document.querySelector('#runRows')?.dataset.screen === 'tasks');
    assert.notEqual(await pageState(zeroPage), 'Empty', 'a zero count does not open the waiting list');
    assert.deepEqual(zeroPage.previewErrors, []);
  } finally { await zeroPage.browserContext().close(); }

  for (const skin of ['white_minimal', 'black_minimal', 'handwritten_letter']) {
    const page = await openDirectory({directory: directoryFor(1), waiting: [rejectedQuestion], skin});
    try {
      await page.click(waitingRow);
      await page.waitForFunction(() => document.querySelector('#runRows')?.dataset.screen === 'waiting');
      await page.waitForSelector(entry('d1') + ' .waiting-answer');
      const field = await page.$eval(entry('d1') + ' .waiting-answer', element => {
        const style = getComputedStyle(element), box = element.getBoundingClientRect();
        return {border: style.borderStyle, width: style.borderWidth, background: style.backgroundColor,
          color: style.color, visible: box.width > 0 && box.height > 0};
      });
      assert.equal(field.visible, true, skin + ' shows the answer box');
      assert.equal(field.border, 'solid', skin + ' keeps the solid form-control border');
      assert.notEqual(field.width, '0px', skin + ' draws the border');
      assert.notEqual(field.background, 'rgba(0, 0, 0, 0)', skin + ' fills the control surface');
      assert.notEqual(field.color, field.background, skin + ' keeps the text readable');
      assert.deepEqual(page.previewErrors, []);
    } finally { await page.browserContext().close(); }
  }

  const covered = diagram.machine.verifyCoverage([scenarioA, scenarioB]).sort();
  const tampered = structuredClone(scenarioA);
  tampered[0].state = 'Empty';
  assert.throws(() => diagram.machine.verifyTrace(tampered), /WQ01/);
  const missing = [scenarioA.filter(item => item.event !== 'WQ11'), scenarioB];
  assert.throws(() => diagram.machine.verifyCoverage(missing), /WQ11/);
  report.negativeChecks = {tamperedState: 'rejected at WQ01', missingEdge: 'rejected at WQ11'};
  report.status = 'passed';
  report.edges = covered;
  report.scenarios = [scenarioA, scenarioB];
  console.log('PASS waiting questions ' + covered.join(' '));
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
