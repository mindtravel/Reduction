import fs from 'node:fs/promises';
import path from 'node:path';
import os from 'node:os';
import http from 'node:http';
import {createHash} from 'node:crypto';
import {fileURLToPath,pathToFileURL} from 'node:url';
import {spawn} from 'node:child_process';
import puppeteer from 'puppeteer-core';
import {repositoryRoot} from '../../../support/repository.cjs';
import {collectWebAssets} from '../../../../build/assemble-web-assets.mjs';
import {skinAssets} from '../../../../build/build-skins.mjs';
import {documentCatalog} from '../../../../build/build-document-catalog.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';
import {readFrozenReference} from '../../../support/performance/reference.mjs';
import {performanceProbeSource,analyzeTrace} from './performance-probe.mjs';

const root=repositoryRoot(import.meta.url);
const ids=['P1','P2','P3','P4','P5','P6','P9','P10','P11'];
const names={P1:'input-ime-200',P2:'draft-50000-plus-100',P3:'stream-10000',P4:'history-100x2400-unchanged',
  P5:'history-navigation-100',P6:'cards-500-change-1',P9:'settings-one-transaction',P10:'isolated-cold-start',P11:'draft-2000-and-recovery'};
const draftKey='reduction.chatComposer.v2';
const hash=x=>createHash('sha256').update(x).digest('hex');
const utf8=x=>Buffer.byteLength(String(x));
const sleep=ms=>new Promise(resolve=>setTimeout(resolve,ms));
const deadline=async at=>{const left=at-performance.now();if(left>0)await sleep(left);};
const metric=(unit,value,stimulusCount,supported=true,extra={})=>{
  const values=Array.isArray(value)?value:[value],finite=values.length>0&&values.every(v=>typeof v==='number'&&Number.isFinite(v));
  return {unit,observationStatus:supported?(finite?'observed':'missing'):'unsupported',sampleCount:values.length,
    evidence:{probeActive:supported,stimulusCount,...extra},...(Array.isArray(value)?{samples:value}:{observedValue:value})};
};
const checks=(name,passed,actual,expected)=>({name,passed:Boolean(passed),actual,expected});
function fixedText(index,length){
  const header='## History '+index+'\n\n',tail='\nEND_HISTORY_'+index;
  return header+'合成材料。'.repeat(Math.ceil(length/5)).slice(0,length-header.length-tail.length)+tail;
}
function history(diagnostic,count=100,length=2400){
  return Array.from({length:count},(_,index)=>{
    const content=fixedText(index,length),role=index%2?'assistant':'user';
    const row={id:'perf-history-'+index,at:index+1,role,content};
    if(diagnostic&&role==='assistant')row.diagnostic={conversationId:'perf-conversation',originMessageId:'perf-origin-'+index,contentDigest:hash(content)};
    return row;
  });
}
function streamText(){
  const start='## STREAM_HEADING\n\n';
  const finish='\n\n| Item | Value |\n|---|---|\n| Alpha | 42 |\n\n~~~js\nconst marker = "PERF_CODE";\n~~~\n\nEND_STREAM';
  return start+'stream text '.repeat(1000).slice(0,10000-start.length-finish.length)+finish;
}
function workload(id){
  const base={historyMessages:100,historyCharsEach:2400};
  if(id==='P1')return {...base,inputs:200,includesIme:true,intervalMs:20,durationMs:4000};
  if(id==='P2')return {...base,initialChars:50000,inputs:100,intervalMs:20,durationMs:2000,finalUtf8Bytes:utf8('稿'.repeat(50000)+'字'.repeat(100))};
  if(id==='P3')return {...base,chunkChars:64,intervalMs:25,chunks:157,finalChars:10000,appendedCodeUnits:10000,finalUtf8Bytes:utf8(streamText())};
  if(id==='P4')return {...base,messages:100};
  if(id==='P5')return {...base,keys:100,up:50,down:50};
  if(id==='P6')return {...base,cards:500,changed:1};
  if(id==='P9')return {...base,transactions:1};
  if(id==='P10')return {...base,freshContext:true,cacheDisabled:true};
  return {...base,inputs:2000,intervalMs:0,payloadUtf8Bytes:utf8(JSON.stringify({draft:'字'.repeat(2000),selected:null,copies:[]}))};
}
async function prepareVariant(name,map,output,{reuseChurn=false}={}){
  if(!map.has('index.html'))throw Error(name+' assets lack index.html');
  const hashes=Object.fromEntries([...map].sort(([a],[b])=>a.localeCompare(b)).map(([key,bytes])=>[key,hash(bytes)]));
  const served=new Map(map),key='js/features/chat/draft-digest.js',source=map.get(key)?.toString();
  let hashProbe=false;
  if(source){
    const needle='const bytes = new TextEncoder().encode(text);';
    if(source.split(needle).length!==2)throw Error(name+' hash probe does not match exactly one actual hash input');
    served.set(key,Buffer.from(source.replace(needle,needle+'\n  globalThis.__performanceProbe?.recordHash(bytes.byteLength);')));
    hashProbe=true;
  }
  let churnControl=null;
  if(reuseChurn){
    const cardKey='js/features/cards/card-list.js',original=served.get(cardKey)?.toString();
    const entry='export function renderCardList(list, cards, shortcuts, closed, actions) {';
    if(!original||original.split(entry).length!==2)throw Error('Row reuse fault injection target is not unique');
    const injected=original.replace(entry,entry+`
      if(globalThis.__performanceReuseChurnControl){
        const existing=[...list.childNodes];list.replaceChildren();list.append(...existing);
        const rows=new Map(existing.filter(n=>n.classList?.contains('card-row')).map(n=>[n.dataset.name,n]));
        for(const card of cards){const label=rows.get(card.id)?.querySelector('.directory-label');const text=card.label||card.name.split('/').at(-1);if(label&&label.textContent!==text)label.textContent=text;}
        return;
      }
    `);
    served.set(cardKey,Buffer.from(injected));churnControl={path:cardKey,originalSha256:hash(original),servedSha256:hash(injected)};
  }
  const template=map.get('js/core/settings-template.js');
  if(!template)throw Error(name+' assets lack settings template');
  const defaults=(await import('data:text/javascript;base64,'+template.toString('base64'))).DEFAULT_SETTINGS;
  const settings=structuredClone(defaults);
  for(const [key,value] of Object.entries({apiKey:'synthetic-performance-key',autoSpeak:false,wakeWordEnabled:false,pcHost:'',pcUser:''}))
    if(Object.hasOwn(settings,key))settings[key]=value;
  const supportsSharedSettings=/settingsContext\s*:/.test(map.get('js/core/host-payload.js')?.toString()??'');
  if(supportsSharedSettings){const fixture=previewSettings();settings.settingsContext=fixture.settingsContext;settings.modelSettings=fixture.modelSettings;}
  if(settings.roleModels?.assistant?.deepseek)settings.roleModels.assistant.deepseek.key='synthetic-performance-key';
  const returnTypes=Object.fromEntries([...map.get('js/core/bridge-contract.js').toString().matchAll(/^\s*(\w+):\s*\['([^']+)'/gm)].map(m=>[m[1],m[2]]));
  const manifest={name,churnControl,assetTreeSha256:hash(JSON.stringify(hashes)),hashes,hashProbe,
    instrumentedHashAsset:hashProbe?{path:key,originalSha256:hash(map.get(key)),servedSha256:hash(served.get(key)),hook:'Observe already-encoded bytes at the real SHA-256 input; no production source edit'}:null};
  await fs.writeFile(path.join(output,name+'-assets.json'),JSON.stringify(manifest,null,2)+'\n');
  const mime={'.html':'text/html; charset=utf-8','.js':'text/javascript','.mjs':'text/javascript','.css':'text/css','.json':'application/json','.svg':'image/svg+xml','.png':'image/png','.woff':'font/woff','.woff2':'font/woff2','.wasm':'application/wasm'};
  const server=http.createServer((req,res)=>{
    const name=decodeURIComponent(new URL(req.url,'http://fixture').pathname).replace(/^\//,'')||'index.html';
    if(req.method!=='GET'){res.writeHead(405).end();return;}
    if(name==='favicon.ico'){res.writeHead(204).end();return;}
    const body=served.get(name);if(!body){res.writeHead(404).end();return;}
    res.writeHead(200,{'Content-Type':mime[path.extname(name)]??'application/octet-stream','Cache-Control':'no-store'}).end(body);
  });
  await new Promise((resolve,reject)=>server.once('error',reject).listen(0,'127.0.0.1',resolve));
  return {name,reuseChurn,server,origin:'http://127.0.0.1:'+server.address().port,settings,returnTypes,hashProbe,manifest,
    diagnostics:Boolean(map.get('js/core/host-payload.js')?.includes(Buffer.from('contentDigest')))};
}
async function inputReady(page){
  if(!await page.$eval('#textInput',n=>n.checkVisibility()))await page.click('#micBtn');
  await page.waitForSelector('#textInput',{visible:true});await page.click('#textInput');
}
async function putDraft(page,text){
  await page.$eval('#textInput',(node,text)=>{node.value=text;node.dispatchEvent(new InputEvent('input',{bubbles:true,inputType:'insertFromPaste',data:text}));node.setSelectionRange(text.length,text.length);},text);
  await sleep(650);
}
async function readDraft(page){return page.evaluate(key=>localStorage.getItem(key),draftKey);}
async function waitFrames(page){await page.evaluate(()=>new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve))));}
async function collectRun(browser,variant,id,sample,cpu,output){
  const context=await browser.createBrowserContext(),page=await context.newPage(),session=await page.createCDPSession();
  const label=variant.name+'-'+id+'-'+sample,tracePrefix='perf-'+label;
  const run={id,name:names[id],producer:'browser',facet:'browser',variant:variant.name,sample,workload:workload(id),metrics:{},correctness:{checks:[]},status:'collecting'};
  const errors=[];let tracing=false,raw,trace,post={},expected='';
  try{
    await page.setViewport({width:390,height:844,deviceScaleFactor:1,isMobile:true,hasTouch:true});
    const version=(await browser.version()).split('/').at(-1);
    await page.setUserAgent('Mozilla/5.0 (Linux; Android 13; SyntheticPerf) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/'+version+' Mobile Safari/537.36');
    await session.send('Emulation.setCPUThrottlingRate',{rate:cpu});await page.setCacheEnabled(false);
    page.setDefaultTimeout(15000);page.on('pageerror',e=>errors.push(String(e)));
    page.on('response',r=>{if(r.status()>=400&&!r.url().endsWith('/favicon.ico'))errors.push(r.status()+' '+r.url());});
    await page.setRequestInterception(true);
    page.on('request',request=>{const url=new URL(request.url()),allowed=url.origin===variant.origin||['data:','blob:','about:'].includes(url.protocol);if(!allowed)errors.push('External request '+url.origin);(allowed?request.continue():request.abort()).catch(()=>{});});
    const seed=history(variant.diagnostics);
    const cards=id==='P6'?Array.from({length:500},(_,i)=>({id:'perf-card-'+i,name:'性能卡 '+String(i).padStart(4,'0'),purpose:'合成用途',chars:100,updatedAt:i+1,locked:false,prompt:false})):[];
    await page.evaluateOnNewDocument(performanceProbeSource({settings:variant.settings,history:seed,cards,returnTypes:variant.returnTypes,draftKey,tracePrefix,captureContainers:id==='P11',captureInputFrame:id==='P10',online:id!=='P11'}));
    if(id==='P10'){await page.tracing.start({categories:['devtools.timeline','toplevel','blink.user_timing'],screenshots:false});tracing=true;}
    await page.goto(variant.origin+'/?capture=1',{waitUntil:'load'});
    await page.waitForFunction(()=>window.Native&&window.ReductionMarkdown&&document.querySelectorAll('#messages .msg-row').length===100);
    await page.waitForSelector('#splash',{hidden:true});await page.evaluate(()=>window.__performanceProbe.attach());
    if(id!=='P10')await sleep(350);
    if(['P1','P2','P5','P10','P11'].includes(id))await inputReady(page);
    if(id==='P2')await putDraft(page,'稿'.repeat(50000));
    if(id==='P11'){await page.evaluate(()=>{window.__performanceProbe.online=false;});await putDraft(page,'校');await putDraft(page,'');}
    if(id==='P6'){
      await page.evaluate(()=>document.querySelector('[data-page="cards"]')?.click());
      if(!await page.$eval('#cardList',n=>n.checkVisibility())){
        const tab=await page.$('#cardsTab');if(tab)await tab.click();
        else await page.evaluate(async()=>{const ui=await import('/js/ui/ui.js');ui.showPage('cards');});
      }
      await page.waitForFunction(()=>document.querySelectorAll('#cardList .card-row').length===500);
    }
    if(id==='P4')await page.evaluate(()=>{
      const rows=[...document.querySelectorAll('#messages .msg-row')];window.__oldRows=rows;
      const target=rows[51].querySelector('p')?.firstChild??rows[51].querySelector('.bubble').firstChild;
      const range=document.createRange();range.setStart(target,0);range.setEnd(target,Math.min(10,target.textContent.length));
      const selection=getSelection();selection.removeAllRanges();selection.addRange(range);
      window.__oldSelection={node:selection.anchorNode,offset:selection.anchorOffset,text:selection.toString()};
    });
    if(id==='P6')await page.evaluate(flag=>{window.__oldCards=new Map([...document.querySelectorAll('#cardList .card-row')].map(n=>[n.dataset.name,n]));window.__performanceReuseChurnControl=flag;},variant.reuseChurn);
    if(!tracing){await page.tracing.start({categories:['devtools.timeline','toplevel','blink.user_timing'],screenshots:false});tracing=true;}
    if(id==='P5'){
      await page.evaluate(()=>{
        const p=window.__performanceProbe;performance.mark(p.tracePrefix+':layout-control-start');
        const node=document.createElement('div');node.style.cssText='position:absolute;left:-10000px;top:-10000px;width:37px;font:20px sans-serif';node.textContent='forced layout control '.repeat(20);document.body.appendChild(node);
        p.controls.layoutHeight=node.offsetHeight;node.remove();performance.mark(p.tracePrefix+':layout-control-end');
      });await waitFrames(page);
    }
    await page.evaluate(()=>window.__performanceProbe.begin('measure'));
    if(id==='P1'){
      const scheduleStart=performance.now();
      await session.send('Input.imeSetComposition',{text:'zhong',selectionStart:5,selectionEnd:5});
      await deadline(scheduleStart+20);
    await session.send('Input.imeSetComposition',{text:'中文',selectionStart:2,selectionEnd:2});
      await page.$eval('#textInput',n=>n.dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',code:'Enter',keyCode:229,isComposing:true,bubbles:true,cancelable:true})));
      await deadline(scheduleStart+40);await session.send('Input.insertText',{text:'中文'});expected='中文';
      let count=await page.evaluate(()=>window.__performanceProbe.events.filter(e=>e.type==='input').length);
      for(;count<200;count++){await deadline(scheduleStart+count*20);await page.keyboard.sendCharacter('字');expected+='字';}
    }else if(id==='P2'||id==='P11'){
      expected=id==='P2'?'稿'.repeat(50000):'';
      const count=id==='P2'?100:2000,scheduleStart=performance.now();
      for(let i=0;i<count;i++){if(id==='P2')await deadline(scheduleStart+i*20);await page.keyboard.sendCharacter('字');expected+='字';}
    }else if(id==='P3'){
      const full=streamText();
      await page.evaluate(async full=>{
        const p=window.__performanceProbe;window.Native.onReplyBegin('perf-stream','stream fixture');
        const started=performance.now();
        for(let i=0;i<full.length;i+=64){const delay=started+(i/64)*25-performance.now();if(delay>0)await new Promise(r=>setTimeout(r,delay));window.Native.onChatToken('perf-stream',full.slice(i,i+64));}
      },full);
      const final=[...seed.slice(-98),{id:'perf-stream-user',at:1001,role:'user',content:'stream fixture'},
        {id:'perf-stream-assistant',at:1002,role:'assistant',content:full,...(variant.diagnostics?{diagnostic:{conversationId:'perf-conversation',originMessageId:'perf-stream-user',contentDigest:hash(full)}}:{})}];
      await page.evaluate(({final,full})=>{window.__performanceProbe.history=final;window.Native.onChatDone('perf-stream',full);},{final,full});
      expected=full;
    }else if(id==='P4')await page.evaluate(()=>window.Native.onHistoryChanged());
    else if(id==='P5'){
      const observed=[],users=seed.filter(r=>r.role==='user');
      for(let i=0;i<100;i++){
        const up=i<50;await page.$eval('#textInput',(n,up)=>n.setSelectionRange(up?0:n.value.length,up?0:n.value.length),up);
        await page.keyboard.press(up?'ArrowUp':'ArrowDown');
        observed.push(await page.$eval('#textInput',n=>n.value));
      }
      post.navigationCorrect=observed.every((text,i)=>text===(i<50?users[49-i].content:i<99?users[i-49].content:''));post.navigationSteps=observed.length;
    }else if(id==='P6')await page.evaluate(()=>{const p=window.__performanceProbe;p.cards[250]={...p.cards[250],name:'性能卡 0250 已更新',updatedAt:9999};window.Native.onCardsChanged('perf-card-250');});
    else if(id==='P9'){
      await page.click('#settingsBtn');await page.waitForSelector('#settingsSheet',{visible:true});
      await page.$eval('#assistantName',n=>{n.value='Performance fixture';n.dispatchEvent(new Event('input',{bubbles:true}));});
      await page.click('#saveSettings');await sleep(200);
    }else if(id==='P10'){await page.keyboard.sendCharacter('冷');expected='冷';}
    await sleep(['P1','P2','P11'].includes(id)?1000:180);await waitFrames(page);
    await page.evaluate(()=>window.__performanceProbe.stop());
    trace=await page.tracing.stop();tracing=false;
    await fs.writeFile(path.join(output,label+'.trace.json'),trace);
    raw=await page.evaluate(()=>window.__performanceProbe.snapshot());
    post={...post,...await page.evaluate(({id,key})=>{
      const p=window.__performanceProbe,result={input:document.getElementById('textInput').value,stored:localStorage.getItem(key)};
      if(id==='P3'){
        const bubble=[...document.querySelectorAll('#messages .msg-row.assistant .bubble')].at(-1);
        result.markdown={heading:bubble?.querySelector('h2')?.textContent,code:bubble?.querySelector('pre code')?.textContent,
          cells:[...bubble?.querySelectorAll('td')??[]].map(n=>n.textContent),paragraphs:[...bubble?.querySelectorAll('p')??[]].map(n=>n.textContent),tail:bubble?.textContent.includes('END_STREAM')};
      }
      if(id==='P4'){const rows=[...document.querySelectorAll('#messages .msg-row')],s=getSelection();
        result.retained=rows.filter((r,i)=>r===window.__oldRows[i]).length;
        result.selection=s.anchorNode===window.__oldSelection.node&&s.anchorOffset===window.__oldSelection.offset&&s.toString()===window.__oldSelection.text;
      }
      if(id==='P6'){const rows=[...document.querySelectorAll('#cardList .card-row')];
        result.retained=rows.filter(r=>window.__oldCards.get(r.dataset.name)===r).length;
        result.changedVisible=rows.some(r=>r.dataset.name==='perf-card-250'&&r.textContent.includes('性能卡 0250 已更新'));
        result.targetRows=rows.filter(r=>r.dataset.name==='perf-card-250').map(r=>({name:r.dataset.name,text:r.textContent}));
        result.cardCount=rows.length;
      }
      if(id==='P9'){result.settingsName=p.settings.assistantName;result.settingsVisible=document.getElementById('settingsSheet').checkVisibility();result.settingsSaved=result.settingsName==='Performance fixture'&&!result.settingsVisible;}
      if(id==='P10')result.startup={timeOrigin:performance.timeOrigin,navigation:performance.getEntriesByType('navigation')[0]?.toJSON(),readyAt:p.readyAt};
      return result;
    },{id,key:draftKey})};
    const inputEvents=raw.events.filter(e=>e.type==='input'),arrows=raw.events.filter(e=>e.type==='keydown'&&['ArrowUp','ArrowDown'].includes(e.key));
    const relevant=id==='P5'?arrows:id==='P1'||id==='P2'||id==='P11'||id==='P10'?inputEvents:raw.events;
    const timing=analyzeTrace(trace,tracePrefix,relevant,raw.bridges,raw.flushes,[],raw.storage);run.trace={file:label+'.trace.json',...timing};
    const stimulus=Math.max(1,relevant.length),count=name=>raw.bridges.filter(r=>r.name===name).length;
    const m=(key,unit,value,supported=true,extra={})=>run.metrics[key]=metric(unit,value,stimulus,supported,extra);
    if(['P1','P2','P5','P10'].includes(id))m('handlerMs','ms',relevant.map(r=>r.ms),relevant.length>0);
    if(id==='P1'){
      m('syncBridgeCalls','count',raw.bridges.filter(r=>r.syncHandler!==null).length);
      m('draftCalls','count',count('recordChatDraft'));m('chatPageStateCalls','count',count('chatPageState'));
      run.correctness.checks.push(checks('200 real input events including trusted IME',inputEvents.length===200&&inputEvents.some(e=>e.composing&&e.trusted),inputEvents.length,200));
      const storageEvidence={scope:'All localStorage/sessionStorage keys during the measured input workload',
        writes:'setItem/removeItem/clear API attempts, including throws; not native disk flushes'};
      m('storageReads','count',raw.storage.filter(r=>r.method==='getItem').length,raw.supported.storage,storageEvidence);
      m('storageWrites','count',raw.flushes.length,raw.supported.storage,storageEvidence);
      for(const area of ['local','session']){
        m(area+'StorageReads','count',raw.storage.filter(r=>r.area===area&&r.method==='getItem').length,raw.supported.storage,storageEvidence);
        m(area+'StorageWrites','count',raw.flushes.filter(r=>r.area===area).length,raw.supported.storage,storageEvidence);
      }
      run.sameTask={syncBridgeCalls:timing.sameTaskBridgeCalls,flushCalls:timing.sameTaskFlushCalls,storageReads:timing.sameTaskStorageReads,
        storage:timing.sameTaskStorage,flushCallsDefinition:'Actual synchronous Web Storage mutation API attempts in the input RunTask, including microtasks',supported:timing.supported&&raw.supported.storage,stimulus};
    }
    if(id==='P2'){
      m('hashBytes','bytes',raw.hashes.filter(r=>r.kind==='draft-sha256').reduce((n,r)=>n+r.bytes,0),variant.hashProbe);
      m('storageReads','count',raw.storage.filter(r=>r.method==='getItem').length);m('storageWrites','count',raw.storage.filter(r=>r.method==='setItem').length);
      run.correctness.checks.push(checks('100 measured edits',inputEvents.length===100,inputEvents.length,100));
    }
    if(id==='P3'){
      m('taskMs','ms',timing.taskMs,timing.supported);m('addedNodes','count',raw.mutations.addedNodes,raw.supported.mutation);
      m('removedNodes','count',raw.mutations.removedNodes,raw.supported.mutation);m('mutationTextBytes','bytes',raw.mutations.textWorkBytes,raw.supported.mutation);
      m('markdownInputBytes','bytes',raw.markdown.reduce((n,r)=>n+r.bytes,0),raw.supported.markdown);
      m('processedCodeUnits','count',raw.markdown.reduce((n,r)=>n+r.chars,0)+raw.mutations.textWorkChars,raw.supported.markdown&&raw.supported.mutation);
      m('scrollHeightReads','count',raw.scrollReads.length,raw.supported.scroll);
      const md=post.markdown;
      run.correctness.checks.push(checks('157 actual token callbacks',raw.events.filter(e=>e.name==='onChatToken').length===157,raw.events.filter(e=>e.name==='onChatToken').length,157),
        checks('Final Markdown DOM heading table code and tail',md?.heading==='STREAM_HEADING'&&md.code?.trim()==='const marker = "PERF_CODE";'&&md.cells.includes('Alpha')&&md.cells.includes('42')&&md.tail&&md.paragraphs[0]?.trim()===streamText().split('\n\n')[1].trim(),md,true));
    }
    if(id==='P4'){
      m('newNodes','count',raw.mutations.newNodes,raw.supported.mutation);m('digestCalls','count',raw.hashes.length,raw.supported.digest&&variant.diagnostics);
      run.correctness.checks.push(checks('All history row identities retained',post.retained===100,post.retained,100),checks('Selection identity and text retained',post.selection,post.selection,true));
    }
    if(id==='P5'){
      m('forcedLayoutMs','ms',timing.forcedStyleAndLayoutMs,timing.supported&&timing.layoutControlObserved);
      m('layoutOnlyMs','ms',timing.forcedLayoutMs,timing.supported&&timing.layoutControlObserved);
      m('styleOnlyMs','ms',timing.forcedStyleMs,timing.supported&&timing.layoutControlObserved);
      run.correctness.checks.push(checks('100 actual up/down handlers',arrows.length===100,arrows.length,100),checks('Every history navigation result',post.navigationCorrect,post.navigationSteps,100));
    }
    if(id==='P6'){
      m('changedRows','count',raw.mutations.touchedRows.length,raw.supported.mutation);m('bridgeCalls','count',count('cardSourceShortcuts'));
      run.correctness.checks.push(checks('500 real card rows with target rename visible',post.cardCount===500&&post.changedVisible,{rows:post.cardCount,changed:post.changedVisible},true));
    }
    if(id==='P9'){m('loadCalls','count',count('loadSettings'));m('saveCalls','count',count('saveSettings'));run.correctness.checks.push(checks('Actual settings receipt reflected in UI',post.settingsSaved,post.settingsSaved,true));}
    if(id==='P10'){
      m('startupMs','ms',[raw.readyAt],raw.readyAt>0);
      m('readyInputMs','ms',inputEvents.length&&inputEvents[0].nextFrameAt?[inputEvents[0].nextFrameAt-raw.readyAt]:[],inputEvents.length>0);
    }
    if(id==='P11'){
      const attempts=raw.storage.filter(r=>r.area==='local'&&r.key===draftKey&&r.method==='setItem'),writes=attempts.filter(r=>!r.failed&&Number.isFinite(r.containerBytes)&&Number.isFinite(r.pendingEvents));
      m('containerBytes','bytes',writes.map(r=>r.containerBytes),writes.length>0);
      m('pendingEvents','count',writes.map(r=>r.pendingEvents),writes.length>0);
      run.containerSeries=writes.map(r=>({at:r.at,chars:r.chars,containerBytes:r.containerBytes,payloadBytes:r.payloadBytes,pending:r.pendingEvents}));
      run.correctness.checks.push(checks('All 2000 actual input events',inputEvents.length===2000,inputEvents.length,2000),
        checks('Every attempted draft write succeeded and was inspected',attempts.length>0&&writes.length===attempts.length,{attempts:attempts.length,inspected:writes.length},true),
        checks('Browser pending remains bounded',writes.length>0&&writes.every(r=>r.pendingEvents<=2),writes.length?Math.max(...writes.map(r=>r.pendingEvents)):null,2));
    }
    if(expected&&id!=='P3'){
      run.correctness.checks.push(checks('Exact latest text',post.input===expected,hash(post.input),hash(expected)),checks('No accidental submission',raw.submissions.length===0,raw.submissions.length,0));
      if(['P1','P2','P11'].includes(id)){
        const saved=post.stored?JSON.parse(post.stored)?.payload?.draft:null;
        run.correctness.checks.push(checks('Exact persisted draft',saved===expected,typeof saved==='string'?hash(saved):null,hash(expected)));
        await page.reload({waitUntil:'load'});await page.waitForSelector('#splash',{hidden:true});
        const restored=await page.$eval('#textInput',n=>n.value);run.correctness.checks.push(checks('Exact reload recovery',restored===expected,hash(restored),hash(expected)));
      }
    }
    run.correctness.checks.push(checks('No uncaught UI or external requests',errors.length===0,errors,[]));
    run.raw={...raw,inputIntervalsMs:inputEvents.slice(1).map((e,i)=>e.at-inputEvents[i].at),containerInspectionIncludedInRawHandlerTiming:id==='P11'};run.post={...post,stored:undefined,inputSha256:hash(post.input),input:undefined};
    const missing=Object.entries(run.metrics).filter(([,value])=>value.observationStatus!=='observed').map(([key])=>key);
    run.status=missing.length?'failed':'measured';if(missing.length){run.error='Missing required observation: '+missing.join(', ');run.correctness.checks.push(checks('All normalized observations captured',false,missing,[]));}
  }catch(error){
    run.status='failed';run.error=error.stack;run.pageErrors=errors;
    try{run.startupObservation=await page.evaluate(()=>({native:!!window.Native,markdown:!!window.ReductionMarkdown,rows:document.querySelectorAll('#messages .msg-row').length,body:document.body?.textContent.slice(0,1200),androidKeys:Object.keys(window.Android??{}),htmlClass:document.documentElement.className}));}catch{}
    run.correctness.checks.push(checks('Collection completed',false,String(error),'measured'));
    try{await page.screenshot({path:path.join(output,label+'-failure.png')});}catch{}
  }finally{
    if(tracing)try{const bytes=await page.tracing.stop();await fs.writeFile(path.join(output,label+'-failed.trace.json'),bytes);}catch{}
    try{await context.close();}catch(error){run.teardownError=String(error);}
  }
  return run;
}
function aggregate(runs,id){
  const rows=runs.filter(r=>r.id===id),first=rows[0];
  const result={id,name:names[id],producer:'browser',facet:'browser',workload:workload(id),status:rows.every(r=>r.status==='measured')?'measured':'failed',metrics:{},sampleCount:rows.length,
    correctness:{checks:rows.flatMap(r=>r.correctness.checks.map(c=>({...c,name:'sample '+r.sample+': '+c.name})))}};
  const keys=new Set(rows.flatMap(r=>Object.keys(r.metrics)));
  for(const key of keys){
    const metrics=rows.map(r=>r.metrics[key]),available=metrics.filter(Boolean),all=available.length===rows.length&&available.every(m=>m.observationStatus==='observed');
    const values=available.flatMap(m=>m.samples?(m.unit==='ms'||m.unit==='ns'?m.samples:m.samples.length?[Math.max(...m.samples)]:[]):[m.observedValue]);
    result.metrics[key]={unit:available[0].unit,observationStatus:all?'observed':available.some(m=>m.observationStatus==='unsupported')?'unsupported':'missing',sampleCount:values.length,samples:values,
      evidence:{...(available[0].evidence.scope?{scope:available[0].evidence.scope,writes:available[0].evidence.writes}:{}),probeActive:all,stimulusCount:available.reduce((n,m)=>n+m.evidence.stimulusCount,0),sourceRuns:rows.map(r=>r.sample)}};
  }
  return result;
}
export async function runPerformanceBrowser({reference,output,samples=5,cpu=1,cases:requested=ids,skipRecovery=false,onlyVariant=null,expectedReferenceMetadataSha256}={}){
  if(!output)throw Error('Browser performance requires output directory');
  output=path.resolve(output);await fs.mkdir(output,{recursive:true});await fs.writeFile(path.join(output,'package.json'),'{"type":"module"}\n');
  const report={schema:2,producer:'browser',status:'collecting',environment:{node:process.version,platform:process.platform,osRelease:os.release(),logicalCpus:os.cpus().length,sharedBrowserProcess:true,timingIncludesProbeOverhead:true,cadence:'absolute deadlines; missed deadlines retained in actual intervals',mutationAccounting:'immutable batch snapshots and reverse replay of each operation',cpuModel:os.cpus()[0]?.model,cpuRate:Number(cpu),samples:Number(samples)},cases:[],referenceCases:[],runs:[],collectionErrors:[],reference:null};
  const measurementFiles=[fileURLToPath(import.meta.url),fileURLToPath(new URL('./performance-probe.mjs',import.meta.url)),fileURLToPath(new URL('../../../support/performance/reference.mjs',import.meta.url))];
  report.measurementHashesBefore=Object.fromEntries(await Promise.all(measurementFiles.map(async file=>[path.relative(root,file),hash(await fs.readFile(file))])));
  const collected=await collectWebAssets({root}),current=new Map(collected.assets);
  for(const [name,body] of Object.entries({...skinAssets(undefined,'release'),...documentCatalog()}))current.set(name,Buffer.from(body));
  report.sourceHashes=Object.fromEntries(await Promise.all(collected.inputs.map(async name=>[name,hash(await fs.readFile(path.join(root,name)))])));
  const variants=[];let browser;
  try{
    if(reference){try{
      const frozen=await readFrozenReference(path.resolve(reference),{expectedMetadataSha256:expectedReferenceMetadataSha256});
      const value=await prepareVariant('reference',frozen.assets,output);variants.push(value);
      report.reference={frozen:frozen.frozen,sha256:frozen.sha256,verifiedSha256:frozen.sha256,metadataSha256:frozen.metadataSha256,
        assetTreeSha256:frozen.assetTreeSha256,metadataPath:frozen.metadataPath,path:frozen.directory};
    }catch(error){report.collectionErrors.push({stage:'reference',error:String(error)});}}
    else report.collectionErrors.push({stage:'reference',error:'Missing frozen --reference assets'});
    variants.push(await prepareVariant('current',current,output));
    browser=await puppeteer.launch({executablePath:process.env.CHROME_PATH||process.env.REDUCTION_TEST_BROWSER||'/usr/bin/google-chrome',headless:true,args:['--disable-dev-shm-usage']});report.environment.browser=await browser.version();
    for(let sample=0;sample<Number(samples);sample++)for(const variant of (sample%2?[...variants].reverse():variants).filter(v=>!onlyVariant||v.name===onlyVariant))for(const id of requested){
      const run=await collectRun(browser,variant,id,sample,Number(cpu),output);report.runs.push(run);
      if(run.status!=='measured')report.collectionErrors.push({variant:variant.name,id,sample,error:run.error});
      console.log(variant.name+' '+id+' sample '+sample+': '+run.status);
      await fs.writeFile(path.join(output,'report.json'),JSON.stringify(report,null,2)+'\n');
    }
    for(const variant of variants){
      const runs=report.runs.filter(r=>r.variant===variant.name),dest=variant.name==='reference'?report.referenceCases:report.cases;
      for(const id of requested)if(runs.some(r=>r.id===id))dest.push(aggregate(runs,id));
      report.syntheticTaskAnalysis??={};report.syntheticTaskAnalysis[variant.name]=runs.filter(r=>r.id==='P1').map(r=>({sample:r.sample,...r.sameTask}));
    }
    if(requested.includes('P6')&&(!onlyVariant||onlyVariant==='current')){
      let control;
      try{
        control=await prepareVariant('negative-row-reuse',current,output,{reuseChurn:true});
        const run=await collectRun(browser,control,'P6',0,Number(cpu),output);
        const rejected=run.status==='measured'&&run.post?.retained===500&&run.metrics.changedRows?.observedValue===500&&run.metrics.bridgeCalls?.observedValue===1&&run.correctness.checks.every(c=>c.passed);
        report.rowReuseControl={status:rejected?'rejected-as-expected':'failed',retainedRows:run.post?.retained,touchedRows:run.metrics.changedRows?.observedValue,run};
        await fs.writeFile(path.join(output,'row-reuse-control.json'),JSON.stringify(report.rowReuseControl,null,2)+'\n');
        report.cases.find(c=>c.id==='P6').correctness.checks.push(checks('Real DOM row-reuse fault rejected despite all 500 identities retained',rejected,{retained:run.post?.retained,touched:run.metrics.changedRows?.observedValue},500));
        if(!rejected)report.collectionErrors.push({stage:'row-reuse-control',error:run.error??'Counter did not detect exact 500-row churn'});
      }finally{if(control)await new Promise(resolve=>control.server.close(resolve));}
    }
    if(requested.includes('P11')&&!skipRecovery){
      const dest=path.join(output,'resilience');await fs.mkdir(dest,{recursive:true});
      const exitCode=await new Promise(resolve=>{const child=spawn(process.execPath,['dev/checks/plugin/standard/ui/chat-resilience-contract.mjs',dest],{cwd:root,env:{...process.env,REDUCTION_TEST_SOURCE_ASSETS:'1'},stdio:['ignore','pipe','pipe']});let log='';child.stdout.on('data',b=>log+=b);child.stderr.on('data',b=>log+=b);child.on('error',e=>{log+=e;resolve(1);});child.on('close',async code=>{await fs.writeFile(path.join(output,'resilience.log'),log);resolve(code);});});
      let recovery;try{recovery=JSON.parse(await fs.readFile(path.join(dest,'report.json'),'utf8'));}catch{}
      report.recovery={exitCode,status:recovery?.status??'missing',report:path.join(dest,'report.json')};
      report.cases.find(c=>c.id==='P11').correctness.checks.push(checks('Existing durable recovery and late acknowledgement scenarios',exitCode===0&&recovery?.status==='passed',report.recovery.status,'passed'));
    }
    report.status=report.collectionErrors.length?'measured-with-errors':'measured';
  }finally{
    await browser?.close();for(const variant of variants)await new Promise(resolve=>variant.server.close(resolve));
    report.measurementHashesAfter=Object.fromEntries(await Promise.all(measurementFiles.map(async file=>[path.relative(root,file),hash(await fs.readFile(file))])));
    report.measurementSourceDrift=Object.keys(report.measurementHashesBefore).filter(file=>report.measurementHashesBefore[file]!==report.measurementHashesAfter[file]);
    if(report.measurementSourceDrift.length){report.collectionErrors.push({stage:'measurement-source-drift',files:report.measurementSourceDrift});report.status='measured-with-errors';}
    report.finishedAt=new Date().toISOString();await fs.writeFile(path.join(output,'report.json'),JSON.stringify(report,null,2)+'\n');
  }
  return report;
}

export async function runStorageProbeControls({output,cpu=1}={}) {
  if(!output)throw Error('Storage probe controls require output directory');
  output=path.resolve(output);await fs.mkdir(output,{recursive:true});
  const files=['dev/checks/plugin/standard/ui/performance-probe.mjs','dev/checks/plugin/standard/ui/performance-browser.mjs',
    'plugin/standard/chat/ui/composer-drafts.js','plugin/standard/chat/ui/draft-digest.js'];
  const snapshot=async()=>Object.fromEntries(await Promise.all(files.map(async name=>[name,hash(await fs.readFile(path.join(root,name)))])));
  const report={schema:1,producer:'real-browser-storage-probe-control',status:'running',cases:[],
    flushCallsDefinition:'Actual localStorage/sessionStorage setItem/removeItem/clear API attempts in the input RunTask including microtasks; not helper calls or proof of native disk flush',
    sourceBefore:await snapshot(),collectionErrors:[]};
  let variant,browser;
  try{
    const collected=await collectWebAssets({root}),assets=new Map(collected.assets);
    assets.set('performance-storage-control.html',Buffer.from('<!doctype html><meta charset="utf-8"><title>Storage probe control</title><div id="messages"></div><div id="cardList"></div><textarea id="textInput"></textarea>'));
    variant=await prepareVariant('storage-control',assets,output);
    browser=await puppeteer.launch({executablePath:process.env.CHROME_PATH||process.env.REDUCTION_TEST_BROWSER||'/usr/bin/google-chrome',headless:true,args:['--disable-dev-shm-usage']});
    report.browser=await browser.version();report.productionComposerSha256=variant.manifest.hashes['js/features/chat/composer-drafts.js'];
    for(const name of ['empty-pending-helper','already-pumping-helper','actual-storage-apis']){
      const context=await browser.createBrowserContext(),page=await context.newPage(),session=await page.createCDPSession();
      const tracePrefix='storage-control-'+name,traceFile=path.join(output,name+'.trace.json'),errors=[];
      let tracing=false;
      try{
        await session.send('Emulation.setCPUThrottlingRate',{rate:Number(cpu)});
        page.on('pageerror',error=>errors.push(String(error)));
        await page.evaluateOnNewDocument(performanceProbeSource({draftKey,tracePrefix,history:[],cards:[],settings:variant.settings,returnTypes:variant.returnTypes}));
        await page.goto(variant.origin+'/performance-storage-control.html',{waitUntil:'load'});
        await page.evaluate(async name=>{
          const p=window.__performanceProbe;await p.attach();
          const {ComposerDrafts}=await import('/js/features/chat/composer-drafts.js');
          const f=window.__storageControl={name,observerCalls:0,returns:[],done:false};
          if(name==='empty-pending-helper'){
            f.drafts=new ComposerDrafts(localStorage,()=>{f.observerCalls++;return true;});
            f.setupValid=f.drafts.pending.length===0&&!f.drafts.pumping;
          }
          if(name==='already-pumping-helper'){
            f.drafts=new ComposerDrafts(sessionStorage,receipt=>{
              f.observerCalls++;
              if(receipt.event==='saved')return new Promise(resolve=>{f.resolvePump=resolve;});
              return true;
            });
            f.drafts.edit('Isolated pending control');
            f.pumping=f.drafts.pumping;
            f.setupValid=f.drafts.pending.length>0&&!!f.pumping&&typeof f.resolvePump==='function';
          }
          f.observersBefore=f.observerCalls;
          document.getElementById('textInput').addEventListener('input',()=>{
            if(name==='actual-storage-apis'){
              localStorage.setItem('p12:local:unrelated-key','sync');f.localRead=localStorage.getItem('p12:local:unrelated-key');
              queueMicrotask(()=>{
                sessionStorage.setItem('p12:session:unrelated-key','microtask');
                f.sessionRead=sessionStorage.getItem('p12:session:unrelated-key');
                localStorage.removeItem('p12:local:unrelated-key');sessionStorage.removeItem('p12:session:unrelated-key');
                localStorage.clear();sessionStorage.clear();f.done=true;
              });
            }else{
              f.returns.push(f.drafts.flushDiagnostics());
              queueMicrotask(()=>{f.returns.push(f.drafts.flushNow());f.done=true;});
            }
          },{once:true});
        },name);
        await page.click('#textInput');
        await page.tracing.start({categories:['devtools.timeline','toplevel','blink.user_timing'],screenshots:false});tracing=true;
        await page.evaluate(()=>window.__performanceProbe.begin('control'));
        await page.keyboard.sendCharacter('字');
        await page.waitForFunction(()=>window.__storageControl.done);
        if(name==='actual-storage-apis')await page.evaluate(()=>{
          // Deliberately later renderer task: visible to the probe, excluded from the input task.
          localStorage.setItem('p12:outside-input','outside');sessionStorage.removeItem('p12:absent');
        });
        await waitFrames(page);await page.evaluate(()=>window.__performanceProbe.stop());
        const trace=await page.tracing.stop();tracing=false;await fs.writeFile(traceFile,trace);
        const raw=await page.evaluate(()=>window.__performanceProbe.snapshot());
        const state=await page.evaluate(()=>{
          const f=window.__storageControl;
          return {setupValid:f.setupValid,observerDelta:f.observerCalls-f.observersBefore,
            samePumping:f.pumping?f.returns.length===2&&f.returns.every(value=>value===f.pumping):null,
            localRead:f.localRead,sessionRead:f.sessionRead};
        });
        const inputs=raw.events.filter(e=>e.type==='input');
        const analysis=analyzeTrace(trace,tracePrefix,inputs,raw.bridges,raw.flushes,[],raw.storage);
        const checksList=[
          checks('One trusted real browser input',inputs.length===1&&inputs[0].trusted,inputs.map(e=>({trusted:e.trusted,type:e.type})),true),
          checks('Actual Storage probe and complete RunTask attribution',raw.supported.storage&&analysis.supported,{probe:raw.supported.storage,trace:analysis.supported},true),
          checks('No browser errors',errors.length===0,errors,[])
        ];
        if(name==='actual-storage-apis'){
          checksList.push(
            checks('Six real mutation API attempts belong to input task',analysis.sameTaskFlushCalls===6,analysis.sameTaskFlushCalls,6),
            checks('Two real Storage reads belong to input task',analysis.sameTaskStorageReads===2,analysis.sameTaskStorageReads,2),
            checks('Later task attempts are observed but excluded',raw.flushes.length===8,raw.flushes.length,8),
            checks('Every local/session mutation method observed once in input task',['local','session'].every(area=>['setItem','removeItem','clear','getItem'].every(method=>analysis.sameTaskStorage?.[area]?.[method]===1)),analysis.sameTaskStorage,true),
            checks('Unrelated-key microtask write and successful readback',raw.flushes.some(row=>row.area==='session'&&row.method==='setItem'&&row.syncHandler===null)&&state.localRead==='sync'&&state.sessionRead==='microtask',state,true));
        }else{
          checksList.push(
            checks('Actual production helper precondition',state.setupValid===true,state,true),
            checks('Three helper entries remain diagnostic only',raw.helperCalls.length===3&&raw.supported.helper,raw.helperCalls.map(x=>x.name),['flushDiagnostics','flushNow','flushDiagnostics']),
            checks('No actual Storage call from no-op helpers',raw.storage.length===0&&analysis.sameTaskFlushCalls===0&&analysis.sameTaskStorageReads===0,{storage:raw.storage.length,flush:analysis.sameTaskFlushCalls,read:analysis.sameTaskStorageReads},0),
            checks('No extra observer work',state.observerDelta===0,state.observerDelta,0));
          if(name==='already-pumping-helper')checksList.push(checks('Both calls return the already-running real pump',state.samePumping===true,state.samePumping,true));
        }
        report.cases.push({name,status:checksList.every(x=>x.passed)?'passed':'failed',traceFile,correctness:{checks:checksList},analysis,raw,state});
      }catch(error){report.collectionErrors.push({name,error:error.stack});report.cases.push({name,status:'failed',error:error.stack});}
      finally{if(tracing)try{await page.tracing.stop();}catch{}await context.close();}
    }
    report.status=report.cases.length===3&&report.cases.every(c=>c.status==='passed')?'passed':'failed';
  }finally{
    if(browser)await browser.close();if(variant)await new Promise(resolve=>variant.server.close(resolve));
    report.sourceAfter=await snapshot();report.sourceDrift=files.filter(name=>report.sourceBefore[name]!==report.sourceAfter[name]);
    if(report.sourceDrift.length)report.status='failed';
    await fs.writeFile(path.join(output,'storage-controls.json'),JSON.stringify(report,null,2)+'\n');
  }
  return report;
}

export async function runNativeBrowserInput({baseURL,output,cpu=1,inputs=200,negativeSyncDraft=false}={}) {
  if(!baseURL||!output)throw Error('Native browser input requires baseURL and output');
  const base=new URL(baseURL);
  if(!['127.0.0.1','localhost','[::1]'].includes(base.hostname))throw Error('Native performance host must be isolated loopback');
  output=path.resolve(output);await fs.mkdir(output,{recursive:true});
  const browser=await puppeteer.launch({executablePath:process.env.CHROME_PATH||process.env.REDUCTION_TEST_BROWSER||'/usr/bin/google-chrome',headless:true,args:['--disable-dev-shm-usage']});
  const context=await browser.createBrowserContext(),page=await context.newPage(),session=await page.createCDPSession();
  const tracePrefix='perf-native-input-'+Date.now(),traceFile=path.join(output,'input.trace.json');
  let tracing=false;
  const pageErrors=[];
  try{
    await page.setViewport({width:1050,height:780});await page.setCacheEnabled(false);
    await session.send('Emulation.setCPUThrottlingRate',{rate:Number(cpu)});
    page.on('pageerror',e=>pageErrors.push(String(e)));
    await page.evaluateOnNewDocument(performanceProbeSource({realHost:true,draftKey,tracePrefix,captureContainers:false}));
    await page.goto(base.href,{waitUntil:'load'});
    await page.waitForFunction(()=>window.Native&&window.ReductionMarkdown);
    await page.waitForSelector('#splash',{hidden:true});
    if(await page.$eval('#settingsSheet',n=>n.checkVisibility()))await page.click('#closeSettings');
    await page.evaluate(()=>window.__performanceProbe.attach());
    await inputReady(page);await sleep(700);
    const original=await page.$eval('#textInput',n=>n.value);
    if(original!=='')throw Error('Native fixture did not begin with an empty isolated draft');
    if(negativeSyncDraft)await page.evaluate(()=>{
      document.getElementById('textInput').addEventListener('input',()=>{
        const p=window.__performanceProbe;
        const fact={eventId:'p12-negative-'+crypto.randomUUID(),event:'saved',draftId:'p12-negative',revision:'r1',
          pageInstanceId:'native-positive-control',observerPageInstanceId:'native-positive-control',source:'local_save',
          sha256:'a'.repeat(64),length:64,persisted:true,digestScope:'business_payload',atUtc:new Date().toISOString()};
        const xhr=new XMLHttpRequest();xhr.open('POST','/bridge/recordChatDraft',false);
        xhr.setRequestHeader('Content-Type','application/json');xhr.setRequestHeader('X-Reduction','1');
        xhr.send(JSON.stringify([JSON.stringify(fact)]));
        let accepted=false;try{accepted=JSON.parse(xhr.responseText)?.result===true;}catch{}
        p.negativeInjection={id:p.requestIdFor(xhr),eventId:fact.eventId,status:xhr.status,accepted,response:xhr.responseText};
      },{once:true});
    });

    await page.tracing.start({categories:['devtools.timeline','toplevel','blink.user_timing'],screenshots:false});tracing=true;
    await page.evaluate(()=>window.__performanceProbe.begin('native-input'));
    const scheduleStart=performance.now();
    await session.send('Input.imeSetComposition',{text:'zhong',selectionStart:5,selectionEnd:5});
    await deadline(scheduleStart+20);
    await session.send('Input.imeSetComposition',{text:'中文',selectionStart:2,selectionEnd:2});
    await page.$eval('#textInput',n=>n.dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',code:'Enter',keyCode:229,isComposing:true,bubbles:true,cancelable:true})));
    await deadline(scheduleStart+40);await session.send('Input.insertText',{text:'中文'});
    let expected='中文',count=await page.evaluate(()=>window.__performanceProbe.events.filter(e=>e.type==='input').length);
    for(;count<inputs;count++){await deadline(scheduleStart+count*20);await page.keyboard.sendCharacter('字');expected+='字';}
    await sleep(1000);await waitFrames(page);
    await page.evaluate(()=>window.__performanceProbe.stop());
    const trace=await page.tracing.stop();tracing=false;await fs.writeFile(traceFile,trace);
    const raw=await page.evaluate(()=>window.__performanceProbe.snapshot());
    const inputEvents=raw.events.filter(e=>e.type==='input');
    const taskEvents=raw.events.filter(e=>['input','keydown','compositionstart','compositionupdate','compositionend'].includes(e.type));
    const analysis=analyzeTrace(trace,tracePrefix,taskEvents,raw.bridges,raw.flushes,raw.xhrRequests,raw.storage);
    const actual=await page.$eval('#textInput',n=>n.value);
    const negativeInjection=await page.evaluate(()=>window.__performanceProbe.negativeInjection??null);
    const correctness={checks:[
      checks('Real host input count',inputEvents.length===inputs,inputEvents.length,inputs),
      checks('Trusted browser IME input',inputEvents.some(e=>e.trusted&&e.composing),inputEvents.filter(e=>e.trusted&&e.composing).length,'>0'),
      checks('Exact native-page draft text',actual===expected,hash(actual),hash(expected)),
      checks('Native XHR probe active',raw.xhrProbeSupported===true,raw.xhrProbeSupported,true),
      checks('Actual Web Storage mutation probe active',raw.supported.storage===true,raw.supported.storage,true),
      checks('Typing and IME did not submit',!raw.xhrRequests.some(r=>/\/bridge\/(submitText|submitVoice|submitPictures)/.test(r.url)),raw.xhrRequests.filter(r=>/\/bridge\/(submitText|submitVoice|submitPictures)/.test(r.url)).length,0),
      checks('Renderer RunTask attribution observed',analysis.supported,analysis.handlerTaskCount,'>0'),
      checks('No uncaught actual-host UI errors',pageErrors.length===0,pageErrors,[])
    ]};
    const result={schema:2,producer:'native-browser-input',baseURL:base.href,inputEvents,taskEvents,inputIntervalsMs:inputEvents.slice(1).map((e,i)=>e.at-inputEvents[i].at),requests:raw.xhrRequests,
      syncRequestIds:analysis.syncRequestIds??[],traceFile,correctness,probeActive:raw.xhrProbeSupported===true,taskAttributed:analysis.supported,
      taskEvidence:{probeActive:raw.xhrProbeSupported===true,taskAttributed:analysis.supported,handlerTaskCount:analysis.handlerTaskCount,traceFile},
      negativeInjection,browser:await browser.version(),cpu:Number(cpu),
      flushCallsDefinition:'Actual synchronous localStorage/sessionStorage setItem/removeItem/clear API attempts, all keys, in the input RunTask including microtasks; not confirmed disk I/O',
      raw:{flushes:raw.flushes,storage:raw.storage,helperCalls:raw.helperCalls,handlerMs:inputEvents.map(e=>e.ms)},analysis};
    if(negativeSyncDraft)correctness.checks.push(checks('Injected accepted sync draft is attributed to its input task',negativeInjection?.accepted===true&&analysis.syncRequestIds?.includes(negativeInjection.id),negativeInjection,true));
    await fs.writeFile(path.join(output,'browser-input.json'),JSON.stringify(result,null,2)+'\n');
    if(!analysis.supported||!raw.supported.storage||inputEvents.length!==inputs)throw Error('Native browser task attribution is incomplete; no zero-I/O conclusion is valid');
    if(negativeSyncDraft&&!(negativeInjection?.accepted===true&&analysis.syncRequestIds?.includes(negativeInjection.id)))throw Error('Native input negative control was not accepted and attributed');
    return result;
  }finally{
    if(tracing)try{await page.tracing.stop();}catch{}
    await context.close();await browser.close();
  }
}

if(process.argv[1]&&pathToFileURL(path.resolve(process.argv[1])).href===import.meta.url){
  const args=process.argv.slice(2),option=(name,fallback)=>{const i=args.indexOf(name);return i<0?fallback:args[i+1];};
  const report=args.includes('--storage-controls')?await runStorageProbeControls({output:option('--output'),cpu:Number(option('--cpu','1'))}):await runPerformanceBrowser({reference:option('--reference'),output:option('--output'),samples:Number(option('--samples','5')),cpu:Number(option('--cpu','1')),cases:option('--cases',ids.join(',')).split(','),skipRecovery:args.includes('--skip-recovery'),onlyVariant:option('--variant',null),expectedReferenceMetadataSha256:option('--reference-sha256')});
  console.log('Browser observations: '+report.status+'; numeric budgets and native completeness are evaluated by test:performance.');
  if(report.collectionErrors.length||report.status==='failed')process.exitCode=1;
}
