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
  MA14:'收到参数不可用的已声明调用',MA15:'回传非法参数的失败回执',MA16:'非法参数回执达到每轮上限',
}});
const session=await readDocumentedMachine(document,{section:'会话状态机',labels:{
  MS01:'建立并绑定会话',MS02:'提交完整响应的私有状态',MS03:'导入匹配的续接信息',MS04:'跨查询分页与纠正复用',
  MS05:'丢弃失败或截断的候选状态',MS06:'拒绝不匹配的续接信息',MS07:'结束失败或取消后关闭',
  MS08:'重复关闭不重复释放',MS09:'拒绝关闭后调用',MS10:'提交答复非法参数调用的续接状态',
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
  assert.deepEqual(loops.map(row=>row.provider).sort(),['deepseek']);
  for(const row of loops) {
    at(model,'MA11',()=>{
      assert.equal(row.httpCalls,2);assert.equal(row.toolExecutions,1);
      assert.equal(row.receiptReadback,'HOST_RECEIPT_73');assert.equal(row.answer,row.receiptReadback);
      assert.equal(row.wire.length,2);
      if(row.provider==='deepseek') {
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
  const perCall=new Set(['bad-json','missing-required','wrong-type']);
  for(const row of invalid) {
    assert.equal(row.toolExecutions,0);
    if(perCall.has(row.fault)) {
      at(model,'MA14',()=>{
        assert(row.rejected);assert(row.sessionContinued);assert(row.toolResultAnswered);
        assert.equal(row.answeredInvalidCalls,3);
      });
      at(model,'MA15',()=>assert.equal(row.httpCalls,4));
      at(model,'MA16',()=>assert(row.boundExceededRejected));
      at(session,'MS10',()=>{
        assert(row.candidateStateCommitted);assert(row.stateCommittedConsistently);
      });
    } else {
      at(session,'MS05',()=>{
        assert(row.rejected);assert.equal(row.answeredInvalidCalls,0);assert.equal(row.toolResultAnswered,false);
        assert.equal(row.candidateStateCommitted,false);
      });
    }
  }
  models.push([step('MA01','Ready'),step('MA03','Awaiting'),
    step('MA14','Tools'),step('MA15','Ready'),
    step('MA03','Awaiting'),step('MA14','Tools'),step('MA15','Ready'),
    step('MA03','Awaiting'),step('MA14','Tools'),step('MA15','Ready'),
    step('MA03','Awaiting'),step('MA14','Tools'),step('MA16','Correction'),step('MA08','Rejected')]);
  sessions.push([step('MS01','Active'),step('MS10','Active')]);
  const [preflight]=group('preflight');assert.equal(group('preflight').length,1);
  at(model,'MA02',()=>{assert.equal(preflight.httpCalls,0);assert(preflight.unsupportedRejected&&preflight.cancelledRejected);});
  models.push([step('MA02','Rejected')]);
  const [cancelled]=group('cancel-held-http');assert.equal(group('cancel-held-http').length,1);
  at(model,'MA10',()=>{assert.equal(cancelled.httpCalls,1);assert.equal(cancelled.toolExecutions,0);assert(cancelled.requestTerminated);assert.equal(cancelled.candidateStateCommitted,false);});
  models.push([...acceptedInput(),step('MA10','Cancelled')]);
  const [final]=group('tool-free-final');assert.equal(group('tool-free-final').length,1);
  at(model,'MA12',()=>{assert.equal(final.toolExecutions,1);assert.equal(final.httpCalls,2);assert.equal(final.answer,'LIMIT_RECEIPT_73');assert(final.statePreserved);});
  models.push([...acceptedInput(),step('MA05','Tools'),step('MA11','Ready'),step('MA03','Awaiting'),step('MA12','Accepted')]);
  models.forEach(trace=>model.machine.verifyTrace(trace));sessions.forEach(trace=>session.machine.verifyTrace(trace));
  session.machine.verifyCoverage(sessions);
  return {models,sessions};
}

export const machines={model,session};

// The legacy Chief production observation was removed with the archived harness. This
// checker now verifies only the generic adapter/shared-loop observations, which run on
// every host. SuperAgent supplies the replacement evidence: the desktop Windows suite
// (:dev:checks:integration:desktop-windows:verifySuperAgentDesktopEntry) records real
// session/resource edges, and release prepare runs the live DeepSeek acceptance through
// :dev:checks:integration:desktop-windows:runSuperAgentDeepSeekConcurrency.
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
  const uncommitted=structuredClone(input);uncommitted.observations.find(row=>row.case==='invalid-output'&&row.fault==='wrong-type').candidateStateCommitted=false;
  assert.throws(()=>verifyGeneric(uncommitted),error=>error.message.startsWith(session.location('MS10')));
  const negativeControls=['illegal-thinking-required','truncated-state-leak','duplicate-tool-effect','invalid-args-state-leak'];
  const report={status:'passed',observations:input.observations.length,
    modelEdges:[...new Set(traces.models.flat().map(row=>row.event))].sort(),
    sessionEdges:[...new Set(traces.sessions.flat().map(row=>row.event))].sort(),negativeControls:negativeControls.length,
    negativeControlCases:negativeControls,
    completeModelCoverage:false,
    note:'Generic adapter/shared-loop observations only; SuperAgent session evidence runs in the desktop Windows suite and live DeepSeek acceptance runs in release prepare.'};
  await writeFile(path.join(path.dirname(process.argv[at+1]),'verification.json'),JSON.stringify(report,null,2)+'\n');
  console.log(JSON.stringify(report));
}
