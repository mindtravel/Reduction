import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';
import {drop, land, start, status} from '../../../workflow/task.mjs';

const diagram = await readDocumentedMachine(new URL('../../../../docs/dev/task-branches.md', import.meta.url),
  {section: '一个任务的状态', labels: {TB01: 'start', TB02: 'start 时主干有未提交改动', TB03: 'land 且合并干净',
    TB04: 'land 时任务副本有未提交改动', TB05: 'land 时与主干冲突', TB06: 'drop', TB07: '提交或放弃那些改动',
    TB08: '在任务副本里合入主干并解决冲突', TB09: '主干清理干净'}});
const traces = [];

const run = (cwd, ...args) => {
  const result = spawnSync('git', args, {cwd, encoding: 'utf8'});
  assert.equal(result.status, 0, 'git ' + args.join(' ') + ': ' + result.stderr);
  return result.stdout.trim();
};
/** A real repository on a trunk called preview, with task copies kept beside it. */
function repository(t) {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'task-branches-'));
  t.after(() => fs.rmSync(root, {recursive: true, force: true}));
  const repo = path.join(root, 'project');
  fs.mkdirSync(repo);
  run(repo, 'init', '-q', '-b', 'preview');
  run(repo, 'config', 'user.email', 'test@example.invalid'); run(repo, 'config', 'user.name', 'Test');
  fs.writeFileSync(path.join(repo, 'shared.txt'), 'one\n'); run(repo, 'add', '.'); run(repo, 'commit', '-q', '-m', 'base');
  return repo;
}
const commit = (cwd, file, text, message) => { fs.writeFileSync(path.join(cwd, file), text); run(cwd, 'add', '.'); run(cwd, 'commit', '-q', '-m', message); };
const step = (trace, result, state) => { assert.equal(result.state, state, diagram.location(result.edge)); trace.push({event: result.edge, state}); return result; };

test('a task starts from the trunk, lands as one merge and leaves nothing behind', t => {
  const repo = repository(t), trace = [];
  const opened = step(trace, start(repo, '1-add-file'), 'Open');
  assert.equal(run(opened.copy, 'rev-parse', 'HEAD'), run(repo, 'rev-parse', 'preview'));
  assert.deepEqual(fs.readdirSync(opened.copy).filter(name => name !== '.git'), ['shared.txt']);
  commit(opened.copy, 'new.txt', 'made by the task\n', 'add a file');
  assert.equal(fs.existsSync(path.join(repo, 'new.txt')), false, 'the trunk copy is untouched while the task works');
  assert.deepEqual(status(repo).map(row => [row.name, row.ahead, row.behind]), [['1-add-file', 1, 0]]);
  step(trace, land(repo, '1-add-file'), 'Landed');
  assert.equal(fs.readFileSync(path.join(repo, 'new.txt'), 'utf8'), 'made by the task\n');
  assert.match(run(repo, 'log', '-1', '--format=%s'), /^Land task\/1-add-file$/);
  assert.equal(run(repo, 'rev-list', '--count', '--merges', 'HEAD'), '1');
  assert.equal(run(repo, 'branch', '--list', 'task/*'), '');
  assert.equal(fs.existsSync(opened.copy), false);
  traces.push(trace);
});

test('a dirty trunk refuses to start a task until it is clean', t => {
  const repo = repository(t), trace = [];
  fs.writeFileSync(path.join(repo, 'shared.txt'), 'edited in place\n');
  const refused = step(trace, start(repo, '2-blocked'), 'DirtyTrunk');
  assert.deepEqual(refused.files, ['shared.txt']);
  assert.equal(run(repo, 'branch', '--list', 'task/*'), '');
  run(repo, 'checkout', '--', 'shared.txt'); trace.push({event: 'TB09', state: 'Absent'});
  step(trace, start(repo, '2-blocked'), 'Open');
  step(trace, drop(repo, '2-blocked'), 'Dropped');
  traces.push(trace);
});

test('uncommitted work in the task copy stops landing and changes nothing', t => {
  const repo = repository(t), trace = [];
  const opened = step(trace, start(repo, '3-unfinished'), 'Open');
  commit(opened.copy, 'done.txt', 'done\n', 'finished part');
  fs.writeFileSync(path.join(opened.copy, 'shared.txt'), 'half written\n');
  const before = run(repo, 'rev-parse', 'HEAD');
  const refused = step(trace, land(repo, '3-unfinished'), 'DirtyTask');
  assert.deepEqual(refused.files, ['shared.txt']);
  assert.equal(run(repo, 'rev-parse', 'HEAD'), before);
  assert.equal(fs.existsSync(opened.copy), true);
  run(opened.copy, 'checkout', '--', 'shared.txt'); trace.push({event: 'TB07', state: 'Open'});
  step(trace, land(repo, '3-unfinished'), 'Landed');
  traces.push(trace);
});

test('a conflict leaves the trunk exactly as it was, and is resolved in the task copy', t => {
  const repo = repository(t), trace = [];
  const first = step(trace, start(repo, '4-ours'), 'Open');
  const other = start(repo, '4-theirs');
  commit(first.copy, 'shared.txt', 'from the first task\n', 'first edits shared');
  commit(other.copy, 'shared.txt', 'from the second task\n', 'second edits shared');
  assert.equal(land(repo, '4-theirs').state, 'Landed');
  const before = run(repo, 'rev-parse', 'HEAD');
  const refused = step(trace, land(repo, '4-ours'), 'Conflict');
  assert.deepEqual(refused.files, ['shared.txt']);
  assert.equal(run(repo, 'rev-parse', 'HEAD'), before);
  assert.equal(run(repo, 'status', '--porcelain'), '', 'no half-finished merge is left on the trunk');
  assert.equal(fs.readFileSync(path.join(repo, 'shared.txt'), 'utf8'), 'from the second task\n');
  spawnSync('git', ['merge', 'preview'], {cwd: first.copy});
  commit(first.copy, 'shared.txt', 'from both tasks\n', 'resolve'); trace.push({event: 'TB08', state: 'Open'});
  step(trace, land(repo, '4-ours'), 'Landed');
  assert.equal(fs.readFileSync(path.join(repo, 'shared.txt'), 'utf8'), 'from both tasks\n');
  traces.push(trace);
});

test('dropping refuses to lose work unless told to, and never touches the trunk', t => {
  const repo = repository(t), trace = [];
  const opened = step(trace, start(repo, '5-abandoned'), 'Open');
  commit(opened.copy, 'wip.txt', 'not wanted\n', 'work in progress');
  const before = run(repo, 'rev-parse', 'HEAD');
  assert.throws(() => drop(repo, '5-abandoned'), /has work the trunk does not: 1 commit/);
  assert.equal(fs.existsSync(opened.copy), true);
  const dropped = step(trace, drop(repo, '5-abandoned', {discard: true}), 'Dropped');
  assert.equal(dropped.discarded.commits.length, 1);
  assert.equal(run(repo, 'rev-parse', 'HEAD'), before);
  assert.equal(run(repo, 'branch', '--list', 'task/*'), '');
  assert.equal(fs.existsSync(opened.copy), false);
  traces.push(trace);
});

test('commands run only from the trunk and only on well-formed task names', t => {
  const repo = repository(t);
  assert.throws(() => start(repo, 'Bad Name'), /lowercase letters, digits and hyphens/);
  assert.throws(() => start(repo, '../escape'), /lowercase letters, digits and hyphens/);
  assert.throws(() => land(repo, 'missing'), /There is no task missing/);
  run(repo, 'checkout', '-q', '-b', 'elsewhere');
  assert.throws(() => start(repo, '6-wrong-place'), /Run this from the trunk working copy/);
});

test('every documented edge was taken by the scenarios above', () => {
  assert.deepEqual(diagram.machine.verifyCoverage(traces).sort(),
    ['TB01', 'TB02', 'TB03', 'TB04', 'TB05', 'TB06', 'TB07', 'TB08', 'TB09']);
});
