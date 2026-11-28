import assert from 'node:assert/strict';
import {mkdtempSync, mkdirSync, writeFileSync, rmSync} from 'node:fs';
import {tmpdir} from 'node:os';
import path from 'node:path';
import {spawnSync} from 'node:child_process';
import {fileURLToPath, pathToFileURL} from 'node:url';
import test from 'node:test';
import {repositoryRoot} from './repository.cjs';

function fixture(t) {
  const temporary = mkdtempSync(path.join(tmpdir(), 'reduction-repository-'));
  t.after(() => rmSync(temporary, {recursive: true, force: true}));
  const root = path.join(temporary, 'frozen source 中文');
  const script = path.join(root, 'dev', 'checks', 'shared', 'web', 'sample.mjs');
  mkdirSync(path.dirname(script), {recursive: true});
  writeFileSync(script, '// synthetic source file');
  for (const marker of ['settings.gradle.kts', 'version.properties']) writeFileSync(path.join(root, marker), 'fixture');
  return {temporary, root, script};
}

test('frozen sources without .git resolve from CJS paths and encoded ESM URLs', t => {
  const {root, script} = fixture(t);
  assert.equal(repositoryRoot(script), root);
  assert.equal(repositoryRoot(pathToFileURL(script)), root);
  assert.equal(repositoryRoot(pathToFileURL(script).href), root);
  assert.equal(repositoryRoot(path.dirname(script)), root);
});

test('lookup uses both markers and ignores a nearer partial repository', t => {
  const {root, script} = fixture(t);
  writeFileSync(path.join(path.dirname(script), 'settings.gradle.kts'), 'unrelated nested build');
  assert.equal(repositoryRoot(script), root);
  mkdirSync(path.join(path.dirname(script), 'version.properties'));
  assert.equal(repositoryRoot(script), root, 'a directory named like a marker is not a version file');
});

test('a caller launched outside the checkout still resolves its own source', t => {
  const {temporary, root, script} = fixture(t);
  const helper = fileURLToPath(new URL('./repository.cjs', import.meta.url));
  const result = spawnSync(process.execPath, ['-e',
    'const {repositoryRoot}=require(process.argv[1]);process.stdout.write(repositoryRoot(process.argv[2]));', helper, script],
  {cwd: temporary, encoding: 'utf8', windowsHide: true});
  assert.equal(result.status, 0, result.stderr);
  assert.equal(result.stdout, root);
});

test('missing markers and cwd-relative inputs fail explicitly', t => {
  const {temporary} = fixture(t);
  assert.throws(() => repositoryRoot(path.join(temporary, 'outside.mjs')), /Cannot locate repository.*settings\.gradle\.kts and version\.properties/);
  assert.throws(() => repositoryRoot('dev/checks/sample.mjs'), /absolute file path or file: URL/);
  assert.throws(() => repositoryRoot(), /absolute file path or file: URL/);
  assert.throws(() => repositoryRoot(new URL('https://example.test/source.mjs')), /file: URL/);
});
