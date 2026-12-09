import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import path from 'node:path';
import os from 'node:os';
import {createHash} from 'node:crypto';
import {fileURLToPath} from 'node:url';
import {openPreview,previewTaskActivity} from '../../../support/browser/browser-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';
import {repositoryRoot} from '../../../support/repository.cjs';

const root=repositoryRoot(import.meta.url), argv=process.argv.slice(2);
const sourceAssets=argv.includes('--source');
const option=(name,fallback)=>argv.includes(name)?argv[argv.indexOf(name)+1]:fallback;
const input=path.resolve(option('--traces',path.join(root,'dev/checks/integration/desktop-windows/build/reports/superagent-desktop-entry')));
const parent=path.resolve(option('--evidence',path.join(os.tmpdir(),'superagent-workspace-ui')));
await fs.mkdir(parent,{recursive:true});
const evidence=await fs.mkdtemp(path.join(parent,'run-'));
const doc='docs/plugin/standard/tasks/superagent-workspace-ui.md';
const sources=[doc,'plugin/standard/tasks/ui/workspace/superagent-workspace.js',
 'plugin/standard/tasks/ui/workspace/workspace-chief.js','plugin/standard/ui/resources/js/core/workspace-client.js',
 'plugin/standard/ui/resources/css/app.css','plugin/standard/ui/resources/js/core/appearance.js',
 'dev/checks/support/browser/browser-fixture.mjs',path.relative(root,fileURLToPath(import.meta.url))];
const sha=v=>createHash('sha256').update(v).digest('hex');
const hashes=async()=>Object.fromEntries(await Promise.all(sources.map(async p=>[p.replaceAll('\\','/'),sha(await fs.readFile(path.join(root,p)))])));
const snapshots={},snapshotHashes={};
await fs.mkdir(path.join(evidence,'inputs'));
for(const name of ['waiting','working','delivered','reopened','stopping','stopped-reopened','refused','result-page','result-page-2']){
 const bytes=await fs.readFile(path.join(input,name+'.json'));
 snapshots[name]=JSON.parse(bytes);snapshotHashes[name]=sha(bytes);
 await fs.writeFile(path.join(evidence,'inputs',name+'.json'),bytes);
}
let directory;
try{const bytes=await fs.readFile(path.join(input,'directory.json'));directory=JSON.parse(bytes);snapshotHashes.directory=sha(bytes);
 await fs.writeFile(path.join(evidence,'inputs','directory.json'),bytes);}catch(error){if(error.code!=='ENOENT')throw error;}
const actualDirectory=Boolean(directory);
assert(sourceAssets || actualDirectory,'Packaged UI verification requires the actual Desktop directory receipt');
directory??={protocol:'superagent-workspace-v1',workspaces:[{project:snapshots.working.workspaceId,name:snapshots.working.workspaceId,
 scope:snapshots.working.workspaceBinding,writable:true}]};
const report={schema:1,startedAt:new Date().toISOString(),assetMode:sourceAssets?'current-source':'generated',input,evidence,
 provenance:{snapshots:'Actual Desktop owner SQLite / Session outputs',directory:actualDirectory?'Actual Desktop owner workspaces output':'Synthetic envelope using actual workspace identity and binding',
  controls:'Browser boundary accepts commands; actual execution belongs to owner tests',faults:'Explicit synthetic failed worker, long/literal text, unavailable directory, read errors and late responses'},
 inputHashes:snapshotHashes,sourceBefore:await hashes(),cases:[],traces:{navigation:[],facts:[]},screenshots:[],process:{runner:process.pid}};
const navigation=await readDocumentedMachine(path.join(root,doc),{section:'读取与导航',labels:{NW01:'打开工作区',NW02:'刷新列表',NW03:'查看结果',NW04:'读取下一段',NW05:'返回任务',NW06:'返回目录',NW07:'版本变化拒绝',NW08:'返回重读',NW09:'丢弃迟到回复'}});
const facts=await readDocumentedMachine(path.join(root,doc),{section:'工单事实',labels:{NF01:'读到执行记录',NF02:'读到完成记录',NF03:'重开后仍完成',NF04:'读到退出中记录',NF05:'读到退出回执',NF06:'注入执行失败',NF07:'刷新保持失败'}});

// Host data only: the loaded application owns all DOM and interaction handlers.
function installHost({settings,desktop,directory,snapshots,activity}){
 const copy=v=>structuredClone(v);
 const state={calls:[],current:'working',directory,resourcePage:null,hold:false,pending:[],conflict:false,error:false,mutations:[],unexpected:[]};
 const respond=(action,args={})=>{
  state.calls.push({action,args:copy(args)});
  if(action==='directory')return copy(state.directory);
  if(action==='topics')return {};
  if(action==='questions')return [];
  if(action==='tasks'){
   if(state.error)throw Error('fixture read unavailable');
   if(args.query){
    if(args.query===snapshots['result-page'].next_query){
     if(state.conflict)throw Error('Resource changed; read it again from the beginning');
     return copy(snapshots['result-page-2']);
    }
    if(args.query===snapshots.delivered.tickets[0].read||args.query==='ticket/'+snapshots.delivered.tickets[0].ticket_id+'/result')return copy(state.resourcePage??snapshots['result-page']);
    throw Error('Unexpected resource query '+args.query);
   }
   return copy(typeof state.current==='string'?snapshots[state.current]:state.current);
  }
  if(['cancel','retry'].includes(action)){state.mutations.push({action,args:copy(args)});return {ok:true,ticket:args.id};}
  state.unexpected.push(action);throw Error('Unexpected workspace operation '+action);
 };
 const request=(action,args)=>{
  try{const value=respond(action,args);
   if(action==='tasks'&&state.hold)return new Promise(resolve=>state.pending.push(()=>resolve({value})));
   return Promise.resolve({value});
  }catch(error){return Promise.resolve({error:error.message});}
 };
 const original=window.fetch.bind(window);
 window.fetch=async(input,init)=>{
  const url=new URL(typeof input==='string'?input:input.url,location.href);
  if(url.pathname.startsWith('/chief/')){
   const reply=await request(url.pathname.slice(7),JSON.parse(init?.body||'{}'));
   return new Response(JSON.stringify(reply.error?{error:reply.error}:reply.value),{status:reply.error?409:200,headers:{'Content-Type':'application/json'}});
  }
  if(url.pathname==='/account-client')return new Response('{"status":"signed-out"}');
  return original(input,init);
 };
 window.Android={loadSettings:()=>JSON.stringify(settings),loadAppearance:()=>'{"language":{"value":"zh"},"skin":{"value":"white_minimal"}}',
  setAppearance:()=>true,loadHistory:()=> '[]',listCards:()=> '[]',installedModelProviders:()=> '[]',hasMicPermission:()=>false,
  pcState:()=> 'connected',pcConnectionStatus:()=>JSON.stringify({state:'connected',transport:'ssh',sshConnected:true,checkedAt:Date.now(),validForMs:60000}),
  voiceState:()=>'{"state":"IDLE"}',updateState:()=> 'idle',updateVersion:()=> '',agentActivity:()=>activity,agentActivityHistory:()=>activity,
  publicCardPrivacy:()=> 'redact-private',mikaPhoneSettings:()=>'{"enabled":false,"configured":false,"baseUrl":""}',
  taskRead:(id,action,raw)=>{request(action,JSON.parse(raw)).then(value=>window.Native.onTaskRead(id,JSON.stringify(value)));}};
 localStorage.setItem('reduction.skin','white_minimal');localStorage.setItem('reduction.lang','zh');
 if(desktop){const mark=()=>{if(!document.documentElement)return false;document.documentElement.classList.add('desktop-client');return true;};
  if(!mark()){const observer=new MutationObserver(()=>{if(mark())observer.disconnect();});observer.observe(document,{childList:true});}}
 window.workspaceFixture={configure:values=>Object.assign(state,values),release:()=>{state.hold=false;for(const resolve of state.pending.splice(0))resolve();},
  snapshot:()=>copy({...state,pending:state.pending.length})};
}

let preview;
const fixture=page=>page.evaluate(()=>window.workspaceFixture.snapshot());
const configure=(page,values)=>page.evaluate(v=>window.workspaceFixture.configure(v),values);
const content=page=>page.$eval('#runRows .chief-content',n=>n.textContent);
async function click(page,label,container='#runRows'){
 await page.locator(container+' button::-p-text('+label+')').click();
}
async function refresh(page){await click(page,'刷新');}
async function hasText(page,text){await page.waitForFunction(text=>document.querySelector('#runRows .chief-content')?.textContent.includes(text),{},text);}
async function taskState(page){return page.$eval('#runRows .chief-content',n=>{
 const text=n.textContent;
 if(text.includes('工单已结束，执行器正在退出'))return 'Exiting';
 if(text.includes('执行器发生错误'))return 'Failed';
 if(n.querySelector('[data-native-ticket] .chief-count')?.textContent==='已完成')return 'Completed';
 if(n.querySelector('[data-native-ticket] .chief-count')?.textContent==='已停止')return 'Stopped';
 if(n.querySelector('[data-native-ticket] .chief-count')?.textContent==='已派工')return 'Working';
 if(text.includes('等待工作区模型配置')||text.includes('等待模型配置'))return 'Waiting';
 return 'Unknown';
 });}
async function navState(page){return page.$eval('#runRows',n=>{
 if(n.querySelector('.chief-notice')?.textContent)return 'Error';
 if(n.dataset.screen==='directory')return 'Directory';
 if(n.querySelector('.chief-content .chief-detail'))return 'Result';
 if(n.querySelector('.chief-content [data-native-session-status]'))return 'List';
 return 'Unknown';
 });}
async function observe(page,kind,trace,event){const state=await (kind==='facts'?taskState(page):navState(page));trace.push({event,state});
 (kind==='facts'?facts:navigation).machine.verifyTrace(trace);}
async function setSnapshot(page,name){await configure(page,{current:name});await refresh(page);
 const expected=typeof name==='string'?snapshots[name]:name;
 await page.waitForFunction(expected=>{
  const n=document.querySelector('#runRows .chief-content');
  if(!expected.tickets.length)return !n.querySelector('[data-native-ticket]');
  const ticket=expected.tickets[0],row=n.querySelector('[data-native-ticket="'+ticket.ticket_id+'"]');
  const label=ticket.ended&&ticket.worker?.running?'工单已结束，执行器正在退出':ticket.state==='working'&&ticket.worker?.turnStatus?.state==='failed'?'执行器发生错误':({working:'已派工',completed:'已完成',stopped:'已停止'})[ticket.state];
  return row?.querySelector('.chief-count')?.textContent===label;
 },{},expected);
}
async function setup(width){
 const page=await preview.newPage();page.setDefaultTimeout(6000);
 await page.setViewport({width,height:width===390?844:1000,isMobile:width===390,hasTouch:width===390,deviceScaleFactor:1});
 await page.emulateMediaFeatures([{name:'prefers-reduced-motion',value:'reduce'}]);
 await page.evaluateOnNewDocument(installHost,{settings:previewSettings(),desktop:width===1440,directory,snapshots,activity:previewTaskActivity()});
 try{
 await page.goto(preview.origin+'/?capture=1',{waitUntil:'networkidle0'});
 await page.waitForSelector('#splash',{hidden:true});
 if(width!==1440){
  await page.click('#openTasks');
  await page.waitForFunction(()=>document.querySelector('[data-workspace]')||document.querySelector('[data-native-ticket]'));
  // The phone intentionally auto-opens a sole authorized workspace. Navigate back through its real breadcrumb.
  if(await page.$('[data-native-ticket]'))await click(page,'工作区','#runRows .chief-crumbs');
  await page.waitForSelector('[data-workspace]');return page;
 }
 // Desktop has no 任务 tab: the card directory's folder row 管理 opens that folder's tasks.
 const folder='#cardList .card-folder[data-folder="'+snapshots.working.workspaceId+'"]';
 await page.click('#tabCards');
 await page.waitForSelector(folder+' .directory-manage',{visible:true});
 await page.click(folder+' .directory-manage');
 await page.waitForFunction(()=>document.querySelector('#runRows')?.dataset.screen==='tasks');
 await page.waitForSelector('#runRows .chief-content [data-native-session-status]',{visible:true});
 return page;
 }catch(error){error.message+=' Startup errors: '+JSON.stringify(page.previewErrors)+'; host: '+JSON.stringify(await fixture(page));
  await shot(page,width,'startup-failure');await page.browserContext().close();throw error;}
}
// Check painted text bounds and hit targets inside the scrolling task pane.
function visibleDirectoryRow(row) {
 const bounds=node=>{
  const element=node.nodeType===Node.TEXT_NODE?node.parentElement:node;
  if(!element.checkVisibility({opacityProperty:true,visibilityProperty:true}))throw Error('Hidden '+element.outerHTML);
  const range=document.createRange();range.selectNodeContents(node);
  const rect=node.nodeType===Node.TEXT_NODE?range.getBoundingClientRect():node.getBoundingClientRect();
  if(rect.width<=0||rect.height<=0)throw Error('Empty rendered bounds: '+element.outerHTML);
  for(const x of [rect.left+0.5,rect.right-0.5]){
   const hit=document.elementFromPoint(x,rect.top+rect.height/2);
   if(!element.contains(hit))throw Error('Clipped or covered: '+element.outerHTML);
  }
 };
 const text=element=>{
  bounds(element);
  for(const child of element.childNodes)if(child.nodeType===Node.TEXT_NODE&&child.textContent.trim())bounds(child);
  return element.innerText.trim();
 };
 const counts=[...row.querySelectorAll('[data-task-count]')].map(counter=>{
  const dot=counter.querySelector('[role="img"]');bounds(dot);
  return {key:counter.dataset.taskCount,label:dot.getAttribute('aria-label'),value:text(counter),color:getComputedStyle(dot).backgroundColor};
 });
 const title=row.querySelector('strong'),permission=row.querySelector('small'),metrics=row.querySelector('.chief-counts');
 bounds(title);
 const truncated=title.scrollWidth>title.clientWidth;
 if(truncated && (getComputedStyle(title).textOverflow!=='ellipsis' || title.title!==title.textContent))
  throw Error('Truncated workspace name must keep its full title');
 if(!truncated)text(title);
 const parts=[title,permission,...(metrics.innerText.trim()?[metrics]:[])].map(n=>n.getBoundingClientRect());
 // Every item occupies the same horizontal line, in reading order, inside the button.
 if(Math.max(...parts.map(r=>r.top))>=Math.min(...parts.map(r=>r.bottom)) ||
    parts.some((r,i)=>i>0 && parts[i-1].right>r.left+0.5) ||
    parts.at(-1).right>row.getBoundingClientRect().right+0.5)throw Error('Workspace row wrapped or overlapped');
 return {name:title.textContent,access:text(permission),counts,truncated,
  unknown:!counts.length && metrics.innerText.trim()?text(metrics):''};
}
async function inspectDirectoryRow(page,id){
 const row=await page.waitForSelector('[data-workspace="'+id+'"]',{visible:true});
 try{await row.scrollIntoView();return await row.evaluate(visibleDirectoryRow);}finally{await row.dispose();}
}
async function directoryAccessibleName(page,id){
 const button=await page.$('[data-workspace="'+id+'"]');
 try{
  const session=await page.createCDPSession();
  try{
   const {nodes}=await session.send('Accessibility.getPartialAXTree',{backendNodeId:await button.backendNodeId(),fetchRelatives:false});
   assert.equal(nodes[0].role.value,'button');
   return nodes[0].name.value;
  }finally{await session.detach();}
 }finally{await button.dispose();}
}
async function openWorkspace(page){
 const row=await page.$('[data-workspace="'+snapshots.working.workspaceId+'"]');
 if(row)await row.click();
 await hasText(page,'复制原件');
}
async function noWrites(page){const data=await fixture(page);assert.deepEqual(data.mutations,[]);assert.deepEqual(data.unexpected,[]);
 assert(data.calls.every(c=>['directory','tasks','topics','questions'].includes(c.action)));}
async function shot(page,width,name){
 if(['completed','exiting','stopped','worker-error'].includes(name)){
  const status=await page.$('[data-native-ticket] .chief-count');
  await status.scrollIntoView();assert(await status.isIntersectingViewport(),'Status is visible after scrolling');await status.dispose();
 }
 const filename=width+'-'+name+'.png';await page.screenshot({path:path.join(evidence,filename),fullPage:true});report.screenshots.push(filename);
}
async function geometry(page){return page.$eval('#runRows',n=>({pageWidth:innerWidth,documentWidth:document.documentElement.scrollWidth,
 panelWidth:n.clientWidth,panelScroll:n.scrollWidth,buttons:[...n.querySelectorAll('button')].filter(x=>x.getClientRects().length).map(x=>{
 const r=x.getBoundingClientRect();return {text:x.textContent,left:r.left,right:r.right,width:r.width,height:r.height};})}));}
async function run(name,width,action){const result={name,width,status:'RUNNING'};report.cases.push(result);let page;
 try{page=await setup(width);await action(page,result);assert.deepEqual(page.previewErrors,[]);result.status='PASS';}
 catch(error){result.status='FAIL';result.error=error.stack;if(page)await shot(page,width,name+'-failure').catch(()=>{});}
 finally{if(page){result.calls=(await fixture(page).catch(()=>({calls:[]}))).calls;await page.browserContext().close();}}
}

try{
 if(!sourceAssets){
  report.packagedHashes={};
  for(const [source,asset]of [[sources[1],'superagent-workspace.js'],[sources[2],'workspace-chief.js'],[sources[3],'js/core/workspace-client.js']]){
   const digest=sha(await fs.readFile(path.join(root,'build/generated/webAssets',asset)));report.packagedHashes[asset]=digest;
   assert.equal(digest,report.sourceBefore[source],'Generated asset is stale: '+asset);
  }
 }
 preview=await openPreview({sourceAssets});report.process.browser=preview.browser.process()?.pid;report.origin=preview.origin;
 for(const width of [390,1440]){
  await run('navigation',width,async(page,result)=>{
   const trace=[];report.traces.navigation.push(trace);
   // On desktop the card folder row is the directory; on the phone the task page still lists workspaces.
   result.directory=width===1440
     ? await page.$$eval('#cardList .card-folder.directory-workspace',nodes=>nodes.map(n=>({id:n.dataset.folder,text:n.textContent})))
     : await page.$$eval('[data-workspace]',nodes=>nodes.map(n=>({id:n.dataset.workspace,text:n.textContent})));
   assert(result.directory.some(row=>row.id===snapshots.working.workspaceId));
   assert(result.directory.every(row=>!/(待验收|张工单|个任务)/.test(row.text)));
   await openWorkspace(page);await observe(page,'navigation',trace,'NW01');
   assert.equal(await page.$('[aria-controls="chiefFilterOptions"]'),null);
   await refresh(page);await observe(page,'navigation',trace,'NW02');
   await setSnapshot(page,'delivered');await click(page,'查看结果');await hasText(page,snapshots['result-page'].text.slice(0,60));
   assert.equal(await page.$eval('.chief-content .chief-detail',n=>n.textContent),snapshots['result-page'].text);
   await observe(page,'navigation',trace,'NW03');await shot(page,width,'result-page-1');
   await click(page,'下一段');await page.waitForFunction(text=>document.querySelector('.chief-content .chief-detail')?.textContent===text,{},snapshots['result-page-2'].text);
   await observe(page,'navigation',trace,'NW04');
   assert.equal(await page.$$eval('.chief-content button',nodes=>nodes.filter(n=>n.textContent==='下一段').length),0);
   assert.equal(snapshots['result-page'].text.length,snapshots['result-page-2'].offset);
   assert.equal(snapshots['result-page'].revision,snapshots['result-page-2'].revision);
   assert.equal(snapshots['result-page'].text.length+snapshots['result-page-2'].text.length,snapshots['result-page'].total_chars);
   assert((await fixture(page)).calls.some(c=>c.args.query===snapshots['result-page'].next_query));
   await click(page,'返回任务');await hasText(page,'已完成');await observe(page,'navigation',trace,'NW05');
   await click(page,'查看结果');await hasText(page,snapshots['result-page'].text.slice(0,60));await observe(page,'navigation',trace,'NW03');
   await configure(page,{conflict:true});await click(page,'下一段');
   await page.waitForFunction(()=>document.querySelector('.chief-notice').textContent.includes('Resource changed'));
   await observe(page,'navigation',trace,'NW07');await shot(page,width,'revision-conflict');
   await click(page,snapshots.working.workspaceId,'#runRows .chief-crumbs');await hasText(page,'已完成');await observe(page,'navigation',trace,'NW08');
   await configure(page,{hold:true});await refresh(page);await page.waitForFunction(()=>window.workspaceFixture.snapshot().pending>0);
   // On desktop 返回目录 is closing the folder's task view back to the card directory.
   if(width===1440){
    await click(page,'关闭','#runRows');await page.waitForFunction(()=>document.querySelector('#runProgress')?.classList.contains('hidden'));
    await observe(page,'navigation',trace,'NW06');
   }else{
    await click(page,'工作区','#runRows .chief-crumbs');await page.waitForSelector('[data-workspace]');await observe(page,'navigation',trace,'NW06');
   }
   await page.evaluate(()=>window.workspaceFixture.release());await new Promise(resolve=>setTimeout(resolve,100));await observe(page,'navigation',trace,'NW09');
   await noWrites(page);result.geometry=await geometry(page);assert(result.geometry.documentWidth<=width+1);await shot(page,width,'directory');
  });
  await run('facts',width,async(page,result)=>{
   await openWorkspace(page);await setSnapshot(page,'waiting');assert.equal(await taskState(page),'Waiting');
   const done=[];report.traces.facts.push(done);
   await setSnapshot(page,'working');await observe(page,'facts',done,'NF01');
   await setSnapshot(page,'delivered');await observe(page,'facts',done,'NF02');await shot(page,width,'completed');
   await setSnapshot(page,'reopened');await observe(page,'facts',done,'NF03');
   const stop=[];report.traces.facts.push(stop);await setSnapshot(page,'waiting');
   await setSnapshot(page,'stopping');await observe(page,'facts',stop,'NF04');await shot(page,width,'exiting');
   await setSnapshot(page,'stopped-reopened');await observe(page,'facts',stop,'NF05');await shot(page,width,'stopped');
   const failed=[];report.traces.facts.push(failed);await setSnapshot(page,'waiting');
   await setSnapshot(page,'working');await observe(page,'facts',failed,'NF01');
   const error=structuredClone(snapshots.working);error.tickets[0].worker={running:false,exists:true,turnStatus:{state:'failed'},lastError:{message:'fixture failed <script>literal</script>'}};
   await setSnapshot(page,error);await observe(page,'facts',failed,'NF06');await refresh(page);await observe(page,'facts',failed,'NF07');
   await shot(page,width,'worker-error');await noWrites(page);result.final=await taskState(page);
  });
  await run('controls',width,async(page,result)=>{
   await openWorkspace(page);await click(page,'停止');await page.waitForFunction(()=>window.workspaceFixture.snapshot().mutations.length===1);
   assert.equal(await taskState(page),'Working','A command acknowledgement must not invent an ended state');
   await setSnapshot(page,'delivered');await click(page,'重试');await page.waitForFunction(()=>window.workspaceFixture.snapshot().mutations.length===2);
   assert.equal(await taskState(page),'Completed','Retry acceptance is not a running Session');
   const calls=(await fixture(page)).mutations,scope=directory.workspaces.find(w=>w.project===snapshots.working.workspaceId).scope;
   for(const [i,action]of ['cancel','retry'].entries())assert.deepEqual(calls[i],{action,args:{id:snapshots.working.tickets[0].ticket_id,project:snapshots.working.workspaceId,scope}});
   result.mutations=calls;await shot(page,width,'controls');
  });
  await run('literal-layout',width,async(page,result)=>{
   await openWorkspace(page);
   const data=structuredClone(snapshots.working),literal='<img src=x onerror="window.__executed=1"> [outside](javascript:alert(1)) '+ 'abcdef0123456789'.repeat(24);
   data.tickets[0].title=literal;data.tickets[0].preview=literal;data.tickets[0].attention={question:literal};
   await setSnapshot(page,data);await hasText(page,literal);
   assert.equal(await page.$eval('[data-native-ticket] strong',n=>n.textContent),literal);
   assert.equal(await page.$('.chief-content img,.chief-content script,.chief-content a'),null);assert.equal(await page.evaluate(()=>window.__executed),undefined);
   result.geometry=await geometry(page);assert(result.geometry.documentWidth<=width+1,'Document overflow');assert(result.geometry.panelScroll<=result.geometry.panelWidth+1,'Task panel overflow');
   for(const b of result.geometry.buttons.filter(b=>['查看结果','停止'].includes(b.text)))assert(b.width>=60&&b.height>=36,'Readable action '+b.text);
   for(let i=0;i<12;i++){await page.keyboard.press('Tab');if(await page.evaluate(()=>document.activeElement?.matches('[data-native-ticket] button')))break;}
   result.focus=await page.evaluate(()=>{const n=document.activeElement,s=getComputedStyle(n);return {inTicket:n.matches('[data-native-ticket] button'),visible:n.matches(':focus-visible'),outline:s.outlineStyle,width:s.outlineWidth,offset:s.outlineOffset};});
   assert(result.focus.inTicket,'Keyboard can reach ticket controls');
   assert(result.focus.visible);assert.notEqual(result.focus.outline,'none');assert(parseFloat(result.focus.width)>=2);
   await shot(page,width,'literal-focus');
   const resourcePage={...snapshots['result-page'],text:literal+'\n[本地卡](#card=fixture-card)\n[远程](https://example.invalid)',next_query:null};
   await configure(page,{resourcePage});await click(page,'查看结果');
   await page.waitForFunction(()=>document.querySelector('.chief-content .chief-detail')?.textContent.includes('本地卡'));
   await hasText(page,literal);
   assert.equal(await page.$('.chief-content img,.chief-content script'),null);assert.equal(await page.evaluate(()=>window.__executed),undefined);
   assert.deepEqual(await page.$$eval('.chief-content a',nodes=>nodes.map(n=>({text:n.textContent,href:n.getAttribute('href')}))),[{text:'本地卡',href:'#card=fixture-card'}]);
   assert((await content(page)).includes('[远程](https://example.invalid)'));await shot(page,width,'literal-result');await noWrites(page);
  });
   await run('directory-errors',width,async(page,result)=>{
    // The separate workspace directory screen is phone-only now. On desktop the card directory's
    // folder row carries the same folder facts (see card-directory-workspaces.mjs).
    if(width===390){
    const id=snapshots.working.workspaceId,readOnly='只读 <img src=x>',unknown='等待统计';
    const longName='工作区 '+('Project 数据 / '.repeat(18))+'最终目录';
    const zero={succeeded:0,inProgress:0,interrupted:0},mixed={succeeded:12,inProgress:3,waiting:5,interrupted:7};
    const current=directory.workspaces.find(row=>row.project===id);
    const synthetic={protocol:directory.protocol,workspaces:[
     {...current,taskCounts:zero},
     {project:readOnly,name:'ignored name',id:'spoofed-id',bound:false,scope:'fixture-readonly',writable:false,taskCounts:mixed},
     {project:unknown,scope:'fixture-unknown',writable:false},
     {project:longName,scope:'fixture-long',writable:false,taskCounts:mixed},
     {project:'目录不可用',scope:null,writable:false}]};
    function verifyCounts(row,name,access,counts){
     assert.equal(row.name,name);assert.equal(row.access,access);
     assert.deepEqual(row.counts.map(({key,label,value})=>[key,label,value]),[
      ['succeeded','成功',String(counts.succeeded)],['inProgress','进行中',String(counts.inProgress)],['waiting','等你',String(counts.waiting??0)],['interrupted','中断',String(counts.interrupted)]]);
     const colors=row.counts.map(item=>item.color);
     assert.equal(new Set(colors).size,4);assert(colors.every(color=>!['transparent','rgba(0, 0, 0, 0)'].includes(color)));
    }
    await configure(page,{directory:synthetic});
    await refresh(page);
    await page.waitForSelector('[data-workspace="'+readOnly+'"]',{visible:true});
    result.zero=await inspectDirectoryRow(page,id);verifyCounts(result.zero,id,'读写',zero);
    result.mixed=await inspectDirectoryRow(page,readOnly);verifyCounts(result.mixed,readOnly,'只读',mixed);
    assert.equal((await inspectDirectoryRow(page,unknown)).unknown,'任务数未知');
    assert.equal(await page.$('[data-workspace="spoofed-id"]'),null);
    assert.equal(await page.$('[data-workspace="目录不可用"]'),null);
    await shot(page,width,'directory-readonly');
    const viewport=page.viewport();
    await page.setViewport({...viewport,width:320});
    const longRow=await inspectDirectoryRow(page,longName);
    verifyCounts(longRow,longName,'只读',mixed);assert(longRow.truncated,'Long name ellipsizes while counts remain visible');
    await page.select('#languageSelect','en');
    await page.waitForFunction(()=>document.documentElement.lang==='en');
    const english=await inspectDirectoryRow(page,longName);
    assert.equal(english.name,longName);assert.equal(english.access,'Read-only');
    assert.deepEqual(english.counts.map(c=>[c.label,c.value]),[['Succeeded','12'],['In progress','3'],['Waiting for you','5'],['Interrupted','7']]);
    assert.equal((await inspectDirectoryRow(page,id)).access,'Read/write');
    assert.equal((await inspectDirectoryRow(page,unknown)).unknown,'Task counts unavailable');
    const accessible=await directoryAccessibleName(page,longName);
    for(const part of [longName,'Read-only','Succeeded','12','In progress','3','Waiting for you','5','Interrupted','7'])assert(accessible.includes(part),accessible);
    result.compact={width:page.viewport().width,english,accessible};
    await shot(page,page.viewport().width,'directory-english');
    await page.select('#languageSelect','zh');
    await page.setViewport(viewport);
    await page.focus('[data-workspace="'+id+'"]');
    await page.keyboard.press('Enter');await hasText(page,'复制原件');await click(page,'工作区','#runRows .chief-crumbs');
    verifyCounts(await inspectDirectoryRow(page,id),id,'读写',zero);
    synthetic.workspaces[0].taskCounts=mixed;
    await configure(page,{directory:synthetic});
    await refresh(page);
    await page.waitForFunction(id=>document.querySelector('[data-workspace="'+id+'"] [data-task-count="succeeded"]')?.innerText==='12',{},id);
    result.refreshed=await inspectDirectoryRow(page,id);verifyCounts(result.refreshed,id,'读写',mixed);
    await shot(page,width,'directory-refreshed');
    }
    // Master and read failures still surface in the actual task view on both devices.
    await openWorkspace(page);
    const failed=structuredClone(snapshots.working);failed.master={...failed.master,running:false,turnStatus:{state:'failed'},lastError:{message:'host failure <script>literal</script>'}};
    failed.health={source:{state:'error',detail:'Source refused literal <img src=x>'}};
    await setSnapshot(page,failed);await hasText(page,'主会话执行失败');await hasText(page,'Source refused literal <img src=x>');
    assert.equal(await page.$('.chief-content img,.chief-content script'),null);await shot(page,width,'master-error');
    await configure(page,{error:true});await refresh(page);await page.waitForFunction(()=>document.querySelector('.chief-notice').textContent.includes('fixture read unavailable'));
    await configure(page,{error:false,current:'working'});await refresh(page);await hasText(page,'复制原件');
    await page.waitForFunction(()=>document.querySelector('.chief-notice').textContent==='');
    assert.equal(await page.$eval('.chief-notice',n=>n.textContent),'');await noWrites(page);
   });
 }
 navigation.machine.verifyCoverage(report.traces.navigation);facts.machine.verifyCoverage(report.traces.facts);
 const tampered=structuredClone(report.traces.navigation[0]);tampered[0].state='Result';
 assert.throws(()=>navigation.machine.verifyTrace(tampered),/NW01/);
 const missing=report.traces.navigation.map(trace=>trace.filter(row=>row.event!=='NW09'));
 assert.throws(()=>navigation.machine.verifyCoverage(missing),/NW09/);
 report.negativeChecks={tamperedState:'rejected at NW01',missingEdge:'rejected at NW09'};
}catch(error){report.fatal=error.stack;}
finally{
 if(preview){await preview.close();report.process.browserClosed=preview.browser.process()?.exitCode!==null;report.process.serverClosed=true;}
 report.sourceAfter=await hashes();report.sourceUnchanged=JSON.stringify(report.sourceBefore)===JSON.stringify(report.sourceAfter);
 report.finishedAt=new Date().toISOString();report.status=!report.fatal&&report.sourceUnchanged&&report.cases.every(c=>c.status==='PASS')?'PASS':'FAIL';
 await fs.writeFile(path.join(evidence,'report.json'),JSON.stringify(report,null,2)+'\n');
 console.log(JSON.stringify({status:report.status,evidence,cases:report.cases.map(({name,width,status,error})=>({name,width,status,error:error?.split('\n')[0]})),fatal:report.fatal,process:report.process},null,2));
 if(report.status!=='PASS')process.exitCode=1;
}
