import assert from 'node:assert/strict';
import {execFile} from 'node:child_process';
import {mkdir} from 'node:fs/promises';
import {createRequire} from 'node:module';
import path from 'node:path';
import {promisify} from 'node:util';
import {setTimeout as delay} from 'node:timers/promises';
import {gazeModule} from '../../../fixtures/gaze-module.mjs';

const puppeteer = createRequire(new URL('../../package.json',import.meta.url))('puppeteer-core');
const execute = promisify(execFile);

export async function verifySyncedProviders(host, peerDir, java, classpath) {
  await mkdir(peerDir);
  const peer = action => execute(java,['-cp',classpath,'com.mindtravel.reduction.checks.desktopwindows.pairing.ProviderSyncPeer',peerDir,host.base,action],{timeout:45000});
  const manage = body => host.post('/chief/tool-plugins',body);
  const id = 'ext-sync-gaze';
  const manifest = {apiVersion:1,version:1,id,name:'Sync gaze fixture',description:'Synthetic camera',kind:'device',
    provider:{type:'gaze',wasm:Buffer.from(gazeModule()).toString('base64')}};
  await manage({action:'install',manifest});
  const installed=await manage({id,enabled:true});
  const epoch=installed.plugins.find(p=>p.id===id).epoch;
  assert(epoch);
  await peer('baseline');

  const browser=await puppeteer.launch({headless:true,executablePath:process.env.REDUCTION_TEST_BROWSER || process.env.CHROME_PATH || '/usr/bin/google-chrome',
    args:['--no-sandbox','--disable-dev-shm-usage','--use-fake-ui-for-media-stream','--use-fake-device-for-media-stream','--autoplay-policy=no-user-gesture-required']});
  const held=[];
  try {
    const page=await browser.newPage();
    page.setDefaultTimeout(15000);
    await page.evaluateOnNewDocument(()=>{
      const shell=new EventTarget();
      shell.postMessage=message=>{
        if (message==='gaze:panel') queueMicrotask(()=>shell.dispatchEvent(new MessageEvent('message',{data:{type:'gaze',kind:'visibility',visible:true}})));
      };
      window.chrome ??= {};
      window.chrome.webview=shell;
      window.syncSignals=[];
      window.cameraTracks=[];
      window.addEventListener('reduction-gaze-selection',event=>{
        window.syncSignals.push({...event.detail, stateAtReceipt:window.cameraTracks[0]?.readyState});
      });
      const capture=navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices);
      navigator.mediaDevices.getUserMedia=async options=>{
        const stream=await capture(options);
        window.cameraTracks.push(...stream.getVideoTracks());
        return stream;
      };
    });
    await page.goto(host.base,{waitUntil:'domcontentloaded'});
    await page.waitForSelector('#splash',{hidden:true});
    if (await page.$eval('#settingsSheet',el=>el.classList.contains('hidden'))) await page.click('#settingsBtn');
    await page.click('[aria-controls="cameraDebugSettings"]');
    await page.waitForFunction(id=>document.querySelector('[data-gaze-provider]').value===id,{},id);
    await page.click('[data-gaze-start]');
    await page.waitForSelector('[data-gaze-calibration-step]',{visible:true});
    await page.waitForFunction(()=>window.cameraTracks.length===1 && window.cameraTracks[0].readyState==='live');

    const gazeWorkers=()=>page.workers().filter(worker=>worker.url().endsWith('/gaze/wasm-gaze-worker.js'));
    assert.equal(gazeWorkers().length,1);
    // Hold the catalogue refresh. Only the shipped /events receiver can revoke this running session.
    await page.setRequestInterception(true);
    page.on('request',request=>{
      if (request.url().endsWith('/chief/tool-plugins') && request.postData()==='{}') held.push(request);
      else return request.continue();
    });
    await page.evaluate(()=>{window.syncSignals.length=0;});
    await peer('update');
    await page.waitForFunction((id,epoch)=>window.syncSignals.some(s=>s.id===id && s.epoch===epoch),{},id,epoch);
    assert.equal(await page.evaluate(()=>window.cameraTracks[0].readyState),'live');
    const old=(await manage({})).plugins.find(p=>p.id===id);
    assert.deepEqual([old.version,old.libraryVersion,old.epoch,old.locallyEnabled],[1,2,epoch,true]);
    await assert.rejects(host.call('projectPublicCard',['<card-private>hidden</card-private>']));
    assert.equal(await host.call('projectPublicCard',['plain']),'plain');

    await peer('revoke');
    await page.waitForFunction(()=>window.syncSignals.some(s=>s.id==='' && s.epoch==='' && s.stateAtReceipt==='live') &&
      window.cameraTracks[0].readyState==='ended');
    for (let i=0; gazeWorkers().length && i<100; i++) await delay(50);
    assert.equal(gazeWorkers().length,0);
    assert.equal(await page.evaluate(()=>window.cameraTracks.length),1);
    assert(held.length>0,'The stopped session must not rely on a successful provider poll');
    const entries=(await manage({})).plugins;
    assert(entries.some(p=>p.id===id && p.locallyEnabled && !p.enabled));
    assert(entries.some(p=>p.id==='ext-peer-gaze' && p.sharedOnly && !p.enabled));
    await assert.rejects(host.call('projectPublicCard',['ordinary internal text']));
    console.log('PASS sealed peer update stayed uninstalled, remote privacy selection applied, real desktop SSE revoked the active camera with polling held and missing privacy blocked public output');
  } finally {
    await Promise.allSettled(held.map(request=>request.abort()));
    await browser.close();
  }
}
