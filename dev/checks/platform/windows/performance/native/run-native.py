#!/usr/bin/env python3
"""Native P7/P8/P11: measured JVM paths, separate timing and counter/syscall passes."""
from pathlib import Path
import argparse, hashlib, json, math, os, re, shutil, statistics, subprocess, tempfile, time, zipfile
from schema2 import export_schema2

HERE=Path(__file__).resolve().parent
ROOT=HERE.parents[5]

def sha(path): return hashlib.sha256(Path(path).read_bytes()).hexdigest()
def write(path,value): Path(path).write_text(json.dumps(value,ensure_ascii=False,indent=2)+'\n')
def percentile(values,q=.95):
    rows=sorted(values)
    return rows[max(0,math.ceil(q*len(rows))-1)] if rows else None

def run(command,folder,name,env=None,timeout=1800):
    started=time.monotonic()
    with (folder/(name+'.stdout.log')).open('w') as out,(folder/(name+'.stderr.log')).open('w') as err:
        result=subprocess.run(command,cwd=ROOT,env=env,stdout=out,stderr=err,timeout=timeout)
    record={'command':command,'cwd':str(ROOT),'exitCode':result.returncode,'seconds':time.monotonic()-started}
    write(folder/(name+'.json'),record)
    print(json.dumps({'step':name,'exitCode':result.returncode,'seconds':record['seconds']}),flush=True)
    return result.returncode

def cache_jar(group,artifact,version=None):
    base=Path.home()/'.gradle/caches/modules-2/files-2.1'/group/artifact
    found=sorted(base.glob((version or '*')+'/*/*.jar'))
    if not found: raise RuntimeError('Missing cached dependency: '+str(base))
    return found[-1]

def library_cp(library,classpath_file=None):
    if classpath_file:
        text=Path(classpath_file).read_text().strip()
        return [Path(p) for p in text.replace('\n',os.pathsep).split(os.pathsep) if p]
    return sorted(Path(library).glob('*.jar'))

def compile_tools(folder,jdk):
    build=folder/'build';build.mkdir()
    asm=cache_jar('org.ow2.asm','asm','9.6');commons=cache_jar('org.ow2.asm','asm-commons','9.6')
    for source,name in [(asm,'asm.jar'),(commons,'asm-commons.jar')]: shutil.copy2(source,build/name)
    classes=build/'agent-classes';classes.mkdir()
    command=[str(jdk/'bin/javac'),'--release','17','-encoding','UTF-8','-cp',str(asm)+os.pathsep+str(commons),'-d',str(classes),str(HERE/'NativeCounters.java'),str(HERE/'NativeCounterAgent.java')]
    if run(command,folder,'compile-agent')!=0: raise RuntimeError('Agent compilation failed')
    manifest=build/'MANIFEST.MF'
    manifest.write_text('Manifest-Version: 1.0\nPremain-Class: com.mindtravel.reduction.perftest.NativeCounterAgent\nClass-Path: asm.jar asm-commons.jar\n\n')
    agent=build/'native-counter-agent.jar'
    if run([str(jdk/'bin/jar'),'cfm',str(agent),str(manifest),'-C',str(classes),'.'],folder,'package-agent')!=0:raise RuntimeError('Agent jar failed')
    compiler=[cache_jar('org.jetbrains.kotlin','kotlin-compiler-embeddable','2.0.21'),
              cache_jar('org.jetbrains.kotlin','kotlin-stdlib','2.0.21'),cache_jar('org.jetbrains.kotlin','kotlin-script-runtime','2.0.21'),
              cache_jar('org.jetbrains.kotlin','kotlin-reflect'),cache_jar('org.jetbrains.intellij.deps','trove4j'),
              cache_jar('org.jetbrains','annotations'),cache_jar('org.jetbrains.kotlinx','kotlinx-coroutines-core-jvm')]
    write(folder/'tool-inputs.json',{'agent':{'path':str(agent),'sha256':sha(agent)},'compiler':[{'path':str(p),'sha256':sha(p)} for p in compiler],
                                   'ASM':[{'path':str(p),'sha256':sha(p)} for p in [asm,commons]]})
    return agent,compiler

def trace_windows(path,raw):
    marks={};calls=[];pending={}
    for line in path.read_text(errors='replace').splitlines():
        match=re.match(r'^\s*(\d+)\s+(\d+\.\d+)\s+(.*)$',line)
        if not match:continue
        pid,stamp,text=match.groups();stamp=float(stamp)
        marker=re.search(r'/markers/([^"/]+)\.(begin|end)"',text)
        if marker and 'openat(' in text and not re.search(r'= -1\b',text):marks.setdefault(marker[1],{})[marker[2]]=stamp
        start=re.match(r'(fsync|fdatasync)\((.*)',text)
        if start:
            function=start[1];target=re.search(r'<([^>]+)>',text)
            item={'pid':int(pid),'at':stamp,'function':function,'path':target[1] if target else None}
            result=re.search(r'= (-?\d+)',text)
            if result:item['return']=int(result[1]);calls.append(item)
            elif '<unfinished ...>' in text:pending[(pid,function)]=item
        resumed=re.match(r'<\.\.\. (fsync|fdatasync) resumed>.*= (-?\d+)',text)
        if resumed:
            item=pending.pop((pid,resumed[1]),None)
            if item:item['return']=int(resumed[2]);calls.append(item)
    windows=[]
    for window in raw.get('windows',[]):
        bounds=marks.get(window['label'],{})
        supported='begin' in bounds and 'end' in bounds and bounds['begin']<=bounds['end']
        observed=[c for c in calls if supported and bounds['begin']<=c['at']<=bounds['end']]
        windows.append({'label':window['label'],'supported':supported,'bounds':bounds,
            'fsyncCalls':sum(x['function']=='fsync' for x in observed) if supported else None,
            'fdatasyncCalls':sum(x['function']=='fdatasync' for x in observed) if supported else None,
            'failedCalls':sum(x['return']<0 for x in observed) if supported else None,
            'calls':observed})
    return {'trace':str(path),'pendingUnfinished':list(map(str,pending)),'windows':windows}

def execute_version(name,paths,folder,jdk,agent,compiler,strace):
    target=folder/name;target.mkdir()
    manifest=[{'path':str(p),'sha256':sha(p)} for p in paths if p.is_file()]
    if not paths:raise RuntimeError('Empty production runtime classpath')
    write(target/'production-inputs.json',manifest)
    cp=os.pathsep.join(map(str,paths));harness=target/'harness';harness.mkdir()
    fixtures=[ROOT/'runtime/api/testFixtures/TestEventSink.kt',ROOT/'runtime/config/testFixtures/TestSettingsGateway.kt']
    cmd=[str(jdk/'bin/java'),'-cp',os.pathsep.join(map(str,compiler)),'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler','-no-stdlib','-no-reflect','-jvm-target','17','-classpath',cp+os.pathsep+str(agent),'-d',str(harness),str(HERE/'NativePerformanceHarness.kt'),*map(str,fixtures)]
    if run(cmd,target,'compile-harness')!=0:return {'status':'compile-error','evidence':str(target)}
    runtime=str(harness)+os.pathsep+str(agent)+os.pathsep+cp
    env={k:v for k,v in os.environ.items() if not k.startswith('REDUCTION_') and k not in ['DEEPSEEK_API_KEY','JAVA_TOOL_OPTIONS','JDK_JAVA_OPTIONS','_JAVA_OPTIONS']}
    data=Path(tempfile.mkdtemp(prefix='native-perf-'+name+'-',dir=str(Path.home()/'.cache')))
    write(target/'data-location.json',{'dataRoot':str(data),'retained':True,'private':True})
    controlCompile=[str(jdk/'bin/javac'),'--release','17','-encoding','UTF-8','-cp',runtime,'-d',str(harness),str(HERE/'NativeCounterControl.java')]
    if run(controlCompile,target,'compile-counter-control')!=0:return {'status':'counter-control-compile-error','evidence':str(target)}
    control=[str(jdk/'bin/java'),'-javaagent:'+str(agent),'-Duser.home='+str(data/'home'),'-cp',runtime,'com.mindtravel.reduction.perftest.NativeCounterControl',str(target/'counter-positive'),str(data/'counter-positive')]
    if run(control,target,'counter-positive',env)!=0:return {'status':'counter-control-failed','evidence':str(target)}
    records={}
    for mode in ['timing','counts']:
        destination=target/mode;destination.mkdir()
        cmd=[str(jdk/'bin/java'),'-Xms256m','-Xmx1024m','-Duser.home='+str(data/'home'),'-Djava.io.tmpdir='+str(data)]
        if mode=='counts':cmd.append('-javaagent:'+str(agent))
        cmd+=['-cp',runtime,'com.mindtravel.reduction.perftest.NativePerformanceHarness',str(destination),str(data/mode),mode]
        trace=destination/'syscalls.log';localenv=dict(env)
        if mode=='counts' and strace:
            localenv['LD_LIBRARY_PATH']=str(strace.parent.parent/'lib/x86_64-linux-gnu')
            cmd=[str(strace),'-f','-ttt','-yy','-s','1024','-e','trace=fsync,fdatasync,openat','-o',str(trace),*cmd]
        status=run(cmd,target,mode,localenv)
        rawpath=destination/'raw.json'
        raw=json.loads(rawpath.read_text()) if rawpath.exists() else {'cases':[],'windows':[],'error':'No harness report'}
        records[mode]={'exitCode':status,'raw':raw,'path':str(rawpath)}
        if mode=='counts':
            traceData=trace_windows(trace,raw) if strace and trace.exists() else {'windows':[],'supported':False,'reason':'System tracer unavailable'}
            write(destination/'syscall-windows.json',traceData);records['syscalls']=traceData
    records['sourceDrift']=[x['path'] for x in manifest if sha(x['path'])!=x['sha256']]
    records['status']='measured' if not records['sourceDrift'] else 'drift'
    records['evidence']=str(target)
    write(target/'execution.json',{k:v for k,v in records.items() if k not in ['timing','counts','syscalls']})
    return records

def summarize(record):
    if record.get('status')!='measured':return {'status':record.get('status'),'cases':[]}
    timing=record['timing']['raw'];counts=record['counts']['raw']
    tc={x['name']:x for x in timing.get('cases',[])};cc={x['name']:x for x in counts.get('cases',[])}
    cw={x['label']:x for x in counts.get('windows',[])};sw={x['label']:x for x in record['syscalls'].get('windows',[])}
    result=[]
    def counter(label,key):return cw.get(label,{}).get('counters',{}).get(key) if counts.get('agentActive') else None
    def measurement(name,metrics,supported=None):
        row=tc.get(name,cc.get(name,{}));other=cc.get(name,{})
        valid=row.get('status')=='measured' and other.get('status')=='measured'
        result.append({'id':row.get('id'),'name':name,'workload':row.get('workload',{}),'status':'measured' if valid else 'error',
            'metrics':metrics,'supported':supported or {},'sampleCount':len(metrics.get('samples',[])) or 1,
            'rawEvidence':{'timing':record['timing']['path'],'counts':record['counts']['path']}})
    label='p7-draft-episode';sys=sw.get(label,{})
    fsync=(sys.get('fsyncCalls',0)+sys.get('fdatasyncCalls',0)) if sys.get('supported') else None
    measurement('draft-save',{'fsync':fsync,'osFsync':sys.get('fsyncCalls'),'osFdatasync':sys.get('fdatasyncCalls'),'syscallFailures':sys.get('failedCalls'),
        'appForceCalls':counter(label,'appForceCalls'),'appFdSyncCalls':counter(label,'appFdSyncCalls'),'indexWrites':counter(label,'indexWrites'),
        'evidenceFiles':cw.get(label,{}).get('evidenceFilesDelta'),'evidenceAtomicWrites':counter(label,'evidenceFiles'),'draftEvents':counter(label,'draftEvents'),'diagnosticEvents':counter(label,'diagnosticEvents'),
        'phaseWindows':[{**cw.get(n,{}),'syscalls':sw.get(n)} for n in ['p7-draft-init',label,'p7-draft-close']]},
        {'fsync':bool(sys.get('supported')),'counters':bool(counts.get('agentActive'))})
    scale=tc.get('event-scale',{}).get('metrics',{});scount=cc.get('event-scale',{}).get('metrics',{})
    small=scale.get('smallPerEventNs',[]);large=scale.get('largePerEventNs',[])
    ratio=(percentile(large)/percentile(small)) if small and large and percentile(small)>0 else None
    growth=[{'events':x['events'],'evidenceFiles':cw.get(x['window'],{}).get('evidenceFilesDelta'),'evidenceAtomicWrites':counter(x['window'],'evidenceFiles'),'fixedStartupConstant':0} for x in scount.get('cohorts',[])]
    measurement('event-scale',{'smallPerEventNs':small,'largePerEventNs':large,'smallP95Ns':percentile(small),'largeP95Ns':percentile(large),
        'perEventTimeRatio':ratio,'evidenceGrowth':growth,'samples':small+large,'finiteScaleOnly':True})
    ack=tc.get('render-ack',{}).get('metrics',{});ackcount=cc.get('render-ack',{}).get('metrics',{})
    small=ack.get('smallNs',[]);large=ack.get('largeNs',[]);labels=[n for x in ackcount.get('cohorts',[]) for n in x['windows']]
    metrics={'smallNs':small,'largeNs':large,'smallP95Ns':percentile(small),'largeP95Ns':percentile(large),
        'timeRatio':percentile(large)/percentile(small) if small and large and percentile(small)>0 else None,'samples':small+large}
    for key in ['historyJsonCalls','historyEncodes','bodyDigestCalls','bodyDigestBytes']:
        raw=[counter(n,key) for n in labels];metrics[key+'PerAck']=raw
        metrics[key]=max(raw) if raw and all(x is not None for x in raw) else None
    measurement('render-ack',metrics,{'counters':bool(counts.get('agentActive'))})
    outbox=cc.get('server-outbox',{}).get('metrics',{})
    measurement('server-outbox',outbox,{'nativeOutbox':True,'browserOutbox':False})
    return {'status':'measured','cases':result,'sourceDrift':record['sourceDrift']}

def evaluate(report,reference):
    checks=[];referenceCases={x['name']:x for x in reference.get('cases',[])} if reference else {}
    def check(case,key,value,limit,operator):
        baseline=referenceCases.get(case['name'],{}).get('metrics',{}).get(key)
        status='unsupported' if value is None else 'passed' if (value<limit if operator=='<' else value<=limit if operator=='<=' else value==limit) else 'failed'
        checks.append({'id':case['id'],'case':case['name'],'metric':key,'actual':value,'operator':operator,'limit':limit,
            'reference':baseline,'delta':value-baseline if isinstance(value,(int,float)) and isinstance(baseline,(int,float)) else None,'status':status})
    for case in report.get('cases',[]):
        if case['status']!='measured':checks.append({'id':case.get('id'),'case':case['name'],'status':'error'});continue
        m=case['metrics'];name=case['name']
        if name=='draft-save':check(case,'fsync',m['fsync'],1,'<=');check(case,'indexWrites',m['indexWrites'],1,'<=')
        elif name=='event-scale':
            check(case,'perEventTimeRatio',m['perEventTimeRatio'],2,'<=')
            for row in m['evidenceGrowth']:check(case,'evidenceFiles-'+str(row['events']),row['evidenceFiles'],row['events']+row['fixedStartupConstant'],'<=')
        elif name=='render-ack':
            check(case,'timeRatio',m['timeRatio'],2,'<');check(case,'historyJsonCalls',m['historyJsonCalls'],0,'==')
            check(case,'historyEncodes',m['historyEncodes'],0,'==');check(case,'bodyDigestCalls',m['bodyDigestCalls'],1,'<=')
        elif name=='server-outbox':
            for key,limit in [('pendingPeak',2),('pendingFinal',0),('duplicateEvents',0),('lostEvents',0)]:check(case,key,m.get(key),limit,'<=')
    return checks

def main():
    ap=argparse.ArgumentParser();ap.add_argument('--library');ap.add_argument('--classpath-file');ap.add_argument('--reference-library');ap.add_argument('--reference-classpath-file')
    ap.add_argument('--evidence','--output',dest='evidence',required=True);ap.add_argument('--java-home','--jdk',dest='java_home',default=os.environ.get('JAVA_HOME') or str(Path(shutil.which('javac') or 'javac').resolve().parent.parent))
    ap.add_argument('--strace',default=shutil.which('strace') or str(Path.home()/'.cache/reduction-performance-tools/strace-6.19/root/usr/bin/strace'))
    ap.add_argument('--cpu',type=float,default=1);ap.add_argument('--inputs',type=int,default=200)
    ap.add_argument('--prepare-only',action='store_true');args=ap.parse_args()
    folder=Path(args.evidence).resolve();folder.mkdir(parents=True,exist_ok=True)
    if (folder/'native-report.json').exists() or (folder/'build').exists():raise RuntimeError('Use a new evidence directory; prior results must remain intact')
    jdk=Path(args.java_home);before={str(p.relative_to(ROOT)):sha(p) for p in HERE.iterdir() if p.is_file()}
    write(folder/'test-inputs.json',before)
    agent,compiler=compile_tools(folder,jdk)
    if args.prepare_only:return 0
    if not args.library and not args.classpath_file:raise RuntimeError('--library or --classpath-file required')
    tracer=Path(args.strace) if args.strace and Path(args.strace).is_file() else None
    candidate=execute_version('candidate',library_cp(args.library,args.classpath_file),folder,jdk,agent,compiler,tracer)
    current=summarize(candidate);reference=None
    if args.reference_library or args.reference_classpath_file:
        reference=summarize(execute_version('reference',library_cp(args.reference_library,args.reference_classpath_file),folder,jdk,agent,compiler,tracer))
    checks=evaluate(current,reference)
    final={**current,'schema':1,'reference':reference,'referenceStatus':('measured' if reference.get('status')=='measured' else 'unavailable') if reference else 'not-supplied',
        'interpretation':'Within-run scale comparison is not historical before/after improvement; missing measurements never equal zero',
        'checks':checks,'testInputDrift':[p for p,h in before.items() if sha(ROOT/p)!=h]}
    final['gateStatus']='passed' if len(current.get('cases',[]))==4 and checks and all(c['status']=='passed' for c in checks) and not final['testInputDrift'] and not current.get('sourceDrift') and (reference is None or reference.get('status')=='measured') else 'failed'
    write(folder/'native-report.json',final)
    p12Command=['node',str(HERE/'run-p12.cjs'),'--output',str(folder/'p12'),'--library',str(args.library or ROOT/'platform/windows/build/install/reduction/lib'),'--java-home',str(jdk),'--cpu',str(args.cpu),'--inputs',str(args.inputs)]
    p12Exit=run(p12Command,folder,'p12-native-browser',env=os.environ.copy(),timeout=300)
    negativeCommand=list(p12Command)
    negativeCommand[negativeCommand.index('--output')+1]=str(folder/'p12-negative')
    negativeCommand+=['--negative-sync-draft','true']
    negativeExit=run(negativeCommand,folder,'p12-native-negative',env=os.environ.copy(),timeout=300)
    if p12Exit!=0 or negativeExit!=0:final['gateStatus']='failed'
    final['p12']={'normalExitCode':p12Exit,'negativeControlExitCode':negativeExit}
    write(folder/'native-report.json',final)
    write(folder/'report.json',export_schema2(final,folder))
    print(json.dumps({'gateStatus':final['gateStatus'],'report':str(folder/'native-report.json'),'checks':checks}),flush=True)
    return 0 if final['gateStatus']=='passed' else 1
if __name__=='__main__':raise SystemExit(main())