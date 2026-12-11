// Refresh the recorded sha256 values after a deliberate wording change.
// Run from anywhere: node dev/build/prompts/update-model-text-catalog.mjs
import { createHash } from 'node:crypto';
import { readFileSync, writeFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '../../..');
const catalogDirectory = join(root, 'runtime/api/resources/prompts/catalog');
const manifestPath = join(catalogDirectory, 'catalog.json');
const manifest = JSON.parse(readFileSync(manifestPath, 'utf8'));

for (const entry of manifest.entries) {
  const body = readFileSync(join(catalogDirectory, entry.file), 'utf8');
  entry.sha256 = createHash('sha256').update(body).digest('hex');
}
writeFileSync(manifestPath, JSON.stringify(manifest, null, 2) + '\n');
console.log('Updated ' + manifest.entries.length + ' model text hashes.');
