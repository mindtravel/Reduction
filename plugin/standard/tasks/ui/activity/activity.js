import { dependencyGraph } from './dependency-graph.js';
import { activityEntries, decodeActivity, detailKey, statusClass } from './activity-entries.js';
import { callBridge } from '../../core/bridge.js';
import { LEDGER_CARD } from '../../core/state.js';

// The subtask card: what the staff are doing, how far each has got, and what a
// finished one handed back. A plan is shown as its nodes and what each waits for; the
// unattached runs are grouped by kind. Everything is read-only here — it is a window on
// the record the app keeps, not a second way to change it.

let ledgerView = false;
let localActivity = false;
let recent = [];
const badge = document.getElementById('agentActivity');
let runs = [];
let plans = [];
let ticker;
const panel = document.getElementById('runProgress');
const rows = document.getElementById('runRows');

/** The details a reader has opened, so a new report does not close what is being read. */
const openKeys = new Set();
const selectedAttempts = new Map();

const cardPage = document.getElementById('cardPage');
/** True while something is being worked on: only then does the panel sit over an open card. */
function hasActive() {
  return runs.some((run) => !run.finished);
}
function placePanel() {
  if (document.getElementById('openChief') || document.documentElement.classList.contains('desktop-client')) return;
  const parent = cardPage.classList.contains('hidden') || (!ledgerView && !hasActive())
    ? document.getElementById('cardsPage')
    : cardPage;
  const body = document.getElementById('cardBody');
  const at = ledgerView && parent === cardPage ? body : parent.firstElementChild;
  if (panel.parentNode !== parent || (ledgerView && panel.nextElementSibling !== body)) {
    parent.insertBefore(panel, at?.parentNode === parent ? at : null);
  }
}
new MutationObserver(placePanel).observe(cardPage, { attributes: true, attributeFilter: ['class'] });

function el(tag, className, text) {
  const node = document.createElement(tag);
  if (className) node.className = className;
  if (text !== undefined && text !== null) node.textContent = String(text);
  return node;
}

function seconds(startedAt) {
  return Math.max(0, Math.floor((Date.now() - Number(startedAt || 0)) / 1000));
}

function time(value) {
  const seconds = Math.max(0, Math.floor(value));
  if (seconds < 60) return seconds + ' 秒';
  if (seconds < 3600) return Math.floor(seconds / 60) + ' 分 ' + (seconds % 60) + ' 秒';
  return Math.floor(seconds / 3600) + ' 时 ' + Math.floor((seconds % 3600) / 60) + ' 分';
}

function statusIcon(status) {
  const icon = el('span', 'tool-dot run-dot ' + statusClass(status));
  icon.setAttribute('role','img');
  icon.setAttribute('aria-label',status);
  icon.title = status;
  return icon;
}

function attemptHistory(key, history) {
  const savedKey = 'history:' + JSON.stringify(key);
  const list = el('details', 'run-history');
  list.append(el('summary', 'run-history-title', '执行记录（' + history.length + '）'));
  const selector = el('select', 'run-history-select');
  selector.setAttribute('aria-label', '选择执行记录');
  const body = el('div', 'run-history-body');
  for (const item of [...history].reverse()) {
    selector.add(new Option('#' + (item.label || item.number) + ' · ' + (item.role || '执行') + ' · ' + item.status, String(item.number)));
  }
  if (history.some(item => String(item.number) === selectedAttempts.get(savedKey))) selector.value = selectedAttempts.get(savedKey);
  function showAttempt() {
    selectedAttempts.set(savedKey, selector.value);
    const detail = parse(callBridge('agentActivityDetail', JSON.stringify(detailKey({ kind: 'attempt', number: Number(selector.value) })))) || {};
    body.replaceChildren();
    for (const [field,label] of [['task','执行目标'],['result','执行结果'],['dispatchError','未派发'],['evidence','文件改动']]) {
      if (detail[field]) body.append(el('strong','run-section-title',label), el('pre','run-text',detail[field]));
    }
  }
  if (openKeys.has(savedKey)) { list.open = true; showAttempt(); }
  list.ontoggle = () => {
    if (!list.isConnected) return;
    if (list.open) { openKeys.add(savedKey); if (!body.childElementCount) showAttempt(); }
    else openKeys.delete(savedKey);
  };
  selector.onchange = showAttempt;
  list.append(selector,body);
  return list;
}

function disclosure(key, label, summary, sections, attemptCount = 1) {
  const available = attemptCount > 1 || sections.some(section => section[2]);
  const container = el(available ? 'details' : 'div', 'run-record');
  if (!available) { container.append(summary); return container; }
  const control = el('summary','run-record-toggle');
  control.title = label;
  control.setAttribute('aria-label', label + ' · ' + summary.textContent);
  control.append(summary);
  const content = el('div','run-record-body');
  container.append(control, content);
  function load() {
    if (content.childElementCount) return;
    const detail = parse(callBridge('agentActivityDetail', JSON.stringify(key))) || {};
    for (const [property, title, excerpt] of sections) {
      if (!detail[property] && !excerpt) continue;
      content.append(el('strong','run-section-title',title), el('pre','run-text',detail[property] || excerpt));
    }
    if (detail.history?.length > 1) content.append(attemptHistory(key, detail.history));
  }
  const savedKey = JSON.stringify(key);
  control.dataset.detail = savedKey;
  if (openKeys.has(savedKey)) { container.open = true; load(); }
  container.ontoggle = () => {
    if (!container.isConnected) return;
    if (container.open) { openKeys.add(savedKey); load(); }
    else openKeys.delete(savedKey);
  };
  return container;
}

function nodeRow(plan, node) {
  const status = node.status || '待开始';
  const item = el('li', 'run-node status-' + statusClass(status));
  const head = el('div', 'run-node-head');
  const label = node.label || node.taskNumber;
  head.append(statusIcon(status), el('span', 'run-node-title', [label ? '#' + label : '',node.title || node.id].filter(Boolean).join(' ')), el('span','run-state-text',status));
  item.append(disclosure(detailKey({ kind: 'node', planId: plan.id, nodeId: node.id }), '展开或收起 '+(node.title || node.id), head, [
    ['task','目标',node.task], ['deps','依赖',(node.deps || []).join('、')],
    ['attempts','已派发',node.attempts ? node.attempts+' 次' : ''],
    ['error',node.status === '等待环境' ? '环境原因' : '失败原因',node.error],
    ['result','交回的结果',node.result], ['evidence','验收证据',node.evidence]
  ], node.attemptCount));
  const deps = node.deps || [];
  if (deps.length) head.title = '依赖 '+deps.join('、');

  return item;
}

function runRow(run) {
  const status = run.status || (run.finished ? '完成' : '进行中');
  const item = el('li', 'run-item status-' + statusClass(status));
  const head = el('div', 'run-item-head');
  head.appendChild(statusIcon(status));
  const title = el('span', 'run-item-title');
  title.appendChild(el('span', 'run-item-name', '#' + (run.label || run.number) + ' ' + (run.title || '子任务')));
  title.title = run.title || '';
  head.appendChild(title);
  if (run.attemptCount > 1) head.appendChild(el('span','run-state-text',run.attemptCount + ' 条记录'));
  head.appendChild(el('span','run-state-text',status));
  if (!run.finished) {
    const elapsed = el('span', 'run-elapsed', time(seconds(run.startedAt))+'前');
    elapsed.dataset.started = String(run.startedAt || Date.now());
    head.append(elapsed);
  }
  if (typeof run.number === 'string' && /^T[1-9][0-9]*$/.test(run.number)) {
    item.append(head);
    return item;
  }
  item.append(disclosure(detailKey({ kind: 'task', number: run.number }), '展开或收起任务 '+run.number,head, [
    ['task','任务',run.title], ['folder','目录',run.folder],
    ['elapsed','用时',run.finished && run.endedAt && run.startedAt ? time((run.endedAt-run.startedAt)/1000) : ''],
    ['recoveryBlock','恢复条件',run.recoveryBlock], ['dispatchError','未派发',run.dispatchError],
    ['result','交回的结果',run.result], ['evidence','文件改动',run.evidence]
  ], run.attemptCount));
  return item;
}


function viewRuns() {
  if (ledgerView) {
    const history = decodeActivity(parse(callBridge('agentActivityHistory'))).runs;
    if (Array.isArray(history)) return history;
  }
  return recent;
}

function render() {
  if (document.getElementById('openChief') || document.documentElement.classList.contains('desktop-client')) {
    return;
  }
  placePanel();
  const items = runs;
  const hasPlans = plans.length > 0;
  panel.classList.toggle('hidden', items.length === 0 && !hasPlans);
  const focusKey = document.activeElement?.dataset.detail;
  rows.replaceChildren();

  if (!items.length && !hasPlans) {
    clearInterval(ticker);
    ticker = null;
    return;
  }

  const live = items.filter((run) => !run.finished).length;
  const head = el('div', 'run-head');
  if (!ledgerView) {
    const open = el('button','run-open-card','子任务');
    open.type = 'button'; open.title = '打开子任务卡片'; open.setAttribute('aria-label',open.title);
    open.addEventListener('click', async () => (await import('../cards/cards.js')).openDocument({ kind: 'card', name: LEDGER_CARD }));
    head.append(open);
  }
  if (head.childElementCount) rows.appendChild(head);

  const entries = activityEntries(plans, items);
  const list = el('ol', 'run-nodes');
  let recentCount = 0;
  for (const entry of entries) {
    if (!ledgerView && entry.rank !== 0 && ++recentCount > 5) break;
    list.append(entry.kind === 'run' ? runRow(entry.run) : nodeRow(entry.plan, entry.node));
  }

  if (ledgerView) {
    for (const plan of plans) {
      const graph = dependencyGraph(plan);
      if (graph) {
        const diagram = el('details','run-dependency-details');
        diagram.append(el('summary','run-plan-title',(plan.title || plan.id) + ' · 依赖图'), graph);
        rows.append(diagram);
      }
    }
  }

  rows.append(list);
  if (focusKey) {
    const replacement = [...rows.querySelectorAll('summary[data-detail]')].find(control => control.dataset.detail === focusKey);
    replacement?.focus({preventScroll:true});
  }
  const anyLive = live > 0;
  if (anyLive && !ticker) ticker = setInterval(tick, 1000);
  if (!anyLive) { clearInterval(ticker); ticker = null; }
}

/** Only the clocks move between reports: what is open stays open. */
function tick() {
  const now = Date.now();
  for (const node of panel.querySelectorAll('.run-elapsed[data-started]')) {
    const started = Number(node.dataset.started);
    if (Number.isFinite(started)) node.textContent = time((now - started) / 1000) + '前';
  }
}

let lastText = '';

function parse(payload) {
  if (payload && typeof payload === 'object') return payload;
  if (typeof payload !== 'string' || !payload) return null;
  try {
    return JSON.parse(payload);
  } catch (_) {
    return null;
  }
}

export function setLedgerView(wanted) {
  const enabled = Boolean(wanted && localActivity);
  if (ledgerView !== enabled) {
    ledgerView = enabled;
    panel.classList.toggle('ledger-full', enabled);
    runs = viewRuns();
    render();
  } else placePanel();
  return ledgerView;
}

export function update(payload) {
  if (!badge) return;
  const data = decodeActivity(parse(payload));
  recent = data.runs;
  plans = data.workflows;
  localActivity = recent.length > 0 || plans.length > 0;
  runs = viewRuns();
  render();
  const total = Number(data && data.total);
  const kinds = Array.isArray(data && data.kinds)
    ? data.kinds.filter((item) => item && item.kind && Number(item.count) > 0)
    : [];
  if (!Number.isFinite(total) || total <= 0 || !kinds.length) {
    badge.classList.add('hidden');
    badge.textContent = '';
    badge.removeAttribute('title');
    lastText = '';
    return;
  }
  const parts = kinds.map((item) => `${item.kind} ${Number(item.count)}`);
  const text = `${kinds.length} 类 · ${total} 个：${parts.join(' · ')}`;
  if (text !== lastText) {
    badge.textContent = text;
    badge.title = text;
    lastText = text;
  }
  badge.classList.remove('hidden');
}

export function refresh() {
  update(callBridge('agentActivity'));
}

if (badge && document.documentElement.classList.contains('desktop-client')) {
  document.addEventListener('visibilitychange', () => {
    if (document.visibilityState === 'visible') refresh();
  });
  window.addEventListener('pageshow', refresh);
}
