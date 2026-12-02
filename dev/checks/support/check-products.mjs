// Keeps dev/release/config/products.json in step with what each host actually builds in.
import fs from 'node:fs';
import path from 'node:path';
import {fileURLToPath, pathToFileURL} from 'node:url';

const repository = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../..');

/** The plugins a host's build file ships, as "kind/id"; test-only dependencies do not count. */
export function builtPlugins(buildFile, libraries) {
  const found = new Set();
  const dependency = /^\s*(\w+)\s*\(\s*project\(":plugin:([a-z-]+)(?::([a-z0-9_-]+))?[^"]*"\)/;
  for (const line of buildFile.split('\n')) {
    const match = dependency.exec(line);
    if (!match || /test/i.test(match[1])) continue;
    const name = match[2] + '/' + (match[3] ?? match[2]);
    if (!libraries.includes(name)) found.add(name);
  }
  return found;
}

export function checkProducts(root = repository) {
  const manifest = JSON.parse(fs.readFileSync(path.join(root, 'dev/release/config/products.json'), 'utf8'));
  const errors = [];
  for (const [product, entry] of Object.entries(manifest.products)) {
    const declared = new Set(Object.entries(entry.plugins).flatMap(([kind, ids]) => ids.map(id => kind + '/' + id)));
    for (const name of declared) {
      const directory = name === 'skill/skill' ? 'plugin/skill' : 'plugin/' + name;
      if (!fs.existsSync(path.join(root, directory))) errors.push(product + ' lists ' + name + ', but ' + directory + ' does not exist');
    }
    const built = builtPlugins(fs.readFileSync(path.join(root, entry.build), 'utf8'), manifest.libraries);
    for (const name of built) if (!declared.has(name)) errors.push(product + ' builds in ' + name + ', which products.json does not list');
    for (const name of declared) if (!built.has(name)) errors.push(product + ' lists ' + name + ', which ' + entry.build + ' does not build in');
  }
  const skins = fs.readdirSync(path.join(root, 'plugin/skin'), {withFileTypes: true}).filter(row => row.isDirectory()).map(row => row.name).sort();
  if (JSON.stringify(skins) !== JSON.stringify([...manifest.skins].sort()))
    errors.push('skins on disk are ' + skins.join(', ') + '; products.json lists ' + manifest.skins.join(', '));
  return {ok: errors.length === 0, errors, products: Object.keys(manifest.products)};
}

if (process.argv[1] && pathToFileURL(process.argv[1]).href === import.meta.url) {
  const report = checkProducts();
  for (const error of report.errors) console.error('FAIL products: ' + error);
  if (!report.ok) process.exit(1);
  console.log('PASS products: ' + report.products.join(', ') + ' match their build files');
}
