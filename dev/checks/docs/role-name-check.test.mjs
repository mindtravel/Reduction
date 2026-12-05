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

test('archive trees are ignored', t => {
  const root = fixture(t, {
    'archive/old.md': 'the Chief wrote staff notes\n',
    'docs/archive/old.md': 'the Chief wrote staff notes\n'
  });
  const result = scan({root, files: ['archive/old.md', 'docs/archive/old.md'], allowlist: []});
  assert.deepEqual(result.errors, []);
  assert.equal(result.hits, 0);
});

test('the retired words are found as camelCase, snake_case, kebab-case and digit-joined parts', t => {
  const root = fixture(t, {
    'plugin/model.kt': [
      'val windowsApiStaff = 1',
      'val windowsCodexStaff = 2',
      'val chiefReport = 3',
      'val staff_skills = 4',
      'val staff-skills = 5',
      'val staff2 = 6',
      'val CHIEF_PLAN = 7',
      'val myStaff = 8'
    ].join('\n') + '\n'
  });
  const result = scan({root, files: ['plugin/model.kt'], allowlist: []});
  assert.equal(result.hits, 8);
  assert.equal(result.errors.length, 8);
});

test('words that merely contain the letters are not a hit, but a suffixed derivative still is', t => {
  const root = fixture(t, {
    'plugin/code.kt': 'val mischief = 1\nval understaffed = 2\nval staffing = 3\n'
  });
  const result = scan({root, files: ['plugin/code.kt'], allowlist: []});
  assert.equal(result.hits, 1);
  assert.equal(result.errors.length, 1);
  assert.match(result.errors[0], /plugin\/code\.kt:3:.*staffing/);
});

test('camelCase parts are found in file paths too', t => {
  const root = fixture(t, {'plugin/windowsApiStaff.kt': 'val clean = true\n'});
  const result = scan({root, files: ['plugin/windowsApiStaff.kt'], allowlist: []});
  assert.equal(result.errors.length, 1);
  assert.match(result.errors[0], /^PATH plugin\/windowsApiStaff\.kt/);
});
