import assert from 'node:assert/strict';
import test from 'node:test';
import {evaluatePerformance} from './evaluator.mjs';

function scenario(size = 2) {
  const timing = value => ({unit:'ms', observationStatus:'observed', sampleCount:size,
    samples:Array(size).fill(value), evidence:{probeActive:true, stimulusCount:size}});
  return {id:'P5', producer:'browser', name:'isolated current observation', workload:{keys:size},
    correctness:{checks:[{name:'all key events observed', passed:true}]},
    metrics:{handlerMs:timing(1), forcedLayoutMs:timing(1)}};
}
const evaluate = current => evaluatePerformance({schema:2, cases:[current]});
const p5 = report => report.coverage.find(item => item.id === 'P5');

test('explicit successful statuses and an omitted optional status preserve valid observations', () => {
  assert.equal(p5(evaluate(scenario())).status, 'passed');
  for (const key of ['status', 'observationStatus', 'measurementStatus']) {
    for (const value of ['observed', 'measured']) {
      assert.equal(p5(evaluate({...scenario(), [key]:value})).status, 'passed', `${key}=${value}`);
    }
  }
});

for (const key of ['status', 'observationStatus']) {
  for (const value of [false, null, 0, '']) {
    test(`explicit invalid ${key}=${JSON.stringify(value)} cannot become an absent status`, () => {
      const current = {...scenario(), [key]:value};
      // Preserve a real JSON wire input, not a JavaScript-only object shape.
      const report = evaluate(JSON.parse(JSON.stringify(current)));
      assert.equal(p5(report).status, 'failed', 'Invalid current producer state must fail its own facet');
      assert.ok(report.rows.some(row => row.id === 'P5' && !['passed', 'observed'].includes(row.status)));
    });
  }
}

test('current and reference measurements share the same failed producer-state semantics', () => {
  for (const value of ['failed', 'unsupported']) {
    assert.equal(p5(evaluate({...scenario(), measurementStatus:value})).status, 'failed', value);
  }
});

test('valid large raw sample arrays are reduced without overflowing the function argument stack', () => {
  const report = evaluate(scenario(200000));
  for (const metric of ['handlerMs', 'forcedLayoutMs']) {
    const row = report.rows.find(row => row.id === 'P5' && row.metric === metric);
    assert.equal(row.status, 'passed', `${metric}: ${row.reason}`);
    assert.equal(row.actual, 1);
    assert.equal(row.sampleCount, 200000);
  }
});
