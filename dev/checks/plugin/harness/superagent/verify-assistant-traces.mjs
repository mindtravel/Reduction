import assert from 'node:assert/strict';
import {readFile, writeFile} from 'node:fs/promises';
import path from 'node:path';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const [location, output] = process.argv.slice(2);
assert(location && output,'Use <native JVM evidence directory> <output.json>');
assert.equal(JSON.parse(await readFile(path.join(location,'junit.json'),'utf8')).passed,true);
const labels={AI01:'核验通过',AI02:'核验失败',AI03:'已存入',AI04:'已存在',AI05:'已过滤',AI06:'身份不符',AI07:'事务失败'};
const {machine}=await readDocumentedMachine(new URL('../../../../../docs/plugin/harness/agent-company/superagent-assistant.md',import.meta.url),
  {section:'入站状态',labels});
const cases=['stored','duplicate','filtered','refused','identity','rollback'];
const traces=await Promise.all(cases.map(async name=>{
  const record=JSON.parse(await readFile(path.join(location,'assistant-traces',name+'.json'),'utf8'));
  assert.equal(record.scenario,name);
  for(const step of record.trace){
    const p=step.proof; assert(p && Object.keys(p).length>0,'Missing host/Store evidence');
    switch(step.event){
      case 'AI02': assert.equal(p.allowed,false);assert.equal(p.receiveCallsAfterReplay,p.receiveCallsBeforeReplay);break;
      case 'AI03':
        assert.equal(p.receivedUnderGrant,true);assert.equal(p.hostRole,'USER');
        assert.equal(p.record.meta.originMessageId,p.hostMessageId);assert.equal(p.record.human,true);break;
      case 'AI04': assert.equal(p.received,'duplicate');assert.equal(p.pending.length,1);break;
      case 'AI05': assert.equal(p.filtered.code,'assistant-disabled');assert.deepEqual(p.fanout,[]);break;
      case 'AI06': assert.notEqual(p.requested,p.returned);assert.equal(p.receiveCalls,0);break;
      case 'AI07': assert.equal(p.receiveCalls,1);assert.equal(p.storedEventCount,0);assert.equal(p.threadCount,0);break;
    }
  }
  machine.verifyTrace(record.trace);return record.trace;
}));
machine.verifyCoverage(traces);
const altered=structuredClone(traces.at(-1));
altered.find(step=>step.event==='AI07').state='Stored';
assert.throws(()=>machine.verifyTrace(altered));
await writeFile(output,JSON.stringify({status:'passed',cases,edges:Object.keys(labels),tamperedRollbackRejected:true},null,2));
console.log('PASS Assistant Source state graph: AI01–AI07; false commit observation rejected');
