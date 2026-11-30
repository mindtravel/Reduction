"""Export measured native evidence into the shared schema; never recompute or relax budgets."""
from pathlib import Path
import hashlib,json

def load(path):return json.loads(Path(path).read_text())
def signature(path):return hashlib.sha256(Path(path).read_bytes()).hexdigest()

def export_schema2(detailed,folder):
    folder=Path(folder)
    cases=[]
    def version(summary):
        output=[]
        if not summary or summary.get('status')!='measured':return output
        sourceCases={case['name']:case for case in summary['cases']}
        timingPath=sourceCases['draft-save']['rawEvidence']['timing']
        countPath=sourceCases['draft-save']['rawEvidence']['counts']
        timing=load(timingPath);counting=load(countPath)
        timed={case['name']:case for case in timing['cases']};counted={case['name']:case for case in counting['cases']}
        tw={w['label']:w for w in timing['windows']};cw={w['label']:w for w in counting['windows']}
        sysPath=Path(countPath).parent/'syscall-windows.json';system=load(sysPath)
        sw={w['label']:w for w in system['windows']}
        inputs=Path(countPath).parent.parent/'production-inputs.json'
        control=Path(countPath).parent.parent/'counter-positive/report.json'
        if not control.exists():control=Path(countPath).parent.parent.parent/'counter-positive/report.json'
        controlPassed=control.exists() and load(control).get('status')=='passed'
        def evidence(stimulus,source,**more):
            return {'probeActive':True,'stimulusCount':stimulus,'source':str(source),'productionInputsSha256':signature(inputs),
                    'positiveControlCount':1 if controlPassed else 0,'counterPositiveControl':str(control) if controlPassed else None,**more}
        def metric(unit,raw=None,value=None,proof=None):
            observed=raw is not None and len(raw)>0 and all(v is not None for v in raw) or value is not None
            result={'unit':unit,'observationStatus':'observed' if observed else 'unsupported','sampleCount':len(raw) if raw is not None else 1 if value is not None else 0,'evidence':proof or {}}
            if raw is not None and observed:result['samples']=raw
            elif value is not None:result['observedValue']=value
            return result
        def correct(name):
            return {'checks':[{'name':'Real native harness and persisted readback completed in both passes','passed':timed[name]['status']=='measured' and counted[name]['status']=='measured'},
                {'name':'Production jar inputs unchanged','passed':not summary.get('sourceDrift')},
                {'name':'Private counter agent active','passed':counting.get('agentActive') is True}]}
        def counters(labels,stimulus):
            result={}
            for key,outKey in [('appForceCalls','appForceCalls'),('appFdSyncCalls','appFdSyncCalls'),('indexWrites','indexWritesCompleted'),('evidenceFiles','evidenceAtomicWrites'),('draftEvents','draftEvents'),('diagnosticEvents','diagnosticEvents')]:
                result[outKey]=metric('count',raw=[cw[n]['counters'].get(key) for n in labels],proof=evidence(stimulus,countPath,labels=labels))
            result['evidenceFilesCreated']=metric('count',raw=[cw[n].get('evidenceFilesDelta') for n in labels],proof=evidence(stimulus,countPath,labels=labels,measurement='Actual Files.walk regular-file count after minus before; immutable retain-all evidence store'))
            for key,outKey in [('fsyncCalls','osFsyncCalls'),('fdatasyncCalls','osFdatasyncCalls')]:
                values=[sw[n].get(key) if sw.get(n,{}).get('supported') else None for n in labels]
                result[outKey]=metric('count',raw=values,proof=evidence(stimulus,sysPath,nativeObservation=all(sw.get(n,{}).get('supported') for n in labels),probeActive=all(sw.get(n,{}).get('supported') for n in labels),labels=labels))
            return result
        label='p7-draft-episode'
        metrics=counters([label],1)
        output.append({'id':'P7','producer':'native','facet':'draft-save','name':'real-recordChatDraft-episode','status':'measured',
            'workload':{'events':1,'episodes':1,'semanticEvents':3,'K':1,'fixedStartupEvidenceFiles':0},'correctness':correct('draft-save'),'metrics':metrics,
            'phaseObservations':sourceCases['draft-save']['metrics']['phaseWindows'],
            'scope':'One real recordChatDraft call. Initialization and close are reported separately and not charged to this episode.'})
        for size in [100,10000]:
            cohorts=[x for x in timed['event-scale']['metrics']['cohorts'] if x['events']==size]
            countCohorts=[x for x in counted['event-scale']['metrics']['cohorts'] if x['events']==size]
            labels=[x['window'] for x in countCohorts]
            metrics=counters(labels,size)
            metrics['batchNs']=metric('ns',raw=[x['totalNs'] for x in cohorts],proof=evidence(size*len(cohorts),timingPath,eventsPerBatch=size))
            output.append({'id':'P7','producer':'native','facet':'event-batch','name':'fixed-payload-diagnostic-events','status':'measured',
                'workload':{'events':size,'fixedPayload':True,'fixedStartupEvidenceFiles':0,'payload':cohorts[0]['fixedPayload']},
                'correctness':correct('event-scale'),'metrics':metrics,
                'scope':'Finite-scale 100/10000 event experiment; batch totals are not one draft-save episode. Not a mathematical complexity proof.'})
        for size,key in [(20,'smallNs'),(100,'largeNs')]:
            cohorts=[x for x in counted['render-ack']['metrics']['cohorts'] if x['historyEntries']==size]
            labels=[name for x in cohorts for name in x['windows']]
            times=timed['render-ack']['metrics'][key]
            metrics={'ackNs':metric('ns',raw=times,proof=evidence(len(times),timingPath,historyMessages=size))}
            for counter in ['historyJsonCalls','historyEncodes','bodyDigestCalls','bodyDigestBytes']:
                metrics[counter]=metric('bytes' if counter.endswith('Bytes') else 'count',raw=[cw[n]['counters'][counter] for n in labels],proof=evidence(len(labels),countPath,labels=labels))
            output.append({'id':'P8','producer':'native','facet':'render-ack','name':'persisted-message-render-ack','status':'measured',
                'workload':{'historyMessages':size,'bodyUtf8Bytes':8192,'target':'latest persisted assistant message','warmupAcks':8},
                'correctness':correct('render-ack'),'metrics':metrics})
        m=counted['server-outbox']['metrics'];samples=m['pendingByEpisode']+[m['pendingFinal'],m['pendingFinal']]
        metrics={'pendingEvents':metric('count',raw=samples,proof=evidence(3,countPath,nativeObservation=True))}
        for key in ['recoveredEvents','uniquePersistedEvents','duplicateEvents','lostEvents','pendingFinal']:
            metrics[key]=metric('count',value=m[key],proof=evidence(3,countPath,nativeObservation=True))
        output.append({'id':'P11','producer':'native','facet':'server-outbox','name':'durable-draft-fact-outbox','status':'measured',
            'workload':{'episodes':3,'factsPerEpisode':3,'publicationUnavailableDuringEnqueue':True,'queueTarget':2},
            'correctness':correct('server-outbox'),'metrics':metrics,'readback':m,
            'scope':'Native committed facts are retained. This is distinct from browser diagnostic.pending.'})
        return output
    cases=version(detailed)
    p12=folder/'p12/observation.json'
    if p12.exists():cases+=load(p12).get('cases',[])
    else:
        cases.append({'id':'P12','producer':'native','facet':'real-native-input','name':'real-host-input-task','status':'unsupported',
            'workload':{'inputs':200},'correctness':{'checks':[{'name':'Real native/browser task linkage completed','passed':False}]},
            'metrics':{k:{'unit':'count','observationStatus':'unsupported','sampleCount':0,'evidence':{'probeActive':False,'nativeObservation':False,'taskAttributed':False},'reason':'Actual browser/native episode has not completed'} for k in ['fsyncCalls']}})
    reference=version(detailed.get('reference')) if detailed.get('reference') else []
    errors=[{'id':c['id'],'name':c['name'],'status':c['status'],'error':c.get('error','Native/browser observation is incomplete')} for c in cases if c.get('status')!='measured' or any(x.get('passed') is not True for x in c.get('correctness',{}).get('checks',[]))]
    if detailed.get('p12',{}).get('negativeControlExitCode') not in [None,0]:
        errors.append({'id':'P12-negative','name':'input-task native negative control','status':'validation-error','error':'Independent runtime negative control has not passed'})
    negativeControls=[]
    negativeFolder=Path(detailed.get('p12',{}).get('negativeControlEvidence') or folder/'p12-negative')
    negativeProof=negativeFolder/'p12-evaluation.json'
    if negativeProof.exists():
        proof=load(negativeProof);injected=proof.get('injectedNative') or {}
        rejected=all(any(row.get('metric')==key and row.get('actual',0)>0 and row.get('limit')==0 and row.get('status')=='failed' for row in proof.get('rows',[])) for key in ['syncBridgeCalls','fsyncCalls'])
        valid=proof.get('negativeControl') is True and injected.get('supported') is True and injected.get('fsyncCalls',0)>0 and rejected
        negativeControls.append({'name':'input-task native persistence','status':'passed' if valid else 'failed','evidence':str(negativeProof),'exactInjectedRequestId':injected.get('id'),'nativeFsyncCalls':injected.get('fsyncCalls')})
        if not valid:errors.append({'id':'P12-negative','status':'validation-error','error':'Exact injected request and specific budget rejection were not proved'})
    elif detailed.get('p12',{}).get('negativeControlExitCode')==0:
        errors.append({'id':'P12-negative','status':'validation-error','error':'Negative-control exit code has no retained runtime/evaluator proof'})
    if detailed.get('referenceStatus')=='unavailable':
        errors.append({'id':'reference','name':'explicit native reference','status':'unsupported','error':'Requested reference library was not measured successfully'})
    return {'schema':2,'status':'measured' if not errors else 'collection-error','gateStatus':detailed.get('gateStatus','failed'),'collectionErrors':errors,'negativeControls':negativeControls,'cases':cases,'referenceCases':reference,'reference':None if not reference else {'frozen':True,'sha256':signature(folder/'reference/production-inputs.json')},
        'environment':{'producer':'native','timingPassSeparateFromCounters':True,'systemTrace':'strace real child syscalls',
            'sourceDetailedReport':str(folder/'native-report.json'),'historicalNativeReference':detailed.get('referenceStatus','not-supplied')},
        'nativeBudgetChecks':detailed.get('checks',[]),'nativeGateStatus':detailed.get('gateStatus')}