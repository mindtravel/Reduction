// One task, one working copy; the trunk always builds.
// Behaviour and edge numbers: docs/dev/task-branches.md.
import {spawnSync} from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import {fileURLToPath, pathToFileURL} from 'node:url';

const TRUNK = 'preview';
const NAME = /^[a-z0-9][a-z0-9-]{0,62}$/;

function git(cwd, args, {allowFailure = false} = {}) {
  const result = spawnSync('git', args, {cwd, encoding: 'utf8'});
  if (result.status !== 0 && !allowFailure)
    throw new Error('git ' + args.join(' ') + ' failed in ' + cwd + ': ' + (result.stderr || result.stdout).trim());
  return {status: result.status, text: (result.stdout ?? '').trim(), raw: result.stdout ?? '', error: (result.stderr ?? '').trim()};
}
/** Tracked files with uncommitted changes, by path. Each porcelain line is two status columns, a space, then the path. */
const dirty = cwd => git(cwd, ['status', '--porcelain', '--untracked-files=no']).raw.split('\n').filter(Boolean).map(line => line.slice(3));
const branchExists = (repo, branch) => git(repo, ['rev-parse', '--verify', '--quiet', 'refs/heads/' + branch], {allowFailure: true}).status === 0;

/** Where task copies live: beside the repository unless dev/local/workflow.json says otherwise. */
export function copiesRoot(repo) {
  const local = path.join(repo, 'dev/local/workflow.json');
  const configured = fs.existsSync(local) ? JSON.parse(fs.readFileSync(local, 'utf8')).copies : null;
  return path.resolve(configured || path.join(repo, '..', path.basename(repo) + '-tasks'));
}

function describe(repo, name, trunk = TRUNK) {
  if (!NAME.test(name)) throw new Error('A task name is lowercase letters, digits and hyphens, such as 42-tool-errors.');
  return {name, branch: 'task/' + name, copy: path.join(copiesRoot(repo), name), trunk};
}
function requireTrunk(repo, trunk) {
  const current = git(repo, ['rev-parse', '--abbrev-ref', 'HEAD']).text;
  if (current !== trunk) throw new Error('Run this from the trunk working copy; it is on ' + current + ', not ' + trunk + '.');
}

/** Each command returns {state, edge, ...} naming the state it reached and the documented edge it took. */
export function start(repo, name, {trunk = TRUNK} = {}) {
  const task = describe(repo, name, trunk);
  requireTrunk(repo, trunk);
  const uncommitted = dirty(repo);
  if (uncommitted.length) return {state: 'DirtyTrunk', edge: 'TB02', files: uncommitted,
    advice: 'The trunk has uncommitted changes. Commit them through a task or discard them, then start again.'};
  if (branchExists(repo, task.branch) || fs.existsSync(task.copy)) throw new Error('Task ' + name + ' already exists.');
  fs.mkdirSync(path.dirname(task.copy), {recursive: true});
  git(repo, ['worktree', 'add', '-q', '-b', task.branch, task.copy, trunk]);
  return {state: 'Open', edge: 'TB01', ...task};
}

export function land(repo, name, {trunk = TRUNK} = {}) {
  const task = describe(repo, name, trunk);
  requireTrunk(repo, trunk);
  if (!branchExists(repo, task.branch)) throw new Error('There is no task ' + name + '.');
  const trunkDirty = dirty(repo);
  if (trunkDirty.length) throw new Error('The trunk has uncommitted changes: ' + trunkDirty.join(', '));
  const unfinished = fs.existsSync(task.copy) ? dirty(task.copy) : [];
  if (unfinished.length) return {state: 'DirtyTask', edge: 'TB04', files: unfinished,
    advice: 'The task copy has uncommitted changes. Commit or discard them there, then land again.'};
  const merged = git(repo, ['merge', '--no-ff', '--no-edit', '-m', 'Land ' + task.branch, task.branch], {allowFailure: true});
  if (merged.status !== 0) {
    const conflicts = git(repo, ['diff', '--name-only', '--diff-filter=U']).text.split('\n').filter(Boolean);
    git(repo, ['merge', '--abort'], {allowFailure: true});
    return {state: 'Conflict', edge: 'TB05', files: conflicts,
      advice: 'Merge ' + trunk + ' into the task copy, resolve the conflicts there, verify, then land again.'};
  }
  remove(repo, task);
  return {state: 'Landed', edge: 'TB03', ...task, commit: git(repo, ['rev-parse', '--short', 'HEAD']).text};
}

export function drop(repo, name, {trunk = TRUNK, discard = false} = {}) {
  const task = describe(repo, name, trunk);
  if (!branchExists(repo, task.branch)) throw new Error('There is no task ' + name + '.');
  const unmerged = git(repo, ['log', '--oneline', trunk + '..' + task.branch]).text.split('\n').filter(Boolean);
  const unfinished = fs.existsSync(task.copy) ? dirty(task.copy) : [];
  if ((unmerged.length || unfinished.length) && !discard)
    throw new Error('Task ' + name + ' has work the trunk does not: ' + unmerged.length + ' commit(s), ' + unfinished.length +
      ' uncommitted file(s). Pass --discard to delete it anyway.');
  remove(repo, task, true);
  return {state: 'Dropped', edge: 'TB06', ...task, discarded: {commits: unmerged, files: unfinished}};
}

/** Removes exactly the copy and branch that start created for this task, and nothing else. */
function remove(repo, task, force = false) {
  const registered = git(repo, ['worktree', 'list', '--porcelain']).text.split('\n')
    .some(line => line === 'worktree ' + task.copy);
  if (registered) git(repo, ['worktree', 'remove', ...(force ? ['--force'] : []), task.copy]);
  git(repo, ['branch', force ? '-D' : '-d', task.branch]);
}

export function status(repo, {trunk = TRUNK} = {}) {
  const branches = git(repo, ['for-each-ref', '--format=%(refname:short)', 'refs/heads/task/']).text.split('\n').filter(Boolean);
  return branches.map(branch => {
    const name = branch.slice('task/'.length), copy = path.join(copiesRoot(repo), name);
    return {name, branch, copy: fs.existsSync(copy) ? copy : null,
      ahead: Number(git(repo, ['rev-list', '--count', trunk + '..' + branch]).text),
      behind: Number(git(repo, ['rev-list', '--count', branch + '..' + trunk]).text),
      uncommitted: fs.existsSync(copy) ? dirty(copy).length : 0};
  });
}

if (process.argv[1] && pathToFileURL(process.argv[1]).href === import.meta.url) {
  const repo = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..');
  const [command, name, ...flags] = process.argv.slice(2);
  try {
    if (command === 'status') {
      const rows = status(repo);
      if (!rows.length) console.log('No tasks in progress.');
      for (const row of rows) console.log(row.name + ': ' + row.ahead + ' commit(s) ahead of ' + TRUNK + ', ' + row.behind + ' behind, ' +
        row.uncommitted + ' uncommitted file(s)' + (row.copy ? ' in ' + row.copy : ' (no working copy)'));
    } else if (['start', 'land', 'drop'].includes(command) && name) {
      const result = {start, land, drop}[command](repo, name, {discard: flags.includes('--discard')});
      console.log(result.state + ' (' + result.edge + ')' + (result.copy && result.state === 'Open' ? ' ' + result.copy : '') +
        (result.commit ? ' as ' + result.commit : ''));
      for (const file of result.files ?? []) console.log('  ' + file);
      if (result.advice) console.log(result.advice);
      process.exit(['Open', 'Landed', 'Dropped'].includes(result.state) ? 0 : 1);
    } else {
      console.error('Usage: node dev/workflow/task.mjs start <name> | land <name> | drop <name> [--discard] | status');
      process.exit(2);
    }
  } catch (error) { console.error(error.message); process.exit(1); }
}
