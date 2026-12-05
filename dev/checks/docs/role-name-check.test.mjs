import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import {globToRegExp, scan} from './check-role-names.mjs';

function fixture(t, files) {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'reduction-role-names-'));
  t.after(() => fs.rmSync(root, {recursive: true, force: true}));
  for (const [name, body] of Object.entries(files)) {
    const target = path.join(root, name);
    fs.mkdirSync(path.dirname(target), {recursive: true});
    fs.writeFileSync(target, body);
  }
  return root;
}

const legacy = {
  glob: 'data/legacy/**',
  pattern: '\\b(chief|staff)\\b',
  reason: 'reads releases written before the rename',
  class: 'A'
};

test('glob matching supports directory wildcards, single segments and root paths', () => {
  assert.equal(globToRegExp('data/legacy/**').test('data/legacy/deep/file.kt'), true);
  assert.equal(globToRegExp('data/legacy/**').test('data/other/file.kt'), false);
  assert.equal(globToRegExp('dev/*/file.mjs').test('dev/one/file.mjs'), true);
  assert.equal(globToRegExp('dev/*/file.mjs').test('dev/one/two/file.mjs'), false);
  assert.equal(globToRegExp('README.md').test('README.md'), true);
});

test('a covered occurrence in content and in a path passes', t => {
  const root = fixture(t, {
    'data/legacy/model.kt': 'const val KEY = "model.chief.profile"\n',
    'data/legacy/staff-reader.kt': 'fun read() = Unit\n'
  });
  const result = scan({root, files: ['data/legacy/model.kt', 'data/legacy/staff-reader.kt'], allowlist: [legacy]});
  assert.deepEqual(result.errors, []);
  assert.deepEqual(result.unused, []);
  assert.equal(result.hits, 2);
});

test('an uncovered content hit reports its file and line', t => {
  const root = fixture(t, {'plugin/new.kt': 'val first = 1\n// the old Chief path\n'});
  const result = scan({root, files: ['plugin/new.kt'], allowlist: []});
  assert.equal(result.errors.length, 1);
  assert.match(result.errors[0], /plugin\/new\.kt:2:.*Chief/);
});

test('an uncovered file-path hit is reported even when the content is clean', t => {
  const root = fixture(t, {'plugin/staff-tools.kt': 'val clean = true\n'});
  const result = scan({root, files: ['plugin/staff-tools.kt'], allowlist: []});
  assert.equal(result.errors.length, 1);
  assert.match(result.errors[0], /^PATH plugin\/staff-tools\.kt/);
});

test('an allow-list entry that matches nothing fails', t => {
  const root = fixture(t, {'plugin/clean.kt': 'val clean = true\n'});
  const result = scan({root, files: ['plugin/clean.kt'], allowlist: [legacy]});
  assert.deepEqual(result.errors, []);
  assert.equal(result.unused.length, 1);
  assert.match(result.unused[0], /matches nothing/);
});

test('archive trees are ignored and word-boundary matches skip camelCase identifiers', t => {
  const root = fixture(t, {
    'archive/old.md': 'the Chief wrote staff notes\n',
    'docs/archive/old.md': 'the Chief wrote staff notes\n',
    'plugin/code.kt': 'val chiefStatus = 1\nval staffDirectory = 2\n'
  });
  const result = scan({root, files: ['archive/old.md', 'docs/archive/old.md', 'plugin/code.kt'], allowlist: []});
  assert.deepEqual(result.errors, []);
  assert.equal(result.hits, 0);
});
