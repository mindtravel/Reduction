import assert from 'node:assert/strict';
import test from 'node:test';
import {defineMachine} from './model.mjs';

function worker() {
  return defineMachine({initial:'queued', states:['queued','running','done','parked'], terminal:['done'],
    transitions:[
      {id:'claim', from:'queued', event:'start', to:'running', guard:ctx => ctx.available === true},
      {id:'wait', from:'queued', event:'start', to:'queued', guard:ctx => ctx.available === false},
      {id:'restart', from:'running', event:'retry', to:'queued'},
      {id:'finish', from:'running', event:'finish', to:'done'},
      {id:'rescue', from:'parked', event:'release', to:'queued'},
    ]});
}
const online = {available:true};

test('replay fixed-context guards, retries and terminal events', () => {
  const machine = worker();
  assert.deepEqual(machine.replay([], online), ['queued']);
  assert.deepEqual(machine.replay(['start','retry','start','finish'], online), ['queued','running','queued','running','done']);
  assert.deepEqual(machine.replay(['start'], {available:false}), ['queued','queued']);
  assert.throws(() => machine.replay(['start'], {}), /step 1, state queued, event start: illegal/);
  assert.throws(() => machine.replay(['start','finish','retry'],online), /step 3, state done, event retry/);
});

test('verify independent observations and reject silent acceptance, rejection or a wrong state', () => {
  const machine = worker();
  const observations = [{event:'finish', state:'queued', rejected:true}, {event:'start', state:'running'},
    {event:'finish', state:'done'}];
  assert.deepEqual(machine.verifyTrace(observations, online), ['queued','queued','running','done']);
  assert.throws(() => machine.verifyTrace([{event:'finish',state:'done'}], online), /step 1.*finish.*illegal/);
  assert.throws(() => machine.verifyTrace([{event:'finish',state:'done',rejected:true}], online), /expected queued, observed "done"/);
  assert.throws(() => machine.verifyTrace([{event:'start',state:'queued',rejected:true}], online), /rejected an enabled transition/);
  assert.throws(() => machine.verifyTrace([...observations.slice(0,2),{event:'finish',state:'running'}], online),
    /step 3, state running, event finish: expected done, observed "running"/);
});

test('one shortest executable witness per reachable enabled edge, including a retry', () => {
  const machine = worker();
  const result = machine.coverage(online);
  assert.deepEqual(result.witnesses.map(w => [w.id,w.events]), [
    ['claim',['start']], ['restart',['start','retry']], ['finish',['start','finish']]]);
  for (const witness of result.witnesses) {
    assert.deepEqual(machine.replay(witness.events, online).slice(-2), [witness.from,witness.to]);
  }
  assert.deepEqual(result.unreachableStates, ['parked']);
  assert.deepEqual(result.unreachableTransitions, ['rescue']);
  assert.deepEqual(result.disabledTransitions, ['wait']);
  assert.deepEqual(result.deadlocks, []);
  assert.deepEqual(machine.coverage({}).deadlocks, ['queued']);
  assert.deepEqual(machine.coverage({available:false}).witnesses.map(w => w.events), [['start']]);
});

test('implementation traces must cover every enabled edge, including a retry', () => {
  const machine = worker();
  const start = {event:'start',state:'running'};
  const finish = {event:'finish',state:'done'};
  assert.throws(() => machine.verifyCoverage([[start,finish]], online), /Unobserved reachable transitions: restart/);
  assert.deepEqual(new Set(machine.verifyCoverage([[start,finish],[start,{event:'retry',state:'queued'}]], online)),
    new Set(['claim','finish','restart']));
  assert.throws(() => machine.verifyCoverage([[start],[{event:'start',state:'queued'}]], online), /trace 2: step 1/);
  assert.throws(() => machine.verifyTrace([{event:'start',state:'running',rejected:'false'}], online), /rejected must be a boolean/);
});

test('generated event sequences test an independently observed job implementation', () => {
  function execute(events, markComplete) {
    const job = {owner:null, completed:false};
    return events.map(event => {
      if (event === 'start') job.owner = 'worker';
      if (event === 'retry') job.owner = null;
      if (event === 'finish') job.completed = markComplete;
      return {event, state:job.completed ? 'done' : job.owner ? 'running' : 'queued'};
    });
  }
  const machine = worker();
  const plan = machine.coverage(online).witnesses;
  assert.equal(machine.verifyCoverage(plan.map(w => execute(w.events, true)), online).length, 3);
  assert.throws(() => machine.verifyCoverage(plan.map(w => execute(w.events, false)), online),
    /event finish: expected done, observed "running"/);
});

test('preserves parallel events and agrees with exhaustive paths in all four-state DAGs', () => {
  const states = ['a','b','c','d'];
  const possible = states.flatMap((from,i) => states.slice(i+1).map(to => ({from,to,event:to})));
  for (let mask = 0; mask < 2 ** possible.length; mask++) {
    const edges = possible.filter((_,i) => mask & (1 << i));
    const machine = defineMachine({initial:'a',states,transitions:edges});
    function enumerate(from, to) {
      return from === to ? [[to]] : edges.filter(e => e.from === from)
        .flatMap(e => enumerate(e.to, to).map(tail => [from,...tail]));
    }
    for (const from of states) for (const to of states) {
      const paths = enumerate(from,to);
      if (paths.length > 1) assert.throws(() => machine.uniquePath(from,to), /Multiple paths/);
      else assert.deepEqual(machine.uniquePath(from,to), paths[0] ?? null);
    }
  }
  const parallel = defineMachine({initial:'a',states,transitions:[
    {from:'a',event:'normal',to:'b'}, {from:'a',event:'expedited',to:'b'}]});
  assert.throws(() => parallel.uniquePath('a','b'), /Multiple paths/);
});

test('invalid definitions and overlapping or non-boolean guards fail explicitly', () => {
  const base = {initial:'a',states:['a','b'],terminal:['b'],transitions:[]};
  const edge = {from:'a',event:'go',to:'b'};
  for (const change of [{states:[]}, {states:['a','a']}, {initial:'missing'}, {terminal:['missing']},
    {transitions:[{...edge,to:'missing'}]}, {transitions:[{...edge,from:'b'}]}, {transitions:[edge,edge]}]) {
    assert.throws(() => defineMachine({...base,...change}));
  }
  assert.throws(() => defineMachine({...base,transitions:[edge,{...edge,to:'a'}]}), /Ambiguous/);
  const guarded = defineMachine({...base,transitions:[edge,{...edge,to:'a',guard:ctx => ctx.slow === true}]});
  assert.deepEqual(guarded.replay(['go']), ['a','b']);
  assert.throws(() => guarded.replay(['go'], {slow:true}), /step 1.*go.*ambiguous/);
  assert.throws(() => guarded.coverage({slow:true}), /ambiguous/);
  const bad = defineMachine({...base,transitions:[{...edge,guard:() => 'yes'}]});
  assert.throws(() => bad.replay(['go']), /must return a boolean/);
  const broken = defineMachine({...base,transitions:[{...edge,guard:() => { throw Error('missing input'); }}]});
  assert.throws(() => broken.replay(['go']), e => /step 1.*guard failed/.test(e.message) && e.cause.message === 'missing input');
});

test('unique paths stop at first arrival and ignore dead-end cycles', () => {
  const model = defineMachine({initial:'s',states:['s','a','b','loop','goal'],terminal:['goal'],transitions:[
    {from:'s',event:'next',to:'a'}, {from:'a',event:'visit',to:'b'}, {from:'b',event:'finish',to:'goal'},
    {from:'a',event:'wander',to:'loop'}, {from:'loop',event:'spin',to:'loop'},
  ]});
  assert.deepEqual(model.uniquePath('s','goal'),['s','a','b','goal']);
  assert.deepEqual(model.uniquePath('a','a'),['a']);
  assert.equal(model.uniquePath('loop','goal'), null);
  assert.equal(model.uniquePath('goal','s'), null);
  assert.throws(() => model.topologicalOrder(), /Cycle in the reachable graph/);
  assert.throws(() => model.uniquePath('s','missing'), /Unknown state/);
  assert.throws(() => worker().uniquePath('queued','done',online), /Multiple paths/);
});

test('deep chains and a graph with exponentially many routes are bounded', () => {
  const states = Array.from({length:12000}, (_,i) => 's' + i);
  const chain = states.slice(1).map((to,i) => ({from:states[i],event:'next',to}));
  const spec = {initial:states[0],states,terminal:[states.at(-1)],transitions:chain};
  const long = defineMachine(spec);
  assert.deepEqual(long.topologicalOrder(), states);
  assert.equal(long.uniquePath(states[0],states.at(-1)).length, states.length);
  assert.equal(long.coverage().witnesses.at(-1).events.length, chain.length);
  const shortcuts = chain.slice(0,-1).map((edge,i) => ({from:edge.from,event:'skip',to:states[i+2]}));
  assert.throws(() => defineMachine({...spec,transitions:[...chain,...shortcuts]}).uniquePath(states[0],states.at(-1)), /Multiple paths/);
});
