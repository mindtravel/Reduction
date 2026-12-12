// A finite, deterministic test model. Guards read the caller's fixed scenario context.
export function defineMachine({states, initial, terminal = [], transitions}) {
  const fail = message => { throw new Error(message); };
  const name = (value, where) => {
    if (typeof value !== 'string' || !value.trim()) fail(where + ' must be a nonempty string');
    return value;
  };
  function names(values, label) {
    if (!Array.isArray(values)) fail(label + ' must be an array');
    const set = new Set(values.map(value => name(value, label)));
    if (set.size !== values.length) fail('Duplicate ' + label);
    return set;
  }
  const all = names(states, 'state');
  if (!all.size) fail('The model has no states');
  function known(state) {
    if (!all.has(state)) fail('Unknown state ' + JSON.stringify(state));
  }
  known(initial);
  const finals = names(terminal, 'terminal state');
  for (const state of finals) known(state);
  if (!Array.isArray(transitions)) fail('transitions must be an array');

  const byState = new Map([...all].map(state => [state, new Map()]));
  const ids = new Set();
  const edges = transitions.map(({id, from, event, to, guard}) => {
    known(from);
    known(to);
    name(event, 'event');
    if (finals.has(from)) fail('Outgoing transition from terminal state ' + from);
    if (guard !== undefined && typeof guard !== 'function') fail('Invalid guard for ' + event);
    const key = id === undefined ? JSON.stringify([from,event,to]) : name(id, 'transition id');
    if (ids.has(key)) fail('Duplicate transition ' + key);
    ids.add(key);
    const edge = Object.freeze({id:key, from, event, to, guard});
    const events = byState.get(from);
    if (!events.has(event)) events.set(event, []);
    const choices = events.get(event);
    if (!guard && choices.some(other => !other.guard)) fail('Ambiguous unguarded event ' + event + ' at ' + from);
    choices.push(edge);
    return edge;
  });

  function select(state, event, context, where) {
    let found;
    for (const edge of byState.get(state).get(event) ?? []) {
      let enabled;
      try { enabled = edge.guard ? edge.guard(context) : true; }
      catch (cause) { throw new Error(where + ': guard failed for ' + edge.id, {cause}); }
      if (typeof enabled !== 'boolean') fail(where + ': guard for ' + edge.id + ' must return a boolean');
      if (!enabled) continue;
      if (found) fail(where + ': ambiguous transitions ' + found.id + ' and ' + edge.id);
      found = edge;
    }
    return found;
  }

  function run(steps, context, observed, covered) {
    if (!Array.isArray(steps)) fail('Expected a trace array');
    const trail = [initial];
    for (const [i, step] of steps.entries()) {
      const state = trail.at(-1);
      const event = name(observed ? step?.event : step, 'event at step ' + (i+1));
      const where = 'step ' + (i+1) + ', state ' + state + ', event ' + event;
      if (observed && step.rejected !== undefined && typeof step.rejected !== 'boolean') fail(where + ': rejected must be a boolean');
      const edge = select(state, event, context, where);
      if (!edge && !(observed && step.rejected === true)) fail(where + ': illegal transition');
      if (edge && observed && step.rejected === true) fail(where + ': implementation rejected an enabled transition');
      const next = edge?.to ?? state;
      if (observed && step.state !== next) fail(where + ': expected ' + next + ', observed ' + JSON.stringify(step.state));
      if (edge) covered?.add(edge.id);
      trail.push(next);
    }
    return trail;
  }

  // Breadth-first discovery visits a state once, even if an enabled retry points back to it.
  function explore(start, context, stop) {
    known(start);
    const parent = new Map([[start, null]]);
    const outgoing = new Map();
    const queue = [start];
    for (let i = 0; i < queue.length; i++) {
      const state = queue[i];
      const next = [];
      outgoing.set(state, next);
      if (state === stop) continue;
      for (const event of byState.get(state).keys()) {
        const edge = select(state, event, context, 'state ' + state + ', event ' + event);
        if (!edge) continue;
        next.push(edge);
        if (!parent.has(edge.to)) {
          parent.set(edge.to, edge);
          queue.push(edge.to);
        }
      }
    }
    return {parent, outgoing};
  }

  function coverage(context = {}) {
    const {parent, outgoing} = explore(initial, context);
    const covered = new Set();
    const witnesses = [];
    const deadlocks = [];
    for (const [state, next] of outgoing) {
      if (!next.length && !finals.has(state)) deadlocks.push(state);
      for (const edge of next) {
        covered.add(edge);
        witnesses.push({id:edge.id, from:state, event:edge.event, to:edge.to,
          get events() {
            const path = [edge.event];
            for (let prior = parent.get(state); prior; prior = parent.get(prior.from)) path.push(prior.event);
            return path.reverse();
          }});
      }
    }
    return {
      witnesses, deadlocks,
      unreachableStates:[...all].filter(state => !parent.has(state)),
      unreachableTransitions:edges.filter(edge => !parent.has(edge.from)).map(edge => edge.id),
      disabledTransitions:edges.filter(edge => parent.has(edge.from) && !covered.has(edge)).map(edge => edge.id),
    };
  }

  // Count uniqueness up to the first arrival. A retry that can lead to the target adds another walk.
  function uniquePath(from, to, context = {}) {
    known(to);
    const {parent, outgoing} = explore(from, context, to);
    if (!parent.has(to)) return null;
    const reverse = new Map([...outgoing.keys()].map(state => [state, []]));
    for (const next of outgoing.values()) for (const edge of next) reverse.get(edge.to).push(edge.from);
    const viable = new Set([to]);
    const queue = [to];
    for (let i = 0; i < queue.length; i++) {
      for (const state of reverse.get(queue[i])) if (!viable.has(state)) {
        viable.add(state);
        queue.push(state);
      }
    }
    const path = [from];
    while (path.at(-1) !== to) {
      const state = path.at(-1);
      const next = outgoing.get(state).filter(edge => viable.has(edge.to));
      if (next.length !== 1) fail('Multiple paths from ' + from + ' to ' + to + ' at ' + state + ': ' + next.map(edge => edge.id).join(', '));
      path.push(next[0].to);
    }
    return path;
  }

  function verifyCoverage(traces, context = {}) {
    if (!Array.isArray(traces)) fail('Expected an array of independent observed traces');
    const covered = new Set();
    traces.forEach((trace, i) => {
      try { run(trace, context, true, covered); }
      catch (cause) { throw new Error('trace ' + (i+1) + ': ' + cause.message, {cause}); }
    });
    const plan = coverage(context);
    const missing = plan.witnesses.filter(edge => !covered.has(edge.id));
    if (missing.length) fail('Unobserved reachable transitions: ' + missing.map(edge => edge.id).join(', '));
    return [...covered];
  }

  function topologicalOrder(context = {}) {
    const {outgoing} = explore(initial, context);
    const incoming = new Map([...outgoing.keys()].map(state => [state, 0]));
    for (const next of outgoing.values()) for (const edge of next) incoming.set(edge.to, incoming.get(edge.to) + 1);
    const order = [...incoming.keys()].filter(state => !incoming.get(state));
    for (let i = 0; i < order.length; i++) for (const edge of outgoing.get(order[i])) {
      const left = incoming.get(edge.to) - 1;
      incoming.set(edge.to, left);
      if (!left) order.push(edge.to);
    }
    if (order.length !== outgoing.size) {
      const blocked = [...incoming.keys()].filter(state => incoming.get(state));
      fail('Cycle in the reachable graph; topological order blocked at ' + blocked.join(', '));
    }
    return order;
  }

  return Object.freeze({initial, coverage, verifyCoverage, uniquePath, topologicalOrder,
    replay:(events, context = {}) => run(events, context, false),
    verifyTrace:(steps, context = {}) => run(steps, context, true)});
}
