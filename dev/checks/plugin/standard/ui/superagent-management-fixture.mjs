export function developmentManagementSnapshot(){
 const config={communication:'简洁沟通',scope:'按原请求处理',delivery:'说明结果与证据',skills:{},overrides:{}};
 const model=(role,id)=>({id,model:id,name:id,provider:'local',profile:'fixture',role,localReady:true,roleDefault:true,reason:'',source:'saved_role_configuration'});
 return {workspaceId:'demo',workspaceBinding:'management-binding-1',action:'read',
  settings:{revision:1,policyVersion:'fixture-policy',blocks:{pause:{block:'pause',revision:0,value:{paused:false}},
   eval:{block:'eval',revision:1,value:{mode:'observe',timeoutSeconds:120,model:null}},
   executor:{block:'executor',revision:1,value:{model:null,maxWorkers:3,directory:'',prepare:'',blockedCommands:[]}},
   policy:{block:'policy',revision:1,value:{rules:[{id:'rule-a',name:'处理已授权的候选',enabled:true,instruction:'保留已有证据。'}],sources:{assistant:{allowed:[],admission:{}}}}}},
   sources:[{id:'assistant',kind:'assistant',title:{zh:'原对话',en:'Assistant'},description:{zh:'来自已授权的原对话。'},installed:true,revision:1,value:{enabled:true,config:{}},fields:[],restarts:[],labels:{},facts:{},capabilities:{fields:false,policy:false,sync:false}}],
   environment:{root:'/workspaces/default',variables:[{owner:'executor',enabled:true,variables:[{key:'DSH_SUPERAGENT_DIR',description:{zh:'本次任务目录'},ticket:true}]}]}},
  models:{default:{scope:'local',probed:false,exhaustive:false,orchestrator:model('orchestrator','main-model'),worker:model('worker','worker-model')},
   groups:[{id:'local',name:'本机提供方',models:[model('orchestrator','main-model'),{...model('worker','worker-model'),reasoning:{efforts:[{id:'high',name:'高'}]}}]}],failures:[]},
  prompts:{current:{revision:1,previousRevision:0,savedAt:'2026-12-01T00:00:00Z',source:'panel',config},selected:{revision:1,config},
   history:{revisions:[{revision:1,changed:['communication'],savedAt:'2026-12-01T00:00:00Z',source:'panel'},{revision:0,changed:[],source:'defaults'}],next_offset:null},
   status:{revision:1,notificationPending:false,sessions:[{sessionId:'orchestrator-fixture',role:'orchestrator',revision:0,running:false}]},defaultChanged:[],
   builtIn:{sections:['communication','scope','delivery'],defaults:config,parts:[{key:'runtime/shared',text:'保留真实证据。',base:'base-shared',roles:['orchestrator','worker'],placeholders:[]},
    {key:'runtime/environment',text:'环境：{variables}',base:'base-environment',roles:['orchestrator','worker'],placeholders:['{variables}']}],skillName:'^[a-z][a-z0-9-]*$',skillPrefix:'fixture-superagent-',builtin:['github','feishu']}}
 };
}

/** Install only the host boundary. This fixture never constructs or changes application DOM. */
export function installManagementHost({settings,desktop,skin,initial,activity,readFailure=false}){
 const clone=value=>structuredClone(value),original=clone(initial);
 const state={read:clone(initial),readOverride:null,calls:[],writes:[],externalWrites:0,pending:[],hold:[],saveMode:'normal',readFailure,previewFailure:false,unexpected:[]};
 const versions=new Map([[initial.prompts.current.revision,clone(initial.prompts.current.config)],[0,clone(initial.prompts.builtIn.defaults)]]);
 const envelope=(request,extra)=>({workspaceId:request.workspaceId,workspaceBinding:request.workspaceBinding,action:request.action,...extra});
 const error=(request,code,message,extra={})=>envelope(request,{error:{code,message,operationMayHaveCommitted:false},...extra});
 function block(id){return id.startsWith('source:')?state.read.settings.sources.find(source=>'source:'+source.id===id):state.read.settings.blocks[id];}
 function blockView(id){const value=block(id);return value?{block:id,revision:value.revision,value:clone(value.value)}:undefined;}
 function management(request){
  const expected={read:[],models:[],settings_save:['block','value','revision'],pause:['paused'],prompts_read:['revision','offset'],prompts_preview:['config'],prompts_save:['config','baseRevision']}[request.action];
  if(!expected||Object.keys(request).some(key=>!['workspaceId','workspaceBinding','action',...expected].includes(key)))return error(request,'invalid_request','请求字段无效。');
  if(request.workspaceId!==state.read.workspaceId||request.workspaceBinding!==state.read.workspaceBinding)return error(request,'forbidden','工作区授权已变化。');
  if(request.action==='read')return state.readFailure?error(request,'operation_failed','暂时无法读取工作区。'):envelope(request,clone(state.readOverride??state.read));
  if(request.action==='models')return envelope(request,{models:clone(state.read.models)});
  if(request.action==='prompts_read'){
   const prompts=clone(state.read.prompts),wanted=request.revision??prompts.current.revision;
   if(!versions.has(wanted))return error(request,'invalid_request','提示词版本不存在。');
   prompts.selected={revision:wanted,config:clone(versions.get(wanted))};
   if(request.offset!==undefined){prompts.history.revisions=prompts.history.revisions.slice(request.offset);prompts.history.next_offset=null;}
   return envelope(request,{prompts});
  }
  if(request.action==='prompts_preview'){
   if(state.previewFailure)return error(request,'operation_failed','预览暂时不可用。');
   const part=key=>state.read.prompts.builtIn.parts.find(part=>part.key===key);
   const parts=role=>[
    ...['runtime/shared','runtime/'+role].filter(key=>part(key)).map(key=>({name:key,key,kind:'fixed',text:request.config.overrides?.[key]?.text??part(key).text})),
    ...[['communication','## Communication'],['scope','## Ticket scope'],['delivery','## Delivery requirements']].map(([name,heading])=>({name,heading,kind:'team',text:request.config[name]?heading+'\n'+request.config[name]:''})),
    ...(part('runtime/environment')?[{name:'runtime/environment',key:'runtime/environment',kind:'generated',text:(request.config.overrides?.['runtime/environment']?.text??part('runtime/environment').text).replaceAll('{variables}','fixture host variables')}]:[])];
   const main=parts('orchestrator'),worker=parts('worker');
   return envelope(request,{preview:{orchestrator:main.map(part=>part.text).join('\n\n'),worker:worker.map(part=>part.text).join('\n\n'),parts:{orchestrator:main,worker},skills:clone(request.config.skills),scope:'仅预览草稿，不改变权限。'}});
  }
  if(state.saveMode==='failure')return error(request,'operation_failed','保存失败，修改未提交。');
  if(request.action==='settings_save'){
   const current=block(request.block);if(!current)return error(request,'source_not_installed','来源未安装。');
   if(current.revision!==request.revision)return error(request,'conflict','同一设置块已有新版本。',{block:blockView(request.block)});
   if(request.block==='executor'&&(!Number.isInteger(request.value.maxWorkers)||request.value.maxWorkers<1||request.value.maxWorkers>16))return error(request,'invalid_request','任务并发数无效。');
   if(JSON.stringify(current.value)!==JSON.stringify(request.value)){current.value=clone(request.value);current.revision++;state.read.settings.revision++;}
   state.writes.push(clone(request));
   if(state.saveMode==='missing_readback')return envelope(request,{saved:true,revision:current.revision});
   const extra={saved:true,revision:current.revision,policy_changed:request.block==='policy',restarting:state.saveMode==='restart',context_delivery:state.saveMode==='restart'?'pending':'injected',block:blockView(request.block),settings:clone(state.read.settings)};
   if(state.saveMode==='post_commit_failure')return envelope(request,{error:{code:'operation_failed',message:'配置已写入，后续应用未完成。',operationMayHaveCommitted:true},block:extra.block,settings:extra.settings});
   if(state.saveMode==='foreign_scope')return {...envelope(request,extra),workspaceBinding:'unrelated-binding'};
   return envelope(request,extra);
  }
  if(request.action==='pause'){
   const pause=state.read.settings.blocks.pause;if(pause.value.paused!==request.paused){pause.value.paused=request.paused;pause.revision++;}
   state.writes.push(clone(request));return envelope(request,{paused:pause.value.paused,block:blockView('pause'),settings:clone(state.read.settings)});
  }
  if(request.action==='prompts_save'){
   const prompts=state.read.prompts;
   if(request.baseRevision!==prompts.current.revision)return error(request,'conflict','提示词已有新版本。',{prompts:clone(prompts)});
   for(const part of prompts.builtIn.parts){const text=request.config.overrides?.[part.key]?.text;if(text!==undefined&&(part.placeholders??[]).some(token=>!text.includes(token)))return error(request,'invalid_request','内置段落缺少必要占位符。');}
   const prior=prompts.current.revision,next=prior+1;prompts.current={revision:next,previousRevision:prior,savedAt:'2026-12-01T01:00:00Z',source:'panel',config:clone(request.config)};
   prompts.selected=clone(prompts.current);versions.set(next,clone(request.config));prompts.history.revisions.unshift({revision:next,changed:['communication'],source:'panel'});
   prompts.status.revision=next;prompts.status.notificationPending=true;state.writes.push(clone(request));
   if(state.saveMode==='missing_readback')return envelope(request,{revision:next,effect:'next-request',context_delivery:'pending'});
   return envelope(request,{revision:next,effect:'next-request',context_delivery:'pending',prompts:clone(prompts)});
  }
  return error(request,'invalid_request','未实现操作。');
 }
 async function request(action,args){
  state.calls.push({action,args:clone(args)});
  let value;
  if(action==='management')value=management(args);
  else if(action==='directory')value={protocol:'superagent-workspace-v1',workspaces:[{project:state.read.workspaceId,scope:state.read.workspaceBinding,writable:true}]};
  else if(action==='tasks')value={protocol:'superagent-workspace-v1',workspaceId:state.read.workspaceId,workspaceBinding:state.read.workspaceBinding,
   master:{exists:true,running:false,turnStatus:{state:'completed'}},tickets:[],offset:0,tickets_total:0,has_more:false};
  else if(action==='questions')value=[];else if(action==='topics')value={};
  else{state.unexpected.push(action);throw Error('Unexpected bridge action '+action);}
  if(action==='management'&&state.hold.includes(args.action))return new Promise(resolve=>state.pending.push({action:args.action,resolve:()=>resolve(clone(value))}));
  return clone(value);
 }
 const originalFetch=window.fetch.bind(window);
 window.fetch=async(url,init)=>{
  const parsed=new URL(typeof url==='string'?url:url.url,location.href);
  if(parsed.pathname.startsWith('/chief/'))return new Response(JSON.stringify(await request(parsed.pathname.slice(7),JSON.parse(init?.body||'{}'))),{headers:{'Content-Type':'application/json'}});
  if(parsed.pathname==='/account-client')return new Response('{"status":"signed-out"}');return originalFetch(url,init);
 };
 window.Android={loadSettings:()=>JSON.stringify(settings),loadAppearance:()=>JSON.stringify({language:{value:'zh'},skin:{value:skin}}),setAppearance:()=>true,
  loadHistory:()=> '[]',listCards:()=> '[]',installedModelProviders:()=> '[]',hasMicPermission:()=>false,pcState:()=> 'connected',
  pcConnectionStatus:()=>JSON.stringify({state:'connected',transport:'ssh',sshConnected:true,checkedAt:Date.now(),validForMs:60000}),
  voiceState:()=>'{"state":"IDLE"}',updateState:()=> 'idle',updateVersion:()=> '',agentActivity:()=>activity,agentActivityHistory:()=>activity,
  publicCardPrivacy:()=> 'redact-private',mikaPhoneSettings:()=>'{"enabled":false,"configured":false,"baseUrl":""}',
  taskRead:(id,action,raw)=>{request(action,JSON.parse(raw)).then(value=>window.Native.onTaskRead(id,JSON.stringify({value})),error=>window.Native.onTaskRead(id,JSON.stringify({error:error.message})));}};
 localStorage.setItem('reduction.skin',skin);localStorage.setItem('reduction.lang','zh');
 if(desktop){const mark=()=>{if(!document.documentElement)return false;document.documentElement.classList.add('desktop-client');return true;};
  if(!mark()){const observer=new MutationObserver(()=>{if(mark())observer.disconnect();});observer.observe(document,{childList:true});}}
 window.managementFixture={configure:value=>Object.assign(state,value),release:(which=false)=>{
   const index=typeof which==='string'?state.pending.findIndex(item=>item.action===which):-1;
   const pending=typeof which==='string'?(index<0?[]:state.pending.splice(index,1)):which?[state.pending.pop()]:state.pending.splice(0);for(const item of pending)if(item)item.resolve();},
  remote:(id,patch)=>{const target=block(id);Object.assign(target.value,patch);target.revision++;state.externalWrites++;},
  bindPrompt:()=>{state.read.prompts.status.sessions=[{sessionId:'orchestrator-fixture',role:'orchestrator',revision:state.read.prompts.current.revision,running:true}];state.read.prompts.status.notificationPending=false;},
  replaceScope:()=>{state.read=clone(original);state.read.workspaceBinding='management-binding-next';},
  snapshot:()=>clone({read:state.read,calls:state.calls,writes:state.writes,externalWrites:state.externalWrites,pending:state.pending.length,pendingActions:state.pending.map(item=>item.action),unexpected:state.unexpected})};
}
