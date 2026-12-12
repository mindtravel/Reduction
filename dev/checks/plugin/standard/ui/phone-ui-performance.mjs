import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import http from 'node:http';
import os from 'node:os';
import path from 'node:path';
import {createHash} from 'node:crypto';
import {pathToFileURL,fileURLToPath} from 'node:url';
import puppeteer from 'puppeteer-core';
import {repositoryRoot} from '../../../support/repository.cjs';
import {collectWebAssets} from '../../../../build/assemble-web-assets.mjs';
import {skinAssets} from '../../../../build/build-skins.mjs';
import {documentCatalog} from '../../../../build/build-document-catalog.mjs';

if(!process.argv.includes('--legacy-measure')) {
  const forwarded=process.argv.slice(2).filter(value=>value!=='--gate');
  const legacy=['--focused','--profile','--datasets','--current-only','--tag','--reference-label'];
  if(forwarded.some(value=>legacy.includes(value)))throw Error('Legacy probe flags require explicit --legacy-measure; default invocation enforces all P1–P12 budgets.');
  const {spawn}=await import('node:child_process');
  const executable=fileURLToPath(new URL('../../../integration/performance-contracts.mjs',import.meta.url));
  const exitCode=await new Promise((resolve,reject)=>{
    const child=spawn(process.execPath,[executable,...forwarded],{cwd:repositoryRoot(import.meta.url),env:process.env,stdio:'inherit'});
    const interrupt=()=>child.kill('SIGINT'),terminate=()=>child.kill('SIGTERM');process.once('SIGINT',interrupt);process.once('SIGTERM',terminate);
    child.once('error',reject);child.once('close',code=>{process.removeListener('SIGINT',interrupt);process.removeListener('SIGTERM',terminate);resolve(code??1);});
  });
  process.exitCode=exitCode;
} else {
const root=repositoryRoot(import.meta.url);
const args=process.argv.slice(2);
const option=(name,fallback)=>{const i=args.indexOf(name);return i<0?fallback:args[i+1];};
const output=path.resolve(option('--output',path.join(os.tmpdir(),'reduction-phone-ui-performance')));
const referenceOption=option('--reference',null);
if(!referenceOption)throw new Error('Supply --reference with the frozen comparison asset directory');
const reference=path.resolve(referenceOption);
const samples=Number(option('--samples','2'));
const rates=option('--cpu','4').split(',').map(Number);
const tag=option('--tag','baseline');
const focused=args.includes('--focused');
const profiling=args.includes('--profile');
const selectedDatasets=option('--datasets','short20,long100').split(',');
const typingText='synthetic typing 0123456789abcdef';
const hash=bytes=>createHash('sha256').update(bytes).digest('hex');
await fs.mkdir(output,{recursive:true});
const collected=await collectWebAssets({root});
const current=new Map(collected.assets);
for(const [name,value] of Object.entries({...skinAssets(undefined,'release'),...documentCatalog()}))current.set(name,Buffer.from(value));
const currentDirectory=path.join(output,'current-assets');
await fs.mkdir(currentDirectory,{recursive:true});
await fs.writeFile(path.join(output,'package.json'),'{"type":"module"}\n');
for(const [name,bytes] of current){const target=path.join(currentDirectory,name);await fs.mkdir(path.dirname(target),{recursive:true});await fs.writeFile(target,bytes);}
async function loadTree(directory){
 const rows=new Map();
 async function visit(folder,prefix=''){for(const entry of await fs.readdir(folder,{withFileTypes:true})){
  const name=prefix?prefix+'/'+entry.name:entry.name;
  if(entry.isDirectory())await visit(path.join(folder,entry.name),name);else if(entry.isFile())rows.set(name,await fs.readFile(path.join(folder,entry.name)));
 }}
 await visit(directory);return rows;
}
const old=await loadTree(reference);
const supportedDiagnostics=[old,current].every(map=>map.get('js/core/host-payload.js').includes(Buffer.from('contentDigest')));
async function variant(name,map,directory){
 const settings=structuredClone((await import(pathToFileURL(path.join(directory,'js/core/settings-template.js')))).DEFAULT_SETTINGS);
 settings.apiKey='synthetic-perf-key';settings.autoSpeak=false;settings.wakeWordEnabled=false;settings.pcHost='';settings.pcUser='';
 if(settings.roleModels?.assistant?.deepseek){settings.roleModels.assistant.plugin='deepseek';settings.roleModels.assistant.deepseek.key='synthetic-perf-key';}
 const returnTypes=Object.fromEntries([...map.get('js/core/bridge-contract.js').toString().matchAll(/^\s*(\w+):\s*\['([^']+)'/gm)].map(match=>[match[1],match[2]]));
 const hashes=Object.fromEntries([...map].sort(([a],[b])=>a.localeCompare(b)).map(([name,bytes])=>[name,hash(bytes)]));
 return {name,map,settings,returnTypes,hashes,assetTreeSha256:hash(JSON.stringify(hashes))};
}
const variants=[];
if(!args.includes('--current-only'))variants.push(await variant(option('--reference-label','published-151'),old,reference));
variants.push(await variant('current-'+tag,current,currentDirectory));
const sourceHashes={};
for(const name of collected.inputs)sourceHashes[name]=hash(await fs.readFile(path.join(root,name)));
const referenceMetadata=JSON.parse(await fs.readFile(path.join(reference,'../metadata.json'),'utf8'));
const mime={'.html':'text/html; charset=utf-8','.js':'text/javascript','.mjs':'text/javascript','.css':'text/css','.json':'application/json','.svg':'image/svg+xml','.png':'image/png','.woff2':'font/woff2','.woff':'font/woff','.wasm':'application/wasm'};
for(const value of variants){
 value.server=http.createServer((request,response)=>{
  const key=decodeURIComponent(new URL(request.url,'http://fixture').pathname).replace(/^\//,'')||'index.html';
  if(request.method!=='GET'){response.writeHead(405).end();return;}
  if(key==='favicon.ico'){response.writeHead(204).end();return;}
  const bytes=value.map.get(key);
  if(!bytes){response.writeHead(404).end();return;}
  response.writeHead(200,{'Content-Type':mime[path.extname(key)]||'application/octet-stream','Cache-Control':'no-store'}).end(bytes);
 });
 await new Promise(resolve=>value.server.listen(0,'127.0.0.1',resolve));
 value.origin='http://127.0.0.1:'+value.server.address().port;
}
function assistantText(index,chars){
 const paragraph='这是一段可重复的合成回答，用于测量真实前端的文字布局、段落与阅读交互。所有内容均为测试数据，不对应任何用户资料。 ';
 return ('## 合成回答 '+index+'\n\n'+paragraph.repeat(Math.ceil(chars/paragraph.length))).slice(0,chars)+
  '\n\n| 项目 | 数值 | 说明 |\n|---|---:|---|\n| A | 10 | 合成 |\n| B | 20 | 数据 |\n\n~~~js\nconst synthetic = '+index+';\nconsole.log(synthetic);\n~~~\n\nEND-'+index;
}
function message(index,role,content){
 const row={id:'synthetic-'+index,at:index+1,role,content};
 if(supportedDiagnostics&&role==='assistant')row.diagnostic={conversationId:'synthetic-conversation',originMessageId:'origin-'+index,contentDigest:hash(content)};
 return row;
}
function history(count,chars){return Array.from({length:count},(_,i)=>message(i,i%2?'assistant':'user',i%2?assistantText(i,chars):'合成问题 '+i+'，请整理测试数据。'));}
function installHost({settings,historyJson,returnTypes}){
 const setupStart=performance.now();
 const perf=window.uiPerf={bridge:[],longTasks:[],longFrames:[],frames:[],events:[],marks:[],historyJson,doneHistory:historyJson,nextHistory:historyJson,callbackTimes:[],typing:false};
 perf.snapshot=(name,start,syncMs,post={})=>({name,start,end:performance.now(),syncMs,post,
  bridge:perf.bridge,longTasks:perf.longTasks,longFrames:perf.longFrames,frames:perf.frames,events:perf.events});
 const succeeds=name=>returnTypes[name]==='void'?undefined:true;
 const emptyActivity=JSON.stringify({total:0,kinds:[],workflows:[],runs:[],backlog:{
  counts:Object.fromEntries(['待执行','执行中','受阻','待返工','待验收','已验收','已取消'].map(name=>[name,0])),
  open:Object.fromEntries(['待执行','执行中','受阻','待返工','待验收'].map(name=>[name,[]])),attempts:0,unclassifiedLegacyParents:[]}});
 const host={
  loadSettings:()=>JSON.stringify(settings),loadHistory:()=>perf.historyJson,listCards:()=>'[]',
  agentActivity:()=>emptyActivity,voiceState:()=>'{"state":"IDLE"}',
  hasMicPermission:()=>true,requestMicPermission:()=>{},
  pcConnected:()=>false,pcState:()=>'disconnected',pcLibraryState:()=>'waiting',pcLibraryStatus:()=>'{"state":"waiting"}',
  pcConnectionStatus:()=>'{"state":"disconnected","transport":"ssh","sshConnected":false,"generation":1,"checkedAt":null,"validForMs":0}',
  installedModelProviders:()=>'[]',getAppInfo:()=>'Synthetic performance host',
  updateState:()=>'idle',updateVersion:()=>'',chatPageState:()=>succeeds('chatPageState'),
  acknowledgeChatRender:()=>succeeds('acknowledgeChatRender'),recordChatDraft:()=>succeeds('recordChatDraft'),
  submitText:()=>false,setWakeWordEnabled:()=>true,
  taskRead(id,operation){setTimeout(()=>window.Native.onTaskRead(id,JSON.stringify({value:operation.includes('list')?[]:{}})),0);}
 };
 window.Android=Object.fromEntries(Object.entries(host).map(([name,fn])=>[name,(...args)=>{
  const at=performance.now();const result=fn(...args);
  perf.bridge.push({at,name,duration:performance.now()-at,argChars:args.reduce((sum,value)=>sum+(typeof value==='string'?value.length:0),0),resultChars:typeof result==='string'?result.length:0});
  return result;
 }]));
 if(PerformanceObserver.supportedEntryTypes.includes('longtask'))new PerformanceObserver(list=>{
  for(const entry of list.getEntries())perf.longTasks.push({at:entry.startTime,duration:entry.duration,name:entry.name});
 }).observe({type:'longtask',buffered:true});
 if(PerformanceObserver.supportedEntryTypes.includes('long-animation-frame'))new PerformanceObserver(list=>{
  for(const entry of list.getEntries())perf.longFrames.push({at:entry.startTime,duration:entry.duration,blockingDuration:entry.blockingDuration,
   scripts:entry.scripts.map(script=>({duration:script.duration,forcedStyleAndLayoutDuration:script.forcedStyleAndLayoutDuration,
    sourceURL:script.sourceURL,sourceFunctionName:script.sourceFunctionName,invoker:script.invoker}))});
 }).observe({type:'long-animation-frame',buffered:true});
 if(PerformanceObserver.supportedEntryTypes.includes('event'))new PerformanceObserver(list=>{
  for(const entry of list.getEntries())perf.events.push({at:entry.startTime,duration:entry.duration,name:entry.name,processingStart:entry.processingStart,processingEnd:entry.processingEnd,interactionId:entry.interactionId});
 }).observe({type:'event',buffered:true,durationThreshold:16});
 let last=0;
 const frame=now=>{if(last)perf.frames.push({at:now,duration:now-last});last=now;requestAnimationFrame(frame);};
 requestAnimationFrame(frame);
 perf.setupMs=performance.now()-setupStart;
}
const percentile=(values,p)=>{if(!values.length)return 0;const sorted=[...values].sort((a,b)=>a-b);return sorted[Math.max(0,Math.ceil(sorted.length*p)-1)];};
function phaseSummary(raw){
 const overlaps=row=>row.at<raw.end&&row.at+row.duration>=raw.start;
 const bridge=raw.bridge.filter(overlaps),longTasks=raw.longTasks.filter(overlaps),longFrames=raw.longFrames.filter(overlaps);
 const gaps=raw.frames.filter(row=>row.at>=raw.start&&row.at<=raw.end).map(row=>row.duration);
 const calls={};for(const row of bridge){const item=calls[row.name]??={count:0,totalStubMs:0,argChars:0,resultChars:0};item.count++;item.totalStubMs+=row.duration;item.argChars+=row.argChars;item.resultChars+=row.resultChars;}
 return {name:raw.name,start:raw.start,end:raw.end,syncMs:raw.syncMs,elapsedMs:raw.end-raw.start,
  frameGaps:{count:gaps.length,p50:percentile(gaps,.5),p95:percentile(gaps,.95),max:Math.max(0,...gaps)},
  frameIntervals:raw.frames.filter(row=>row.at>=raw.start&&row.at<=raw.end),
  longTasks,longFrames,bridge:calls,events:raw.events.filter(overlaps),post:raw.post};
}
async function phase(page,session,name,action){
 const before=Object.fromEntries((await session.send('Performance.getMetrics')).metrics.map(row=>[row.name,row.value]));
 const raw=await page.evaluate(async({name,action})=>{
  const f=window.uiPerf,oldNodes=[...document.querySelector('#messages').children];
  const old=new Map(f.state.messages.filter(message=>message.id).map(message=>[message.id,{value:JSON.stringify(message),node:oldNodes[f.state.messages.indexOf(message)]}]));
  const start=performance.now();
  if(action==='history')window.Native.onHistoryChanged();
  if(action==='append'){f.historyJson=f.nextHistory;window.Native.onHistoryChanged();}
  if(action==='library')window.Native.onPcLibraryState();
  const syncMs=performance.now()-start;
  await new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve)));
  await new Promise(resolve=>setTimeout(resolve,100));
  const post={rows:document.querySelectorAll('#messages .msg-row').length,lastText:document.querySelector('#messages .msg-row:last-child')?.textContent.slice(-100),
   messageCount:f.state?.messages.length,input:document.getElementById('textInput').value};
  const eligible=f.state.messages.map((message,index)=>({message,index,previous:old.get(message.id)})).filter(row=>row.previous?.value===JSON.stringify(row.message));
  post.unchangedRows=eligible.length;
  post.retainedRows=eligible.filter(row=>row.previous.node===document.querySelector('#messages').children[row.index]).length;
  return {name,start,end:performance.now(),syncMs,post,bridge:f.bridge,longTasks:f.longTasks,longFrames:f.longFrames,frames:f.frames,events:f.events};
 },{name,action});
 const after=Object.fromEntries((await session.send('Performance.getMetrics')).metrics.map(row=>[row.name,row.value]));
 const result=phaseSummary(raw);
 result.cdpDelta=Object.fromEntries(['TaskDuration','ScriptDuration','LayoutDuration','RecalcStyleDuration','LayoutCount','RecalcStyleCount','Nodes','JSHeapUsedSize'].map(key=>[key,(after[key]??0)-(before[key]??0)]));
 return result;
}
const report={schema:1,mode:'legacy-measurement-only-not-a-P1-P12-verdict',tag,root,driverSha256:hash(await fs.readFile(fileURLToPath(import.meta.url))),reference:referenceMetadata,sourceInputHashes:sourceHashes,
 environment:{node:process.version,platform:process.platform,osRelease:os.release(),cpu:os.cpus()[0]?.model,logicalCpus:os.cpus().length,totalMemory:os.totalmem()},
 methods:{viewport:{width:390,height:844,deviceScaleFactor:1,isMobile:true,hasTouch:true},cpuRates:rates,samplesPerCell:samples,
  datasets:[{id:'short20',messages:20,assistantChars:600},{id:'long100',messages:100,assistantChars:2400}].filter(row=>selectedDatasets.includes(row.id)),
   focused,profiling,currentOnly:args.includes('--current-only'),quantiles:'nearest rank',startup:'Fresh isolated browser context, cache disabled, shared browser process',
  bridge:'Synchronous synthetic callbacks with no injected delay; native blocking is not represented.',
  input:{text:typingText,codeUnits:typingText.length,intervalMs:20},stream:{chunkCodeUnits:64,intervalMs:25,assistantBodyCodeUnits:10100,exactChunkCount:'Recorded in each stream phase'},
  timing:'Explicit legacy measurement only; use the default command for complete P1–P12 assertions.',
  limitations:['This probe does not execute on the HONOR handset','User triggering action is unknown','Desktop Chromium with synthetic Android UA and CPU throttling is not a device acceptance result','Bundled 151 assets may differ from unobserved on-device cached assets']},
 variants:variants.map(({name,hashes,assetTreeSha256})=>({name,hashes,assetTreeSha256})),runs:[],errors:[],externalRequests:[]};
let browser;
try{
 browser=await puppeteer.launch({executablePath:process.env.CHROME_PATH||'/usr/bin/google-chrome',headless:true,args:['--disable-dev-shm-usage']});
 report.browser=await browser.version();
 const chromeVersion=report.browser.split('/').at(-1);
 report.userAgent='Mozilla/5.0 (Linux; Android 13; SyntheticPerf) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/'+chromeVersion+' Mobile Safari/537.36';
 for(const rate of rates)for(const data of report.methods.datasets)for(let sample=0;sample<samples;sample++){
  const order=sample%2?[...variants].reverse():variants;
  for(const value of order){
   const context=await browser.createBrowserContext(),page=await context.newPage(),session=await page.createCDPSession();
   const run={variant:value.name,dataset:data.id,rate,sample,phases:[],errors:[],external:[]};
   report.runs.push(run);
   try{
    const seed=history(data.messages,data.assistantChars);
    run.history={messages:seed.length,jsonChars:JSON.stringify(seed).length,utf8Bytes:Buffer.byteLength(JSON.stringify(seed)),diagnosticMessages:seed.filter(row=>row.diagnostic).length};
    await page.setViewport(report.methods.viewport);await page.setUserAgent(report.userAgent);
    await session.send('Emulation.setCPUThrottlingRate',{rate});
    await session.send('Performance.enable');
    await page.setCacheEnabled(false);
    page.on('pageerror',error=>run.errors.push(String(error)));
    page.on('response',response=>{if(response.status()>=400)run.errors.push(response.status()+' '+new URL(response.url()).pathname);});
    await page.setRequestInterception(true);
    page.on('request',request=>{const url=new URL(request.url());const allowed=url.origin===value.origin||['data:','blob:','about:'].includes(url.protocol);
     if(!allowed)run.external.push(url.origin+url.pathname);
     (allowed?request.continue():request.abort()).catch(()=>{});
    });
    await page.evaluateOnNewDocument(installHost,{settings:value.settings,historyJson:JSON.stringify(seed),returnTypes:value.returnTypes});
    await page.goto(value.origin+'/?capture=1&skin=white',{waitUntil:'load'});
    await page.waitForFunction(()=>window.Native&&document.querySelector('#messages .msg-row'));
    await page.evaluate(async()=>{const {state}=await import('/js/core/state.js');window.uiPerf.state=state;await new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve)));});
    const startup=await page.evaluate(()=>window.uiPerf.snapshot('startup',0,null,{rows:document.querySelectorAll('#messages .msg-row').length,skin:document.documentElement.dataset.skin,setupMs:window.uiPerf.setupMs}));
    run.phases.push(phaseSummary(startup));
    assert.equal(startup.post.rows,data.messages);
    const idleStart=await page.evaluate(()=>performance.now());await new Promise(resolve=>setTimeout(resolve,1200));
    const idle=await page.evaluate(start=>window.uiPerf.snapshot('idle',start,null),idleStart);
    run.phases.push(phaseSummary(idle));
    if(profiling){await session.send('Profiler.enable');await session.send('Profiler.setSamplingInterval',{interval:1000});await session.send('Profiler.start');}
    run.phases.push(await phase(page,session,'history-unchanged','history'));
    if(profiling){
     const {profile}=await session.send('Profiler.stop');
     run.cpuProfile=value.name+'-'+data.id+'-'+rate+'-'+sample+'.cpuprofile';
     await fs.writeFile(path.join(output,run.cpuProfile),JSON.stringify(profile));
     await session.send('Profiler.disable');
    }
    const next=[...seed.slice(1),message(1000,'assistant',assistantText(1000,data.assistantChars)+' SYNC-END')];
    await page.evaluate(raw=>{window.uiPerf.nextHistory=raw;},JSON.stringify(next));
    run.phases.push(await phase(page,session,'history-one-new-message','append'));
    assert(run.phases.at(-1).post.lastText.includes('SYNC-END'));
    run.phases.push(await phase(page,session,'library-state-event','library'));
    if(!focused){
    if(!await page.$eval('#textInput',input=>input.checkVisibility()))await page.click('#micBtn');
    await page.waitForSelector('#textInput',{visible:true});await page.click('#textInput');
    const typingStart=await page.evaluate(()=>performance.now());
    await page.keyboard.type(typingText,{delay:20});
    await page.evaluate(()=>new Promise(resolve=>setTimeout(resolve,120)));
    const typing=await page.evaluate(start=>window.uiPerf.snapshot('typing',start,null,{input:document.getElementById('textInput').value}),typingStart);
    run.phases.push(phaseSummary(typing));assert.equal(typing.post.input,typingText);
    const scrollStart=await page.evaluate(()=>performance.now());
    const box=await page.$eval('#messages',node=>{const r=node.getBoundingClientRect();return {x:r.x+r.width/2,y:r.y+r.height/2};});
    await session.send('Input.synthesizeScrollGesture',{x:box.x,y:box.y,yDistance:500,speed:700,gestureSourceType:'touch',preventFling:true});
    const scroll=await page.evaluate(start=>window.uiPerf.snapshot('scroll',start,null,{top:document.getElementById('messages').scrollTop}),scrollStart);
    run.phases.push(phaseSummary(scroll));
    const full=assistantText(2000,10100)+' STREAM-END';
    await page.evaluate(text=>{window.uiPerf.streamText=text;window.Native.onReplyBegin('synthetic-stream','合成流式问题');},full);
    const streamed=await page.evaluate(async()=>{
     const f=window.uiPerf,start=performance.now(),chunks=[];
     for(let offset=0;offset<f.streamText.length;offset+=64)chunks.push(f.streamText.slice(offset,offset+64));
     for(const chunk of chunks){const at=performance.now();window.Native.onChatToken('synthetic-stream',chunk);f.callbackTimes.push({at,duration:performance.now()-at});await new Promise(resolve=>setTimeout(resolve,25));}
     await new Promise(resolve=>setTimeout(resolve,140));
     return {...f.snapshot('stream',start,null,{chunks:chunks.length,content:f.state.assistantMsg?.content}),callbackTimes:f.callbackTimes};
    });
    run.phases.push(phaseSummary(streamed));assert.equal(streamed.post.content,full);
    run.callbackTimes=streamed.callbackTimes;
    const done=[...next.slice(-98),message(2000,'user','合成流式问题'),message(2001,'assistant',full)];
    await page.evaluate(raw=>{window.uiPerf.historyJson=raw;},JSON.stringify(done));
    const completed=await page.evaluate(async()=>{
     const f=window.uiPerf,oldNodes=[...document.querySelector('#messages').children];
     const old=new Map(f.state.messages.filter(message=>message.id).map(message=>[message.id,{value:JSON.stringify(message),node:oldNodes[f.state.messages.indexOf(message)]}]));
     const start=performance.now();window.Native.onChatDone('synthetic-stream',f.streamText);
     const syncMs=performance.now()-start;await new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve)));await new Promise(resolve=>setTimeout(resolve,120));
     const eligible=f.state.messages.map((message,index)=>({message,index,previous:old.get(message.id)})).filter(row=>row.previous?.value===JSON.stringify(row.message));
     return f.snapshot('stream-completion',start,syncMs,{content:f.state.messages.at(-1).content,rows:document.querySelectorAll('#messages .msg-row').length,
      unchangedRows:eligible.length,retainedRows:eligible.filter(row=>row.previous.node===document.querySelector('#messages').children[row.index]).length});
    });
    run.phases.push(phaseSummary(completed));assert.equal(completed.post.content,full);
    }
    await page.screenshot({path:path.join(output,value.name+'-'+data.id+'-'+rate+'-'+sample+'.png')});
    assert.deepEqual(run.errors,[]);assert.deepEqual(run.external,[]);
    console.log(JSON.stringify({variant:run.variant,dataset:run.dataset,rate,sample,phases:run.phases.map(p=>({name:p.name,syncMs:p.syncMs,frameMax:p.frameGaps.max,longTasks:p.longTasks.length}))}));
   }finally{await context.close();}
   await fs.writeFile(path.join(output,'report.json'),JSON.stringify(report,null,2)+'\n');
  }
 }
 report.status='measured';
}catch(error){report.status='failed';report.error=String(error);throw error;}
finally{
 if(browser)await browser.close();
 for(const value of variants)await new Promise(resolve=>value.server.close(resolve));
 await fs.writeFile(path.join(output,'report.json'),JSON.stringify(report,null,2)+'\n');
}

}
