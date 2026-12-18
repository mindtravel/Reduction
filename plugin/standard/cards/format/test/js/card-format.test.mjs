import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import test from 'node:test';
import {validBlock} from '../../../../../../plugin/standard/cards/ui/multilingual-pdf/pdf-layout-blocks.js';

const cases = JSON.parse(await readFile(new URL(
  '../resources/com/mindtravel/reduction/plugin/standard/cards/format/card-format-cases.json', import.meta.url), 'utf8'));
assert.equal(cases.schema, 1);

test('bilingual layout cases match the card module definitions', () => {
  for (const row of cases.layout) assert.equal(validBlock(row.block), row.valid, row.id);
});
