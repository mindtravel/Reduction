// Checks the documented task-management (MG) and cancellation-fact (CN) machines against
// observations read back from SQLite, process exits, UI readback and owner receipts.
// A trace is only accepted when every record carries an artifact that exists, matches its
// SHA-256 and, for SQLite observations, still contains the recorded row. Diagram-generated
// sequences (producer-only/synthetic records) are explicitly rejected.
import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {existsSync, readFileSync, statSync} from 'node:fs';
import {fileURLToPath} from 'node:url';
import {DatabaseSync} from 'node:sqlite';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const document = new URL('../../../../../docs/archive/plugin/harness/agent-company/management.md', import.meta.url);

export const managementSection = '批量管理状态机';
export const cancellationSection = '取消事实与通知状态机';

export const managementLabels = {
  MG01: '校验范围并持久化固定清单',
  MG02: '权限参数或必要存档失败',
  MG03: '使用原清单开始执行',
  MG04: '提交一项并记录回执',
  MG05: '崩溃或提交结果不明',
  MG06: '核对原回执后继续剩余项',
  MG07: '用户停止或授权需要重新取得',
  MG08: '明确继续并重新核验授权',
  MG09: '所有目标均有确定操作结果',
  MG10: '核对确认没有未结算目标',
  MG11: '执行前停止或撤权',
  MG12: '核对后保留用户停止或撤权状态',
};

export const cancellationLabels = {
  CN01: '保存请求并发布等待通知',
  CN02: '确认工作负载停止但效果未知',
  CN03: '确认工作负载停止且效果明确',
  CN04: '证实从未开始并直接取消',
  CN05: '确认当前通知',
  CN06: '重复收到同一执行返回',
  CN07: '确认效果待核对通知',
  CN08: '新证据明确原有操作效果',
  CN09: '确认等待通知',
  CN10: '重复收到相同取消请求',
  CN11: '重复收到同一执行返回',
  CN12: '取消时已有停止证据但效果未知',
};

const observations = new Set(['sqlite', 'process-exit', 'registry', 'ui-readback', 'owner-receipt']);
const actors = new Set(['chief', 'host', 'desktop', 'phone', 'owner', 'service']);
const identifier = /^[A-Za-z_][A-Za-z0-9_]*$/;

export async function readMachines() {
  return {
    management: await readDocumentedMachine(document, {section: managementSection, labels: managementLabels}),
    cancellation: await readDocumentedMachine(document, {section: cancellationSection, labels: cancellationLabels}),
  };
}

function problem(edge, message) {
  return new Error(edge + ': ' + message);
}

function digest(file) {
  return createHash('sha256').update(readFileSync(file)).digest('hex');
}

function assertSqlite(evidence, edge) {
  const {table, where, expect: expected} = evidence;
  if (!identifier.test(table || '')) throw problem(edge, 'SQLite evidence needs a valid table name');
  if (!where || typeof where !== 'object' || !Object.keys(where).length)
    throw problem(edge, 'SQLite evidence needs a row locator');
  for (const column of Object.keys(where)) if (!identifier.test(column))
    throw problem(edge, 'Invalid SQLite column ' + column);
  if (expected !== undefined && (typeof expected !== 'object' || expected === null))
    throw problem(edge, 'SQLite expectations must be an object');
  for (const column of Object.keys(expected || {})) if (!identifier.test(column))
    throw problem(edge, 'Invalid expected column ' + column);
  let db;
  try {
    db = new DatabaseSync(evidence.artifact, {readOnly: true});
    const columns = Object.keys(where);
    const sql = 'SELECT * FROM ' + table + ' WHERE ' + columns.map(column => column + '=?').join(' AND ') + ' LIMIT 1';
    const row = db.prepare(sql).get(...columns.map(column => where[column]));
    if (!row) throw problem(edge, 'SQLite row was not found in ' + table + ': ' + JSON.stringify(where));
    for (const [column, value] of Object.entries(expected || {})) {
      if (String(row[column]) !== String(value))
        throw problem(edge, 'SQLite column ' + column + ' expected ' + JSON.stringify(value) + ', observed ' + JSON.stringify(row[column]));
    }
  } finally {
    db?.close();
  }
}

function assertEvidence(record, edge, {artifacts = true} = {}) {
  if (!record || typeof record !== 'object') throw problem(edge, 'trace record must be an object');
  if (record.producerOnly === true || record.synthetic === true)
    throw problem(edge, 'producer-only or synthetic traces are not observations');
  const evidence = record.evidence;
  if (!evidence || typeof evidence !== 'object')
    throw problem(edge, 'missing independent observation evidence');
  if (evidence.producerOnly === true || evidence.synthetic === true)
    throw problem(edge, 'diagram-generated or producer-only evidence cannot prove execution');
  if (!observations.has(evidence.observation))
    throw problem(edge, 'observation must be one of ' + [...observations].join(', '));
  if (!actors.has(evidence.actor))
    throw problem(edge, 'actor must name a real caller, not ' + JSON.stringify(evidence.actor));
  if (!Number.isInteger(evidence.at) || evidence.at <= 0)
    throw problem(edge, 'evidence.at must be the real observation time');
  assertSemantics(evidence, edge);
  if (!artifacts) return;
  if (typeof evidence.artifact !== 'string' || !evidence.artifact)
    throw problem(edge, 'missing artifact reference for independent readback');
  if (!existsSync(evidence.artifact) || !statSync(evidence.artifact).isFile())
    throw problem(edge, 'artifact does not exist: ' + evidence.artifact);
  if (evidence.sha256 !== digest(evidence.artifact))
    throw problem(edge, 'artifact SHA-256 does not match the observation: ' + evidence.artifact);
  if (evidence.observation === 'sqlite') assertSqlite(evidence, edge);
}

function assertSemantics(evidence, edge) {
  switch (edge) {
    case 'MG01': {
      const selection = evidence.selection;
      if (!selection || selection.complete !== true || selection.identity !== 'stable-id' || !(selection.total >= 1))
        throw problem(edge, 'MG01 needs a persisted, complete stable-ID selection snapshot that survives reopen');
      if (selection.mode === 'first-page')
        throw problem(edge, 'MG01 rejects a snapshot built from only the first page');
      if (selection.identity === 'title')
        throw problem(edge, 'MG01 rejects title-based identity; same-title objects keep separate IDs');
      break;
    }
    case 'MG02':
      if (evidence.cleanupApplied !== 0)
        throw problem(edge, 'MG02 rejection must leave zero applied cleanups');
      if (!evidence.reason) throw problem(edge, 'MG02 requires the concrete rejection reason');
      break;
    case 'MG03':
      if (evidence.requeried === true)
        throw problem(edge, 'MG03 retry must use the saved operation intent, not re-query the current list');
      if (!evidence.operationId || evidence.operationId !== evidence.selectionOperationId)
        throw problem(edge, 'MG03 executor must use the persisted operation ID and selection snapshot');
      break;
    case 'MG04':
      if (evidence.versionChecked !== true)
        throw problem(edge, 'MG04 requires a version check at the owner commit point');
      if (!evidence.receipt || evidence.receipt.owner !== evidence.owner)
        throw problem(edge, 'MG04 requires the owning resource receipt, not a coordinator-only receipt');
      break;
    case 'MG05':
      if (evidence.crashExit !== true || !Number.isInteger(evidence.process?.exitCode))
        throw problem(edge, 'MG05 requires a real process exit, not an in-memory boolean');
      break;
    case 'MG06':
      if (evidence.reconciled !== true || evidence.authorizationReverified !== true)
        throw problem(edge, 'MG06 requires reconciling persisted receipts and re-checking authorization');
      break;
    case 'MG07':
    case 'MG11':
    case 'MG12':
      if (evidence.revoked !== true && evidence.stopped !== true)
        throw problem(edge, 'MG07/MG11/MG12 require durable stop or revocation evidence');
      break;
    case 'MG08':
      if (evidence.authorizationReverified !== true)
        throw problem(edge, 'MG08 requires current, re-verified continuation authority');
      break;
    case 'MG09':
    case 'MG10':
      if (evidence.unsettled !== 0 || evidence.settled !== evidence.targets)
        throw problem(edge, 'MG09/MG10 require every selected target to have exactly one settled result');
      break;
    case 'CN01':
      if (!evidence.cancellation || evidence.cancellation.requested !== true || evidence.stopped !== false)
        throw problem(edge, 'CN01 records that a stop was requested; it must not report the workload as stopped');
      break;
    case 'CN02':
    case 'CN03':
    case 'CN08':
      if (evidence.newRevision !== true)
        throw problem(edge, 'CN02/CN03/CN08 require a new immutable report and notification version');
      break;
    case 'CN04':
      if (evidence.cancellation?.notStarted !== true || evidence.stopped !== true)
        throw problem(edge, 'CN04 requires never-started evidence before reporting the work as stopped');
      break;
    case 'CN05':
    case 'CN07':
    case 'CN09':
      if (evidence.acknowledged !== true)
        throw problem(edge, 'CN05/CN07/CN09 acknowledge only the addressed notification version');
      break;
    case 'CN06':
    case 'CN10':
    case 'CN11':
      if (evidence.reused !== true)
        throw problem(edge, 'CN06/CN10/CN11 must reuse the persisted observation and receipt');
      break;
    case 'CN12':
      if (!evidence.cancellation || evidence.cancellation.requested !== true ||
          evidence.stopped !== true || evidence.effectKnown !== false)
        throw problem(edge, 'CN12 requires existing stop evidence without a known effect');
      break;
    default:
      throw problem(edge, 'unknown documented operation');
  }
}

function assertTrace(trace, machine, kind, index) {
  assert(trace && typeof trace === 'object', kind + ' trace ' + (index + 1) + ' must be an object');
  if (trace.producerOnly === true || trace.synthetic === true)
    throw new Error(kind + ' trace ' + (index + 1) + ' is producer-only/synthetic and cannot be accepted');
  assert(Array.isArray(trace.records) && trace.records.length > 0, kind + ' trace ' + (index + 1) + ' has no records');
  const records = [];
  for (const [position, record] of trace.records.entries()) {
    assert(managementLabels[record.event] || cancellationLabels[record.event],
      kind + ' trace ' + (index + 1) + ' record ' + (position + 1) + ' has an unknown event');
    assertEvidence(record, record.event);
    records.push({event: record.event, state: record.state, ...(record.rejected === true ? {rejected: true} : {})});
  }
  try {
    machine.verifyTrace(records);
  } catch (cause) {
    throw new Error(kind + ' trace ' + (index + 1) + ' (' + (trace.id || 'unnamed') + '): ' + cause.message, {cause});
  }
  return records;
}

function assertMachine(kind, traces, machine) {
  assert(Array.isArray(traces) && traces.length > 0, 'Expected ' + kind + ' observations from real resources');
  const records = traces.map((trace, index) => assertTrace(trace, machine, kind, index));
  try {
    return machine.verifyCoverage(records);
  } catch (cause) {
    throw new Error(kind + ' coverage rejected: ' + cause.message, {cause});
  }
}

/**
 * Bundle shape:
 * {
 *   management:   [{id, operationId, records:[{event, state, evidence}]}],
 *   cancellation: [{id, ticket, records:[{event, state, evidence}]}]
 * }
 * Each evidence object contains observation, actor, at, artifact, sha256, and either a
 * SQLite {table, where, expect} locator or a process/registry/UI readback description.
 */
export async function verifyEvidence(bundle) {
  assert(bundle && typeof bundle === 'object', 'Expected an evidence bundle');
  const {management, cancellation} = await readMachines();
  const failures = [];
  let coveredManagement, coveredCancellation;
  try {
    coveredManagement = assertMachine('management', bundle.management, management.machine);
  } catch (cause) {
    failures.push(cause.message);
  }
  try {
    coveredCancellation = assertMachine('cancellation', bundle.cancellation, cancellation.machine);
  } catch (cause) {
    failures.push(cause.message);
  }
  if (failures.length) throw new Error(failures.join('; '));
  return {
    passed: true,
    management: coveredManagement,
    cancellation: coveredCancellation,
  };
}

// These are deliberately not valid observations. Each mutates a semantically valid record
// so the checker must reject it at the documented edge, before any artifact is trusted.
const negativeCases = [
  {
    id: 'CM03/only-first-page', edge: 'MG01',
    patch: record => { record.evidence.selection = {mode: 'first-page', complete: false, identity: 'stable-id', total: 10}; },
  },
  {
    id: 'CM03/title-selection', edge: 'MG01',
    patch: record => { record.evidence.selection = {mode: 'all', complete: true, identity: 'title', total: 53}; },
  },
  {
    id: 'MG03/retry-requery', edge: 'MG03',
    patch: record => { record.evidence.requeried = true; },
  },
  {
    id: 'MG04/missing-version-check', edge: 'MG04',
    patch: record => { record.evidence.versionChecked = false; },
  },
  {
    id: 'CM07/ignored-revocation', edge: 'MG07',
    patch: record => { record.evidence.revoked = false; record.evidence.stopped = false; },
  },
  {
    id: 'CN01/request-submitted-reported-stopped', edge: 'CN01',
    patch: record => { record.evidence.stopped = true; },
  },
  {
    id: 'MG04/missing-owner-receipt', edge: 'MG04',
    patch: record => { record.evidence.receipt = null; },
  },
];

function baseEvidence(edge) {
  const evidence = {
    observation: 'sqlite',
    actor: 'host',
    at: 1,
    artifact: '/unused/negative-control.sqlite3',
    sha256: '0'.repeat(64),
    selection: {mode: 'all', complete: true, identity: 'stable-id', total: 53},
    cleanupApplied: 0,
    reason: 'fixture rejection',
    operationId: 'op-1',
    selectionOperationId: 'op-1',
    requeried: false,
    versionChecked: true,
    owner: 'owner-1',
    receipt: {owner: 'owner-1'},
    crashExit: true,
    process: {exitCode: 137},
    reconciled: true,
    authorizationReverified: true,
    revoked: true,
    stopped: false,
    unsettled: 0,
    settled: 45,
    targets: 45,
    cancellation: {requested: true},
    newRevision: true,
    acknowledged: true,
    reused: true,
  };
  if (edge === 'CN04') evidence.cancellation = {notStarted: true};
  if (edge === 'CN12') evidence.effectKnown = false;
  if (['CN02', 'CN03', 'CN08', 'CN12'].includes(edge)) evidence.stopped = true;
  if (['MG07', 'MG11', 'MG12'].includes(edge)) evidence.stopped = true;
  return evidence;
}

export function negativeControls() {
  return negativeCases.map(test => ({...test}));
}

/** Mutates valid records and proves the checker rejects each named negative control. */
export function verifyNegativeControls() {
  const rejected = [];
  for (const test of negativeCases) {
    const record = {event: test.edge, state: 'unused', evidence: baseEvidence(test.edge)};
    test.patch(record);
    assert.throws(() => assertEvidence(record, test.edge, {artifacts: false}), error => {
      return error.message.startsWith(test.edge + ':');
    }, 'Negative control ' + test.id + ' must be rejected at ' + test.edge);
    rejected.push({id: test.id, edge: test.edge});
  }
  return {passed: true, rejected};
}

/** A trace generated from the diagram itself must never be accepted as a run receipt. */
export function assertDiagramTraceRejected(machine, trace) {
  assertMachine('management', [{id: 'diagram', synthetic: true, records: trace}], machine);
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) {
  const args = process.argv.slice(2);
  if (args.includes('--self-test')) {
    console.log(JSON.stringify(verifyNegativeControls(), null, 2));
  } else {
    const at = args.indexOf('--evidence');
    assert(at >= 0 && args[at + 1], 'Usage: node management.mjs --evidence <evidence-bundle.json> | --self-test');
    const bundle = JSON.parse(readFileSync(args[at + 1], 'utf8'));
    console.log(JSON.stringify(await verifyEvidence(bundle), null, 2));
  }
}
