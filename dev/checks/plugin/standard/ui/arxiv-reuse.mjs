import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';
import {openPreview} from '../../../support/browser/playwright-fixture.mjs';

const {machine,location}=await readDocumentedMachine(new URL('../../../../../docs/plugin/standard/cards/arxiv-reading.md',import.meta.url),
  {section:'再次打开同一篇论文',labels:{
    PR01:'请求论文',PR02:'合并并发请求',PR03:'新版本首次导入',PR04:'重复点击对照',PR05:'保存译文',
    PR06:'核对通过',PR07:'复用已存译文',PR08:'同名卡或原件异常',PR09:'个人库已切换',PR10:'插件已关闭'
  }});
const preview=await openPreview();
try{
  const page=await preview.newPage();
  page.setDefaultTimeout(7000);
  await page.route('**/reuse-test',r=>r.fulfill({contentType:'text/html',body:'<p>Test abstract</p>'}));
  await page.goto(preview.origin+'/reuse-test');
  const pdf=await page.pdf();
  const hash=createHash('sha256').update(pdf).digest('hex');
  let calls=0,downloads=0,mode='new';
  await page.route('**/card-source/arxiv',async r=>{
    calls++;
    const headers={'X-Arxiv-Id':'1706.03762v7'};
    if(mode==='new'){
      downloads++;
      return r.fulfill({contentType:'application/pdf',headers,body:pdf});
    }
    if(mode==='switch')await page.evaluate(()=>window.scope='e'.repeat(64));
    if(mode==='denied'||mode==='conflict')return r.fulfill({status:mode==='denied'?403:409});
    return r.fulfill({headers,json:{cardId:'c'.repeat(32),name:'论文精读/arXiv 1706.03762v7'}});
  });
  await page.route('**/card-media/file/'+'a'.repeat(32),r=>r.fulfill({body:pdf,contentType:'application/pdf'}));
  await page.evaluate(async()=>{
    window.stats={writes:0,jobs:0,stages:0};
    window.scope='b'.repeat(64);
    window.Android={
      cardWriteScope:()=>window.scope,readCard:()=>'',
      stageCardAttachment:()=>{stats.stages++;return 'a'.repeat(32);},releaseCardAttachment:()=>true,
      submitCardWrite:raw=>{stats.writes++;window.source=JSON.parse(raw).content;return JSON.stringify({status:'created',cardId:'c'.repeat(32)});},
      startPdfTranslation:input=>{stats.jobs++;window.blocks=JSON.parse(input);
        const id='job-'+stats.jobs, result={translations:window.blocks.map(()=>'模拟译文')};
        if(window.finish)queueMicrotask(()=>window.dispatchEvent(new CustomEvent('reduction-card-job',{detail:{id,result:JSON.stringify(result)}})));
        else window.pendingJob={id,result};
        return id;},
      cancelPdfTranslation:()=>{}
    };
    const {importArxiv}=await import('/js/plugins/paperhelper-import.js');
    window.acquire=()=>importArxiv('1706.03762');
    window.completePending=()=>{const p=window.pendingJob;window.pendingJob=null;if(p)window.dispatchEvent(new CustomEvent('reduction-card-job',{detail:{id:p.id,result:JSON.stringify(p.result)}}));};
    const {mountCardPdfs}=await import('/js/features/cards/multilingual-pdf/pdf-inline-reader.js');
    window.mount=comparison=>{
      const frame=document.createElement('iframe');
      document.body.replaceChildren(frame);
      const authored=new DOMParser().parseFromString(window.source,'text/html');
      frame.contentDocument.body.innerHTML=authored.body.innerHTML;
      mountCardPdfs(frame.contentDocument,{host:document.body,comparison,save:(_group,ref,details)=>{
        authored.querySelector('section').append(details.cloneNode(true));
        window.source=authored.documentElement.outerHTML;
        window.saved=ref;
      }});
    };
  });
  const [first,again]=await page.evaluate(()=>Promise.all([window.acquire(),window.acquire()]));
  assert.deepEqual(first,again,location('PR02'));
  assert.equal(calls,1,location('PR02'));
  assert((await page.evaluate(()=>window.source)).includes(hash),location('PR03'));
  await page.evaluate(comparison=>window.mount(comparison),first.comparison);
  const frame=page.frameLocator('iframe');
  await page.waitForFunction(()=>window.stats.jobs===1);
  await frame.locator('[data-pdf-mode=compare]').click();
  await page.evaluate(()=>{window.finish=true;window.completePending();});
  await page.waitForFunction(()=>window.saved);
  mode='saved';
  const reused=await page.evaluate(()=>window.acquire());
  assert.equal(reused.id,first.id,location('PR06'));
  assert.equal(reused.comparison,undefined);
  await page.evaluate(()=>window.mount());
  await frame.locator('.pdf-scroll[data-facing=true]').waitFor();
  await frame.locator('[data-pdf-mode=compare]').click();
  const paths=[['01','02','03','04','05'],['01','06','07']];
  for(const [state,edge,expected] of [['conflict','08',/同名/],['switch','09',/个人库/],['denied','10',/启用/]]){
    mode=state;
    await assert.rejects(page.evaluate(()=>window.acquire()),expected,location('PR'+edge));
    paths.push(['01',edge]);
  }
  assert.equal(downloads,1);
  assert.deepEqual(await page.evaluate(()=>window.stats),{writes:1,jobs:1,stages:1},location('PR07'));
  const states=['','Checking','Checking','Translating','Translating','Reading','Existing','Reading','Conflict','Conflict','Conflict'];
  console.log(machine.verifyCoverage(paths.map(path=>path.map(n=>({event:'PR'+n,state:states[Number(n)]})))));
}finally{await preview.close();}
