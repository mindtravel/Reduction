import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import http from 'node:http';
import path from 'node:path';
import os from 'node:os';
import {createHash} from 'node:crypto';
import {createRequire} from 'node:module';
import {repositoryRoot} from '../../../../../dev/checks/support/repository.cjs';
import {readDocumentedMachine} from '../../../../../dev/checks/support/model/documented-machine.mjs';
import {skinAssets} from '../../../../../dev/build/build-skins.mjs';

const root=repositoryRoot(import.meta.url),args=process.argv.slice(2),option=(key,fallback)=>args.includes(key)?args[args.indexOf(key)+1]:fallback;
const puppeteer=createRequire(path.join(root,'dev/checks/package.json'))('puppeteer-core');
const assets=path.resolve(option('--assets',path.join(root,'build/generated/superagent-panel')));
const parent=path.resolve(option('--evidence',path.join(os.tmpdir(),'superagent-panel')));
await fs.mkdir(parent,{recursive:true});const evidence=await fs.mkdtemp(path.join(parent,'run-'));
const hash=bytes=>createHash('sha256').update(bytes).digest('hex');
const skinFiles=skinAssets(),skins=JSON.parse(skinFiles['skin-catalog.json']).skins;
const manifest=JSON.parse(await fs.readFile(path.join(assets,'build-manifest.json')));
for(const item of manifest.outputs)assert.equal(hash(await fs.readFile(path.join(assets,item.path))),item.sha256,item.path);
// Explicit synthetic data in the pinned upstream DTO shapes. This does not simulate persistence or authorization.
// Failure responses are selected by each test; no mock Settings service applies mutations.
const settings={policyVersion:'fixture-policy',blocks:{policy:{revision:1,value:{rules:[],sources:{}}},
 eval:{revision:1,value:{mode:'observe',timeoutSeconds:120,model:null}},
 executor:{revision:1,value:{model:null,maxWorkers:3,directory:'',prepare:'',blockedCommands:[]}}},sources:[],environment:{root:'/fixture/work',variables:[]}};
const replies={
 state:{masterId:'fixture-master',paused:false,setup:{machine:{stateDir:'/fixture',promptMaxChars:100000,admissionContextMaxPages:10},accounts:{}},load:{running:2,queued:1,maxWorkers:3},health:{}},
 overview:{person:[],problems:[{kind:'runtime-error',name:'worker',detail:'<img src=x onerror="window.__executed=1"> [outside](javascript:alert(1))'}],
  executor:{running:2,queued:1,maxWorkers:3,idle:1},flow:{received:12,filtered:2,triggers:10,judged:5,accepted:1,evaluating:0,dropped:0},policyVersion:'fixture-policy'},
 settings,models:{default:{orchestrator:{provider:'native',model:'chief-default'},worker:{provider:'native',model:'staff-default'},probed:false,exhaustive:false},
  groups:[{id:'native',name:'Native fixture',models:[{id:'chief-default',name:'Chief default'},{id:'staff-default',name:'Staff default'}]}]},
 tickets:{items:[],total:0,next_offset:null},'policy/history':{items:[],total:0},sources:[]};
const html=`<!doctype html><html lang="zh-CN" data-skin="white_minimal"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><link rel="stylesheet" href="/css/app.css"><link rel="stylesheet" href="/css/skins.css"></head><body><button id="open">打开工作区</button>
<script type="module">
import{mountSuperAgentPanel}from'/panel/host.js';
const data=${JSON.stringify(replies).replaceAll('<','\\u003c')};
const state=window.fixture={calls:[],replies:data,overrides:{},pending:[],hold:false,wrongScope:false,fail:false};
const binding={project:'selected-directory',id:'workspace-demo',scope:'authority-1'};
window.mountPanel=(scope=binding.scope)=>{
 window.panel?.dispose();window.panel=mountSuperAgentPanel({binding:{...binding,scope},language:'zh',request:async request=>{
  state.calls.push(structuredClone(request));
  if(state.hold)await new Promise(resolve=>state.pending.push(resolve));
  if(state.fail)throw Error('synthetic carrier failed');
  const key=request.path.split('?')[0],override=state.overrides[request.method+' '+key];
  const response=override??(request.method==='GET'&&Object.hasOwn(state.replies,key)?{status:200,body:JSON.stringify(state.replies[key])}:{status:404,body:'{"error":"fixture has no such response"}'});
  return{workspaceId:request.workspaceId,workspaceBinding:state.wrongScope?'other-authority':request.workspaceBinding,...response};
 }});return true;
};
document.getElementById('open').onclick=()=>window.mountPanel();
window.release=()=>{state.hold=false;for(const resolve of state.pending.splice(0))resolve();};
</script></body></html>`;
const report={schema:1,evidence,provenance:'Synthetic upstream-shaped replies; actual production bundle/React App/MessageChannel in Chromium. No native service, physical device or persistence claim.',
 manifest,process:{runner:process.pid},cases:[],traces:[],screenshots:[]};
let nativeViews;
if(args.includes('--view-exchanges')){
 const directory=path.resolve(option('--view-exchanges'));nativeViews={};report.viewExchanges={directory,provenance:'Actual Kotlin RuntimeApiViews over isolated SQLite, compared with fixed upstream Store; not Desktop assembly',files:[]};
 for(const[name,index]of Object.entries({overview:36,settings:37,sources:32})){
  const filename='view-'+index+'.json',bytes=await fs.readFile(path.join(directory,filename)),exchange=JSON.parse(bytes);
  assert.equal(exchange.difference,null,filename);assert.deepEqual(exchange.actual,exchange.expected,filename);
  nativeViews[name]=exchange.actual;report.viewExchanges.files.push({name,filename,sha256:hash(bytes)});await fs.writeFile(path.join(evidence,filename),bytes);
 }
}
const machine=await readDocumentedMachine(path.join(root,'docs/plugin/standard/tasks/superagent-panel-host.md'),{section:'通道观察状态',labels:{PH01:'原请求进入通道',PH02:'当前身份原响应',PH03:'拒绝过期身份回复',PH04:'拒绝非法方法或路径',PH05:'宿主调用失败',PH06:'关闭空闲通道',PH07:'关闭取消等待'}});
function trace(...events){machine.machine.verifyTrace(events);report.traces.push(events);}
const server=http.createServer(async(req,res)=>{try{
 const pathname=new URL(req.url,'http://localhost').pathname;
 if(pathname==='/'){res.setHeader('Content-Type','text/html');res.end(html);return;}
 if(pathname==='/css/app.css'){res.setHeader('Content-Type','text/css');res.end(await fs.readFile(path.join(root,'plugin/standard/ui/resources/css/app.css')));return;}
 if(Object.hasOwn(skinFiles,pathname.slice(1))){res.setHeader('Content-Type',pathname.endsWith('.css')?'text/css':pathname.endsWith('.woff2')?'font/woff2':'application/octet-stream');res.end(skinFiles[pathname.slice(1)]);return;}
 if(!pathname.startsWith('/panel/'))return res.writeHead(404).end();
 const filename=path.resolve(assets,pathname.slice(7));if(!filename.startsWith(assets+path.sep))return res.writeHead(403).end();
 const types={'.js':'text/javascript','.html':'text/html','.css':'text/css','.json':'application/json'};
 res.setHeader('Content-Type',types[path.extname(filename)]??'text/plain');res.end(await fs.readFile(filename));
}catch{res.writeHead(404).end();}});
await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
const origin='http://127.0.0.1:'+server.address().port;report.process.port=server.address().port;
let browser;
const errors=[];
async function start(width=1440,views){const page=await browser.newPage();page.on('pageerror',error=>errors.push(error.message));
 await page.setViewport({width,height:900});await page.goto(origin);if(views)await page.evaluate(values=>Object.assign(fixture.replies,values),views);await page.click('#open');
 await page.waitForSelector('iframe');const frame=await(await page.$('iframe')).contentFrame();
 await frame.waitForSelector('.dt-title');await frame.waitForSelector('.dt-stats');
 return{page,frame};}
async function clickText(frame,selector,text){await frame.$$eval(selector,(nodes,text)=>{const node=nodes.find(node=>node.textContent.trim()===text);if(!node)throw Error('Missing button '+text);node.click();},text);}
async function execution(frame){await frame.click('#dt-tab-settings');await clickText(frame,'.dt-settings-link','执行');await frame.waitForSelector('input[type=number]');}
async function input(frame,selector,text){await frame.click(selector,{clickCount:3});await frame.type(selector,text);}
async function screenshot(page,name){const filename=path.join(evidence,name+'.png');await page.screenshot({path:filename,fullPage:true});report.screenshots.push(filename);}
async function test(name,work){try{await work();report.cases.push({name,passed:true});}catch(error){report.cases.push({name,passed:false,error:error.stack});throw error;}}
try{
 browser=await puppeteer.launch({executablePath:process.env.CHROME_PATH??'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe',headless:true});report.process.browser=browser.process()?.pid;
 for(const width of[390,1440])await test('original-app-load-'+width,async()=>{const{page,frame}=await start(width);
  assert.equal(await frame.$$eval('img',nodes=>nodes.length),0);assert.equal(await frame.evaluate(()=>window.__executed),undefined);
  assert.match(await frame.$eval('body',node=>node.textContent),/<img src=x onerror/);
  const calls=await page.evaluate(()=>fixture.calls);assert(calls.length>=2);assert(calls.every(call=>call.method==='GET'&&call.project==='selected-directory'&&call.workspaceId==='workspace-demo'&&call.workspaceBinding==='authority-1'));
  assert.equal(await frame.evaluate(()=>document.documentElement.scrollWidth<=innerWidth),true);
  await screenshot(page,'overview-'+width);await execution(frame);await frame.waitForFunction(()=>document.body.textContent.includes('staff-default'));
  await screenshot(page,'execution-'+width);assert.equal(await frame.evaluate(()=>document.documentElement.scrollWidth<=innerWidth),true);
  const style=await frame.$eval('.dt-textarea',node=>{const s=getComputedStyle(node);return{border:s.borderTopWidth,radius:s.borderTopLeftRadius,image:s.backgroundImage};});
  assert.deepEqual(style,{border:'1px',radius:'6px',image:'none'});await page.close();
 });
 trace({event:'PH01',state:'Pending'},{event:'PH02',state:'Returned'});
 for(const width of[390,1440])await test('active-skins-controls-'+width,async()=>{const{page,frame}=await start(width);await execution(frame);
  for(const skin of skins){await page.evaluate(id=>document.documentElement.dataset.skin=id,skin.id);await frame.evaluate(()=>new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve))));
   const expected=await page.evaluate(()=>{const s=getComputedStyle(document.documentElement);return{ink:s.getPropertyValue('--field-ink').trim(),surface:s.getPropertyValue('--field-surface').trim(),focus:s.getPropertyValue('--field-focus').trim()};});
   await frame.focus('.dt-textarea');await page.keyboard.press('Tab');await page.keyboard.down('Shift');await page.keyboard.press('Tab');await page.keyboard.up('Shift');
   const actual=await frame.$eval('.dt-textarea',node=>{const s=getComputedStyle(node);return{border:s.borderTopWidth,radius:s.borderTopLeftRadius,image:s.backgroundImage,outline:s.outlineWidth,offset:s.outlineOffset,focus:node.matches(':focus-visible'),ink:document.documentElement.style.getPropertyValue('--panel-field-ink'),surface:document.documentElement.style.getPropertyValue('--panel-field-surface')};});
   assert.deepEqual(actual,{border:'1px',radius:'6px',image:'none',outline:'2px',offset:'-2px',focus:true,ink:expected.ink,surface:expected.surface},skin.id);
   assert.equal(await frame.evaluate(()=>document.documentElement.scrollWidth<=innerWidth),true,skin.id);
   await screenshot(page,'skin-'+skin.id+'-'+width);
  }await page.close();});
 await test('original-409-rebase-direct-retry',async()=>{const{page,frame}=await start();await execution(frame);await input(frame,'input[type=number]','5');
  await page.evaluate(()=>{fixture.replies.settings.blocks.executor.revision=2;fixture.replies.settings.blocks.executor.value.prepare='remote preparation';fixture.overrides['PUT settings/executor']={status:409,body:'{"error":"Settings changed"}'};});
  await frame.click('.dt-savebar button[type=submit]');await page.waitForFunction(()=>fixture.calls.some(call=>call.method==='PUT'));await frame.waitForFunction(()=>document.querySelector('.dt-textarea')?.value==='remote preparation');
  assert.equal(await frame.$eval('input[type=number]',node=>node.value),'5');assert.equal(await frame.$eval('.dt-savebar button[type=submit]',node=>node.disabled),false);
  await page.evaluate(()=>{fixture.replies.settings.blocks.executor.revision=3;fixture.replies.settings.blocks.executor.value.maxWorkers=5;fixture.overrides['PUT settings/executor']={status:200,body:'{"revision":3,"restarting":false}'};});
  await frame.click('.dt-savebar button[type=submit]');await frame.waitForFunction(()=>!document.querySelector('.dt-savebar'));
  const calls=await page.evaluate(()=>fixture.calls.filter(call=>call.method==='PUT'));assert.equal(calls.length,2);
  assert.equal(JSON.parse(calls[0].body).revision,1);assert.deepEqual(JSON.parse(calls[1].body),{revision:2,value:{model:null,maxWorkers:5,directory:'',prepare:'remote preparation',blockedCommands:[]}});
  await screenshot(page,'conflict-retried');await page.close();
 });
 await test('both-role-defaults-keep-original-model-suggestions',async()=>{const{page,frame}=await start();await execution(frame);
  await frame.waitForFunction(()=>document.body.textContent.includes('staff-default'));await clickText(frame,'.dt-settings-link','评估');
  await frame.waitForFunction(()=>document.body.textContent.includes('chief-default'));
  await input(frame,'input[list="dt-eval-model-providers"]','native');
  assert.deepEqual(await frame.$$eval('#dt-eval-model-models option',nodes=>nodes.map(node=>node.value)),['chief-default','staff-default']);
  assert(!(await page.evaluate(()=>fixture.calls)).some(call=>call.method!=='GET'));await page.close();});
 await test('save-error-keeps-input-and-uses-actual-disabled-fieldset',async()=>{const{page,frame}=await start();await execution(frame);await input(frame,'input[type=number]','6');
  await page.evaluate(()=>{fixture.hold=true;fixture.overrides['PUT settings/executor']={status:500,body:'{"error":"synthetic post-commit failure"}'};});
  await frame.click('.dt-savebar button[type=submit]');await page.waitForFunction(()=>fixture.pending.length>0);
  assert.equal(await frame.$eval('input[type=number]',node=>node.matches(':disabled')),true);
  await page.evaluate(()=>release());await frame.waitForFunction(()=>document.querySelector('.dt-savebar [role=alert]')?.textContent.includes('post-commit failure'));
  assert.equal(await frame.$eval('input[type=number]',node=>node.value),'6');assert.equal(await frame.$eval('input[type=number]',node=>node.matches(':disabled')),false);
  assert.equal(await frame.$eval('.dt-savebar button[type=submit]',node=>node.disabled),false);await screenshot(page,'save-failed-keeps-input');await page.close();});
 await test('explicit-missing-session-capability',async()=>{const{page,frame}=await start();await clickText(frame,'button','打开主 Session');
  await frame.waitForFunction(()=>document.querySelector('.dt-toast')?.textContent.includes('尚未提供'));await screenshot(page,'session-unavailable');await page.close();});
 await test('standard-http-status-and-query-preserved',async()=>{const{page,frame}=await start();await page.evaluate(()=>{fixture.overrides['POST setup/check']={status:409,body:'{"code":"settingsChanged","values":{}}'};fixture.overrides['GET search']={status:404,body:''};});
  const result=await frame.evaluate(async()=>{const body='{"value":"原文 😀"}',a=await fetch('/orchestrator/api/setup/check',{method:'POST',body}),b=await fetch('/orchestrator/api/search?q=%E4%B8%AD%20%2B%2F');return{status:a.status,body:await a.text(),emptyStatus:b.status,empty:await b.text()};});
  assert.deepEqual(result,{status:409,body:'{"code":"settingsChanged","values":{}}',emptyStatus:404,empty:''});
  const calls=await page.evaluate(()=>fixture.calls);assert(calls.some(call=>call.path==='search?q=%E4%B8%AD%20%2B%2F'));assert(calls.some(call=>call.body==='{"value":"原文 😀"}'));await page.close();
 });
 await test('reject-invalid-request',async()=>{const{page,frame}=await start();const before=await page.evaluate(()=>fixture.calls.length);
  const result=await frame.evaluate(async()=>{try{await fetch('/orchestrator/api/setup/check');return'accepted';}catch(error){return error.message;}});
  assert.match(result,/Unsupported/);assert.equal(await page.evaluate(()=>fixture.calls.length),before);trace({event:'PH04',state:'Refused'});await page.close();});
 for(const[flag,event]of[['wrongScope','PH03'],['fail','PH05']])await test('reject-'+flag,async()=>{const{page,frame}=await start();await page.evaluate(flag=>fixture[flag]=true,flag);
  const result=await frame.evaluate(async()=>{try{await fetch('/orchestrator/api/state');return'accepted';}catch(error){return error.message;}});
  assert.notEqual(result,'accepted');trace({event:'PH01',state:'Pending'},{event,state:'Refused'});await page.close();});
 await test('close-cancels-pending-and-new-scope-isolated',async()=>{const{page,frame}=await start();await page.evaluate(()=>fixture.hold=true);
  await frame.evaluate(()=>{window.pendingOutcome=fetch('/orchestrator/api/state').then(()=> 'accepted',error=>error.message);});
  await page.waitForFunction(()=>fixture.pending.length>0);await frame.evaluate(()=>window.dispatchEvent(new PageTransitionEvent('pagehide')));
  assert.match(await frame.evaluate(()=>window.pendingOutcome),/closed/);trace({event:'PH01',state:'Pending'},{event:'PH07',state:'Closed'});
  await page.evaluate(()=>{release();mountPanel('authority-2');});const newer=await(await page.$('iframe')).contentFrame();await newer.waitForSelector('.dt-title');
  assert.equal(await newer.evaluate(()=>document.documentElement.dataset.panelHost),'bound');assert.equal(await page.evaluate(()=>panel.scope.workspaceBinding),'authority-2');await page.close();});
 await test('close-idle-dialog',async()=>{const{page}=await start();await page.click('.superagent-panel-title button');assert.equal(await page.$('iframe'),null);trace({event:'PH06',state:'Closed'});await page.close();});
 if(nativeViews)for(const width of[390,1440])await test('actual-kotlin-view-replay-'+width,async()=>{
  const{page,frame}=await start(width,nativeViews);assert.match(await frame.$eval('body',node=>node.textContent),/Fix needle/);
  await screenshot(page,'kotlin-overview-'+width);await frame.click('#dt-tab-settings');await frame.waitForFunction(()=>document.body.textContent.includes('聊天'));
  await screenshot(page,'kotlin-sources-'+width);await execution(frame);
  assert.equal(await frame.$eval('.dt-textarea',node=>node.value),nativeViews.settings.blocks.executor.value.prepare);
  assert.equal(await frame.$eval('input[pattern]',node=>node.value),nativeViews.settings.blocks.executor.value.directory);
  assert((await page.evaluate(()=>fixture.calls)).every(call=>call.method==='GET'));
  await screenshot(page,'kotlin-execution-'+width);await page.close();
 });
 machine.machine.verifyCoverage(report.traces);
 assert.throws(()=>machine.machine.verifyTrace([{event:'PH01',state:'Pending'},{event:'PH03',state:'Returned'}]),/PH03/);
 assert.throws(()=>machine.machine.verifyCoverage(report.traces.filter(trace=>!trace.some(step=>step.event==='PH07'))),/PH07/);
 report.negativeControls=['tampered PH03 result rejected','missing PH07 rejected'];assert.deepEqual(errors,[]);report.passed=true;
}catch(error){report.passed=false;report.error=error.stack;process.exitCode=1;}
finally{if(browser)await browser.close();await new Promise(resolve=>server.close(resolve));report.process.closed=true;report.errors=errors;await fs.writeFile(path.join(evidence,'report.json'),JSON.stringify(report,null,2));console.log(JSON.stringify({evidence,passed:report.passed,cases:report.cases},null,2));}
