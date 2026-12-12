import assert from 'node:assert/strict';
import {mkdtemp, readFile, rm, writeFile} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import path from 'node:path';
import test from 'node:test';
import {fileURLToPath} from 'node:url';
import {assembleWebAssets} from '../../../build/assemble-web-assets.mjs';

const root = path.resolve(fileURLToPath(new URL('../../../..', import.meta.url)));

test('a stale file from an earlier branch is cleared instead of failing the rebuild', async () => {
  const output = await mkdtemp(path.join(tmpdir(), 'reduction-web-stale-'));
  try {
    await assembleWebAssets(output, {root});
    await writeFile(path.join(output, 'js', 'removed-module.js'), 'stale\n');
    await assembleWebAssets(output, {root});
    await assert.rejects(readFile(path.join(output, 'js', 'removed-module.js')), {code:'ENOENT'});
  } finally {
    await rm(output, {recursive:true, force:true});
  }
});
