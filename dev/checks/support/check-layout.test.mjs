import assert from 'node:assert/strict';
import {mkdtempSync, mkdirSync, writeFileSync, rmSync, renameSync} from 'node:fs';
import {tmpdir} from 'node:os';
import path from 'node:path';
import test from 'node:test';
import {checkLayout} from './check-layout.mjs';

function fixture(t) {
  const root = mkdtempSync(path.join(tmpdir(), 'reduction-check-layout-'));
  t.after(() => rmSync(root, {recursive: true, force: true}));
  for (const marker of ['settings.gradle.kts', 'version.properties']) writeFileSync(path.join(root, marker), 'fixture');
  const directory = name => mkdirSync(path.join(root, name), {recursive: true});
  const file = name => {
    directory(path.dirname(name));
    writeFileSync(path.join(root, name), 'fixture');
  };
  directory('dev/checks');
  return {root, directory, file};
}

test('new owner modules follow actual source directories without a registry update', t => {
  const {root, directory, file} = fixture(t);
  for (const name of ['shared/card', 'device/windows', 'plugin/new-provider', 'services/new-service', 'dev/build']) {
    directory(name);
    file(`dev/checks/${name}/behavior.test.mjs`);
  }
  file('dev/checks/package.json');
  file('dev/checks/package-lock.json');
  file('dev/checks/README.md');
  file('dev/checks/integration/multi-host.mjs');
  file('dev/checks/support/model/model.mjs');
  const report = checkLayout(root);
  assert.equal(report.ok, true, report.errors.join('\n'));
  assert.deepEqual(report.owners, ['dev/build', 'device/windows', 'plugin/new-provider', 'services/new-service', 'shared/card']);
});

test('a standalone Node harness package owns mirrored browser tests', t => {
  const {root,file}=fixture(t);
  file('plugin/harness/example/browser/package.json');
  file('tests/plugin/harness/example/browser/session.test.mjs');
  const report=checkLayout(root);
  assert.equal(report.ok,true,report.errors.join('\n'));
  assert(report.owners.includes('plugin/harness/example/browser'));
  renameSync(path.join(root,'plugin/harness/example/browser/package.json'),path.join(root,'plugin/harness/example/browser/README.md'));
  assert.equal(checkLayout(root).ok,false);
});

test('unowned top-level buckets, missing modules and loose scripts are rejected together', t => {
  const {root, directory, file} = fixture(t);
  directory('shared');
  file('dev/checks/tests/unknown.test.mjs');
  file('dev/checks/shared/missing/behavior.test.mjs');
  file('dev/checks/shared/loose.test.mjs');
  file('dev/checks/root.test.mjs');
  const report = checkLayout(root);
  assert.equal(report.ok, false);
  assert.equal(report.errors.length, 4);
  assert(report.errors.some(message => message.includes('no matching repository owner directory tests')));
  assert(report.errors.some(message => message.includes('no matching repository module shared/missing')));
  assert(report.errors.some(message => message.includes('shared/loose.test.mjs')));
  assert(report.errors.some(message => message.includes('root.test.mjs')));
});

test('moving production alone fails until its test owner moves in the same change', t => {
  const {root, directory, file} = fixture(t);
  directory('shared/old-module');
  file('dev/checks/shared/old-module/behavior.test.mjs');
  assert.equal(checkLayout(root).ok, true);
  renameSync(path.join(root, 'shared/old-module'), path.join(root, 'shared/new-module'));
  assert.equal(checkLayout(root).ok, false);
  renameSync(path.join(root, 'dev/checks/shared/old-module'), path.join(root, 'dev/checks/shared/new-module'));
  assert.equal(checkLayout(root).ok, true);
});

test('dependencies and generated output do not become owners or hide a real build module', t => {
  const {root, directory, file} = fixture(t);
  directory('shared/card');
  directory('dev/build');
  for (const name of ['node_modules/package', 'screenshots/run', 'coverage/html', 'reports/latest', 'shared/__pycache__'])
    file(`dev/checks/${name}/generated.txt`);
  file('dev/checks/shared/card/behavior.test.mjs');
  file('dev/checks/dev/build/catalog.test.mjs');
  const report = checkLayout(root);
  assert.equal(report.ok, true, report.errors.join('\n'));
  assert.deepEqual(report.owners, ['dev/build', 'shared/card']);
  assert.equal(report.ignored.length, 5);
  rmSync(path.join(root, 'dev/build'), {recursive: true});
  assert.equal(checkLayout(root).ok, false, 'a removed dev/build owner cannot be mistaken for generated output');
});

test('old paths containing only generated caches are reported as ignored without deleting them', t => {
  const {root, file} = fixture(t);
  file('dev/checks/ui-preview/node_modules/package/index.js');
  file('dev/checks/mobile-check/__pycache__/old-check.cpython-312.pyc');
  file('dev/checks/tests/nested/__pycache__/old-test.cpython-312.pyc');
  const report = checkLayout(root);
  assert.equal(report.ok, true, report.errors.join('\n'));
  assert.deepEqual(report.owners, []);
  assert.deepEqual(report.ignored, [
    'dev/checks/mobile-check/__pycache__', 'dev/checks/tests/nested/__pycache__', 'dev/checks/ui-preview/node_modules',
  ]);
});

test('generated leftovers cannot hide source files or legitimize empty unowned directories', t => {
  const {root, directory, file} = fixture(t);
  file('dev/checks/tests/__pycache__/old-test.cpython-312.pyc');
  file('dev/checks/tests/deep/forgotten.test.mjs');
  directory('dev/checks/unowned-empty');
  const report = checkLayout(root);
  assert.equal(report.ok, false);
  assert.equal(report.errors.length, 2);
  assert(report.errors.some(message => message.includes('owner directory tests')));
  assert(report.errors.some(message => message.includes('owner directory unowned-empty')));
  assert.deepEqual(report.ignored, [], 'a rejected subtree cannot be reported as wholly ignored');
});

test('root tests mirror nested Gradle modules and reject a missing harness owner', t => {
  const {root, file} = fixture(t);
  file('plugin/harness/superagent/core/build.gradle.kts');
  file('tests/plugin/harness/superagent/core/fixtures/replay.json');
  file('tests/integration/dispatch.test.mjs');
  file('tests/support/fixture.mjs');
  assert.deepEqual(checkLayout(root).owners, ['plugin/harness/superagent/core']);
  file('tests/plugin/harness/superagent/runtime/executor.test.mjs');
  const report = checkLayout(root);
  assert.equal(report.ok, false);
  assert.match(report.errors[0], /tests\/plugin\/harness\/superagent\/runtime/);
});
