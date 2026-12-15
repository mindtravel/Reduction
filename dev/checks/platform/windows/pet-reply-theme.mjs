import assert from 'node:assert/strict';
import {readFile,mkdir,writeFile} from 'node:fs/promises';
import {createHash} from 'node:crypto';
import http from 'node:http';
import path from 'node:path';
import {fileURLToPath} from 'node:url';
import puppeteer from 'puppeteer-core';
import {collectWebAssets} from '../../../build/assemble-web-assets.mjs';
import {skinAssets} from '../../../build/build-skins.mjs';
import {documentCatalog} from '../../../build/build-document-catalog.mjs';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const root=fileURLToPath(new URL('../../../../',import.meta.url));
const out=path.resolve(process.argv[2] || path.join(root,'build/reports/pet-reply-theme'));
await mkdir(out,{recursive:true});
const labels={
  RP01:'接受首个新版本正文',RP02:'当前正文渲染成功',RP03:'当前正文转换失败',
  RP04:'接受较新版本正文',RP05:'回退后接受新正文',RP06:'新版本取代在途正文',
  RP07:'换肤保留正文和阅读状态',RP08:'转换期间仅更新当前主题',RP09:'初始化已安装皮肤',
  RP10:'更新回退主题',RP11:'可信点击交给宿主',RP12:'内容或显示条件变化后重新布局',
};
const {machine}=await readDocumentedMachine(new URL('../../../../docs/platform/windows/pet-reply.md',import.meta.url),
  {section:'回复渲染状态机',labels});
const {machine:reader}=await readDocumentedMachine(new URL('../../../../docs/platform/windows/pet-reply.md',import.meta.url),
  {section:'气泡内阅读卡片',labels:{
    RC01:'点击卡片',RC02:'身份匹配并完成渲染',RC03:'无法预览转交宿主',RC04:'返回原回复',
    RC05:'新回复取代旧请求',RC06:'关闭时取消读取',RC07:'关闭时卸载卡片',RC08:'显示下一条回复'
  }});
const collected=await collectWebAssets();
const skinFiles=skinAssets();
const catalog=JSON.parse(skinFiles['skin-catalog.json']);
const assets=new Map([...collected.assets,...Object.entries(skinFiles),...Object.entries(documentCatalog())]);
for(const name of ['pet-reply.html','pet-reply.js']) assets.set(name,await readFile(path.join(root,'app/desktop-host/resources',name)));
const inputs=['app/desktop-host/resources/pet-reply.html','app/desktop-host/resources/pet-reply.js',
  'app/desktop-host/src/host/Desktop.kt','app/desktop-host/src/http/DesktopHttpRoutes.kt',
  'plugin/standard/settings/src/InstalledSkins.kt','plugin/standard/cards/ui/render/components/index.js',
  'plugin/standard/cards/ui/card-link-text.js',
  'docs/platform/windows/pet-reply.md','dev/build/build-skins.mjs','dev/build/web-layout.json',
  'dev/checks/platform/windows/pet-reply-theme.mjs'];
const sourceHashes=Object.fromEntries(await Promise.all(inputs.map(async name=>[name,
  createHash('sha256').update(await readFile(path.join(root,name))).digest('hex')])));
const imported=[],pending=new Map(),undoRequests=[],httpErrors=[],events=[],skinObservations=[];
const mime={'.html':'text/html; charset=utf-8','.js':'text/javascript','.mjs':'text/javascript',
  '.css':'text/css','.json':'application/json','.woff2':'font/woff2','.woff':'font/woff',
  '.ttf':'font/ttf','.svg':'image/svg+xml','.png':'image/png','.webp':'image/webp','.wasm':'application/wasm'};
function documentFor(words){
  if(words==='NOTES'||words==='NEXT') return '<!doctype html><html><body><p>周末的路线整理好了。先去湖边散步，傍晚再到山顶看日落。</p>'+
    '<p>沿途的休息点和返程时间都记在 <a href="#card=walk">西湖散步路线</a> 里了。</p></body></html>';
  assert(['FIRST','SLOW','NEWER','FAIL','RECOVER'].includes(words));
  return '<!doctype html><html><body><h1>桌宠回复</h1><p>SELECT_MARKER '+words+' 这是可选择的回复正文。</p>'+
    '<p><a href="#card=fixture-card-id">查看卡片</a> · <a href="https://example.invalid/pet-reply">查看来源</a></p>'+
    '<p>链接也可写成 https://example.invalid/plain-text 。</p>'+
    Array.from({length:38},(_,i)=>'<p>第 '+i+' 条 '+words+'：长回复在内容区域内滚动，皮肤切换保留阅读位置。</p>').join('')+
    '<table><tr><th>项目</th><th>数值</th></tr><tr><td>样本</td><td>42</td></tr></table></body></html>';
}
let responseMode='ok',finishLate;
const server=http.createServer(async(req,res)=>{
  try{
    const url=new URL(req.url,'http://127.0.0.1');
    if(url.pathname==='/favicon.ico')return res.writeHead(204).end();
    if(url.pathname==='/bridge/cardEditorSnapshot'){
      assert.equal(req.method,'POST');assert.equal(req.headers['x-reduction'],'1');
      const chunks=[];for await(const chunk of req)chunks.push(chunk);
      assert.deepEqual(JSON.parse(Buffer.concat(chunks).toString()),['walk']);
      const result=()=>JSON.stringify({cardId:responseMode==='bad'?'other':'walk',path:'旅行/西湖散步路线',
        content:'<!doctype html><html><body><p><strong>15:30　曲院风荷</strong></p><p>从北门进入，沿湖往西走，在水杉林旁的长椅休息。</p><p><strong>17:00　宝石山</strong></p><p>从岳庙附近上山。日落后沿原路下山，坐地铁返程。</p></body></html>'});
      const reply=()=>res.writeHead(200,{'Content-Type':'application/json'}).end(JSON.stringify({result:result()}));
      if(responseMode==='late')finishLate=reply;else reply();
      return;
    }
    if(url.pathname==='/bridge/importCard'){
      assert.equal(req.method,'POST');assert.equal(req.headers['x-reduction'],'1');
      const chunks=[];for await(const chunk of req)chunks.push(chunk);
      const args=JSON.parse(Buffer.concat(chunks).toString());
      assert.equal(args.length,1);assert.equal(typeof args[0],'string');
      imported.push(args[0]);
      assert(!pending.has(args[0]),'Duplicate conversion request');
      pending.set(args[0],()=>{
        const failure=args[0]==='FAIL';
        res.writeHead(failure?503:200,{'Content-Type':'application/json'});
        res.end(JSON.stringify(failure?{error:'fixture conversion failure'}:{result:documentFor(args[0])}));
      });
      return;
    }
    if(url.pathname==='/bridge/undoCard'){
      assert.equal(req.method,'POST');assert.equal(req.headers['x-reduction'],'1');
      const chunks=[];for await(const chunk of req)chunks.push(chunk);
      const args=JSON.parse(Buffer.concat(chunks).toString());
      assert.equal(args.length,1);assert.equal(typeof args[0],'string');
      const request=JSON.parse(args[0]);
      undoRequests.push(request);
      res.writeHead(200,{'Content-Type':'application/json'});
      res.end(JSON.stringify({result:JSON.stringify({status:'saved',cardId:request.cardId,
        beforeRevision:request.beforeRevision})}));
      return;
    }
    assert.equal(req.method,'GET');
    const name=decodeURIComponent(url.pathname).replace(/^\//,'');
    const bytes=assets.get(name);
    if(bytes===undefined){httpErrors.push('Missing asset: '+name);return res.writeHead(404).end();}
    res.writeHead(200,{'Content-Type':mime[path.extname(name)] || 'application/octet-stream'}).end(bytes);
  }catch(error){httpErrors.push(error.stack);res.writeHead(400).end(error.message);}
});
await new Promise((resolve,reject)=>server.once('error',reject).listen(0,'127.0.0.1',resolve));
const origin='http://127.0.0.1:'+server.address().port;
const executablePath=process.env.CHROME_PATH || process.env.REDUCTION_TEST_BROWSER ||
  (process.platform==='win32'?path.join(process.env['ProgramFiles(x86)'] || 'C:/Program Files (x86)','Microsoft/Edge/Application/msedge.exe'):'/usr/bin/google-chrome');
let browser,page;
const browserErrors=[];
async function release(words){
  const deadline=Date.now()+8000;
  while(!pending.has(words)){assert(Date.now()<deadline,'Import request did not arrive: '+words);await new Promise(resolve=>setTimeout(resolve,20));}
  const complete=pending.get(words);pending.delete(words);complete();
}
const rgb=hex=>'rgb('+[1,3,5].map(index=>parseInt(hex.slice(index,index+2),16)).join(', ')+')';
async function settle(){
  await page.evaluate(async()=>{
    await new Promise(requestAnimationFrame);await new Promise(requestAnimationFrame);
    const doc=document.querySelector('iframe')?.contentDocument;
    if(doc)await doc.fonts.ready;
    await new Promise(requestAnimationFrame);
  });
}
async function record(event,state){
  await page.waitForFunction(expected=>document.documentElement.dataset.replyState===expected,{},state);
  events.push({event,state:await page.$eval('html',element=>element.dataset.replyState)});
}
async function send(value){await page.evaluate(value=>window.__petDeliver(value),value);}
async function shown(version,word){
  await page.waitForFunction(({version,word})=>{
    const root=document.documentElement,doc=document.querySelector('iframe')?.contentDocument;
    return root.dataset.replyState==='shown'&&root.dataset.replyVersion===String(version)&&doc?.body.textContent.includes(word);
  },{}, {version,word});
  await settle();
}
try{
  browser=await puppeteer.launch({executablePath,headless:true,args:['--disable-dev-shm-usage']});
  page=await browser.newPage();
  await page.setViewport({width:400,height:240,deviceScaleFactor:1});
  page.on('pageerror',error=>browserErrors.push(error.message));
  await page.setRequestInterception(true);
  page.on('request',request=>{
    const url=new URL(request.url());
    const allowed=url.origin===origin||['about:','data:','blob:'].includes(url.protocol);
    if(!allowed)browserErrors.push('Unexpected external request: '+request.url());
    (allowed?request.continue():request.abort()).catch(()=>{});
  });
  await page.evaluateOnNewDocument(()=>{
    const listeners=[];window.__petMessages=[];
    if(!window.chrome)window.chrome={};
    window.chrome.webview={
      addEventListener(name,callback){if(name==='message')listeners.push(callback);},
      postMessage(value){window.__petMessages.push(value);}
    };
    window.__petDeliver=data=>listeners.forEach(listener=>listener({data}));
  });
  await page.goto(origin+'/pet-reply.html',{waitUntil:'load'});
  await page.waitForFunction(()=>window.__petMessages.includes('ready'));
  assert.equal(await page.$eval('html',root=>root.dataset.skin),catalog.fallback);
  await send({type:'skin',skin:'',version:0});await record('RP09','idle');
  for(const value of [null,{},[],{version:0,words:'ignored'},{version:-1,words:'ignored'},
    {version:'1',words:'ignored'},{version:Number.MAX_SAFE_INTEGER+1,words:'ignored'},
    {type:'skin',version:1,skin:'black_minimal'}])await send(value);
  assert.equal(imported.length,0);
  await send({version:1,words:'FIRST',skin:catalog.fallback});await record('RP01','loading');
  await send({type:'skin',skin:'black_minimal',version:1});await record('RP08','loading');
  await release('FIRST');await shown(1,'FIRST');await record('RP02','shown');
  assert.equal(await page.$eval('html',root=>root.dataset.skin),'black_minimal');
  // A normal CARD is the oracle for package-specific paper/ink overrides.
  // The pet shell must match its catalogue palette, while its reader must match the actual installed CARD style.
  await page.evaluate(async html=>{
    const host=document.createElement('div');
    host.style.cssText='position:fixed;left:-10000px;top:0;width:400px;height:240px;visibility:hidden';
    document.body.append(host);
    const {mountHtml}=await import('/js/components/html/index.js');
    await Promise.race([
      new Promise(resolve=>mountHtml(host,html,doc=>{window.__petReference=doc;resolve();},'',{readCopy:null})),
      new Promise((_,reject)=>setTimeout(()=>reject(Error('Reference CARD did not render')),8000))
    ]);
    await window.__petReference.fonts.ready;
  },documentFor('FIRST'));
  await page.evaluate(()=>{
    const frame=document.querySelector('iframe'),doc=frame.contentDocument;
    const walker=doc.createTreeWalker(doc.body,NodeFilter.SHOW_TEXT);
    let text;while(walker.nextNode())if(walker.currentNode.data.includes('SELECT_MARKER')){text=walker.currentNode;break;}
    if(!text)throw Error('Selection fixture text missing');
    const range=doc.createRange();range.setStart(text,0);range.setEnd(text,13);
    const selection=doc.defaultView.getSelection();selection.removeAllRanges();selection.addRange(range);
    doc.scrollingElement.scrollTop=70;
    window.__petOriginal={frame,doc,text:selection.toString(),x:doc.scrollingElement.scrollLeft,y:doc.scrollingElement.scrollTop};
  });
  for(const skin of catalog.skins){
    const count=imported.length;
    await send({type:'skin',skin:skin.id,version:1});
    await page.waitForFunction(id=>document.querySelector('iframe')?.contentDocument?.documentElement.dataset.cardLiveTheme===id,{},skin.id);
    await settle();
    const observed=await page.evaluate(()=>{
      const frame=document.querySelector('iframe'),doc=frame.contentDocument,original=window.__petOriginal;
      const outer=getComputedStyle(document.documentElement),body=getComputedStyle(document.body);
      const card=getComputedStyle(doc.documentElement),cardBody=getComputedStyle(doc.body);
      const reference=window.__petReference,referenceRoot=getComputedStyle(reference.documentElement),referenceBody=getComputedStyle(reference.body);
      const surface=[cardBody.backgroundColor,card.backgroundColor,getComputedStyle(frame).backgroundColor,body.backgroundColor]
        .find(value=>value!=='rgba(0, 0, 0, 0)'&&value!=='transparent');
      const referenceSurface=[referenceBody.backgroundColor,referenceRoot.backgroundColor,
        getComputedStyle(reference.defaultView.frameElement).backgroundColor,body.backgroundColor]
        .find(value=>value!=='rgba(0, 0, 0, 0)'&&value!=='transparent');
      return {skin:document.documentElement.dataset.skin,cardSkin:doc.documentElement.dataset.cardLiveTheme,
        outerSurface:body.backgroundColor,outerInk:body.color,outerBorder:outer.getPropertyValue('--pet-reply-border').trim(),
        appPaper:outer.getPropertyValue('--bg').trim(),appInk:outer.getPropertyValue('--text').trim(),appBorder:outer.getPropertyValue('--border').trim(),
        cardSurface:surface,cardInk:cardBody.color,cardBorder:card.getPropertyValue('--card-border').trim(),
        referenceSkin:reference.documentElement.dataset.cardLiveTheme,referenceSurface,referenceInk:referenceBody.color,
        cardPaper:card.getPropertyValue('--card-paper').trim(),cardInkToken:card.getPropertyValue('--card-ink').trim(),
        scheme:outer.colorScheme,cardScheme:card.colorScheme,
        sameFrame:frame===original.frame,sameDocument:doc===original.doc,selection:doc.defaultView.getSelection().toString(),
        expectedSelection:original.text,x:doc.scrollingElement.scrollLeft,y:doc.scrollingElement.scrollTop,
        expectedX:original.x,expectedY:original.y,width:frame.getBoundingClientRect().width};
    });
    assert.deepEqual(browserErrors,[],skin.id+' renderer errors');
    assert.equal(observed.skin,skin.id);assert.equal(observed.cardSkin,skin.id);
    assert.equal(observed.outerSurface,rgb(skin.pet.surface),skin.id+' outer surface');
    assert.equal(observed.referenceSkin,skin.id);
    assert.equal(observed.cardSurface,observed.referenceSurface,skin.id+' iframe surface differs from installed CARD style');
    assert.equal(observed.cardPaper.toLowerCase(),observed.appPaper.toLowerCase());
    assert.equal(observed.outerInk,rgb(skin.pet.ink),skin.id+' outer ink');
    assert.equal(observed.cardInk,observed.referenceInk,skin.id+' iframe ink differs from installed CARD style');
    assert.equal(observed.cardInkToken.toLowerCase(),observed.appInk.toLowerCase());
    assert.equal(observed.outerBorder.toLowerCase(),skin.pet.border.toLowerCase());
    assert.equal(observed.cardBorder.toLowerCase(),observed.appBorder.toLowerCase());
    assert.equal(observed.cardScheme,observed.scheme,skin.id+' color-scheme');
    assert(observed.sameFrame&&observed.sameDocument);
    assert.equal(observed.selection,observed.expectedSelection,skin.id+' lost selection');
    assert.equal(observed.x,observed.expectedX);assert(Math.abs(observed.y-observed.expectedY)<=1,skin.id+' lost scroll');
    assert(observed.width>=390);assert.equal(imported.length,count,'Skin-only update converted content again');
    skinObservations.push({id:skin.id,...observed});await record('RP07','shown');
    await page.screenshot({path:path.join(out,skin.id+'.png')});
  }
  await send({type:'skin',skin:'not-installed-fixture',version:1});await settle();
  assert.equal(await page.$eval('html',root=>root.dataset.skin),catalog.fallback);
  assert.equal(imported.length,1);await record('RP07','shown');
  for(const value of [{version:1,words:'ignored',skin:'black_minimal'},{type:'skin',version:0,skin:'black_minimal'},
    {type:'skin',version:2,skin:'black_minimal'}])await send(value);
  await settle();assert.equal(imported.length,1);
  assert.equal(await page.$eval('html',root=>root.dataset.skin),catalog.fallback);
  await send({version:2,words:'SLOW',skin:catalog.fallback});await record('RP04','loading');
  await send({type:'skin',skin:'black_minimal',version:2});await record('RP08','loading');
  await send({version:3,words:'NEWER',skin:'white_minimal'});await record('RP06','loading');
  await release('NEWER');await shown(3,'NEWER');await record('RP02','shown');
  const beforeLate=await page.evaluate(()=>window.__petMessages.length);
  await release('SLOW');await new Promise(resolve=>setTimeout(resolve,80));await settle();
  assert(await page.$eval('iframe',frame=>frame.contentDocument.body.textContent.includes('NEWER')));
  assert(!(await page.$eval('iframe',frame=>frame.contentDocument.body.textContent.includes('SLOW'))));
  assert(!(await page.evaluate(start=>window.__petMessages.slice(start),beforeLate)).some(value=>/^(height|fallback):2:/.test(value)||value==='fallback:2'));
  await send({version:4,words:'FAIL',skin:'white_minimal'});await record('RP04','loading');
  await release('FAIL');await record('RP03','fallback');
  assert((await page.evaluate(()=>window.__petMessages)).includes('fallback:4'));
  const failedImports=imported.length;
  await send({type:'skin',skin:catalog.fallback,version:4});await record('RP10','fallback');
  assert.equal(imported.length,failedImports);
  await send({version:5,words:'RECOVER'});await record('RP05','loading');
  await release('RECOVER');await shown(5,'RECOVER');await record('RP02','shown');
  assert.equal(await page.$eval('html',root=>root.dataset.skin),catalog.fallback,'Legacy words packet lost confirmed skin');
  const frame=await (await page.$('main iframe')).contentFrame();
  assert(frame);
  assert.equal(await frame.evaluate(()=>document.body.isContentEditable),true,'Reply CARD is not editable');
  const beforeEdit=await page.evaluate(()=>window.__petMessages.filter(value=>value.startsWith('edited:5:')).length);
  await frame.evaluate(()=>{
    const paragraph=document.querySelector('p');
    paragraph.textContent += ' EDITED';
    paragraph.dispatchEvent(new InputEvent('input',{bubbles:true}));
  });
  await page.waitForFunction(before=>window.__petMessages.filter(value=>value.startsWith('edited:5:')).length>before,{},beforeEdit);
  const beforeClicks=await page.evaluate(()=>window.__petMessages.length);
  await frame.evaluate(()=>document.querySelector('a[href^="https:"]').click());
  assert.equal((await page.evaluate(()=>window.__petMessages.length)),beforeClicks,'Synthetic click escaped to native host');
  await frame.click('a[href^="https:"]');await record('RP11','shown');
  await frame.click('a[href^="#card="]');await record('RP11','shown');
  const clicks=await page.evaluate(start=>window.__petMessages.slice(start),beforeClicks);
  assert(clicks.includes('external:5:https://example.invalid/pet-reply'));
  assert(clicks.includes('card:5:fixture-card-id'));
  const heightBefore=await page.evaluate(()=>window.__petMessages.filter(value=>value.startsWith('height:5:')).at(-1));
  assert(heightBefore);
  await frame.evaluate(()=>{const block=document.createElement('p');block.textContent='追加的布局证据。'.repeat(150);document.body.append(block);});
  await page.waitForFunction(before=>window.__petMessages.filter(value=>value.startsWith('height:5:')).at(-1)!==before,{},heightBefore);
  await record('RP12','shown');
  await page.setViewport({width:320,height:180,deviceScaleFactor:2});await settle();
  const narrow=await page.$eval('iframe',frame=>({width:frame.getBoundingClientRect().width,height:frame.getBoundingClientRect().height,
    scroll:frame.contentDocument.scrollingElement.scrollHeight,visible:frame.contentDocument.scrollingElement.clientHeight}));
  assert(narrow.width>=300&&narrow.width<=320&&narrow.height>=170);
  assert(narrow.scroll>narrow.visible);await record('RP12','shown');
  await page.screenshot({path:path.join(out,'narrow.png')});
  assert.deepEqual(imported,['FIRST','SLOW','NEWER','FAIL','RECOVER']);
  const trace=[];
  async function observed(event,state){
    await page.waitForFunction(value=>document.documentElement.dataset.reader===value,{timeout:5000},state);
    trace.push({event,state:await page.$eval('html',e=>e.dataset.reader)});
  }
  await page.setViewport({width:378,height:268,deviceScaleFactor:2});
  await send({version:6,words:'NOTES',skin:'white_minimal',previewCards:true,
    cards:[{title:'西湖散步路线',href:'#card=walk'},{title:'重复的同一张卡',href:'#card=walk'}]});
  await release('NOTES');await shown(6,'西湖');
  const cardRow=await (await page.$('main iframe')).contentFrame().then(frame=>frame.$eval('.reply-card-links',row=>({text:row.textContent,hrefs:[...row.querySelectorAll('a')].map(a=>a.getAttribute('href'))})));
  assert.deepEqual(cardRow,{text:'西湖散步路线',hrefs:['#card=walk']});
  const original=await (await page.$('main iframe')).contentFrame();
  const clickCard=async()=> (await (await page.$('main iframe')).contentFrame()).click('a[href="#card=walk"]');
  await page.screenshot({path:path.join(out,'reply.png')});
  responseMode='late';await clickCard();await observed('RC01','loading');
  await releasePreview();await observed('RC02','card');await settle();
  const opened=await (await page.$('#readerContent iframe')).contentFrame();
  assert(await opened.evaluate(()=>document.body.textContent.includes('宝石山')&&!document.body.isContentEditable));
  await page.screenshot({path:path.join(out,'card.png')});
  await page.click('#readerBack');await observed('RC04','reply');
  assert.equal(await (await page.$('main iframe')).contentFrame(),original);
  responseMode='late';await clickCard();await observed('RC01','loading');
  const previous=await page.evaluate(()=>window.__petMessages.length);
  responseMode='bad';await releasePreview();await observed('RC03','reply');
  assert((await page.evaluate(i=>window.__petMessages.slice(i),previous)).includes('card:6:walk'));
  responseMode='late';await clickCard();await observed('RC01','loading');
  await send({version:7,words:'NEXT',previewCards:true});await release('NEXT');await shown(7,'西湖');
  assert.equal(await (await page.$('main iframe')).contentFrame().then(frame=>frame.$('.reply-card-links')),null,'A newer reply without cards must not keep the old row');
  assert.equal(await (await page.$('main iframe')).contentFrame().then(frame=>frame.$('a[href="#card=walk"]')!==null),true,
    'pet-reply.md: a body card link does not create or keep the row without saved cards');
  await releasePreview();await settle();await observed('RC05','reply');
  assert.equal(await page.$('#readerContent iframe'),null);
  await clickCard();await observed('RC01','loading');
  const beforeClose=await page.evaluate(()=>window.__petMessages.length);
  await send({type:'dismiss',version:8});
  await releasePreview();await settle();
  const documents = 'main iframe, #readerContent iframe';
  assert.equal(await page.$(documents),null,'pet-reply.md RC06: closed reader retained a document');
  await observed('RC06','closed');
  assert.deepEqual(await page.evaluate(i=>window.__petMessages.slice(i),beforeClose),[]);
  await send({version:9,words:'NEXT',previewCards:true});await release('NEXT');await shown(9,'西湖');
  await observed('RC08','reply');
  await clickCard();await observed('RC01','loading');
  await releasePreview();await observed('RC02','card');
  await send({type:'dismiss',version:8});
  assert(await page.$('#readerContent iframe'),'An old dismissal removed a newer card');
  await send({type:'dismiss',version:10});await observed('RC07','closed');
  assert.equal(await page.$(documents),null);
  reader.verifyTrace(trace);reader.verifyCoverage([trace]);
  await send({version:11,words:'NOTES',previewCards:true,cards:[{title:'西湖散步路线',href:'#card=walk'}],
    undos:[{title:'西湖散步路线',href:'#card=walk',beforeRevision:'a'.repeat(64)}]});
  await release('NOTES');await shown(11,'西湖');
  const undoFrame=await (await page.$('main iframe')).contentFrame();
  assert.equal(await undoFrame.$eval('.reply-card-undo',button=>button.textContent),'撤销');
  await undoFrame.click('.reply-card-undo');
  await page.waitForFunction(()=>document.querySelector('main iframe')?.contentDocument?.querySelector('.reply-card-undo')?.textContent==='已撤销');
  assert.equal(undoRequests.length,1);
  assert.deepEqual({cardId:undoRequests[0].cardId,beforeRevision:undoRequests[0].beforeRevision},
    {cardId:'walk',beforeRevision:'a'.repeat(64)});
  assert.equal(typeof undoRequests[0].operationId,'string');
  await send({version:12,words:'NOTES',previewCards:true,cards:[{title:'西湖散步路线',href:'#card=walk'}]});
  await release('NOTES');await shown(12,'西湖');
  assert.equal(await (await page.$('main iframe')).contentFrame().then(frame=>frame.$('.reply-card-undo')),null,
    'A re-rendered reply without an available undo must not keep the old undo entry');
  async function releasePreview(){
    const deadline=Date.now()+4000;
    while(!finishLate){assert(Date.now()<deadline);await new Promise(resolve=>setTimeout(resolve,10));}
    const done=finishLate;finishLate=null;done();
  }
  assert.deepEqual(httpErrors,[]);assert.deepEqual(browserErrors,[]);
  machine.verifyTrace(events);const coverage=machine.verifyCoverage([events]);
  const currentHashes=Object.fromEntries(await Promise.all(inputs.map(async name=>[name,
    createHash('sha256').update(await readFile(path.join(root,name))).digest('hex')])));
  assert.deepEqual(currentHashes,sourceHashes,'Pet reply inputs changed during verification');
  const report={schema:1,status:'passed',contract:'windows-pet-reply',sourceHashes,skinCount:skinObservations.length,
    skins:skinObservations,imports:imported,events,trace,coverage,narrow,messages:await page.evaluate(()=>window.__petMessages),
    scope:'Actual mountHtml and all installed skin assets; native DIP placement and overlap are checked separately by PetReplyCheck.'};
  await writeFile(path.join(out,'verification.json'),JSON.stringify(report,null,2));
  console.log(JSON.stringify({status:'passed',skins:skinObservations.length,imports:imported.length,edges:Object.keys(labels),output:out}));
}catch(error){
  if(page)await page.screenshot({path:path.join(out,'failure.png')}).catch(()=>{});
  await writeFile(path.join(out,'verification.json'),JSON.stringify({schema:1,status:'failed',error:error.stack,
    sourceHashes,skins:skinObservations,imports:imported,httpErrors,browserErrors,events},null,2));
  throw error;
}finally{
  finishLate?.();
  for(const complete of pending.values())complete();
  pending.clear();
  if(browser)await browser.close();
  await new Promise(resolve=>server.close(resolve));
}

