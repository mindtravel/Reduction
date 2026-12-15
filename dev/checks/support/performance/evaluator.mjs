import {PERFORMANCE_BUDGETS as B, PERFORMANCE_COVERAGE as COVERAGE} from './budgets.mjs';

const object=v=>v!==null&&typeof v==='object'&&!Array.isArray(v);
const finite=v=>typeof v==='number'&&Number.isFinite(v);
function maximum(values){let best=-Infinity;for(const value of values)if(value>best)best=value;return best;}
function minimum(values){let best=Infinity;for(const value of values)if(value<best)best=value;return best;}
const count=v=>Number.isSafeInteger(v)&&v>=0;
const positive=v=>Number.isSafeInteger(v)&&v>0;
const own=(v,k)=>Object.prototype.hasOwnProperty.call(v,k);
const stable=v=>JSON.stringify(Array.isArray(v)?v.map(stableValue):stableValue(v));
function stableValue(v){if(Array.isArray(v))return v.map(stableValue);if(object(v))return Object.fromEntries(Object.keys(v).sort().map(k=>[k,stableValue(v[k])]));return v;}
function jsonSafe(v,seen=new WeakSet()){
 if(v===null||typeof v==='string'||typeof v==='boolean')return v;
 if(typeof v==='number')return finite(v)?v:null;
 if(typeof v!=='object')return null;
 if(seen.has(v))return '[circular]';
 seen.add(v);const out=Array.isArray(v)?v.map(x=>jsonSafe(x,seen)):Object.fromEntries(Object.entries(v).map(([k,x])=>[k,jsonSafe(x,seen)]));seen.delete(v);return out;
}
function unsafePaths(value,path='input',seen=new WeakSet(),depth=0){
 if(typeof value==='number')return finite(value)?[]:[path+' is not finite'];
 if(['bigint','function','symbol'].includes(typeof value))return [path+' is not JSON data'];
 if(value===null||typeof value!=='object')return [];
 if(depth>40||seen.has(value))return [path+' has excessive depth or a cycle'];
 seen.add(value);const problems=Object.entries(value).flatMap(([k,v])=>unsafePaths(v,path+'.'+k,seen,depth+1));seen.delete(value);return problems;
}
class ObservationError extends Error {constructor(status,message){super(message);this.status=status;}}
function fail(message,status='invalid'){throw new ObservationError(status,message);}
export function percentile(values,p=.95){
 if(!Array.isArray(values)||values.length===0||values.some(v=>!finite(v)||v<0)||!finite(p)||p<=0||p>1)throw new TypeError('percentile requires nonempty finite nonnegative samples and 0 < p <= 1');
 const sorted=[...values].sort((a,b)=>a-b);return sorted[Math.ceil(sorted.length*p)-1];
}
function metric(c,key,{unit,stat='max',raw=false,native=false,task=false}={}){
 const m=c.metrics?.[key];
 if(!object(m))fail(key+' is missing','missing');
 if(!['observed','measured'].includes(m.observationStatus)){
  const status=['missing','unsupported','failed'].includes(m.observationStatus)?m.observationStatus:'invalid';
  fail(key+' observation is '+String(m.observationStatus),status);
 }
 if(!positive(m.sampleCount))fail(key+' has no valid observation window/samples','missing');
 const e=m.evidence;
 if(!object(e)||e.probeActive!==true||!(positive(e.stimulusCount)||positive(e.positiveControlCount)))fail(key+' has no active probe and positive stimulus/control','unsupported');
 if(native&&e.nativeObservation!==true)fail(key+' requires a real native syscall observation','unsupported');
 if(task&&e.taskAttributed!==true)fail(key+' lacks real same-task attribution','unsupported');
 if(!['ms','ns','count','bytes','ratio'].includes(m.unit))fail(key+' has an unknown unit');
 const normalized=m.unit==='ns'?'ms':m.unit;
 if(unit&&normalized!==unit)fail(key+' unit must be '+unit+', received '+m.unit);
 const hasSamples=own(m,'samples')&&m.samples!==undefined,hasValue=own(m,'observedValue')&&m.observedValue!==undefined;
 if(hasSamples===hasValue)fail(key+' must contain exactly one of samples or observedValue');
 if(raw&&!hasSamples)fail(key+' requires raw samples, not a precomputed statistic','missing');
 let values;
 if(hasSamples){
  if(!Array.isArray(m.samples)||!m.samples.length)fail(key+' samples are empty','missing');
  if(m.samples.length!==m.sampleCount)fail(key+' sampleCount does not match raw samples');
  values=[...m.samples];
 } else values=[m.observedValue];
 if(values.some(v=>!finite(v)||v<0))fail(key+' contains invalid/negative numeric observations');
 if(['count','bytes','ns'].includes(m.unit)&&values.some(v=>!count(v)))fail(key+' requires safe integer observations');
 if(m.unit==='ns')values=values.map(v=>v/1e6);
 const value=stat==='p95'?percentile(values):stat==='max'?maximum(values):values.reduce((a,b)=>a+b,0);
 if(!finite(value)||(['count','bytes'].includes(normalized)&&!count(value)))fail(key+' aggregate is not a finite safe value');
 return {value,values,unit:normalized,rawUnit:m.unit,sampleCount:m.sampleCount,isSeries:hasSamples,evidence:jsonSafe(e)};
}
function dimension(c,key,{zero=false}={}){
 const value=c.workload?.[key];
 if(!count(value)||(!zero&&value===0))fail('workload.'+key+' must be a '+(zero?'nonnegative':'positive')+' safe integer');
 return value;
}
function finiteBound(value){if(!finite(value)||value<0||value>Number.MAX_SAFE_INTEGER)fail('computed budget is not finite/safe');return value;}
function add(c,keys,options={}){
 const parts=keys.map(k=>metric(c,k,options));
 let values;
 if(!parts.every(p=>p.values.length===parts[0].values.length))fail(keys.join('+')+' samples are not aligned by workload');
 values=parts[0].values.map((_,i)=>parts.reduce((n,p)=>n+p.values[i],0));
 const value=options.stat==='max'?maximum(values):values.reduce((a,b)=>a+b,0);
 if(!count(value))fail(keys.join('+')+' aggregate is not safe');
 return {value,unit:parts[0].unit,values,sampleCount:maximum(parts.map(p=>p.sampleCount)),evidence:{components:parts.map(p=>p.evidence)}};
}
const facet=c=>c.producer==='native'?'native':c.producer==='browser'?'browser':'invalid';
function rowBase(c,metricName){return {workload:jsonSafe(c.workload??{}),id:c.id??'invalid',producer:c.producer??'unknown',scenario:c.name??'unnamed',facet:c.facet??facet(c),metric:metricName};}
function comparison(c,name,info,operator,limit,{reference=null,formula=null,derived=false,reason=null}={}){
 let actual=info.value;
 const perObservation=info.values??[actual];
 if(operator==='='&&perObservation.some(v=>v!==limit)){
  actual=perObservation.reduce((worst,v)=>Math.abs(v-limit)>Math.abs(worst-limit)?v:worst,perObservation[0]);
 }
 if(!finite(actual)||!finite(limit))fail(name+' comparison is not finite');
 const base=reference===null?limit:reference;
 if(!finite(base))fail(name+' reference is not finite');
 const passed=operator==='<'?actual<limit:operator==='<='?actual<=limit:operator==='='?perObservation.every(v=>v===limit):false;
 return {...rowBase(c,name),actual,limit,operator,reference,delta:actual-base,
  ratio:base===0?null:actual/base,ratioReason:base===0?'zero comparison base':null,
  comparisonBase:reference===null?'limit':'reference',unit:info.unit,sampleCount:info.sampleCount??null,sampleMinimum:minimum(perObservation),sampleMaximum:maximum(perObservation),
  status:passed?'passed':'failed',formula,derived,reason:passed?reason:(reason??(operator==='='?'each workload must equal '+limit+'; min='+minimum(perObservation)+' max='+maximum(perObservation):'hard budget exceeded')),evidence:info.evidence??null};
}
function invalidRow(c,name,error){return {...rowBase(c,name),actual:null,limit:null,operator:null,reference:null,delta:null,ratio:null,ratioReason:'unavailable observation',
 comparisonBase:null,unit:null,sampleCount:null,status:error.status??'invalid',formula:null,derived:false,reason:error.message??String(error),evidence:null};}
function observed(c,name,info){return {...rowBase(c,name),actual:info.value,limit:null,operator:null,reference:null,delta:null,ratio:null,ratioReason:'diagnostic metric has no budget',
 comparisonBase:null,unit:info.unit,sampleCount:info.sampleCount,status:'observed',formula:null,derived:false,reason:'recorded diagnostic; no performance budget inferred',evidence:info.evidence};}

function measurementStatusReason(value, label='producer'){
 if(value===undefined)return null;
 if(typeof value==='string'&&['observed','measured'].includes(value))return null;
 return label+' measurement state is '+String(value);
}
function referenceStatusReason(ref){
 for(const key of ['status','observationStatus','measurementStatus']){
  const reason=measurementStatusReason(ref[key],'reference '+key);
  if(reason)return reason;
 }
 return null;
}
function referenceCaseFor(c,references){
 const candidates=references.filter(r=>object(r)&&r.id===c.id&&r.producer===c.producer&&r.name===c.name&&(r.facet??'')===(c.facet??''));
 if(!candidates.length)return {value:null,reason:references.length?'no matching reference case':'reference cases not supplied'};
 const valid=candidates.filter(r=>object(r.workload)&&unsafePaths(r.workload).length===0);
 const matches=valid.filter(r=>stable(r.workload)===stable(c.workload));
 if(matches.length!==1)return {value:null,reason:matches.length?'ambiguous reference cases':'reference workload unavailable or different'};
 const ref=matches[0];
 const statusReason=referenceStatusReason(ref);
 if(statusReason)return {value:null,reason:statusReason};
 if(!Array.isArray(ref.correctness?.checks)||!ref.correctness.checks.length||ref.correctness.checks.some(x=>x?.passed!==true))
  return {value:null,reason:'reference correctness is unconfirmed'};
 return {value:ref,reason:null};
}
function representative(info,operator,limit){
 const values=info.values??[info.value];
 if(operator==='='&&values.some(v=>v!==limit))
  return values.reduce((worst,v)=>Math.abs(v-limit)>Math.abs(worst-limit)?v:worst,values[0]);
 return info.value;
}
function attachReference(row,ref,read){
 row.reference=null;row.referenceReason=ref.reason;
 if(row.actual===null){row.referenceReason='current observation unavailable';return;}
 if(!ref.value)return;
 try{
  const info=read(ref.value);
  if(info.unit!==row.unit)fail('reference unit does not match current observation');
  const value=representative(info,row.operator,row.limit);
  row.reference=value;row.referenceReason=null;row.referenceSampleCount=info.sampleCount;
  row.referenceSampleMinimum=minimum(info.values);row.referenceSampleMaximum=maximum(info.values);
  row.delta=row.actual-value;row.comparisonBase='reference';
  const ratio=value===0?null:row.actual/value;
  row.ratio=ratio!==null&&finite(ratio)?ratio:null;
  row.ratioReason=value===0?'zero reference':ratio!==null&&!finite(ratio)?'reference ratio overflow':null;
 }catch(e){row.reference=null;row.referenceReason=e.status+': '+e.message;}
}

function checkCase(c,rows,references,referenceMeta){
 const rowStart=rows.length,referenceReaders=new Map();
 const attempt=(name,fn,context=()=>({}))=>{try{const result=fn();if(Array.isArray(result))rows.push(...result);else rows.push(result);}catch(e){rows.push({...invalidRow(c,name,e),...context()});}};
 attempt('caseSchema',()=>{
  if(!object(c)||!COVERAGE.some(x=>x.id===c.id))fail('unknown or missing P1–P13 case ID');
  if(!['browser','native'].includes(c.producer)||typeof c.name!=='string'||!c.name.trim()||!object(c.workload)||!object(c.metrics))fail('case producer/name/workload/metrics are required');
  for(const key of ['status','observationStatus','measurementStatus']){
   const reason=measurementStatusReason(c[key],'case '+key);
   if(reason)fail(reason, c[key]==='unsupported'?'unsupported':'failed');
  }
  const checks=c.correctness?.checks;
  if(!Array.isArray(checks)||!checks.length||checks.some(x=>!object(x)||typeof x.name!=='string'||typeof x.passed!=='boolean'))fail('nonempty explicit correctness checks are required','missing');
  return comparison(c,'correctness',{value:checks.filter(x=>x.passed).length,unit:'count',sampleCount:checks.length,evidence:jsonSafe(checks)},'=',checks.length);
 });
 if(!object(c.metrics))return;
 const used=new Set();
 function rule(key,unit,stat,raw,op,limit,extra={}){
  used.add(key);referenceReaders.set(key,ref=>metric(ref,key,{unit,stat,raw,...extra}));let bound=null;
  attempt(key,()=>{bound=typeof limit==='function'?limit():limit;finiteBound(bound);const info=metric(c,key,{unit,stat,raw,...extra});
   if(op==='='&&bound===1&&!info.isSeries&&info.sampleCount!==1)fail(key+' needs raw per-workload samples for an exact-one repeated observation');
   return comparison(c,key,info,op,bound,extra);
  },()=>({limit:bound,operator:op,unit,formula:extra.formula??null,derived:extra.derived??false}));
 }
 const counter=(key,op,limit,extra={})=>rule(key,'count','max',false,op,limit,extra);
 const time=(key,stat,op,limit)=>rule(key,'ms',stat,true,op,limit);
 const dynamic=(name,keys,make,readReference)=>{keys.forEach(k=>used.add(k));if(readReference)referenceReaders.set(name,readReference);attempt(name,make);};
 const planned=()=>finiteBound(Math.ceil(dimension(c,'durationMs')/B[c.id].debounceMs)+(c.id==='P1'?B.P1.extraDraftCalls:B.P2.extraStorageCalls));
 switch(c.id){
  case 'P1':
   time('handlerMs','p95','<',B.P1.handlerP95Ms);counter('syncBridgeCalls','=',0);counter('draftCalls','<=',planned,{formula:'ceil(workload.durationMs / 400) + 2'});counter('chatPageStateCalls','=',0);break;
  case 'P2':
   time('handlerMs','p95','<',B.P2.handlerP95Ms);
   rule('hashBytes','bytes','max',false,'<=',()=>finiteBound(B.P2.hashByteMultiplier*dimension(c,'finalUtf8Bytes')),{formula:'2 * workload.finalUtf8Bytes'});
   counter('storageReads','<=',planned,{formula:'ceil(workload.durationMs / 400) + 2'});counter('storageWrites','<=',planned,{formula:'ceil(workload.durationMs / 400) + 2'});break;
  case 'P3':
   time('taskMs','max','<=',B.P3.maxTaskMs);
   dynamic('nodeMutations',['addedNodes','removedNodes'],()=>comparison(c,'nodeMutations',add(c,['addedNodes','removedNodes'],{unit:'count',stat:'max'}),'<=',finiteBound(B.P3.nodesPerChunk*dimension(c,'chunks')),{formula:'16 * workload.chunks',derived:true}),ref=>add(ref,['addedNodes','removedNodes'],{unit:'count',stat:'max'}));
   rule('mutationTextBytes','bytes','max',false,'<=',()=>finiteBound(B.P3.textByteMultiplier*dimension(c,'finalUtf8Bytes')+B.P3.textBytesPerChunk*dimension(c,'chunks')),{formula:'2 * workload.finalUtf8Bytes + 128 * workload.chunks',derived:true});
   rule('processedCodeUnits','count','max',false,'<=',()=>finiteBound(B.P3.processedCodeUnitMultiplier*dimension(c,'appendedCodeUnits')),{formula:'4 * workload.appendedCodeUnits',derived:true});break;
  case 'P4':counter('newNodes','=',0);counter('digestCalls','<=',()=>dimension(c,'messages'),{formula:'workload.messages'});break;
  case 'P5':time('handlerMs','p95','<',B.P5.handlerP95Ms);rule('forcedLayoutMs','ms','max',true,'<',B.P5.forcedLayoutMaxMs,{formula:'max(per-key union of forced style + layout intervals) < 2 ms'});break;
  case 'P6':counter('changedRows','<=',()=>dimension(c,'changed',{zero:true}),{formula:'workload.changed'});counter('bridgeCalls','=',B.P6.bridgeCalls);break;
  case 'P7':{
   const draft=['draft-save','draft-episode'].includes(c.facet);
   const batch=c.facet==='event-batch'||(!c.facet&&[100,10000].includes(c.workload?.events));
   if(!draft&&!batch)attempt('episodeScope',()=>fail('P7 facet must identify draft-save or event-batch'));
   if(draft){
    dynamic('applicationFlushCalls',['appForceCalls','appFdSyncCalls'],()=>comparison(c,'applicationFlushCalls',add(c,['appForceCalls','appFdSyncCalls'],{unit:'count',stat:'max'}),'<=',B.P7.flushCalls),ref=>add(ref,['appForceCalls','appFdSyncCalls'],{unit:'count',stat:'max'}));
    dynamic('nativeSyncCalls',['osFsyncCalls','osFdatasyncCalls'],()=>comparison(c,'nativeSyncCalls',add(c,['osFsyncCalls','osFdatasyncCalls'],{unit:'count',stat:'max',native:true}),'<=',B.P7.flushCalls),ref=>add(ref,['osFsyncCalls','osFdatasyncCalls'],{unit:'count',stat:'max',native:true}));
    rule('indexWritesCompleted','count','max',false,'<=',B.P7.indexWrites);
   } else {
    for(const key of ['appForceCalls','appFdSyncCalls','osFsyncCalls','osFdatasyncCalls','indexWritesCompleted']){
     used.add(key);referenceReaders.set(key,ref=>metric(ref,key,{unit:'count',stat:'max',native:key.startsWith('os')}));attempt(key,()=>observed(c,key,metric(c,key,{unit:'count',stat:'max',native:key.startsWith('os')})));
    }
    used.add('batchNs');referenceReaders.set('batchNs',ref=>metric(ref,'batchNs',{unit:'ms',stat:'p95',raw:true}));attempt('batchNs',()=>{dimension(c,'events');return observed(c,'batchNs',metric(c,'batchNs',{unit:'ms',stat:'p95',raw:true}));});
   }
   if(draft){
    used.add('evidenceFilesCreated');referenceReaders.set('evidenceFilesCreated',ref=>metric(ref,'evidenceFilesCreated',{unit:'count',stat:'max'}));
    attempt('evidenceFilesCreated',()=>observed(c,'evidenceFilesCreated',metric(c,'evidenceFilesCreated',{unit:'count',stat:'max'})));
   } else {
    rule('evidenceFilesCreated','count','max',false,'<=',()=>finiteBound(B.P7.evidenceFilesPerEvent*dimension(c,'events')+dimension(c,'fixedStartupEvidenceFiles',{zero:true})),{formula:'workload.events + workload.fixedStartupEvidenceFiles',derived:true});
   }
   break;
  }
  case 'P8':
   rule('historyJsonCalls','count','max',false,'=',B.P8.historyJsonCalls);
   rule('historyEncodes','count','max',false,'=',0);rule('bodyDigestCalls','count','max',false,'<=',1);
   used.add('ackNs');referenceReaders.set('ackNs',ref=>metric(ref,'ackNs',{unit:'ms',stat:'p95',raw:true}));attempt('ackNs',()=>{dimension(c,'historyMessages');dimension(c,'bodyUtf8Bytes');return observed(c,'ackNs',metric(c,'ackNs',{unit:'ms',stat:'p95',raw:true}));});break;
  case 'P9':counter('loadCalls','<=',B.P9.loadCalls);counter('saveCalls','=',B.P9.saveCalls);break;
  case 'P10':{
   Object.keys(c.metrics).forEach(k=>used.add(k));
   let referenceCase=null,referenceError=null;
   try {
    const digest=referenceMeta?.sha256??referenceMeta?.assetTreeSha256;
    if(referenceMeta?.frozen!==true||typeof digest!=='string'||!/^[a-f0-9]{64}$/.test(digest))fail('P10 requires a frozen SHA-256 reference','missing');
    if(referenceMeta.verifiedSha256&&referenceMeta.verifiedSha256!==digest)fail('reference identity changed','failed');
    const matches=references.filter(r=>r?.id==='P10'&&r.producer===c.producer&&r.name===c.name&&(r.facet??'')===(c.facet??'')&&stable(r.workload)===stable(c.workload));
    if(matches.length!==1)fail('P10 requires exactly one matching measured reference case','missing');
    referenceCase=matches[0];
    const statusReason=referenceStatusReason(referenceCase);
    if(statusReason)fail(statusReason,'failed');
    if(!Array.isArray(referenceCase.correctness?.checks)||!referenceCase.correctness.checks.length||referenceCase.correctness.checks.some(x=>x?.passed!==true))fail('reference correctness is not confirmed','failed');
   }catch(e){referenceError=e;rows.push(invalidRow(c,'frozenReference',e));}
   attempt('readyInputMs',()=>{
    const current=metric(c,'readyInputMs',{unit:'ms',stat:'p95',raw:true});
    if(referenceError)return {...invalidRow(c,'readyInputMs',referenceError),actual:current.value,unit:current.unit,sampleCount:current.sampleCount,evidence:current.evidence};
    const prior=metric(referenceCase,'readyInputMs',{unit:'ms',stat:'p95',raw:true});
    return comparison(c,'readyInputMs',current,'<=',prior.value,{reference:prior.value,formula:'current ready-input p95 <= frozen-reference ready-input p95',reason:'fixed asset comparison; no single-edit causal claim'});
   });
   for(const key of Object.keys(c.metrics))if(key!=='readyInputMs')attempt(key,()=>{
    const unit=c.metrics[key]?.unit,stat=['ns','ms'].includes(unit)?'p95':'max';
    const current=metric(c,key,{stat});
    const row=observed(c,key,current);
    if(referenceCase?.metrics?.[key]){
     try{
      const prior=metric(referenceCase,key,{stat});
      if(prior.unit===current.unit){
       row.reference=prior.value;row.delta=current.value-prior.value;row.ratio=prior.value===0?null:current.value/prior.value;
       row.ratioReason=prior.value===0?'zero diagnostic reference':null;row.comparisonBase='reference';
      }
     }catch{row.reason+='; diagnostic reference unavailable';}
    }
    return row;
   });
   break;
  }
  case 'P11':
   if(c.producer==='native')rule('pendingEvents','count','max',true,'<=',2);
   else if(c.producer==='browser'){
    rule('containerBytes','bytes','max',false,'<=',()=>finiteBound(B.P11.containerPayloadMultiplier*dimension(c,'payloadUtf8Bytes',{zero:true})+B.P11.metadataOverheadBytes),{formula:'workload.payloadUtf8Bytes + 1024 (constant metadata allowance)'});
    rule('pendingEvents','count','max',true,'<=',B.P11.maxPending);
   }
   break;
  case 'P12':
   if(c.producer==='browser'){counter('syncBridgeCalls','=',0,{task:true});counter('flushCalls','=',0,{task:true});}
   else if(c.producer==='native')counter('fsyncCalls','=',0,{native:true,task:true});
   break;
  case 'P13':
   if(c.producer!=='browser')attempt('producerScope',()=>fail('P13 requires the browser producer'));
   else if(c.facet==='toggle'){
    counter('handlerCalls','<=',()=>finiteBound(B.P13.toggleHandlerCallsPerToggle*dimension(c,'toggles')),{formula:'2 * workload.toggles'});
    counter('chatPageStateCalls','=',B.P13.chatPageStateCalls);
    rule('layoutCount','count','max',false,'<=',()=>finiteBound(B.P13.toggleLayoutCountPerToggle*dimension(c,'toggles')+B.P13.toggleLayoutCountSlack),{formula:'2 * workload.toggles + 2',derived:true});
    rule('maxTaskMs','ms','max',true,'<',B.P13.maxTaskMs,{formula:'max main-thread task < 80 ms'});
    rule('longTaskMs','ms','max',true,'<=',B.P13.longTaskMs,{formula:'tasks >= 50 ms total <= 120 ms'});
   } else if(c.facet==='resize'||c.facet==='resize-pdf'){
    const perStep=c.facet==='resize-pdf'?B.P13.pdfResizeHandlerCallsPerStep:B.P13.resizeHandlerCallsPerStep;
    counter('handlerCalls','<=',()=>finiteBound(perStep*dimension(c,'steps')),{formula:perStep+' * workload.steps'});
    counter('viewportFitCalls','<=',()=>finiteBound(B.P13.viewportFitCallsPerStep*dimension(c,'steps')+B.P13.viewportFitCallsSlack),{formula:'workload.steps + 2'});
    counter('chatPageStateCalls','=',B.P13.chatPageStateCalls);
    if(c.facet==='resize'){
     rule('maxTaskMs','ms','max',true,'<',B.P13.maxTaskMs,{formula:'max main-thread task < 80 ms'});
     rule('longTaskMs','ms','max',true,'<=',B.P13.longTaskMs,{formula:'tasks >= 50 ms total <= 120 ms'});
    }
   } else attempt('episodeScope',()=>fail('P13 facet must identify resize, resize-pdf or toggle'));
   break;
 }
 // Extra observations remain visible; invalid/unsupported extra values cannot quietly disappear.
 for(const key of Object.keys(c.metrics))if(!used.has(key)){
  const stat=['ns','ms'].includes(c.metrics[key]?.unit)?'p95':'max';
  referenceReaders.set(key,ref=>metric(ref,key,{stat}));
  attempt(key,()=>observed(c,key,metric(c,key,{stat})));
 }
 if(c.id!=='P10'){
  const ref=referenceCaseFor(c,references);
  for(const row of rows.slice(rowStart)){
   const read=referenceReaders.get(row.metric);
   if(read)attachReference(row,ref,read);
   else row.referenceReason='not a comparable performance observation';
  }
 }
}
function pairs(cases,id,rows){
 const spec=id==='P7'?{dimension:'events',small:100,large:10000,key:'batchNs',limit:2,operator:'<=',perEvent:true}:{dimension:'historyMessages',small:20,large:100,key:'ackNs',limit:2,operator:'<',perEvent:false};
 const selected=cases.filter(c=>c?.id===id&&c.producer==='native'&&(id!=='P7'||!['draft-save','draft-episode'].includes(c.facet)));
 const groups=new Map();
 for(const c of selected){const key=c.comparisonGroup??id;const list=groups.get(key)??[];list.push(c);groups.set(key,list);}
 if(!groups.size)groups.set(id,[]);
 for(const [group,list] of groups){
  const rowCase={id,producer:'native',name:String(group)+' finite-scale comparison',facet:'native'};
  try {
   const small=list.filter(c=>c.workload?.[spec.dimension]===spec.small),large=list.filter(c=>c.workload?.[spec.dimension]===spec.large);
   if(!small.length||!large.length)fail(id+' needs workloads '+spec.small+' and '+spec.large,'missing');
   if(id==='P8'){
    const sizes=new Set([...small,...large].map(c=>dimension(c,'bodyUtf8Bytes')));
    if(sizes.size!==1)fail('P8 target body sizes differ');
    const hashes=[...small,...large].map(c=>c.workload.bodySha256).filter(x=>x!==undefined);
    if(hashes.length&& (hashes.length!==small.length+large.length||new Set(hashes).size!==1))fail('P8 target body hashes differ or are missing');
   }
   const values=group=>group.flatMap(c=>metric(c,spec.key,{unit:'ms',raw:true,stat:'p95'}).values.map(v=>spec.perEvent?v/dimension(c,'events'):v));
   const before=percentile(values(small)),after=percentile(values(large));
   if(before<=0)fail(id+' timing reference must be positive; zero cannot establish a ratio');
   const limit=finiteBound(spec.limit*before);
   rows.push(comparison(rowCase,id==='P7'?'perEventCostRatio':'historyCostRatio',{value:after,unit:spec.perEvent?'ms/event':'ms',sampleCount:values(large).length,
    evidence:{smallCaseNames:small.map(c=>c.name),largeCaseNames:large.map(c=>c.name),smallSize:spec.small,largeSize:spec.large}},spec.operator,limit,
    {reference:before,formula:'large p95 / small p95 '+spec.operator+' 2',derived:id==='P7',reason:'within-run finite-scale comparison, not a historical optimization baseline'}));
  }catch(e){rows.push(invalidRow(rowCase,id==='P7'?'perEventCostRatio':'historyCostRatio',e));}
 }
}
export function evaluatePerformance(input){
 const rows=[],errors=[];
 const envelope=object(input)?input:{};
 if(!object(input))errors.push('input must be an object');
 if(envelope.schema!==undefined&&![1,2].includes(envelope.schema))errors.push('unsupported input schema');
 if(own(envelope,'budgets')||own(envelope,'budgetOverrides'))errors.push('runtime budget overrides are not accepted');
 const primary={...envelope};delete primary.referenceCases;
 errors.push(...unsafePaths(primary));
 if(!Array.isArray(envelope.cases))errors.push('cases must be an array');
 if(envelope.referenceCases!==undefined&&!Array.isArray(envelope.referenceCases))errors.push('referenceCases must be an array');
 const cases=Array.isArray(envelope.cases)?envelope.cases:[],references=Array.isArray(envelope.referenceCases)?envelope.referenceCases:[];
 for(const c of cases){
  if(!object(c)){rows.push(invalidRow({},'caseSchema',new ObservationError('invalid','case must be an object')));continue;}
  try{checkCase(c,rows,references,envelope.reference);}catch(e){rows.push(invalidRow(c,'caseSchema',e));}
 }
 pairs(cases,'P7',rows);pairs(cases,'P8',rows);
 if(!cases.some(c=>c?.id==='P7'&&c.producer==='native'&&['draft-save','draft-episode'].includes(c.facet)))
  rows.push(invalidRow({id:'P7',producer:'native',name:'real draft-save episode',facet:'draft-save'},'coverage',new ObservationError('missing','P7 requires a real recordChatDraft episode; scale batches cannot substitute for it')));
 const coverage=COVERAGE.map(def=>{
  const found=cases.filter(c=>c?.id===def.id),present=[...new Set(found.map(facet))],missing=def.facets.filter(f=>!present.includes(f));
  for(const f of missing)rows.push(invalidRow({id:def.id,producer:f,name:'required coverage',facet:f},'coverage',new ObservationError('missing','required '+def.id+' '+f+' facet was not measured')));
  const relevant=rows.filter(r=>r.id===def.id),bad=relevant.some(r=>!['passed','observed'].includes(r.status));
  return {...def,caseCount:found.length,presentFacets:present,missingFacets:missing,measured:!missing.length&&relevant.every(r=>r.actual!==null),status:missing.length||bad?'failed':'passed',
   workloads:found.map(c=>({producer:c.producer,name:c.name,workload:jsonSafe(c.workload)}))};
 });
 for(const message of errors)rows.push(invalidRow({id:'SCHEMA',name:'report validation',producer:'suite'},'schema',new ObservationError('invalid',message)));
 const counts=rows.reduce((out,row)=>{out[row.status]=(out[row.status]??0)+1;return out;},{});
 const status=errors.length||coverage.some(c=>c.status!=='passed')||rows.some(r=>!['passed','observed'].includes(r.status))?'failed':'passed';
 return jsonSafe({schema:2,status,budgets:B,environment:envelope.environment??{},reference:envelope.reference??null,coverage,rows,counts,
  summary:{requiredCases:13,coveredCases:coverage.filter(c=>c.measured).length,presentCases:coverage.filter(c=>c.missingFacets.length===0).length,passedCases:coverage.filter(c=>c.status==='passed').length,measuredScenarios:cases.length,failedRows:rows.filter(r=>!['passed','observed'].includes(r.status)).length},
  notes:['All limits are fixed before measurement; no automatic budget calibration or failure-discarding retries.',
   'Finite linear formulas apply to declared workload sizes; they do not prove an asymptotic bound beyond the measured range.',
   'Delta/ratio use a valid matching reference when present, otherwise the hard limit. Missing/invalid optional references have an explicit referenceReason. Reference budget violations do not fail current hard gates.',
   'A zero denominator is null with a reason, not NaN.',
   'P10 is a frozen asset comparison under the given workload, not a single-change causality claim.']});
}
const printable=v=>v===null||v===undefined?'—':typeof v==='number'?String(v):String(v);
const escape=v=>printable(v).replaceAll('|','\\|').replaceAll('\r',' ').replaceAll('\n',' ');
export function formatJson(report){return JSON.stringify(report,null,2)+'\n';}
export function formatMarkdown(report){
 const lines=['# Performance gate: '+report.status,'',
  'Covered '+report.summary.coveredCases+'/13; passed '+report.summary.passedCases+'/13; failed rows '+report.summary.failedRows+'.','',
  '| P | Scenario / metric | actual | limit | reference | comparisonBase | delta | ratio | ratioReason | status |','|---|---|---:|---|---:|---|---:|---:|---|---|'];
 for(const r of report.rows)lines.push('| '+[r.id,r.scenario+' / '+r.metric,printable(r.actual)+' '+(r.unit??''),r.limit===null?'—':r.operator+' '+r.limit, r.reference===null?'—'+(r.referenceReason?' ('+r.referenceReason+')':''):r.reference,r.comparisonBase,r.delta,r.ratio,r.ratioReason,r.status+(r.reason?' — '+r.reason:'')].map(escape).join(' | ')+' |');
 lines.push('','## P1–P13 coverage','','| P | Required facets | Observed facets | Finite bound | Status |','|---|---|---|---|---|');
 for(const c of report.coverage)lines.push('| '+[c.id,c.facets.join(', '),c.presentFacets.join(', '),c.bound,c.status].map(escape).join(' | ')+' |');
 lines.push('','## Declared finite workloads','','| P | Producer / scenario | Declared dimensions |','|---|---|---|');
 for(const c of report.coverage)for(const w of c.workloads)lines.push('| '+[c.id,w.producer+' / '+w.name,JSON.stringify(w.workload)].map(escape).join(' | ')+' |');
 lines.push('','## Interpretation','',...report.notes.map(n=>'- '+n),'');
 return lines.join('\n');
}
export function formatConsole(report){
 const lines=['Performance '+report.status+'; covered '+report.summary.coveredCases+'/13, passed '+report.summary.passedCases+'/13'];
 for(const r of report.rows)lines.push('['+r.status.toUpperCase()+'] '+r.id+' '+r.scenario+' / '+r.metric+
  ' actual='+printable(r.actual)+' '+(r.unit??'')+' limit='+(r.limit===null?'—':r.operator+' '+r.limit)+
  ' reference='+printable(r.reference)+(r.referenceReason?' ['+r.referenceReason+']':'')+' comparisonBase='+printable(r.comparisonBase)+' delta='+printable(r.delta)+' ratio='+printable(r.ratio)+
  (r.ratioReason?' ('+r.ratioReason+')':'')+(r.formula?' formula='+r.formula+' workload='+JSON.stringify(r.workload):'')+(r.reason?' :: '+r.reason:''));
 return lines.join('\n')+'\n';
}
