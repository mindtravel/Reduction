import assert from 'node:assert/strict';
import {test} from 'node:test';
import {compareTraces} from './ui-contract-traces.mjs';

test('the checker catches a history-dependent fault even when two paths reach the same model state', async () => {
  const model = {
    initial: false,
    actions: () => ['open', 'close'],
    step: (_, action) => action === 'open',
    maxDepth: 2,
  };
  // Fault injection: a redundant close prevents the next open.
  const replay = async trace => {
    if (trace.join('/') === 'close/open') return false;
    return trace.at(-1) === 'open';
  };
  const {checked, failures} = await compareTraces(model, {replay, observe: visible => visible});
  assert.equal(checked, 7);
  assert.deepEqual(failures, [{trace: ['close', 'open'], expected: true, actual: false}]);
});
