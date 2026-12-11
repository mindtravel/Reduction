import {repositoryRoot} from '../../../support/repository.cjs';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import http from 'node:http';
import puppeteer from 'puppeteer-core';
import {skinAssets} from '../../../../build/build-skins.mjs';
import {documentCatalog} from '../../../../build/build-document-catalog.mjs';

const root=repositoryRoot(import.meta.url);
const candidateAssets=process.argv[4] ? path.resolve(process.argv[4]) : null;
const current=candidateAssets || path.join(root,'build/generated/webAssets');
const output=path.resolve(process.argv[2] || path.join(root,'dev/checks/plugin/standard/ui/screenshots/phone-connection'));
const apkAssets=process.argv[3] ? path.resolve(process.argv[3]) : null;
const generated=candidateAssets ? {} : {...skinAssets(),...documentCatalog()};fs.mkdirSync(output,{recursive:true});
const mime={'.html':'text/html; charset=utf-8','.css':'text/css','.js':'text/javascript','.json':'application/json','.woff2':'font/woff2','.woff':'font/woff','.png':'image/png','.webp':'image/webp','.jpg':'image/jpeg'};
const server=http.createServer((req,res)=>{
  const url=new URL(req.url,'http://local');
  const mode=url.pathname.split('/')[1];
  const key=decodeURIComponent(url.pathname.split('/').slice(2).join('/')) || 'index.html';
  const base=mode==='apk'?apkAssets:current;
  if(!base){res.writeHead(404).end();return;}
  const file=path.resolve(base,key);
  if(!file.startsWith(base+path.sep)){res.writeHead(403).end();return;}
  let value=mode!=='apk'&&Object.hasOwn(generated,key)?generated[key]:fs.existsSync(file)&&fs.statSync(file).isFile()?fs.readFileSync(file):null;
  if(value===null){res.writeHead(404).end();return;}
  if(key==='index.html')value=value.toString().replace(/<script\b[^>]*>[\s\S]*?<\/script>/gi,'');
  res.setHeader('Content-Type',mime[path.extname(key)] || 'application/octet-stream');res.end(value);
});
await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
const origin='http://127.0.0.1:'+server.address().port;
const browser=await puppeteer.launch({executablePath:process.env.CHROME_PATH || (process.platform==='win32'?'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe':'/usr/bin/google-chrome'),headless:true});
const report={keyboardModel:'layout viewport resized; no real Android IME or relay used',apkAssets,candidateAssets,layouts:[],behaviors:[],blockedExternalRequests:[],nonAssetRequests:[]};
const code='abcd'.repeat(8);
const library='2bc35c29-e3c1-4356-816f-f350c9cf6729';
const relay='https://ai.example.test/Reduction/account/api';
async function open(mode,skin,width,height,connected=true){
  const page=await browser.newPage();
  await page.setRequestInterception(true);
  page.on('request',request=>{
    if(/^(data|blob|about):/.test(request.url())){request.continue();return;}
    if(!request.url().startsWith(origin+'/')) {
      report.blockedExternalRequests.push(request.url());request.abort();return;
    }
    if(request.method()!=='GET')report.nonAssetRequests.push({url:request.url(),method:request.method()});
    request.continue();
  });
  await page.setViewport({width,height,deviceScaleFactor:2,isMobile:true,hasTouch:true});
  await page.emulateMediaFeatures([{name:'prefers-reduced-motion',value:'reduce'}]);
  await page.goto(origin+'/'+mode+'/index.html',{waitUntil:'networkidle0'});
  await page.evaluate(({skin,connected})=>{
    document.documentElement.dataset.skin=skin;
    document.getElementById('splash')?.remove();
    window.phoneFixture={connected,requests:[],libraryState:'pairing-required',libraryProgress:{}};
    window.Android={
      pcConnected:()=>window.phoneFixture.connected,pcConnect:()=>{},installedModelProviders:()=> '[]',
      pcState:()=>window.phoneFixture.connected?'connected':'disconnected',
      pcLibraryState:()=>window.phoneFixture.libraryState,
      pcLibraryStatus:()=>JSON.stringify({state:window.phoneFixture.libraryState,...window.phoneFixture.libraryProgress}),
      taskRead:(id,action,raw)=>{window.phoneFixture.requests.push({id,action,args:JSON.parse(raw)});},
    };
    window.ReductionPairScanner={postMessage(id){window.phoneFixture.scanRequest=id;},
      reply(result,extra={}){window.ReductionPairScanner.onmessage({data:JSON.stringify({id:window.phoneFixture.scanRequest,result,...extra})});}};
    document.getElementById('settingsSheet').classList.remove('hidden');
  },{skin,connected});
  await page.evaluate(async mode=>{
    const pc=await import('/'+mode+'/js/features/pc/pc.js');
    const ui=await import('/'+mode+'/js/ui/ui.js');ui.initViewport();pc.openPc();
    await document.fonts.ready;
  },mode);
  return page;
}
async function geometry(page){return page.evaluate(()=>{
  const button=document.getElementById('joinDesktopLibrary'),sheet=document.getElementById('pcSheet');
  const rect=node=>{const r=node.getBoundingClientRect();return {x:r.x,y:r.y,width:r.width,height:r.height,top:r.top,bottom:r.bottom,right:r.right};};
  const box=rect(button),panel=rect(sheet),css=getComputedStyle(button);
  const visibleTop=Math.max(0,panel.top),visibleBottom=Math.min(innerHeight,panel.bottom);
  const hit=document.elementFromPoint(box.x+box.width/2,box.y+box.height/2);
  return {viewport:{width:innerWidth,height:innerHeight},button:box,panel,
    buttonText:button.textContent,buttonStyle:{display:css.display,background:css.backgroundColor,border:css.borderStyle,color:css.color,align:css.textAlign},
    buttonVisible:box.top>=visibleTop && box.bottom<=visibleBottom,buttonHit:hit===button||button.contains(hit),
    scroll:{top:sheet.scrollTop,height:sheet.scrollHeight,client:sheet.clientHeight}};
});}
async function reply(page,error){await page.evaluate(error=>{
  const request=window.phoneFixture.requests.at(-1);
  window.dispatchEvent(new CustomEvent('reduction-task-read',{detail:{id:request.id,payload:JSON.stringify(error?{error}:{value:{}})}}));
},error);}
try {
  for(const mode of apkAssets?['apk','current']:['current'])for(const skin of ['handwritten_letter','white_minimal','black_minimal'])for(const [width,height] of [[390,844],[360,360]]){
    const page=await open(mode,skin,width,height,false);
    const measured=await geometry(page);
    report.layouts.push({mode,skin,width,height,...measured});
    if(mode==='current'){
      assert(measured.buttonVisible && measured.buttonHit,skin+' '+height+' scan button is not reachable');
      assert.equal(measured.buttonText,'扫描电脑二维码');
      const controls=JSON.parse(fs.readFileSync(path.join(root,'plugin/skin',skin,'skin.json'),'utf8')).controls;
      const rgb=hex=>'rgb('+[1,3,5].map(i=>parseInt(hex.slice(i,i+2),16)).join(', ')+')';
      assert.equal(measured.buttonStyle.background,rgb(controls.highlight),skin+' button fill was overridden');
      assert.equal(measured.buttonStyle.color,rgb(controls.highlightInk),skin+' button label color was overridden');
      assert.notEqual(measured.buttonStyle.border,'none');
      assert.equal(measured.buttonStyle.align,'center');
      assert(measured.button.height>=44);
    }
    await page.screenshot({path:path.join(output,mode+'-'+skin+'-'+width+'x'+height+'.png')});
    await page.close();
  }
  const page=await open('current','handwritten_letter',360,360);
  const syncText=(id='pcLibraryStatus')=>page.$eval('#'+id,node=>node.textContent);
  const libraryState=(state,progress={})=>page.evaluate(async (state,progress)=>{
    window.phoneFixture.libraryState=state;
    window.phoneFixture.libraryProgress=progress;
    const pc=await import('/current/js/features/pc/pc.js');
    pc.refreshLibraryState();
  },state,progress);
  const bar=(id='pcLibraryProgress')=>page.$eval('#'+id,node=>({
    hidden:node.classList.contains('hidden'),position:node.position,
    count:document.getElementById(node.id+'Count').lastElementChild.textContent
  }));
  assert.match(await syncText(),/先配对个人库/);
  await page.click('#joinDesktopLibrary');
  await page.evaluate(({code,library,relay})=>window.ReductionPairScanner.reply('ok',{code,library,relay}),{code,library,relay});
  await page.waitForFunction(()=>window.phoneFixture.requests.length===1);
  assert.equal(await page.evaluate(()=>window.phoneFixture.requests[0].action),'join-pairing');
  assert.deepEqual(await page.evaluate(()=>window.phoneFixture.requests[0].args),{code,library,relay,direct:null});
  assert.equal(await page.$eval('#joinDesktopLibrary',n=>n.disabled),true);
  assert.equal(await page.$eval('#phoneInvitationForm',n=>n.getAttribute('aria-busy')),'true');
  assert.match(await page.$eval('#joinDesktopLibrary',n=>n.textContent),/正在连接/);
  await reply(page,'连接码已过期');
  await page.waitForFunction(()=>!document.getElementById('joinDesktopLibrary').disabled);
  assert.equal(await page.$eval('#joinDesktopStatus',n=>n.textContent),'连接码已过期');
  await page.click('#joinDesktopLibrary');
  await page.evaluate(({code,library,relay})=>window.ReductionPairScanner.reply('ok',{code,library,relay}),{code,library,relay});
  await page.waitForFunction(()=>window.phoneFixture.requests.length===2);
  await reply(page,null);
  await page.waitForFunction(()=>!document.getElementById('joinDesktopLibrary').disabled);
  assert.match(await page.$eval('#joinDesktopStatus',n=>n.textContent),/配对完成/);
  await page.click('#joinDesktopLibrary');
  await page.evaluate(()=>window.ReductionPairScanner.reply('outdated'));
  assert.equal(await page.$eval('#joinDesktopStatus',n=>n.textContent),'请更新电脑端后重新出码');
  await libraryState('syncing');
  assert.match(await syncText(),/正在同步/);
  await libraryState('syncing',{verifiedOriginals:1,totalOriginals:4});
  assert.deepEqual(await bar(),{hidden:false,position:0.25,count:'1 / 4'});
  await libraryState('synced');
  assert.deepEqual(await bar(),{hidden:false,position:1,count:''});
  report.behaviors.push('scan-only pairing sends one join-pairing request with the code, library and relay; busy and failure states are distinct');
  report.behaviors.push('an outdated QR asks for a new desktop code');
  report.behaviors.push('library progress renders verified counts while scanning makes no workspace request');
  assert.deepEqual(report.blockedExternalRequests,[]);
  assert.deepEqual(report.nonAssetRequests,[]);
  fs.writeFileSync(path.join(output,'report.json'),JSON.stringify(report,null,2));
  console.log('PASS '+report.layouts.length+' original/current layouts, current scan button skin tokens and scan-only relay pairing; no external or relay requests');
  console.log(output);
}finally{await browser.close();await new Promise(resolve=>server.close(resolve));}
