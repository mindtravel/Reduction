/**
 * Actual pinned upstream core, used only as a development oracle.
 * SUPERAGENT_REFERENCE_ROOT=<external source> node --experimental-transform-types --test <this file>
 * SUPERAGENT_UPDATE_GOLDEN=1 explicitly regenerates the corpus only after all assertions pass.
 * SUPERAGENT_REPORT_DIR optionally receives evidence; no Kotlin conformance is claimed.
 *
 * Corpus v1: start each case with an empty repository and its initial port responses.
 * Set the clock to step.at, call method(...args), compare its result/error and expected snapshot.
 * setPolicy changes configured port responses; ticketStage/canRetry are upstream pure queries.
 * Undefined returns become null. IDs are upstream IDs, never fixture aliases.
 * Assessor/Executor only record calls; tests explicitly supply every lifecycle callback.
 * Port logs observe invocations, including attempts in a rolled-back transaction, not committed external effects.
 */
import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import {fileURLToPath, pathToFileURL} from 'node:url';
import test from 'node:test';
import {repositoryRoot} from '../../../../../dev/checks/support/repository.cjs';

const PIN = '8c32a9dc5d72c033816c6a8110b37f40cf94fba4';
const REPOSITORY = 'https://github.com/deepseek-ai/dsh-superagent-prototype';
const CORE_NAMES = ['assignments', 'engine', 'errors', 'evals', 'ids', 'index', 'intake', 'memory',
  'model', 'part', 'ports', 'reasons', 'replies', 'stage', 'tickets'];
const CLOCK = '2026-11-30T00:00:00.000Z';
const root = repositoryRoot(import.meta.url);
const lockFile = fileURLToPath(new URL('./reference-lock.json', import.meta.url));
const goldenFile = path.join(root, 'tests/plugin/harness/superagent/core/fixtures/resources/superagent/upstream-conformance.json');
const reportDirectory = process.env.SUPERAGENT_REPORT_DIR && path.resolve(process.env.SUPERAGENT_REPORT_DIR);
const updateGolden = process.env.SUPERAGENT_UPDATE_GOLDEN === '1';
const sha256 = value => createHash('sha256').update(value).digest('hex');
const clone = value => value === undefined ? null : JSON.parse(JSON.stringify(value));
const ordered = value => Array.isArray(value) ? value.map(ordered)
  : value && typeof value === 'object'
    ? Object.fromEntries(Object.keys(value).sort().map(key => [key, ordered(value[key])])) : value;
const json = value => JSON.stringify(ordered(value), null, 2) + '\n';
const compareId = (a, b) => a.id < b.id ? -1 : a.id > b.id ? 1 : 0;

// Validate all 15 files BEFORE importing any upstream code.
assert.ok(Number(process.versions.node.split('.')[0]) >= 24, 'The upstream oracle requires Node 24 or newer');
assert.ok(process.execArgv.includes('--experimental-transform-types'),
  'Run with --experimental-transform-types; do not transpile or vendor the reference core');
assert.ok(process.env.SUPERAGENT_REFERENCE_ROOT,
  'SUPERAGENT_REFERENCE_ROOT must name the external pinned source; missing references fail, never skip');
const referenceRoot = fs.realpathSync(process.env.SUPERAGENT_REFERENCE_ROOT);
const relativeReference = path.relative(fs.realpathSync(root), referenceRoot);
assert.ok(path.isAbsolute(relativeReference) || relativeReference === '..' || relativeReference.startsWith('..' + path.sep),
  'The upstream reference must be outside the Reduction source tree');
const lockBytes = fs.readFileSync(lockFile);
const lock = JSON.parse(lockBytes.toString('utf8'));
assert.equal(lock.schemaVersion, 1);
assert.equal(lock.repository, REPOSITORY);
assert.equal(lock.commit, PIN);
assert.equal(lock.entrypoint, 'src/core/index.ts');
assert.deepEqual(lock.files.map(file => file.path).sort(), CORE_NAMES.map(name => 'src/core/' + name + '.ts').sort(),
  'The lock must cover exactly the 15 upstream core files');
assert.deepEqual(fs.readdirSync(path.join(referenceRoot, 'src/core')).filter(name => name.endsWith('.ts')).sort(),
  CORE_NAMES.map(name => name + '.ts').sort(), 'Unexpected or missing upstream core source');
const verifiedFiles = lock.files.map(file => {
  assert.match(file.sha256, /^[a-f0-9]{64}$/);
  assert.equal(sha256(fs.readFileSync(path.join(referenceRoot, file.path))), file.sha256,
    'Upstream reference hash mismatch before import: ' + file.path);
  return {path: file.path, sha256: file.sha256};
});
console.log('REFERENCE_LOCK_VERIFIED ' + PIN + ' files=' + verifiedFiles.length);
const core = await import(pathToFileURL(path.join(referenceRoot, lock.entrypoint)).href);
console.log('REFERENCE_CORE_IMPORTED actual upstream TypeScript, no copied implementation');
const {Engine, MemoryRepositories, ticketStage, canRetry, waitsForPerson, followupOwners} = core;

const initialState = {
  clock: CLOCK,
  policy: {
    version: 'v1', paused: false, evalTimeoutMs: 60_000,
    gateResult: {admissible: true, strength: 'explicit',
      basis: {via: 'addressed', addressed: 'direct', sender: 'operator', source: 'reference'}},
    revalidateResult: true, admitsInferredResult: true,
  },
  sourceScope: {listened: true, observed: false},
  prepareTicketFailure: null,
};
const engineMethods = new Set(['receive', 'evaluateDue', 'decide', 'candidate', 'candidateDelivered',
  'assignmentStarted', 'inputsDelivered', 'inputsRead', 'turnEnded', 'deliveryFailed', 'report',
  'stopTicket', 'retryTicket', 'reevaluate', 'bindThread', 'threadClosed', 'followForContext',
  'handback', 'attach', 'note', 'policyChanged', 'assignmentInterrupted']);

function fixture(definition) {
  const initial = clone(initialState);
  if (definition.prepareTicketFailure) initial.prepareTicketFailure = definition.prepareTicketFailure;
  const repo = new MemoryRepositories();
  const policyState = clone(initial.policy);
  const observedTriggerIds = new Set();
  const ports = {assessments: [], released: [], starts: [], deliveries: [], stops: [], sent: [], withdrawn: [],
    gates: [], revalidations: []};
  let now = initial.clock;
  const policy = {
    get version() { return policyState.version; },
    get paused() { return policyState.paused; },
    get evalTimeoutMs() { return policyState.evalTimeoutMs; },
    gate(trigger) { ports.gates.push(trigger.id); return clone(policyState.gateResult); },
    revalidate(mandate) { ports.revalidations.push(clone(mandate)); return policyState.revalidateResult; },
    admitsInferred() { return policyState.admitsInferredResult; },
  };
  const engine = new Engine({
    repo, now: () => now, policy: () => policy,
    scope: {scope: () => clone(initial.sourceScope)},
    assessor: {
      request(candidate) {
        ports.assessments.push({evalId: candidate.evalId, threadKey: candidate.thread.key,
          triggerIds: candidate.triggers.map(trigger => trigger.id), strength: candidate.strength,
          policyVersion: candidate.policyVersion});
      },
      release(id) { ports.released.push(id); },
    },
    executor: {
      start(ticket, assignment) { ports.starts.push({ticketId: ticket.id, assignmentId: assignment.id}); },
      deliver(ticket, assignment) { ports.deliveries.push({ticketId: ticket.id, assignmentId: assignment.id}); },
      stop(ticket, assignment, reason) { ports.stops.push({ticketId: ticket.id, assignmentId: assignment.id, reason}); },
    },
    outbox: {
      send(message) { ports.sent.push(clone(message)); },
      status(id) { return ports.sent.some(message => message.id === id) ? 'pending' : undefined; },
      withdraw(id) { ports.withdrawn.push(id); },
    },
    ...(initial.prepareTicketFailure ? {prepareTicket() { throw new Error(initial.prepareTicketFailure); }} : {}),
  });
  const trace = {id: definition.id, description: definition.description, initial, steps: []};
  // Observation projection only: no transitions or reimplemented business predicates.
  function snapshot() {
    const threads = repo.threads.list().sort((a, b) => a.key < b.key ? -1 : a.key > b.key ? 1 : 0);
    return clone({
      triggers: [...observedTriggerIds].sort().map(id => ({id, record: repo.triggers.get(id) ?? null,
        disposition: repo.triggers.disposition(id) ?? null})),
      threads,
      tickets: repo.tickets.list().sort(compareId).map(record => ({
        record, stage: ticketStage(record), canRetry: canRetry(record), waitsForPerson: waitsForPerson(record),
      })),
      decisions: threads.flatMap(thread => repo.decisions.byThread(thread.key)).sort(compareId),
      policy: policyState, ports,
    });
  }
  function run(method, ...args) {
    let value;
    let failure;
    try {
      if (method === 'setPolicy') Object.assign(policyState, clone(args[0]));
      else if (method === 'ticketStage') value = ticketStage(...args);
      else if (method === 'canRetry') value = canRetry(...args);
      else {
        assert.ok(engineMethods.has(method), 'Unrecognized replay method: ' + method);
        if (method === 'receive') observedTriggerIds.add(args[0].id);
        value = engine[method](...args);
      }
    } catch (error) { failure = error; }
    trace.steps.push({
      at: now, method, args: clone(args),
      ...(failure ? {error: {name: failure.name, ...(failure.code ? {code: failure.code} : {}), message: failure.message}}
        : {result: clone(value)}),
      expected: snapshot(),
    });
    if (failure) throw failure;
    return value;
  }
  const trigger = (id, thread = 'main', overrides = {}) => ({
    id, source: 'reference', threads: [{source: 'reference', id: thread}],
    actor: {source: 'reference', id: 'operator'}, human: true, addressed: 'direct', at: now,
    text: 'Request ' + id, channel: {source: 'reference', thread, address: {message: id}}, meta: {}, ...overrides,
  });
  const outcome = (title = 'Requested work') => ({
    kind: 'accept', title, scope: 'Only the requested work', reason: 'Explicit request',
    acknowledgement: 'Accepted the requested work.',
  });
  const ticket = id => repo.tickets.get(id);
  const start = id => run('assignmentStarted', id, ticket(id).assignments.at(-1).id);
  function accept(id = 'request-1', thread = 'main') {
    run('receive', trigger(id, thread));
    run('evaluateDue');
    const evaluation = repo.threads.get('reference:' + thread).evaluating;
    assert.ok(evaluation);
    const decision = run('decide', id, {...outcome(), evalId: evaluation.id});
    start(decision.ticketId);
    return decision;
  }
  return {repo, ports, trace, snapshot, run, trigger, outcome, ticket, start, accept,
    get now() { return now; },
    tick(ms = 1000) { now = new Date(Date.parse(now) + ms).toISOString(); },
  };
}

const cases = [
  {
    id: 'SA-001', description: 'A Trigger is received once, including canonical source time',
    run(h) {
      const input = h.trigger('request-1', 'main', {at: '2026-11-30T08:00:00+08:00'});
      assert.equal(h.run('receive', input), 'stored');
      const before = h.snapshot();
      assert.equal(h.run('receive', input), 'duplicate');
      assert.deepEqual(h.snapshot(), before);
      assert.equal(h.repo.triggers.get(input.id).at, CLOCK);
      assert.deepEqual(h.repo.threads.get('reference:main').pending, [input.id]);
    },
  },
  {
    id: 'SA-002', description: 'Accept and explicit replay cannot create a second Ticket from the same Trigger',
    run(h) {
      const decision = h.accept();
      assert.deepEqual(h.run('decide', 'request-1', h.outcome('Changed title')), decision);
      h.tick();
      assert.equal(h.run('reevaluate', 'request-1'), true);
      h.run('evaluateDue');
      assert.deepEqual(h.run('decide', 'request-1', h.outcome('Another work item')), decision);
      assert.equal(h.repo.tickets.list().length, 1);
      assert.equal(h.ports.starts.length, 1);
      assert.equal(h.ports.sent.length, 1);
      assert.equal(h.ticket(decision.ticketId).title, 'Requested work');
    },
  },
  {
    id: 'SA-003', description: 'Each Thread runs one Eval; arrivals form the next batch and accept yields one Ticket',
    run(h) {
      h.run('receive', h.trigger('request-1'));
      h.run('evaluateDue');
      const first = h.repo.threads.get('reference:main').evaluating.id;
      h.tick();
      h.run('receive', h.trigger('request-2'));
      h.run('receive', h.trigger('request-3'));
      h.run('evaluateDue');
      assert.equal(h.ports.assessments.length, 1);
      assert.deepEqual(h.repo.threads.get('reference:main').pending, ['request-2', 'request-3']);
      h.run('decide', 'request-1', {kind: 'ignore', reason: 'No work', evalId: first});
      h.run('evaluateDue');
      const second = h.repo.threads.get('reference:main').evaluating;
      assert.deepEqual(second.triggerIds, ['request-2', 'request-3']);
      const decision = h.run('decide', 'request-2', {...h.outcome(), evalId: second.id});
      assert.deepEqual(h.run('decide', 'request-3', h.outcome('Do not split the batch')), decision);
      assert.equal(h.repo.tickets.list().length, 1);
      assert.deepEqual(h.ticket(decision.ticketId).origin.triggerIds, ['request-2', 'request-3']);
    },
  },
  {
    id: 'SA-004', description: 'Correlation adds context; only the primary Thread evaluates a multi-Thread Trigger',
    run(h) {
      h.run('receive', h.trigger('request-1', 'primary', {
        threads: [{source: 'reference', id: 'primary'}, {source: 'reference', id: 'related'}],
      }));
      h.run('evaluateDue');
      assert.equal(h.ports.assessments.length, 1);
      assert.equal(h.ports.assessments[0].threadKey, 'reference:primary');
      assert.deepEqual(h.repo.threads.get('reference:related').pending, []);
      assert.deepEqual(h.repo.threads.get('reference:related').correlated, ['reference:primary']);
    },
  },
  {
    id: 'SA-005', description: 'A human follow-up belongs to its worker and does not start another Eval',
    run(h) {
      const decision = h.accept();
      h.tick();
      h.run('receive', h.trigger('follow-up'));
      h.run('evaluateDue');
      assert.equal(h.ports.assessments.length, 1);
      assert.deepEqual(followupOwners(h.repo.triggers.get('follow-up'), h.repo), [decision.ticketId]);
      assert.equal(h.ticket(decision.ticketId).inputs.at(-1).triggerId, 'follow-up');
      assert.throws(() => h.run('decide', 'follow-up', h.outcome('New work')), {code: 'workerDecides'});
      assert.equal(h.repo.tickets.list().length, 1);
    },
  },
  {
    id: 'SA-006', description: 'Two independently accepted Threads can have two running Assignments',
    run(h) {
      const a = h.accept('request-a', 'thread-a');
      const b = h.accept('request-b', 'thread-b');
      assert.notEqual(a.ticketId, b.ticketId);
      assert.equal(h.repo.tickets.open().length, 2);
      for (const id of [a.ticketId, b.ticketId])
        assert.equal(h.ticket(id).assignments.filter(item => item.state === 'running').length, 1);
      assert.equal(h.ports.starts.length, 2);
    },
  },
  {
    id: 'SA-007', description: 'Blocked work holds automatic input; a later human follow-up releases the hold',
    run(h) {
      const id = h.accept().ticketId;
      h.run('report', id, {state: 'blocked', summary: 'Needs a human decision'});
      assert.equal(waitsForPerson(h.ticket(id)), true);
      assert.deepEqual(ticketStage(h.ticket(id)), {stage: 'person', action: 'blocked'});
      h.tick();
      h.run('receive', h.trigger('ci', 'main', {human: false, actor: {source: 'reference', id: 'ci'}}));
      assert.equal(h.ticket(id).inputs.at(-1).triggerId, 'ci');
      assert.deepEqual(h.ticket(id).undelivered, []);
      assert.equal(h.ports.deliveries.length, 0);
      h.tick();
      h.run('receive', h.trigger('human-answer'));
      assert.equal(waitsForPerson(h.ticket(id)), false);
      assert.equal(canRetry(h.ticket(id)), false);
      assert.deepEqual(ticketStage(h.ticket(id)), {stage: 'working'});
      assert.equal(h.ports.deliveries.length, 1);
      assert.equal(h.ticket(id).undelivered.length, 1);
    },
  },
  {
    id: 'SA-008', description: 'Ready with no Source-bound follows completes the Ticket immediately',
    run(h) {
      const id = h.accept().ticketId;
      h.tick();
      h.run('report', id, {state: 'ready', summary: 'The requested result is ready'});
      assert.deepEqual(h.ticket(id).ended, {at: h.now, by: 'executor', outcome: 'completed'});
      assert.deepEqual(ticketStage(h.ticket(id)), {stage: 'ended'});
      assert.equal(h.ticket(id).assignments[0].state, 'ended');
      assert.equal(h.ports.stops.length, 1);
    },
  },
  {
    id: 'SA-009', description: 'Ready with an open followed Thread awaits review until the Source closes it',
    run(h) {
      const id = h.accept().ticketId;
      const ref = {source: 'reference', id: 'pull-1'};
      h.run('bindThread', id, ref, true);
      h.tick();
      h.run('report', id, {state: 'ready', summary: 'Pull request ready'});
      assert.equal(h.ticket(id).ended, undefined);
      assert.deepEqual(ticketStage(h.ticket(id)), {stage: 'person', action: 'review'});
      h.tick();
      h.run('threadClosed', ref, 'merged', h.now);
      assert.equal(h.ticket(id).ended.outcome, 'merged');
      assert.equal(h.ticket(id).follows[0].closed.outcome, 'merged');
    },
  },
  {
    id: 'SA-010', description: 'A human-stopped Ticket does not receive or resume on a later human message',
    run(h) {
      const id = h.accept().ticketId;
      h.run('stopTicket', id, 'Stop this work');
      const stopped = h.ticket(id);
      h.tick();
      h.run('receive', h.trigger('later-request'));
      h.run('evaluateDue');
      assert.deepEqual(h.ticket(id), stopped);
      assert.equal(h.repo.tickets.list().length, 1);
      assert.equal(h.ports.starts.length, 1);
      assert.deepEqual(h.repo.triggers.disposition('later-request').fanout, []);
      assert.equal(h.ports.assessments.length, 2);
    },
  },
  {
    id: 'SA-011', description: 'A context-only Thread does not resume an ended Ticket or own its human message',
    run(h) {
      const id = h.accept().ticketId;
      h.run('followForContext', id, {source: 'reference', id: 'context'});
      h.run('report', id, {state: 'ready', summary: 'Finished'});
      const ended = h.ticket(id);
      h.tick();
      h.run('receive', h.trigger('context-message', 'context'));
      h.run('evaluateDue');
      assert.deepEqual(h.ticket(id), ended);
      assert.deepEqual(followupOwners(h.repo.triggers.get('context-message'), h.repo), []);
      assert.deepEqual(h.repo.triggers.disposition('context-message').fanout, []);
      assert.equal(h.ports.starts.length, 1);
      assert.equal(h.ports.assessments.length, 2);
    },
  },
  {
    id: 'SA-012', description: 'Retry replaces the Assignment; late callbacks from the old Assignment change nothing',
    run(h) {
      const id = h.accept().ticketId;
      const old = h.ticket(id).assignments[0].id;
      h.run('report', id, {state: 'failed', summary: 'Worker failed'});
      h.tick();
      h.run('retryTicket', id);
      const current = h.ticket(id).assignments.at(-1).id;
      assert.notEqual(current, old);
      assert.equal(h.ticket(id).assignments[0].state, 'ended');
      h.tick();
      h.run('receive', h.trigger('retry-input'));
      const inputs = [...h.ticket(id).undelivered];
      const before = h.snapshot();
      h.run('assignmentStarted', id, old);
      h.run('inputsDelivered', id, old, inputs);
      h.run('deliveryFailed', id, old, 'Late failure');
      h.run('turnEnded', id, old);
      assert.deepEqual(h.snapshot(), before);
      h.run('assignmentStarted', id, current);
      h.run('inputsDelivered', id, current, inputs);
      assert.deepEqual(h.ticket(id).undelivered, []);
      assert.equal(h.ticket(id).assignments.at(-1).state, 'running');
    },
  },
  {
    id: 'SA-013', description: 'A failed prepareTicket hook rolls back accept records without launching or acknowledging',
    prepareTicketFailure: 'Fixture preparation unavailable',
    run(h) {
      h.run('receive', h.trigger('request-1'));
      h.run('evaluateDue');
      const before = h.snapshot();
      const evalId = h.repo.threads.get('reference:main').evaluating.id;
      assert.throws(() => h.run('decide', 'request-1', {...h.outcome(), evalId}),
        {message: 'Fixture preparation unavailable'});
      assert.deepEqual(h.repo.tickets.list(), []);
      assert.deepEqual(h.repo.decisions.byThread('reference:main'), []);
      assert.deepEqual(h.repo.threads.list(), before.threads);
      assert.deepEqual(h.repo.triggers.disposition('request-1'), before.triggers[0].disposition);
      assert.deepEqual(h.ports.starts, []);
      assert.deepEqual(h.ports.sent, []);
    },
  },
  {
    id: 'SA-014', description: 'A stale Eval cannot decide the replacement Eval after a Policy change',
    run(h) {
      h.run('receive', h.trigger('request-1'));
      h.run('evaluateDue');
      const old = h.repo.threads.get('reference:main').evaluating.id;
      h.tick();
      h.run('setPolicy', {version: 'v2'});
      h.run('policyChanged', 'v1', 'v2');
      h.run('evaluateDue');
      const current = h.repo.threads.get('reference:main').evaluating.id;
      assert.notEqual(old, current);
      assert.throws(() => h.run('decide', 'request-1', {...h.outcome(), evalId: old}), {code: 'evalFinished'});
      assert.equal(h.repo.tickets.list().length, 0);
      const accepted = h.run('decide', 'request-1', {...h.outcome(), evalId: current});
      assert.equal(accepted.mandate.policyVersion, 'v2');
    },
  },
  {
    id: 'SA-015', description: 'An unannounced Policy-version change refuses the old assessment and requeues its batch',
    run(h) {
      h.run('receive', h.trigger('request-1'));
      h.run('evaluateDue');
      const evalId = h.repo.threads.get('reference:main').evaluating.id;
      h.run('setPolicy', {version: 'v2'});
      const result = h.run('decide', 'request-1', {...h.outcome(), evalId});
      assert.equal(result.kind, 'unavailable');
      assert.deepEqual(result.reason, [{code: 'policyChanged'}]);
      assert.deepEqual(h.repo.threads.get('reference:main').pending, ['request-1']);
      assert.deepEqual(h.repo.tickets.list(), []);
    },
  },
  {
    id: 'SA-016', description: 'Stage priority is derived from facts; ready/attention alone do not grant retry',
    run(h) {
      const base = {
        id: 'stage-ticket', title: 'Stage fixture', decisionId: 'stage-decision',
        mandate: {strength: 'explicit', policyVersion: 'v1',
          basis: {via: 'addressed', addressed: 'direct'}, actor: {source: 'reference', id: 'operator'}, scope: 'Stage'},
        channels: [], inputs: [], undelivered: [], origin: {triggerId: 'stage-trigger', triggerIds: ['stage-trigger']},
        createdAt: CLOCK, updatedAt: CLOCK,
        assignments: [{id: 'stage-assignment', state: 'running', createdAt: CLOCK}],
      };
      const withReport = (state, assignmentState = 'running') => [{
        ...base.assignments[0], state: assignmentState, report: {state, summary: 'Fixture report', at: CLOCK},
      }];
      const attention = {id: 'question', question: 'Which option?'};
      const delivery = {at: CLOCK, error: 'Input unavailable'};
      const ended = {at: CLOCK, by: 'human', outcome: 'stopped'};
      const rows = [
        [{ended, delivery, attention, assignments: withReport('failed')}, {stage: 'ended'}, false],
        [{delivery, attention, assignments: withReport('ready')}, {stage: 'person', action: 'delivery'}, true],
        [{attention, assignments: withReport('ready')}, {stage: 'person', action: 'answer'}, false],
        [{assignments: withReport('ready', 'ended')}, {stage: 'person', action: 'review'}, false],
        [{assignments: withReport('blocked')}, {stage: 'person', action: 'blocked'}, true],
        [{assignments: withReport('failed')}, {stage: 'person', action: 'failed'}, true],
        [{assignments: withReport('failed'), inputs: [{id: 'answer', kind: 'trigger', triggerId: 'answer',
          human: true, at: '2026-11-30T00:00:01.000Z'}]}, {stage: 'working'}, false],
        [{assignments: []}, {stage: 'working', action: 'queued'}, false],
        [{assignments: [{...base.assignments[0], state: 'pending'}]}, {stage: 'working', action: 'queued'}, false],
        [{assignments: withReport('waiting')}, {stage: 'idle'}, false],
        [{assignments: [{...base.assignments[0], state: 'ended'}]}, {stage: 'idle'}, false],
        [{}, {stage: 'working'}, false],
      ];
      for (const [overrides, expectedStage, expectedRetry] of rows) {
        const input = {...clone(base), ...overrides};
        assert.deepEqual(h.run('ticketStage', input), expectedStage);
        assert.equal(h.run('canRetry', input), expectedRetry);
      }
    },
  },
  {
    id: 'SA-017', description: 'A shared follow-up enters Eval only after every owning Ticket hands it back',
    run(h) {
      const a = h.accept('request-a', 'thread-a').ticketId;
      const b = h.accept('request-b', 'thread-b').ticketId;
      const shared = {source: 'reference', id: 'shared'};
      h.run('bindThread', a, shared, false);
      h.run('bindThread', b, shared, false);
      h.tick();
      h.run('receive', h.trigger('follow-up', 'shared'));
      assert.equal(h.run('handback', a, 'follow-up', 'Beyond ticket A'), false);
      assert.deepEqual(h.repo.threads.get('reference:shared').pending, []);
      assert.equal(h.run('handback', b, 'follow-up', 'Beyond ticket B'), true);
      assert.deepEqual(h.repo.threads.get('reference:shared').pending, ['follow-up']);
      assert.throws(() => h.run('handback', a, 'follow-up', 'Again'), {code: 'handedBack'});
      h.run('evaluateDue');
      assert.equal(h.ports.assessments.length, 3);
      assert.deepEqual(followupOwners(h.repo.triggers.get('follow-up'), h.repo), []);
    },
  },
  {
    id: 'SA-018', description: 'Unread human follow-up returns to Eval when its Ticket ends',
    run(h) {
      const id = h.accept().ticketId;
      h.tick();
      h.run('receive', h.trigger('unread'));
      h.tick();
      h.run('report', id, {state: 'ready', summary: 'Original work completed'});
      assert.deepEqual(h.repo.threads.get('reference:main').pending, ['unread']);
      h.run('evaluateDue');
      assert.equal(h.ports.assessments.length, 2);
      assert.deepEqual(h.ports.assessments[1].triggerIds, ['unread']);
    },
  },
  {
    id: 'SA-019', description: 'A follow-up taken into a step and followed by a turn end is not re-evaluated',
    run(h) {
      const id = h.accept().ticketId;
      h.tick();
      h.run('receive', h.trigger('read-follow-up'));
      const assignment = h.ticket(id).assignments.at(-1).id;
      const inputs = [...h.ticket(id).undelivered];
      h.run('inputsDelivered', id, assignment, inputs);
      assert.equal(h.ticket(id).inputs[0].readAt, null);
      h.tick();
      h.run('inputsRead', id, inputs);
      h.tick();
      h.run('turnEnded', id, assignment);
      h.run('report', id, {state: 'ready', summary: 'Completed including the follow-up'});
      h.run('evaluateDue');
      assert.deepEqual(h.repo.threads.get('reference:main').pending, []);
      assert.equal(h.ports.assessments.length, 1);
    },
  },
  {
    id: 'SA-020', description: 'A human follow-up resumes completed work under the unchanged Mandate without a new Decision',
    run(h) {
      const decision = h.accept();
      const id = decision.ticketId;
      const mandate = h.ticket(id).mandate;
      h.run('report', id, {state: 'ready', summary: 'Completed'});
      h.tick();
      h.run('receive', h.trigger('resume'));
      h.run('evaluateDue');
      assert.equal(h.ticket(id).ended, undefined);
      assert.deepEqual(h.ticket(id).mandate, mandate);
      assert.equal(h.ticket(id).assignments.length, 2);
      assert.equal(h.ticket(id).assignments[0].state, 'ended');
      assert.equal(h.ticket(id).assignments[1].state, 'pending');
      assert.equal(h.repo.decisions.byThread('reference:main').length, 1);
      assert.equal(h.ports.assessments.length, 1);
      assert.equal(h.ports.revalidations.length, 1);
      assert.equal(h.ticket(id).inputs.find(input => input.id === h.ticket(id).undelivered[0]).kind, 'resumed');
    },
  },
];

const traces = [];
const results = [];
let goldenStatus = 'not-checked';
function writeEvidence() {
  if (!reportDirectory) return;
  fs.mkdirSync(reportDirectory, {recursive: true});
  const report = {
    schemaVersion: 1, scope: 'actual-pinned-upstream-core-only', kotlinConformance: 'not-run',
    repository: REPOSITORY, commit: PIN, referenceRoot, node: process.version, execArgv: process.execArgv,
    lockSha256: sha256(lockBytes), coreFiles: verifiedFiles,
    testScriptSha256: sha256(fs.readFileSync(fileURLToPath(import.meta.url))),
    goldenStatus, goldenSha256: fs.existsSync(goldenFile) ? sha256(fs.readFileSync(goldenFile)) : null,
    caseCount: cases.length, passedCases: results.filter(item => item.passed).length,
    stepCount: traces.reduce((sum, item) => sum + item.steps.length, 0), results,
  };
  fs.writeFileSync(path.join(reportDirectory, 'reference-run.json'), json(report));
}

await test('pinned SuperAgent core reference conformance', {concurrency: false}, async t => {
  for (const definition of cases) {
    await t.test(definition.id + ': ' + definition.description, () => {
      const h = fixture(definition);
      try {
        definition.run(h);
        traces.push(h.trace);
        results.push({id: definition.id, passed: true, steps: h.trace.steps.length});
      } catch (error) {
        traces.push(h.trace);
        results.push({id: definition.id, passed: false, steps: h.trace.steps.length,
          error: {name: error.name, message: error.message}});
        throw error;
      }
    });
  }
  try {
    if (results.some(item => !item.passed)) return;
    await t.test('the replay corpus matches all real upstream observations', () => {
      for (const file of verifiedFiles)
        assert.equal(sha256(fs.readFileSync(path.join(referenceRoot, file.path))), file.sha256,
          'Upstream source changed during conformance: ' + file.path);
      const actual = {
        schemaVersion: 1,
        upstream: {repository: REPOSITORY, commit: PIN, coreFiles: verifiedFiles, lockSha256: sha256(lockBytes)},
        scope: 'actual-pinned-upstream-core-only',
        replay: {
          initialRepository: 'empty MemoryRepositories',
          clock: 'Set clock to step.at before each call',
          policy: 'Configured port responses only; setPolicy changes initial.policy fields',
          methods: 'Engine methods, plus setPolicy and upstream pure queries ticketStage/canRetry',
          returns: 'Undefined maps to null; exceptions are name/code/message',
          observations: 'Full stored records; Tickets add upstream stage/canRetry/waitsForPerson; cumulative port calls',
          identifiers: 'sha256(JSON.stringify(stringParts)).slice(0, 32)',
          portCallbacks: 'Assessor/Executor are spies; lifecycle callbacks are explicit replay steps; logs record invocations, including attempted release inside a rolled-back transaction',
        },
        cases: traces,
      };
      if (updateGolden) {
        fs.mkdirSync(path.dirname(goldenFile), {recursive: true});
        fs.writeFileSync(goldenFile, json(actual));
        goldenStatus = 'generated-after-assertions';
      } else {
        assert.ok(fs.existsSync(goldenFile), 'Missing replay corpus; generate explicitly with SUPERAGENT_UPDATE_GOLDEN=1');
        assert.deepEqual(JSON.parse(fs.readFileSync(goldenFile, 'utf8')), ordered(actual),
          'Upstream observations differ from the checked-in replay corpus');
        goldenStatus = 'matched';
      }
    });
  } finally { writeEvidence(); }
});
