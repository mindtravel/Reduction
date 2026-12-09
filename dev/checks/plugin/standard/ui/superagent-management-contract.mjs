import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import path from 'node:path';
import os from 'node:os';
import {createHash} from 'node:crypto';
import {fileURLToPath} from 'node:url';
import {openPreview,previewTaskActivity} from '../../../support/browser/browser-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';
import {openFolderTasks} from '../../../support/browser/folder-task-entry.cjs';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';
import {repositoryRoot} from '../../../support/repository.cjs';
import {skinAssets} from '../../../../build/build-skins.mjs';
import {developmentManagementSnapshot,installManagementHost} from './superagent-management-fixture.mjs';

const root=repositoryRoot(import.meta.url),args=process.argv.slice(2),option=(key,fallback)=>args.includes(key)?args[args.indexOf(key)+1]:fallback;
const sourceAssets=args.includes('--source'),development=args.includes('--development'),backend=option('--backend');
assert(backend||development,'Use --backend <native exchanges directory>, or explicitly --development for synthetic boundary work.');
const base=path.resolve(option('--evidence',path.join(os.tmpdir(),'superagent-management')));await fs.mkdir(base,{recursive:true});
const evidence=await fs.mkdtemp(path.join(base,'run-')),sha=value=>createHash('sha256').update(value).digest('hex');
const doc='docs/plugin/standard/tasks/superagent-management.md',sources=[doc,
 ...['superagent-management.js','superagent-management-fields.js','superagent-management-draft.js','superagent-management.css','workspace-chief.js'].map(file=>'plugin/standard/tasks/ui/workspace/'+file),
 'dev/build/web-layout.json',path.relative(root,fileURLToPath(import.meta.url)),'dev/checks/plugin/standard/ui/superagent-management-fixture.mjs'];
const hashes=async()=>Object.fromEntries(await Promise.all(sources.map(async file=>[file.replaceAll('\\','/'),sha(await fs.readFile(path.join(root,file)))])));
let initial=developmentManagementSnapshot(),backendFiles={},exchanges=[];
if(backend){
 const stat=await fs.stat(backend),files=stat.isDirectory()?(await fs.readdir(backend)).filter(file=>file.startsWith('exchanges-')&&file.endsWith('.json')).map(file=>path.join(backend,file)):[backend];
 for(const file of files){const raw=await fs.readFile(file,'utf8'),value=JSON.parse(raw);backendFiles[file]=sha(raw);exchanges.push(...(Array.isArray(value)?value:value.exchanges??[]).map(row=>({...row,file})));}
 const actual=exchanges.find(row=>row.request?.action==='read'&&!row.response?.error&&row.response?.settings&&row.response?.prompts&&row.response?.models);
 assert(actual,'Native exchange files must include a successful complete read');initial=actual.response;
 await fs.writeFile(path.join(evidence,'native-read.json'),JSON.stringify(initial,null,2));
}
const report={schema:1,startedAt:new Date().toISOString(),evidence,assetMode:sourceAssets?'current-source':'generated',
 provenance:{initial:backend?'Actual native management adapter read':'Explicit development boundary fixture',mutations:'Controlled browser boundary replay and explicit conflict/failure injection; native persistence is separately verified by owner'},
 backendFiles,cases:[],traces:{read:[],draft:[],preview:[]},screenshots:[],sourceBefore:await hashes(),process:{runner:process.pid}};
const readMachine=await readDocumentedMachine(path.join(root,doc),{section:'读取工作区',labels:{MG01:'读到当前身份快照',MG02:'读取失败',MG03:'重试读取',MG04:'刷新只读取',MG05:'身份变化'}});
const draftMachine=await readDocumentedMachine(path.join(root,doc),{section:'设置草稿',labels:{MD01:'编辑字段',MD02:'提交块版本',MD03:'收到保存版本',MD04:'保存失败保留输入',MD05:'冲突后读取并合并',MD06:'冲突提示后再次提交',MD07:'放弃冲突草稿',MD08:'放弃修改',MD09:'拒绝旧身份回执',MD10:'合并不相交修改',MD11:'同字段冲突提示',MD12:'读回达到保存版本',MD13:'旧读回继续等待'}});
const previewMachine=await readDocumentedMachine(path.join(root,doc),{section:'提示词预览',labels:{MP01:'自动请求草稿预览',MP02:'对应草稿回复',MP03:'离开后丢弃旧回复',MP04:'编辑使预览失效',MP05:'预览失败'}});
let preview;
const box=id=>'[data-management-block="'+id+'"]';
const state=(page,id)=>page.$eval(box(id),node=>node.dataset.draftState);
const fixture=page=>page.evaluate(()=>window.managementFixture.snapshot());
const configure=(page,value)=>page.evaluate(value=>window.managementFixture.configure(value),value);
const release=(page,last=false)=>page.evaluate(last=>window.managementFixture.release(last),last);
const click=(page,text,scope='.superagent-management')=>page.locator(scope+' button::-p-text('+text+')').click();
async function group(page,name){await click(page,name,'.management-nav');}
async function fill(page,selector,value){await page.locator(selector).fill(String(value));}
const field=(id,name)=>box(id)+' [name="'+name+'"]';
async function waitState(page,id,value){await page.waitForFunction((selector,value)=>document.querySelector(selector)?.dataset.draftState===value,{},box(id),value);}
async function waitNotice(page,id,value){await page.waitForFunction((selector,value)=>document.querySelector(selector)?.dataset.draftNotice===value,{},box(id),value);}
async function trace(page,kind,rows,event,id){
 const actual=kind==='read'?await page.$eval('.superagent-management',node=>node.dataset.managementState):kind==='preview'?await page.$eval('.superagent-management',node=>node.dataset.previewState):await state(page,id);
 rows.push({event,state:actual});({read:readMachine,draft:draftMachine,preview:previewMachine})[kind].machine.verifyTrace(rows);
}
async function screenshot(page,width,skin,name){const file=width+'-'+skin+'-'+name+'.png';await page.screenshot({path:path.join(evidence,file),fullPage:true});report.screenshots.push(file);}
async function setup(width,skin='white_minimal',options={}){
 const page=await preview.newPage();page.setDefaultTimeout(6500);
 await page.setViewport({width,height:width===390?844:1000,isMobile:width===390,hasTouch:width===390,deviceScaleFactor:1});
 await page.emulateMediaFeatures([{name:'prefers-reduced-motion',value:'reduce'}]);
 await page.evaluateOnNewDocument(installManagementHost,{settings:previewSettings(),desktop:width===1440,skin,initial,activity:previewTaskActivity(),...options});
 try{
  await page.goto(preview.origin+'/?capture=1',{waitUntil:'load'});await page.waitForSelector('#splash',{hidden:true});
  if(width===1440){
   // Desktop opens a folder's tasks from the card directory's folder row; there is no 任务 tab.
   await openFolderTasks(page,initial.workspaceId);
  }else{
   await page.click('#openTasks');
   await page.waitForFunction(()=>document.querySelector('[data-workspace]')||document.querySelector('[data-native-session-status]'));
   if(await page.$('[data-workspace]'))await page.locator('[data-workspace]').click();
  }
  await page.waitForSelector('[data-native-session-status]');await click(page,width===1440?'设置':'管理','#runRows');
  await page.waitForFunction(()=>['Ready','Failed'].includes(document.querySelector('.superagent-management')?.dataset.managementState));
  return page;
 }catch(error){error.message+=' Startup errors: '+JSON.stringify(page.previewErrors);await screenshot(page,width,skin,'startup-failure');await page.browserContext().close();throw error;}
}
async function run(name,width,action,{skin='white_minimal',...options}={}){
 const result={name,width,skin,status:'RUNNING'};report.cases.push(result);let page;
 try{page=await setup(width,skin,options);await action(page,result);assert.deepEqual(page.previewErrors,[]);assert.deepEqual((await fixture(page)).unexpected,[]);result.status='PASS';}
 catch(error){result.status='FAIL';result.error=error.stack;if(page)await screenshot(page,width,skin,name+'-failure').catch(()=>{});}
 finally{if(page){result.host=await fixture(page).catch(()=>null);await page.browserContext().close();}}
}
async function submitHeld(page,id,read=false){await configure(page,{hold:[id==='prompts'?'prompts_save':'settings_save',...(read?['read']:[])]});await click(page,'保存',box(id));await waitState(page,id,'Saving');}
async function releaseState(page,id,next){await release(page,id==='prompts'?'prompts_save':'settings_save');await waitState(page,id,next);await configure(page,{hold:[]});}
async function completeSave(page,id,rows){
 await release(page,id==='prompts'?'prompts_save':'settings_save');await waitState(page,id,'AwaitingRevision');await trace(page,'draft',rows,'MD03',id);
 for(let i=0;i<4&&await state(page,id)!=='Clean';i++){
  await page.waitForFunction(selector=>document.querySelector(selector)?.dataset.draftState==='Clean'||window.managementFixture.snapshot().pendingActions.includes('read'),{},box(id));
  if(await state(page,id)!=='Clean')await release(page,'read');
 }
 await waitState(page,id,'Clean');await trace(page,'draft',rows,'MD12',id);await configure(page,{hold:[]});
}

try{
 preview=await openPreview({sourceAssets});report.process.browser=preview.browser.process()?.pid;
 for(const width of [390,1440]){
  await run('read-pause-save',width,async(page,result)=>{
   const reads=[];report.traces.read.push(reads);await trace(page,'read',reads,'MG01');
   await click(page,'刷新','.management-nav');await trace(page,'read',reads,'MG04');assert.equal((await fixture(page)).writes.length,0);
   const wasPaused=(await fixture(page)).read.settings.blocks.pause.value.paused;
   await click(page,wasPaused?'恢复处理':'暂停处理');assert.equal((await fixture(page)).writes.length,0);
   await click(page,'取消','[data-management-confirm="pause"]');assert.equal((await fixture(page)).writes.length,0);
   await click(page,wasPaused?'恢复处理':'暂停处理');await click(page,'确认','[data-management-confirm="pause"]');
   await page.waitForSelector('[data-management-confirm="pause"]',{hidden:true});
   await page.waitForFunction(expected=>document.querySelector('[data-pause-state]')?.dataset.pauseState===expected,{},wasPaused?'active':'paused');
   await group(page,'执行');const draft=[];report.traces.draft.push(draft);
   const count=initial.settings.blocks.executor.value.maxWorkers===4?5:4;
   await fill(page,field('executor','maxWorkers'),count);await trace(page,'draft',draft,'MD01','executor');
   await submitHeld(page,'executor',true);await trace(page,'draft',draft,'MD02','executor');
   assert.equal(await page.$eval(box('executor')+' fieldset',node=>node.disabled),true);
   await completeSave(page,'executor',draft);
   const host=await fixture(page);assert.equal(host.read.settings.blocks.executor.value.maxWorkers,count);
   assert(host.calls.filter(call=>call.action==='management').every(call=>call.args.workspaceId===initial.workspaceId&&call.args.workspaceBinding===initial.workspaceBinding&&!Object.hasOwn(call.args,'origin')));
   await screenshot(page,width,'white_minimal','saved-executor');
  });
  await run('failure-preserves-raw-input',width,async(page)=>{
   await group(page,'执行');const rows=[];report.traces.draft.push(rows);
   await fill(page,field('executor','blockedCommands'),'curl,  wget');await fill(page,field('executor','prepare'),'printf "literal"');await trace(page,'draft',rows,'MD01','executor');
   await configure(page,{saveMode:'failure'});await submitHeld(page,'executor');await trace(page,'draft',rows,'MD02','executor');
   await releaseState(page,'executor','Editing');await trace(page,'draft',rows,'MD04','executor');
   assert.equal(await page.$eval(field('executor','blockedCommands'),node=>node.value),'curl,  wget');assert.equal((await fixture(page)).writes.length,0);
   await click(page,'放弃修改',box('executor'));await trace(page,'draft',rows,'MD08','executor');
   await fill(page,field('executor','prepare'),'postcommit input');await configure(page,{saveMode:'post_commit_failure'});await click(page,'保存',box('executor'));await waitState(page,'executor','Editing');
   await page.waitForFunction(()=>document.querySelector('[data-management-block="executor"] .management-status')?.textContent.includes('部分修改可能已保存'));
   assert.equal(await page.$eval(field('executor','prepare'),node=>node.value),'postcommit input');assert.equal((await fixture(page)).read.settings.blocks.executor.value.prepare,'postcommit input');
   await screenshot(page,width,'white_minimal','postcommit-failure');
  });
  await run('conflict-and-merge',width,async(page)=>{
   await group(page,'执行');const rows=[];report.traces.draft.push(rows);
   await fill(page,field('executor','prepare'),'mine');await trace(page,'draft',rows,'MD01','executor');
   await page.evaluate(()=>window.managementFixture.remote('executor',{prepare:'theirs'}));
   await submitHeld(page,'executor');await trace(page,'draft',rows,'MD02','executor');await releaseState(page,'executor','Editing');await waitNotice(page,'executor','conflict');await trace(page,'draft',rows,'MD05','executor');
   assert.equal(await page.$eval(field('executor','prepare'),node=>node.value),'mine');await screenshot(page,width,'white_minimal','conflict');
   assert.equal(await page.$(box('executor')+' button::-p-text(保留我的修改)'),null);
   assert.equal(await page.$eval(box('executor')+' button[type="submit"]',node=>node.disabled),false);
   await submitHeld(page,'executor',true);await trace(page,'draft',rows,'MD06','executor');await completeSave(page,'executor',rows);
   await fill(page,field('executor','prepare'),'next mine');await trace(page,'draft',rows,'MD01','executor');
   await page.evaluate(()=>window.managementFixture.remote('executor',{maxWorkers:8}));await click(page,'刷新','.management-nav');
   await page.waitForFunction(()=>document.querySelector('[name="maxWorkers"]')?.value==='8');await trace(page,'draft',rows,'MD10','executor');
   await page.evaluate(()=>window.managementFixture.remote('executor',{prepare:'next theirs'}));await click(page,'刷新','.management-nav');await waitNotice(page,'executor','conflict');await trace(page,'draft',rows,'MD11','executor');
   await click(page,'放弃修改',box('executor'));await trace(page,'draft',rows,'MD07','executor');assert.equal(await page.$eval(field('executor','prepare'),node=>node.value),'next theirs');
  });
  await run('scope-receipt-rejected',width,async(page)=>{
   const reads=[];report.traces.read.push(reads);await trace(page,'read',reads,'MG01');await group(page,'执行');
   const rows=[];report.traces.draft.push(rows);await fill(page,field('executor','prepare'),'keep for original binding');await trace(page,'draft',rows,'MD01','executor');
   await configure(page,{saveMode:'foreign_scope'});await submitHeld(page,'executor');await trace(page,'draft',rows,'MD02','executor');
   await releaseState(page,'executor','Detached');await trace(page,'draft',rows,'MD09','executor');await trace(page,'read',reads,'MG05');
   assert.equal(await page.$eval(field('executor','prepare'),node=>node.value),'keep for original binding');assert.equal(await page.$eval(field('executor','prepare'),node=>node.disabled||node.closest('fieldset').disabled),true);
   await screenshot(page,width,'white_minimal','scope-rejected');
  });
  await run('read-failure-retry',width,async(page)=>{
   const rows=[];report.traces.read.push(rows);await trace(page,'read',rows,'MG02');assert.equal((await fixture(page)).writes.length,0);
   await configure(page,{readFailure:false});await click(page,'重试读取');await page.waitForFunction(()=>document.querySelector('.superagent-management')?.dataset.managementState==='Ready');await trace(page,'read',rows,'MG03');
  },{readFailure:true});
  await run('receipt-awaits-current-read',width,async(page)=>{
   await group(page,'执行');const rows=[];report.traces.draft.push(rows);
   const old=(await fixture(page)).read;
   await fill(page,field('executor','prepare'),'receipt waits for native read');await trace(page,'draft',rows,'MD01','executor');
   await configure(page,{readOverride:old});await submitHeld(page,'executor',true);await trace(page,'draft',rows,'MD02','executor');
   await release(page,'settings_save');await waitState(page,'executor','AwaitingRevision');await trace(page,'draft',rows,'MD03','executor');
   await page.waitForFunction(()=>window.managementFixture.snapshot().pendingActions.includes('read'));await release(page,'read');
   await page.evaluate(()=>new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve))));
   await trace(page,'draft',rows,'MD13','executor');assert.equal(await page.$eval(field('executor','prepare'),node=>node.value),'receipt waits for native read');
   await configure(page,{readOverride:null});await click(page,'刷新','.management-nav');await page.waitForFunction(()=>window.managementFixture.snapshot().pendingActions.includes('read'));await release(page,'read');
   await waitState(page,'executor','Clean');await trace(page,'draft',rows,'MD12','executor');await configure(page,{hold:[]});
  });
  await run('restart-observation',width,async(page)=>{
   await group(page,'执行');await fill(page,field('executor','prepare'),'restart request');
   await configure(page,{saveMode:'restart',readFailure:true});await click(page,'保存',box('executor'));
   await page.waitForFunction(()=>document.querySelector('.superagent-management')?.dataset.restartState==='unavailable');
   assert.equal(await state(page,'executor'),'AwaitingRevision');assert.equal(await page.$eval(field('executor','prepare'),node=>node.value),'restart request');
   await configure(page,{readFailure:false});await page.waitForFunction(()=>document.querySelector('.superagent-management')?.dataset.restartState==='recovered');await waitState(page,'executor','Clean');
   await screenshot(page,width,'white_minimal','restart-read-recovered');
  });
  await run('preview-save-and-history',width,async(page)=>{
   await group(page,'提示词');const originalRevision=(await fixture(page)).read.prompts.current.revision;
   await fill(page,field('prompts','promptText'),'literal <img src=x onerror=alert(1)>');
   const rows=[];report.traces.preview.push(rows);
   await configure(page,{hold:['prompts_preview']});await click(page,'完整预览','.management-toolbar');await page.waitForFunction(()=>window.managementFixture.snapshot().pendingActions.includes('prompts_preview'));await trace(page,'preview',rows,'MP01');
   await release(page);await page.waitForSelector('[data-prompt-preview]');await trace(page,'preview',rows,'MP02');
   assert.equal(await page.$('.superagent-management img,.superagent-management script'),null);assert.equal((await fixture(page)).writes.length,0);
   assert((await page.$eval('[data-prompt-preview]',node=>node.textContent)).includes('literal <img src=x onerror=alert(1)>'));
   await click(page,'编辑','.management-toolbar');await fill(page,field('prompts','promptText'),'new draft');await trace(page,'preview',rows,'MP04');
   await click(page,'完整预览','.management-toolbar');await page.waitForFunction(()=>window.managementFixture.snapshot().pendingActions.includes('prompts_preview'));await trace(page,'preview',rows,'MP01');
   await click(page,'编辑','.management-toolbar');await fill(page,field('prompts','promptText'),'latest draft');await release(page);await trace(page,'preview',rows,'MP03');
   await configure(page,{previewFailure:true});await click(page,'完整预览','.management-toolbar');await page.waitForFunction(()=>window.managementFixture.snapshot().pendingActions.includes('prompts_preview'));await trace(page,'preview',rows,'MP01');
   await release(page);await page.waitForFunction(()=>document.querySelector('.superagent-management').dataset.previewState==='Idle');await trace(page,'preview',rows,'MP05');
   await configure(page,{hold:[],previewFailure:false});await click(page,'编辑','.management-toolbar');await click(page,'保存',box('prompts'));await waitState(page,'prompts','Clean');
   const host=await fixture(page),saved=host.read.prompts.current.revision;assert.equal(saved,originalRevision+1);
   assert.deepEqual(host.read.prompts.status.sessions,initial.prompts.status.sessions);
   assert((await page.$eval('[data-prompt-binding-status]',node=>node.textContent)).includes('等待向会话传入更新'));
   await page.evaluate(()=>window.managementFixture.bindPrompt());await click(page,'刷新','.management-nav');await page.waitForFunction(revision=>document.querySelector('[data-prompt-binding-status]')?.textContent.includes('最近请求采用版本 '+revision),{},saved);
   await click(page,'历史版本','.management-toolbar');const writes=(await fixture(page)).writes.length;await click(page,'载入版本 0 为草稿');await waitState(page,'prompts','Editing');
   assert.equal((await fixture(page)).writes.length,writes);assert.equal((await fixture(page)).read.prompts.current.revision,saved);
   assert.equal(await page.$(field('prompts','promptText')),null,'Loading history stays in history; it does not activate a version');await screenshot(page,width,'white_minimal','history-draft');
  });
  await run('draft-navigation-and-late-scope',width,async(page)=>{
   await group(page,'执行');await fill(page,field('executor','prepare'),'draft across navigation');await click(page,'返回任务','.management-header');await page.waitForSelector('[data-native-session-status]');await click(page,width===1440?'设置':'管理','#runRows');
   await page.waitForFunction(()=>document.querySelector('.superagent-management')?.dataset.managementState==='Ready');await group(page,'执行');assert.equal(await page.$eval(field('executor','prepare'),node=>node.value),'draft across navigation');
   await submitHeld(page,'executor');await page.evaluate(()=>{window.managementFixture.replaceScope();window.dispatchEvent(new Event('workspace-bindings-saved'));});
   await release(page);assert.equal(await page.$('.superagent-management'),null);
   if(width===1440){
    // Desktop stays in the folder's task view; reopen 设置 against the new binding.
    await page.waitForSelector('[data-native-session-status]');await click(page,'设置','#runRows');
   }else{
    await page.waitForSelector('[data-workspace]');await page.locator('[data-workspace]').click();
    await page.waitForSelector('[data-native-session-status]');await click(page,'管理','#runRows');
   }
   await page.waitForFunction(()=>document.querySelector('.superagent-management')?.dataset.managementState==='Ready');await group(page,'执行');
   assert.equal(await state(page,'executor'),'Clean');assert.notEqual(await page.$eval(field('executor','prepare'),node=>node.value),'draft across navigation');
  });
 }
 const skins=args.includes('--quick')?['white_minimal']:JSON.parse(skinAssets()['skin-catalog.json']).skins.map(skin=>skin.id);
 for(const skin of skins)for(const width of [390,1440])await run('form-controls',width,async(page,result)=>{
  await group(page,'执行');const prepare=field('executor','prepare');await fill(page,prepare,'布局检查');
  await page.keyboard.press('Tab');await page.keyboard.down('Shift');try{await page.keyboard.press('Tab');}finally{await page.keyboard.up('Shift');}
  result.controls=await page.$eval(prepare,node=>{const style=getComputedStyle(node),rect=node.getBoundingClientRect();return {background:style.backgroundImage,border:style.borderStyle,borderWidth:style.borderWidth,radius:style.borderRadius,outline:style.outlineStyle,outlineWidth:style.outlineWidth,outlineOffset:style.outlineOffset,focus:node.matches(':focus-visible'),left:rect.left,right:rect.right,viewport:innerWidth};});
  assert.equal(result.controls.background,'none');assert.equal(result.controls.border,'solid');assert.equal(result.controls.borderWidth,'1px');assert.equal(result.controls.radius,'6px');assert.equal(result.controls.focus,true);assert.equal(result.controls.outline,'solid');assert.equal(result.controls.outlineWidth,'2px');assert.equal(result.controls.outlineOffset,'-2px');assert(result.controls.left>=0&&result.controls.right<=width+1);
  const geometry=await page.$eval('.superagent-management',node=>({documentWidth:document.documentElement.scrollWidth,scroll:node.scrollWidth,width:node.clientWidth}));assert(geometry.documentWidth<=width+1&&geometry.scroll<=geometry.width+1);result.geometry=geometry;
  await screenshot(page,width,skin,'controls-focus');
  const groups=(await fixture(page)).read.models.groups;const allowed=groups.flatMap(group=>group.models.map(model=>model.id));
  const provider=groups.find(group=>group.models.some(model=>!model.role||model.role==='worker'));
  if(provider){await fill(page,field('executor','worker.provider'),provider.id);const id=await page.$eval(field('executor','worker.model'),node=>node.getAttribute('list'));const options=await page.$$eval('#'+id+' option',nodes=>nodes.map(node=>node.value));assert(options.every(id=>allowed.includes(id)));}
  assert.equal((await fixture(page)).writes.length,0);
 },{skin});
 readMachine.machine.verifyCoverage(report.traces.read);draftMachine.machine.verifyCoverage(report.traces.draft);previewMachine.machine.verifyCoverage(report.traces.preview);
 const tampered=structuredClone(report.traces.draft[0]);tampered[1].state='Clean';assert.throws(()=>draftMachine.machine.verifyTrace(tampered),/MD02/);
 assert.throws(()=>draftMachine.machine.verifyCoverage(report.traces.draft.filter(rows=>!rows.some(row=>row.event==='MD09'))),/MD09/);
 report.negativeChecks={wrongSavedState:'rejected at MD02',missingScopeEdge:'rejected at MD09'};
}catch(error){report.fatal=error.stack;}
finally{
 if(preview){await preview.close();report.process.browserClosed=preview.browser.process()?.exitCode!==null;report.process.serverClosed=true;}
 report.sourceAfter=await hashes();report.sourceUnchanged=JSON.stringify(report.sourceBefore)===JSON.stringify(report.sourceAfter);report.finishedAt=new Date().toISOString();
 report.status=!report.fatal&&report.sourceUnchanged&&report.cases.every(item=>item.status==='PASS')?'PASS':'FAIL';await fs.writeFile(path.join(evidence,'report.json'),JSON.stringify(report,null,2)+'\n');
 console.log(JSON.stringify({status:report.status,evidence,cases:report.cases.map(({name,width,skin,status,error})=>({name,width,skin,status,error:error?.split('\n')[0]})),fatal:report.fatal,process:report.process},null,2));
 if(report.status!=='PASS')process.exitCode=1;
}
