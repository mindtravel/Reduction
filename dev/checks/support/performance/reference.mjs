import fs from 'node:fs/promises';
import {constants} from 'node:fs';
import path from 'node:path';
import {createHash} from 'node:crypto';

const SHA256 = /^[a-f0-9]{64}$/;
const sha = bytes => createHash('sha256').update(bytes).digest('hex');
const ordered = entries => Object.fromEntries([...entries].sort(([a], [b]) => a < b ? -1 : a > b ? 1 : 0));
const treeHash = hashes => sha(JSON.stringify(ordered(Object.entries(hashes))));
const sameStat = (a, b) => ['dev', 'ino', 'mode', 'size', 'mtimeNs', 'ctimeNs'].every(k => a[k] === b[k]);

function invalid(message) {
  const error = new Error('Invalid frozen performance reference: ' + message);
  error.code = 'PERFORMANCE_REFERENCE_INVALID';
  return error;
}
function absolute(directory) {
  if (typeof directory !== 'string' || !directory) throw invalid('directory is required');
  return path.resolve(directory);
}
function relativeName(name, jars = false) {
  if (!name || /[\\:\u0000-\u001f\u007f]/.test(name) || path.posix.isAbsolute(name) ||
      name.split('/').some(part => !part || part === '.' || part === '..') ||
      (jars && (name.includes('/') || !name.endsWith('.jar'))))
    throw invalid('unsafe manifest path: ' + JSON.stringify(name));
}
function manifest(value, label, jars = false) {
  if (!value || typeof value !== 'object' || Array.isArray(value)) throw invalid(label + ' manifest is required');
  for (const [name, digest] of Object.entries(value)) {
    relativeName(name, jars);
    if (typeof digest !== 'string' || !SHA256.test(digest)) throw invalid(label + ' invalid SHA-256: ' + name);
  }
  if (!Object.keys(value).length) throw invalid(label + ' manifest is empty');
  if (jars && !Object.hasOwn(value, 'desktop.jar')) throw invalid(label + ' requires desktop.jar');
  return ordered(Object.entries(value));
}
async function stat(file) {
  try {
    const value = await fs.lstat(file, {bigint:true});
    if (value.isSymbolicLink()) throw invalid('symbolic link: ' + file);
    return value;
  } catch (error) {
    if (error.code === 'ENOENT') throw invalid('missing path: ' + file);
    throw error;
  }
}
async function directories(directory) {
  const parent = path.dirname(directory);
  if (parent !== directory) await directories(parent);
  if (!(await stat(directory)).isDirectory()) throw invalid('not a directory: ' + directory);
}
function remember(seen, file, value) {
  const before = seen.get(file);
  if (before && !sameStat(before, value)) throw invalid('changed while reading: ' + file);
  seen.set(file, value);
}
async function readRegular(file, seen) {
  const before = await stat(file);
  if (!before.isFile()) throw invalid('not a regular file: ' + file);
  remember(seen, file, before);
  const handle = await fs.open(file, constants.O_RDONLY | (constants.O_NOFOLLOW || 0));
  try {
    if (!sameStat(before, await handle.stat({bigint:true}))) throw invalid('changed while opening: ' + file);
    const bytes = await handle.readFile();
    if (!sameStat(before, await handle.stat({bigint:true})) || !sameStat(before, await stat(file)))
      throw invalid('changed while reading: ' + file);
    return bytes;
  } finally { await handle.close(); }
}
async function verifyRead(seen, directory) {
  await directories(directory);
  for (const [file, before] of seen)
    if (!sameStat(before, await stat(file))) throw invalid('changed while reading: ' + file);
}
async function metadataAt(metadataPath, options, seen) {
  await directories(path.dirname(metadataPath));
  const bytes = await readRegular(metadataPath, seen), metadataSha256 = sha(bytes);
  const expected = options.expectedMetadataSha256;
  if (expected !== undefined && (typeof expected !== 'string' || !SHA256.test(expected)))
    throw invalid('expectedMetadataSha256 must be a lowercase SHA-256');
  if (expected !== undefined && expected !== metadataSha256) throw invalid('metadata SHA-256 mismatch: ' + metadataPath);
  let metadata;
  try { metadata = JSON.parse(bytes.toString('utf8')); }
  catch { throw invalid('metadata is not valid JSON: ' + metadataPath); }
  if (!metadata || typeof metadata !== 'object' || Array.isArray(metadata) || metadata.schema !== 1)
    throw invalid('unsupported metadata schema: ' + metadataPath);
  return {metadataPath, metadata, metadataSha256};
}
function differences(before, after) {
  const names = [...new Set([...Object.keys(before), ...Object.keys(after)])].sort();
  return {
    added:names.filter(name => !Object.hasOwn(before, name)),
    removed:names.filter(name => !Object.hasOwn(after, name)),
    modified:names.filter(name => Object.hasOwn(before, name) && Object.hasOwn(after, name) && before[name] !== after[name])
  };
}
function detail(changes) {
  return ['added', 'removed', 'modified'].filter(key => changes[key].length)
    .map(key => key + ': ' + changes[key].join(', ')).join('; ');
}
function verifyManifest(expected, actual, label) {
  const changes = differences(expected, actual);
  if (detail(changes)) throw invalid(label + ' differs from manifest (' + detail(changes) + ')');
}
async function assetFiles(directory, seen, prefix = '') {
  remember(seen, directory, await stat(directory));
  const files = [];
  for (const name of (await fs.readdir(directory)).sort()) {
    const relative = prefix + name;
    relativeName(relative);
    const file = path.join(directory, name), value = await stat(file);
    if (value.isDirectory()) files.push(...await assetFiles(file, seen, relative + '/'));
    else if (value.isFile()) files.push(relative);
    else throw invalid('not a regular file or directory: ' + file);
  }
  return files.sort();
}

/**
 * Verify ../metadata.json and its exact assets manifest before returning captured bytes.
 * sha256 identifies the raw metadata bytes; assetTreeSha256 identifies the sorted file hashes.
 * expectedMetadataSha256 optionally pins metadata to an independently retained identity.
 * A self-consistent archive without a pin proves manifest consistency, not external provenance.
 */
export async function readFrozenReference(directory, options = {}) {
  directory = absolute(directory);
  await directories(directory);
  const seen = new Map();
  const info = await metadataAt(path.join(path.dirname(directory), 'metadata.json'), options, seen);
  const expected = manifest(info.metadata.assets, 'assets');
  if (Object.hasOwn(info.metadata, 'assetTreeSha256') &&
      (typeof info.metadata.assetTreeSha256 !== 'string' || !SHA256.test(info.metadata.assetTreeSha256) ||
       info.metadata.assetTreeSha256 !== treeHash(expected)))
    throw invalid('assetTreeSha256 does not match the assets manifest');
  const files = await assetFiles(directory, seen), assets = new Map();
  for (const name of files) assets.set(name, await readRegular(path.join(directory, ...name.split('/')), seen));
  const hashes = ordered([...assets].map(([name, bytes]) => [name, sha(bytes)]));
  verifyManifest(expected, hashes, 'assets');
  await verifyRead(seen, directory);
  return {directory, ...info, sha256:info.metadataSha256, assetTreeSha256:treeHash(hashes), hashes, assets, frozen:true};
}
async function jarSnapshot(directory, seen) {
  await directories(directory);
  remember(seen, directory, await stat(directory));
  const pairs = [];
  for (const name of (await fs.readdir(directory)).sort()) {
    const file = path.join(directory, name), value = await stat(file);
    // Reject all direct symlinks, including names that are not on the classpath.
    if (!name.endsWith('.jar')) continue;
    relativeName(name, true);
    if (!value.isFile()) throw invalid('JAR is not a regular file: ' + file);
    pairs.push([name, sha(await readRegular(file, seen))]);
  }
  const hashes = ordered(pairs);
  if (!Object.hasOwn(hashes, 'desktop.jar')) throw invalid('JAR directory requires desktop.jar: ' + directory);
  await verifyRead(seen, directory);
  return {directory, hashes, sha256:treeHash(hashes)};
}

/** Snapshot only direct, regular *.jar classpath entries; this alone does not claim frozen provenance. */
export async function snapshotJarDirectory(directory) {
  return jarSnapshot(absolute(directory), new Map());
}

/**
 * Verify ../../metadata.json.native for the freezer's native/lib layout.
 * sha256 is the JAR tree hash, compatible with snapshotJarDirectory; metadataSha256 pins the archive.
 */
export async function readFrozenNativeReference(library, options = {}) {
  const directory = absolute(library), seen = new Map();
  const archive = path.dirname(path.dirname(directory));
  const info = await metadataAt(path.join(archive, 'metadata.json'), options, seen);
  if (info.metadata.native?.directory !== 'native/lib' || path.join(archive, 'native', 'lib') !== directory)
    throw invalid('native.directory must identify the supplied native/lib directory');
  const expected = manifest(info.metadata.native.jars, 'native.jars', true);
  const snapshot = await jarSnapshot(directory, seen);
  verifyManifest(expected, snapshot.hashes, 'native.jars');
  await verifyRead(seen, directory);
  return {...snapshot, ...info, frozen:true};
}

/** Throw with specific added/removed/modified paths and identities; return true when unchanged. */
export function assertSameSnapshot(before, after, label = 'performance reference') {
  for (const value of [before, after]) {
    if (!value || typeof value.directory !== 'string' || !value.directory ||
        typeof value.sha256 !== 'string' || !SHA256.test(value.sha256))
      throw invalid(label + ': malformed snapshot');
    manifest(value.hashes, label + ' snapshot');
  }
  const changes = differences(before.hashes, after.hashes), identities = [];
  if (before.directory !== after.directory) identities.push('directory: ' + before.directory + ' -> ' + after.directory);
  if (before.sha256 !== after.sha256) identities.push('sha256: ' + before.sha256 + ' -> ' + after.sha256);
  if (before.metadataSha256 !== undefined && after.metadataSha256 !== undefined &&
      before.metadataSha256 !== after.metadataSha256)
    identities.push('metadataSha256: ' + before.metadataSha256 + ' -> ' + after.metadataSha256);
  if (detail(changes) || identities.length) {
    const error = new Error(label + ' drift: ' + [detail(changes), ...identities].filter(Boolean).join('; '));
    error.code = 'PERFORMANCE_REFERENCE_DRIFT';
    error.changes = {...changes, identities};
    throw error;
  }
  return true;
}
