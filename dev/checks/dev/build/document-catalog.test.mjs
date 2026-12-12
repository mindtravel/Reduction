import assert from 'node:assert/strict';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import { documentCatalog } from '../../../build/build-document-catalog.mjs';

test('adding or removing a reader changes the catalog without editing its consumer', () => {
  const directory = mkdtempSync(join(tmpdir(), 'reduction-document-catalog-'));
  try {
    for (const name of ['source-reader.js', 'source-editor.js', 'source-storage.js']) {
      writeFileSync(join(directory, name), 'export default {};');
    }
    const catalog = () => Object.values(documentCatalog(directory))[0];
    const before = catalog();
    assert.match(before, /source-reader\.js/);
    assert.match(before, /source-editor\.js/);
    assert.doesNotMatch(before, /source-storage\.js/);
    const extra = join(directory, 'source-example-reader.js');
    writeFileSync(extra, 'export default {};');
    assert.match(catalog(), /source-example-reader\.js/);
    rmSync(extra);
    assert.equal(catalog(), before);
  } finally {
    rmSync(directory, { recursive: true, force: true });
  }
});
