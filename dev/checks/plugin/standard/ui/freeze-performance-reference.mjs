import fs from 'node:fs/promises';
import path from 'node:path';
import os from 'node:os';
import {createHash} from 'node:crypto';
import {repositoryRoot} from '../../../support/repository.cjs';
import {collectWebAssets} from '../../../../build/assemble-web-assets.mjs';
import {skinAssets} from '../../../../build/build-skins.mjs';
import {documentCatalog} from '../../../../build/build-document-catalog.mjs';

const root = repositoryRoot(import.meta.url);
const args = process.argv.slice(2);
let output, library;
while (args.length) {
  const key = args.shift();
  if (!['--output', '--library'].includes(key) || !args.length || args[0].startsWith('--'))
    throw new Error('Usage: freeze-performance-reference.mjs --output <new-directory> [--library <compiled-lib-directory>]');
  if (key === '--output') output = path.resolve(args.shift());
  else library = path.resolve(args.shift());
}
if (!output) throw new Error('--output is required');
await fs.mkdir(output, {recursive:false}); // Never overwrite an existing baseline.
const sha = bytes => createHash('sha256').update(bytes).digest('hex');
const collected = await collectWebAssets({root});
const assets = new Map(collected.assets);
for (const [name, value] of Object.entries({...skinAssets(undefined, 'release'), ...documentCatalog()}))
  assets.set(name, Buffer.from(value));
const hashes = {};
for (const [name, bytes] of [...assets].sort(([a], [b]) => a < b ? -1 : a > b ? 1 : 0)) {
  const target = path.resolve(output, 'assets', name);
  if (!target.startsWith(path.join(output, 'assets') + path.sep)) throw new Error('Invalid asset path: ' + name);
  await fs.mkdir(path.dirname(target), {recursive:true});
  await fs.writeFile(target, bytes, {flag:'wx'});
  hashes[name] = sha(bytes);
}
const sourceInputHashes = {};
for (const name of [...collected.inputs].sort()) sourceInputHashes[name] = sha(await fs.readFile(path.join(root, name)));
const nativeJars = {};
if (library) {
  const dest = path.join(output, 'native', 'lib');
  await fs.mkdir(dest, {recursive:true});
  for (const entry of (await fs.readdir(library, {withFileTypes:true})).sort((a,b) => a.name < b.name ? -1 : a.name > b.name ? 1 : 0)) {
    if (!entry.name.endsWith('.jar')) continue;
    if (!entry.isFile()) throw new Error('Native baseline inputs must be regular files: ' + entry.name);
    const bytes = await fs.readFile(path.join(library, entry.name));
    await fs.writeFile(path.join(dest, entry.name), bytes, {flag:'wx'});
    nativeJars[entry.name] = sha(bytes);
  }
  if (!nativeJars['desktop.jar']) throw new Error('Missing desktop.jar in native baseline');
}
await fs.writeFile(path.join(output, 'package.json'), JSON.stringify({type:'module'}) + '\n', {flag:'wx'});
const metadata = {schema:1, hashAlgorithm:'sha256-json-code-unit-path-order-v1', kind:'frozen-current-before', createdAt:new Date().toISOString(),
  source:root, node:process.version, platform:process.platform, architecture:process.arch, cpu:os.cpus()[0]?.model,
  assetTreeSha256:sha(JSON.stringify(hashes)), assets:hashes, sourceInputHashes,
  native:library ? {sourceLibrary:library, directory:'native/lib', jars:nativeJars} : null};
const metadataText=JSON.stringify(metadata,null,2)+'\n';
await fs.writeFile(path.join(output, 'metadata.json'), metadataText, {flag:'wx'});
console.log(JSON.stringify({status:'frozen', reference:path.join(output, 'assets'), nativeLibrary:library ? path.join(output, 'native', 'lib') : null,
  assets:Object.keys(hashes).length, jars:Object.keys(nativeJars).length, assetTreeSha256:metadata.assetTreeSha256, metadataSha256:sha(metadataText)}));
