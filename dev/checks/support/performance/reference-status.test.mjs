import assert from 'node:assert/strict';
import test from 'node:test';
import {evaluatePerformance} from './evaluator.mjs';

const timing = ms => ({unit:'ms', observationStatus:'observed', sampleCount:2, samples:[ms, ms],
  evidence:{probeActive:true, stimulusCount:2}});
function comparisonInput(id = 'P10') {
  const scenario = ms => ({id, producer:'browser', name:'isolated comparison', workload:{messages:20},
    correctness:{checks:[{name:'input was ready', passed:true}]},
    metrics:id === 'P10' ? {readyInputMs:timing(ms)} : {handlerMs:timing(ms), forcedLayoutMs:timing(1)}});
  return {schema:2, cases:[scenario(1)], referenceCases:[scenario(2)],
    reference:{frozen:true, sha256:'a'.repeat(64), verifiedSha256:'a'.repeat(64)}};
}
const row = (report, metric) => report.rows.find(row => row.metric === metric);

test('a valid frozen P10 reference passes its facet; an actually slower current measurement fails it', () => {
  const input = comparisonInput();
  assert.equal(evaluatePerformance(input).coverage.find(item => item.id === 'P10').status, 'passed');
  input.cases[0].metrics.readyInputMs = timing(3);
  assert.equal(row(evaluatePerformance(input), 'readyInputMs').status, 'failed');
});

for (const [field, value] of [
  ['status', 'failed'], ['observationStatus', 'unsupported'], ['measurementStatus', 'failed'],
]) test(`P10 rejects a frozen reference marked ${field}=${value} despite surviving timing samples`, () => {
  const input = comparisonInput();
  input.referenceCases[0][field] = value;
  const report = evaluatePerformance(input);
  // Assert the relevant facet, not the whole deliberately partial suite, which
  // already fails unrelated coverage requirements.
  assert.equal(report.coverage.find(item => item.id === 'P10').status, 'failed');
  assert.notEqual(row(report, 'readyInputMs').status, 'passed');
});

for (const [field, value] of [['status', 'failed'], ['observationStatus', 'unsupported']]) {
  test(`optional reference marked ${field}=${value} cannot masquerade as improvement`, () => {
    const input = comparisonInput('P5');
    input.referenceCases[0][field] = value;
    const result = row(evaluatePerformance(input), 'handlerMs');
    assert.equal(result.status, 'passed', 'Invalid optional references must not invalidate a valid hard budget');
    assert.equal(result.reference, null, 'Failed producer output is not a valid historical measurement');
    assert.equal(typeof result.referenceReason, 'string');
    assert.ok(result.referenceReason.length > 0);
  });
}

test('reference matching ignores object key order but rejects ambiguous matching measurements', () => {
  const input = comparisonInput();
  input.cases[0].workload = {messages:20, viewport:{width:800, height:600}};
  input.referenceCases[0].workload = {viewport:{height:600, width:800}, messages:20};
  assert.equal(row(evaluatePerformance(input), 'readyInputMs').status, 'passed');
  input.referenceCases.push(structuredClone(input.referenceCases[0]));
  assert.notEqual(row(evaluatePerformance(input), 'readyInputMs').status, 'passed');
});
