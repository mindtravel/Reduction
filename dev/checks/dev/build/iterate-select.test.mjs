import assert from 'node:assert/strict';
import {mkdtempSync, readFileSync, rmSync, writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import path from 'node:path';
import {spawnSync} from 'node:child_process';
import {fileURLToPath} from 'node:url';
import test from 'node:test';
import {select} from '../../../build/iterate-select.mjs';

// These graphs stand in for what settings.gradle.kts registers in a real checkout: project
// directories come from the include walk, edges come from Gradle's declared dependencies.
function fixture(t) {
  const root = mkdtempSync(path.join(tmpdir(), 'iterate-select-'));
  t.after(() => rmSync(root, {recursive: true, force: true}));
  return root;
}

function project(root, relative, extra = {}) {
  return {path: ':' + relative.split('/').join(':'), dir: path.join(root, relative),
    dependencies: [], testTasks: ['test'], compileTasks: ['compileKotlin'], ...extra};
}

test('a file belongs to the nearest project, never the root or a parent aggregator', t => {
  const root = fixture(t);
  const projects = [project(root, 'runtime/core'), project(root, 'runtime/core/internal'),
    project(root, 'app/desktop', {dependencies: [':runtime:core']})];
  const plan = select({root, projects, files: [
    'runtime/core/src/Core.kt',
    'runtime/core/internal/Detail.kt',
    'app/desktop/src/Host.kt',
    'docs/iteration.md',
    'settings.gradle.kts',
  ]});
  assert.deepEqual(plan.changed, [
    {file: 'runtime/core/src/Core.kt', project: ':runtime:core'},
    {file: 'runtime/core/internal/Detail.kt', project: ':runtime:core:internal'},
    {file: 'app/desktop/src/Host.kt', project: ':app:desktop'},
  ]);
  assert.deepEqual(plan.unmapped, ['docs/iteration.md', 'settings.gradle.kts']);
});

test('changed projects bring every transitive dependent and its test task', t => {
  const root = fixture(t);
  const projects = [project(root, 'runtime/core'), project(root, 'app/desktop', {dependencies: [':runtime:core']}),
    project(root, 'checks/integration', {dependencies: [':app:desktop']}),
    project(root, 'plugin/unrelated')];
  const plan = select({root, projects, files: ['runtime/core/src/Core.kt']});
  assert.deepEqual(plan.changedProjects, [':runtime:core']);
  assert.deepEqual(plan.dependents, [':app:desktop', ':checks:integration']);
  assert.deepEqual(plan.projects, [':app:desktop', ':checks:integration', ':runtime:core']);
  assert.deepEqual(plan.tasks, [':app:desktop:test', ':checks:integration:test', ':runtime:core:test']);
});

test('compile-only selects compile tasks and reports projects that have none', t => {
  const root = fixture(t);
  const projects = [
    project(root, 'runtime/core', {compileTasks: ['compileKotlin', 'compileTestKotlin']}),
    project(root, 'app/desktop', {dependencies: [':runtime:core'], compileTasks: ['compileJava']}),
    project(root, 'aggregator/empty', {dependencies: [':runtime:core'], compileTasks: []}),
  ];
  const plan = select({root, projects, files: ['runtime/core/src/Core.kt'], mode: 'compile'});
  assert.deepEqual(plan.tasks, [':app:desktop:compileJava', ':runtime:core:compileKotlin',
    ':runtime:core:compileTestKotlin']);
  assert.deepEqual(plan.skipped, [':aggregator:empty']);
});

test('a project without test but with jvmTest still runs on the fast lane', t => {
  const root = fixture(t);
  const projects = [project(root, 'runtime/core', {testTasks: ['jvmTest']})];
  const plan = select({root, projects, files: ['runtime/core/src/Core.kt']});
  assert.deepEqual(plan.tasks, [':runtime:core:jvmTest']);
  assert.deepEqual(plan.skipped, []);
});

test('the command writes the same plan it prints', t => {
  const root = fixture(t);
  const graph = path.join(root, 'graph.json');
  const files = path.join(root, 'files.txt');
  const planPath = path.join(root, 'plan.json');
  const selector = fileURLToPath(new URL('../../../build/iterate-select.mjs', import.meta.url));
  writeFileSync(graph, JSON.stringify({root, projects: [
    project(root, 'runtime/core'), project(root, 'app/desktop', {dependencies: [':runtime:core']}),
  ]}));
  writeFileSync(files, 'runtime/core/src/Core.kt\n');
  const result = spawnSync(process.execPath, [selector, '--graph', graph, '--files', files,
    '--mode', 'test', '--plan', planPath], {encoding: 'utf8'});
  assert.equal(result.status, 0, result.stderr);
  assert.match(result.stdout, /runtime\/core\/src\/Core\.kt -> :runtime:core/);
  assert.match(result.stdout, /iterate: tasks :app:desktop:test :runtime:core:test/);
  const plan = JSON.parse(readFileSync(planPath, 'utf8'));
  assert.deepEqual(plan.tasks, [':app:desktop:test', ':runtime:core:test']);
});
