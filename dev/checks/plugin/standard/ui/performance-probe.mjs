export function createMutationTracker({clock=()=>performance.now()}={}) {
  let sequence=0, ids=new WeakMap(), owners=new WeakMap(), initial=new Set(), batches=[];
  const identify=node=>{if(!node)return null;let id=ids.get(node);if(id===undefined){id=++sequence;ids.set(node,id);}return id;};
  const ownRow=node=>node?.nodeType===1&&node.classList?.contains('card-row')?String(node.dataset?.name??node.dataset?.key??''):null;
  const currentOwner=node=>{
    for(let at=node;at;at=at.parentNode){const key=ownRow(at);if(key)return key;}
    return null;
  };
  function reset(roots){
    initial=new Set();owners=new WeakMap();batches=[];
    const visit=(node,inherited)=>{
      initial.add(identify(node));const owner=ownRow(node)||inherited;
      if(owner)owners.set(node,new Set([owner]));
      for(const child of node.childNodes??[])visit(child,owner);
    };
    for(const root of roots)visit(root,null);
  }
  function capture(records){
    if(!records.length)return;
    const states=new Map(),deep=new Set(),rows=new Set();
    function noteOwner(node,hints=[]){
      if(!node)return;
      const known=new Set(owners.get(node)??[]);
      const own=ownRow(node),current=currentOwner(node);
      if(own)known.add(own);if(current)known.add(current);
      for(const hint of hints)if(hint)known.add(hint);
      if(known.size){owners.set(node,known);for(const key of known)rows.add(key);}
      return known;
    }
    function take(node,recursive=false,hints=[]){
      if(!node)return null;
      const id=identify(node),ownership=noteOwner(node,hints);
      if(!states.has(id))states.set(id,{id,type:node.nodeType,
        data:[3,4,7,8].includes(node.nodeType)?String(node.data??''):null,
        children:Array.from(node.childNodes??[],identify)});
      if(recursive&&!deep.has(id)){
        deep.add(id);for(const child of node.childNodes??[])take(child,true,ownership??[]);
      }
      return id;
    }
    const changes=records.map(record=>{
      const targetOwner=new Set(owners.get(record.target)??[]),current=currentOwner(record.target);
      if(current)targetOwner.add(current);
      const target=take(record.target,false,targetOwner);
      return {type:record.type,target,oldValue:record.oldValue,
        added:Array.from(record.addedNodes??[],node=>take(node,true,targetOwner)),
        removed:Array.from(record.removedNodes??[],node=>take(node,true,targetOwner)),
        previous:identify(record.previousSibling),next:identify(record.nextSibling)};
    });
    batches.push({at:clock(),states:[...states.values()],changes,touchedRows:[...rows]});
  }
  function summary(){
    let addedNodes=0,removedNodes=0,textWorkChars=0,textWorkBytes=0,characterChanges=0,records=0;
    const newIds=new Set(),touchedRows=new Set(),series=[],encoder=new TextEncoder();
    const difference=(before,after)=>{
      let left=0,right=0;
      while(left<before.length&&left<after.length&&before[left]===after[left])left++;
      if(left>0&&/[\uD800-\uDBFF]/.test(before[left-1]))left--;
      while(right<before.length-left&&right<after.length-left&&before[before.length-1-right]===after[after.length-1-right])right++;
      if(right&&(/[\uDC00-\uDFFF]/.test(before[before.length-right])||/[\uDC00-\uDFFF]/.test(after[after.length-right])))right--;
      return before.slice(left,right?before.length-right:undefined)+after.slice(left,right?after.length-right:undefined);
    };
    for(const batch of batches){
      const state=new Map(batch.states.map(node=>[node.id,{...node,children:[...node.children]}]));
      const before={addedNodes,removedNodes,textWorkChars,textWorkBytes};
      for(const key of batch.touchedRows)touchedRows.add(key);
      function subtree(roots,kind){
        const seen=new Set(),stack=[...roots];
        while(stack.length){
          const id=stack.pop();if(seen.has(id))throw Error('Overlapping or cyclic mutation subtree');
          seen.add(id);const node=state.get(id);if(!node)throw Error('Missing immutable mutation node '+id);
          if(kind==='added'){addedNodes++;if(!initial.has(id))newIds.add(id);}else removedNodes++;
          if(node.data!==null){textWorkChars+=node.data.length;textWorkBytes+=encoder.encode(node.data).byteLength;}
          stack.push(...node.children);
        }
      }
      for(let i=batch.changes.length-1;i>=0;i--){
        const change=batch.changes[i],target=state.get(change.target);if(!target)throw Error('Missing mutation target');
        records++;
        if(change.type==='characterData'){
          if(typeof change.oldValue!=='string'||target.data===null)throw Error('Missing characterData oldValue');
          const changed=difference(change.oldValue,target.data);
          textWorkChars+=changed.length;textWorkBytes+=encoder.encode(changed).byteLength;
          characterChanges++;target.data=change.oldValue;
        }else if(change.type==='childList'){
          subtree(change.added,'added');subtree(change.removed,'removed');
          const added=new Set(change.added);target.children=target.children.filter(id=>!added.has(id));
          if(change.removed.length){
            let index=change.next===null?-1:target.children.indexOf(change.next);
            if(index<0&&change.previous!==null){const prior=target.children.indexOf(change.previous);if(prior>=0)index=prior+1;}
            if(index<0){if(change.previous!==null||change.next!==null)throw Error('Mutation sibling history is incomplete');index=0;}
            target.children.splice(index,0,...change.removed);
          }
        }
      }
      series.push({at:batch.at,records:batch.changes.length,addedNodes:addedNodes-before.addedNodes,
        removedNodes:removedNodes-before.removedNodes,textWorkChars:textWorkChars-before.textWorkChars,
        textWorkBytes:textWorkBytes-before.textWorkBytes});
    }
    return {supported:true,records,addedNodes,removedNodes,textWorkChars,textWorkBytes,characterChanges,newNodes:newIds.size,touchedRows:[...touchedRows],series};
  }
  return {reset,capture,summary};
}

export function performanceProbeSource(options) {
  return 'globalThis.__performanceMutationTrackerFactory='+createMutationTracker.toString()+';\n('+installPerformanceProbe.toString()+')('+JSON.stringify(options)+');';
}

export function installPerformanceProbe(options) {
  const native = {
    add: EventTarget.prototype.addEventListener,
    remove: EventTarget.prototype.removeEventListener,
    get: Storage.prototype.getItem,
    set: Storage.prototype.setItem,
    removeItem: Storage.prototype.removeItem,
    clear: Storage.prototype.clear,
    scroll: Object.getOwnPropertyDescriptor(Element.prototype, 'scrollHeight'),
    digest: crypto.subtle?.digest?.bind(crypto.subtle),
    raf: requestAnimationFrame.bind(window),
    timer: setTimeout.bind(window)
  };
  const p = window.__performanceProbe = {
    options, native, armed: false, sequence: 0, phase: '', events: [], bridges: [],
    flushes: [], helperCalls: [], hashes: [], markdown: [], storage: [], mutations: [], scrollReads: [],
    scope: [], errors: [], submissions: [], controls: {}, xhrRequests: [], bridgeDelay: 0, storageDelay: 0,
    history: options.history, cards: options.cards, settings: options.settings,
    durableReceipts: {}, online: options.online!==false, tracePrefix: options.tracePrefix
  };
  p.mutationTracker=(globalThis.__performanceMutationTrackerFactory??createMutationTracker)();
  const now = () => performance.now();
  const mark = (kind, id) => performance.mark(p.tracePrefix + ':' + kind + ':' + id);
  const active = () => p.armed;
  const pause = ms => { const end = now() + ms; while (now() < end) {} };
  const next = () => ++p.sequence;
  p.begin = name => {
    if(p.observer)p.observer.takeRecords();
    p.phase = name;p.mutationTracker.reset(['messages','cardList'].map(id=>document.getElementById(id)).filter(Boolean));
    p.phaseStart = now(); p.armed = true;
    p.events = []; p.bridges = []; p.flushes = []; p.helperCalls = []; p.hashes = []; p.markdown = [];
    p.storage = []; p.mutations = []; p.scrollReads = []; p.errors = []; p.xhrRequests=[];
    mark('phase-start', name);
  };
  p.stop = () => {
    if (p.observer) p.mutationTracker.capture(p.observer.takeRecords());
    p.phaseEnd = now(); mark('phase-end', p.phase); p.armed = false;
  };
  const eventRows = new WeakMap();
  const wrappers = new WeakMap();
  const types = new Set(['input','keydown','compositionstart','compositionupdate','compositionend']);
  EventTarget.prototype.addEventListener = function(type, listener, configuration) {
    if (!listener || !types.has(type)) return native.add.call(this,type,listener,configuration);
    let byType = wrappers.get(listener); if (!byType) wrappers.set(listener,byType=new Map());
    let wrapper = byType.get(type);
    if (!wrapper) {
      wrapper = function(event) {
        if (!active() || event.target?.id !== 'textInput')
          return typeof listener === 'function' ? listener.call(this,event) : listener.handleEvent(event);
        let row = eventRows.get(event);
        if (!row) {
          row = {id:next(),type:event.type,key:event.key??null,inputType:event.inputType??null,
            composing:Boolean(event.isComposing),trusted:event.isTrusted,at:now(),ms:0,spans:[]};
          eventRows.set(event,row); p.events.push(row);
        }
        const id = next(); mark('handler-start',id); p.scope.push(id);
        const started = now();
        try { return typeof listener === 'function' ? listener.call(this,event) : listener.handleEvent(event); }
        finally {
          const ended = now(); row.ms += ended-started; row.end=ended;
          row.spans.push({id,at:started,end:ended,ms:ended-started});
          p.scope.pop(); mark('handler-end',id);
          if(options.captureInputFrame&&event.type==='input')native.raf(()=>{row.nextFrameAt=now();});
        }
      };
      byType.set(type,wrapper);
    }
    return native.add.call(this,type,wrapper,configuration);
  };
  EventTarget.prototype.removeEventListener = function(type,listener,configuration) {
    return native.remove.call(this,type,wrappers.get(listener)?.get(type)??listener,configuration);
  };
  const storageMethods={getItem:native.get,setItem:native.set,removeItem:native.removeItem,clear:native.clear};
  p.storageProbeSupported=Object.values(storageMethods).every(method=>typeof method==='function');
  p.flushProbeSupported=p.storageProbeSupported;
  for (const [method,original] of Object.entries(storageMethods)) {
    if(typeof original!=='function')continue;
    Storage.prototype[method] = function(...args) {
      if (!active())return original.apply(this,args);
      const area=this===localStorage?'local':this===sessionStorage?'session':null;
      if(!area)return original.apply(this,args);
      const id=next(),started=now(),mutation=method!=='getItem';
      // Count actual Web Storage API attempts, including throws and same-value writes.
      // A method call is not proof of disk durability or a native fsync.
      mark('storage',id);if(mutation)mark('flush',id);
      let failed=false;
      try { pause(p.storageDelay); return original.apply(this,args); }
      catch(error) { failed=true; throw error; }
      finally {
        const value=method==='setItem'?String(args[1]):undefined;
        const row={id,method,area,key:method==='clear'?null:String(args[0]),at:started,ms:now()-started,failed,
          chars:value?.length,syncHandler:p.scope.at(-1)??null};
        if(options.captureContainers&&area==='local'&&args[0]===options.draftKey&&method==='setItem'&&!failed){
          try{const parsed=JSON.parse(value),encoder=new TextEncoder();
            row.containerBytes=encoder.encode(value).byteLength;row.payloadBytes=encoder.encode(JSON.stringify(parsed.payload)).byteLength;
            row.pendingEvents=Array.isArray(parsed.diagnostic?.pending)?parsed.diagnostic.pending.length:null;
          }catch(error){row.inspectionError=String(error);}
        }
        p.storage.push(row);if(mutation)p.flushes.push(row);
      }
    };
  }
  if (native.scroll?.configurable && native.scroll.get) {
    Object.defineProperty(Element.prototype,'scrollHeight',{...native.scroll,get() {
      if (active() && ['messages','textInput','cardList'].includes(this.id))
        p.scrollReads.push({id:this.id,at:now(),syncHandler:p.scope.at(-1)??null});
      return native.scroll.get.call(this);
    }});
    p.scrollProbeSupported=true;
  }
  if (native.digest) {
    crypto.subtle.digest=function(algorithm,data) {
      if (active()) p.hashes.push({kind:'webcrypto',bytes:data.byteLength,at:now()});
      return native.digest(algorithm,data);
    };
    p.digestProbeSupported=true;
  }
  p.recordHash = bytes => { if(active())p.hashes.push({kind:'draft-sha256',bytes,at:now()}); };
  p.recordHelper = name => {
    if(active())p.helperCalls.push({name,at:now(),syncHandler:p.scope.at(-1)??null});
  };
  p.attach = async () => {
    const messages=document.getElementById('messages'), cards=document.getElementById('cardList');
    p.observer=new MutationObserver(records=>{if(active())p.mutationTracker.capture(records);});
    for(const target of [messages,cards].filter(Boolean))
      p.observer.observe(target,{subtree:true,childList:true,characterData:true,characterDataOldValue:true,attributes:true,attributeOldValue:true});
    p.mutationProbeSupported=Boolean(messages&&cards);
    const renderer=window.ReductionMarkdown;
    if (typeof renderer?.render==='function') {
      const render=renderer.render;
      renderer.render=function(text,...args) {
        if (active())p.markdown.push({at:now(),chars:String(text).length,text:String(text)});
        return render.call(this,text,...args);
      };
      p.markdownProbeSupported=true;
    }
    try {
      const {ComposerDrafts}=await import('/js/features/chat/composer-drafts.js');
      for(const name of ['flushDiagnostics','flushNow']) {
        const original=ComposerDrafts.prototype[name];
        if(typeof original!=='function')continue;
        ComposerDrafts.prototype[name]=function(...args){p.recordHelper(name);return original.apply(this,args);};
      }
      p.helperProbeSupported=typeof ComposerDrafts.prototype.flushDiagnostics==='function';
    } catch(error) {p.helperProbeSupported=false;p.helperProbeError=String(error);}
    const callbacks={...window.Native};
    for(const name of ['onHistoryChanged','onCardsChanged','onReplyBegin','onChatToken','onChatDone']){
      const original=callbacks[name];if(typeof original!=='function')continue;
      callbacks[name]=function(...args){
        if(!active())return original.apply(this,args);
        const id=next(),at=now();mark('handler-start',id);p.scope.push(id);
        try{return original.apply(this,args);}
        finally{const end=now();p.scope.pop();mark('handler-end',id);p.events.push({id,type:'native',name,at,end,ms:end-at,spans:[{id,at,end,ms:end-at}]});}
      };
    }
    window.Native=callbacks;
    p.readyAt=now();mark('ready','page');
  };
  p.snapshot = () => {
    let mutations;
    try {mutations=p.mutationTracker.summary();}
    catch(error){mutations={supported:false,error:String(error),addedNodes:null,removedNodes:null,textWorkChars:null,textWorkBytes:null,newNodes:null,touchedRows:[]};}
    const encoder=new TextEncoder();
    return {phase:p.phase,start:p.phaseStart,end:p.phaseEnd,events:p.events,bridges:p.bridges,flushes:p.flushes,helperCalls:p.helperCalls,
      hashes:p.hashes,markdown:p.markdown.map(({text,...row})=>({...row,bytes:encoder.encode(text).byteLength})),
      storage:p.storage,scrollReads:p.scrollReads,mutations,
      supported:{scroll:p.scrollProbeSupported,digest:p.digestProbeSupported,mutation:p.mutationProbeSupported&&mutations.supported,
        markdown:p.markdownProbeSupported,flush:p.flushProbeSupported,storage:p.storageProbeSupported,helper:p.helperProbeSupported},
      errors:p.errors,submissions:p.submissions,readyAt:p.readyAt,controls:p.controls,xhrRequests:p.xhrRequests,xhrProbeSupported:p.xhrProbeSupported};
  };
  if(options.realHost){
    const open=XMLHttpRequest.prototype.open,send=XMLHttpRequest.prototype.send,header=XMLHttpRequest.prototype.setRequestHeader;
    const metadata=new WeakMap();
    XMLHttpRequest.prototype.open=function(...args){
      const result=open.apply(this,args);
      metadata.set(this,{method:String(args[0]),url:new URL(String(args[1]),location.href).href,async:args[2]===undefined?true:Boolean(args[2])});
      return result;
    };
    XMLHttpRequest.prototype.send=function(...args){
      const info=metadata.get(this);
      if(!info||new URL(info.url).origin!==location.origin)return send.apply(this,args);
      const id=crypto.randomUUID();info.requestId=id;header.call(this,'X-Native-Perf-Id',id);
      const row={id,...info,sync:info.async===false,at:now(),end:null};
      if(active()){mark('xhr',id);p.xhrRequests.push(row);}
      try{return send.apply(this,args);}finally{row.end=now();}
    };
    p.requestIdFor=xhr=>metadata.get(xhr)?.requestId;
    p.xhrProbeSupported=true;
  }
  const returns=options.returnTypes??{};
  const emptyActivity=JSON.stringify({total:0,kinds:[],workflows:[],runs:[],backlog:{
    counts:Object.fromEntries(['待执行','执行中','受阻','待返工','待验收','已验收','已取消'].map(x=>[x,0])),
    open:Object.fromEntries(['待执行','执行中','受阻','待返工','待验收'].map(x=>[x,[]])),attempts:0,unclassifiedLegacyParents:[]}});
  const host={
    loadSettings:()=>JSON.stringify(p.settings), loadHistory:()=>JSON.stringify(p.history), listCards:()=>JSON.stringify(p.cards),
    cardSourceShortcuts:()=>'[]', agentActivity:()=>emptyActivity, voiceState:()=>JSON.stringify({state:'IDLE'}),
    hasMicPermission:()=>true, requestMicPermission:()=>{}, pcConnected:()=>false,pcState:()=>'disconnected',
    pcLibraryState:()=>'waiting',pcLibraryStatus:()=>JSON.stringify({state:'waiting'}),
    pcConnectionStatus:()=>JSON.stringify({state:'disconnected',transport:'ssh',sshConnected:false,generation:1,checkedAt:null,validForMs:0}),
    installedModelProviders:()=>'[]',getAppInfo:()=>'Isolated performance host',updateState:()=>'idle',updateVersion:()=>'',
    chatPageState:()=>returns.chatPageState==='void'?undefined:true,
    acknowledgeChatRender:()=>returns.acknowledgeChatRender==='void'?undefined:true,
    recordChatDraft:raw=>{
      const value=JSON.parse(raw); if(value.event==='saved'&&p.online)p.durableReceipts[value.eventId]=value;
      return p.online;
    },
    submitText:text=>{p.submissions.push(text);return false;},setWakeWordEnabled:()=>true,
    saveSettings:raw=>{
      const request=JSON.parse(raw),readOnly={settingsContext:p.settings.settingsContext,modelSettings:p.settings.modelSettings};p.settings=structuredClone(request.settings??request);
      if(readOnly.settingsContext){p.settings.settingsContext=readOnly.settingsContext;p.settings.modelSettings=readOnly.modelSettings;}
      return returns.saveSettings==='boolean'?true:JSON.stringify({version:1,ok:true,settings:p.settings});
    },
    taskRead(id,operation){native.timer(()=>window.Native.onTaskRead(id,JSON.stringify({value:operation.includes('list')?[]:{}})),0);}
  };
  if(!options.realHost)window.Android=Object.fromEntries(Object.entries(host).map(([name,fn])=>[name,function(...args){
    if(!active())return fn(...args);
    const id=next(),started=now();mark('bridge',id);let failed=false;
    try {pause(p.bridgeDelay);return fn(...args);}
    catch(error){failed=true;throw error;}
    finally {p.bridges.push({id,name,at:started,ms:now()-started,failed,syncHandler:p.scope.at(-1)??null});}
  }]));
}

export function analyzeTrace(input,prefix,events,bridges,flushes,requests=[],storage=[]) {
  const data=ArrayBuffer.isView(input)?JSON.parse(Buffer.from(input.buffer,input.byteOffset,input.byteLength).toString()):typeof input==='string'?JSON.parse(input):input;
  const rows=data?.traceEvents??[],allMarks=rows.filter(row=>row.name?.startsWith(prefix+':'));
  const phaseStart=allMarks.find(row=>row.name.startsWith(prefix+':phase-start:'));
  const phaseEnd=allMarks.findLast(row=>row.name.startsWith(prefix+':phase-end:'));
  const invalid=(reason,details={})=>({supported:false,reason,taskMs:[],forcedLayoutMs:[],forcedStyleAndLayoutMs:[],sameTaskBridgeCalls:null,sameTaskFlushCalls:null,sameTaskStorageReads:null,sameTaskStorage:null,syncRequestIds:[],...details});
  if(!phaseStart||!phaseEnd||phaseEnd.ts<phaseStart.ts)return invalid('Trace lacks complete measured phase markers');
  const thread=rows.filter(row=>row.pid===phaseStart.pid&&row.tid===phaseStart.tid);
  const marks=new Map(thread.filter(row=>row.name?.startsWith(prefix+':')).map(row=>[row.name,row]));
  const candidates=thread.filter(row=>row.ph==='X'&&Number.isFinite(row.dur)&&row.dur>=0&&/^(RunTask|ThreadControllerImpl::RunTask)$/.test(row.name))
    .sort((a,b)=>a.ts-b.ts||b.dur-a.dur);
  const tasks=[];
  for(const row of candidates){
    const prior=tasks.at(-1);
    if(prior&&row.ts>=prior.ts&&row.ts+row.dur<=prior.ts+prior.dur)continue;
    if(prior&&row.ts<prior.ts+prior.dur)return invalid('Ambiguous overlapping renderer task intervals');
    tasks.push(row);
  }
  function taskFor(start,end=start){
    if(!Number.isFinite(start)||!Number.isFinite(end)||end<start)return null;
    let low=0,high=tasks.length-1,index=-1;
    while(low<=high){const mid=(low+high)>>1;if(tasks[mid].ts<=start){index=mid;low=mid+1;}else high=mid-1;}
    const task=tasks[index];return task&&task.ts+task.dur>=end?task:null;
  }
  const markFor=(kind,id)=>marks.get(prefix+':'+kind+':'+id);
  const handlerTasks=new Set(),handlerIntervals=[];
  for(const event of events){
    const spans=[];
    for(const span of event.spans??[]){
      const start=markFor('handler-start',span.id),end=markFor('handler-end',span.id);
      if(!start||!end)return invalid('Missing handler span marker '+span.id);
      const task=taskFor(start.ts,end.ts);if(!task)return invalid('Missing complete RunTask for handler '+span.id);
      handlerTasks.add(task);spans.push([start.ts,end.ts]);
    }
    if(!spans.length)return invalid('Input event lacks measured handler spans');
    handlerIntervals.push(spans);
  }
  const attributed=new Map();
  for(const row of flushes)if(!['local','session'].includes(row.area)||!['setItem','removeItem','clear'].includes(row.method))
    return invalid('Flush observation is not an actual Web Storage mutation API attempt');
  if(storage.length&&JSON.stringify(storage.filter(row=>row.method!=='getItem').map(row=>row.id))!==JSON.stringify(flushes.map(row=>row.id)))
    return invalid('Storage mutation attempts and flush observations differ');
  for(const [kind,items] of [['bridge',bridges],['flush',flushes],['xhr',requests],['storage',storage]]){
    for(const item of items){
      const mark=markFor(kind,item.id),task=mark&&taskFor(mark.ts);
      if(!mark||!task)return invalid('Missing complete RunTask for '+kind+' '+item.id);
      attributed.set(kind+':'+item.id,task);
    }
  }
  const durations=intervals=>{
    const ordered=intervals.filter(([a,b])=>b>=a).sort((a,b)=>a[0]-b[0]||a[1]-b[1]);let sum=0,end=-Infinity;
    for(const [a,b] of ordered){sum+=Math.max(0,b-Math.max(a,end));end=Math.max(end,b);}return sum/1000;
  };
  const layoutEvents=thread.filter(row=>row.ph==='X'&&Number.isFinite(row.dur)&&['Layout','UpdateLayoutTree'].includes(row.name));
  const forcedLayoutMs=[],forcedStyleMs=[],forcedStyleAndLayoutMs=[];
  for(const spans of handlerIntervals){
    const layout=[],style=[];
    for(const row of layoutEvents)if(spans.some(([a,b])=>row.ts>=a&&row.ts+row.dur<=b)){
      (row.name==='Layout'?layout:style).push([row.ts,row.ts+row.dur]);
    }
    forcedLayoutMs.push(durations(layout));forcedStyleMs.push(durations(style));forcedStyleAndLayoutMs.push(durations([...layout,...style]));
  }
  const same=(kind,items)=>items.filter(item=>handlerTasks.has(attributed.get(kind+':'+item.id))).length;
  const taskMs=tasks.filter(row=>row.ts<phaseEnd.ts&&row.ts+row.dur>phaseStart.ts)
    .map(row=>(Math.min(row.ts+row.dur,phaseEnd.ts)-Math.max(row.ts,phaseStart.ts))/1000);
  if(!taskMs.length)return invalid('No renderer RunTask observations');
  const sameTaskStorage=Object.fromEntries(['local','session'].map(area=>{
    const rows=storage.filter(row=>row.area===area&&handlerTasks.has(attributed.get('storage:'+row.id)));
    return [area,{getItem:rows.filter(row=>row.method==='getItem').length,setItem:rows.filter(row=>row.method==='setItem').length,
      removeItem:rows.filter(row=>row.method==='removeItem').length,clear:rows.filter(row=>row.method==='clear').length,
      failedAttempts:rows.filter(row=>row.failed).length}];
  }));
  const controlStart=marks.get(prefix+':layout-control-start'),controlEnd=marks.get(prefix+':layout-control-end');
  const layoutControlObserved=Boolean(controlStart&&controlEnd&&layoutEvents.some(row=>row.ts>=controlStart.ts&&row.ts+row.dur<=controlEnd.ts));
  return {supported:true,reason:'',taskMs,forcedLayoutMs,forcedStyleMs,forcedStyleAndLayoutMs,
    layoutControlObserved,handlerTaskCount:handlerTasks.size,coveredHandlerSpans:handlerIntervals.reduce((n,v)=>n+v.length,0),
    sameTaskBridgeCalls:same('bridge',bridges),sameTaskFlushCalls:same('flush',flushes),
    sameTaskStorageReads:sameTaskStorage.local.getItem+sameTaskStorage.session.getItem,sameTaskStorage,
    syncRequestIds:requests.filter(row=>row.async===false&&handlerTasks.has(attributed.get('xhr:'+row.id))).map(row=>row.id),traceEvents:rows.length};
}
