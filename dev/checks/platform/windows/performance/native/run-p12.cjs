const fs=require('node:fs/promises'),path=require('node:path'),{pathToFileURL}=require('node:url');
const {openNativeHost}=require('./native-host.cjs');
const argv=process.argv.slice(2),options={};for(let i=0;i<argv.length;i+=2)options[argv[i]]=argv[i+1];
const output=path.resolve(options['--output']),cpu=Number(options['--cpu']||1),inputs=Number(options['--inputs']||200),negativeSyncDraft=options['--negative-sync-draft']==='true';
(async()=>{
 await fs.mkdir(output,{recursive:true});let host,results=[],error,gateFailed=false;
 const workload={inputs,cpu,negativeSyncDraft};
 try{
  const module=await import(pathToFileURL(path.resolve(__dirname,'../../../../plugin/standard/ui/performance-browser.mjs')).href);
  if(typeof module.runNativeBrowserInput!=='function')throw new Error('Browser module must export runNativeBrowserInput');
  host=await openNativeHost({evidence:path.join(output,'host'),library:options['--library'],javaHome:options['--java-home']});
  const input=await module.runNativeBrowserInput({baseURL:host.base,output:path.join(output,'input'),cpu,inputs,negativeSyncDraft});
  await fs.writeFile(path.join(output,'input.json'),JSON.stringify(input,null,2)+'\n');
  const count=Array.isArray(input.inputEvents)?input.inputEvents.length:Number(input.inputEvents);
  const checks=Array.isArray(input.correctness)?input.correctness:(input.correctness?.checks||[]),proof=input.taskEvidence||input;
  if(!proof.probeActive||!proof.taskAttributed||!Number.isInteger(count)||count<1||!checks.length||checks.some(c=>c.passed!==true))throw new Error('Browser episode correctness/task attribution failed');
  const fsync=await host.collect({syncRequestIds:input.syncRequestIds,stimulusCount:count,taskEvidence:input.traceFile});
  const flush=input.analysis?.sameTaskFlushCalls;
  if(!Number.isSafeInteger(flush)||flush<0)throw new Error('Missing observed browser same-task flush count');
  const bridge=input.syncRequestIds.length;
  const evidence={probeActive:true,taskAttributed:true,stimulusCount:count,source:path.join(output,'input.json'),traceFile:input.traceFile};
  const counter=value=>({unit:'count',observationStatus:'observed',sampleCount:1,observedValue:value,evidence});
  const correctness={checks:[...checks,{name:'Real native fsync positive control observed',passed:host.positiveControl.fsyncCalls>0}]};
  results=[{id:'P12',producer:'browser',facet:'real-input-task',name:'real-host-input-task',status:'measured',workload,correctness,
    metrics:{syncBridgeCalls:counter(bridge),flushCalls:counter(flush)}},
   {id:'P12',producer:'native',facet:'real-input-task',name:'real-host-input-task',status:'measured',workload,correctness,metrics:{fsyncCalls:fsync}}];
  const {evaluatePerformance}=await import(pathToFileURL(path.resolve(__dirname,'../../../../support/performance/evaluator.mjs')).href);
  const evaluated=evaluatePerformance({schema:2,cases:results,referenceCases:[],environment:{scope:'P12 only; other coverage is evaluated by the aggregate gate'}});
  const rows=evaluated.rows.filter(row=>row.id==='P12'&&row.metric!=='coverage');
  let injectedNative=null;
  if(negativeSyncDraft){
    const attribution=JSON.parse(await fs.readFile(path.join(host.evidence,'task-attribution.json'),'utf8'));
    injectedNative=attribution.matches.find(row=>row.id===input.negativeInjection?.id);
    const rejected=['syncBridgeCalls','fsyncCalls'].every(key=>rows.some(row=>row.metric===key&&row.actual>0&&row.limit===0&&row.status==='failed'));
    if(bridge<1||fsync.observedValue<1||!rejected||input.negativeInjection?.accepted!==true||!injectedNative?.supported||injectedNative.fsyncCalls<1)
      throw new Error('The exact injected input-task request must produce native fsync and both P12 metrics must be rejected');
  }else gateFailed=rows.some(row=>!['passed','observed'].includes(row.status));
  await fs.writeFile(path.join(output,'p12-evaluation.json'),JSON.stringify({negativeControl:negativeSyncDraft,expected:negativeSyncDraft?'both specific metrics rejected':'normal budget evaluation',injectedNative,rows},null,2)+'\n');
 }catch(failure){error=failure;results=[{id:'P12',producer:'native',facet:'real-input-task',name:'real-host-input-task',status:'error',workload,correctness:{checks:[{name:'Real native/browser episode completed',passed:false}]},metrics:{},error:failure.stack||String(failure)}];}
 finally{
  if(host)try{await host.close()}catch(failure){error=error||failure;for(const row of results){row.status='error';row.correctness.checks.push({name:'Native JVM exited',passed:false});row.cleanupError=String(failure)}}
  await fs.writeFile(path.join(output,'observation.json'),JSON.stringify({schema:2,cases:results,negativeControl:negativeSyncDraft},null,2)+'\n');
  console.log(JSON.stringify({status:error?'error':gateFailed?'budget-failed':negativeSyncDraft?'negative-control-passed':'measured',report:path.join(output,'observation.json'),cases:results.map(r=>({producer:r.producer,metrics:r.metrics}))}));
  if(error||gateFailed)process.exitCode=1;
 }
})().catch(error=>{console.error(error);process.exitCode=1});