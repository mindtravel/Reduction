import assert from 'node:assert/strict';
import test from 'node:test';
import {defineMachine} from './model.mjs';

// Independent oracle: enumerate bounded walks, not the checker's graph algorithms.
// For n states, a shortest route plus one detour cycle needs at most 2n edges.
function walks(edges, from, to, budget, trail = [from]) {
  if (from === to) return [trail]; // First arrival ends a walk.
  if (!budget) return [];
  const found = [];
  for (const edge of edges.filter(edge => edge.from === from)) {
    found.push(...walks(edges, edge.to, to, budget - 1, [...trail, edge.to]));
    if (found.length > 1) return found.slice(0, 2);
  }
  return found;
}

test('all 512 directed three-state graphs agree with bounded walks, including cycles and self-loops', () => {
  const states = ['a', 'b', 'c'];
  const possible = states.flatMap(from => states.map(to => ({id:from + to, from, to, event:'to-' + to})));
  for (let mask = 0; mask < 2 ** possible.length; mask++) {
    const edges = possible.filter((_, i) => mask & (1 << i));
    const machine = defineMachine({states, initial:'a', transitions:edges});
    const plan = machine.coverage();
    const reachable = states.filter(to => walks(edges, 'a', to, states.length).length);
    const enabled = edges.filter(edge => reachable.includes(edge.from));
    assert.deepEqual(new Set(plan.witnesses.map(edge => edge.id)), new Set(enabled.map(edge => edge.id)), `coverage mask=${mask}`);
    assert.deepEqual(plan.unreachableStates, states.filter(state => !reachable.includes(state)));
    assert.deepEqual(plan.disabledTransitions, []);
    assert.deepEqual(plan.deadlocks, reachable.filter(state => !edges.some(edge => edge.from === state)));
    for (const witness of plan.witnesses) {
      const trail = machine.replay(witness.events);
      assert.deepEqual(trail.slice(-2), [witness.from, witness.to]);
      for (let depth = 0; depth < witness.events.length - 1; depth++) {
        assert.equal(walks(edges, 'a', witness.from, depth).length, 0, `nonminimal ${witness.id}, mask=${mask}`);
      }
    }
    for (const from of states) for (const to of states) {
      const paths = walks(edges, from, to, 2 * states.length);
      const clue = `mask=${mask}, ${from}->${to}`;
      if (paths.length > 1) assert.throws(() => machine.uniquePath(from, to), /Multiple paths/, clue);
      else assert.deepEqual(machine.uniquePath(from, to), paths[0] ?? null, clue);
    }
  }
});

test('coverage composes independent observations and identifies each omitted or corrupted edge', () => {
  const machine = defineMachine({initial:'idle', states:['idle', 'busy', 'done'], terminal:['done'], transitions:[
    {id:'start', from:'idle', event:'start', to:'busy'},
    {id:'retry', from:'busy', event:'retry', to:'idle'},
    {id:'finish', from:'busy', event:'finish', to:'done'},
  ]});
  // Hand-authored observations avoid deriving actual outcomes from replay().
  const start = {event:'start', state:'busy'};
  const traces = [[start, {event:'retry', state:'idle'}], [start, {event:'finish', state:'done'}]];
  assert.deepEqual(new Set(machine.verifyCoverage(traces)), new Set(['start', 'retry', 'finish']));
  assert.deepEqual(new Set(machine.verifyCoverage([...traces].reverse())), new Set(['start', 'retry', 'finish']));
  assert.throws(() => machine.verifyCoverage([traces[0]]), /Unobserved.*finish/);
  assert.throws(() => machine.verifyCoverage([traces[1]]), /Unobserved.*retry/);
  for (let scenario = 0; scenario < traces.length; scenario++) {
    for (let step = 0; step < traces[scenario].length; step++) {
      const changed = traces.map(trace => trace.map(record => ({...record})));
      changed[scenario][step].state = 'incorrect-observation';
      assert.throws(() => machine.verifyCoverage(changed), new RegExp(`trace ${scenario + 1}: step ${step + 1}.*expected.*observed`));
    }
  }
  assert.throws(() => machine.verifyCoverage([[{event:'finish', state:'idle', rejected:true}]]), /Unobserved.*start.*retry.*finish/);
});
