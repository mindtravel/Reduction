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

test('a file on the ledger may not grow', t => {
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

test('a shorter file that is still over the limit passes and asks for a lower number', t => {
  const report = checkLineBudget(fixture(t, {allowed: {'src/long.js': 12}}, {'src/long.js': 11}));
  assert.equal(report.ok, true, report.errors.join('\n'));
  assert.match(report.hints.join('\n'), /src\/long\.js: 11 lines, down from 12; lower its ledger entry to 11/);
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
