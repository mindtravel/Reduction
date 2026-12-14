import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import test from 'node:test';
import {validateSlideDeck} from '../../../../../../plugin/standard/cards/ui/slide-format.js';
import {validBlock} from '../../../../../../plugin/standard/cards/ui/multilingual-pdf/pdf-layout-blocks.js';

const cases = JSON.parse(await readFile(new URL(
  '../resources/com/mindtravel/reduction/plugin/standard/cards/format/card-format-cases.json', import.meta.url), 'utf8'));
assert.equal(cases.schema, 1);

test('slide and bilingual layout cases match the card module definitions', () => {
  for (const row of cases.slides) assert.equal(validateSlideDeck(row.html), row.valid, row.id);
  for (const row of cases.layout) assert.equal(validBlock(row.block), row.valid, row.id);
});
