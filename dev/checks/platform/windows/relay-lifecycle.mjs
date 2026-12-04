import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const labels={RL01:'显式启用',RL02:'监督进程异常退出后恢复',RL03:'子进程异常退出后恢复',RL04:'重复启动保持单实例',
  RL05:'主动停用并确认进程退出',RL06:'安装事务暂停',RL07:'同事务恢复且运行意图仍有效',RL08:'暂停期间停用后完成事务',RL09:'停用状态经过调度仍不启动'};
const {machine,location}=await readDocumentedMachine(new URL('../../../../platform/windows/public-sync/README.md',import.meta.url),
  {section:'Windows 转发服务生命周期',labels});
const report=JSON.parse((await readFile(process.argv[2],'utf8')).replace(/^\uFEFF/,''));
const nonempty=value=>typeof value==='string'&&value.trim().length>0;
assert.equal(report.status,'passed');
const traces=Array.isArray(report.traces)?report.traces:[];
assert.ok(traces.length>=3,'need independent traces for paused, stopped, and start/stop owners');
const owners=Array.isArray(report.owners)?report.owners:[];
assert.equal(owners.length,traces.length,'every trace needs an owner receipt');
assert.equal(new Set(owners.map(owner=>owner.install)).size,owners.length,'owners must use distinct installations');
assert.equal(new Set(owners.map(owner=>owner.name)).size,owners.length,'owners must have distinct names');
const ownerIndexes=new Set();
for(const owner of owners){
  assert.ok(nonempty(owner.name)&&nonempty(owner.install),'owner identity missing');
  assert.ok(Number.isInteger(owner.traceIndex)&&owner.traceIndex>=0&&owner.traceIndex<traces.length,'owner traceIndex out of range');
  ownerIndexes.add(owner.traceIndex);
}
assert.equal(ownerIndexes.size,traces.length,'owner traceIndex must cover exactly one trace each');
for(const trace of traces){
  assert.ok(Array.isArray(trace)&&trace.length,'trace is empty');
  assert.equal(trace[0].event,'RL01','each independent trace must begin with explicit enable');
  for(const row of trace){
    assert.equal(row.supervisors.length,row.state==='Running'?1:0,location(row.event));
    assert.equal(row.listeners.length,row.state==='Running'?1:0,location(row.event));
  }
  machine.verifyTrace(trace);
}
machine.verifyCoverage(traces);
const window=report.window;
assert.ok(window&&Number.isFinite(window.startMs)&&Number.isFinite(window.endMs),'shared observation window missing');
assert.ok(window.endMs-window.startMs>=65000,'shared window must be at least 65 seconds');
for(const name of ['A','C','D']) assert.ok(Number.isFinite(window.stableSeconds[name])&&window.stableSeconds[name]>=65,`owner ${name} was not stopped for the full window`);
const control=window.control;
assert.ok(control&&nonempty(control.name)&&nonempty(control.install)&&Number.isInteger(control.pid),'B control identity missing');
assert.ok(!owners.some(owner=>owner.install===control.install),'B control must use an independent installation');
const samples=window.samples;
assert.ok(Array.isArray(samples)&&samples.length>=2,'window samples missing');
let previous=window.startMs-1;
for(const sample of samples){
  assert.ok(Number.isFinite(sample.atMs),'sample timestamp missing');
  assert.ok(sample.atMs>=window.startMs&&sample.atMs<=window.endMs,'sample outside the shared window');
  assert.ok(sample.atMs>previous,'samples must be ordered without duplicate timestamps');
  assert.ok(sample.atMs-previous<=15000,'sampling gap exceeds the bounded observation interval');
  previous=sample.atMs;
  assert.ok(sample.aStopped&&sample.cStopped&&sample.dStopped,'a paused/stopped owner revived during the shared window');
  assert.ok(sample.bHealthy,'independent control was unhealthy during the shared window');
  assert.equal(sample.bPid,control.pid,'independent control restarted during the shared window');
}
assert.ok(samples[0].atMs<=window.startMs+15000,'window has no opening sample');
assert.ok(samples[samples.length-1].atMs>=window.endMs-15000,'window has no closing sample');
const foreign=report.foreignTokens;
assert.ok(Array.isArray(foreign)&&foreign.length===3,'foreign-token controls missing');
assert.deepEqual(new Set(foreign.map(row=>row.operation)),new Set(['Resume','Pause','Start']),'foreign controls must cover Resume, Pause and Start');
for(const row of foreign){assert.ok(nonempty(row.operation)&&row.refused&&row.ownerStateUnchanged,'foreign token changed the paused owner');}
const cleanup=report.cleanup;
assert.ok(cleanup&&cleanup.passed,'cleanup did not pass');
assert.ok(Array.isArray(cleanup.fixtures)&&cleanup.fixtures.length===owners.length+1,'cleanup receipts must cover A/B/C/D');
const expectedInstalls=new Set([...owners.map(owner=>owner.install),control.install]);
assert.equal(new Set(cleanup.fixtures.map(item=>item.install)).size,cleanup.fixtures.length,'cleanup fixture identity duplicated');
assert.deepEqual(new Set(cleanup.fixtures.map(item=>item.install)),expectedInstalls,'cleanup fixture coverage does not match A/B/C/D');
const detailedLeftovers=[],detailedErrors=[];
for(const item of cleanup.fixtures){
  assert.ok(nonempty(item.install)&&Array.isArray(item.leftovers)&&Array.isArray(item.errors||[]),'cleanup fixture receipt malformed');
  assert.equal(item.leftovers.length,0,`cleanup leftover for ${item.install}: ${item.leftovers.join(',')}`);
  assert.equal((item.errors||[]).length,0,`cleanup error for ${item.install}`);
  detailedLeftovers.push(...item.leftovers);detailedErrors.push(...(item.errors||[]));
}
assert.deepEqual(cleanup.leftovers,detailedLeftovers,'aggregate cleanup leftovers disagree with fixtures');
assert.deepEqual(cleanup.errors||[],detailedErrors,'aggregate cleanup errors disagree with fixtures');
assert.equal(cleanup.leftovers.length,0,'cleanup leftovers remain');
assert.equal((cleanup.errors||[]).length,0,'cleanup errors remain');
if(report.schema>=3){
  const task=/^Reduction-PublicPhoneSync-[a-f0-9]{64}$/;
  const hash=/^[a-f0-9]{64}$/;
  for(const owner of owners){
    assert.match(owner.taskName||'',task,`owner ${owner.name} task identity missing or foreign`);
    assert.match(owner.identity||'',hash,`owner ${owner.name} identity missing`);
    assert.ok(nonempty(owner.taskState)&&owner.taskState!=='Absent',`owner ${owner.name} task state missing`);
    assert.ok(['Running','Stopped'].includes(owner.desired),`owner ${owner.name} desired state missing`);
  }
  assert.equal(new Set(owners.map(owner=>owner.taskName)).size,owners.length,'owner task identities must be distinct');
  assert.equal(new Set(owners.map(owner=>owner.identity)).size,owners.length,'owner identities must be distinct');
  const byName=Object.fromEntries(owners.map(owner=>[owner.name,owner]));
  assert.equal(byName.A.desired,'Running','A must remain intent-running while paused');
  assert.ok(nonempty(byName.A.pauseToken)&&byName.A.pause===byName.A.pauseToken,'A pause token evidence missing');
  assert.equal(byName.C.desired,'Stopped','C must remain stopped in the shared window');
  assert.equal(byName.D.desired,'Stopped','D must remain stopped in the shared window');
  assert.match(control.taskName||'',task,'B control task identity missing');
  assert.match(control.identity||'',hash,'B control identity missing');
  assert.ok(nonempty(control.taskState)&&control.taskState!=='Absent','B control task state missing');
  window.pausedToken=window.pausedToken||byName.A.pauseToken;
  assert.equal(window.pausedToken,byName.A.pauseToken,'window pause token does not bind A');
  const budget=window.observationBudget;
  assert.ok(budget&&Number.isInteger(budget.sampleCount)&&budget.sampleCount===samples.length,'observation budget sample count mismatch');
  assert.ok(budget.cimCallsPerTick===1&&budget.tcpCallsPerTick===1&&budget.healthCallsPerTick===1,'sampling must batch one CIM/TCP/health call per tick');
  assert.ok(Number.isFinite(budget.maxGapMs)&&Number.isFinite(budget.maxCollectionMs),'observation budget missing');
  const observedMax=Math.max(...samples.slice(1).map((sample,index)=>sample.atMs-samples[index].atMs));
  assert.equal(budget.maxGapMs,observedMax,'observation budget maxGapMs disagrees with samples');
  assert.ok(observedMax<=budget.intervalMs+budget.maxCollectionMs+2000,'sample gap exceeds schedule plus measured collection cost');
  assert.ok(samples.length>=10,'too few samples to cover the 65s window');
  assert.ok(budget.maxGapMs<=15000,'sampling blind interval remains too large');
  for(const sample of samples){
    assert.ok(Array.isArray(sample.aSsh)&&Array.isArray(sample.cSsh)&&Array.isArray(sample.dSsh)&&Array.isArray(sample.bSsh),'SSH ownership observation missing');
    assert.equal(sample.aSsh.length,0,'paused A has an SSH child');
    assert.equal(sample.cSsh.length,0,'stopped C has an SSH child');
    assert.equal(sample.dSsh.length,0,'stopped D has an SSH child');
    assert.ok(sample.bSsh.length<=1,'B control SSH child duplicated');
  }
  for(const item of cleanup.fixtures){
    assert.match(item.taskName||'',task,`cleanup task identity missing for ${item.install}`);
    assert.equal(item.taskRemoved,true,`scheduled task removal not proven for ${item.install}`);
    assert.ok(Array.isArray(item.ssh)&&item.ssh.length===0,`SSH leftover for ${item.install}`);
    assert.equal(item.supervisors.length,0,`supervisor leftover for ${item.install}`);
    assert.equal(item.listeners.length,0,`listener leftover for ${item.install}`);
  }
}
// Newer reports carry the supervisor's own status observations. They are additive evidence:
// old reports without them still validate, and the process/socket observations above remain
// the independent proof that the status is not just a self-report.
const relayStatus=report.relayStatus;
if(relayStatus!==undefined){
  assert.ok(Array.isArray(relayStatus),'relay status evidence must be an array');
  for(const row of relayStatus){
    assert.ok(nonempty(row.event),'relay status evidence event missing');
    assert.ok(Number.isFinite(row.atMs),'relay status evidence timestamp missing');
    if(row.error!==undefined){assert.ok(nonempty(row.error),'relay status evidence error missing');continue;}
    const state=row.status;
    assert.ok(state&&state.schema===1,'relay status schema missing');
    assert.ok(['Running','Stopped'].includes(state.desired),'relay status desired missing');
    assert.equal(typeof state.paused,'boolean','relay status paused missing');
    for(const role of ['listener','tunnel']){
      const child=state[role];
      assert.ok(child&&['absent','running','ready','exited'].includes(child.state),`relay status ${role} state missing`);
      assert.ok(Number.isInteger(child.starts)&&child.starts>=0,`relay status ${role} starts missing`);
      if(child.state!=='absent') assert.ok(Number.isInteger(child.pid)&&child.pid>0,`relay status ${role} pid missing`);
      if(child.lastExit!==undefined&&child.lastExit!==null){
        assert.ok(nonempty(child.lastExit.at),`relay status ${role} lastExit.at missing`);
      }
    }
    if(state.supervisor!==null){
      assert.ok(Number.isInteger(state.supervisor.pid)&&state.supervisor.pid>0,'relay status supervisor pid missing');
      assert.ok(nonempty(state.supervisor.startedAt),'relay status supervisor startedAt missing');
    }
  }
}
const primary=traces[0];
assert.throws(()=>machine.verifyTrace(primary.map(row=>row.event==='RL02'?{...row,state:'Stopped'}:row)),/RL02/);
assert.throws(()=>machine.verifyCoverage([primary.filter(row=>row.event!=='RL03')]),/RL03/);
assert.throws(()=>machine.verifyCoverage([traces[0]]),/RL01|RL02|RL03|RL04|RL05|RL06|RL07|RL08|RL09/);
console.log('PASS RL01–RL09 actual process observations across independent fixtures, sampled 65s window, and negative controls');
