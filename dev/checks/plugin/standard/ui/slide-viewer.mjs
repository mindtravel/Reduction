import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';
import {openPreview} from '../../../support/browser/playwright-fixture.mjs';
import {applySlideChanges} from '../../../../../plugin/standard/cards/ui/slide-editing.js';

const {machine,location}=await readDocumentedMachine(new URL('../../../../../docs/plugin/standard/cards/slide-editing.md',import.meta.url),
 {section:'打开和翻页',labels:{DV01:'打开指定页',DV02:'原件不可用',DV03:'重试成功',DV04:'翻页',DV05:'选择文字',DV06:'修改写进卡片草稿',DV07:'切页取消等待',DV08:'版本变化保留输入'}});
const slides=Array.from({length:25},(_,i)=>({draw:"node('主助手',1,2)",note:'讲稿'+i}));
const drawings=slides.map(()=>'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1280 720"><text x="60" y="120" font-size="60" data-slot="0" onclick="alert(0)">主助手</text><image href="https://invalid.test/a"/><script>alert(1)</script></svg>');
const html=process.argv[2]?await readFile(process.argv[2],'utf8'):'<script>const slides='+JSON.stringify(slides)+';\nthrow Error("injected")</script>\n<script type="application/json" id="card-pages">'+JSON.stringify({drawings,start:18}).replaceAll('<','\\u003c')+'</script>';
const preview=await openPreview();
try{
 const page=await preview.newPage({viewport:{width:960,height:840}});
 await page.route('**/deck-test',route=>route.fulfill({contentType:'text/html',body:'<main></main>'}));
 let missing=true;
 await page.route('**/card-media/file/**',route=>route.fulfill(missing?{status:404}:{body:html,contentType:'application/octet-stream'}));
 await page.goto(preview.origin+'/deck-test');
 await page.evaluate(async()=>{
  const {mountSlides}=await import('/js/features/cards/slide-viewer.js');
  window.Android={
   startCardRewrite:input=>{window.request=JSON.parse(input);return 'job';},
   cancelCardRewrite:()=>{window.released=true;}
  };
  window.completeJob=result=>window.dispatchEvent(new CustomEvent('reduction-card-job',{detail:{id:'job',result:JSON.stringify(result)}}));
  window.source='<section data-card-attachment-block data-slides><a data-asset="a_'+'a'.repeat(32)+'">演示.html</a></section>';
  window.mount=()=>{
    const frame=document.createElement('iframe');
    frame.setAttribute('sandbox','allow-same-origin');
    frame.style.cssText='width:920px;height:810px';
    document.querySelector('main').replaceChildren(frame);
    const doc=frame.contentDocument;
    doc.body.innerHTML=window.source;
    mountSlides(doc,{save:change=>{
      if(window.stale)throw Error('版本已变化');
      const source=new DOMParser().parseFromString(window.source,'text/html');
      change(source);window.source=source.body.innerHTML;
    },canShare:()=>true});
  };
  window.mount();
 });
 const f=page.frameLocator('iframe');
 const button=name=>f.getByRole('button',{name,exact:true});
 const current=()=>f.locator('[data-slide-number]').inputValue({timeout:5000});
 const select=text=>f.locator('svg text[data-slot]').filter({hasText:text}).first().click({timeout:5000});
 const field=f.getByLabel('选中文字');
 await button('重试').waitFor({timeout:4000});
 missing=false;
 await button('重试').click();
 assert.equal(await current(),'18',location('DV03'));
 assert.equal(await f.locator('svg [onclick],svg script,svg image[href^=http]').count(),0);
 await button('下一页').click();
 assert.equal(await current(),'19',location('DV04'));
 await button('上一页').click();
 if(process.argv[3])await page.screenshot({path:process.argv[3]});
 await select('主助手');
 assert.equal(await field.inputValue(),'主助手',location('DV05'));
 await field.fill('总协调');
 await page.evaluate(()=>window.stale=true);
 await button('应用').click();
 assert.equal(await field.inputValue(),'总协调',location('DV08'));
 assert(!(await page.evaluate(()=>window.source)).includes('总协调'));
 await page.evaluate(()=>window.stale=false);
 await button('应用').click();
 const saved=await page.evaluate(()=>window.source);
 assert(saved.includes('总协调')&&saved.length<500,location('DV06'));
 await page.evaluate(()=>window.mount());
 assert.equal(await current(),'18',location('DV01'));
 await select('总协调');
 await f.getByLabel('修改要求').fill('换个说法');
 await button('AI 修改').click();
 await page.waitForFunction(()=>window.request);
 assert.deepEqual(await page.evaluate(()=>window.request),{text:'总协调',instruction:'换个说法'});
 await button('下一页').click();
 await page.waitForFunction(()=>window.released);
 assert.equal(await page.evaluate(()=>window.source),saved,location('DV07'));
 await button('上一页').click();
 await page.evaluate(()=>window.request=null);
 await select('总协调');
 await f.getByLabel('修改要求').fill('换个说法');
 await button('AI 修改').click();
 await page.waitForFunction(()=>window.request);
 await page.evaluate(()=>window.completeJob({text:'修改结果'}));
 await page.waitForFunction(()=>window.source.includes('修改结果'),undefined,{timeout:4000});
 await button('撤销').click();
 assert.equal(await page.evaluate(()=>window.source),saved);
 await button('重做').click();
 assert((await page.evaluate(()=>window.source)).includes('修改结果'));
 const timedOut=await page.evaluate(async()=>{
  const {waitForCardJob}=await import('/js/features/cards/card-job.js');
  try {
   await waitForCardJob({start:'startCardRewrite',cancel:'cancelCardRewrite',input:{text:'总协调',instruction:'等不到'},timeoutMs:20,
    timeoutMessage:'改写超时，原文已保留',unavailable:'改写服务未就绪',invalid:'未能改写，请重试'});
   return null;
  }catch(e){return e.message;}
 });
 assert.equal(timedOut,'改写超时，原文已保留');
 assert.equal(await page.evaluate(()=>window.released),true);
 assert.deepEqual(page.previewErrors.filter(e=>!e.startsWith('404 /card-media/')),[]);
 const playback=`<!doctype html><html><body><main id="stage"></main><button id="next">下一页</button><script>const slides=${JSON.stringify([{draw:"node('主助手',1,2)"},{draw:"node('结束页',1,2)"}])};</script><script>let page=0;function draw(){document.getElementById("stage").textContent=slides[page].draw;}document.getElementById("next").onclick=()=>{page=(page+1)%slides.length;draw();};draw();</script></body></html>`;
 const exportedHtml=applySlideChanges(playback,[{page:1,index:0,original:'主助手',text:'总协调'}]);
 const exported=await preview.newPage();
 try{
  await exported.route('**/exported-slides.html',route=>route.fulfill({contentType:'text/html; charset=utf-8',body:exportedHtml}));
  await exported.goto(preview.origin+'/exported-slides.html');
  assert((await exported.locator('#stage').textContent()).includes('总协调'),location('DV04'));
  assert(exportedHtml.includes('下一页'),'playback program must be retained');
  await exported.getByRole('button',{name:'下一页'}).click();
  assert((await exported.locator('#stage').textContent()).includes('结束页'));
  await exported.getByRole('button',{name:'下一页'}).click();
  assert((await exported.locator('#stage').textContent()).includes('总协调'));
 }finally{await exported.close();}
 console.log(machine.verifyCoverage([[['DV02','Retry'],['DV03','Page'],['DV04','Page'],['DV05','Draft'],['DV08','Draft'],['DV06','Page']],
 [['DV01','Page'],['DV05','Draft'],['DV07','Page']]].map(trace=>trace.map(([event,state])=>({event,state})))));
}finally{await preview.close();}
