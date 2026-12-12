// Dependency-free component gate. Discover colocated tests so adding a new
// contract does not require remembering a second per-file CI inventory.
// Browser tests remain in the browser pipeline, which installs Chromium deps.
import {readdir} from 'node:fs/promises';

for (const directory of ['../support/', '../support/model/', '../support/performance/', '../support/desktop/']) {
  const base = new URL(directory, import.meta.url);
  const entries = await readdir(base, {withFileTypes:true});
  for (const entry of entries.sort((a, b) => a.name < b.name ? -1 : a.name > b.name ? 1 : 0)) {
    if (entry.isFile() && /\.test\.(mjs|cjs)$/.test(entry.name)) await import(new URL(entry.name, base));
  }
}
