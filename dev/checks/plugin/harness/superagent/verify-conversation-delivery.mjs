import assert from 'node:assert/strict';
import {readFile,writeFile} from 'node:fs/promises';
import {pathToFileURL} from 'node:url';
import {createHash} from 'node:crypto';
import {repositoryRoot} from '../../../support/repository.cjs';
const root=repositoryRoot(import.meta.url),folder=process.argv[2];
assert(folder,'Usage: node verify-conversation-delivery.mjs <evidence-directory>');
const document=root+'/docs/plugin/harness/agent-company/superagent-conversation-delivery.md';
const {readDocumentedMachine}=await import(pathToFileURL(root+'/dev/checks/support/model/documented-machine.mjs').href);
const source=await readDocumentedMachine(document,{section:'传输状态证据',labels:{
 CD01:'核验排队',CD02:'身份拒绝',CD03:'提供要约',CD04:'桌面先存',CD05:'主端回执',
 CD06:'发出前撤回',CD07:'在途撤回',CD08:'运行停止',CD09:'重开要约',CD10:'复用旧回执',CD11:'发起端补收'
}});
const confirmation=await readDocumentedMachine(document,{section:'Core 回填证据',labels:{
 CC01:'Core 提交',CC02:'Core 失败',CC03:'标记失败',CC04:'重开回填'
}});
const files={};
async function read(name){const raw=await readFile(folder+'/'+name+'.json','utf8');files[name]=createHash('sha256').update(raw).digest('hex');return JSON.parse(raw)}
const pending=await read('source-pending'),offered=await read('queued');
assert.equal(pending.facts.deliveryId,offered.facts.deliveryId);assert.equal(pending.core.status,'pending');
assert.equal(pending.futureDone,false);assert.equal(pending.facts.offered,false);assert.equal(pending.facts.historySaved,false);
assert.equal(offered.facts.legacyAcknowledged,true);assert.equal(offered.futureDone,false);assert.equal(offered.facts.historySaved,false);
const traces=[[{event:'CD01',state:pending.core.status==='pending'&&!pending.futureDone?'Pending':'Rejected'},
 {event:'CD03',state:offered.facts.offered?'Offered':'Rejected'}]];
const denied=await read('source-rejected');assert(denied.error.includes('IllegalArgumentException'));assert.equal(denied.facts.historySaved,false);
traces.push([{event:'CD02',state:denied.error?'Rejected':'Pending'}]);
const phoneStart=await read('phone-pending'),phoneOffer=await read('phone-offered'),mirror=await read('phone-mirrored'),phoneSaved=await read('phone-confirmed');
assert.equal(phoneStart.facts.deliveryId,phoneOffer.facts.deliveryId);assert.equal(phoneOffer.facts.deliveryId,mirror.facts.deliveryId);assert.equal(mirror.facts.deliveryId,phoneSaved.facts.deliveryId);
assert.equal(phoneStart.futureDone,false);assert.equal(phoneOffer.facts.historySaved,false);assert.equal(mirror.announcements,0);assert.equal(mirror.futureDone,true);assert.equal(mirror.facts.historySaved,true);
assert(mirror.history.some(row=>row.id==='workspace-result-'+mirror.facts.deliveryId || row.id==='chief-result-'+mirror.facts.deliveryId));
assert(phoneSaved.facts.historySaved&&phoneSaved.futureDone);
traces.push([{event:'CD01',state:!phoneStart.futureDone?'Pending':'Rejected'},
 {event:'CD03',state:phoneOffer.facts.offered?'Offered':'Rejected'},
 {event:'CD04',state:mirror.facts.historySaved&&mirror.futureDone?'Saved':'Offered'},
 {event:'CD11',state:phoneSaved.facts.historySaved&&phoneSaved.core.status==='sent'&&phoneSaved.applied===1?'Confirmed':'Saved'}]);
const withdrawn=await read('withdraw-before-offer');assert(withdrawn.coreAbsent);assert(!withdrawn.facts.offered&&!withdrawn.facts.historySaved);
traces.push([{event:'CD01',state:withdrawn.events.some(e=>e.type==='source.message.queued')?'Pending':'Rejected'},
 {event:'CD06',state:withdrawn.coreAbsent&&!withdrawn.facts.offered?'Rejected':'Offered'}]);
const inFlight=await read('withdraw-in-flight'),late=await read('late-ack');
assert.equal(inFlight.facts.deliveryId,late.facts.deliveryId);assert(inFlight.coreAbsent&&inFlight.facts.offered);assert.equal(late.core.status,'sent');
traces.push([{event:'CD01',state:inFlight.events.some(e=>e.type==='source.message.queued')?'Pending':'Rejected'},
 {event:'CD03',state:inFlight.facts.offered?'Offered':'Rejected'},
 {event:'CD07',state:inFlight.coreAbsent&&!inFlight.facts.historySaved?'Offered':'Confirmed'},
 {event:'CD05',state:late.facts.historySaved?'Confirmed':'Offered'}]);
const stopped=await read('runtime-stopped'),reopened=await read('runtime-reopened'),recovered=await read('reopened-late-ack');
assert.equal(stopped.id,reopened.facts.deliveryId);assert(stopped.persistedOfferCount>0);assert(stopped.lifetimeCancelled);assert(!reopened.lifetimeCancelled&&reopened.coreAbsent);
traces.push([{event:'CD01',state:stopped.events.some(e=>e.type==='source.message.queued')?'Pending':'Rejected'},
 {event:'CD03',state:stopped.persistedOfferCount>0?'Offered':'Rejected'},
 {event:'CD08',state:stopped.lifetimeCancelled?'Stopped':'Offered'},
 {event:'CD09',state:!reopened.lifetimeCancelled&&reopened.facts.offered?'Offered':'Stopped'},
 {event:'CD05',state:recovered.core.status==='sent'?'Confirmed':'Offered'}]);
const reuse=await read('confirmed-reuse');assert.equal(reuse.announcements,1);assert.equal(reuse.rows.filter(row=>(/^(?:chief|workspace)-result-/.test(row.id))).length,1);
traces.push([{event:'CD10',state:reuse.futureDone&&reuse.result==='sent'?'Confirmed':'Pending'}]);
const sourceCoverage=source.machine.verifyCoverage(traces);
const failed=await read('core-confirmation-failed'),unmarked=await read('core-committed-hub-pending'),applied=await read('confirmation-replayed');
assert(failed.facts.historySaved&&failed.coreAbsent);assert.equal(failed.applied,0);
assert.equal(unmarked.core.status,'sent');assert.equal(unmarked.applied,0);
assert.equal(applied.core.status,'sent');assert.equal(applied.applied,1);assert.equal(applied.announcements,1);
const backfill=[
 [{event:'CC01',state:late.core.status==='sent'&&late.applied===1?'Applied':'Pending'}],
 [{event:'CC02',state:failed.applied===0&&failed.coreAbsent?'Pending':'Applied'}],
 [{event:'CC03',state:unmarked.core.status==='sent'&&unmarked.applied===0?'Pending':'Applied'},
  {event:'CC04',state:applied.core.status==='sent'&&applied.applied===1?'Applied':'Pending'}]
];
const backfillCoverage=confirmation.machine.verifyCoverage(backfill);
const tampered=structuredClone(traces[2]);tampered[2].state='Offered';
assert.throws(()=>source.machine.verifyTrace(tampered),/observed/);
assert.throws(()=>source.machine.verifyCoverage(traces.filter(trace=>!trace.some(s=>s.event==='CD10'))),/Unobserved reachable transitions/);
assert.throws(()=>confirmation.machine.verifyTrace([{event:'CC03',state:'Applied'}]),/observed/);
assert.throws(()=>confirmation.machine.verifyCoverage(backfill.slice(0,2)),/Unobserved reachable transitions/);
const crash=await read('process-recovery');assert(crash.childExited);assert.equal(crash.core.status,'sent');
const pages=await read('confirmation-pages');assert.equal(pages.confirmed,10);assert(pages.firstCursor>0);
const cleanup=await readDocumentedMachine(document,{section:'关闭状态证据',labels:{
 CL01:'开始关闭',CL02:'并发等待',CL03:'数据库关闭失败',CL04:'注销失败仍清理',CL05:'重试剩余阶段',CL06:'实际清理完成',CL07:'重复关闭'
}});
const retry=await read('close-retry'),concurrent=await read('close-concurrent-false'),concurrentFailed=await read('close-concurrent-true');
const registration=await read('close-registration'),detached=await read('close-registration-after');
assert(retry.firstNativeOpen&&retry.schemaVersion===1&&retry.nativeClosed&&retry.readRejected&&retry.attempts===2);
for(const row of [concurrent,concurrentFailed])assert(row.blockedOpen&&row.newCallRejected&&!row.returnedBeforeRelease&&row.nativeClosed&&row.attemptsBeforeRetry===1);
assert(!concurrent.firstFailed&&!concurrent.secondFailed&&concurrent.closedBeforeRetry&&concurrent.attempts===1);
assert(concurrentFailed.firstFailed&&concurrentFailed.secondFailed&&concurrentFailed.sameFailure&&!concurrentFailed.closedBeforeRetry&&concurrentFailed.attempts===2);
assert(registration.blockedOpen&&registration.newCallRejected&&registration.waitsCancelled&&registration.attemptedDatabase===1&&registration.suppressed===1&&registration.registrations===2&&registration.attempts===2&&registration.nativeClosed);
assert(detached.waitsCancelled&&detached.closedBeforeRetry&&detached.registrations===2&&detached.attempts===1&&detached.nativeClosed);
const closing=row=>({event:'CL01',state:row.newCallRejected&&row.blockedOpen?'Closing':'Closed'});
const closeTraces=[
 [closing(concurrent),{event:'CL02',state:concurrent.returnedBeforeRelease?'Closed':'Closing'},
  {event:'CL06',state:concurrent.closedBeforeRetry?'Closed':'Retryable'},{event:'CL07',state:concurrent.nativeClosed&&concurrent.attempts===1?'Closed':'Closing'}],
 [closing(concurrentFailed),{event:'CL02',state:concurrentFailed.returnedBeforeRelease?'Closed':'Closing'},
  {event:'CL03',state:concurrentFailed.firstFailed&&concurrentFailed.secondFailed&&!concurrentFailed.closedBeforeRetry?'Retryable':'Closed'},
  {event:'CL05',state:concurrentFailed.nativeClosed&&concurrentFailed.attempts===2?'Closed':'Retryable'}],
 [closing(registration),{event:'CL04',state:registration.waitsCancelled&&registration.attemptedDatabase===1&&registration.suppressed===1?'Retryable':'Closing'},
  {event:'CL05',state:registration.nativeClosed&&registration.registrations===2?'Closed':'Retryable'}]
];
const cleanupCoverage=cleanup.machine.verifyCoverage(closeTraces);
const closeTampered=structuredClone(closeTraces[0]);closeTampered[1].state='Closed';
assert.throws(()=>cleanup.machine.verifyTrace(closeTampered),/CL02/);
assert.throws(()=>cleanup.machine.verifyCoverage(closeTraces.slice(0,2)),/CL04/);
const prepared=await read('prepared-phone-result');
function verifyPrepared(p) {
 assert.equal(p.event.summary,p.original);
 assert.equal(p.core.text,p.original);
 assert.equal(p.core.status,'sent');
 assert(p.event.assistantSummary && p.event.assistantSummary!==p.original);
 assert.equal(p.receipt.outcome,'saved');assert.equal(p.receipt.displayed,p.rendered);
 assert(p.rendered.includes('校核摘要。')&&p.rendered.includes('#card=evidence')&&!p.rendered.includes('#card=forged'));
 assert.equal(p.primaryAnnouncements,1);assert.equal(p.mirrorAnnouncements,0);
}
verifyPrepared(prepared);
const repeatedSpeech=structuredClone(prepared);repeatedSpeech.mirrorAnnouncements=1;
assert.throws(()=>verifyPrepared(repeatedSpeech));
const report={cleanupCoverage,closeTraces,status:'passed',sourceCoverage,backfillCoverage,traces,backfill,tamperingRejected:true,missingEdgesRejected:true,
 preparedPhoneResult:true,
 realProcessRecovery:true,boundedStableCursor:true,documentSha256:createHash('sha256').update(await readFile(document)).digest('hex'),files};
await writeFile(folder+'/state-result.json',JSON.stringify(report,null,2));
console.log(JSON.stringify({status:'passed',sourceEdges:sourceCoverage.length,confirmationEdges:backfillCoverage.length,cleanupEdges:cleanupCoverage.length}));
