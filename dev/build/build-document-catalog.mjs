import { mkdirSync, readdirSync, writeFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const source = fileURLToPath(new URL('../../plugin/standard/cards/ui/', import.meta.url));
const asset = 'js/features/cards/document-catalog.js';
export const isDocumentHandler = name => /^source-(?:[a-z-]+-)?(?:reader|editor)\.js$/.test(name);

export function documentCatalog(directory = source) {
  const files = readdirSync(directory, { withFileTypes: true })
    .filter(entry => entry.isFile() && isDocumentHandler(entry.name))
    .map(entry => entry.name).sort();
  const imports = files.map((file, index) => `import handler${index} from './${file}';`);
  const handlers = files.map((_, index) => 'handler' + index);
  return { [asset]: [...imports, '', 'export default [' + handlers.join(', ') + '];', ''].join('\n') };
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const output = process.argv[2];
  if (!output) throw new Error('Usage: node dev/build/build-document-catalog.mjs <output directory>');
  const target = join(output, asset);
  mkdirSync(dirname(target), { recursive: true });
  writeFileSync(target, documentCatalog()[asset]);
}
