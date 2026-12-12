import assert from 'node:assert/strict';
import {readFile, writeFile} from 'node:fs/promises';
import path from 'node:path';
import {readDocumentedMachine} from '../../../../support/model/documented-machine.mjs';

const [kind, location, output] = process.argv.slice(2);
if (kind === '--close' || kind === '--close-traces') {
  if (kind === '--close') {
    const junit = JSON.parse(await readFile(path.join(location,'junit.json'),'utf8'));
    assert.equal(junit.passed,true);
  }
  const traceDirectory = kind === '--close' ? path.join(location,'close-traces') : location;
  const labels={DC01:'开始关闭',DC02:'驱动关闭失败',DC03:'拒绝新访问',DC04:'显式重试关闭',
    DC05:'原连接确认关闭',DC06:'重复关闭已完成',DC07:'并发关闭共同等待',DC08:'关闭期间拒绝访问'};
  const {machine}=await readDocumentedMachine(new URL('../../../../../../docs/data/storage/sqlite-interface.md',import.meta.url),
    {section:'资源关闭与重试',labels});
  const cases=['retry','concurrent-success','concurrent-failure'];
  const records=await Promise.all(cases.map(async name=>{
    const record=JSON.parse(await readFile(path.join(traceDirectory,name+'.json'),'utf8'));
    assert.equal(record.case,name);assert.equal(record.backend,'jdbc');return record;
  }));
  function observe(record) {
    let attempts=0;
    return record.trace.map(({event,proof:p})=>{
      assert(p && Object.keys(p).length,'Missing physical driver observation');
      if(Object.hasOwn(p,'stored'))assert.equal(p.stored,'committed','Committed contents changed');
      let state;
      switch(event) {
        case 'DC01':assert.equal(p.attempts,1);attempts=1;state='Closing';break;
        case 'DC02':
          assert.equal(p.connectionClosed,false);assert.equal(p.attempts,attempts);
          if(record.case==='concurrent-failure') {
            assert(p.firstFailure);assert.equal(p.secondFailure,p.firstFailure);assert.equal(p.sharedFailure,true);
          } else assert(p.failure);
          state='Failed';break;
        case 'DC03':assert.equal(p.refused,3);assert.equal(p.connectionClosed,false);state='Failed';break;
        case 'DC04':assert.equal(p.attempts,attempts+1);attempts=p.attempts;state='Closing';break;
        case 'DC05':
          assert.equal(p.connectionClosed,true);assert.equal(p.attempts,attempts);
          if(record.case==='concurrent-success'){assert.equal(p.firstFailure,null);assert.equal(p.secondFailure,null);}
          else assert.equal(p.failure,null);
          state='Closed';break;
        case 'DC06':assert.equal(p.connectionClosed,true);assert.equal(p.attempts,attempts);state='Closed';break;
        case 'DC07':
          assert.equal(p.firstDone,false);assert.equal(p.secondDone,false);assert.equal(p.connectionClosed,false);
          assert.equal(p.attempts,1);state='Closing';break;
        case 'DC08':assert.equal(p.refused,3);assert.equal(p.refusedBeforeRelease,true);state='Closing';break;
        default:assert.fail('Unknown close event '+event);
      }
      return {event,state};
    });
  }
  const traces=records.map(observe);machine.verifyCoverage(traces);
  const openAfterSuccess=structuredClone(records[0]);openAfterSuccess.trace.find(row=>row.event==='DC05').proof.connectionClosed=false;
  assert.throws(()=>observe(openAfterSuccess),'A close return without physical resource release must fail');
  const missedFailure=structuredClone(records[2]);missedFailure.trace.find(row=>row.event==='DC02').proof.secondFailure=null;
  assert.throws(()=>observe(missedFailure),'A concurrent caller cannot convert failure into success');
  const premature=structuredClone(records[1]);premature.trace.find(row=>row.event==='DC07').proof.secondDone=true;
  assert.throws(()=>observe(premature),'A concurrent close cannot return before native close');
  const writesAfterClose=structuredClone(records[0]);writesAfterClose.trace.find(row=>row.event==='DC03').proof.refused=2;
  assert.throws(()=>observe(writesAfterClose),'An admitted SQL or callback after close must fail');
  const result={status:'passed',backend:'jdbc',cases,edges:Object.keys(labels),
    negativeControls:['physical-connection-still-open','concurrent-failure-lost','close-returned-early','new-access-admitted']};
  await writeFile(output,JSON.stringify(result,null,2));console.log(JSON.stringify(result));
} else {
assert(kind === '--jvm' || kind === '--android', 'Use --jvm <evidence directory> or --android <native-result.json>, followed by an output file');
const labels = {
  DB01: '开始事务', DB02: '进入保存点', DB03: '释放保存点',
  DB04: '回滚保存点', DB05: '提交事务',
  DB06: '回滚事务', DB07: '关闭连接', DB08: '拒绝访问',
};
const {machine} = await readDocumentedMachine(new URL('../../../../../../docs/data/storage/sqlite-interface.md', import.meta.url),
  {section: '事务状态', labels});
const cases = ['SQL07', 'SQL09', 'SQL11'];
let traces;
if (kind === '--jvm') {
  const junit = JSON.parse(await readFile(path.join(location, 'junit.json'), 'utf8'));
  assert.equal(junit.passed, true);
  traces = await Promise.all(cases.map(async id => {
    const record = JSON.parse(await readFile(path.join(location, 'sqlite-traces', id + '.json'), 'utf8'));
    assert.equal(record.case, id); assert.equal(record.backend, 'jdbc');
    return record.trace;
  }));
} else {
  const native = JSON.parse(await readFile(location, 'utf8'));
  assert.equal(native.status, 'passed'); assert.equal(native.backend, 'android-native-sqlite');
  traces = cases.map(id => { assert(native.checks.includes(id)); return native.sqliteTraces[id]; });
}
for (const trace of traces) {
  assert(trace.length > 0 && trace.every(row => Object.hasOwn(row, 'proof')), 'Every observation must carry native evidence');
  machine.verifyTrace(trace);
}
machine.verifyCoverage(traces);
const tampered = structuredClone(traces[0]);
tampered.find(row => row.event === 'DB04').state = 'Ready';
assert.throws(() => machine.verifyTrace(tampered), 'The graph must reject an incorrect rollback observation');
const result = {status: 'passed', backend: kind, cases, edges: Object.keys(labels), tamperedStateRejected: true};
await writeFile(output, JSON.stringify(result, null, 2));
console.log(JSON.stringify(result));
}
