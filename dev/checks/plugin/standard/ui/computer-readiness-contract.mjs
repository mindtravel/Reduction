import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import http from 'node:http';
import puppeteer from 'puppeteer-core';
import {repositoryRoot} from '../../../support/repository.cjs';
import {currentAssets} from '../../../support/browser/read-asset.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';

const root=repositoryRoot(import.meta.url), assets=await currentAssets();
const output=path.resolve(process.argv[2] || path.join(root,'dev/checks/plugin/standard/ui/screenshots/computer-readiness'));
fs.mkdirSync(output,{recursive:true});
const mime={'.html':'text/html; charset=utf-8','.js':'text/javascript','.css':'text/css','.json':'application/json','.woff2':'font/woff2','.png':'image/png'};
const server=http.createServer((req,res)=>{
  const key=decodeURIComponent(new URL(req.url,'http://fixture').pathname).replace(/^\//,'') || 'index.html';
  let bytes=assets.get(key);
  if(!bytes){res.writeHead(404).end();return;}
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
  await page.addScriptTag({url:origin+'/js/core/skin-catalog.js'});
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
  await page.evaluate(async()=>{window.pcReadiness=await import('/js/features/pc/pc.js');window.uiReadiness=await import('/js/ui/ui.js');await import('/js/core/appearance.js')});
  const fresh={state:'connected',transport:'ssh',sshConnected:true,generation:7,checkedAt:Date.now(),validForMs:15000};
  async function check(id,detail,raw,event,expected,online=false){
    const observed=await page.evaluate(({detail,raw,event})=>{
      Object.assign(window.readiness,{detail,raw});
      const returned=window.pcReadiness.refreshLibraryState(event);
      return {returned,label:document.getElementById('pcPillText').textContent,online:document.getElementById('pcPill').classList.contains('online'),calls:window.readiness.calls};
    },{detail,raw,event});
    assert.equal(observed.returned,expected,id);assert.equal(observed.online,online,id);assert.equal(observed.calls,0,id);
    const summary = await page.$eval('#settingsPc [data-device-status]', el => el.textContent);
    if (expected === 'checking') assert.equal(summary, '正在检查电脑服务…', id);
    if (expected === 'connected') assert.equal(summary, '电脑服务已验证', id);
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
  const opened = await page.evaluate(async settings=>{
    const {state}=await import('/js/core/state.js');
    state.settings=settings;
    window.pcReadiness.openPc();
    await new Promise(resolve=>setTimeout(resolve,150));
    return {calls:window.readiness.calls,label:document.getElementById('pcPillText').textContent};
  }, previewSettings({pcHost:'fixture.invalid',pcPort:22,pcUser:'fixture'}));
  assert.equal(opened.calls,0,'Opening the connection sheet must not override Stop or a newer user action');
  assert.equal(opened.label,'已停止');
  report.cases.push({id:'opening-status-sheet-does-not-reconnect',...opened});
  await page.screenshot({path:path.join(output,'stopped.png')});
  await page.evaluate(async()=>{
    const {state}=await import('/js/core/state.js');
    window.readiness.savedSettings=state.settings;
    window.readiness.infoRequests=[];
    window.Android.loadSettings=()=>JSON.stringify(window.readiness.savedSettings);
    window.Android.saveSettings=raw=>{
      window.readiness.savedSettings=JSON.parse(raw).settings;
      return JSON.stringify({version:1,ok:true,settings:window.readiness.savedSettings});
    };
    window.Android.pcInfo=id=>{window.readiness.infoRequests.push(id)};
    document.getElementById('pcTest').addEventListener('click',window.pcReadiness.testPc);
    document.getElementById('pcConnectionSettings').open=true;
  });
  const hostInfo={hostname:'legacy-host',os:'fixture-os',user:'fixture-user',
    time:'fixture-time',hostKey:'fixture-host-key',ips:[]};
  for(const width of [390,1440]){
    await page.setViewport({width,height:844,isMobile:true,hasTouch:true});
    await page.click('#pcTest');
    const captured=await page.evaluate(()=>{
      const id=window.readiness.infoRequests.at(-1);
      return {id,count:window.readiness.infoRequests.length};
    });
    assert.equal(typeof captured.id,'string');
    assert(captured.id.length>0);
    const legacy=await page.evaluate(({id,info})=>{
      const snapshot=()=>({label:document.getElementById('pcStatus').textContent,
        ok:document.getElementById('pcStatus').classList.contains('ok'),
        output:document.getElementById('pcOutput').textContent,
        toast:document.getElementById('toast').textContent});
      const pending=snapshot();
      window.pcReadiness.handlePcInfo('stale-'+id,JSON.stringify(info));
      const stale=snapshot();
      window.pcReadiness.handlePcInfo(id,JSON.stringify(info));
      return {pending,stale,...snapshot()};
    },{id:captured.id,info:hostInfo});
    report.cases.push({id:'legacy-host-info-is-neutral-'+width,request:captured,...legacy});
    await page.$eval('#pcStatus',element=>element.scrollIntoView({block:'start'}));
    await page.screenshot({path:path.join(output,'legacy-host-info-'+width+'.png')});
    assert.deepEqual(legacy.stale,legacy.pending,'A stale host-info receipt changed the page');
    assert.equal(legacy.label,'已收到主机信息，电脑服务尚未验证');
    assert.equal(legacy.ok,false,'Host metadata must not imply service readiness');
    assert.equal(legacy.toast,'已收到主机信息');
    for(const value of Object.values(hostInfo).filter(value=>typeof value==='string'))assert(legacy.output.includes(value));

    await page.click('#pcTest');
    const verified=await page.evaluate(info=>{
      const id=window.readiness.infoRequests.at(-1);
      window.pcReadiness.handlePcInfo(id,JSON.stringify(info));
      return {requestId:id,label:document.getElementById('pcStatus').textContent,
        ok:document.getElementById('pcStatus').classList.contains('ok'),
        toast:document.getElementById('toast').textContent};
    },{...hostInfo,relay:{checkedAt:Date.now()}});
    assert.notEqual(verified.requestId,captured.id,'Each explicit information request needs its own ID');
    assert.equal(verified.label,'个人资料同步服务可达');
    assert.equal(verified.ok,true);
    assert.equal(verified.toast,'个人资料同步服务可达');
    report.cases.push({id:'verified-relay-info-keeps-success-'+width,...verified});
  }
  await page.evaluate(async()=>{
    const {applyLanguage}=await import('/js/core/appearance.js');
    applyLanguage('en');
  });
  await page.click('#pcTest');
  await page.evaluate(info=>{
    window.pcReadiness.handlePcInfo(window.readiness.infoRequests.at(-1),JSON.stringify(info));
  },hostInfo);
  await page.waitForFunction(()=>document.getElementById('pcStatus').textContent===
    'Host information received. Computer service has not been verified.');
  const englishInfo=await page.evaluate(()=>({
    label:document.getElementById('pcStatus').textContent,
    toast:document.getElementById('toast').textContent,
    ok:document.getElementById('pcStatus').classList.contains('ok'),
    requests:window.readiness.infoRequests.length
  }));
  assert.equal(englishInfo.toast,'Host information received');
  assert.equal(englishInfo.ok,false);
  assert.equal(englishInfo.requests,5);
  report.cases.push({id:'legacy-host-info-is-neutral-in-english',...englishInfo});
  report.hostInformationRequests=englishInfo.requests;
  assert.deepEqual(report.errors,[]);assert.deepEqual(report.externalRequests,[]);
  report.status='passed';console.log('PASS '+report.cases.length+' native receipt, stale event, account, expiry, stop and visibility checks');
}catch(error){report.status='failed';report.error=error.message;throw error}
finally{
  if(browser)await browser.close();await new Promise(resolve=>server.close(resolve));
  fs.writeFileSync(path.join(output,'report.json'),JSON.stringify(report,null,2)+'\n');
}
