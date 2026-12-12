// Synthetic metadata only. The production page and workspace client own all UI behavior.
export const questionKey = q => JSON.stringify([q.project, q.order, q.version]);
export function questionSamples() {
  return [
    {project:'alpha',order:'order-a',version:'version-a',kind:'input',subject:'mention',
      text:'请确认采用哪份合成样本？',decision:'请确认采用哪份合成样本？',event:'已核对两份原件',
      sourceText:'甲题来源：合成材料 A，供查看上下文。'},
    {project:'beta',order:'order-b',version:'version-b',kind:'input',subject:'assistant',
      text:'请选择下一步的合成范围？',decision:'请选择下一步的合成范围？',event:'已保留原始范围',
      sourceText:'乙题来源：合成材料 B，与甲题独立。'},
    {project:'alpha',order:'order-review',version:'version-review',kind:'review',reviewAvailable:true,
      text:'合成交付是否符合要求？',decision:'合成交付是否符合要求？',event:'汇报和验收证据已到齐',
      sourceText:'审批来源：合成验收回执。'}
  ];
}

export function installQuestionHost({settings,questions,desktop,skin,activity}) {
  const clone=value=>structuredClone(value);
  const key=q=>JSON.stringify([q.project,q.order,q.version]);
  const tasks=clone(questions);
  const state=window.questionFixture={
    questions:clone(questions),reads:[],answers:[],receipts:[],pendingAnswers:[],pendingReads:[],
    holdNextRead:false,pollCallbacks:[],unexpected:[],cardReads:[],updateActions:[],
    cards:[{id:'00000000-0000-4000-8000-000000000071',name:'合成资料/参考[甲]',purpose:'合成元数据',chars:0,updatedAt:1,locked:false,prompt:false},
      {id:'00000000-0000-4000-8000-000000000072',name:'对照资料/参考[甲]',purpose:'另一张同名合成卡',chars:0,updatedAt:1,locked:false,prompt:false}]
  };
  const interval=window.setInterval.bind(window);
  window.setInterval=(callback,delay,...args)=>{
    if(delay===15000)state.pollCallbacks.push(()=>callback(...args));
    return interval(callback,delay,...args);
  };
  state.poll=()=>{for(const callback of state.pollCallbacks)callback();};
  state.releaseRead=()=>{const read=state.pendingReads.shift();if(!read)throw Error('No held question read');read.resolve(read.snapshot);};
  state.answer=(reply,error=null)=>{
    const pending=state.pendingAnswers.shift();if(!pending)throw Error('No pending answer');
    state.receipts.push({request:clone(pending.request),reply:clone(reply),error});
    if(error){pending.reject(Error(error));return;}
    if(reply?.ok===true)state.questions=state.questions.filter(q=>key(q)!==key(pending.request));
    pending.resolve(reply);
  };
  async function api(action,args={}) {
    if(action==='questions') {
      state.reads.push({action,args:clone(args)});
      const snapshot=clone(state.questions);
      if(state.holdNextRead){state.holdNextRead=false;return new Promise(resolve=>state.pendingReads.push({resolve,snapshot}));}
      return snapshot;
    }
    if(action==='answer') {
      const request=clone(args);state.answers.push(request);
      return new Promise((resolve,reject)=>state.pendingAnswers.push({request,resolve,reject}));
    }
    if(action==='directory')return ['alpha','beta'].map(id=>({
      id,bound:true,scope:'synthetic-'+id,total:tasks.filter(q=>q.project===id).length,
      orders:tasks.filter(q=>q.project===id&&q.viewKind!=='chief').length,
      counts:{running:0,queued:0,attention:state.questions.filter(q=>q.project===id&&!q.answered).length,done:0}
    }));
    if(action==='topics')return {};
    if(action==='tasks') {
      const items=tasks.filter(q=>q.project===args.project).map(q=>({kind:q.viewKind||'order',id:q.order,title:'合成任务 '+q.order,status:'done'}));
      return {items,total:items.length,offset:0,topicCounts:{},internalLabels:[]};
    }
    if(action==='order'||action==='detail') {
      const q=tasks.find(q=>q.project===args.project&&q.order===args.id);
      if(!q)throw Error('Unknown synthetic task identity');
      return {id:q.order,project:q.project,title:'合成任务 '+q.order,goal:'合成任务 '+q.order,
        summary:'合成任务的情况与决定',status:'done',nodes:[],papers:[],originals:[],toolCalls:[]};
    }
    state.unexpected.push(action);throw Error('Unexpected synthetic workspace action: '+action);
  }
  window.Android={
    loadAppearance:()=>JSON.stringify({language:{value:'zh'},skin:{value:skin}}),
    loadSettings:()=>JSON.stringify(settings),saveSettings:raw=>{Object.assign(settings,JSON.parse(raw).settings);return JSON.stringify({version:1,ok:true,settings});},installedModelProviders:()=> '[]',
    loadHistory:()=> '[]',listCards:()=>JSON.stringify(state.cards),
    readCard:id=>{state.cardReads.push(id);throw Error('Question citation must not read CARD content');},
    hasMicPermission:()=>false,requestMicPermission:()=>{},voiceState:()=> '{"state":"IDLE"}',
    pcState:()=> 'disconnected',pcConnectionStatus:()=>JSON.stringify({version:1,state:'disconnected',checkedAt:0,expiresAt:0}),
    updateState:()=> 'ready',updateVersion:()=> '1.0.999',installUpdate:()=>state.updateActions.push('install'),
    checkUpdate:()=>state.updateActions.push('check'),
    agentActivity:()=>activity,agentActivityHistory:()=>activity,
    taskRead:(id,action,raw)=>{
      Promise.resolve().then(()=>api(action,JSON.parse(raw))).then(
        value=>window.Native.onTaskRead(id,JSON.stringify({value})),
        error=>window.Native.onTaskRead(id,JSON.stringify({error:error.message})));
    }
  };
  if(desktop) {
    const nativeFetch=window.fetch.bind(window);
    window.fetch=async(input,init)=>{
      const pathname=new URL(typeof input==='string'?input:input.url,location.href).pathname;
      if(pathname.startsWith('/chief/')) {
        try{return new Response(JSON.stringify(await api(pathname.slice(7),JSON.parse(init?.body||'{}'))),{headers:{'Content-Type':'application/json'}});}
        catch(error){return new Response(JSON.stringify({error:error.message}),{status:409,headers:{'Content-Type':'application/json'}});}
      }
      if(pathname==='/account-client')return new Response('{"status":"signed-out"}',{headers:{'Content-Type':'application/json'}});
      return nativeFetch(input,init);
    };
    const mark=()=>{if(!document.documentElement)return false;document.documentElement.classList.add('desktop-client');return true;};
    if(!mark()){const observer=new MutationObserver(()=>{if(mark())observer.disconnect();});observer.observe(document,{childList:true});}
  }
}
