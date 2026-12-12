import {isDeepStrictEqual} from 'node:util';

// Replay each trace on a fresh fixture. Two paths to the same reference state can
// leave different resources, pending promises or event handlers in the application.
export function* reachableTraces({initial, actions, step, maxDepth}) {
  if (!Number.isSafeInteger(maxDepth) || maxDepth < 0) {
    throw new RangeError('maxDepth must be a non-negative safe integer');
  }
  let frontier = [{trace: [], state: initial}];
  for (let depth = 0; depth <= maxDepth && frontier.length; depth++) {
    const next = [];
    for (const entry of frontier) {
      yield entry;
      if (depth === maxDepth) continue;
      for (const action of actions(entry.state)) {
        next.push({trace: [...entry.trace, action], state: step(entry.state, action)});
      }
    }
    frontier = next;
  }
}

// replay(trace) drives the implementation. observe(state) independently describes
// the expected public evidence. Adapter errors propagate as test errors.
export async function compareTraces(model, {replay, observe}) {
  let checked = 0;
  const failures = [];
  for (const {trace, state} of reachableTraces(model)) {
    const expected = observe(state);
    const actual = await replay(trace);
    checked++;
    if (!isDeepStrictEqual(actual, expected)) failures.push({trace, expected, actual});
  }
  return {checked, failures};
}
