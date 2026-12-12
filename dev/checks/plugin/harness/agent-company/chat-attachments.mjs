import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const args=process.argv.slice(2);
assert(args.length===2 && args[0]==='--trace','Usage: chat-attachments.mjs --trace <observed.json>');
const scenarios=JSON.parse(await readFile(args[1],'utf8'));
assert(Array.isArray(scenarios) && scenarios.length>0);
const {machine}=await readDocumentedMachine(new URL('../../../../../docs/plugin/standard/chat/attachments.md',import.meta.url),{
  section:'委派状态',labels:{
    AF04:'拒绝派单',
    AF05:'核验并冻结原件',
    AF06:'在只读 input 中挂载已校验原件',
    AF07:'原件损坏或授权变化，拒绝挂载',
    AF08:'重复委派或重开 Bash，身份和原件保持'
  }
});
const traces=scenarios.map(scenario=>{
  assert(scenario.name && Array.isArray(scenario.records));
  let bound;
  for(const row of scenario.records){
    assert(row.evidence,'Missing observed owner evidence');
    const evidence=row.evidence;
    if(['AF04','AF07'].includes(row.event))assert.equal(evidence.rejected,true);
    if(row.event==='AF05'){
      assert(evidence.ticket && evidence.originals.length>0);
      assert.deepEqual(evidence.originals.map(file=>file.sha256),evidence.digests);
      bound=evidence;
    }
    if(['AF06','AF08'].includes(row.event)){
      assert(bound,'Missing accepted ticket');
      assert.equal(evidence.ticket,bound.ticket);
      assert.deepEqual(evidence.readHashes,bound.digests);
    }
    if(row.event==='AF08')assert.equal(evidence.reusedTicket,bound.ticket);
  }
  machine.verifyTrace(scenario.records);
  return scenario.records;
});
const coverage=machine.verifyCoverage(traces);
const wrong=structuredClone(traces);
wrong[0].find(row=>row.event==='AF05').state='Saved';
assert.throws(()=>machine.verifyTrace(wrong[0]),/AF05/);
assert.throws(()=>machine.verifyCoverage(traces.map(trace=>trace.filter(row=>row.event!=='AF08'))),/AF08/);
console.log(JSON.stringify({contract:'chat-workspace-attachments',scenarios:scenarios.length,coverage}));
