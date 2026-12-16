// MCP confirmations in the shared waiting list and the desktop confirmation dialog.
// Specification: docs/plugin/tool/mcp.md (确认项进入待答列表).
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import path from 'node:path';
import {openPreview, previewTaskActivity} from '../../../support/browser/browser-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';
import {installPreviewCardWrites} from '../../../support/browser/card-write-fixture.mjs';
import {repositoryRoot} from '../../../support/repository.cjs';

const root = repositoryRoot(import.meta.url);
const output = process.argv[2] ? path.resolve(process.argv[2]) : null;
if (output) await fs.mkdir(output, {recursive: true});
const report = {schema: 1, status: 'running', negativeControl: null,
  specification: 'docs/plugin/tool/mcp.md', scenarios: [], screenshots: []};

const cards = {'reduction/plan': {purpose: '', text: '<p>计划</p>'}};
const confirmationItem = (id, overrides = {}) => ({
  kind: 'confirmation', id, ticket_id: 't1', title: '整理会议记录',
  tool: 'write_note', description: '写入内容', scope_parameter: 'pid', scope_value: '4242',
  commits: true, ...overrides,
});
const envelope = waiting => ({protocol: 'superagent-workspace-v1', workspaces: [
  {project: 'reduction', name: 'reduction', writable: true, available: true, folderOnly: true, taskCounts: null},
  {project: 'beta', name: '全部任务', scope: 'scope-beta', writable: true, allTasks: true,
    taskCounts: {succeeded: 0, inProgress: 1, waiting: waiting.length, interrupted: 0}, waiting},
]});

function installHost({settings, cards, activity, waiting, desktop, skin}) {
  const state = {waiting, calls: [], answers: [], approvals: [], handledAnswer: false, handledApprove: false,
    toolEvents: []};
  const copy = value => structuredClone(value);
  const envelope = waiting => ({protocol: 'superagent-workspace-v1', workspaces: [
    {project: 'reduction', name: 'reduction', writable: true, available: true, folderOnly: true, taskCounts: null},
    {project: 'beta', name: '全部任务', scope: 'scope-beta', writable: true, allTasks: true,
      taskCounts: {succeeded: 0, inProgress: 1, waiting: waiting.length, interrupted: 0}, waiting},
  ]});
  const directory = () => envelope(copy(state.waiting));
  const notifyResolved = (id, outcome) => {
    for (const source of window.__eventSources || []) source.send({signal: 'approvalResolved', id, outcome});
    window.dispatchEvent(new Event('reduction-tasks-changed'));
  };
  const removeWaiting = id => { state.waiting = state.waiting.filter(item => item.id !== id); };
  const answer = args => {
    state.calls.push({action: 'answer', args: copy(args)});
    state.answers.push(copy(args));
    if (state.handledAnswer) return {ok: true, outcome: 'handled'};
    const outcome = args.decision === 'allow' ? 'approved' : 'denied';
    const item = state.waiting.find(entry => entry.id === args.confirmation);
    removeWaiting(args.confirmation);
    state.toolEvents.push(args.decision === 'allow'
      ? {tool: item?.tool || 'write_note', result: 'continued'}
      : {tool: item?.tool || 'write_note', receipt: '已停止 write_note：需要用户确认后才能执行'});
    notifyResolved(args.confirmation, outcome);
    return {ok: true, outcome};
  };
  const approve = body => {
    state.approvals.push(copy(body));
    if (state.handledApprove) return {ok: true, outcome: 'handled'};
    const outcome = body.allowed ? 'approved' : 'denied';
    const item = state.waiting.find(entry => entry.id === body.id);
    removeWaiting(body.id);
    state.toolEvents.push(body.allowed
      ? {tool: item?.tool || 'write_note', result: 'continued'}
      : {tool: item?.tool || 'write_note', receipt: '已停止 write_note：需要用户确认后才能执行'});
    notifyResolved(body.id, outcome);
    return {ok: true, outcome};
  };
  const respond = (action, args = {}) => {
    state.calls.push({action, args: copy(args)});
    if (action === 'directory') return directory();
    if (action === 'answer') return answer(args);
    if (action === 'tasks' && args.query) return {protocol: 'superagent-workspace-v1', text: '', next_query: null};
    if (action === 'tasks') return {protocol: 'superagent-workspace-v1', tickets: [], tickets_total: 0,
      offset: 0, has_more: false, waiting: copy(state.waiting), waiting_total: state.waiting.length};
    if (action === 'topics') return {};
    return {};
  };
  const original = window.fetch.bind(window);
  window.fetch = async (input, init) => {
    const url = new URL(typeof input === 'string' ? input : input.url, location.href);
    if (url.pathname.startsWith('/chief/')) {
      const value = respond(url.pathname.slice(7), JSON.parse(init?.body || '{}'));
      return new Response(JSON.stringify(value), {status: 200, headers: {'Content-Type': 'application/json'}});
    }
    if (url.pathname === '/approve') {
      return new Response(JSON.stringify(approve(JSON.parse(init?.body || '{}'))),
        {status: 200, headers: {'Content-Type': 'application/json'}});
    }
    if (url.pathname.startsWith('/bridge/')) {
      return new Response(JSON.stringify({result: null}), {status: 200, headers: {'Content-Type': 'application/json'}});
    }
    return original(input, init);
  };
  class FakeEventSource {
    constructor(url) { this.url = url; this.closed = false; (window.__eventSources ||= []).push(this); }
    close() { this.closed = true; }
    send(value) { this.onmessage?.({data: JSON.stringify(value)}); }
  }
  window.EventSource = FakeEventSource;
  const android = {
    loadSettings: () => JSON.stringify(settings),
    loadAppearance: () => JSON.stringify({language: {value: 'zh'}, skin: {value: skin}}),
    setAppearance: () => true,
    loadHistory: () => '[]',
    submitText: () => true,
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
    taskRead: (id, operation, raw) => {
      const value = respond(operation, JSON.parse(raw || '{}'));
      window.Native.onTaskRead(id, JSON.stringify({value}));
    },
  };
  window.Android = android;
  window.__fixtureAndroid = android;
  try {
    localStorage.setItem('reduction.skin', skin);
    localStorage.setItem('reduction.lang', 'zh');
  } catch (_) {}
  if (desktop) {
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
  window.confirmationFixture = {
    configure(values) { Object.assign(state, values); },
    snapshot() { return copy(state); },
    sendSignal(value) { window.__eventSources.at(-1)?.send(value); },
  };
}

let preview;
async function openPage({waiting, desktop = true, skin = 'white_minimal', width = 1440, height = 1000} = {}) {
  const page = await preview.newPage();
  page.setDefaultTimeout(7000);
  await page.setViewport({width, height, deviceScaleFactor: 1, isMobile: !desktop, hasTouch: !desktop});
  await page.emulateMediaFeatures([{name: 'prefers-reduced-motion', value: 'reduce'}]);
  await page.evaluateOnNewDocument(installHost, {settings: previewSettings(), cards,
    activity: previewTaskActivity(), waiting, desktop, skin});
  await page.evaluateOnNewDocument(installPreviewCardWrites);
  await page.goto(preview.origin + '/?capture=1', {waitUntil: 'domcontentloaded'});
  await page.waitForSelector('#splash', {hidden: true});
  await page.click('#tabCards');
  await page.waitForFunction(() => document.querySelector('#allTasksRow')?.hidden === false);
  return page;
}
const waitingRow = '#allTasksRow [data-task-count="waiting"]';
const item = id => `#runRows [data-waiting-ticket="${id}"]`;
async function openWaiting(page) {
  await page.click(waitingRow);
  await page.waitForFunction(() => document.querySelector('#runRows')?.dataset.screen === 'waiting');
  await page.waitForSelector('#runRows [data-waiting-ticket]');
}
async function facts(page) {
  return page.evaluate(() => ({
    entries: [...document.querySelectorAll('#runRows [data-waiting-ticket]')].map(node => ({
      id: node.dataset.waitingTicket,
      kind: node.dataset.waitingKind || '',
      text: node.textContent,
      status: node.dataset.waitingStatus || '',
      statusText: node.querySelector('.waiting-status')?.textContent || '',
      allowDisabled: node.querySelector('.waiting-confirm-allow')?.disabled ?? null,
      denyDisabled: node.querySelector('.waiting-confirm-deny')?.disabled ?? null,
    })),
    dialog: document.querySelector('dialog.approval-dialog')?.textContent || '',
    dialogOpen: Boolean(document.querySelector('dialog.approval-dialog')?.open),
  }));
}
async function loadDesktopDialogScripts(page) {
  const js = await fs.readFile(path.join(root, 'app/desktop-host/resources/desktop.js'), 'utf8');
  const css = await fs.readFile(path.join(root, 'app/desktop-host/resources/desktop.css'), 'utf8');
  await page.addStyleTag({content: css});
  await page.evaluate(() => {
    class FixtureXhr {
      constructor() { this.status = 200; this.responseText = '{"result":null}'; }
      open(method, url) { this.method = method; this.url = url; }
      setRequestHeader() {}
      send() { this.responseText = JSON.stringify({result: null}); }
    }
    window.__nativeXhr = window.XMLHttpRequest;
    window.XMLHttpRequest = FixtureXhr;
  });
  await page.addScriptTag({content: js});
  await page.evaluate(() => { window.reductionDesktopPaint = Promise.resolve(); });
  await page.waitForFunction(() => (window.__eventSources || []).length > 0);
  await page.evaluate(() => { window.Android = window.__fixtureAndroid; });
  await page.evaluate(() => window.confirmationFixture.sendSignal(
    {signal: 'chatSnapshot', epoch: 'fixture', sequence: 0, history: [], active: null, playingId: null}));
}
async function showDialog(page, confirmation) {
  await page.evaluate(confirmation => window.confirmationFixture.sendSignal({
    signal: 'approval', id: confirmation.id,
    title: '确认执行不可逆的工具',
    message: `任务：${confirmation.title}\n工具：${confirmation.tool}\n操作：${confirmation.tool}（${confirmation.description}）\n同意范围：${confirmation.scope_parameter}=${confirmation.scope_value}\n是否会提交：是`,
  }), confirmation);
  await page.waitForSelector('dialog.approval-dialog[open]');
}
async function capture(page, name) {
  if (!output) return;
  const file = name + '.png';
  await page.screenshot({path: path.join(output, file), fullPage: true});
  report.screenshots.push(file);
}

try {
  preview = await openPreview();

  // Desktop: the dialog and one pending-list item describe the same confirmation; either answers it.
  const desktopScenario = [];
  const first = confirmationItem('confirm-1');
  const page = await openPage({waiting: [first], desktop: true});
  try {
    await loadDesktopDialogScripts(page);
    await openWaiting(page);
    let current = await facts(page);
    assert.equal(current.entries.length, 1);
    assert.equal(current.entries[0].kind, 'confirmation');
    const text = current.entries[0].text;
    for (const expected of ['任务：整理会议记录', '同意范围（pid）：4242', '动作：write_note（写入内容）', '是否会提交：会提交'])
      assert.ok(text.includes(expected), 'confirmation item shows ' + expected + ': ' + text);
    assert.equal(await page.$eval(item('confirm-1') + ' .waiting-confirm-allow', node => node.textContent), '同意');
    assert.equal(await page.$eval(item('confirm-1') + ' .waiting-confirm-deny', node => node.textContent), '拒绝');
    await showDialog(page, first);
    current = await facts(page);
    assert.equal(current.dialogOpen, true, 'desktop confirmation dialog is visible while the list item is present');
    assert.equal(current.entries.length, 1, 'the pending list keeps the same item while the dialog is open');
    await capture(page, 'confirmation-dialog-and-list');

    await page.click(item('confirm-1') + ' .waiting-confirm-allow');
    await page.waitForFunction(() => !document.querySelector('#runRows [data-waiting-ticket="confirm-1"]'));
    await page.waitForFunction(() => !document.querySelector('dialog.approval-dialog'));
    let snapshot = await page.evaluate(() => window.confirmationFixture.snapshot());
    assert.deepEqual(snapshot.answers, [{confirmation: 'confirm-1', decision: 'allow'}],
      'the list sends the shared answer route with the confirmation id and allow');
    assert.equal(snapshot.approvals.length, 0, 'the dialog did not send a second answer');
    assert.equal(snapshot.toolEvents[0].result, 'continued', 'the host continues the tool after list approval');
    desktopScenario.push({step: 'list-allowed', dialog: false, item: false, answer: snapshot.answers[0]});

    const second = confirmationItem('confirm-2', {title: '发送消息', tool: 'send_message', description: '发送消息', commits: true});
    await page.evaluate(waiting => window.confirmationFixture.configure({waiting}), [second]);
    await page.evaluate(() => window.dispatchEvent(new Event('reduction-tasks-changed')));
    await page.waitForSelector(item('confirm-2'), {visible: true});
    await showDialog(page, second);
    assert.equal((await facts(page)).entries.length, 1);
    await page.click('dialog.approval-dialog[open] .approval-deny');
    await page.waitForFunction(() => !document.querySelector('#runRows [data-waiting-ticket="confirm-2"]'));
    await page.waitForFunction(() => !document.querySelector('dialog.approval-dialog'));
    snapshot = await page.evaluate(() => window.confirmationFixture.snapshot());
    assert.deepEqual(snapshot.approvals, [{id: 'confirm-2', allowed: false}],
      'the dialog sends deny for the same confirmation id');
    assert.equal(snapshot.answers.length, 1, 'the list did not send another answer');
    assert.match(snapshot.toolEvents.at(-1).receipt, /已停止.*需要用户确认/,
      'the host gives the model a denial receipt after dialog refusal');
    desktopScenario.push({step: 'dialog-denied', dialog: false, item: false, approval: snapshot.approvals[0]});

    const third = confirmationItem('confirm-3');
    await page.evaluate(waiting => window.confirmationFixture.configure({waiting, handledAnswer: true}), [third]);
    await page.evaluate(() => window.dispatchEvent(new Event('reduction-tasks-changed')));
    await page.waitForSelector(item('confirm-3'), {visible: true});
    await page.click(item('confirm-3') + ' .waiting-confirm-allow');
    await page.waitForFunction(() => document.querySelector('#runRows [data-waiting-ticket="confirm-3"] .waiting-status')?.textContent === '已处理');
    current = await facts(page);
    assert.equal(current.entries[0].statusText, '已处理', 'a later answer displays 已处理');
    assert.equal(current.entries[0].allowDisabled, true);
    desktopScenario.push({step: 'later-answer-handled', status: current.entries[0].statusText});
    assert.deepEqual(page.previewErrors, []);
  } finally { await page.browserContext().close(); }

  // Phone: the same shared page shows the same pending item and answers through taskRead.
  const phoneScenario = [];
  const phoneItem = confirmationItem('confirm-phone', {title: '手机上的任务', tool: 'hotkey', description: '按快捷键'});
  const phone = await openPage({waiting: [phoneItem], desktop: false, width: 390, height: 844});
  try {
    await openWaiting(phone);
    let current = await facts(phone);
    assert.equal(current.entries.length, 1);
    assert.equal(current.entries[0].kind, 'confirmation');
    assert.ok(current.entries[0].text.includes('任务：手机上的任务'));
    assert.ok(current.entries[0].text.includes('动作：hotkey（按快捷键）'));
    await phone.click(item('confirm-phone') + ' .waiting-confirm-deny');
    await phone.waitForFunction(() => !document.querySelector('#runRows [data-waiting-ticket="confirm-phone"]'));
    const snapshot = await phone.evaluate(() => window.confirmationFixture.snapshot());
    assert.deepEqual(snapshot.answers, [{confirmation: 'confirm-phone', decision: 'deny'}],
      'phone shares the same list item and answer payload through taskRead');
    phoneScenario.push({step: 'phone-list-answer', answer: snapshot.answers[0]});
    assert.deepEqual(phone.previewErrors, []);
  } finally { await phone.browserContext().close(); }

  report.scenarios = [
    ...desktopScenario.map(entry => ({surface: 'desktop', ...entry})),
    ...phoneScenario.map(entry => ({surface: 'phone-shared-page', ...entry})),
  ];
  report.status = 'passed';
  console.log('PASS waiting confirmation desktop/phone shared list');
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
