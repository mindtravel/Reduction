import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {createHash} from 'node:crypto';
import {fileURLToPath} from 'node:url';
import {openPreview,previewTaskActivity} from '../../../support/browser/browser-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';
import {repositoryRoot} from '../../../support/repository.cjs';

// Host data only: this fixture must never create or replace app UI.
// The catalog-v2/service-settings APIs and the three plugin pages are future goals in plugin-pages.md, not existing capabilities.
// Current top-level settings tabs stay 常规 / 插件 / 作者.
const root=repositoryRoot(import.meta.url);
const doc='docs/plugin/standard/settings/plugin-pages.md';
const labels={PP01:'展开读取配置',PP02:'读到当前绑定',PP03:'读取失败',PP04:'重试读取',PP05:'编辑当前服务',
 PP06:'切页再返回保稿',PP07:'迟到列表不覆盖草稿',PP08:'提交当前草稿',PP09:'匹配回执确认保存',
 PP10:'失败或冲突保稿',PP11:'明确放弃修改',PP12:'折叠配置',PP13:'新编辑隔离旧保存回执'};
const titles={official:'官方插件',extra:'额外插件',hardware:'硬件适配'};
const currentTitles=['常规','插件','作者'];
const sourceFiles=[doc,'plugin/standard/settings/ui/settings-pages.js','plugin/standard/settings/ui/tool-plugins.js',
 'plugin/standard/settings/ui/settings-pages.css','plugin/standard/ui/resources/css/text-field.css',
 'plugin/standard/ui/resources/js/core/appearance.js','plugin/standard/ui/resources/js/core/bridge-contract.js',
 'dev/build/web-layout.json','dev/checks/support/browser/browser-fixture.mjs',path.relative(root,fileURLToPath(import.meta.url)),
 ...['handwritten_letter','white_minimal','black_minimal'].flatMap(s=>['plugin/skin/'+s+'/skin.json','plugin/skin/'+s+'/skin.css'])];
const sha=bytes=>createHash('sha256').update(bytes).digest('hex');
const hashes=async()=>Object.fromEntries(await Promise.all(sourceFiles.map(async f=>[f.replaceAll('\\','/'),sha(await fs.readFile(path.join(root,f)))])));
const args=process.argv.slice(2);
assert(args.length===0 || args.length===2&&args[0]==='--evidence','Usage: node plugin-pages-contract.mjs [--evidence directory]');
const parent=path.resolve(args[1]||path.join(os.tmpdir(),'reduction-plugin-pages'));
await fs.mkdir(parent,{recursive:true});
const evidence=await fs.mkdtemp(path.join(parent,'run-'));
const report={schema:1,startedAt:new Date().toISOString(),document:doc,evidence,
 hostContract:'proposed catalog-v2 + service-settings; synthetic boundary only',cases:[],traces:[],screenshots:[],sourceBefore:await hashes()};
const documented=await readDocumentedMachine(path.join(root,doc),{section:'服务编辑状态机',labels});

function installHost({settings,skin,desktop,activity}) {
 const copy=v=>structuredClone(v),contextId='plugin-fixture-context';
 const services=Object.fromEntries(['search','asr','tts','realtime'].map(serviceId=>[serviceId,{
  serviceId,capability:serviceId,provider:'fixture-'+serviceId,
  endpoint:'https://service.invalid/'+serviceId,revision:1,credentialSet:serviceId==='asr',
  status:serviceId==='asr'?'configured':'unconfigured',reason:serviceId==='asr'?'':'未配置独立凭据',
  scope:{libraryId:contextId,host:'fixture',providerEpoch:1}}]));
 const row=(id,name,kind,installSource,serviceIds=[])=>({id,name,kind,installSource,serviceIds,mark:'P',description:'隔离验收条目',enabled:false});
 const plugins=[row('fixture-services','服务插件','tool','official',Object.keys(services)),
  row('fixture-extra','官方模型扩展','tool','extra'),row('fixture-microphone','麦克风适配','device','official'),
  row('fixture-extra-device','外部设备适配','device','extra')];
 const state={services,plugins,revision:1,calls:[],media:0,settingsSaves:0,catalogMode:'normal',readFailure:false,
  saveMode:'normal',holdCatalog:false,holdSave:false,selected:'fixture-mic',online:false,pendingCatalog:[],pendingSave:[],
  secretActions:[],rolesBefore:JSON.stringify(settings.roleModels)};
 const domState=id=>document.querySelector('[data-service-id="'+id+'"]')?.dataset.serviceState??null;
 const record=(kind,request)=>state.calls.push({kind,serviceId:request?.serviceId,action:request?.action,
  state:request?.serviceId?domState(request.serviceId):null,requestId:request?.requestId,
  credentialAction:request?.credentialAction,hasCredential:Object.hasOwn(request||{},'credential'),
  catalogMutation:kind==='catalog'&&(Object.hasOwn(request||{},'enabled')||Boolean(request?.action&&request.action!=='catalog-v2'))});
 const catalog=request=>{
  record('catalog',request);
  if(state.catalogMode==='error')throw Error('fixture catalog unavailable');
  const entries=state.catalogMode==='empty'?[]:copy(state.plugins);
  return request.action==='catalog-v2'?{schema:2,contextId,revision:state.revision,plugins:entries}:
   desktop?{plugins:entries}:entries;
 };
 const service=request=>{
  record('service',request);
  const current=services[request.serviceId];
  if(!current)return {ok:false,code:'unknown_service',message:'未知服务'};
  if(request.action==='read')return state.readFailure?{ok:false,code:'read_failed',message:'读取失败'}:{ok:true,contextId,service:copy(current)};
  if(request.action!=='save')throw Error('Unexpected service action');
  if(state.saveMode==='error')return {ok:false,code:'save_failed',message:'保存失败'};
  if(state.saveMode==='wrongReceipt')return {ok:true,contextId,service:{...copy(current),endpoint:request.endpoint,revision:current.revision+1},
   receipt:{requestId:'another-request',contextId,serviceId:request.serviceId,revision:current.revision+1}};
  if(state.saveMode==='conflict'||request.contextId!==contextId||request.baseRevision!==current.revision)
   return {ok:false,code:'conflict',message:'配置已改变，修改尚未保存'};
  if(typeof request.requestId!=='string'||!request.requestId||typeof request.provider!=='string'||typeof request.endpoint!=='string')
   return {ok:false,code:'invalid_binding',message:'缺少绑定身份'};
  if(!['keep','replace','clear'].includes(request.credentialAction)||
    (request.credentialAction==='replace'?(typeof request.credential!=='string'||!request.credential):Object.hasOwn(request,'credential')))
   return {ok:false,code:'invalid_credential_action',message:'凭据操作不明确'};
  state.secretActions.push({serviceId:request.serviceId,action:request.credentialAction});
  Object.assign(current,{provider:request.provider,endpoint:request.endpoint,revision:current.revision+1});
  if(request.credentialAction!=='keep')current.credentialSet=request.credentialAction==='replace';
  current.status=current.credentialSet?'configured':'unconfigured';current.reason=current.credentialSet?'':'未配置独立凭据';
  return {ok:true,contextId,service:copy(current),receipt:{requestId:request.requestId,contextId,
   serviceId:request.serviceId,revision:current.revision}};
 };
 const microphones=request=>{
  record('microphone',request);
  if(request.id && (request.id==='system'||state.online&&request.id==='fixture-mic'))state.selected=request.id;
  return {selected:state.selected,devices:[{id:'system',name:'系统默认'},...(state.online?[{id:'fixture-mic',name:'验收麦克风'}]:[])]};
 };
 const response=value=>new Response(JSON.stringify(value),{headers:{'Content-Type':'application/json'}});
 const originalFetch=window.fetch.bind(window);
 window.fetch=async(input,init)=>{
  const url=new URL(typeof input==='string'?input:input.url,location.href),p=url.pathname;
  const request=JSON.parse(init?.body||'{}');
  if(p==='/chief/tool-plugins'){
   if(state.holdCatalog){const snapshot=catalog(request);return new Promise(resolve=>state.pendingCatalog.push(()=>resolve(response(snapshot))));}
   return response(catalog(request));
  }
  if(p==='/chief/service-settings'){
   if(request.action==='save'&&state.holdSave){const reply=service(request);return new Promise(resolve=>state.pendingSave.push(()=>resolve(response(reply))));}
   return response(service(request));
  }
  if(p==='/capture/v2/microphones')return response(microphones(request));
  if(['/chief/questions','/chief/topics','/chief/directory'].includes(p))return response([]);
  if(p==='/account-client')return response({status:'signed-out'});
  return originalFetch(input,init);
 };
 window.Android={loadAppearance:()=>JSON.stringify({language:{value:'zh'},skin:{value:skin}}),setAppearance:()=>true,
  loadSettings:()=>JSON.stringify(settings),saveSettings:()=>{state.settingsSaves++;return false;},
  loadHistory:()=> '[]',listCards:()=> '[]',installedModelProviders:()=> '[]',hasMicPermission:()=>false,
  requestMicPermission:()=>{state.media++;},pcState:()=> 'disconnected',voiceState:()=> '{"state":"IDLE"}',
  updateState:()=> 'idle',updateVersion:()=> '',agentActivity:()=>activity,agentActivityHistory:()=>activity,
  publicCardPrivacy:()=> 'redact-private',capabilitySettings:raw=>JSON.stringify(catalog(JSON.parse(raw))),
  serviceSettings:raw=>JSON.stringify(service(JSON.parse(raw))),
  mikaPhoneSettings:()=>JSON.stringify({enabled:false,configured:false,baseUrl:''}),
  taskRead:(id)=>setTimeout(()=>window.Native?.onTaskRead(id,'{"value":[]}'),0)};
 if(navigator.mediaDevices)navigator.mediaDevices.getUserMedia=()=>{state.media++;return Promise.reject(Error('Real media is prohibited in this fixture'));};
 localStorage.setItem('reduction.skin',skin);localStorage.setItem('reduction.lang','zh');
 if(desktop){const mark=()=>{if(!document.documentElement)return false;document.documentElement.classList.add('desktop-client');return true;};
  if(!mark()){const observer=new MutationObserver(()=>{if(mark())observer.disconnect();});observer.observe(document,{childList:true});}}
 window.pluginPagesFixture={configure:values=>Object.assign(state,values),release:kind=>{
  state[kind==='catalog'?'holdCatalog':'holdSave']=false;
  for(const release of state[kind==='catalog'?'pendingCatalog':'pendingSave'].splice(0))release();
 },snapshot:()=>({services:copy(services),calls:copy(state.calls),media:state.media,settingsSaves:state.settingsSaves,
  selected:state.selected,secretActions:copy(state.secretActions),pendingCatalog:state.pendingCatalog.length,pendingSave:state.pendingSave.length,
  rolesUnchanged:state.rolesBefore===JSON.stringify(settings.roleModels)})};
}

let preview;
const stateOf=(page,id)=>page.$eval('[data-service-id="'+id+'"]',el=>el.dataset.serviceState);
const form=id=>'[data-service-id="'+id+'"]';
const field=(id,name)=>form(id)+' [name="'+name+'"]';
const fixture=page=>page.evaluate(()=>window.pluginPagesFixture.snapshot());
const configure=(page,values)=>page.evaluate(v=>window.pluginPagesFixture.configure(v),values);
const waitState=(page,id,state)=>page.waitForFunction((id,state)=>document.querySelector('[data-service-id="'+id+'"]')?.dataset.serviceState===state,{},id,state);
const waitCatalog=(page,id,state='Ready')=>page.waitForFunction((id,state)=>document.querySelector('[data-plugin-page="'+id+'"]')?.dataset.pluginState===state,{},id,state);
async function setField(page,id,name,value){await page.click(field(id,name));await page.keyboard.press('Control+A');await page.keyboard.type(value);}
async function selectPage(page,id){
 const selector=await page.$$eval('#settingsSheet [role="tab"]',(tabs,title)=>{
  const tab=tabs.find(t=>t.textContent.trim()===title);return tab?'#'+tab.id:null;
 },titles[id]);assert(selector,'Missing top-level tab '+titles[id]);await page.click(selector);
 await page.waitForSelector('[data-plugin-page="'+id+'"]',{visible:true});
}
async function runCase(name,fn){
 const result={name,status:'RUNNING'};report.cases.push(result);
 try{await fn(result);result.status='PASS';return true;}catch(error){result.status=error.harness?'HARNESS_ERROR':'PRODUCT_RED';result.error=error.message;return false;}
}
async function setup(width,skin){
 const page=await preview.newPage();page.setDefaultTimeout(4500);
 await page.setViewport({width,height:width===390?844:900,isMobile:width===390,hasTouch:width===390});
 await page.emulateMediaFeatures([{name:'prefers-reduced-motion',value:'reduce'}]);
 await page.evaluateOnNewDocument(installHost,{settings:previewSettings(),skin,desktop:width!==390,activity:previewTaskActivity()});
 try{
  await page.goto(preview.origin+'/?capture=1',{waitUntil:'networkidle0'});
  await page.waitForSelector('#settingsBtn',{visible:true});await page.click('#settingsBtn');
  await page.waitForSelector('#settingsSheet [role="tab"]',{visible:true});
  assert.deepEqual(page.previewErrors,[],'App/fixture startup errors');
 }catch(error){error.harness=true;await page.browserContext().close();throw error;}
 return page;
}
async function noSideEffects(page){const host=await fixture(page);assert.equal(host.media,0);assert.equal(host.settingsSaves,0);assert(host.rolesUnchanged);
 assert.equal(host.calls.filter(c=>c.catalogMutation).length,0,'Service configuration must not enable/install/authorize plugins');
 assert.equal(host.calls.filter(c=>c.kind==='service'&&!['read','save'].includes(c.action)).length,0,'Navigation/configuration must not test services or connect Realtime');assert.deepEqual(page.previewErrors,[]);}
async function threePages(page,result){
 result.actualTabs=await page.$$eval('#settingsSheet [role="tab"]',nodes=>nodes.map(n=>n.textContent.trim()));
 assert.deepEqual(result.actualTabs,currentTitles,'设置页先保持现状：常规 / 插件 / 作者；三页是以后的目标');
 for(const title of currentTitles){
  const selector=await page.$$eval('#settingsSheet [role="tab"]',(tabs,title)=>{
   const tab=tabs.find(t=>t.textContent.trim()===title);return tab?'#'+tab.id:null;
  },title);assert(selector,'Missing top-level tab '+title);await page.click(selector);
  assert.equal(await page.$$eval('#settingsSheet [role="tabpanel"]',panels=>panels.filter(p=>!p.hidden&&p.getClientRects().length).length),1,'One visible panel');
  const panel=await page.$eval(selector,tab=>tab.getAttribute('aria-controls'));
  assert(panel,'Tab controls a panel');assert.equal(await page.$eval('#'+panel,n=>n.hidden),false,'Selected tab shows its panel');
 }
}
async function layout(page,width,result){
 if(!Object.values(titles).every(title=>result.actualTabs.includes(title)))
  throw new Error('三页（官方插件 / 额外插件 / 硬件适配）是以后的目标；当前顶层是「常规 / 插件 / 作者」，见 docs/plugin/standard/settings/plugin-pages.md');
 for(const [id,expected]of Object.entries({official:['fixture-services'],extra:['fixture-extra'],hardware:['fixture-microphone','fixture-extra-device']})){
  await selectPage(page,id);
  await page.waitForSelector('[data-plugin-page="'+id+'"] [data-tool-plugin="'+expected[0]+'"]',{visible:true});await waitCatalog(page,id);
  const actual=await page.$$eval('[data-tool-plugin^="fixture-"]',nodes=>nodes.map(n=>({id:n.dataset.toolPlugin,page:n.closest('[data-plugin-page]')?.dataset.pluginPage})));
  for(const item of expected){const matches=actual.filter(n=>n.id===item);assert.equal(matches.length,1);assert.equal(matches[0].page,id,'Trusted category isolation: '+item);}
  const geometry=await page.$eval('[data-plugin-page="'+id+'"]',panel=>{
   const r=panel.getBoundingClientRect();return {overflow:document.documentElement.scrollWidth>innerWidth+1||panel.scrollWidth>panel.clientWidth+1,
    bounds:[r.left,r.right],rows:[...panel.querySelectorAll('[data-tool-plugin^="fixture-"]')].map(n=>({id:n.dataset.toolPlugin,height:n.getBoundingClientRect().height})),
    titleSize:parseFloat(getComputedStyle(panel.querySelector('h2')).fontSize),
    expanded:panel.querySelectorAll('details[open]').length};
  });
  assert(!geometry.overflow,'Horizontal overflow at '+width);assert(geometry.bounds[0]>=-1&&geometry.bounds[1]<=width+1);
  assert.equal(geometry.expanded,0,'Configuration starts collapsed');
  assert(geometry.titleSize>=16,'Readable page title');
  for(const row of geometry.rows)assert(row.height>=44&&row.height<=104,'Compact closed row '+row.id+': '+row.height+' px');
  result.geometry??={};result.geometry[id]=geometry;
 }
 await selectPage(page,'official');await page.keyboard.press('ArrowRight');
 assert.equal(await page.evaluate(()=>document.activeElement?.textContent.trim()),titles.extra,'ArrowRight moves actual tab focus');
 assert.equal(await page.$eval('[data-plugin-page="extra"]',n=>n.hidden),false,'ArrowRight selects its panel');
 await page.keyboard.press('Home');assert.equal(await page.evaluate(()=>document.activeElement?.textContent.trim()),'常规');
 await page.keyboard.press('End');assert.equal(await page.evaluate(()=>document.activeElement?.textContent.trim()),'作者');
 await noSideEffects(page);
}
async function observe(page,trace,id,event,host=false){
 const value=host?(await fixture(page)).calls.filter(c=>c.kind==='service'&&c.serviceId===id).at(-1)?.state:await stateOf(page,id);
 trace.push({event,state:value});documented.machine.verifyTrace(trace);
}
async function revealService(page,id){
 // Real clicks through closed ancestor details; never inject a replacement editor.
 for(let n=0;n<8;n++){
  const chain=await page.$eval(form(id),node=>{const result=[];for(let p=node.parentElement;p;p=p.parentElement)if(p.tagName==='DETAILS'&&!p.open)result.push(p);return result.length;});
  if(!chain)return;
  const handle=await page.evaluateHandle(id=>{let outer;for(let p=document.querySelector('[data-service-id="'+id+'"]').parentElement;p;p=p.parentElement)if(p.tagName==='DETAILS'&&!p.open)outer=p;return outer.querySelector(':scope > summary');},id);
  await handle.asElement().click();await handle.dispose();
 }
 throw Error('Too many nested configuration disclosures');
}
async function openService(page,id,trace){await selectPage(page,'official');await revealService(page,id);await page.click(form(id)+' summary');
 await observe(page,trace,id,'PP01',true);await waitState(page,id,'Ready');await observe(page,trace,id,'PP02');}
async function assertFocus(page,id){
 await page.click(form(id)+' summary');await page.click(form(id)+' summary');
 let focused=false;
 for(let i=0;i<100;i++){await page.keyboard.press('Tab');focused=await page.$eval(field(id,'endpoint'),el=>el===document.activeElement);if(focused)break;}
 assert(focused,'Endpoint reachable by keyboard');
 const css=await page.$eval(field(id,'endpoint'),el=>{const s=getComputedStyle(el);return {visible:el.matches(':focus-visible'),outline:s.outlineStyle,width:s.outlineWidth,offset:s.outlineOffset,
  border:s.borderTopStyle,borderWidth:s.borderTopWidth,radius:s.borderTopLeftRadius,image:s.backgroundImage,shadow:s.boxShadow};});
 assert.deepEqual(css,{visible:true,outline:'solid',width:'2px',offset:'-2px',border:'solid',borderWidth:'1px',radius:'6px',image:'none',shadow:'none'});
 const colors=await page.$eval(field(id,'endpoint'),el=>({skin:document.documentElement.dataset.skin,background:getComputedStyle(el).backgroundColor,focus:getComputedStyle(el).outlineColor}));
 const palette=JSON.parse(await fs.readFile(path.join(root,'plugin/skin',colors.skin,'skin.json'),'utf8')).controls;
 const rgb=hex=>'rgb('+hex.slice(1).match(/../g).map(v=>parseInt(v,16)).join(', ')+')';
 assert.equal(colors.background,rgb(palette.surface));assert.equal(colors.focus,rgb(palette.focus));
}
async function saveAndDrafts(page,result){
 const trace=[];report.traces.push(trace);await openService(page,'search',trace);await assertFocus(page,'search');
 const before=await fixture(page);assert.equal(await page.$eval(field('search','credential'),el=>el.value),'');
 assert.match(await page.$eval(form('search')+' [data-service-status]',el=>el.textContent),/未配置/);
 await setField(page,'search','endpoint','https://search.invalid/new');await observe(page,trace,'search','PP05');
 await selectPage(page,'extra');await selectPage(page,'official');await observe(page,trace,'search','PP06');
 assert.equal(await page.$eval(field('search','endpoint'),el=>el.value),'https://search.invalid/new');
 await configure(page,{holdCatalog:true});await page.click('[data-plugin-page="official"] [data-plugin-refresh]');
 await page.waitForFunction(()=>window.pluginPagesFixture.snapshot().pendingCatalog>0);
 await setField(page,'search','endpoint','https://search.invalid/edited-after-request');
 await page.evaluate(()=>window.pluginPagesFixture.release('catalog'));await waitCatalog(page,'official');await observe(page,trace,'search','PP07');
 assert.equal(await page.$eval(field('search','endpoint'),el=>el.value),'https://search.invalid/edited-after-request');
 await setField(page,'search','credential','fixture-secret-not-a-real-key');
 await page.click(form('search')+' [data-service-save]');await observe(page,trace,'search','PP08',true);
 await waitState(page,'search','Ready');await observe(page,trace,'search','PP09');
 const after=await fixture(page);assert.equal(after.services.search.endpoint,'https://search.invalid/edited-after-request');
 assert.equal(after.services.search.revision,before.services.search.revision+1);assert(after.services.search.credentialSet);
 for(const id of ['asr','tts','realtime'])assert.deepEqual(after.services[id],before.services[id],id+' changed by search save');
 assert.equal(await page.$eval(field('search','credential'),el=>el.value),'');
 assert(!(await page.content()).includes('fixture-secret-not-a-real-key'),'Saved secret leaked to HTML');
 await page.click(form('search')+' summary');await observe(page,trace,'search','PP12');
 result.host=after;await noSideEffects(page);
}
async function failureAndLate(page,result){
 const trace=[];report.traces.push(trace);await openService(page,'search',trace);
 for(const mode of ['error','conflict','wrongReceipt']){
  if(trace.at(-1)?.state==='Dirty'){await page.click(form('search')+' [data-service-discard]');await observe(page,trace,'search','PP11');}
  await setField(page,'search','endpoint','https://search.invalid/'+mode);await observe(page,trace,'search','PP05');
  await configure(page,{saveMode:mode});await page.click(form('search')+' [data-service-save]');await observe(page,trace,'search','PP08',true);
  await waitState(page,'search','Dirty');await observe(page,trace,'search','PP10');
  assert.equal(await page.$eval(field('search','endpoint'),el=>el.value),'https://search.invalid/'+mode);
  assert.equal((await fixture(page)).services.search.revision,1);assert.match(await page.$eval(form('search')+' [data-service-status]',el=>el.textContent),/失败|未保存|冲突|改变/);
 }
 await configure(page,{saveMode:'normal',holdSave:true});await page.click(form('search')+' [data-service-save]');await observe(page,trace,'search','PP08',true);
 await page.waitForFunction(()=>window.pluginPagesFixture.snapshot().pendingSave>0);
 assert.equal(await page.$eval(field('search','endpoint'),el=>el.disabled),false,'PP13 requires an observable newer draft during the pending save');
 await setField(page,'search','endpoint','https://search.invalid/newer-draft');
 await page.evaluate(()=>window.pluginPagesFixture.release('save'));await waitState(page,'search','Dirty');await observe(page,trace,'search','PP13');
 assert.equal(await page.$eval(field('search','endpoint'),el=>el.value),'https://search.invalid/newer-draft');
 assert.equal((await fixture(page)).services.search.endpoint,'https://search.invalid/wrongReceipt');
 result.host=await fixture(page);await noSideEffects(page);
}
async function readFailure(page,result){
 const trace=[];report.traces.push(trace);await configure(page,{readFailure:true});await selectPage(page,'official');
 await revealService(page,'search');await page.click(form('search')+' summary');await observe(page,trace,'search','PP01',true);
 await waitState(page,'search','Failed');await observe(page,trace,'search','PP03');
 await configure(page,{readFailure:false});await page.click(form('search')+' [data-service-retry]');await observe(page,trace,'search','PP04',true);
 await waitState(page,'search','Ready');await observe(page,trace,'search','PP02');result.host=await fixture(page);await noSideEffects(page);
}
async function emptyFailureDevice(page,result){
 await selectPage(page,'extra');await configure(page,{catalogMode:'empty'});await page.click('[data-plugin-page="extra"] [data-plugin-refresh]');
 await page.waitForFunction(()=>/暂无/.test(document.querySelector('[data-plugin-page="extra"]')?.innerText||''));
 assert.equal(await page.$$eval('[data-plugin-page="extra"] [data-tool-plugin]',nodes=>nodes.length),0);
 await configure(page,{catalogMode:'error'});await page.click('[data-plugin-page="extra"] [data-plugin-refresh]');
 await page.waitForFunction(()=>/失败|无法读取/.test(document.querySelector('[data-plugin-page="extra"] [data-plugin-status]')?.textContent||''));
 await configure(page,{catalogMode:'normal'});await page.click('[data-plugin-page="extra"] [data-plugin-refresh]');
 await page.waitForSelector('[data-plugin-page="extra"] [data-tool-plugin="fixture-extra"]',{visible:true});
 await selectPage(page,'hardware');await page.waitForSelector('#windowsMicrophone',{visible:true});
 assert.equal(await page.$eval('#windowsMicrophone',el=>el.value),'fixture-mic');
 assert.match(await page.$eval('#windowsMicrophoneStatus',el=>el.textContent),/离线|未连接|不可用/);
 await configure(page,{online:true});await page.click('[data-refresh-microphones]');
 await page.waitForFunction(()=>[...document.querySelector('#windowsMicrophone').options].some(o=>o.value==='fixture-mic'&&!o.disabled));
 assert.equal(await page.$eval('#windowsMicrophone',el=>el.value),'fixture-mic');
 await page.select('#windowsMicrophone','system');await page.waitForFunction(()=>window.pluginPagesFixture.snapshot().selected==='system');
 result.host=await fixture(page);await noSideEffects(page);
}
async function credentials(page,result){
 const trace=[];report.traces.push(trace);await openService(page,'asr',trace);
 assert.equal(await page.$eval(field('asr','credential'),el=>el.value),'','Read must not echo stored secret');
 assert.match(await page.$eval(field('asr','credential'),el=>el.placeholder),/已保存|保留/);
 await setField(page,'asr','endpoint','https://asr.invalid/keep');await observe(page,trace,'asr','PP05');
 await page.click(form('asr')+' [data-service-save]');await observe(page,trace,'asr','PP08',true);
 await waitState(page,'asr','Ready');await observe(page,trace,'asr','PP09');
 assert.equal((await fixture(page)).services.asr.credentialSet,true);
 await page.click(form('asr')+' [data-service-clear]');await observe(page,trace,'asr','PP05');
 assert.equal((await fixture(page)).services.asr.credentialSet,true,'Clear is only a draft before Save');
 await page.click(form('asr')+' [data-service-save]');await observe(page,trace,'asr','PP08',true);
 await waitState(page,'asr','Ready');await observe(page,trace,'asr','PP09');
 const host=await fixture(page);assert.equal(host.services.asr.credentialSet,false);
 assert.deepEqual(host.secretActions,[{serviceId:'asr',action:'keep'},{serviceId:'asr',action:'clear'}]);
 result.host=host;await noSideEffects(page);
}

try{
 preview=await openPreview();report.browser=await preview.browser.version();report.environment={platform:process.platform,node:process.version};
 let allPages=true;
 for(const skin of ['handwritten_letter','white_minimal','black_minimal'])for(const width of [390,1280]){
  let page;const name=skin+'-'+width;
  const pass=await runCase('pages-layout-focus-'+name,async result=>{
   page=await setup(width,skin);assert.equal(await page.$eval('html',el=>el.dataset.skin),skin);
   // Capture the real legacy page too: lack of future selectors is a product RED, not fake passing UI.
   await page.click('#settings-page-tab-1');
   const file=name+'-baseline.png';await page.screenshot({path:path.join(evidence,file)});report.screenshots.push(file);
   await threePages(page,result);await layout(page,width,result);
   await selectPage(page,'official');await revealService(page,'search');await page.click(form('search')+' summary');await waitState(page,'search','Ready');await assertFocus(page,'search');
  });allPages&&=pass;if(page){const result=report.cases.at(-1);result.browserErrors=[...page.previewErrors];result.host=await fixture(page);await page.browserContext().close();}
 }
 const behavior=[['independent-save-drafts-late-list',saveAndDrafts],['save-failure-conflict-late-reply',failureAndLate],
  ['service-read-failure-retry',readFailure],['credential-keep-clear',credentials],['catalog-empty-failure-device-reconnect',emptyFailureDevice]];
 for(const [name,run]of behavior){
  if(!allPages){report.cases.push({name,status:'BLOCKED',reason:'Three-page/layout prerequisite is RED; no behavior coverage claimed'});continue;}
  let page;await runCase(name,async result=>{page=await setup(1280,'white_minimal');await threePages(page,result);await run(page,result);});
  if(page)await page.browserContext().close();
 }
}catch(error){report.cases.push({name:'browser-framework',status:'HARNESS_ERROR',error:error.stack});}
finally{if(preview)await preview.close();}
report.sourceAfter=await hashes();report.sourceDrift=Object.keys(report.sourceBefore).filter(f=>report.sourceBefore[f]!==report.sourceAfter[f]);
if(report.sourceDrift.length)report.cases.push({name:'source-drift',status:'HARNESS_ERROR',paths:report.sourceDrift});
report.observedEdges=[...new Set(report.traces.flatMap(trace=>trace.map(step=>step.event)))];
report.unobservedEdges=Object.keys(labels).filter(id=>!report.observedEdges.includes(id));
if(!report.cases.some(c=>c.status!=='PASS'))await runCase('documented-edge-coverage',async()=>documented.machine.verifyCoverage(report.traces));
report.status=report.cases.some(c=>c.status==='HARNESS_ERROR')?'HARNESS_ERROR':report.cases.some(c=>c.status!=='PASS')?'PRODUCT_RED':'PASS';
report.endedAt=new Date().toISOString();
await fs.writeFile(path.join(evidence,'results.json'),JSON.stringify(report,null,2)+'\n');
console.log(JSON.stringify({status:report.status,evidence,cases:report.cases.map(({name,status,error,reason})=>({name,status,error,reason})),
 observedEdges:report.observedEdges,unobservedEdges:report.unobservedEdges,sourceDrift:report.sourceDrift},null,2));
process.exitCode=report.status==='PASS'?0:report.status==='PRODUCT_RED'?1:2;
