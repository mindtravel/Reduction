import assert from 'node:assert/strict';
import {readFileSync, readdirSync} from 'node:fs';
import path from 'node:path';
import test from 'node:test';
import {repositoryRoot} from '../../support/repository.cjs';

const repository = repositoryRoot(import.meta.url);
const roots = ['platform/windows', 'dev/checks/platform/windows'];
const ignoredSegments = new Set(['node_modules', 'build', '.git']);
const utf8Bom = Buffer.from([0xef, 0xbb, 0xbf]);

// Windows PowerShell 5.1 reads a BOM-less script in the ANSI code page. On a GBK machine the
// UTF-8 bytes of a Chinese literal then swallow the following quote and the whole file stops
// parsing. A script is therefore either pure ASCII or explicitly marked with a UTF-8 BOM.
export function scriptEncodingProblems(entries) {
  const problems = [];
  for (const {file, bytes} of entries) {
    const ascii = bytes.every(byte => byte < 0x80);
    const bom = bytes.length >= 3 && bytes.subarray(0, 3).equals(utf8Bom);
    if (!ascii && !bom) problems.push(file);
  }
  return problems;
}

function walk(directory) {
  return readdirSync(directory, {withFileTypes: true}).flatMap(entry => {
    if (ignoredSegments.has(entry.name)) return [];
    const full = path.join(directory, entry.name);
    if (entry.isDirectory()) return walk(full);
    return entry.isFile() && entry.name.endsWith('.ps1') ? [full] : [];
  });
}

function trackedScripts() {
  return roots.flatMap(root => walk(path.join(repository, root)))
    .map(file => ({file: path.relative(repository, file).replaceAll('\\', '/'), bytes: readFileSync(file)}));
}

test('Windows PowerShell scripts are pure ASCII or start with a UTF-8 BOM', () => {
  const entries = trackedScripts();
  assert.ok(entries.some(entry => entry.file === 'platform/windows/start-windows.ps1'),
    'the scan must include the installed launcher');
  assert.deepEqual(scriptEncodingProblems(entries), []);
});

test('a non-ASCII script without a BOM is rejected while ASCII and BOM scripts pass', () => {
  const ascii = Buffer.from("if ($detail -match 'already running') { throw $detail }\n");
  assert.deepEqual(scriptEncodingProblems([{file: 'ascii.ps1', bytes: ascii}]), []);

  const withBom = Buffer.concat([utf8Bom, Buffer.from("$title = '选择工作区文件夹'\n")]);
  assert.deepEqual(scriptEncodingProblems([{file: 'bom.ps1', bytes: withBom}]), []);

  // This is the launcher line that broke under GBK: UTF-8 Chinese bytes with no BOM.
  const oldLauncher = Buffer.from("if ($detail -match 'Reduction 已经在运行') { throw $detail }\n");
  assert.deepEqual(scriptEncodingProblems([{file: 'start-windows.ps1', bytes: oldLauncher}]), ['start-windows.ps1']);
});
