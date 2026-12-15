import test,{after} from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import path from 'node:path';
import {evaluatePerformance,formatMarkdown,formatConsole,formatJson,percentile} from './evaluator.mjs';
import {PERFORMANCE_BUDGETS as B} from './budgets.mjs';

const evidence={probeActive:true,stimulusCount:1,nativeObservation:true,taskAttributed:true};
const value=(observedValue,unit='count')=>({unit,observationStatus:'observed',sampleCount:1,observedValue,evidence:{...evidence}});
const samples=(values,unit='ms')=>({unit,observationStatus:'observed',sampleCount:values.length,samples:values,evidence:{...evidence}});
function scenario(id,producer,metrics,workload={},name=id){
 return {id,producer,name,workload,correctness:{checks:[{name:'synthetic unit fixture consistency',passed:true}]},metrics};
}
function suite(){
 const cases=[
  scenario('P1','browser',{handlerMs:samples([1,1.5]),syncBridgeCalls:value(0),draftCalls:value(3),chatPageStateCalls:value(0)},{durationMs:1000}),
  scenario('P2','browser',{handlerMs:samples([3,3.5]),hashBytes:value(2000,'bytes'),storageReads:value(4),storageWrites:value(2)},{durationMs:1000,finalUtf8Bytes:1000}),
  scenario('P3','browser',{taskMs:samples([4,49,50]),addedNodes:value(8),removedNodes:value(0),mutationTextBytes:value(2000,'bytes'),processedCodeUnits:value(2000),scrollHeightReads:value(2)},{chunks:2,finalUtf8Bytes:1000,appendedCodeUnits:1000}),
  scenario('P4','browser',{newNodes:value(0),digestCalls:value(20)},{messages:20}),
  scenario('P5','browser',{handlerMs:samples([2,3]),forcedLayoutMs:samples([1,1.5])}),
  scenario('P6','browser',{changedRows:value(2),bridgeCalls:value(1)},{changed:2}),
  ...[100,10000].map(n=>scenario('P7','native',{batchNs:samples([n*10000,n*10000],'ns'),appForceCalls:value(0),appFdSyncCalls:value(1),osFsyncCalls:value(1),osFdatasyncCalls:value(0),indexWritesCompleted:value(1),evidenceFilesCreated:value(1)},{events:n,fixedStartupEvidenceFiles:0},'batch-'+n)),
  {...scenario('P7','native',{appForceCalls:value(0),appFdSyncCalls:value(1),osFsyncCalls:value(1),osFdatasyncCalls:value(0),indexWritesCompleted:value(1),evidenceFilesCreated:value(1)},{draftEvents:1},'draft-save'),facet:'draft-save'},
  ...[20,100].map(n=>scenario('P8','native',{ackNs:samples([n===20?1000000:1500000],'ns'),historyJsonCalls:value(0),historyEncodes:value(0),bodyDigestCalls:value(n===20?1:0)},{historyMessages:n,bodyUtf8Bytes:1024,bodySha256:'b'.repeat(64)},'ack-'+n)),
  scenario('P9','browser',{loadCalls:value(2),saveCalls:value(1)}),
  scenario('P10','browser',{readyInputMs:samples([1,1]),bridgeCalls:value(0)},{messages:20},'frozen-comparison'),
  scenario('P11','browser',{containerBytes:value(1200,'bytes'),pendingEvents:samples([0,1,2,0],'count')},{payloadUtf8Bytes:1000,keys:10},'container'),
  scenario('P11','native',{pendingEvents:samples([0,1,2,1,0],'count')},{submitted:3},'outbox'),
  scenario('P12','browser',{syncBridgeCalls:value(0),flushCalls:value(0)}),
  scenario('P12','native',{fsyncCalls:value(0)},{},'native same task'),
  {...scenario('P13','browser',{handlerCalls:value(40),viewportFitCalls:value(21),chatPageStateCalls:value(0),layoutCount:value(95),layoutRecalcs:value(195),maxTaskMs:samples([20]),longTaskMs:samples([0])},{steps:20,messages:100,cards:300},'resize-long-card'),facet:'resize'},
  {...scenario('P13','browser',{handlerCalls:value(80),viewportFitCalls:value(21),chatPageStateCalls:value(0),layoutCount:value(99),layoutRecalcs:value(203),maxTaskMs:samples([20]),longTaskMs:samples([0])},{steps:20,messages:100,cards:300,pdfPages:2},'resize-pdf-card'),facet:'resize-pdf'},
  {...scenario('P13','browser',{handlerCalls:value(0),viewportFitCalls:value(0),chatPageStateCalls:value(0),layoutCount:value(4),layoutRecalcs:value(21),maxTaskMs:samples([20]),longTaskMs:samples([0])},{toggles:2,messages:100,cards:300},'toggle-long-card'),facet:'toggle'}
 ];
 const referenceCases=[scenario('P10','browser',{readyInputMs:samples([1.2,1.2]),bridgeCalls:value(0)},{messages:20},'frozen-comparison')];
 return {schema:2,cases,referenceCases,environment:{kind:'synthetic evaluator unit inputs, not production measurements'},
  reference:{frozen:true,sha256:'a'.repeat(64),verifiedSha256:'a'.repeat(64)}};
}
const find=(s,id,producer)=>s.cases.find(c=>c.id===id&&(!producer||c.producer===producer));
const failures=(r,id,key)=>r.rows.filter(x=>x.id===id&&(!key||x.metric===key)&&!['passed','observed'].includes(x.status));
const controlReports=[];
function rejected(name,mutate,id,key){
 const input=suite();mutate(input);const report=evaluatePerformance(input);
 assert.equal(report.status,'failed',name);assert(failures(report,id,key).length,name+' must reject the intended metric');
 return report;
}

test('all thirteen cases and both P11 facets are required and a complete synthetic suite passes',()=>{
 const input=suite(),before=structuredClone(input),report=evaluatePerformance(input);
 assert.equal(report.status,'passed');assert.equal(report.coverage.length,13);assert.equal(report.summary.passedCases,13);
 assert.deepEqual(input,before);assert.equal(report.coverage.find(c=>c.id==='P11').presentFacets.length,2);
 for(const row of report.rows)for(const key of ['actual','limit','reference','delta','ratio','status'])assert(Object.hasOwn(row,key));
 assert.equal(report.rows.find(r=>r.id==='P1'&&r.metric==='syncBridgeCalls').ratio,null);
});
test('nearest rank never treats empty or invalid samples as zero',()=>{
 assert.equal(percentile([1,2,3,4],.95),4);
 for(const bad of [[],[NaN],[Infinity],[-1],[1,null]])assert.throws(()=>percentile(bad));
});
test('strict 2ms and 4ms budgets retain their exact boundary',()=>{
 for(const [id,key,limit] of [['P1','handlerMs',2],['P2','handlerMs',4],['P5','handlerMs',4],['P5','forcedLayoutMs',2]]){
  rejected(id+' equality',s=>find(s,id).metrics[key]=samples([limit]),id,key);
  const s=suite();find(s,id).metrics[key]=samples([limit-1e-8]);assert.equal(evaluatePerformance(s).status,'passed');
 }
 rejected('task over 50',s=>find(s,'P3').metrics.taskMs=samples([50.0001]),'P3','taskMs');
});
test('planned input duration controls draft/storage budgets, not elapsed blocking time',()=>{
 const s=suite();find(s,'P1').workload.durationMs=400;find(s,'P1').metrics.draftCalls=value(3);
 find(s,'P1').workload.actualTypingSpanMs=1000000;assert.equal(evaluatePerformance(s).status,'passed');
 find(s,'P1').metrics.draftCalls=value(4);const r=evaluatePerformance(s);assert.equal(r.status,'failed');
 assert.equal(r.rows.find(x=>x.id==='P1'&&x.metric==='draftCalls').limit,3);
 find(s,'P1').workload.durationMs=401;assert.equal(evaluatePerformance(s).status,'passed');
 rejected('Storage bound',x=>find(x,'P2').metrics.storageReads=value(6),'P2','storageReads');
 rejected('hash linear bound',x=>find(x,'P2').metrics.hashBytes=value(2001,'bytes'),'P2','hashBytes');
});
test('P3 finite work formulas reject excess mutations and text processing',()=>{
 const s=suite();find(s,'P3').metrics.addedNodes=value(32);find(s,'P3').metrics.mutationTextBytes=value(2256,'bytes');assert.equal(evaluatePerformance(s).status,'passed');
 rejected('extra nodes',x=>find(x,'P3').metrics.addedNodes=value(33),'P3','nodeMutations');
 rejected('extra processed text',x=>find(x,'P3').metrics.mutationTextBytes=value(2257,'bytes'),'P3','mutationTextBytes');
 rejected('unsafe scale',x=>find(x,'P3').workload.chunks=Number.MAX_SAFE_INTEGER,'P3','nodeMutations');
});
test('P4, P6 and P9 keep operation-count guards',()=>{
 for(const [id,key,n] of [['P4','newNodes',1],['P4','digestCalls',21],['P6','changedRows',3],['P6','bridgeCalls',2],['P6','bridgeCalls',0],['P9','loadCalls',3],['P9','saveCalls',2],['P9','saveCalls',0]]){
  rejected(id+'/'+key,s=>find(s,id).metrics[key]=value(n),id,key);
 }
});
test('P7 application and native flushes stay distinct and raw timings determine the derived ratio',()=>{
 rejected('application flush count',s=>s.cases.find(c=>c.id==='P7'&&c.facet==='draft-save').metrics.appForceCalls=value(1),'P7','applicationFlushCalls');
 rejected('native flush count',s=>s.cases.find(c=>c.id==='P7'&&c.facet==='draft-save').metrics.osFdatasyncCalls=value(1),'P7','nativeSyncCalls');
 rejected('missing syscall probe',s=>s.cases.find(c=>c.id==='P7'&&c.facet==='draft-save').metrics.osFsyncCalls.evidence.nativeObservation=false,'P7','nativeSyncCalls');
 const s=suite(),large=s.cases.find(c=>c.id==='P7'&&c.workload.events===10000);
 large.metrics.batchNs=samples([200000000],'ns');assert.equal(evaluatePerformance(s).status,'passed');
 large.metrics.batchNs=samples([200000001],'ns');assert.equal(evaluatePerformance(s).status,'failed');
 assert(failures(evaluatePerformance(s),'P7','perEventCostRatio').length);
});
test('P8 allows digest cache zero and rejects full-history work, ratio equality, zero baselines and mismatched bodies',()=>{
 rejected('history encoder',s=>find(s,'P8').metrics.historyEncodes=value(1),'P8','historyEncodes');
 rejected('repeated digest',s=>find(s,'P8').metrics.bodyDigestCalls=value(2),'P8','bodyDigestCalls');
 rejected('P8 ratio equality',s=>s.cases.find(c=>c.id==='P8'&&c.workload.historyMessages===100).metrics.ackNs=samples([2000000],'ns'),'P8','historyCostRatio');
 rejected('zero baseline',s=>find(s,'P8').metrics.ackNs=samples([0],'ns'),'P8','historyCostRatio');
 rejected('changed body size',s=>s.cases.find(c=>c.id==='P8'&&c.workload.historyMessages===100).workload.bodyUtf8Bytes=2048,'P8','historyCostRatio');
 rejected('changed body content',s=>s.cases.find(c=>c.id==='P8'&&c.workload.historyMessages===100).workload.bodySha256='c'.repeat(64),'P8','historyCostRatio');
});
test('P10 requires a frozen matching reference and rejects any measured regression',()=>{
 rejected('not frozen',s=>s.reference.frozen=false,'P10','frozenReference');
 rejected('reference identity drift',s=>s.reference.verifiedSha256='c'.repeat(64),'P10','frozenReference');
 rejected('missing reference',s=>s.referenceCases=[],'P10','frozenReference');
 rejected('metric regression',s=>find(s,'P10').metrics.readyInputMs=samples([1.200001]),'P10','readyInputMs');
 const s=suite();s.referenceCases[0].metrics.readyInputMs=samples([1200000,1200000],'ns');assert.equal(evaluatePerformance(s).status,'passed');
});
test('P11 observes queue peaks and constant metadata allowance, with no key-count multiplier',()=>{
 rejected('queue spike hidden by final zero',s=>find(s,'P11','native').metrics.pendingEvents=samples([0,3,0],'count'),'P11','pendingEvents');
 const s=suite();find(s,'P11','browser').metrics.containerBytes=value(2024,'bytes');find(s,'P11','browser').workload.keys=1000000;
 assert.equal(evaluatePerformance(s).status,'passed');
 find(s,'P11','browser').metrics.containerBytes=value(2025,'bytes');assert.equal(evaluatePerformance(s).status,'failed');
 rejected('missing native facet',x=>x.cases=x.cases.filter(c=>!(c.id==='P11'&&c.producer==='native')),'P11','coverage');
});
test('P12 refuses synthetic/unsupported native zero and missing same-task attribution',()=>{
 rejected('synthetic fsync zero',s=>find(s,'P12','native').metrics.fsyncCalls.evidence.nativeObservation=false,'P12','fsyncCalls');
 rejected('task attribution missing',s=>find(s,'P12').metrics.syncBridgeCalls.evidence.taskAttributed=false,'P12','syncBridgeCalls');
 rejected('same-task sync',s=>find(s,'P12').metrics.syncBridgeCalls=value(1),'P12','syncBridgeCalls');
 rejected('same-task fsync',s=>find(s,'P12','native').metrics.fsyncCalls=value(1),'P12','fsyncCalls');
});
test('missing, unsupported, NaN, infinity and empty observations never pass',()=>{
 for(const mutate of [
  m=>m.samples=[],m=>m.samples=[NaN,1],m=>m.samples=[Infinity,1],m=>m.samples=[-1,1],m=>m.sampleCount=0,
  m=>m.sampleCount=99,m=>m.observationStatus='unsupported',m=>m.evidence.probeActive=false,
  m=>{m.evidence.stimulusCount=0;m.evidence.positiveControlCount=0;},m=>{delete m.samples;m.observedValue=0;}
 ])rejected('bad timing',s=>mutate(find(s,'P1').metrics.handlerMs),'P1','handlerMs');
 rejected('missing metric',s=>delete find(s,'P1').metrics.syncBridgeCalls,'P1','syncBridgeCalls');
 rejected('wrong counter type',s=>find(s,'P1').metrics.draftCalls.observedValue='3','P1','draftCalls');
 for(const input of [null,{}, {schema:2,cases:[]}, {schema:2,cases:[null]}])assert.equal(evaluatePerformance(input).status,'failed');
});
test('budgets cannot be widened by runtime input and are deeply frozen',()=>{
 const s=suite();s.budgetOverrides={P1:{handlerP95Ms:999}};assert.equal(evaluatePerformance(s).status,'failed');
 assert.equal(B.P1.handlerP95Ms,2);assert.throws(()=>{B.P1.handlerP95Ms=999;});
});
test('required counterexamples all retain quantitative rejected reports',()=>{
 const definitions=[
  ['synchronous-bridge',s=>find(s,'P1').metrics.syncBridgeCalls=value(1),'P1','syncBridgeCalls'],
  ['queue-growth',s=>find(s,'P11','native').metrics.pendingEvents=samples([1,2,9,0],'count'),'P11','pendingEvents'],
  ['full-history-encoding',s=>find(s,'P8').metrics.historyEncodes=value(1),'P8','historyEncodes'],
  ['empty-samples',s=>{find(s,'P1').metrics.handlerMs.samples=[];find(s,'P1').metrics.handlerMs.sampleCount=0;},'P1','handlerMs']
 ];
 for(const [name,mutate,id,key] of definitions)controlReports.push({name,expectedGateStatus:'failed',detectionStatus:'passed',report:rejected(name,mutate,id,key)});
 assert.equal(controlReports.length,4);
});
test('JSON Markdown and console include actual, limit, reference, delta, ratio and all P coverage',()=>{
 const report=evaluatePerformance(suite()),json=formatJson(report),markdown=formatMarkdown(report),consoleText=formatConsole(report);
 assert.deepEqual(JSON.parse(json),report);
 for(const key of ['actual','limit','reference','delta','ratio','status']){assert(markdown.includes(key));assert(json.includes('"'+key+'"'));}
 for(let i=1;i<=13;i++)assert(markdown.includes('| P'+i+' |'));
 assert(consoleText.includes('actual=')&&consoleText.includes('limit=')&&consoleText.includes('reference=')&&consoleText.includes('delta=')&&consoleText.includes('ratio='));
 const visit=v=>{if(typeof v==='number')assert(Number.isFinite(v));else if(v&&typeof v==='object')Object.values(v).forEach(visit);};
 visit(report);
 assert(!/actual=(?:NaN|Infinity)|ratio=(?:NaN|Infinity)/.test(consoleText));
 const s=suite();find(s,'P1').metrics.handlerMs=samples([1.99999999]);assert(formatConsole(evaluatePerformance(s)).includes('actual=1.99999999'));
});
test('P13 bounds resize handler calls, viewport fits, diagnostics calls, toggle layout and long tasks',()=>{
 rejected('extra resize handler',s=>find(s,'P13').metrics.handlerCalls=value(41),'P13','handlerCalls');
 rejected('extra viewport fit',s=>find(s,'P13').metrics.viewportFitCalls=value(23),'P13','viewportFitCalls');
 rejected('diagnostics call during resize',s=>find(s,'P13').metrics.chatPageStateCalls=value(1),'P13','chatPageStateCalls');
 rejected('resize long task',s=>find(s,'P13').metrics.maxTaskMs=samples([80]),'P13','maxTaskMs');
 rejected('resize long task total',s=>find(s,'P13').metrics.longTaskMs=samples([121]),'P13','longTaskMs');
 const toggle=s=>s.cases.find(c=>c.id==='P13'&&c.facet==='toggle');
 rejected('toggle layouts',s=>toggle(s).metrics.layoutCount=value(7),'P13','layoutCount');
 rejected('toggle diagnostics call',s=>toggle(s).metrics.chatPageStateCalls=value(1),'P13','chatPageStateCalls');
 rejected('unknown P13 facet',s=>{toggle(s).facet='other';},'P13','episodeScope');
 const s=suite();s.cases=s.cases.filter(c=>!(c.id==='P13'));assert.equal(evaluatePerformance(s).status,'failed');
});
after(async()=>{
 const destination=process.env.PERFORMANCE_TEST_EVIDENCE;
 if(!destination)return;
 await fs.mkdir(destination,{recursive:true});
 await fs.writeFile(path.join(destination,'negative-controls.json'),JSON.stringify({kind:'pure evaluator synthetic-input detection, not production performance',controls:controlReports},null,2)+'\n');
 await fs.writeFile(path.join(destination,'negative-controls.md'),'# Synthetic evaluator rejection controls\n\nThese are detector tests, not application measurements.\n\n'+controlReports.map(c=>'## '+c.name+'\n\n'+formatMarkdown(c.report)).join('\n'));
});

test('independent-run count samples use their maximum, not a sum across test repetitions',()=>{
 const s=suite();find(s,'P1').workload.durationMs=400;
 find(s,'P1').metrics.draftCalls=samples([3,3,3,3,3],'count');
 assert.equal(evaluatePerformance(s).status,'passed');
});
test('P7 draft episode is mandatory and does not require meaningless batch timings',()=>{
 const s=suite(),draft=s.cases.find(c=>c.id==='P7'&&c.facet==='draft-save');
 assert(!Object.hasOwn(draft.metrics,'batchNs'));assert.equal(evaluatePerformance(s).status,'passed');
 s.cases=s.cases.filter(c=>c!==draft);assert.equal(evaluatePerformance(s).status,'failed');
});
test('P10 only ready-input time is a regression gate; startup bridge differences remain quantified observations',()=>{
 const s=suite();find(s,'P10').metrics.bridgeCalls=value(9);
 const r=evaluatePerformance(s);assert.equal(r.status,'passed');
 const row=r.rows.find(x=>x.id==='P10'&&x.metric==='bridgeCalls');
 assert.equal(row.actual,9);assert.equal(row.reference,0);assert.equal(row.delta,9);assert.equal(row.limit,null);assert.equal(row.status,'observed');
});
test('P11 browser pending and P12 native facet cannot be omitted',()=>{
 rejected('browser queue overflow',s=>find(s,'P11','browser').metrics.pendingEvents=samples([0,3,0],'count'),'P11','pendingEvents');
 rejected('native same-task facet absent',s=>s.cases=s.cases.filter(c=>!(c.id==='P12'&&c.producer==='native')),'P12','coverage');
});

test('exactly one is required in every independent repetition, including zero observations',()=>{
 for(const [id,key] of [['P6','bridgeCalls'],['P9','saveCalls']]){
  const s=suite();find(s,id).metrics[key]=samples([1,1,1,1,1],'count');assert.equal(evaluatePerformance(s).status,'passed');
  for(const values of [[0,1],[1,2,1]])rejected(id+' all-equal guard',x=>find(x,id).metrics[key]=samples(values,'count'),id,key);
 }
});
test('P3 combines mutations from the same run before taking a maximum',()=>{
 const s=suite();find(s,'P3').workload.chunks=1;
 find(s,'P3').metrics.addedNodes=samples([10,0],'count');find(s,'P3').metrics.removedNodes=samples([0,10],'count');
 const r=evaluatePerformance(s);assert.equal(r.status,'passed');
 assert.equal(r.rows.find(x=>x.id==='P3'&&x.metric==='nodeMutations').actual,10);
});
test('native whole-batch fsync totals stay visible without the single-episode fsync cap',()=>{
 const s=suite();find(s,'P7').metrics.osFsyncCalls=value(20000);
 const r=evaluatePerformance(s);assert.equal(r.status,'passed');
 const row=r.rows.find(x=>x.id==='P7'&&x.metric==='osFsyncCalls'&&x.scenario==='batch-100');
 assert.equal(row.actual,20000);assert.equal(row.status,'observed');assert.equal(row.limit,null);
});
test('missing timing retains its known hard limit',()=>{
 const s=suite();delete find(s,'P1').metrics.handlerMs;const r=evaluatePerformance(s);
 const row=r.rows.find(x=>x.id==='P1'&&x.metric==='handlerMs');assert.equal(row.status,'missing');assert.equal(row.actual,null);assert.equal(row.limit,2);
});

test('reported native 22 fsyncs and queue peak 9 remain quantified failures',()=>{
 const input=suite(),draft=input.cases.find(c=>c.id==='P7'&&c.facet==='draft-save');
 draft.metrics.appForceCalls=value(3);draft.metrics.appFdSyncCalls=value(3);draft.metrics.osFsyncCalls=value(22);
 find(input,'P11','native').metrics.pendingEvents=samples([3,6,9,0,0],'count');
 const report=evaluatePerformance(input);
 const fsync=report.rows.find(r=>r.id==='P7'&&r.metric==='nativeSyncCalls');
 const queue=report.rows.find(r=>r.id==='P11'&&r.producer==='native'&&r.metric==='pendingEvents');
 assert.equal(fsync.actual,22);assert.equal(fsync.limit,1);assert.equal(fsync.delta,21);assert.equal(fsync.ratio,22);assert.equal(fsync.status,'failed');
 assert.equal(queue.actual,9);assert.equal(queue.limit,2);assert.equal(queue.ratio,4.5);assert.equal(queue.status,'failed');
});

test('ordinary metrics show valid reference deltas and ratios without changing hard budgets',()=>{
 const input=suite(),current=find(input,'P1'),prior=structuredClone(current);
 current.metrics.handlerMs=samples([1]);prior.metrics.handlerMs=samples([0.5]);input.referenceCases.push(prior);
 let report=evaluatePerformance(input),row=report.rows.find(r=>r.id==='P1'&&r.metric==='handlerMs');
 assert.equal(report.status,'passed');assert.equal(row.actual,1);assert.equal(row.limit,2);
 assert.equal(row.reference,0.5);assert.equal(row.delta,0.5);assert.equal(row.ratio,2);assert.equal(row.status,'passed');
 prior.metrics.handlerMs=samples([3]);prior.status='measured'; // A slower prior measurement remains a valid comparison; failed status is not a measurement.
 report=evaluatePerformance(input);row=report.rows.find(r=>r.id==='P1'&&r.metric==='handlerMs');
 assert.equal(report.status,'passed');assert.equal(row.reference,3);assert.equal(row.delta,-2);assert.equal(row.ratio,1/3);
});
test('derived node totals use the same aligned computation for reference observations',()=>{
 const input=suite(),current=find(input,'P3'),prior=structuredClone(current);
 current.metrics.addedNodes=samples([10,0],'count');current.metrics.removedNodes=samples([0,10],'count');
 prior.metrics.addedNodes=samples([20,0],'count');prior.metrics.removedNodes=samples([0,20],'count');
 input.referenceCases.push(prior);
 const report=evaluatePerformance(input),row=report.rows.find(r=>r.id==='P3'&&r.metric==='nodeMutations');
 assert.equal(report.status,'passed');assert.equal(row.actual,10);assert.equal(row.reference,20);assert.equal(row.delta,-10);assert.equal(row.ratio,0.5);
});
test('invalid optional references stay null with reasons, never masquerade as improvement',()=>{
 const input=suite(),prior=structuredClone(find(input,'P1'));prior.metrics.handlerMs.samples=[NaN,1];input.referenceCases.push(prior);
 const report=evaluatePerformance(input),row=report.rows.find(r=>r.id==='P1'&&r.metric==='handlerMs');
 assert.equal(report.status,'passed');assert.equal(row.reference,null);assert(row.referenceReason.includes('invalid'));
 assert.equal(row.comparisonBase,'limit');
});

test('batch evidence growth has a finite bound independent of observed growth',()=>{
 const input=suite(),batch=find(input,'P7');
 batch.metrics.evidenceFilesCreated=value(100);assert.equal(evaluatePerformance(input).status,'passed');
 batch.metrics.evidenceFilesCreated=value(101);
 const report=evaluatePerformance(input),row=report.rows.find(r=>r.id==='P7'&&r.scenario==='batch-100'&&r.metric==='evidenceFilesCreated');
 assert.equal(row.actual,101);assert.equal(row.limit,100);assert.equal(row.status,'failed');
 delete batch.workload.fixedStartupEvidenceFiles;
 assert(failures(evaluatePerformance(input),'P7','evidenceFilesCreated').some(r=>r.status==='invalid'));
});

test('P5 gates combined forced style-and-layout even when pure layout alone is below two milliseconds',()=>{
 const input=suite(),c=find(input,'P5');
 c.metrics.forcedLayoutMs=samples([2.5]);
 c.metrics.layoutOnlyMs=samples([1]);
 c.metrics.styleOnlyMs=samples([1.5]);
 const report=evaluatePerformance(input),row=report.rows.find(r=>r.id==='P5'&&r.metric==='forcedLayoutMs');
 assert.equal(row.actual,2.5);assert.equal(row.limit,2);assert.equal(row.status,'failed');
 assert(row.formula.includes('union of forced style + layout'));
 const valid=suite();find(valid,'P5').metrics.forcedLayoutMs=samples([1.5]); // Overlapping intervals union once.
 assert.equal(evaluatePerformance(valid).status,'passed');
});

test('Markdown and console label budget multiples and reference ratios explicitly',()=>{
 const input=suite(),draft=input.cases.find(c=>c.id==='P7'&&c.facet==='draft-save');
 draft.metrics.osFsyncCalls=value(22);
 const current=find(input,'P1'),reference=structuredClone(current);
 current.metrics.handlerMs=samples([1]);reference.metrics.handlerMs=samples([0.5]);input.referenceCases.push(reference);
 const report=evaluatePerformance(input),markdown=formatMarkdown(report),consoleText=formatConsole(report);
 const header=markdown.split('\n').find(line=>line.startsWith('| P | Scenario'));
 assert(header.includes('| comparisonBase |'));assert(header.includes('| ratioReason |'));
 const nativeRow=markdown.split('\n').find(line=>line.includes('draft-save / nativeSyncCalls'));
 assert(nativeRow.includes('| limit | 21 | 22 |'));
 const inputRow=markdown.split('\n').find(line=>line.includes('P1 / handlerMs'));
 assert(inputRow.includes('| reference | 0.5 | 2 |'));
 const nativeLine=consoleText.split('\n').find(line=>line.includes('draft-save / nativeSyncCalls'));
 assert(nativeLine.includes('comparisonBase=limit'));assert(nativeLine.includes('ratio=22'));
 const inputLine=consoleText.split('\n').find(line=>line.includes('P1 / handlerMs'));
 assert(inputLine.includes('comparisonBase=reference'));assert(inputLine.includes('delta=0.5 ratio=2'));
 assert(markdown.includes('zero comparison base')||markdown.includes('zero reference'));
});

test('P8 rejects full-history JSON access even when no history re-encoding occurs',()=>{
 const input=suite(),c=find(input,'P8');
 c.metrics.historyJsonCalls=value(1);c.metrics.historyEncodes=value(0);
 const report=evaluatePerformance(input);
 const access=report.rows.find(r=>r.id==='P8'&&r.metric==='historyJsonCalls'&&r.scenario===c.name);
 const encoding=report.rows.find(r=>r.id==='P8'&&r.metric==='historyEncodes'&&r.scenario===c.name);
 assert.equal(access.actual,1);assert.equal(access.limit,0);assert.equal(access.status,'failed');
 assert.equal(encoding.actual,0);assert.equal(encoding.status,'passed');assert.equal(report.status,'failed');
 delete c.metrics.historyJsonCalls;
 assert(failures(evaluatePerformance(input),'P8','historyJsonCalls').some(r=>r.status==='missing'));
});
