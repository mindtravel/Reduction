import assert from 'node:assert/strict';
import {mkdtempSync, mkdirSync, rmSync, writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import path from 'node:path';
import test from 'node:test';
import {executionMixingProblems} from './execution-mixing.mjs';
import {repositoryRoot} from '../../support/repository.cjs';

function fixture(t) {
  const root = mkdtempSync(path.join(tmpdir(), 'reduction-execution-mixing-'));
  t.after(() => rmSync(root, {recursive: true, force: true}));
  for (const directory of ['platform/windows/src', 'platform/windows/native', 'platform/wsl/src']) {
    mkdirSync(path.join(root, directory), {recursive: true});
  }
  return root;
}

function write(root, relative, text) {
  const file = path.join(root, relative);
  mkdirSync(path.dirname(file), {recursive: true});
  writeFileSync(file, text);
}

test('the checked-in platform sources do not mix execution environments', () => {
  assert.deepEqual(executionMixingProblems(repositoryRoot(import.meta.url)), []);
});

test('a planted Linux entry in Windows source fails with file, line and word', t => {
  const root = fixture(t);
  write(root, 'platform/windows/src/Plant.kt', 'class Plant\nval command = "wsl.exe --exec true"\n');
  write(root, 'platform/windows/native/plant.py', 'program = "/bin/bash"\n');
  assert.deepEqual(executionMixingProblems(root), [
    {file: 'platform/windows/src/Plant.kt', line: 2, word: 'wsl.exe'},
    {file: 'platform/windows/native/plant.py', line: 1, word: '/bin/bash'},
  ]);
});

test('a planted Windows entry in WSL source fails with file, line and word', t => {
  const root = fixture(t);
  write(root, 'platform/wsl/src/Plant.kt', 'class Plant\nval path = "C:\\\\Windows\\\\System32"\n');
  assert.deepEqual(executionMixingProblems(root), [
    {file: 'platform/wsl/src/Plant.kt', line: 2, word: 'System32'},
  ]);
});

test('a cross-platform Gradle dependency fails even when sources are clean', t => {
  const root = fixture(t);
  write(root, 'platform/windows/build.gradle.kts', 'dependencies {\n    implementation(project(":platform:wsl"))\n}\n');
  assert.deepEqual(executionMixingProblems(root), [
    {file: 'platform/windows/build.gradle.kts', line: 2, word: ':platform:wsl'},
  ]);
});
