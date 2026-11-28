import assert from 'node:assert/strict';
import {readFile,writeFile} from 'node:fs/promises';
import path from 'node:path';
import {pathToFileURL} from 'node:url';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const document=new URL('../../../../docs/plugin/model/model-harness-boundary.md',import.meta.url);
const model=await readDocumentedMachine(document,{section:'模型调用状态机',labels:{
  MA01:'确认绑定与语义要求',MA02:'发送前拒绝不支持的请求',MA03:'发送原生约束请求',
  MA04:'发送宿主校验请求',MA05:'收到完整合法工具调用',MA06:'返回未满足约束的输出',
  MA07:'在剩余预算内纠正',MA08:'纠正预算耗尽',MA09:'流未完整结束',MA10:'取消并结束本地请求',
  MA11:'回传实际工具回执',MA12:'接受允许的最终答复',MA13:'接受已验证的终态表单',
}});
const session=await readDocumentedMachine(document,{section:'会话与续接',labels:{
  MS01:'建立并绑定会话',MS02:'提交完整响应的私有状态',MS03:'导入匹配的续接信息',MS04:'跨查询分页与纠正复用',
  MS05:'丢弃失败或截断的候选状态',MS06:'拒绝不匹配的续接信息',MS07:'结束失败或取消后关闭',
  MS08:'重复关闭不重复释放',MS09:'拒绝关闭后调用',
}});
const step=(event,state)=>({event,state});
const acceptedInput=()=>[step('MA01','Ready'),step('MA03','Awaiting')];
function at(contract,edge,check) {
  try {check();} catch(cause) {throw new Error(contract.location(edge)+' — '+cause.message,{cause});}
}

export function verifyGeneric(data) {
  assert.equal(data.schema,1);
  const samples=data.observations;
  assert(Array.isArray(samples));
  const models=[],sessions=[];
  const group=kind=>samples.filter(row=>row.case===kind);
  const capabilities=group('capability');
  assert.equal(capabilities.length,9);
  assert.equal(new Set(capabilities.map(row=>row.mode+'/'+row.requirement)).size,9);
  for(const row of capabilities) {
    at(model,'MA01',()=>{
      assert(['default','enabled','disabled'].includes(row.mode));
      assert(['AUTO','NONE','REQUIRED'].includes(row.requirement));
      if(row.mode==='default') assert(!Object.hasOwn(row.wire,'thinking'));
      else assert.equal(row.wire.thinking.type,row.mode,'Adapter changed the configured thinking mode');
    });
    const host=row.requirement==='REQUIRED'&&row.mode!=='disabled';
    const edge=host?'MA04':'MA03';
    at(model,edge,()=>{
      const expected=row.requirement==='NONE'?'NONE':row.requirement==='AUTO'?'AUTO':host?'HOST_VALIDATED':'NATIVE_REQUIRED';
      assert.equal(row.plan,expected);assert.deepEqual(row.http,[200]);
      if(row.requirement==='NONE') assert(!row.wire.tools&&!row.wire.tool_choice);
      else assert.equal(row.wire.tool_choice,host||row.requirement==='AUTO'?'auto':'required');
    });
    const trace=[step('MA01','Ready'),step(edge,'Awaiting')];
    if(row.requirement==='NONE') {
      at(model,'MA12',()=>{assert.deepEqual(row.calls,[]);assert.equal(row.content,'NO_TOOL_73');});
      trace.push(step('MA12','Accepted'));
    } else {
      at(model,'MA05',()=>{assert.equal(row.calls.length,1);assert.equal(row.calls[0].function.name,'lookup');});
      trace.push(step('MA05','Tools'));
    }
    models.push(trace);
  }
  const loops=group('shared-loop');
  assert.deepEqual(loops.map(row=>row.provider).sort(),['codex','deepseek','dsh','gpt-dot']);
  for(const row of loops) {
    at(model,'MA11',()=>{
      assert.equal(row.httpCalls,2);assert.equal(row.toolExecutions,1);
      assert.equal(row.receiptReadback,'HOST_RECEIPT_73');assert.equal(row.answer,row.receiptReadback);
      assert.equal(row.wire.length,2);
      if(['deepseek','dsh'].includes(row.provider)) {
        const reply=row.wire[1].messages.find(message=>message.role==='tool');
        assert.equal(reply.tool_call_id,'call-73');assert.equal(reply.content,row.receiptReadback);
        assert.equal(row.wire[1].messages.find(message=>message.role==='assistant').reasoning_content,'PRIVATE_STATE_73');
      } else {
        const reply=row.wire[1].input.find(message=>message.type==='function_call_output');
        assert.equal(reply.call_id,'call-73');assert.equal(reply.output,row.receiptReadback);
      }
    });
    models.push([...acceptedInput(),step('MA05','Tools'),step('MA11','Ready'),step('MA03','Awaiting'),step('MA12','Accepted')]);
    sessions.push([step('MS01','Active'),step('MS02','Active'),step('MS04','Active')]);
  }
  const [opaque]=group('opaque-continuation');assert.equal(group('opaque-continuation').length,1);
  at(session,'MS03',()=>{assert(opaque.restored);assert.equal(opaque.httpCalls,2);});
  at(session,'MS06',()=>{assert.equal(opaque.foreignRejected,3);assert(opaque.changedCallRejected);});
  at(session,'MS09',()=>assert(opaque.closedRejected));
  sessions.push([step('MS01','Active'),step('MS02','Active'),step('MS07','Closed'),step('MS08','Closed'),step('MS09','Closed')]);
  sessions.push([step('MS01','Active'),step('MS03','Active'),step('MS06','Active')]);
  const [truncated]=group('truncated');assert.equal(group('truncated').length,1);
  at(model,'MA09',()=>{assert.equal(truncated.httpCalls,2);assert.equal(truncated.toolExecutions,0);});
  at(session,'MS05',()=>assert(truncated.priorStateRetained));
  models.push([...acceptedInput(),step('MA09','Rejected')]);
  sessions.push([step('MS01','Active'),step('MS02','Active'),step('MS05','Active')]);
  const invalid=group('invalid-output');
  assert.deepEqual(invalid.map(row=>row.fault).sort(),['bad-json','duplicate','missing-required','unknown','wrong-type']);
  for(const row of invalid) at(session,'MS05',()=>{
    assert(row.rejected);assert.equal(row.toolExecutions,0);assert.equal(row.candidateStateCommitted,false);
  });
  const [preflight]=group('preflight');assert.equal(group('preflight').length,1);
  at(model,'MA02',()=>{assert.equal(preflight.httpCalls,0);assert(preflight.unsupportedRejected&&preflight.cancelledRejected);});
  models.push([step('MA02','Rejected')]);
  const [cancelled]=group('cancel-held-http');assert.equal(group('cancel-held-http').length,1);
  at(model,'MA10',()=>{assert.equal(cancelled.httpCalls,1);assert.equal(cancelled.toolExecutions,0);assert(cancelled.requestTerminated);assert.equal(cancelled.candidateStateCommitted,false);});
  models.push([...acceptedInput(),step('MA10','Cancelled')]);
  const leases=group('lease-cleanup');assert.equal(leases.length,2);
  assert.deepEqual(leases.map(row=>row.acknowledged).sort(),[false,true]);
  for(const row of leases) {
    at(session,'MS07',()=>{assert.equal(row.releaseCount,1);assert.equal(row.failureObserved,!row.acknowledged);});
    at(session,'MS09',()=>assert(row.closedRejected));
    sessions.push([step('MS01','Active'),step('MS07','Closed'),step('MS08','Closed'),step('MS09','Closed')]);
  }
  const [final]=group('tool-free-final');assert.equal(group('tool-free-final').length,1);
  at(model,'MA12',()=>{assert.equal(final.toolExecutions,1);assert.equal(final.httpCalls,2);assert.equal(final.answer,'LIMIT_RECEIPT_73');assert(final.statePreserved);});
  models.push([...acceptedInput(),step('MA05','Tools'),step('MA11','Ready'),step('MA03','Awaiting'),step('MA12','Accepted')]);
  models.forEach(trace=>model.machine.verifyTrace(trace));sessions.forEach(trace=>session.machine.verifyTrace(trace));
  session.machine.verifyCoverage(sessions);
  return {models,sessions};
}

export const machines={model,session};

export function verifyChief(data) {
  assert.equal(data.schema,1);assert.equal(data.status,'passed');
  const rows=data.scenarios;
  const names=['default-thinking-query-pages','enabled-thinking-query-pages','disabled-thinking-query-pages',
    'missing-call-corrected','missing-call-rejected','unknown-call-rejected','duplicate-call-rejected',
    'invalid-json-rejected','truncated-call-rejected'];
  assert.deepEqual(rows.map(row=>row.name).sort(),names.sort());
  const models=[],sessions=[];
  for(const row of rows) {
    const accepted=row.name.endsWith('query-pages')||row.name==='missing-call-corrected';
    const corrections=row.name.startsWith('missing-call-')?1:0;
    at(model,accepted?'MA13':'MA08',()=>{
      assert.equal(row.status,'passed');assert.equal(row.accepted,accepted);
      assert.equal(row.toolsDispatched,accepted?2:0);assert.equal(row.successfulReads,accepted?2:0);
      assert.equal(row.storeUnchanged,true);assert.equal(row.corrections,corrections);
      assert.equal(row.requestCount,accepted?4:row.name==='missing-call-rejected'?2:1);
      assert.equal(row.wire.length,row.requestCount);
    });
    at(session,'MS07',()=>{assert.equal(row.sessionsOpened,1);assert.equal(row.sessionsClosed,1);});
    for(const request of row.wire) at(model,row.thinking==='disabled'?'MA03':'MA04',()=>{
      assert.equal(request.model,'deepseek-flash');assert.equal(request.stream,true);
      if(row.thinking==='default') assert(!Object.hasOwn(request,'thinking'));
      else assert.equal(request.thinking.type,row.thinking);
      assert.equal(request.tool_choice,row.thinking==='disabled'?'required':'auto');
    });
    model.machine.verifyTrace(row.modelTrace);session.machine.verifyTrace(row.sessionTrace);
    models.push(row.modelTrace);sessions.push(row.sessionTrace);
  }
  return {models,sessions};
}
if(process.argv[1]&&pathToFileURL(path.resolve(process.argv[1])).href===import.meta.url) {
  const at=process.argv.indexOf('--observed');assert(at>=0&&process.argv[at+1],'--observed <generic observations.json> required');
  const input=JSON.parse(await readFile(process.argv[at+1],'utf8'));
  const traces=verifyGeneric(input);
  const corrupted=structuredClone(input);
  const row=corrupted.observations.find(row=>row.case==='capability'&&row.mode==='enabled'&&row.requirement==='REQUIRED');
  row.wire.tool_choice='required';
  assert.throws(()=>verifyGeneric(corrupted),error=>error.message.startsWith(model.location('MA04')));
  const leaked=structuredClone(input);leaked.observations.find(row=>row.case==='truncated').priorStateRetained=false;
  assert.throws(()=>verifyGeneric(leaked),error=>error.message.startsWith(session.location('MS05')));
  const duplicated=structuredClone(input);duplicated.observations.find(row=>row.case==='shared-loop').toolExecutions=2;
  assert.throws(()=>verifyGeneric(duplicated),error=>error.message.startsWith(model.location('MA11')));
  const chiefAt=process.argv.indexOf('--chief');
  if(chiefAt>=0) {
    const chief=JSON.parse(await readFile(process.argv[chiefAt+1],'utf8'));
    const actual=verifyChief(chief);
    traces.models.push(...actual.models);traces.sessions.push(...actual.sessions);
    const corrupt=structuredClone(chief);corrupt.scenarios.find(row=>row.name==='missing-call-rejected').accepted=true;
    assert.throws(()=>verifyChief(corrupt),error=>error.message.startsWith(model.location('MA08')));
    const close=structuredClone(chief);close.scenarios[0].sessionsClosed=2;
    assert.throws(()=>verifyChief(close),error=>error.message.startsWith(session.location('MS07')));
    model.machine.verifyCoverage(traces.models);
    session.machine.verifyCoverage(traces.sessions);
  }
  const report={status:'passed',observations:input.observations.length,
    modelEdges:[...new Set(traces.models.flat().map(row=>row.event))].sort(),
    sessionEdges:[...new Set(traces.sessions.flat().map(row=>row.event))].sort(),negativeControls:chiefAt>=0?5:3,
    completeModelCoverage:chiefAt>=0,
    note:chiefAt>=0?'Generic and production Chief observations cover both documented machines.':'Generic Harness observations; Chief correction and terminal submission edges are verified separately.'};
  await writeFile(path.join(path.dirname(process.argv[at+1]),chiefAt>=0?'combined-verification.json':'verification.json'),JSON.stringify(report,null,2)+'\n');
  console.log(JSON.stringify(report));
}
