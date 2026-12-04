import test from 'node:test';
import assert from 'node:assert/strict';
import {evaluate,scenarios} from './budgets.mjs';

const samples=()=>Array.from({length:3},()=>scenarios.map(scenario=>({
  scenario,ttidMs:1400,settingsClickMs:5000,phases:{diagnostics:12}
}))).flat();

test('omitted, duplicate or invalid cold starts cannot pass',()=>{
  assert.throws(()=>evaluate(samples().slice(1)));
  assert.throws(()=>evaluate(samples().map(s=>({...s,scenario:'clean'}))));
  const invalid=samples();delete invalid[0].phases.diagnostics;
  assert.throws(()=>evaluate(invalid));
});

test('the budgets reject synchronous historical scans and UI-only regressions',()=>{
  assert.deepEqual(evaluate(samples()).failures,[]);
  for(const [key,change] of [['diagnostics',3300],['ttidMs',2000],['settingsClickMs',2400]]){
    const rows=samples();
    for(const row of rows.filter(r=>r.scenario==='history')){
      const target=key==='diagnostics'?row.phases:row;target[key]+=change;
    }
    assert(evaluate(rows).failures.some(f=>f.includes(key)),key);
  }
});

