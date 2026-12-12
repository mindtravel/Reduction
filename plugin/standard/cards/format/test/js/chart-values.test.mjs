import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import test from 'node:test';

const module = await readFile(new URL('../../../../../../build/generated/webAssets/plugins/card/chart-table.js', import.meta.url));
const {chartData} = await import('data:text/javascript;base64,' + module.toString('base64'));
const cases = JSON.parse(await readFile(new URL('../resources/com/mindtravel/reduction/plugin/standard/cards/format/chart-values.json', import.meta.url), 'utf8'));

test('large numeric series keep their peak and total without exceeding the argument stack', () => {
  const rows = Array(180_000).fill(['station', '2']);
  rows[rows.length - 1] = ['peak', '9'];
  const {values, sum, max} = chartData('bar', rows);
  assert.equal(values.length, rows.length);
  assert.equal(sum, rows.length * 2 + 7);
  assert.equal(max, 9);
});

for (const {name, values, valid} of cases) {
  test(name, () => {
    const rows = values.map(value => ['fixture', value]);
    for (const view of ['share', 'bar']) assert.equal(chartData(view, rows) !== null, valid);
  });
}
