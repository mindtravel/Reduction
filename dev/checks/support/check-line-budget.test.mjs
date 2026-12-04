import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import {checkLineBudget} from './check-line-budget.mjs';

function fixture(t, config = {}, files = {}) {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'line-budget-'));
  t.after(() => fs.rmSync(root, {recursive: true, force: true}));
  const put = (name, text) => {
    const file = path.join(root, name);
    fs.mkdirSync(path.dirname(file), {recursive: true});
    fs.writeFileSync(file, text);
  };
  put('dev/checks/support/line-budget.json', JSON.stringify({limit: 10, scopes: ['**/*.js'], exclude: [], allowed: {}, ...config}));
  for (const [name, lines] of Object.entries(files)) put(name, 'x\n'.repeat(lines));
  return root;
}

test('a new file over the limit is rejected', t => {
  const report = checkLineBudget(fixture(t, {}, {'src/long.js': 11}));
  assert.equal(report.ok, false);
  assert.match(report.errors.join('\n'), /src\/long\.js: 11 lines exceeds the 10-line limit/);
});

test('a number ledger entry is still read as its maximum and may not grow', t => {
  const report = checkLineBudget(fixture(t, {allowed: {'src/long.js': 11}}, {'src/long.js': 12}));
  assert.equal(report.ok, false);
  assert.match(report.errors.join('\n'), /src\/long\.js: 12 lines, ledger allows 11; files on the ledger may only get shorter/);
});

test('a file that dropped within the limit must leave the ledger', t => {
  const report = checkLineBudget(fixture(t, {allowed: {'src/long.js': 11}}, {'src/long.js': 10}));
  assert.equal(report.ok, false);
  assert.match(report.errors.join('\n'), /src\/long\.js: 10 lines is within the 10-line limit; remove its ledger entry/);
});

test('a ledger entry whose file disappeared must be removed', t => {
  const report = checkLineBudget(fixture(t, {allowed: {'src/gone.js': 11}}));
  assert.equal(report.ok, false);
  assert.match(report.errors.join('\n'), /src\/gone\.js: ledger entry has no managed file; remove it/);
});

test('a shrunken file below its maximum must lower the ledger in the same change', t => {
  const report = checkLineBudget(fixture(t, {
    allowed: {'src/long.js': {max: 12, target: 8, deadline: '2999-01-01'}},
  }, {'src/long.js': 11}));
  assert.equal(report.ok, false);
  assert.match(report.errors.join('\n'), /src\/long\.js: 11 lines, down from 12; lower its ledger max to 11/);
});

test('an object ledger entry may not grow past its maximum', t => {
  const report = checkLineBudget(fixture(t, {
    allowed: {'src/long.js': {max: 11, target: 8, deadline: '2999-01-01'}},
  }, {'src/long.js': 12}));
  assert.equal(report.ok, false);
  assert.match(report.errors.join('\n'), /src\/long\.js: 12 lines, ledger allows 11; files on the ledger may only get shorter/);
});

test('exceeding the target before the deadline is a hint with the remaining days', t => {
  const report = checkLineBudget(fixture(t, {
    allowed: {'src/long.js': {max: 11, target: 8, deadline: '2999-01-01'}},
  }, {'src/long.js': 11}));
  assert.equal(report.ok, true, report.errors.join('\n'));
  assert.match(report.hints.join('\n'), /src\/long\.js: 11 lines is above its 8-line target with \d+ days remaining until 2999-01-01/);
});

test('reaching the target before the deadline asks for a lower maximum and target', t => {
  const report = checkLineBudget(fixture(t, {
    allowed: {'src/long.js': {max: 11, target: 11, deadline: '2999-01-01'}},
  }, {'src/long.js': 11}));
  assert.equal(report.ok, true, report.errors.join('\n'));
  assert.match(report.hints.join('\n'), /src\/long\.js: 11 lines is at or below its 11-line target; lower its ledger max and target/);
});

test('missing the target after the deadline is an error', t => {
  const report = checkLineBudget(fixture(t, {
    allowed: {'src/long.js': {max: 11, target: 8, deadline: '2000-01-01'}},
  }, {'src/long.js': 11}));
  assert.equal(report.ok, false);
  assert.match(report.errors.join('\n'), /src\/long\.js: 11 lines exceeds its 8-line target after the 2000-01-01 deadline/);
});

test('the total ceiling may not be exceeded by the ledger maximums', t => {
  const report = checkLineBudget(fixture(t, {
    total: 23,
    allowed: {'src/one.js': 12, 'src/two.js': 12},
  }, {'src/one.js': 12, 'src/two.js': 12}));
  assert.equal(report.ok, false);
  assert.match(report.errors.join('\n'), /ledger max total 24 lines exceeds the total ceiling 23/);
});

test('the total ceiling must be lowered when ledger maximums shrink', t => {
  const report = checkLineBudget(fixture(t, {
    total: 25,
    allowed: {'src/one.js': 12, 'src/two.js': 12},
  }, {'src/one.js': 12, 'src/two.js': 12}));
  assert.equal(report.ok, false);
  assert.match(report.errors.join('\n'), /total ceiling 25 is above the ledger max total 24; lower it to 24/);
});

test('a total ceiling that matches the ledger maximums passes', t => {
  const report = checkLineBudget(fixture(t, {
    total: 24,
    allowed: {'src/one.js': 12, 'src/two.js': 12},
  }, {'src/one.js': 12, 'src/two.js': 12}));
  assert.equal(report.ok, true, report.errors.join('\n'));
  assert.equal(report.ledgerMaxTotal, 24);
});

test('third-party, generated, output and minified files are excluded', t => {
  const exclude = ['**/vendor/**', '**/build/**', '**/node_modules/**', '**/*.min.js', '**/settings-template.js', 'generated/parser.js'];
  const report = checkLineBudget(fixture(t, {exclude}, {
    'vendor/lib.js': 20,
    'src/build/out.js': 20,
    'src/node_modules/pkg/index.js': 20,
    'src/bundle.min.js': 20,
    'src/settings-template.js': 20,
    'generated/parser.js': 20,
    'src/short.js': 5,
  }));
  assert.equal(report.ok, true, report.errors.join('\n'));
  assert.equal(report.files, 1);
  assert.equal(report.ledger, 0);
});
