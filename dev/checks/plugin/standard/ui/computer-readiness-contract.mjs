import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import http from 'node:http';
import puppeteer from 'puppeteer-core';
import {repositoryRoot} from '../../../support/repository.cjs';
import {skinAssets} from '../../../../build/build-skins.mjs';
import {documentCatalog} from '../../../../build/build-document-catalog.mjs';

const root=repositoryRoot(import.meta.url), assets=path.join(root,'build/generated/webAssets');
const output=path.resolve(process.argv[2] || path.join(root,'dev/checks/plugin/standard/ui/screenshots/computer-readiness'));
fs.mkdirSync(output,{recursive:true});
const generated={...skinAssets(),...documentCatalog()};
const mime={'.html':'text/html; charset=utf-8','.js':'text/javascript','.css':'text/css','.json':'application/json','.woff2':'font/woff2','.png':'image/png'};
const server=http.createServer((req,res)=>{
  const key=decodeURIComponent(new URL(req.url,'http://fixture').pathname).replace(/^\//,'') || 'index.html';
  const file=path.resolve(assets,key);
  if(!file.startsWith(assets+path.sep)){res.writeHead(403).end();return;}
  let bytes=Object.hasOwn(generated,key)?generated[key]:fs.existsSync(file)&&fs.statSync(file).isFile()?fs.readFileSync(file):null;
  if(bytes===null){res.writeHead(404).end();return;}
  if(key==='index.html')bytes=bytes.toString().replace(/<script\b[^>]*>[\s\S]*?<\/script>/gi,'');
  res.setHeader('Content-Type',mime[path.extname(key)] || 'application/octet-stream');res.end(bytes);
});
await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
const origin='http://127.0.0.1:'+server.address().port;
let browser;
const report={status:'running',syntheticNativeReceipts:true,realConnectionRequests:0,cases:[],errors:[],externalRequests:[]};
try{
  browser=await puppeteer.launch({executablePath:process.env.CHROME_PATH || (process.platform==='win32'?'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe':'/usr/bin/google-chrome'),headless:true});
  report.browser=await browser.version();
  const page=await browser.newPage();await page.setViewport({width:390,height:844,isMobile:true,hasTouch:true});
  page.on('pageerror',e=>report.errors.push(e.message));
  await page.setRequestInterception(true);
  page.on('request',request=>{
    if(!/^(data|blob|about):/.test(request.url()) && !request.url().startsWith(origin+'/')){
      report.externalRequests.push(request.url());request.abort();return;
    }
    assert.equal(request.method(),'GET','No relay or state-changing HTTP request belongs in this UI fixture');request.continue();
  });
  await page.goto(origin+'/',{waitUntil:'networkidle0'});
  await page.evaluate(()=>{
    document.getElementById('splash')?.remove();
    window.readiness={detail:null,raw:'connected',calls:0};
    window.Android={
      pcConnected:()=>true,pcState:()=>window.readiness.raw,
      pcConnectionStatus:()=>window.readiness.detail===null?'invalid-json':JSON.stringify(window.readiness.detail),
      pcConnect:()=>{window.readiness.calls++},pcLibraryState:()=> 'synced',
      pcLibraryStatus:()=> JSON.stringify({state:'synced'}),installedModelProviders:()=> '[]',
      taskRead:()=>{throw Error('No workspace request expected')},
    };
  });
  await page.evaluate(async()=>{window.pcReadiness=await import('/js/features/pc/pc.js');window.uiReadiness=await import('/js/ui/ui.js')});
  const fresh={state:'connected',transport:'ssh',sshConnected:true,generation:7,checkedAt:Date.now(),validForMs:15000};
  async function check(id,detail,raw,event,expected,online=false){
    const observed=await page.evaluate(({detail,raw,event})=>{
      Object.assign(window.readiness,{detail,raw});
      const returned=window.pcReadiness.refreshLibraryState(event);
      return {returned,label:document.getElementById('pcPillText').textContent,online:document.getElementById('pcPill').classList.contains('online'),calls:window.readiness.calls};
    },{detail,raw,event});
    assert.equal(observed.returned,expected,id);assert.equal(observed.online,online,id);assert.equal(observed.calls,0,id);
    report.cases.push({id,...observed});
  }
  await check('native-unavailable-overrides-old-connected-event',{...fresh,state:'unavailable',validForMs:0},'connected','connected','unavailable');
  await check('native-stopped-overrides-old-event-and-raw-ssh',{...fresh,state:'stopped'},'connected','connected','stopped');
  await check('raw-ssh-without-verified-receipt',null,'connected','connected','checking');
  await page.evaluate(()=>{
    window.savedPcConnectionStatus=window.Android.pcConnectionStatus;
    delete window.Android.pcConnectionStatus;
  });
  await check('missing-status-api-cannot-confirm-ssh',null,'connected','connected','checking');
  await check('missing-status-api-cannot-confirm-account',null,'account-connected','account-connected','checking');
  const missingApiBadge=await page.evaluate(()=>{
    window.uiReadiness.setPcConnection('connected');
    return {label:document.getElementById('pcPillText').textContent,
      online:document.getElementById('pcPill').classList.contains('online')};
  });
  assert.equal(missingApiBadge.online,false,'A missing status API cannot verify the badge');
  assert.equal(missingApiBadge.label,'检查中');
  report.cases.push({id:'missing-status-api-cannot-confirm-badge',...missingApiBadge});
  await page.evaluate(()=>{
    window.Android.pcConnectionStatus=window.savedPcConnectionStatus;
    delete window.savedPcConnectionStatus;
  });
  await check('expired-native-receipt',{...fresh,validForMs:0},'connected','connected','checking');
  await check('missing-native-verification-time',{...fresh,checkedAt:null},'connected','connected','checking');
  await check('verified-native-receipt-overrides-stale-disconnected-event',fresh,'unavailable','disconnected','connected',true);
  await check('account-login-does-not-prove-desktop',null,'account-connected','account-connected','checking');
  await check('account-grant-is-required',{...fresh,state:'authorization-required',transport:'account'},'account-connected','connected','authorization-required');
  await check('library-pairing-is-required',{...fresh,state:'pairing-required'},'connected','connected','pairing-required');
  await check('unknown-state-is-not-ready',{...fresh,state:'unrecognized-state'},'connected','connected','unrecognized-state');
  await check('verified-account-catalog-is-ready',{...fresh,transport:'account',sshConnected:false},'account-connected','disconnected','connected',true);
  await page.screenshot({path:path.join(output,'verified-account.png')});
  await page.evaluate(()=>{window.readiness.detail={...window.readiness.detail,validForMs:0}});
  await page.waitForFunction(()=>!document.getElementById('pcPill').classList.contains('online'),{timeout:2500});
  report.cases.push({id:'periodic-native-expiry-readback',online:false});
  await check('stopped-before-visibility',{...fresh,state:'stopped',validForMs:0},'connected','connected','stopped');
  const visible=await page.evaluate(()=>{
    document.dispatchEvent(new Event('visibilitychange'));
    return {calls:window.readiness.calls,label:document.getElementById('pcPillText').textContent,online:document.getElementById('pcPill').classList.contains('online')};
  });
  assert.equal(visible.calls,0);assert.equal(visible.online,false);assert.equal(visible.label,'已停止');
  report.cases.push({id:'visibility-never-connects-and-respects-stop',...visible});
  const opened = await page.evaluate(async()=>{
    const {state}=await import('/js/core/state.js');
    state.settings={...state.settings,pcHost:'fixture.invalid',pcPort:22,pcUser:'fixture'};
    window.pcReadiness.openPc();
    await new Promise(resolve=>setTimeout(resolve,150));
    return {calls:window.readiness.calls,label:document.getElementById('pcPillText').textContent};
  });
  assert.equal(opened.calls,0,'Opening the connection sheet must not override Stop or a newer user action');
  assert.equal(opened.label,'已停止');
  report.cases.push({id:'opening-status-sheet-does-not-reconnect',...opened});
  await page.screenshot({path:path.join(output,'stopped.png')});
  assert.deepEqual(report.errors,[]);assert.deepEqual(report.externalRequests,[]);
  report.status='passed';console.log('PASS '+report.cases.length+' native receipt, stale event, account, expiry, stop and visibility checks');
}catch(error){report.status='failed';report.error=error.message;throw error}
finally{
  if(browser)await browser.close();await new Promise(resolve=>server.close(resolve));
  fs.writeFileSync(path.join(output,'report.json'),JSON.stringify(report,null,2)+'\n');
}
