import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import path from 'node:path';
import os from 'node:os';
import {createHash} from 'node:crypto';
import {readFrozenReference, snapshotJarDirectory, readFrozenNativeReference, assertSameSnapshot} from './reference.mjs';

const sha = bytes => createHash('sha256').update(bytes).digest('hex');
const sorted = object => Object.fromEntries(Object.entries(object).sort(([a], [b]) => a < b ? -1 : a > b ? 1 : 0));
const hashTree = object => sha(JSON.stringify(sorted(object)));
async function fixture(t) {
  const temporary = await fs.realpath(os.tmpdir());
  const root = await fs.mkdtemp(path.join(temporary, 'performance-reference-test-'));
  t.after(async () => {
    assert.equal(path.dirname(root), temporary);
    assert(path.basename(root).startsWith('performance-reference-test-'));
    await fs.rm(root, {recursive:true, force:true});
  });
  const directory = path.join(root, 'assets'), library = path.join(root, 'native', 'lib');
  await fs.mkdir(directory);
  await fs.mkdir(library, {recursive:true});
  const files = {'Z.js':'Z', 'a.js':'a', 'nested/b.js':'b', '\u00e4.js':'unicode'};
  for (const [name, bytes] of Object.entries(files)) {
    await fs.mkdir(path.dirname(path.join(directory, name)), {recursive:true});
    await fs.writeFile(path.join(directory, name), bytes);
  }
  const jars = {'desktop.jar':'desktop fixture bytes', 'Z.jar':'Z', 'a.jar':'a'};
  for (const [name, bytes] of Object.entries(jars)) await fs.writeFile(path.join(library, name), bytes);
  const hashes = sorted(Object.fromEntries(Object.entries(files).map(([name, bytes]) => [name, sha(bytes)])));
  const jarHashes = sorted(Object.fromEntries(Object.entries(jars).map(([name, bytes]) => [name, sha(bytes)])));
  const metadata = {schema:1, assets:{...hashes}, assetTreeSha256:hashTree(hashes), native:{directory:'native/lib', jars:{...jarHashes}}};
  const metadataPath = path.join(root, 'metadata.json');
  const save = async () => fs.writeFile(metadataPath, JSON.stringify(metadata, null, 2) + '\n');
  await save();
  return {root, directory, library, files, hashes, jars, jarHashes, metadata, metadataPath, save};
}
const fails = (fn, pattern) => assert.rejects(fn, error => {
  assert.equal(error.code, 'PERFORMANCE_REFERENCE_INVALID');
  assert.match(error.message, pattern);
  return true;
});

test('browser reference verifies exact bytes and raw metadata identity in code-unit path order', async t => {
  const f = await fixture(t), metadataSha256 = sha(await fs.readFile(f.metadataPath));
  const result = await readFrozenReference(f.directory, {expectedMetadataSha256:metadataSha256});
  assert.equal(result.directory, f.directory);
  assert.equal(result.metadataPath, f.metadataPath);
  assert.deepEqual(result.metadata, f.metadata);
  assert.equal(result.metadataSha256, metadataSha256);
  assert.equal(result.sha256, metadataSha256);
  assert.equal(result.assetTreeSha256, hashTree(f.hashes));
  assert.deepEqual(result.hashes, f.hashes);
  assert.deepEqual([...result.assets.keys()], ['Z.js', 'a.js', 'nested/b.js', '\u00e4.js']);
  for (const [name, bytes] of result.assets) assert.equal(bytes.toString(), f.files[name]);
  assert.equal(result.frozen, true);
  assert.equal(assertSameSnapshot(result, await readFrozenReference(f.directory)), true);
});
test('manifest may be unsorted but its tree digest is canonical code-unit ordering', async t => {
  const f = await fixture(t);
  f.metadata.assets = Object.fromEntries(Object.entries(f.hashes).reverse());
  await f.save();
  assert.deepEqual((await readFrozenReference(f.directory)).hashes, f.hashes);
});
test('a complete assets manifest is sufficient when metadata omits the optional tree summary', async t => {
  const f = await fixture(t);
  delete f.metadata.assetTreeSha256; await f.save();
  const result = await readFrozenReference(f.directory);
  assert.equal(result.assetTreeSha256, hashTree(f.hashes));
  await fs.writeFile(path.join(f.directory, 'a.js'), 'x');
  await fails(() => readFrozenReference(f.directory), /modified: a.js/);
});
test('missing metadata is rejected rather than deriving a new frozen baseline', async t => {
  const f = await fixture(t);
  await fs.unlink(f.metadataPath);
  await fails(() => readFrozenReference(f.directory), /missing path.*metadata.json/);
});
for (const value of [undefined, null, [], {}]) test('missing/invalid assets manifest: ' + JSON.stringify(value), async t => {
  const f = await fixture(t);
  f.metadata.assets = value;
  await f.save();
  await fails(() => readFrozenReference(f.directory), /assets manifest/);
});
test('invalid JSON and unsupported metadata schema fail', async t => {
  const f = await fixture(t);
  await fs.writeFile(f.metadataPath, '{broken');
  await fails(() => readFrozenReference(f.directory), /valid JSON/);
  f.metadata.schema = 2; await f.save();
  await fails(() => readFrozenReference(f.directory), /schema/);
});
test('expected metadata SHA catches metadata-only changes and coordinated re-freezing', async t => {
  const f = await fixture(t), expectedMetadataSha256 = sha(await fs.readFile(f.metadataPath));
  f.metadata.extra = 'changed';
  await f.save();
  await fails(() => readFrozenReference(f.directory, {expectedMetadataSha256}), /metadata SHA-256 mismatch/);
  await fs.writeFile(path.join(f.directory, 'a.js'), 'tampered');
  f.metadata.assets['a.js'] = sha('tampered');
  f.metadata.assetTreeSha256 = hashTree(f.metadata.assets);
  await f.save();
  await fails(() => readFrozenReference(f.directory, {expectedMetadataSha256}), /metadata SHA-256 mismatch/);
  // No external pin asserts only archive consistency, never historical provenance.
  assert.equal((await readFrozenReference(f.directory)).frozen, true);
});
test('invalid expected digest and manifest/tree digests are rejected', async t => {
  const f = await fixture(t);
  for (const expectedMetadataSha256 of ['', 'X'.repeat(64), null, 0])
    await fails(() => readFrozenReference(f.directory, {expectedMetadataSha256}), /expectedMetadataSha256/);
  f.metadata.assets['a.js'] = 'not a hash'; await f.save();
  await fails(() => readFrozenReference(f.directory), /invalid SHA-256.*a.js/);
  f.metadata.assets['a.js'] = f.hashes['a.js'];
  f.metadata.assetTreeSha256 = '0'.repeat(64); await f.save();
  await fails(() => readFrozenReference(f.directory), /assetTreeSha256/);
});
for (const name of ['../outside.js', '/absolute.js', 'a//b.js', './a.js', 'a/../b.js', 'C:/x.js', 'a\\b.js', 'a\u0000b.js'])
  test('unsafe manifest path rejected: ' + JSON.stringify(name), async t => {
    const f = await fixture(t);
    f.metadata.assets[name] = sha('x'); f.metadata.assetTreeSha256 = hashTree(f.metadata.assets); await f.save();
    await fails(() => readFrozenReference(f.directory), /unsafe manifest path/);
  });
for (const change of ['modified', 'added', 'removed']) test('browser exact file set rejects ' + change, async t => {
  const f = await fixture(t), target = path.join(f.directory, 'a.js');
  if (change === 'modified') await fs.writeFile(target, 'x'); // Same length as original.
  if (change === 'added') await fs.writeFile(path.join(f.directory, 'new.js'), 'new');
  if (change === 'removed') await fs.unlink(target);
  await fails(() => readFrozenReference(f.directory), new RegExp(change + ': ' + (change === 'added' ? 'new.js' : 'a.js')));
});
for (const kind of ['file', 'directory', 'metadata', 'root']) test('browser rejects ' + kind + ' symbolic links', async t => {
  const f = await fixture(t);
  let directory = f.directory;
  if (kind === 'file') {
    const file = path.join(f.directory, 'a.js');
    await fs.unlink(file); await fs.symlink(path.join(f.directory, 'Z.js'), file);
  }
  if (kind === 'directory') await fs.symlink(path.join(f.directory, 'nested'), path.join(f.directory, 'alias'), 'dir');
  if (kind === 'metadata') {
    const saved = path.join(f.root, 'saved-metadata.json');
    await fs.rename(f.metadataPath, saved); await fs.symlink(saved, f.metadataPath);
  }
  if (kind === 'root') {
    directory = path.join(f.root, 'alias-assets'); await fs.symlink(f.directory, directory, 'dir');
  }
  await fails(() => readFrozenReference(directory), /symbolic link/);
});
test('JAR snapshot reads direct regular jars and ignores unrelated regular files', async t => {
  const f = await fixture(t);
  await fs.writeFile(path.join(f.library, 'ignored.txt'), 'not a JAR');
  await fs.mkdir(path.join(f.library, 'ignored-dir'));
  await fs.writeFile(path.join(f.library, 'ignored-dir', 'nested.jar'), 'not on wildcard classpath');
  const result = await snapshotJarDirectory(f.library);
  assert.deepEqual(result, {directory:f.library, hashes:f.jarHashes, sha256:hashTree(f.jarHashes)});
  assert.equal(result.frozen, undefined);
  await fs.writeFile(path.join(f.library, 'ignored.txt'), 'changed non-JAR');
  assert.equal(assertSameSnapshot(result, await snapshotJarDirectory(f.library)), true);
});
test('JAR snapshot requires desktop.jar', async t => {
  const f = await fixture(t);
  await fs.unlink(path.join(f.library, 'desktop.jar'));
  await fails(() => snapshotJarDirectory(f.library), /requires desktop.jar/);
});
for (const kind of ['jar-link', 'unrelated-link', 'jar-directory']) test('JAR directory rejects ' + kind, async t => {
  const f = await fixture(t);
  if (kind === 'jar-directory') await fs.mkdir(path.join(f.library, 'directory.jar'));
  else await fs.symlink(path.join(f.library, 'desktop.jar'), path.join(f.library, kind === 'jar-link' ? 'alias.jar' : 'alias.txt'));
  await fails(() => snapshotJarDirectory(f.library), /symbolic link|not a regular file/);
});
test('native frozen reference validates manifest and is comparable to plain JAR snapshots', async t => {
  const f = await fixture(t), expectedMetadataSha256 = sha(await fs.readFile(f.metadataPath));
  const result = await readFrozenNativeReference(f.library, {expectedMetadataSha256});
  assert.deepEqual(result.hashes, f.jarHashes);
  assert.equal(result.sha256, hashTree(f.jarHashes));
  assert.equal(result.metadataSha256, expectedMetadataSha256);
  assert.equal(result.metadataPath, f.metadataPath);
  assert.equal(result.frozen, true);
  assert.equal(assertSameSnapshot(result, await snapshotJarDirectory(f.library), 'native'), true);
});
test('native metadata pin and layout are mandatory when supplied', async t => {
  const f = await fixture(t);
  await fails(() => readFrozenNativeReference(f.library, {expectedMetadataSha256:'0'.repeat(64)}), /metadata SHA-256 mismatch/);
  f.metadata.native.directory = '../native/lib'; await f.save();
  await fails(() => readFrozenNativeReference(f.library), /native.directory/);
  f.metadata.native = null; await f.save();
  await fails(() => readFrozenNativeReference(f.library), /native.directory/);
});
for (const change of ['modified', 'added', 'removed']) test('native manifest rejects JAR ' + change, async t => {
  const f = await fixture(t);
  if (change === 'modified') await fs.writeFile(path.join(f.library, 'a.jar'), 'x');
  if (change === 'added') await fs.writeFile(path.join(f.library, 'new.jar'), 'new');
  if (change === 'removed') await fs.unlink(path.join(f.library, 'a.jar'));
  await fails(() => readFrozenNativeReference(f.library), new RegExp(change + ': ' + (change === 'added' ? 'new.jar' : 'a.jar')));
});
test('native manifest cannot be missing, empty, or declare non-JAR or nested paths', async t => {
  const f = await fixture(t);
  for (const jars of [undefined, {}, {'a.jar':sha('a')}, {...f.jarHashes,'nested/x.jar':sha('x')}, {...f.jarHashes,'x.txt':sha('x')}]) {
    f.metadata.native.jars = jars; await f.save();
    await fails(() => readFrozenNativeReference(f.library), /manifest|desktop.jar|unsafe manifest path/);
  }
});
test('snapshot drift reports each added, removed, and modified file', async t => {
  const f = await fixture(t), before = await snapshotJarDirectory(f.library);
  await fs.writeFile(path.join(f.library, 'a.jar'), 'changed');
  await fs.unlink(path.join(f.library, 'Z.jar'));
  await fs.writeFile(path.join(f.library, 'new.jar'), 'new');
  const after = await snapshotJarDirectory(f.library);
  assert.throws(() => assertSameSnapshot(before, after, 'native lifecycle'), error => {
    assert.equal(error.code, 'PERFORMANCE_REFERENCE_DRIFT');
    assert.match(error.message, /native lifecycle drift/);
    assert.match(error.message, /added: new.jar/);
    assert.match(error.message, /removed: Z.jar/);
    assert.match(error.message, /modified: a.jar/);
    assert.deepEqual(error.changes.added, ['new.jar']);
    assert.deepEqual(error.changes.removed, ['Z.jar']);
    assert.deepEqual(error.changes.modified, ['a.jar']);
    return true;
  });
});
test('snapshot equality checks metadata and directory identities as well as files', async t => {
  const f = await fixture(t), before = await readFrozenReference(f.directory);
  f.metadata.note = 'metadata drift'; await f.save();
  const after = await readFrozenReference(f.directory);
  assert.throws(() => assertSameSnapshot(before, after, 'browser'), /metadataSha256/);
  assert.throws(() => assertSameSnapshot(before, {...before, directory:f.root}), /directory:/);
  assert.throws(() => assertSameSnapshot({}, {}), /malformed snapshot/);
});
