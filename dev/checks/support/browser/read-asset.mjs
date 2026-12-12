import { readFile } from 'node:fs';
import { relative, sep } from 'node:path';
import { skinAssets } from '../../../build/build-skins.mjs';
import { documentCatalog } from '../../../build/build-document-catalog.mjs';

const generated = { ...skinAssets(), ...documentCatalog() };

export function readAsset(root, file, done) {
  const key = relative(root, file).split(sep).join('/');
  if (Object.hasOwn(generated, key)) done(null, generated[key]);
  else readFile(file, done);
}
