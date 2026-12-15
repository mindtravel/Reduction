import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';
import {installPreviewCardWrites} from '../../../support/browser/card-write-fixture.mjs';
import {openPreview,previewTaskActivity} from '../../../support/browser/playwright-fixture.mjs';
import {installTaskPreviewFixture} from '../tasks/task-preview-fixture.mjs';
const preview=await openPreview();
try {
 const page=await preview.newPage({viewport:{width:1050,height:840}});
 page.setDefaultTimeout(6500);
 page.on('pageerror',e=>console.log('error',e.message.slice(0,160)));
 const html=process.argv[2]?await readFile(process.argv[2]):Buffer.from('<script>const slides=[{"draw":"node(\'主助手\',1,2)"}];\n</script>');
 await page.route('**/card-media/file/**',route=>route.fulfill({body:html,contentType:'application/octet-stream'}));
 await page.addInitScript(({settings,activity})=>{

   window.__cards={'演示':{purpose:'',text:'<!doctype html><html><body><p></p></body></html>'}};
   window.Android={loadSettings:()=>JSON.stringify(settings),loadHistory:()=>'[]',voiceState:()=>'{"state":"IDLE"}',
    canShareCard:()=>!window.privateCard,agentActivity:()=>activity,pcConnected:()=>true,updateState:()=>'idle',getAppInfo:()=>'',
    stageCardAttachment:(_n,_t,raw)=>{window.size=atob(raw).length;return 'a'.repeat(32);},
    releaseCardAttachment:()=>true,importCard:s=>s};
 },{settings:previewSettings(),activity:previewTaskActivity()});
 await page.addInitScript(installPreviewCardWrites);
 await page.addInitScript(() => {
   const submit = window.Android.submitCardWrite;
   window.__slideWrites = [];
   window.Android.submitCardWrite = raw => {
     const request = JSON.parse(raw);
     const reply = submit(raw);
     const receipt = JSON.parse(reply);
     window.__slideWrites.push({action:request.action, revision:request.revision,
       status:receipt.status, replyRevision:receipt.revision});
     return reply;
   };
 });
 await page.addInitScript(installTaskPreviewFixture);
 const open=async()=>{
   await page.goto(preview.origin+'/?capture=1',{waitUntil:'networkidle'});
   await page.locator('#tabCards').click();
   await page.evaluate(async()=>{const cards=await import('/js/features/cards/cards.js');cards.openDocument({kind:'card',name:'演示'});});
 };
 await open();
 const upload=page.waitForEvent('filechooser');
 await page.locator('#cardPdf').click();
 await (await upload).setFiles({name:'演示.html',mimeType:'text/html',buffer:html});
 const f=page.frameLocator('#cardBody iframe');
 const label=t=>f.getByText(t,{exact:true}).first();
 await label('主助手').click();
 assert.equal(await page.evaluate(()=>window.size),html.length);
 await f.getByLabel('选中文字').fill('总协调');
 await f.getByText('应用',{exact:true}).click();
 await page.waitForFunction(()=>window.__cards['演示'].text.includes('总协调'));
 const original=await page.evaluate(()=>window.__cards['演示'].text);
 assert(original.length<750&&original.includes('data-slides'));
 const firstSlideWrite = await page.evaluate(()=>window.__slideWrites.filter(row=>row.status==='saved').at(-1));
 assert.equal(firstSlideWrite.action,'save');
 assert(/^[0-9a-f]{64}$/.test(firstSlideWrite.revision),'slide edit did not send a baseline revision');
 await open();
 await label('总协调').waitFor();
 if(process.argv[2]){
   const number=f.getByLabel('页码');
   assert.equal(await number.inputValue(),'18');
   await label('讲稿').click();
   await f.getByText(/口播/).first().waitFor();
   await label('讲稿').click();
   await page.emulateMedia({reducedMotion:'reduce'});
   const result=await number.evaluate(field=>{
     const root=field.closest('section');
     const times=[];
     function jump(n){
       field.value=String(n);
       const start=performance.now();
       field.dispatchEvent(new Event('change',{bubbles:true}));
       const svg=root.querySelector('svg');
       if(!svg?.getBoundingClientRect().width||svg.querySelector('image:not([href])'))throw Error('missing drawing '+n);
       times.push(performance.now()-start);
     }
     for(let i=0;i<30;i++)jump((i%25)+1);
     const animations=root.getAnimations({subtree:true}).length;
     jump(18);
     times.pop();times.sort((a,b)=>a-b);
     return {samples:times.length,median:times[14],p95:times[28],animations};
   });
   assert.equal(result.animations,0);
   assert.equal(await page.evaluate(()=>window.__cards['演示'].text),original);
   console.log('slide change ms',result);
   await page.emulateMedia({reducedMotion:'no-preference'});
   await label('下一页').click();
   assert(await number.evaluate(n=>n.closest('section').getAnimations({subtree:true}).length>0));
   await label('上一页').click();
   await number.evaluate(n=>Promise.all(n.closest('section').getAnimations({subtree:true}).map(a=>a.finished)));
 }
 if(process.argv[3])await page.screenshot({path:process.argv[3]});
 assert.equal(await f.getByRole('button',{name:'另存 HTML',exact:true}).count(),0);
 await label('总协调').click();
 await f.getByLabel('选中文字').fill('第二次改写');
 await label('应用').click();
 await page.waitForFunction(()=>window.__cards['演示'].text.includes('第二次改写'));
 const secondSlideWrite=await page.evaluate(()=>window.__slideWrites.filter(row=>row.status==='saved').at(-1));
 assert.equal(secondSlideWrite.revision,firstSlideWrite.replyRevision,'slide edit did not use the receipt revision');
 assert.deepEqual(page.previewErrors,[]);
 console.log('PASS import → edit → persist → reload → edit');
}finally{await preview.close();}
