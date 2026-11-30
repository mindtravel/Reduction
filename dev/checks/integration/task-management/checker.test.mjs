// Verifies the MG/CN checker itself: document reading, artifact-grounded observations,
// rejection of synthetic/producer-only traces and detection of unobserved documented edges.
// This file deliberately does not synthesise a passing production run. A passing run must
// come from ManagementEvidenceExportTest and be supplied with --evidence.
import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {mkdtemp, rm} from 'node:fs/promises';
import {readFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import path from 'node:path';
import test from 'node:test';
import {DatabaseSync} from 'node:sqlite';
import {
  assertDiagramTraceRejected,
  cancellationLabels,
  managementLabels,
  readMachines,
  verifyEvidence,
  verifyNegativeControls,
} from '../../plugin/harness/agent-company/management.mjs';

function sha256(file) {
  return createHash('sha256').update(readFileSync(file)).digest('hex');
}

async function fixture(t) {
  const directory = await mkdtemp(path.join(tmpdir(), 'task-management-checker-'));
  t.after(() => rm(directory, {recursive: true, force: true}));
  const database = path.join(directory, 'tickets.sqlite3');
  const db = new DatabaseSync(database);
  db.exec('CREATE TABLE ticket(id TEXT PRIMARY KEY, status TEXT NOT NULL, phase TEXT NOT NULL, body TEXT NOT NULL)');
  db.prepare('INSERT INTO ticket VALUES(?,?,?,?)').run('ticket-1', 'queued', '已交办', '{}');
  db.close();
  return {directory, database};
}

function sqliteEvidence(database, edge, expect) {
  return {
    observation: 'sqlite',
    actor: edge.startsWith('CN') ? 'owner' : 'host',
    at: Date.now(),
    artifact: database,
    sha256: sha256(database),
    table: 'ticket',
    where: {id: 'ticket-1'},
    expect,
  };
}

function managementRecord(database, event, state, extra = {}) {
  return {
    event,
    state,
    evidence: {
      ...sqliteEvidence(database, event, {status: 'queued'}),
      selection: {mode: 'all', complete: true, identity: 'stable-id', total: 53},
      ...extra,
    },
  };
}

function cancellationRecord(database, event, state, extra = {}) {
  return {
    event,
    state,
    evidence: {
      ...sqliteEvidence(database, event, {status: 'queued'}),
      cancellation: {requested: true},
      stopped: false,
      ...extra,
    },
  };
}

test('both documented machines expose all twelve stable operation IDs', async () => {
  const machines = await readMachines();
  const ids = (labels, coverage) => {
    const expected = Object.keys(labels).sort();
    const witnessed = coverage.witnesses.map(witness => witness.id).sort();
    assert.deepEqual(witnessed, expected);
    return expected;
  };
  assert.deepEqual(ids(managementLabels, machines.management.machine.coverage()), Object.keys(managementLabels).sort());
  assert.deepEqual(ids(cancellationLabels, machines.cancellation.machine.coverage()), Object.keys(cancellationLabels).sort());
  assert.deepEqual(machines.management.machine.coverage().unreachableStates, []);
  assert.deepEqual(machines.cancellation.machine.coverage().unreachableStates, []);
});

test('all requested negative controls are rejected at their documented edge', () => {
  const result = verifyNegativeControls();
  assert.equal(result.rejected.length, 7);
  assert.deepEqual(result.rejected.map(row => row.id), [
    'CM03/only-first-page',
    'CM03/title-selection',
    'MG03/retry-requery',
    'MG04/missing-version-check',
    'CM07/ignored-revocation',
    'CN01/request-submitted-reported-stopped',
    'MG04/missing-owner-receipt',
  ]);
});

test('a trace generated from the diagram itself is rejected as synthetic', async t => {
  const {database} = await fixture(t);
  const {management} = await readMachines();
  const witness = management.machine.coverage().witnesses.find(edge => edge.id === 'MG04');
  const records = witness.events.map((event, index) => managementRecord(database, event, index ? 'Applying' : 'Prepared'));
  assert.throws(() => assertDiagramTraceRejected(management.machine, records), /synthetic/);
});

test('producer-only records are rejected without independent evidence', async t => {
  const {database} = await fixture(t);
  const bundle = {
    management: [{
      id: 'producer-only',
      producerOnly: true,
      records: [{event: 'MG01', state: 'Prepared', producerOnly: true, evidence: {producerOnly: true}}],
    }],
    cancellation: [{
      id: 'cn-producer-only',
      records: [{event: 'CN01', state: 'Waiting', evidence: {...sqliteEvidence(database, 'CN01', {status: 'queued'}), producerOnly: true}}],
    }],
  };
  await assert.rejects(() => verifyEvidence(bundle), /producer-only|synthetic|observation/);
});

test('artifacts must exist and still match their SHA-256', async t => {
  const {database} = await fixture(t);
  const unchanged = {
    management: [{id: 'mg01', records: [managementRecord(database, 'MG01', 'Prepared')]}],
    cancellation: [{id: 'cn01', records: [cancellationRecord(database, 'CN01', 'Waiting')]}],
  };
  await assert.rejects(() => verifyEvidence(unchanged), /Unobserved reachable transitions|coverage/i);

  const evidence = managementRecord(database, 'MG01', 'Prepared');
  evidence.evidence.artifact = path.join(path.dirname(database), 'missing.sqlite3');
  await assert.rejects(
    () => verifyEvidence({management: [{records: [evidence]}], cancellation: [{records: [cancellationRecord(database, 'CN01', 'Waiting')]}]}),
    /artifact does not exist/,
  );

  const stale = managementRecord(database, 'MG01', 'Prepared');
  const db = new DatabaseSync(database);
  db.prepare('UPDATE ticket SET status=? WHERE id=?').run('running', 'ticket-1');
  db.close();
  await assert.rejects(
    () => verifyEvidence({management: [{records: [stale]}], cancellation: [{records: [cancellationRecord(database, 'CN01', 'Waiting')]}]}),
    /SHA-256|SQLite column status/,
  );
});

test('a database-grounded observation is accepted, but missing edges still fail coverage', async t => {
  const {database} = await fixture(t);
  const bundle = {
    management: [{id: 'mg01-only', records: [managementRecord(database, 'MG01', 'Prepared')]}],
    cancellation: [{id: 'cn01-only', records: [cancellationRecord(database, 'CN01', 'Waiting')]}],
  };
  await assert.rejects(() => verifyEvidence(bundle), error => {
    assert.match(error.message, /Unobserved reachable transitions/);
    assert.match(error.message, /MG02/);
    return true;
  });
  const {cancellation} = await readMachines();
  assert.throws(
    () => cancellation.machine.verifyCoverage([[{event: 'CN01', state: 'Waiting'}]]),
    /Unobserved reachable transitions:.*CN02/,
  );
});

test('SQLite expectations prove the recorded state comes from the row, not the trace', async t => {
  const {database} = await fixture(t);
  const record = managementRecord(database, 'MG01', 'Prepared');
  record.evidence.expect = {status: 'running'};
  await assert.rejects(
    () => verifyEvidence({management: [{records: [record]}], cancellation: [{records: [cancellationRecord(database, 'CN01', 'Waiting')]}]}),
    /SQLite column status expected "running", observed "queued"/,
  );
});
