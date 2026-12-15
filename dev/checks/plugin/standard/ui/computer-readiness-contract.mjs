import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import http from 'node:http';
import puppeteer from 'puppeteer-core';
import {repositoryRoot} from '../../../support/repository.cjs';
import {currentAssets} from '../../../support/browser/read-asset.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const connectionDocument = new URL('../../../../../docs/platform/android/computer-connection.md', import.meta.url);
const refreshDiagram = await readDocumentedMachine(connectionDocument, {
  section: '连接页刷新状态', labels: {
    PF01: '回到前台、连接变化或回执到期后核对为检查中', PF02: '读到新的有效连接回执',
    PF03: '个人库进度通知只更新个人库', PF04: '个人库进度通知只更新个人库',
    PF05: '连接变化但显示值未变', PF06: '重复检查仍为检查中且显示值未变',
  },
});
const panelDiagram = await readDocumentedMachine(connectionDocument, {
  section: '连接面板补查状态', labels: {
    PF07: '打开连接面板', PF08: '补查到点刷新一次', PF09: '关闭连接面板取消未到点的补查',
  },
});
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
const report={status:'running',syntheticNativeReceipts:true,realConnectionRequests:0,negativeControl:null,cases:[],scenarios:[],errors:[],externalRequests:[]};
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
      const returned=window.pcReadiness.refreshAll(event);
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
  await check('relay-grant-is-required',{...fresh,state:'authorization-required',transport:'relay'},'connected','connected','authorization-required');
  await check('library-pairing-is-required',{...fresh,state:'pairing-required'},'connected','connected','pairing-required');
  await check('unknown-state-is-not-ready',{...fresh,state:'unrecognized-state'},'connected','connected','unrecognized-state');
  await check('verified-relay-catalog-is-ready',{...fresh,transport:'relay',sshConnected:false},'disconnected','disconnected','connected',true);
  await page.screenshot({path:path.join(output,'verified-relay.png')});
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

  // Connection marking and panel follow-up checks: PF01–PF09 from computer-connection.md.
  const statePage=await browser.newPage();
  await statePage.setViewport({width:390,height:844,isMobile:true,hasTouch:true});
  statePage.on('pageerror',e=>report.errors.push('state: '+e.message));
  await statePage.setRequestInterception(true);
  statePage.on('request',request=>{
    if(!/^(data|blob|about):/.test(request.url()) && !request.url().startsWith(origin+'/')){
      report.externalRequests.push(request.url());request.abort();return;
    }
    request.continue();
  });
  await statePage.goto(origin+'/',{waitUntil:'networkidle0'});
  await statePage.evaluate(async settings=>{
    const timers={timeouts:new Map(),intervals:[],panelCallbacks:[],cancelled:[],next:1};
    window.__timers=timers;
    const realTimeout=window.setTimeout.bind(window),realClearTimeout=window.clearTimeout.bind(window),realSetInterval=window.setInterval.bind(window);
    window.setTimeout=(fn,ms,...args)=>{
      if([1500,4000,8000].includes(ms)){
        const id=timers.next++;
        const entry={id,fn,ms,args,active:true};
        timers.timeouts.set(id,entry);timers.panelCallbacks.push(entry);return id;
      }
      return realTimeout(fn,ms,...args);
    };
    window.clearTimeout=id=>{
      if(timers.timeouts.has(id)){
        timers.cancelled.push(id);timers.timeouts.get(id).active=false;timers.timeouts.delete(id);
      }
      return realClearTimeout(id);
    };
    window.setInterval=(fn,ms,...args)=>{
      if(ms===1000){timers.intervals.push({fn,ms,args,active:true});return 0;}
      return realSetInterval(fn,ms,...args);
    };
    const fixture=window.__statePc={
      detail:{state:'connected',transport:'ssh',sshConnected:true,generation:7,checkedAt:1700000000000,validForMs:15000},
      library:{state:'synced'},mu:0,observer:null,
      counts:{connection:0,library:0,libraryState:0,state:0},
    };
    window.Android={
      loadSettings:()=>JSON.stringify(settings),
      pcState:()=>{fixture.counts.state++;return fixture.detail.state;},
      pcConnectionStatus:()=>{fixture.counts.connection++;return JSON.stringify(fixture.detail);},
      pcLibraryStatus:()=>{fixture.counts.library++;return JSON.stringify(fixture.library);},
      pcLibraryState:()=>{fixture.counts.libraryState++;return fixture.library.state;},
      installedModelProviders:()=> '[]',
      taskRead:()=>{throw Error('No workspace request expected')},
    };
    window.pcReadiness=await import('/js/features/pc/pc.js');
    window.uiStateReadiness=await import('/js/ui/ui.js');
    const {state}=await import('/js/core/state.js');
    state.settings=settings;
    window.__stateTest={
      setDetail:detail=>{fixture.detail=detail;},
      setLibrary:library=>{fixture.library=library;},
      counts:()=>({...fixture.counts}),
      resetCounts:()=>{for(const key of Object.keys(fixture.counts))fixture.counts[key]=0;},
      observePill:()=>{
        fixture.observer?.disconnect();
        fixture.mu=0;
        fixture.observer=new MutationObserver(list=>{fixture.mu+=list.length;});
        fixture.observer.observe(document.getElementById('pcPill'),{subtree:true,childList:true,attributes:true});
      },
      pillMutations:()=>{
        if(fixture.observer)fixture.mu+=fixture.observer.takeRecords().length;
        return fixture.mu;
      },
      display:()=>({label:document.getElementById('pcPillText').textContent,
        online:document.getElementById('pcPill').classList.contains('online')}),
      refreshLibrary:()=>window.pcReadiness.refreshLibraryState(),
      refreshAll:(connection)=>window.pcReadiness.refreshAll
        ? window.pcReadiness.refreshAll(connection)
        : window.pcReadiness.refreshLibraryState(connection),
      tickInterval:()=>{for(const entry of timers.intervals)entry.fn(...entry.args);},
      openPanel:()=>window.pcReadiness.openPc(),
      closePanel:()=>window.pcReadiness.closePc(),
      pendingTimers:()=>[...timers.timeouts.keys()],
      runPanelTimer:()=>{
        const next=[...timers.timeouts.values()].sort((a,b)=>a.ms-b.ms)[0];
        timers.timeouts.delete(next.id);
        next.fn(...next.args);
      },
      panelCallbacks:()=>timers.panelCallbacks.map(entry=>({fn:entry.fn,args:entry.args})),
      panelVisible:()=>!document.getElementById('pcSheet').classList.contains('hidden'),
    };
  },previewSettings({pcHost:'fixture.invalid',pcPort:22,pcUser:'fixture'}));

  const freshDetail={state:'connected',transport:'ssh',sshConnected:true,generation:7,checkedAt:1700000000000,validForMs:15000};
  await statePage.evaluate(fresh=>{
    const test=window.__stateTest;
    test.setDetail(fresh);test.setLibrary({state:'synced'});test.refreshAll('connected');
  },freshDetail);
  const initialState=await statePage.evaluate(()=>window.__stateTest.display());
  assert.deepEqual(initialState,{label:'已验证',online:true},'refresh state starts from the current verified receipt');

  const refreshTrace=[];
  const recordRefresh=async event=>{
    const observed=await statePage.evaluate(()=>({display:window.__stateTest.display(),counts:window.__stateTest.counts(),mutations:window.__stateTest.pillMutations()}));
    const state=observed.display.label==='已验证'?'Current':observed.display.label==='检查中'?'Checking':'Other';
    refreshTrace.push({event,state});
    return {...observed,state};
  };
  let row=await statePage.evaluate(()=>{
    const test=window.__stateTest;
    test.resetCounts();test.observePill();
    test.setLibrary({state:'syncing',verifiedOriginals:1,totalOriginals:4});
    test.refreshLibrary();
    return {libraryText:document.getElementById('pcLibraryStatus').textContent};
  });
  row={...row,...await recordRefresh('PF03')};
  assert.equal(row.state,'Current');assert.equal(row.counts.connection,0,refreshDiagram.location('PF03')+' library progress must not check the connection');
  assert.equal(row.counts.library,1,refreshDiagram.location('PF03')+' library progress still reads the library once');
  assert.equal(row.mutations,0,refreshDiagram.location('PF03')+' unchanged badge writes no DOM');
  assert.equal(row.libraryText,'正在同步个人库…');

  await statePage.evaluate(()=>{const test=window.__stateTest;test.resetCounts();test.observePill();test.refreshAll('connected');});
  row=await recordRefresh('PF05');
  assert.equal(row.state,'Current');assert.equal(row.counts.connection,1);
  assert.equal(row.mutations,0,refreshDiagram.location('PF05')+' a connection check with the same displayed value writes no DOM');

  await statePage.evaluate(detail=>{
    const test=window.__stateTest;test.setDetail(detail);
    test.resetCounts();test.observePill();test.tickInterval();
  },{...freshDetail,validForMs:0});
  row=await recordRefresh('PF01');
  assert.equal(row.state,'Checking',refreshDiagram.location('PF01'));
  assert.equal(row.counts.connection,1,refreshDiagram.location('PF01')+' the fallback timer reads the connection receipt');

  await statePage.evaluate(()=>{const test=window.__stateTest;test.resetCounts();test.observePill();test.tickInterval();});
  row=await recordRefresh('PF06');
  assert.equal(row.state,'Checking');assert.equal(row.counts.connection,1);
  assert.equal(row.mutations,0,refreshDiagram.location('PF06')+' repeated checking frames write no DOM');

  await statePage.evaluate(()=>{const test=window.__stateTest;test.resetCounts();test.observePill();test.refreshLibrary();});
  row=await recordRefresh('PF04');
  assert.equal(row.state,'Checking');assert.equal(row.counts.connection,0,refreshDiagram.location('PF04')+' library events must not check the connection while checking');
  assert.equal(row.counts.library,1);assert.equal(row.mutations,0,refreshDiagram.location('PF04'));

  await statePage.evaluate(detail=>{
    const test=window.__stateTest;test.setDetail(detail);test.resetCounts();test.observePill();test.tickInterval();
  },freshDetail);
  row=await recordRefresh('PF02');
  assert.equal(row.state,'Current',refreshDiagram.location('PF02'));
  assert.equal(row.counts.connection,1);assert(row.display.online);
  assert.doesNotThrow(()=>refreshDiagram.machine.verifyCoverage([refreshTrace]));

  const panelTrace=[];
  const panelObservation=async event=>{
    const observed=await statePage.evaluate(()=>({counts:window.__stateTest.counts(),
      pending:window.__stateTest.pendingTimers().length,visible:window.__stateTest.panelVisible()}));
    const state=observed.visible?'Pending':'Closed';
    panelTrace.push({event,state});
    return {...observed,state};
  };
  let panel=await statePage.evaluate(()=>{
    const test=window.__stateTest;test.resetCounts();test.openPanel();
  });
  panel=await panelObservation('PF07');
  assert.equal(panel.state,'Pending');assert.equal(panel.pending,3,panelDiagram.location('PF07')+' opening schedules three follow-up checks');
  assert.equal(panel.counts.connection,1,panelDiagram.location('PF07'));assert.equal(panel.counts.library,1,panelDiagram.location('PF07'));

  await statePage.evaluate(()=>{const test=window.__stateTest;test.resetCounts();test.runPanelTimer();});
  panel=await panelObservation('PF08');
  assert.equal(panel.state,'Pending');assert.equal(panel.pending,2);assert.equal(panel.counts.connection,1,panelDiagram.location('PF08'));
  assert.equal(panel.counts.library,1,panelDiagram.location('PF08'));

  const closedPanel=await statePage.evaluate(()=>{
    const test=window.__stateTest;
    test.resetCounts();
    const callbacks=test.panelCallbacks();
    test.closePanel();
    const before={...test.counts()},pending=test.pendingTimers().length;
    for(const entry of callbacks)entry.fn(...entry.args);
    return {before,after:test.counts(),pending,visible:test.panelVisible()};
  });
  panel={event:'PF09',state:closedPanel.visible?'Pending':'Closed'};
  panelTrace.push(panel);
  assert.equal(panel.state,'Closed');
  assert.equal(closedPanel.pending,0,panelDiagram.location('PF09')+' closing the panel cancels pending timers');
  assert.deepEqual(closedPanel.before,{connection:0,library:0,libraryState:0,state:0},panelDiagram.location('PF09'));
  assert.deepEqual(closedPanel.after,{connection:0,library:0,libraryState:0,state:0},panelDiagram.location('PF09')+' old panel callbacks do nothing after closing');
  assert.doesNotThrow(()=>panelDiagram.machine.verifyCoverage([panelTrace]));

  let negativeRefresh=null,negativePanel=null;
  try{refreshDiagram.machine.verifyTrace([{event:'PF01',state:'Current'}],{});}catch(error){negativeRefresh=error.message;}
  try{panelDiagram.machine.verifyTrace([{event:'PF07',state:'Closed'}],{});}catch(error){negativePanel=error.message;}
  assert.match(negativeRefresh??'',/computer-connection\.md:\d+ \[PF01\]/);
  assert.match(negativePanel??'',/computer-connection\.md:\d+ \[PF07\]/);
  report.scenarios.push(...refreshTrace,...panelTrace);
  report.measurements={refresh:refreshTrace,panel:panelTrace};
  report.negativeControl=null;

  assert.deepEqual(report.errors,[]);assert.deepEqual(report.externalRequests,[]);
  report.status='passed';console.log('PASS '+report.cases.length+' native receipt, stale event, relay, expiry, stop and visibility checks');
}catch(error){report.status='failed';report.error=error.message;throw error}
finally{
  if(browser)await browser.close();await new Promise(resolve=>server.close(resolve));
  fs.writeFileSync(path.join(output,'report.json'),JSON.stringify(report,null,2)+'\n');
}
