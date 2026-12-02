import assert from 'node:assert/strict';
import {readFile,writeFile,mkdir} from 'node:fs/promises';
import path from 'node:path';
import {createHash} from 'node:crypto';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const [directory,output]=process.argv.slice(2);
assert(directory&&output,'Use <management evidence directory> <report.json>');
const read=async name=>JSON.parse(await readFile(path.join(directory,name),'utf8'));
const referenceUrl=new URL('../../../../../tests/plugin/harness/superagent/runtime/resources/superagent/management-reference.json',import.meta.url);
const referenceText=await readFile(referenceUrl,'utf8');
const reference=JSON.parse(referenceText);
const lock=JSON.parse(await readFile(new URL('./management-reference-lock.json',import.meta.url),'utf8'));
assert.equal(createHash('sha256').update(referenceText).digest('hex'),lock.fixtureSha256,'Pinned oracle fixture changed');
assert.equal(reference.upstream,lock.upstream);
assert.deepEqual(reference.files,lock.files);
const labels={HA01:'匹配原型路由',HA02:'未知路由或路径编码错误',HA03:'原Store视图读回',HA04:'原服务完成操作',
 HA05:'参数错误',HA06:'原记录缺失或领域拒绝',HA07:'设置或提示词版本冲突',HA08:'宿主能力失败'};
const {machine}=await readDocumentedMachine(new URL('../../../../../docs/plugin/harness/agent-company/superagent-management-api.md',import.meta.url),
 {section:'请求处理',labels});
const views=[];
for(let index=0;index<reference.cases.length;index++){
 const value=await read('view-'+String(index).padStart(2,'0')+'.json');
 assert.equal(value.index,index);assert.equal(value.difference,null);
 assert.deepEqual(value.expected,reference.cases[index].expected);
 assert.deepEqual(value.actual,value.expected,value.scenario);
 views.push(value);
}
const all=await read('api-all-routes.json');
const failures=await read('api-failures.json');
const query=await read('api-query.json');
const authority=await read('api-catalog-authority.json');
const expectedRoutes=['GET state','GET overview','GET search','GET sources','GET settings','POST sources/:id/labels','GET threads',
 'GET threads/:key','POST threads/:key/unsubscribe','POST triggers/:id/requeue','GET decisions','POST decisions/:id/dismiss',
 'GET tickets','GET tickets/:id','POST tickets/:id/retry','POST tickets/:id/stop','POST executor/pause','PUT settings/:block',
 'GET policy/history','POST policy-sync/:id','POST setup/check','GET models','GET prompts','PUT prompts','POST prompts/preview'];
function verifyOperations(result){
 assert.deepEqual([...new Set(result.observations.map(x=>x.route))].sort(),expectedRoutes.toSorted());
 result.observations.forEach(x=>assert.equal(x.status,200,x.route));
 const p=result.proof;
 assert.equal(p.assignmentCountAfterRetry,p.assignmentCountBeforeRetry+1);
 assert.equal(p.endedBy,'human');assert.equal(p.paused,true);assert.equal(p.timeoutSeconds,180);
 assert.equal(p.promptRevision,1);assert.equal(p.promptNoticePending,true);
 assert.equal(p.sourceLabelsReads,1);assert.equal(p.sourceSyncReads,1);assert.equal(p.automaticModelRequests,0);
 const saved=result.observations.find(x=>x.route==='PUT prompts').body;
 assert.equal(saved.revision,p.promptRevision);assert.equal(saved.context_delivery,'pending');
}
verifyOperations(all);
function verifyFailures(result){
 const rows=result.observations;
 const get=(method,predicate)=>rows.find(x=>x.method===method&&(typeof predicate==='string'?x.path===predicate:predicate(x)));
 assert.deepEqual(get('GET','nothing/here').body,{error:'Unknown operation'});
 assert.equal(get('GET','nothing/here').status,404);
 assert.equal(get('POST','tickets/t9/retry').status,404);
 assert.equal(get('POST','triggers/missing/requeue').status,404);
 assert.equal(get('POST','triggers/missing/requeue').body.code,'unknownTrigger');
 assert.equal(get('PUT','settings/eval').status,409);
 assert.equal(get('PUT','prompts').status,409);
 assert.equal(get('GET','models').status,500);
 assert.equal(get('GET','models').body.error,'model catalog unavailable');
 assert(rows.some(x=>x.status===400&&x.body.issues?.some(i=>i.path==='paused')));
 assert(rows.some(x=>x.status===400&&x.body.error==='Request exceeds 131072 bytes'));
 assert.equal(result.proof.settingsUnchanged,true);assert.equal(result.proof.promptRevision,0);
}
verifyFailures(failures);
assert.equal(query.proof.encodedThread,'assistant:room/one');
assert.equal(query.proof.savedPromptRevision,1);
assert.equal(authority.proof.controlDrainedBeforeCompletion,true);
assert.equal(authority.proof.oldCatalogReturned,false);
function trace(row){
 if(row.body.error==='Unknown operation'||row.body.error==='A path segment has a malformed escape')return [{event:'HA02',state:'Rejected'}];
 const end=row.status===200?(row.method==='GET'?['HA03','Read']:['HA04','Written']):
 row.status===409?['HA07','Rejected']:row.status===500?['HA08','Rejected']:
 row.status===404||row.body.code?['HA06','Rejected']:['HA05','Rejected'];
 return [{event:'HA01',state:'Routed'},{event:end[0],state:end[1]}];
}
const traces=[...all.observations,...failures.observations,...query.observations].map(trace);
traces.forEach(x=>machine.verifyTrace(x));machine.verifyCoverage(traces);
const falseSuccess=structuredClone(failures);falseSuccess.observations.find(x=>x.path==='prompts').status=200;
assert.throws(()=>verifyFailures(falseSuccess));
const missing=structuredClone(all);missing.observations=missing.observations.filter(x=>x.route!=='POST tickets/:id/stop');
assert.throws(()=>verifyOperations(missing));
const fakeCommit=structuredClone(all);fakeCommit.proof.assignmentCountAfterRetry=fakeCommit.proof.assignmentCountBeforeRetry;
assert.throws(()=>verifyOperations(fakeCommit));
const changed=structuredClone(views.find(x=>x.actual.timeline));changed.actual.timeline.reverse();
assert.throws(()=>assert.deepEqual(changed.actual,changed.expected));
await mkdir(path.dirname(output),{recursive:true});
await writeFile(output,JSON.stringify({passed:true,upstream:reference.upstream,views:views.length,routes:expectedRoutes.length,
 edges:Object.keys(labels),requests:traces.length,negativeControls:['false-conflict-success','missing-route','no-retry-mutation','timeline-reordered'],
 limits:['Common API fixture; not a Desktop/Phone authentication or same-origin test','External model/source ports are explicit fixtures; no model inference'],
},null,2)+'\n');
console.log('PASS management: pinned SQLite views, all 25 operations, HA01–HA08 and negative controls');
