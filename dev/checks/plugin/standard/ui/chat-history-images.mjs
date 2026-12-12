import assert from 'node:assert/strict';
import {mkdir,writeFile} from 'node:fs/promises';
import path from 'node:path';
import {fileURLToPath} from 'node:url';
import {openPreview} from '../../../support/browser/browser-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';

const pixel=Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jP1kAAAAASUVORK5CYII=','base64');
const attachmentHistory=[{id:'image-message',at:1,role:'user',content:'合成图片恢复测试',attachments:[
  {id:'failed-once',name:'failed.png',mime:'image/png'},
  {id:'still-loading',name:'loading.png',mime:'image/png'}
]}];
export async function checkHistoryImages({baseline=false,directory,kind='attachment'}={}) {
  const preview=await openPreview();
  assert(['attachment','markdown','html'].includes(kind));
  const failedUrl=preview.origin+'/message-original/image-message/failed-once';
  const loadingUrl=preview.origin+'/message-original/image-message/still-loading';
  const content=kind==='markdown'
    ? '正文图片测试\n\n![failed.png]('+failedUrl+')\n\n![loading.png]('+loadingUrl+')'
    : '正文图片测试 <img src="'+failedUrl+'" alt="failed.png"><img src="'+loadingUrl+'" alt="loading.png">';
  const history=kind==='attachment'?attachmentHistory:[{id:'image-message',at:1,role:'assistant',content}];
  const report={baseline,kind,passed:false,requests:{failed:0,loading:0},errors:[],checks:[]};
  const held=[];
  const success={status:200,contentType:'image/png',headers:{'Cache-Control':'no-store'},body:pixel};
  try {
    const context=await preview.browser.createBrowserContext();
    const page=await context.newPage();
    await page.setViewport({width:390,height:844,isMobile:true,hasTouch:true});
    page.on('pageerror',error=>report.errors.push(error.message));
    await page.setRequestInterception(true);
    page.on('request',request=>{
      const url=new URL(request.url());
      if(url.pathname==='/message-original/image-message/failed-once'){
        report.requests.failed++;
        request.respond(report.requests.failed===1?
          {status:503,contentType:'image/png',headers:{'Cache-Control':'no-store'},body:''}:success).catch(()=>{});
      } else if(url.pathname==='/message-original/image-message/still-loading'){
        report.requests.loading++;
        held.push(request);
      } else {
        const allowed=url.origin===preview.origin||['data:','blob:','about:'].includes(url.protocol);
        if(!allowed)report.errors.push('Unexpected external request '+url.origin);
        (allowed?request.continue():request.abort()).catch(()=>{});
      }
    });
    await page.evaluateOnNewDocument(({history,settings})=>{
      window.imageFixture={history,loadEvents:0};
      window.Android={loadSettings:()=>JSON.stringify(settings),loadHistory:()=>JSON.stringify(window.imageFixture.history),
        listCards:()=>'[]',hasMicPermission:()=>true,chatPageState:()=>true,recordChatDraft:()=>true};
    },{history,settings:previewSettings()});
    await page.goto(preview.origin+'/?capture=1&skin=white',{waitUntil:'domcontentloaded'});
    await page.waitForFunction(()=>window.Native&&document.querySelector('img[alt="failed.png"]')?.complete&&
      document.querySelector('img[alt="failed.png"]').naturalWidth===0);
    assert.equal(report.requests.failed,1);
    // The second image is deliberately held in flight at the actual network request.
    await page.waitForFunction(()=>document.querySelector('img[alt="loading.png"]')&&!document.querySelector('img[alt="loading.png"]').complete);
    assert.equal(report.requests.loading,1);
    await page.evaluate(()=>{
      window.imageFixture.loadingNode=document.querySelector('img[alt="loading.png"]');
      window.imageFixture.loadingNode.addEventListener('load',()=>window.imageFixture.loadEvents++);
      const text=document.createTreeWalker(document.querySelector('#messages .bubble'),NodeFilter.SHOW_TEXT).nextNode();
      document.getSelection().setBaseAndExtent(text,0,text,4);
      window.imageFixture.selected=document.getSelection().toString();
      window.Native.onHistoryChanged();
    });
    await page.waitForFunction(()=>document.querySelector('img[alt="failed.png"]').naturalWidth===1,{timeout:2000})
      .catch(error=>{if(error.name!=='TimeoutError')throw error;});
    report.afterRefresh=await page.evaluate(()=>({
      recovered:document.querySelector('img[alt="failed.png"]').naturalWidth===1,
      loadingNodeRetained:window.imageFixture.loadingNode===document.querySelector('img[alt="loading.png"]'),
      loadingStillPending:!document.querySelector('img[alt="loading.png"]').complete
    }));
    assert(report.afterRefresh.recovered,'An unchanged history refresh must retry a failed no-store image');
    assert.equal(report.requests.failed,2);
    report.checks.push('A failed no-store image is fetched again and decodes successfully');
    if(!baseline){
      assert(report.afterRefresh.loadingNodeRetained&&report.afterRefresh.loadingStillPending);
      assert.equal(report.requests.loading,1,'A history refresh must preserve an in-flight image request');
      report.checks.push('A different image still loading keeps its node and original request');
    }
    for(const request of held.splice(0))await request.respond(success).catch(()=>{});
    await page.waitForFunction(()=>document.querySelector('img[alt="loading.png"]').naturalWidth===1);
    if(!baseline){
      const observers=await page.evaluate(()=>({loads:window.imageFixture.loadEvents,
        selected:document.getSelection().toString(),expected:window.imageFixture.selected}));
      assert.equal(observers.loads,1);
      assert.equal(observers.selected,observers.expected);
      assert(observers.selected.length>0);
      report.checks.push('The original load observer and reader selection survive history refresh');
      const before={...report.requests};
      await page.evaluate(()=>window.Native.onHistoryChanged());
      await page.evaluate(()=>new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve))));
      assert.deepEqual(report.requests,before,'Successful images must not be requested again');
      assert(await page.evaluate(()=>window.imageFixture.loadingNode===document.querySelector('img[alt="loading.png"]')));
      report.checks.push('Successfully loaded images remain mounted without another request');
    }
    assert.deepEqual(report.errors,[]);
    report.passed=true;
  } catch(error){report.error=String(error);throw error;}
  finally{
    for(const request of held)await request.respond(success).catch(()=>{});
    await preview.close();
    if(directory){await mkdir(directory,{recursive:true});await writeFile(path.join(directory,kind==='attachment'?'chat-history-images.json':'chat-history-images-'+kind+'.json'),JSON.stringify(report,null,2)+'\n');}
    console.log(JSON.stringify(report));
  }
  return report;
}

if(process.argv[1]&&path.resolve(process.argv[1])===fileURLToPath(import.meta.url)) {
  const kindAt=process.argv.indexOf('--kind');
  await checkHistoryImages({directory:process.argv[2],baseline:process.argv.includes('--baseline'),kind:kindAt<0?'attachment':process.argv[kindAt+1]});
}
