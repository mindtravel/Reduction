import assert from 'node:assert/strict';
import test from 'node:test';
import {compareRounds} from './workspace-tool-wire.mjs';

function sample() {
  return [['legacy','chief'],['legacy','staff'],['superagent','orchestrator'],['superagent','worker'],['superagent','subagent']]
    .map(([kind,role], i) => ({kind,role,id:String(i),tools:[{type:'function',function:{name:'lookup',
      parameters:{type:'object', properties:{query:{type:'string',minLength:1}}, required:['query']}}}]}));
}
test('each actual request must declare the complete business schema, including child and later rounds', () => {
  const base = sample();
  assert.deepEqual(Object.keys(compareRounds(base,['lookup'])), ['lookup']);
  const later = structuredClone(base.at(-1));
  delete later.tools[0].function.parameters.properties.query.minLength;
  assert.throws(() => compareRounds([...base,later],['lookup']), /schema drift/);
  assert.throws(() => compareRounds(base.slice(0,-1),['lookup']));
  assert.throws(() => compareRounds([...base,{...later,tools:[]}],['lookup']), /omits lookup/);
});
test('an orchestration action may differ but cannot collide with an installed name', () => {
  const rounds = sample();
  const action = {type:'function',function:{name:'submit_plan',parameters:{type:'object'}}};
  rounds[0].tools.push(action);
  compareRounds(rounds,['lookup']);
  rounds[0].tools.push(action);
  assert.throws(() => compareRounds(rounds,['lookup']), /duplicates submit_plan/);
});
