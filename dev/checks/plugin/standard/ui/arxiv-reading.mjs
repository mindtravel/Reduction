import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';
import {openPreview,previewTaskActivity} from '../../../support/browser/playwright-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';

const {machine,location}=await readDocumentedMachine(new URL('../../../../../docs/plugin/standard/cards/arxiv-reading.md',import.meta.url),
  {section:'下载与阅读',labels:{AR01:'请求下载',AR02:'下载失败',AR03:'写入论文卡',AR04:'首次打开',AR05:'译文对应原页',AR06:'翻译失败',AR07:'普通重开'}});
const preview=await openPreview();
try{
  const page=await preview.newPage();
  await page.route('**/paper-test',route=>route.fulfill({contentType:'text/html',body:'<p style="break-after:page">Sample abstract one</p><p>Sample abstract two</p>'}));
  await page.goto(preview.origin+'/paper-test');
  const bytes=process.argv[2]?await readFile(process.argv[2]):await page.pdf();
  let attempts=0;
  await page.route('**/card-source/arxiv',route=>{
    assert.equal(route.request().headers()['x-reduction'],'1',location('AR01'));
    assert.equal(route.request().postData(),'1706.03762');
    return ++attempts===1?route.fulfill({status:503}):route.fulfill({contentType:'application/pdf',headers:{'X-Arxiv-Id':'1706.03762v7'},body:bytes});
  });
  await page.route('**/card-media/file/'+'a'.repeat(32),route=>route.fulfill({body:bytes,contentType:'application/pdf'}));
  await page.evaluate(async()=>{
    window.Android={
      cardWriteScope:()=>'b'.repeat(64),readCard:()=>'',
      stageCardAttachment:(name,type,raw)=>{window.staged=raw;return 'a'.repeat(32);},
      releaseCardAttachment:()=>true,
      submitCardWrite:raw=>{window.source=JSON.parse(raw).content;return JSON.stringify({status:'created',cardId:'c'.repeat(32)});},
      startPdfTranslation:raw=>{window.jobs++;window.blocks=JSON.parse(raw);
        const result=window.fail?{error:'fixture'}:{translations:window.blocks.map(()=>'模拟译文')};
        queueMicrotask(()=>window.dispatchEvent(new CustomEvent('reduction-card-job',{detail:{id:'job',result:JSON.stringify(result)}})));
        return 'job';},
      cancelPdfTranslation:()=>{}
    };
    window.jobs=0;
    const {importArxiv}=await import('/js/plugins/paperhelper-import.js');
    window.acquire=async input=>{const result=await importArxiv(input);window.comparison=result.comparison;return result;};
    const {mountCardPdfs}=await import('/js/features/cards/multilingual-pdf/pdf-inline-reader.js');
    window.mount=()=>{
      const frame=document.createElement('iframe');
      document.body.replaceChildren(frame);
      const doc=frame.contentDocument;
      doc.body.innerHTML=new DOMParser().parseFromString(window.source,'text/html').body.innerHTML;
      const comparison=window.comparison;window.comparison=undefined;
      mountCardPdfs(doc,{host:document.body,comparison,save:(_group,ref,details,pages)=>{window.saved={ref,count:pages.length};}});
    };
  });
  await assert.rejects(page.evaluate(()=>window.acquire('1706.03762')),/下载失败/);
  assert.equal(await page.evaluate(()=>window.staged),undefined,location('AR02'));
  const traces=[];
  for(const fail of [true,false]){
    await page.evaluate(async fail=>{
      window.fail=fail;
      await window.acquire('1706.03762');
      window.mount();
    },fail);
    assert.equal(await page.evaluate(()=>window.staged===undefined?0:atob(window.staged).length),bytes.length,location('AR03'));
    assert((await page.evaluate(()=>window.source)).includes('data-asset="a_'+'a'.repeat(32)+'"'));
    const reader=page.frameLocator('iframe');
    const trace=[['AR01','Loading'],['AR03','Saved'],['AR04','Translating']];
    if(fail){
      await reader.getByText(/翻译失败.*fixture/).waitFor({timeout:8000});
      const jobs=await page.evaluate(()=>window.jobs);
      assert.equal(jobs,1,location('AR04'));
      await page.evaluate(()=>window.mount());
      await reader.locator('.pdf-page').first().waitFor({state:'attached'});
      assert.equal(await page.evaluate(()=>window.jobs),jobs,location('AR07'));
      trace.push(['AR06','Saved'],['AR07','Saved']);
    }else{
      await page.waitForFunction(()=>window.saved,null,{timeout:65000});
      const saved=await page.evaluate(()=>window.saved);
      assert(saved.count>=2,location('AR05'));
      assert.equal(await reader.locator('.pdf-page').count(),saved.count);
      assert.equal(await reader.locator('.pdf-scroll').getAttribute('data-facing'),'true');
      await reader.getByRole('button',{name:'下一页'}).click();
      assert.equal(await reader.locator('.pdf-page:not([hidden])').getAttribute('data-page'),'2');
      console.log('pages',saved.count);
      trace.push(['AR05','Reading']);
    }
    traces.push(trace);
  }
  traces.push([['AR01','Loading'],['AR02','Ready']]);
  console.log(machine.verifyCoverage(traces.map(t=>t.map(([event,state])=>({event,state})))));
  await page.addInitScript(({settings,activity})=>{
    const observer=new MutationObserver(()=>{
      if(!document.documentElement)return;
      document.documentElement.classList.add('desktop-client');observer.disconnect();
    });
    observer.observe(document,{childList:true});
    const id='c'.repeat(32);
    let card;
    window.Android={
      loadSettings:()=>settings,agentActivity:()=>activity,loadHistory:()=>'[]',
      publicCardPrivacy:()=>'redact-private',voiceState:()=>'{"state":"IDLE"}',updateState:()=>'idle',
      getAppInfo:()=>'',pcConnected:()=>true,requestMicPermission:()=>{},
      listCards:()=>JSON.stringify(card?[{id,name:card.path,purpose:'',chars:card.content.length,
        updatedAt:1,locked:false,prompt:false}]:[]),
      readCard:key=>key===id?card?.content||'':'',cardWriteScope:()=>'b'.repeat(64),
      cardEditorSnapshot:key=>key===id&&card?JSON.stringify({cardId:id,path:card.path,revision:'c'.repeat(64),scope:'b'.repeat(64),content:card.content}):'',
      stageCardAttachment:()=>'a'.repeat(32),releaseCardAttachment:()=>true,
      submitCardWrite:raw=>{card=JSON.parse(raw);return JSON.stringify({status:'created',cardId:id});},
      startPdfTranslation:()=>{window.requested=true;
        queueMicrotask(()=>window.dispatchEvent(new CustomEvent('reduction-card-job',{detail:{id:'job',result:'{"error":"fixture"}'}})));
        return 'job';},
      cancelPdfTranslation:()=>{}
    };
  },{settings:JSON.stringify(previewSettings()),activity:previewTaskActivity()});
  await page.route('**/tool-plugins',route=>route.fulfill({json:{plugins:[]}}));
  await page.route('**/task-harness',route=>route.fulfill({json:{providers:[]}}));
  page.setDefaultTimeout(8000);
  await page.goto(preview.origin,{waitUntil:'networkidle'});
  await page.click('#settingsBtn');
  await page.click('#settings-page-tab-1');
  await page.click('input[name="pluginGroup"][value="tools"]');
  await page.locator('#nativeTools summary').filter({hasText:'PaperHelper'}).click();
  await page.fill('[data-arxiv-id]','1706.03762');
  await page.click('[data-arxiv-read]');
  await page.waitForFunction(()=>window.requested);
  assert.equal(attempts,4);
  console.log('PaperHelper → arXiv → card reader');
}finally{await preview.close();}
