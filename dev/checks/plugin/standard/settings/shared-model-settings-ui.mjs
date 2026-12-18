import {importSource} from '../../../support/browser/source-modules.mjs';
import assert from 'node:assert/strict';
import {readFile,writeFile,mkdir} from 'node:fs/promises';
import {createHash} from 'node:crypto';
import {createRequire} from 'node:module';
import path from 'node:path';
import {openPreview,previewTaskActivity} from '../../../support/browser/browser-fixture.mjs';
import {sharedSettingsFixture} from '../../../support/browser/settings-fixture.mjs';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';
import {currentAssets} from '../../../support/browser/read-asset.mjs';
const {MODEL_PLUGIN_CATALOG} = await importSource('js/core/settings-template.js');

const fixturePath=new URL('./fixtures/shared-model-settings-native.json',import.meta.url);
const fixtureBytes=await readFile(fixturePath);
// The frozen receipt carries the conflict on the retired orchestrator role. Swap the two
// main-session roles so the same native shapes exercise the visible assistant role.
function moveOrchestratorToAssistant(value){
 if(Array.isArray(value))return value.map(moveOrchestratorToAssistant);
 if(!value||typeof value!=='object')return value;
 const roles=all=>['assistant','orchestrator','worker'].every(name=>name in all);
 const out={};
 for(const [key,item] of Object.entries(value))if(!roles(value)||!['assistant','orchestrator'].includes(key))out[key]=moveOrchestratorToAssistant(item);
 if(roles(value)){
  out.assistant=moveOrchestratorToAssistant(value.orchestrator);
  out.orchestrator=moveOrchestratorToAssistant(value.assistant);
  out.worker=moveOrchestratorToAssistant(value.worker);
 }
 if(value.role==='assistant')out.role='orchestrator';else if(value.role==='orchestrator')out.role='assistant';
 return out;
}
const native=moveOrchestratorToAssistant(JSON.parse(fixtureBytes));
assert.equal(native.syntheticOnly,true);
// Native RoleModelProfile.read/toJson and the UI decoder both fill every configurable
// provider into each role. Derive that set from the catalogue so a new provider never
// turns a stored fixture into a stale native snapshot.
const configurableProviders=MODEL_PLUGIN_CATALOG.providers.flatMap(({profiles})=>profiles)
  .filter(profile=>!profile.model).map(profile=>profile.id);
function withConfiguredProviders(settings){
  if(!settings?.roleModels)return settings;
  for(const role of Object.values(settings.roleModels))
    for(const id of configurableProviders)role[id]??={baseUrl:'',model:'',key:''};
  return settings;
}
for(const row of [native.chooseCandidate,native.keepCurrent]){
  for(const key of ['loadSettings','afterSyncLoadSettings'])withConfiguredProviders(row[key]);
  for(const key of ['normalSaveRequest','rejectedSaveRequest'])for(const side of ['settings','original'])withConfiguredProviders(row[key]?.[side]);
  withConfiguredProviders(row.normalSaveResponse?.settings);
  withConfiguredProviders(row.resolveResponse?.settings);
}
const output=path.resolve(process.argv[2]??'build/shared-settings-ui');
await mkdir(output,{recursive:true});
const report={status:'running',negativeControl:null,scenarios:[],gmTraces:[],gcTraces:[],
 actualNativeFixtureSha256:createHash('sha256').update(fixtureBytes).digest('hex'),assets:{}};
const doc=new URL('../../../../../docs/plugin/standard/settings/shared-model-settings.md',import.meta.url);
const gmLabels={GM01:'打开模型设置',GM02:'读取共享配置',GM03:'读取失败',GM04:'编辑任一角色',
 GM05:'提交原始快照',GM06:'提交并读回',GM07:'保存失败保稿',GM08:'配置版本冲突',
 GM09:'资料库已变化',GM10:'资料库已变化',GM11:'资料库已变化',GM12:'重新读取',
 GM13:'重新读取',GM14:'主动刷新',GM15:'放弃本页修改',GM16:'放弃冲突草稿',GM17:'放弃未确认草稿',GM18:'重新读取并放弃本页修改'};
const gcLabels={GC01:'查看冲突',GC02:'读回完整候选',GC03:'读取失败',GC04:'明确选择完整配置',
 GC05:'提交并读回目标角色',GC06:'解决失败',GC07:'重新读取候选',GC08:'放弃本次选择',
 GC09:'资料库已变化',GC10:'资料库已变化',GC11:'资料库已变化',GC12:'关闭未确认的候选视图'};
const {machine:gm}=await readDocumentedMachine(doc,{section:'编辑与保存',labels:gmLabels});
const {machine:gc}=await readDocumentedMachine(doc,{section:'明确选择冲突配置',labels:gcLabels});
const preview=await openPreview(),pages=[];
function installHost({settings,desktop,activity,language}) {
 const host=window.sharedSettingsHost={current:settings,saves:[],conflicts:[],calls:[],failLoad:false,
  saveReply:null,readReply:null,resolveReply:null,scopeOnSave:false,scopeOnRead:false,scopeOnResolve:false,guardBusy:false,busyChecks:[],
  realMedia:0,unexpectedRemote:0};
 const observed=method=>{
  const sheet=document.getElementById('settingsSheet'),dialog=document.getElementById('modelSettingsConflict');
  const before={method,gm:sheet?.dataset.modelState??'Closed',gc:dialog?.dataset.state??'Closed'};
  host.calls.push(before);
  if(host.guardBusy&&['Reading','Saving'].includes(before.gm)){
    document.getElementById('discardSettingsDraft').click();document.getElementById('closeSettings').click();
    document.getElementById('settingsBackdrop').click();window.onAndroidBack?.();
    host.busyChecks.push({kind:'form',before:before.gm,after:sheet.dataset.modelState,visible:!sheet.classList.contains('hidden')});
  }
  if(host.guardBusy&&['Reading','Resolving'].includes(before.gc)){
    document.getElementById('modelConflictClose').click();
    dialog.dispatchEvent(new Event('cancel',{cancelable:true}));window.onAndroidBack?.();
    host.busyChecks.push({kind:'conflict',before:before.gc,after:dialog.dataset.state,visible:dialog.open});
  }
 };
 if(navigator.mediaDevices)navigator.mediaDevices.getUserMedia=()=>{host.realMedia++;return Promise.reject(Error('No real media in this fixture'));};
 const foreign=()=>{host.current=structuredClone(host.current);host.current.settingsContext.libraryId='switched-library';};
 const answer=(value,which)=>{
  const reply=structuredClone(value);
  if(reply?.ok===true&&reply.settings)host.current=structuredClone(reply.settings);
  if(host[which])foreign();
  return typeof reply==='boolean'?reply:JSON.stringify(reply);
 };
 window.Android={
  loadAppearance:()=>JSON.stringify({language:{value:language}}),loadHistory:()=> '[]',listCards:()=> '[]',
  installedModelProviders:()=> '[]',hasMicPermission:()=>true,requestMicPermission:()=>{},
  pcState:()=> 'disconnected',voiceState:()=> '{"state":"IDLE"}',updateState:()=> 'idle',updateVersion:()=> '',
  agentActivity:()=>activity,agentActivityHistory:()=>activity,
  loadSettings(){observed('load');if(host.failLoad)throw Error('fixture unreadable');return JSON.stringify(host.current);},
  saveSettings(raw){observed('save');host.saves.push(JSON.parse(raw));return answer(host.saveReply,'scopeOnSave');},
  modelSettingsConflict(raw){
   const request=JSON.parse(raw);observed(request.mode);host.conflicts.push(request);
   return answer(request.mode==='read'?host.readReply:host.resolveReply,request.mode==='read'?'scopeOnRead':'scopeOnResolve');
  },
  taskRead(id,action){if(action==='chief-settings')host.unexpectedRemote++;setTimeout(()=>window.Native.onTaskRead(id,'{"value":[]}'),0);}
 };
 if(desktop){
  const nativeFetch=fetch.bind(window);window.fetch=(input,init)=>{
   const p=new URL(typeof input==='string'?input:input.url,location.href).pathname;
   if(['/chief/questions','/chief/topics','/chief/directory'].includes(p))return Promise.resolve(new Response('[]',{headers:{'Content-Type':'application/json'}}));
   if(p==='/chief/voice-service-settings')return Promise.resolve(Response.json({ok:true,service:'separate',revision:0,doubaoVoice:'',doubaoCredentialSet:false}));
   if(p==='/chief/local-api-settings')return Promise.resolve(Response.json({ok:true,id:'asr',endpoint:'https://asr.example',credentialSet:false,revision:0}));
   if(p==='/chief/tool-plugins')return Promise.resolve(Response.json({plugins:[]}));
   if(p==='/task-harness' && init?.method==='POST' && Object.keys(JSON.parse(init.body)).length===0) return Promise.resolve(Response.json({kind:'superagent',active:'superagent',providers:[{id:'superagent',label:'SuperAgent'},{id:'legacy',label:'旧版 Chief'}]}));
   return nativeFetch(input,init);
  };
  const mark=()=>{if(!document.documentElement)return false;document.documentElement.classList.add('desktop-client');return true;};
  if(!mark()){const observer=new MutationObserver(()=>{if(mark())observer.disconnect();});observer.observe(document,{childList:true});}
 }
}
const check=name=>report.scenarios.push(name);
const state=(page,kind)=>page.$eval(kind==='gm'?'#settingsSheet':'#modelSettingsConflict',(el,kind)=>kind==='gm'?el.dataset.modelState:el.dataset.state,kind);
async function waitState(page,kind,want){await page.waitForFunction(({kind,want})=>{
 const el=document.getElementById(kind==='gm'?'settingsSheet':'modelSettingsConflict');
 return (kind==='gm'?el.dataset.modelState:el.dataset.state)===want;
},{},{kind,want});}
const nativeState=(page,method,kind)=>page.evaluate(({method,kind})=>window.sharedSettingsHost.calls.findLast(row=>row.method===method)[kind],{method,kind});
const step=async(page,trace,event,kind,method)=>trace.push({event,state:method?await nativeState(page,method,kind):await state(page,kind)});
const set=async(page,id,value)=>page.$eval('#'+id,(el,value)=>{el.value=value;el.dispatchEvent(new Event('input',{bubbles:true}));},value);
const value=(page,id)=>page.$eval('#'+id,el=>el.value);
const gate=page=>page.evaluate(async()=>(await import('/js/features/chat/update-install.js')).prepareUpdateInstall({saveDraft(){}}));
async function configure(page,values){await page.evaluate(values=>Object.assign(window.sharedSettingsHost,values),values);}
async function setup(settings=native.chooseCandidate.loadSettings,{desktop=false,language='zh',width=390}={}){
 const page=await preview.newPage();pages.push(page);await page.setViewport({width,height:900,isMobile:!desktop});
 await page.evaluateOnNewDocument(installHost,{settings,desktop,language,activity:previewTaskActivity()});
 await page.goto(preview.origin+'/?capture=1',{waitUntil:'networkidle0'});await page.waitForSelector('#splash',{hidden:true});
 return page;
}
async function open(page,trace){await page.click('#settingsBtn');await waitState(page,'gm','Ready');
 if(trace){await step(page,trace,'GM01','gm','load');await step(page,trace,'GM02','gm');}}
async function editRole(page,role,configuration){
 await page.$eval('[data-model-role="'+role+'"]',el=>{el.open=true;});
 await page.select('#'+({assistant:'assistantProfile',worker:'workerPlugin'}[role]),configuration.plugin);
 const api=configuration[configuration.plugin];
 if(api)await page.evaluate(({role,api})=>{
  for(const [suffix,key] of [['Base','baseUrl'],['Model','model'],['Key','key']])document.getElementById(role+suffix).value=api[key];
  document.getElementById(role+'Model').dispatchEvent(new Event('input',{bubbles:true}));
 },{role,api});
}
async function review(page,row,trace){
 await configure(page,{readReply:row.readResponse});
 await page.$eval('[data-model-role="assistant"]',el=>{el.open=true;});
 await page.click('[data-model-conflict="assistant"]');await waitState(page,'gc','Choosing');
 if(trace){await step(page,trace,'GC01','gc','read');await step(page,trace,'GC02','gc');}
}
async function reload(page,trace,event){
 await page.click('#reloadModelSettings');await waitState(page,'gm','Ready');
 if(trace){await step(page,trace,event,'gm','load');await step(page,trace,'GM02','gm');}
}
try{
 for(const [kind,row] of Object.entries(native).filter(([key])=>['chooseCandidate','keepCurrent'].includes(key))){
  const page=await setup(row.loadSettings),gt=[];report.gmTraces.push(gt);await open(page,gt);
  assert.deepEqual(await page.$$eval('[data-model-role]',els=>els.map(el=>[el.dataset.modelRole,getComputedStyle(el).display])),[['assistant','block'],['worker','block']]);
  assert.equal(await page.$('#remoteChiefDialog'),null);
  await editRole(page,'assistant',row.rejectedSaveRequest.settings.roleModels.assistant);await step(page,gt,'GM04','gm');
  await configure(page,{saveReply:row.rejectedSaveResponse});await page.click('#saveSettings');await waitState(page,'gm','Conflict');
  await step(page,gt,'GM05','gm','save');await step(page,gt,'GM08','gm');
  const proposed=await value(page,'assistantModel');assert(proposed);assert(await gate(page));
  await reload(page,gt,'GM12');
  await reload(page,gt,'GM14');
  const ct=[];report.gcTraces.push(ct);
  // Preserve both another role's complete API draft and an ordinary preference.
  const worker=structuredClone(row.loadSettings.roleModels.worker),workerApi=worker[worker.plugin];
  if(workerApi){workerApi.model='synthetic-unsaved-worker';workerApi.key='synthetic-unsaved-worker-key';await editRole(page,'worker',worker);}
  await set(page,'assistantName','synthetic-unsaved-name');
  await review(page,row,ct);
  const read=await page.evaluate(()=>window.sharedSettingsHost.conflicts.at(-1));assert.deepEqual(read,row.readRequest);
  const candidates=await page.$$eval('#modelConflictChoices input[type="password"]',els=>els.map(el=>({type:el.type,value:el.value})));
  assert(candidates.some(x=>x.value.startsWith('synthetic-')));
  const firstSecret=await page.$('[data-configuration-source="current"] details[open] input[type="password"]');
  const reveal=await firstSecret.evaluateHandle(el=>el.closest('label').querySelector('button'));
  await reveal.asElement().click();assert.equal(await firstSecret.evaluate(el=>el.type),'text');
  await reveal.asElement().click();assert.equal(await firstSecret.evaluate(el=>el.type),'password');
  const keyStrings=candidates.map(x=>x.value).filter(Boolean);
  assert.equal(await page.evaluate(keys=>keys.some(key=>JSON.stringify({...localStorage}).includes(key)),keyStrings),false);
  assert.equal(await page.$$eval('[data-model-sync]',(els,keys)=>keys.some(key=>els.some(el=>el.textContent.includes(key))),keyStrings),false);
  await configure(page,{resolveReply:row.resolveResponse});
  const candidate=kind==='keepCurrent'?'current':row.resolveRequest.candidateId;
  await page.click('[data-resolve-candidate="'+candidate+'"]');await waitState(page,'gc','Closed');
  await step(page,ct,'GC04','gc','resolve');await step(page,ct,'GC05','gc');
  assert.deepEqual(await page.evaluate(()=>window.sharedSettingsHost.conflicts.at(-1)),row.resolveRequest);
  const selected=row.resolveResponse.settings.roleModels.assistant;
  assert.equal(await value(page,'assistantKey'),selected[selected.plugin]?.key??'');
  assert.equal(await value(page,'assistantName'),'synthetic-unsaved-name');
  if(workerApi){assert.equal(await value(page,'workerModel'),workerApi.model);assert.equal(await value(page,'workerKey'),workerApi.key);}
  assert(await gate(page),'Resolving the assistant must not mark other drafts saved');
  await configure(page,{saveReply:row.staleResolveResponse});await page.click('#saveSettings');
  const edit=await page.evaluate(()=>window.sharedSettingsHost.saves.at(-1));
  assert.deepEqual(edit.original.roleModels.worker,row.loadSettings.roleModels.worker);
  assert.equal(edit.original.settingsContext.roleRevisions.worker,row.loadSettings.settingsContext.roleRevisions.worker);
  assert.deepEqual(edit.original.roleModels.assistant,selected);
  assert.equal(edit.original.settingsContext.roleRevisions.assistant,row.resolveResponse.settings.settingsContext.roleRevisions.assistant);
  assert.equal(edit.settings.assistantName,'synthetic-unsaved-name');
  assert.deepEqual(edit.settings.roleModels.orchestrator,row.loadSettings.roleModels.orchestrator);
  if(workerApi)assert.equal(edit.settings.roleModels.worker[worker.plugin].key,workerApi.key);
  assert(await gate(page));
  check('Actual native '+kind+' receipts drive full candidate selection and rebase only the assistant, preserving the worker, the hidden orchestrator and preference drafts');
 }
 // Exact native normal-save receipt: this test observes the stored readback, not an echo.
 {
  const row=native.chooseCandidate,page=await setup(row.normalSaveRequest.original,{desktop:true,width:1120}),trace=[];report.gmTraces.push(trace);
  await open(page,trace);
  const transient=structuredClone(row.normalSaveRequest.original.roleModels.assistant);
  transient[transient.plugin].model+='-draft';await editRole(page,'assistant',transient);await step(page,trace,'GM04','gm');
  await editRole(page,'assistant',row.normalSaveRequest.settings.roleModels.assistant);
  for(const key of ['assistantName','wakePhrase'])if(row.normalSaveRequest.original[key]!==row.normalSaveRequest.settings[key])await set(page,key,row.normalSaveRequest.settings[key]);
  await configure(page,{saveReply:row.normalSaveResponse});await page.click('#saveSettings');await waitState(page,'gm','Ready');
  await step(page,trace,'GM05','gm','save');await step(page,trace,'GM06','gm');
  assert.deepEqual(await page.evaluate(()=>window.sharedSettingsHost.saves.at(-1)),row.normalSaveRequest);
  assert.equal(await value(page,'assistantName'),row.normalSaveResponse.settings.assistantName);
  assert.equal(await gate(page),null);
  check('Desktop common Save sends the original bound snapshot and accepts the exact native committed readback');
 }
 // No string truthiness or library switch can settle an old form.
 for(const failure of ['boolean','malformed','wrong-scope','switch-after-save']){
  const page=await setup(),trace=[];report.gmTraces.push(trace);await open(page,trace);
  const draft=structuredClone(native.chooseCandidate.rejectedSaveRequest.settings.roleModels.assistant);
  await editRole(page,'assistant',draft);await step(page,trace,'GM04','gm');
  let result=structuredClone(native.chooseCandidate.resolveResponse);
  if(failure==='boolean')result=true;
  if(failure==='malformed')result={version:1,ok:'true',settings:result.settings};
  if(failure==='wrong-scope')result.settings.settingsContext.libraryId='foreign-receipt';
  await configure(page,{saveReply:result,scopeOnSave:failure==='switch-after-save'});
  await page.click('#saveSettings');
  await step(page,trace,'GM05','gm','save');
  await step(page,trace,['wrong-scope','switch-after-save'].includes(failure)?'GM11':'GM07','gm');
  assert.equal(await value(page,'assistantKey'),draft[draft.plugin].key);assert(await gate(page));
  assert.equal(await page.$eval('#settingsSheet',el=>el.classList.contains('hidden')),false);
 }
 check('Legacy Boolean, malformed and wrong-library or late save receipts preserve drafts and cannot report success');
 // Actual polling of native library identity invalidates both ready and editing forms.
 for(const editing of [false,true]){
  const page=await setup(),trace=[];report.gmTraces.push(trace);await open(page,trace);
  if(editing){await editRole(page,'assistant',native.chooseCandidate.rejectedSaveRequest.settings.roleModels.assistant);await step(page,trace,'GM04','gm');}
  await page.evaluate(()=>{window.sharedSettingsHost.current.settingsContext.libraryId='replacement-library';});
  await waitState(page,'gm','Unavailable');await step(page,trace,editing?'GM10':'GM09','gm');
  const before=await page.evaluate(()=>window.sharedSettingsHost.saves.length);
  await page.evaluate(async()=>(await import('/js/features/settings/settings.js')).saveSettingsForm());
  assert.equal(await page.evaluate(()=>window.sharedSettingsHost.saves.length),before);
  await reload(page,trace,'GM13');
 }
 {
  const page=await setup(),trace=[];report.gmTraces.push(trace);await configure(page,{failLoad:true});
  await page.click('#settingsBtn');await waitState(page,'gm','Unavailable');
  await step(page,trace,'GM01','gm','load');await step(page,trace,'GM03','gm');
  assert.equal(await page.evaluate(()=>window.sharedSettingsHost.saves.length),0);
  await configure(page,{failLoad:false});await reload(page,trace,'GM13');
 }
 check('Unreadable libraries never become default writes; native scope changes block old drafts before submission');
 // Conflict negative cases and explicit retry/cancel use only real native failure envelopes.
 for(const failure of ['read-failed','resolve-failed','read-scope','choose-scope','resolve-scope','wrong-role']){
  const row=native.chooseCandidate,page=await setup(),trace=[];report.gcTraces.push(trace);await open(page);
  await set(page,'assistantName','keep-this-preference');
  const malformed=structuredClone(row.readResponse);malformed.role='worker';
  await configure(page,{readReply:failure==='read-failed'?row.wrongLibraryReadResponse:failure==='wrong-role'?malformed:row.readResponse,
    scopeOnRead:failure==='read-scope'});
  await page.$eval('[data-model-role="assistant"]',el=>{el.open=true;});await page.click('[data-model-conflict="assistant"]');
  await step(page,trace,'GC01','gc','read');
  if(['read-failed','wrong-role','read-scope'].includes(failure)){
   await waitState(page,'gc','Unavailable');await step(page,trace,failure==='read-scope'||failure==='read-failed'?'GC09':'GC03','gc');
   await page.click('#modelConflictClose');await step(page,trace,'GC12','gc');
  }else{
   await step(page,trace,'GC02','gc');
   if(failure==='choose-scope'){
    await page.evaluate(()=>{window.sharedSettingsHost.current.settingsContext.libraryId='replacement-library';});
    await waitState(page,'gc','Unavailable');await step(page,trace,'GC10','gc');
    await page.click('#modelConflictClose');await step(page,trace,'GC12','gc');
   }else{
    await configure(page,{resolveReply:failure==='resolve-failed'?row.unknownCandidateResponse:row.resolveResponse,scopeOnResolve:failure==='resolve-scope'});
    await page.click('[data-resolve-candidate="'+row.resolveRequest.candidateId+'"]');
    await step(page,trace,'GC04','gc','resolve');await step(page,trace,failure==='resolve-scope'?'GC11':'GC06','gc');
    if(failure==='resolve-failed'){
     await configure(page,{readReply:row.readResponse});await page.click('#modelConflictReload');await waitState(page,'gc','Choosing');
     await step(page,trace,'GC07','gc','read');await step(page,trace,'GC02','gc');
     await page.click('#modelConflictClose');await step(page,trace,'GC08','gc');
    }else{await page.click('#modelConflictClose');await step(page,trace,'GC12','gc');}
   }
  }
  assert.equal(await value(page,'assistantName'),'keep-this-preference');assert(await gate(page));
  assert.equal(await page.$$eval('#modelConflictChoices input',els=>els.length),0);
 }
 check('Wrong-role, scope-changing, invalid-candidate and unconfirmed conflict operations never clear other drafts or claim success');

 // Local discard remains usable without a readable library and never writes.
 for(const scenario of ['Editing','Conflict','Unavailable']){
  const page=await setup(),trace=[];report.gmTraces.push(trace);await configure(page,{guardBusy:true});await open(page,trace);
  await editRole(page,'assistant',native.chooseCandidate.rejectedSaveRequest.settings.roleModels.assistant);
  await step(page,trace,'GM04','gm');
  if(scenario!=='Editing'){
   await configure(page,{saveReply:scenario==='Conflict'?native.chooseCandidate.rejectedSaveResponse:true});
   await page.click('#saveSettings');await step(page,trace,'GM05','gm','save');
   await step(page,trace,scenario==='Conflict'?'GM08':'GM07','gm');
   if(scenario==='Unavailable'){
    await page.evaluate(()=>{window.sharedSettingsHost.current.settingsContext.libraryId='replacement-library';});
    await waitState(page,'gm','Unavailable');await step(page,trace,'GM10','gm');
   }
  }
  await configure(page,{failLoad:true});
  const before=await page.evaluate(()=>({saves:window.sharedSettingsHost.saves.length,conflicts:window.sharedSettingsHost.conflicts.length,loads:window.sharedSettingsHost.calls.filter(x=>x.method==='load').length}));
  assert(await gate(page));await page.click('#discardSettingsDraft');
  await step(page,trace,{Editing:'GM15',Conflict:'GM16',Unavailable:'GM17'}[scenario],'gm');
  assert.equal(await gate(page),null);
  assert.equal(await value(page,'assistantKey'),'');
  assert.deepEqual(await page.evaluate(()=>({saves:window.sharedSettingsHost.saves.length,conflicts:window.sharedSettingsHost.conflicts.length,loads:window.sharedSettingsHost.calls.filter(x=>x.method==='load').length})),before);
  assert.equal(await page.$eval('#settingsSheet',el=>el.classList.contains('hidden')),true);
  assert(await page.evaluate(()=>window.sharedSettingsHost.busyChecks.every(x=>x.before===x.after&&x.visible)));
 }
 {
  const page=await setup(),trace=[];report.gmTraces.push(trace);await open(page,trace);
  await editRole(page,'assistant',native.chooseCandidate.rejectedSaveRequest.settings.roleModels.assistant);await step(page,trace,'GM04','gm');
  await reload(page,trace,'GM18');assert.equal(await gate(page),null);
 }
 check('Offline local discard clears only the UI draft and unknown observation, sends no request, and busy read/save cannot be closed or discarded');

 // A provider already present in the library remains selectable even if absent locally.
 {
  const initial=sharedSettingsFixture();
  initial.roleModels.assistant.plugin='ext-other-device';
  initial.roleModels.assistant['ext-other-device']={baseUrl:'https://synthetic.invalid/v1',model:'synthetic-original-model',key:'synthetic-original-key',pluginOptions:{thinking:{type:'enabled'}}};
  const page=await setup(initial);await open(page);
  assert.equal(await value(page,'assistantKey'),'synthetic-original-key');
  await page.select('#assistantProfile','deepseek');await page.select('#assistantProfile','ext-other-device');
  assert.equal(await value(page,'assistantKey'),'synthetic-original-key');
  await page.$eval('[data-model-role="worker"]',el=>{el.open=true;});await page.select('#workerPlugin','ext-other-device');
  assert.equal(await value(page,'workerKey'),'','Selecting a shared provider cannot copy another role credential');
  await set(page,'workerKey','synthetic-worker-only');await set(page,'workerModel','synthetic-worker-model');
  await set(page,'assistantModel','synthetic-assistant-edit');
  await configure(page,{saveReply:{version:1,ok:false,code:'invalid_settings',message:'fixed'}});
  await page.click('#saveSettings');
  const edit=await page.evaluate(()=>window.sharedSettingsHost.saves.at(-1));
  assert.equal(edit.settings.roleModels.assistant['ext-other-device'].key,'synthetic-original-key');
  assert.deepEqual(edit.settings.roleModels.assistant['ext-other-device'].pluginOptions,{thinking:{type:'enabled'}});
  assert.equal(edit.settings.roleModels.worker['ext-other-device'].key,'synthetic-worker-only');
  assert.equal(edit.settings.roleModels.worker['ext-other-device'].model,'synthetic-worker-model');
  assert.equal(edit.settings.roleModels.assistant['ext-other-device'].model,'synthetic-assistant-edit');
 }
 check('Shared uninstalled providers remain editable/selectable; provider switches preserve options without copying another role key');

 // A custom entry asks the host which interface its address speaks; the user chooses nothing.
 {
  const initial=sharedSettingsFixture();
  initial.roleModels.assistant.plugin='ext-other-device';
  initial.roleModels.assistant['ext-other-device']={baseUrl:'https://synthetic.invalid/v1',model:'synthetic-original-model',key:'synthetic-original-key'};
  const page=await setup(initial);await open(page);
  await page.$eval('[data-model-role="assistant"]',el=>{el.open=true;});
  const line=()=>page.$eval('[data-model-role="assistant"] [data-model-detected]',el=>el.textContent);
  const advanced=()=>page.$eval('[data-model-role="assistant"] [data-model-advanced]',el=>[el.hidden,el.open]);
  const saves=()=>page.evaluate(()=>window.sharedSettingsHost.saves.length);
  assert.deepEqual(await advanced(),[false,false],'The manual override stays shut');
  assert.equal(await page.$eval('#assistantModel',el=>el.list?.id),'assistantModelNames','The model name is free text with suggestions');
  await page.evaluate(()=>{
   const host=window.sharedSettingsHost;host.probes=[];host.probeReply={ok:false,protocol:'',label:'',message:'synthetic-failure。'};
   window.Android.detectModelEndpoint=raw=>{host.probes.push(JSON.parse(raw));return Promise.resolve(JSON.stringify(host.probeReply));};
  });
  await configure(page,{saveReply:{version:1,ok:false,code:'invalid_settings',message:'fixed'}});
  const before=await saves();
  await page.click('#saveSettings');
  assert.equal(await saves(),before+1,'An entry saved unchanged is not probed');
  assert.equal(await page.evaluate(()=>window.sharedSettingsHost.probes.length),0);
  await set(page,'assistantModel','synthetic-second-model');
  assert.equal(await line(),'保存时自动识别接口类型');
  await page.click('#saveSettings');
  await page.waitForFunction(()=>window.sharedSettingsHost.probes.length===1&&document.getElementById('settingsSheet').dataset.modelState==='Editing');
  assert.equal(await saves(),before+1,'A failed detection is shown before anything is saved');
  assert((await line()).startsWith('synthetic-failure。'));
  assert.deepEqual(await advanced(),[false,true],'A failed detection offers the manual override');
  await configure(page,{probeReply:{ok:true,protocol:'messages',label:'Synthetic Messages',message:''}});
  await set(page,'assistantModel','synthetic-third-model');
  await page.click('#saveSettings');
  await page.waitForFunction(count=>window.sharedSettingsHost.saves.length>count,{},before+1);
  const saved=await page.evaluate(()=>window.sharedSettingsHost.saves.at(-1));
  assert.equal(saved.settings.roleModels.assistant['ext-other-device'].protocol,'messages');
  assert.equal(saved.settings.roleModels.assistant['ext-other-device'].model,'synthetic-third-model');
  assert.equal(await line(),'已识别：Synthetic Messages');
  assert.deepEqual(await page.evaluate(()=>window.sharedSettingsHost.probes.map(row=>[row.baseUrl,row.model,row.key])),
   [['https://synthetic.invalid/v1','synthetic-second-model','synthetic-original-key'],['https://synthetic.invalid/v1','synthetic-third-model','synthetic-original-key']]);
 }
 check('A new or edited custom entry is probed by the host on save; failure is shown with the override, success is saved and named');
 // The saved choice's balance or plan shows under the role's title; the page asks the host and never sends a key.
 {
  const initial=sharedSettingsFixture();
  initial.roleModels.assistant.plugin='deepseek';
  const page=await setup(initial,{desktop:true,width:1120});
  await page.evaluate(()=>{
   const host=window.sharedSettingsHost;host.accountAsks=[];
   host.accountReply={assistant:{balances:[{amount:'12.34',currency:'CNY'}],plan:'',windows:[],exhausted:false}};
   window.Android.modelAccounts=raw=>{host.accountAsks.push(JSON.parse(raw));return Promise.resolve(JSON.stringify(host.accountReply));};
  });
  await open(page);
  const line=role=>page.$eval('[data-model-role="'+role+'"] [data-model-account]',el=>el.hidden?null:el.textContent);
  const refresh=()=>page.$eval('#refreshModelAccounts',el=>!el.hidden);
  await page.waitForFunction(()=>!document.querySelector('[data-model-role="assistant"] [data-model-account]').hidden);
  assert.equal(await line('assistant'),'余额 ¥12.34');
  assert.equal(await line('worker'),null,'A role the host cannot answer for shows nothing');
  assert(await refresh(),'One refresh entry appears once a line is shown');
  const first=await page.evaluate(()=>window.sharedSettingsHost.accountAsks[0]);
  assert.equal(first.refresh,false);
  assert.deepEqual(first.roles.find(row=>row.role==='assistant'),{role:'assistant',plugin:'deepseek'});
  assert(!JSON.stringify(first).includes('preview-key'),'The page never sends a key to ask for a balance');
  await page.$$eval('[data-model-role]',panels=>panels.forEach(panel=>{panel.open=false;}));
  await page.$eval('#modelSettingsMessage',el=>el.scrollIntoView({block:'start'}));
  await page.screenshot({path:path.join(output,'account-zh-1120.png')});
  const resetsAt=await page.evaluate(()=>{const at=new Date();at.setHours(16,0,0,0);return Math.floor(at.getTime()/1000);});
  await configure(page,{accountReply:{assistant:{balances:[],plan:'ChatGPT Pro',windows:[{usedPercent:32,label:'5 小时',resetsAt}],exhausted:false}}});
  const asked=await page.evaluate(()=>window.sharedSettingsHost.accountAsks.length);
  await page.click('#refreshModelAccounts');
  await page.waitForFunction(count=>window.sharedSettingsHost.accountAsks.length>count&&
   document.querySelector('[data-model-role="assistant"] [data-model-account]').textContent.startsWith('ChatGPT'),{},asked);
  assert.equal(await page.evaluate(()=>window.sharedSettingsHost.accountAsks.at(-1).refresh),true);
  assert.equal(await line('assistant'),'ChatGPT Pro · 5 小时额度已用 32%，16:00 恢复');
  await page.$eval('[data-model-role="assistant"]',el=>{el.open=true;});
  await page.select('#assistantProfile','opencode-go');
  assert.equal(await line('assistant'),null,'An unsaved choice has no saved account to show');
  await page.select('#assistantProfile','deepseek');
  assert.equal(await line('assistant'),'ChatGPT Pro · 5 小时额度已用 32%，16:00 恢复');
  await configure(page,{accountReply:{}});
  await page.click('#refreshModelAccounts');
  await page.waitForFunction(()=>document.querySelector('[data-model-role="assistant"] [data-model-account]').hidden);
  assert.equal(await refresh(),false,'Nothing known, nothing shown, no refresh entry');
  const text=await page.evaluate(async()=>{
   const {accountText}=await import('/js/features/settings/settings.js');
   const now=new Date(2026,0,2,9,0);
   return [accountText({balances:[{amount:'0.00',currency:'CNY'},{amount:'1.50',currency:'USD'}],exhausted:true},now),
    accountText({balances:[{amount:'3',currency:'EUR'}]},now),
    accountText({plan:'ChatGPT Plus',windows:[{usedPercent:100,label:'每周',resetsAt:new Date(2026,0,5,8,30).getTime()/1000},{usedPercent:5,label:''}]},now),
    accountText(null,now)];
  });
  assert.deepEqual(text,['余额 ¥0.00 / $1.50，已不足','余额 3 EUR','ChatGPT Plus · 每周额度已用 100%，1月5日 08:30 恢复；额度已用 5%','']);
  // The phone has no account bridge: no line and no refresh entry.
  const phone=await setup(initial);await open(phone);
  assert.deepEqual(await phone.$$eval('[data-model-account]',els=>els.map(el=>el.hidden)),[true,true]);
  assert.equal(await phone.$eval('#refreshModelAccounts',el=>el.hidden),true);
 }
 check('The saved choice shows its balance or plan from the host; refresh asks again; unknown and phone show nothing');

 // The same conflict UI dispatches the worker independently and keeps an assistant draft.
 {
  const initial=sharedSettingsFixture(),configuration=native.chooseCandidate.readResponse.candidates[0].configuration;
  initial.modelSettings.roles.worker.syncState='conflict';initial.modelSettings.roles.worker.conflictIds=['synthetic-worker-candidate'];
  const read={version:1,ok:true,role:'worker',current:{id:null,configuration:initial.roleModels.worker},
   candidates:[{id:'synthetic-worker-candidate',configuration}],settingsContext:initial.settingsContext};
  const settled=structuredClone(initial);settled.roleModels.worker=structuredClone(configuration);
  settled.settingsContext.roleRevisions.worker='synthetic-worker-resolved';
  Object.assign(settled.modelSettings.roles.worker,{revision:'synthetic-worker-resolved',syncState:'local',conflictIds:[]});
  const page=await setup(initial);await open(page);
  await set(page,'assistantModel','synthetic-assistant-draft');await configure(page,{readReply:read,resolveReply:{version:1,ok:true,settings:settled},guardBusy:true});
  await page.$eval('[data-model-role="worker"]',el=>{el.open=true;});await page.click('[data-model-conflict="worker"]');await waitState(page,'gc','Choosing');
  await page.click('[data-resolve-candidate="synthetic-worker-candidate"]');await waitState(page,'gc','Closed');
  assert.deepEqual(await page.evaluate(()=>window.sharedSettingsHost.conflicts.map(x=>x.role)),['worker','worker']);
  assert.equal(await value(page,'assistantModel'),'synthetic-assistant-draft');assert(await gate(page));
  assert(await page.evaluate(()=>window.sharedSettingsHost.busyChecks.every(x=>x.before===x.after&&x.visible)));
 }
 check('One conflict editor handles the worker independently and cannot close a pending read or resolve');
 // Source/peer confirmation is a native fact, never the connection indicator.
 for(const kind of ['local','pending','synced','unavailable']){
  const snapshot=sharedSettingsFixture();
  for(const role of ['assistant','worker']){
   const status=snapshot.modelSettings.roles[role];status.syncState=kind;status.confirmationState=kind;
   status.confirmedPeers=kind==='synced'?['confirmed-peer']:[];status.pendingPeers=kind==='pending'?['awaiting-peer']:[];
  }
  const page=await setup(snapshot);await open(page);
  const labels=await page.$$eval('[data-model-sync]',els=>els.map(el=>el.textContent));
  assert(labels.every(text=>({local:/已加密保存/,pending:/等待对端确认/,synced:/对端已确认此版本/,unavailable:/暂不可用/}[kind]).test(text)));
 }
 check('Local, pending, confirmed-peer and unavailable statuses are distinct even with a disconnected PC indicator');
 report.gmCoverage=gm.verifyCoverage(report.gmTraces);report.gcCoverage=gc.verifyCoverage(report.gcTraces);
 const broken=structuredClone(report.gcTraces[0]);broken.find(x=>x.event==='GC05').state='Choosing';
 assert.throws(()=>gc.verifyTrace(broken),/GC05/);
 const wrong=structuredClone(report.gmTraces.find(t=>t.some(x=>x.event==='GM06')));wrong.find(x=>x.event==='GM06').state='Editing';
 assert.throws(()=>gm.verifyTrace(wrong),/GM06/);
 for(const [language,width,desktop] of [['zh',390,false],['en',1120,true]]){
  const page=await setup(native.chooseCandidate.loadSettings,{language,width,desktop});await open(page);
  await page.$$eval('[data-model-role]',panels=>panels.forEach(panel=>{panel.open=false;}));
  await page.$eval('#modelSettingsMessage',el=>el.scrollIntoView({block:'start'}));
  await page.screenshot({path:path.join(output,'settings-'+language+'-'+width+'.png')});
  await review(page,native.chooseCandidate);
  await page.addScriptTag({path:createRequire(import.meta.url).resolve('axe-core/axe.min.js')});
  assert.deepEqual(await page.evaluate(async()=>(await axe.run('#modelSettingsConflict',{runOnly:{type:'tag',values:['wcag2a','wcag2aa','wcag21aa']}})).violations.map(x=>({id:x.id,targets:x.nodes.map(n=>n.target)}))),[]);
  await page.screenshot({path:path.join(output,'conflict-'+language+'-'+width+'.png')});
  const seen=new Set();
  await page.evaluate(()=>{window.focusNodes=new WeakMap();window.nextFocusNode=1;});
  for(let n=0;n<10;n++){
    await page.keyboard.press('Tab');
    const focused=await page.evaluate(()=>{
      const el=document.activeElement;
      if(!window.focusNodes.has(el))window.focusNodes.set(el,window.nextFocusNode++);
      return {inside:document.getElementById('modelSettingsConflict').contains(el)||el===document.body,id:window.focusNodes.get(el)};
    });
    assert(focused.inside);seen.add(focused.id);
  }
  assert(seen.size>=4,'Keyboard must advance through the native conflict dialog');
  await page.keyboard.press('Escape');
  assert.equal(await page.$eval('#modelSettingsConflict',el=>el.open),false);
  assert.equal(await page.$eval('#settingsSheet',el=>el.classList.contains('hidden')),false);
 }
 for(const page of pages){
  assert.deepEqual(page.previewErrors,[]);
  assert.equal(await page.evaluate(()=>window.sharedSettingsHost.realMedia),0);
  assert.equal(await page.evaluate(()=>window.sharedSettingsHost.unexpectedRemote),0);
 }
 const assets=await currentAssets();
 for(const file of ['index.html','js/features/settings/settings.js','js/features/settings/settings-store.js','js/features/settings/model-settings-conflicts.js','js/core/host-payload.js','js/core/bridge-contract.js']){
  const bytes=assets.get(file);
  report.assets[file]=createHash('sha256').update(bytes).digest('hex');
 }
 report.status='passed';
}catch(error){report.status='failed';report.error={message:error.message,stack:error.stack};throw error;}
finally{await preview.close();await writeFile(path.join(output,'report.json'),JSON.stringify(report,null,2)+'\n');console.log(JSON.stringify({status:report.status,scenarios:report.scenarios.length,GM:report.gmCoverage,GC:report.gcCoverage,output}));}
