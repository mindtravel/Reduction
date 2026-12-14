import assert from 'node:assert/strict';
import {readFile, writeFile} from 'node:fs/promises';
import path from 'node:path';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const [directory, output] = process.argv.slice(2);
assert(directory && output, 'Use <desktop integration observations> <output.json>');
const document = new URL('../../../../docs/platform/windows/superagent-workspaces.md', import.meta.url);
const entryLabels = {DE01:'Assistant 提交原消息',DE02:'等待模型配置',DE03:'配置后恢复执行',DE04:'文件和原对话结果读回',DE05:'拒绝错误原消息身份',DE06:'重开不重复执行'};
const bindingLabels = {DBI01:'建立绑定',DBI02:'同绑定重开',DBI03:'根目录或权限变化',DBI04:'解除绑定',DBI05:'重新绑定'};
const shutdownLabels = {DS01:'后端收到退出信号',DS02:'模型尚未退出',DS03:'释放模型并确认关闭'};
const ownerLabels = {DO01:'首次关闭失败',DO02:'重试仍未释放',DO03:'实际释放后重开',DO04:'阻止替换绕过'};
const referenceLabels = {AR01:'读回原执行器结果',AR02:'拒绝过期调用授权',AR03:'拒绝其他工作区身份',AR04:'原执行器不可用'};
const harnessLabels = {TH01:'只创建首个 Harness',TH02:'封闭入口并停止当前 Harness',TH03:'会话与资源已释放',
  TH04:'关闭未确认并保留原所有权',TH05:'创建并刷新新 Harness',TH06:'拒绝旧 Harness 的请求和回答',
  TH07:'保存或启动失败并返回错误'};
const harness = await readDocumentedMachine(document,{section:'任务 Harness 的宿主边界',labels:harnessLabels});
const entry = await readDocumentedMachine(document, {section:'从原消息到结果',labels:entryLabels});
const personalLabels = {PW01:'列出内置 Personal',PW02:'默认提交原消息',PW03:'提交到明确指定的工作区',
  PW04:'拒绝不可用的目标',PW05:'核对个人卡片提交'};
const personal = await readDocumentedMachine(document, {section:'Personal 默认路由',labels:personalLabels});
const binding = await readDocumentedMachine(document, {section:'绑定代次',labels:bindingLabels});
const shutdown = await readDocumentedMachine(document, {section:'退出与停止',labels:shutdownLabels});
const owner = await readDocumentedMachine(document, {section:'关闭失败后重试',labels:ownerLabels});
const reference = await readDocumentedMachine(new URL('../../../../docs/plugin/harness/agent-company/superagent-assistant-tools.md', import.meta.url),
  {section:'结果引用状态', labels:referenceLabels});
const toolsDocument = new URL('../../../../docs/plugin/harness/agent-company/superagent-tools.md', import.meta.url);
const childLabels = {SA01:'创建会话和保存委托',SA02:'拒绝越权委托',SA03:'向归属子会话补充消息',SA04:'模型返回或收到停止',SA05:'确认资源释放',SA06:'资源退出未确认'};
const shellLabels = {SJ01:'沙箱已启动',SJ02:'启动失败',SJ03:'前台读回结果',SJ04:'同一进程转入后台',SJ05:'回读结果并通知原会话',
  SJ06:'请求停止',SJ07:'核验进程树退出',SJ08:'拒绝其他会话访问',SJ09:'退出尚未确认',
  SJ10:'等待预算耗尽或要求后台',SJ11:'监督进程已创建',SJ12:'准备期间取消',SJ13:'准备失败并保留原因'};
const children = await readDocumentedMachine(toolsDocument,{section:'Worker 调度子 Agent',labels:childLabels});
const shell = await readDocumentedMachine(toolsDocument,{section:'SuperAgent 后台 Shell',labels:shellLabels});
const deliveryDocument=new URL('../../../../docs/plugin/harness/agent-company/superagent-conversation-delivery.md',import.meta.url);
const presentation=await readDocumentedMachine(deliveryDocument,{section:'任务结果摘要与播报',labels:{
  CX01:'生成任务结果摘要',CX02:'使用原始回复',CX03:'回读原设备历史',CX04:'回读原始回复',
  CX05:'首次按设置播报',CX06:'镜像或重送保持静音',CX07:'重送不重复播报',
}});
const names = ['original','registered','waiting','working','delivered','result-page','result-page-2','delivery-proof','reopened','reopened-proof','refused','refused-proof','bindings','shutdown','close-retry','replacement-close','result-reference','delegated-result','voice-result','summary-fallback'];
const observed = Object.fromEntries(await Promise.all(names.map(async name => [name, JSON.parse(await readFile(path.join(directory,name+'.json'),'utf8'))])));
observed['task-harness-close'] = JSON.parse(await readFile(path.join(directory,'task-harness-close.json'),'utf8'));
const personalProof = JSON.parse(await readFile(path.join(directory, 'personal-default.json'), 'utf8'));
const orcaTrial = JSON.parse(await readFile(path.join(directory, 'orca-release-trial.json'), 'utf8'));
const gitProof = JSON.parse(await readFile(path.join(directory, 'workspace-git.json'), 'utf8'));
const git = await readDocumentedMachine(toolsDocument, {section:'工作区 Git 准备', labels:{
  WG01:'识别已有工作区仓库', WG02:'初始化获准写入的工作区', WG03:'只读工作区无须写入',
  WG04:'授权或 Git 元数据无效', WG05:'核验准备命令留下的工单仓库',
  WG06:'初始化独立工单仓库并核验', WG07:'工单仓库核验失败',
}});

assert.equal(orcaTrial.goal, '@Knowledge 调查 Orca 这个 AI workflow 项目');
assert.equal(orcaTrial.view.triggers[0].preview, orcaTrial.brief);
assert(!orcaTrial.view.triggers[0].preview.includes(orcaTrial.goal));
assert.equal(orcaTrial.view.tickets[0].state, 'completed');
assert(orcaTrial.ready.pid > 0);
assert.equal(orcaTrial.exit.pid, orcaTrial.ready.pid);
assert.equal(orcaTrial.exit.processTreeExited, true);
assert.match(orcaTrial.source, /^Orca release fixture:/);
assert.equal(orcaTrial.artifact, orcaTrial.source);
assert(orcaTrial.conversation.includes(orcaTrial.source));
function step(model, event, inspect) {
  try { return {event, state:inspect()}; }
  catch (cause) { throw new Error(model.location(event) + ' — ' + cause.message, {cause}); }
}
const existingGit = () => step(git, 'WG01', () => {
  assert.equal(gitProof.preserved.workspaceHead.trim(), 'ref: refs/heads/existing');
  assert.deepEqual(gitProof.preserved.visibleNames, ['original.txt']);
  assert.deepEqual(gitProof.preserved.blockedPaths, ['.git']);
  assert.match(gitProof.linked.before, /^gitdir: /);
  assert.equal(gitProof.linked.after, gitProof.linked.before);
  assert.equal(gitProof.linked.exit, 1);
  return 'Bound';
});
const newTicketGit = (head, verify) => step(git, 'WG06', () => {
  assert.match(head, /^ref: refs\/heads\//);
  verify();
  return 'Ready';
});
const gitTraces = [
  [step(git, 'WG02', () => {
    assert.match(gitProof.initialized.workspaceHead, /^ref: refs\/heads\//);
    assert.equal(gitProof.initialized.staged, false);
    assert.equal(gitProof.initialized.original, 'untouched');
    return 'Bound';
  }), newTicketGit(gitProof.initialized.ticketHead, () => {
    assert.equal(gitProof.initialized.exit, 1);
    assert.equal(gitProof.initialized.treeExited, true);
  })],
  [step(git, 'WG03', () => {
    assert.equal(orcaTrial.sourceGit, false);
    return 'Bound';
  }), newTicketGit(orcaTrial.ticketHead, () => assert.equal(orcaTrial.exit.processTreeExited, true))],
  [existingGit(), step(git, 'WG05', () => {
    assert.equal(gitProof.preserved.ticketHead.trim(), 'ref: refs/heads/prepared-ticket');
    assert.equal(gitProof.preserved.exit, 1);
    return 'Ready';
  })],
  [step(git, 'WG04', () => {
    assert.equal(gitProof.invalidRoot.exit, 2);
    assert.equal(gitProof.invalidRoot.marker, 'invalid gitfile');
    assert.match(gitProof.invalidRoot.error, /Invalid Git metadata/);
    return 'Failed';
  })],
  [existingGit(), step(git, 'WG07', () => {
    assert.equal(gitProof.invalidTicket.exit, 0);
    assert.equal(gitProof.invalidTicket.head.trim(), 'ref: refs/heads/prepared-ticket');
    assert.match(gitProof.invalidTicket.error, /credential\.helper/);
    return 'Failed';
  })],
];
const gitEdges = git.machine.verifyCoverage(gitTraces);
function personalRoute(data) {
  const available = () => step(personal, 'PW01', () => {
    assert.deepEqual(data.directory.map(row => row.project), ['personal']);
    assert(data.directory[0].scope);
    return 'Available';
  });
  const traces = [
    [available(), step(personal, 'PW02', () => {
      assert.equal(data.personal.triggers.length, 1);
      assert.equal(data.personal.triggers[0].source, 'assistant');
      return 'Personal';
    }), step(personal, 'PW05', () => {
      assert.equal(data.personal.tickets[0].state, 'completed');
      assert.match(data.card, /personal-edit-proof/);
      assert(data.conversation.some(message => message.includes('个人卡片已保存')));
      return 'Saved';
    })],
    [available(), step(personal, 'PW04', () => {
      assert.equal(data.refused.triggers.length, 0);
      return 'Available';
    }), step(personal, 'PW03', () => {
      assert.equal(data.explicit.project, 'demo');
      assert.equal(data.explicit.triggerId, data.other.triggers[0].trigger_id);
      assert.notEqual(data.explicit.triggerId, data.personal.triggers[0].trigger_id);
      return 'Explicit';
    })],
  ];
  personal.machine.verifyCoverage(traces);
  return traces;
}
function entryState(value) {
  assert.equal(value.protocol, 'superagent-workspace-v1');
  if (value.tickets_total === 0) return value.triggers.length ? 'Recorded' : 'Open';
  return value.tickets[0].state === 'completed' && value.waiting_total === 0 ? 'Delivered' : 'Working';
}
function validate(data) {
  const trace = [];
  trace.push(step(entry,'DE01',() => {
    assert.equal(typeof data.original.id,'string');assert(data.original.id.length);
    assert.equal(typeof data.original.at,'number');
    assert.equal(data.registered.triggers.length,1);
    assert.equal(data.registered.triggers[0].preview,data.original.brief);
    assert(!data.registered.triggers[0].preview.includes(data.original.text));
    assert.equal(data.registered.triggers[0].source,'assistant');
    assert.equal(data.registered.triggers[0].human,true);
    return entryState(data.registered);
  }));
  trace.push(step(entry,'DE02',() => {
    assert.equal(data.waiting.master.exists,false);assert.equal(data.waiting.master.running,false);
    assert.equal(data.waiting.health.runtime.state,'paused');
    assert.equal(data.waiting.tickets_total,0);
    assert.equal(data.waiting.triggers[0].trigger_id,data.registered.triggers[0].trigger_id);
    return entryState(data.waiting);
  }));
  trace.push(step(entry,'DE03',() => {
    assert.equal(data.working.tickets_total,1);assert.equal(data.working.tickets[0].state,'working');
    assert.equal(data.working.tickets[0].worker.running,true);
    assert.equal(data.working.tickets[0].worker.turnStatus.state,'running');
    return entryState(data.working);
  }));
  trace.push(step(entry,'DE04',() => {
    const proof=data['delivery-proof'];
    assert.equal(proof.file,proof.input);assert(proof.file.endsWith('end-marker'));
    assert.deepEqual(proof.executions,['run']);assert.equal(proof.shellCalls,1);
    assert(proof.results.includes(proof.input));
    assert.equal(data.delivered.master.running,false);
    assert.equal(data.delivered.tickets[0].ticket_id,data.working.tickets[0].ticket_id);
    const page=data['result-page'],last=data['result-page-2'];
    assert.equal(typeof page.next_query,'string');assert.equal(last.next_query,null);
    assert.equal(page.text+last.text,proof.input);
    assert.equal(proof.legacy,'opaque-old-ticket-data');
    return entryState(data.delivered);
  }));
  trace.push(step(entry,'DE06',() => {
    const before=data['delivery-proof'],after=data['reopened-proof'];
    for(const field of ['file','executions','results','requests','shellCalls','legacy'])assert.deepEqual(after[field],before[field]);
    assert.equal(data.reopened.tickets[0].ticket_id,data.delivered.tickets[0].ticket_id);
    assert.equal(data.reopened.master.needsResume,false);
    return entryState(data.reopened);
  }));
  const refused=[step(entry,'DE05',() => {
    assert.equal(data['refused-proof'].failure,'IllegalArgumentException');
    assert.deepEqual(data['refused-proof'].results,[]);
    assert.equal(data.refused.waiting_total,0);
    return entryState(data.refused);
  })];
  entry.machine.verifyCoverage([trace,refused]);

  const ids=data.bindings;
  const bound=value=>typeof value==='string' && value.length>0 ? 'Bound' : 'Absent';
  const generations=[
    step(binding,'DBI01',()=>{assert.equal(ids.legacy,'opaque-old-ticket-data');return bound(ids.first)}),
    step(binding,'DBI02',()=>{assert.equal(ids.reopened,ids.first);return bound(ids.reopened)}),
    step(binding,'DBI03',()=>{assert.notEqual(ids.changed,ids.first);return bound(ids.changed)}),
    step(binding,'DBI04',()=>{assert.equal(ids.unbound,'');return bound(ids.unbound)}),
    step(binding,'DBI05',()=>{assert.notEqual(ids.rebound,ids.first);assert.notEqual(ids.rebound,ids.changed);return bound(ids.rebound)}),
  ];
  binding.machine.verifyCoverage([generations]);
  const stop=data.shutdown;
  const draining=()=>{
    assert.equal(stop.held.cancellation,'cancelled');assert.equal(stop.held.alive,true);
    assert.equal(stop.held.closedReceipt,false);assert.equal(stop.held.resultFile,false);
    return stop.held.alive && !stop.held.closedReceipt ? 'Draining':'Closed';
  };
  const stopping=[step(shutdown,'DS01',draining),step(shutdown,'DS02',draining),step(shutdown,'DS03',()=>{
    assert.equal(stop.aliveAfter,false);assert.equal(stop.closedReceipt,'closed');
    assert.equal(stop.resultFile,false);assert.equal(stop.executionsFile,false);
    return !stop.aliveAfter && stop.closedReceipt==='closed' ? 'Closed':'Draining';
  })];
  shutdown.machine.verifyCoverage([stopping]);
  const retry=data['close-retry'];
  const closure=[
    step(owner,'DO01',()=>{assert.equal(retry.firstFailure,'ModelFailure');assert.equal(retry.firstReleased,false);assert(retry.firstCloseCalls>=2);return 'Failed'}),
    step(owner,'DO02',()=>{assert.equal(retry.secondFailure,'ModelFailure');assert.equal(retry.secondReleased,false);assert(retry.secondCloseCalls>retry.firstCloseCalls);return 'Failed'}),
    step(owner,'DO03',()=>{
      assert.equal(retry.released,true);assert(retry.closeCalls>retry.secondCloseCalls);
      assert.deepEqual(retry.executions,['run']);assert.equal(retry.requestsBeforeReopen,retry.requestsAfterReopen);
      return retry.released ? 'Closed':'Failed';
    }),
  ];
  const replace=data['replacement-close'];
  const replacement=[
    step(owner,'DO01',()=>{assert.equal(replace.failure,'ModelFailure');assert(replace.attemptsBeforeReads>=2);return 'Failed'}),
    step(owner,'DO04',()=>{
      assert.notEqual(replace.original,replace.replacement);assert.equal(replace.readsRejected,3);
      assert.equal(replace.attemptsAfterReads,replace.attemptsBeforeReads);assert.equal(replace.releasedBeforeClose,false);return 'Failed';
    }),
    step(owner,'DO03',()=>{
      assert.equal(replace.released,true);assert(replace.finalCloseCalls>replace.attemptsBeforeReads);
      const {before,reopened}=replace;
      assert.equal(before.workspaceBinding,replace.original);assert.equal(reopened.workspaceBinding,replace.replacement);
      assert(before.workspaceIdentity);assert.equal(reopened.workspaceIdentity,before.workspaceIdentity);
      assert.equal(before.tickets_total,1);assert.equal(reopened.tickets_total,1);
      const originalTicket=before.tickets[0],reopenedTicket=reopened.tickets[0];
      assert(originalTicket.ticket_id);assert.equal(reopenedTicket.ticket_id,originalTicket.ticket_id);
      assert.equal(originalTicket.state,'completed');assert.equal(reopenedTicket.state,originalTicket.state);
      assert.equal(replace.requestsBeforeReopen,replace.requestsAfterReopen);assert.deepEqual(replace.executions,['run']);
      return replace.released?'Closed':'Failed';
    }),
  ];
  owner.machine.verifyCoverage([closure,replacement]);
  const result = data['result-reference'];
  const references = [
    [step(reference,'AR01',() => {
      assert.equal(result.reference.harnessId,'superagent');
      assert.equal(result.next.harnessId,result.reference.harnessId);
      assert.equal(result.next.workspaceIdentity,result.reference.workspaceIdentity);
      assert.equal(result.next.resource,result.first.next_query);
      assert.notEqual(result.oldScope,result.newScope);
      assert.equal(result.first.revision,result.second.revision);
      assert.equal(result.first.text + result.second.text,result.original);
      assert.equal(result.reopened.revision,result.second.revision);
      assert.equal(result.reopened.text,result.second.text);
      return 'Read';
    })],
    [step(reference,'AR02',() => {assert.equal(result.revoked,'工作区、卡库或授权已变化');return 'Refused';})],
    [step(reference,'AR03',() => {assert.equal(result.wrongWorkspace,'invalid_arguments');return 'Refused';})],
    [step(reference,'AR04',() => {assert.equal(result.unavailable,'Result harness is unavailable');return 'Refused';})],
  ];
  reference.machine.verifyCoverage(references);
  const delegated=data['delegated-result'];
  const {agents,releasedAgents,parentMessages,job,jobReady,jobExit}=delegated;
  const childTraces=agents.map(agent=>{
    const states=[
      step(children,'SA01',()=>{
        assert.equal(new Set(agents).size,2);assert(agent.startsWith('subagent-'));
        assert(delegated.originalId);assert.equal(delegated.workspaceId,'demo');assert.equal(delegated.otherTickets,0);
        return 'Running';
      }),
    ];
    if(agent===delegated.supplementSession)states.push(step(children,'SA03',()=>{
      assert.equal(delegated.supplementContent,'Confirm that you use the first row only.');
      return 'Running';
    }));
    states.push(step(children,'SA04',()=>{
      assert(parentMessages.some(text=>text.includes('Subagent '+agent+' completed.')));return 'Finishing';
    }),step(children,'SA05',()=>{assert(releasedAgents.includes(agent));return 'Released';}));
    children.machine.verifyTrace(states);
    return states;
  });
  assert(childTraces.some(trace=>trace.some(row=>row.event==='SA03')));
  const preparing=job.phase==='preparing';
  const jobTrace=[
    ...(preparing ? [
      step(shell,'SJ10',()=>{assert(job.job_id);assert.equal(job.status,'running');return 'Preparing';}),
      step(shell,'SJ11',()=>{assert(Number.isSafeInteger(jobReady.pid));assert.equal(jobReady.pid,jobExit.pid);return 'Background';}),
    ] : [
      step(shell,'SJ01',()=>{assert(Number.isSafeInteger(jobReady.pid));return 'Foreground';}),
      step(shell,'SJ04',()=>{assert(job.job_id);assert.equal(job.status,'running');assert.equal(jobReady.pid,jobExit.pid);return 'Background';}),
    ]),
    step(shell,'SJ05',()=>{
      assert.equal(jobExit.processTreeExited,true);
      assert(parentMessages.some(text=>text.includes('Shell job '+job.job_id+' ended.') && text.includes('source-marker 42')));
      assert.equal(delegated.result,'source-marker 42\n');
      assert(delegated.results.some(text=>text.includes('source-marker 42')));
      return 'Ended';
    }),
  ];
  shell.machine.verifyTrace(jobTrace);
  const voice=data['voice-result'],fallback=data['summary-fallback'];
  const voiceTrace=[
    step(presentation,'CX01',()=>{
      assert.match(voice.originMessageId,/^voice-[a-f0-9]{64}$/);
      assert.equal(voice.summaryRequest['用户需求'],voice.original);
      assert.equal(voice.summaryRequest['Chief回复'],data['delivery-proof'].input);
      return 'Prepared';
    }),
    step(presentation,'CX03',()=>{
      assert.equal(voice.report,data['delivery-proof'].input);
      assert(voice.history.includes(voice.report));
      assert.equal(voice.speech,voice.expected);
      assert.notEqual(voice.speech,voice.report);
      return 'Saved';
    }),
    step(presentation,'CX05',()=>{
      assert(voice.synthesis.join('').includes('语音摘要'));
      assert(voice.pcmBytes.length && voice.pcmBytes.every(count=>count>0));
      return 'Spoken';
    }),
    step(presentation,'CX07',()=>{
      assert.deepEqual(voice.publishedSpeechIds,[voice.deliveryId]);
      assert.equal(voice.history.filter(text=>text===voice.report).length,1);
      assert.equal(voice.summaryCalls,1);assert.equal(voice.originalCount,1);
      return 'Spoken';
    }),
  ];
  const fallbackTrace=[
    step(presentation,'CX02',()=>{assert.equal(fallback.summaryRequests,1);return 'Original';}),
    step(presentation,'CX04',()=>{
      assert.equal(fallback.report,data['delivery-proof'].input);
      assert.deepEqual(fallback.history.filter(text=>text===fallback.report),[fallback.report]);
      assert.equal(fallback.speech,'source-marker 中文 42');
      return 'Saved';
    }),
  ];
  presentation.machine.verifyTrace(voiceTrace);
  presentation.machine.verifyTrace(fallbackTrace);
  return {entry:[trace,refused],binding:[generations],shutdown:[stopping],owner:[closure,replacement],reference:references,
    nativeChildren:childTraces,nativeJobs:[jobTrace],presentation:[voiceTrace,fallbackTrace]};
}
const traces=validate(observed);
traces.personal = personalRoute(personalProof);
assert.throws(() => personalRoute({...personalProof, card: ''}), /PW05/);
function harnessTrace(data) {
  const evidence=data['task-harness-close'];
  const trace=[
    step(harness,'TH01',()=>{
      assert.equal(evidence.createsBeforeFirstClose,1);
      assert.equal(evidence.observations[0],'create:first');
      return 'Ready';
    }),
    step(harness,'TH02',()=>{
      assert.equal(evidence.entryClosedDuringStop,true);
      assert.deepEqual(evidence.observations.slice(0,2),['create:first','close requested']);
      return 'Stopping';
    }),
    step(harness,'TH04',()=>{
      assert.equal(evidence.closeRequestsBeforeConfirmation,1);
      assert.equal(evidence.creationsAfterFailedClose,1);
      assert.equal(evidence.currentErrorAfterFailedClose,'java.lang.IllegalStateException');
      assert.equal(evidence.oldInstanceIsCurrentAfterFailedClose,false);
      return 'Stopping';
    }),
    step(harness,'TH03',()=>{
      assert(evidence.closeConfirmed>=1);
      return 'Stopped';
    }),
    step(harness,'TH07',()=>{
      assert.equal(evidence.failures.length,2);
      for(const [index,phase] of ['persist','create'].entries()){
        const failure=evidence.failures[index];
        assert.equal(failure.phase,phase);
        assert.equal(failure.error,'java.lang.IllegalStateException');
        assert.equal(failure.hasCurrent,false);
        assert.equal(failure.sameErrorFromCurrent,true);
      }
      return 'Stopped';
    }),
    step(harness,'TH05',()=>{
      assert.equal(evidence.replacementCreatedAfterConfirmedClose,true);
      assert.equal(evidence.replacementRefreshed,true);
      return 'Ready';
    }),
    step(harness,'TH06',()=>{
      assert.equal(evidence.oldInstanceIsCurrentAfterReplacement,false);
      return 'Ready';
    }),
  ];
  harness.machine.verifyTrace(trace);
  harness.machine.verifyCoverage([trace]);
  return trace;
}
traces.harness = [harnessTrace(observed)];
const invalidHarness=structuredClone(observed);
invalidHarness['task-harness-close'].oldInstanceIsCurrentAfterReplacement=true;
assert.throws(()=>harnessTrace(invalidHarness),/TH06/);
const counterexamples=[
  ['DE01',x=>{x.original.brief='substituted brief'}],
  ['DE04',x=>{x['delivery-proof'].file=x['delivery-proof'].file.slice(0,-1)}],
  ['DE06',x=>{x['reopened-proof'].executions.push('run')}],
  ['DBI03',x=>{x.bindings.changed=x.bindings.first}],
  ['DS02',x=>{x.shutdown.held.closedReceipt=true}],
  ['DS03',x=>{delete x.shutdown.closedReceipt}],
  ['DO02',x=>{x['close-retry'].secondCloseCalls=x['close-retry'].firstCloseCalls}],
  ['DO03',x=>{x['close-retry'].released=false}],
  ['DO03',x=>{x['replacement-close'].reopened.tickets[0].ticket_id='different-ticket'}],
  ['DO03',x=>{x['replacement-close'].reopened.tickets[0].state='working'}],
  ['DO04',x=>{x['replacement-close'].readsRejected=0}],
  ['AR01',x=>{x['result-reference'].next.harnessId='replacement'}],
  ['AR02',x=>{delete x['result-reference'].revoked}],
  ['SA01',x=>{x['delegated-result'].otherTickets=1}],
  ['SA05',x=>{x['delegated-result'].releasedAgents=[]}],
  [observed['delegated-result'].job.phase==='preparing'?'SJ11':'SJ04',x=>{x['delegated-result'].jobReady.pid=0}],
  ['SJ05',x=>{delete x['delegated-result'].jobExit.processTreeExited}],
  ['CX01',x=>{x['voice-result'].summaryRequest['用户需求']='另一个原消息'}],
  ['CX05',x=>{x['voice-result'].pcmBytes=[]}],
  ['CX07',x=>{x['voice-result'].publishedSpeechIds.push('duplicate')}],
  ['CX04',x=>{x['summary-fallback'].history=[]}],
];
for(const [id,mutate] of counterexamples){
  const changed=structuredClone(observed);mutate(changed);
  assert.throws(()=>validate(changed),error=>error.message.includes(id==='DS02'?'DS01':id));
}
assert.throws(()=>entry.machine.verifyCoverage(traces.entry.map(trace=>trace.filter(x=>x.event!=='DE06'))),/DE06/);
await writeFile(output,JSON.stringify({passed:true,scope:'real desktop owner with controlled models and graceful child JVM shutdown',
  orcaReleaseTrial: {ticketState: orcaTrial.view.tickets[0].state, shellPid: orcaTrial.ready.pid, processTreeExited: orcaTrial.exit.processTreeExited},
  git: {edges: gitEdges, traces: gitTraces},
  edges:[...Object.keys(entryLabels),...Object.keys(bindingLabels),...Object.keys(shutdownLabels),...Object.keys(ownerLabels),...Object.keys(referenceLabels),...Object.keys(harnessLabels),...Object.keys(personalLabels)],traces,
  nativeEdges:[...new Set([...traces.nativeChildren,...traces.nativeJobs].flat().map(row=>row.event))],
  counterexamples:counterexamples.map(([id])=>id),missingEdgeRejected:true},null,2));
console.log('PASS desktop entry, workspace ownership, verified shutdown, result references and native delegation');
