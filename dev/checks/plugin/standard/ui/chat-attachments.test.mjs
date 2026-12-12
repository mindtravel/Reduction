import assert from 'node:assert/strict';
import test from 'node:test';
import {openPreview, previewTaskActivity} from '../../../support/browser/browser-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';

const encoded = (name, mediaType, bytes) => ({name, mediaType, base64:Buffer.from(bytes).toString('base64')});
const png = encoded('原图.png','image/png',Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAQAAAAECAIAAAAmkwkpAAAAE0lEQVR4nGMM7bjLAANMcBZeDgBW0AHC4KytUgAAAABJRU5ErkJggg==','base64'));

async function fixture(t) {
  const preview = await openPreview({sourceAssets:process.env.REDUCTION_TEST_SOURCE_ASSETS === '1'});
  t.after(() => preview.close());
  const page = await preview.newPage();
  await page.evaluateOnNewDocument(({settings,activity}) => {
    window.attachmentHost = {accepted:false,calls:[]};
    window.Android = {
      loadSettings:()=>JSON.stringify(settings),loadHistory:()=> '[]',listCards:()=> '[]',
      cardSourceShortcuts:()=> '[]',agentActivity:()=>activity,voiceState:()=>JSON.stringify({state:'IDLE'}),
      hasMicPermission:()=>true,
      submitPictures:(text,payload)=>{window.attachmentHost.calls.push({text,payload});return window.attachmentHost.accepted;}
    };
  }, {settings:previewSettings(),activity:previewTaskActivity()});
  await page.goto(preview.origin+'/?capture=1',{waitUntil:'load'});
  await page.evaluate(async()=>{(await import('/js/ui/ui.js')).showTextMode();});
  async function drop(files, wait=true) {
    await page.evaluate(files=>{
      const transfer=new DataTransfer();
      for(const file of files) {
        const bytes=file.base64===undefined?new Uint8Array(file.size).fill(file.fill??0):Uint8Array.from(atob(file.base64),c=>c.charCodeAt(0));
        transfer.items.add(new File([bytes],file.name,{type:file.mediaType||''}));
      }
      document.querySelector('.composer').dispatchEvent(new DragEvent('drop',{bubbles:true,cancelable:true,dataTransfer:transfer}));
    },files);
    if(wait)await ready();
  }
  async function ready() {
    await page.waitForFunction(async()=>!(await import('/js/core/state.js')).state.loadingAttachments);
  }
  async function attachments() {
    return page.evaluate(async()=>{
      const {state}=await import('/js/core/state.js');
      return state.pictures.map(({name,mediaType,base64,byteLength,url})=>({name,mediaType,base64,byteLength,preview:Boolean(url)}));
    });
  }
  return {page,drop,ready,attachments};
}

test('whole PDF, binary and duplicate filenames retain original bytes; small PNG keeps its type and preview',async t=>{
  const f=await fixture(t);
  const scan=encoded('扫描.pdf','application/pdf',Buffer.concat([Buffer.from('%PDF-1.7\n/Count 50 /Subtype /Image\n'),Buffer.from([0,255,137,0,10])]));
  const binary=encoded('同名.bin','',Buffer.from([0,255,1,128,13,10]));
  const other=encoded('同名.bin','application/octet-stream',Buffer.from([1,0,254,127]));
  await f.drop([scan,binary,other,png]);
  const actual=await f.attachments();
  assert.deepEqual(actual.map(({name,mediaType,base64})=>({name,mediaType,base64})),
    [scan,{...binary,mediaType:'application/octet-stream'},other,png]);
  assert.deepEqual(actual.map(file=>file.byteLength),[scan,binary,other,png].map(file=>Buffer.from(file.base64,'base64').length));
  assert.deepEqual(actual.map(file=>file.preview),[false,false,false,true]);
  assert.equal(await f.page.$('#pdfPages'),null,'upload must not open or retain a PDF page-selection dialog');
  assert.equal(await f.page.$$eval('#pictureStrip img',images=>images.length),1);
  assert.deepEqual(await f.page.$$eval('#pictureStrip .attachment-name',items=>items.map(item=>item.textContent)),['扫描.pdf','同名.bin','同名.bin']);
  await f.drop([encoded('第五份.txt','text/plain','not silently added')]);
  assert.deepEqual(await f.attachments(),actual);
  assert(await f.page.evaluate(()=>document.body.textContent.includes('其余文件未添加')));
  assert.deepEqual(await f.page.evaluate(()=>window.attachmentHost.calls),[],'selecting attachments must not submit a message');
});

test('concurrent drops preserve order, block sending while reading, and retain all original payloads after host rejection',async t=>{
  const f=await fixture(t);
  await f.page.evaluate(()=>{
    const read=File.prototype.arrayBuffer;
    window.attachmentReads=[];
    File.prototype.arrayBuffer=function(){
      window.attachmentReads.push(this.name);
      if(this.name==='slow.bin')return new Promise((resolve,reject)=>{window.releaseAttachment=()=>read.call(this).then(resolve,reject);});
      if(this.name==='unreadable.bin')return Promise.reject(new DOMException('synthetic file read failure','NotReadableError'));
      return read.call(this);
    };
  });
  const first=encoded('slow.bin','application/octet-stream',[0,1,255]);
  const markdown=encoded('原文.MD','','\uFEFF# Raw\r\n<unchanged> 🐈');
  await f.drop([first],false);
  await f.page.waitForFunction(()=>typeof window.releaseAttachment==='function');
  await f.drop([markdown],false);
  assert.equal(await f.page.evaluate(async()=>(await import('/js/features/chat/chat.js')).sendText('read files')),false);
  assert.deepEqual(await f.page.evaluate(()=>window.attachmentHost.calls),[]);
  assert.deepEqual(await f.page.evaluate(()=>window.attachmentReads),['slow.bin']);
  await f.page.evaluate(()=>window.releaseAttachment());await f.ready();
  assert.deepEqual(await f.page.evaluate(()=>window.attachmentReads),['slow.bin','原文.MD']);
  const original=await f.attachments();
  assert.deepEqual(original.map(({name,mediaType,base64})=>({name,mediaType,base64})),[first,{...markdown,mediaType:'text/markdown'}]);
  await f.drop([encoded('unreadable.bin','application/octet-stream',[1])]);
  assert.deepEqual(await f.attachments(),original,'read failure must not alter already selected files');
  assert(await f.page.evaluate(()=>document.body.textContent.includes('读取失败，未添加')));
  assert.equal(await f.page.evaluate(async()=>(await import('/js/features/chat/chat.js')).sendText('read files')),false);
  assert.deepEqual(await f.attachments(),original);
  await f.page.evaluate(()=>{window.attachmentHost.accepted=true;});
  assert.equal(await f.page.evaluate(async()=>(await import('/js/features/chat/chat.js')).sendText('read files')),true);
  const calls=await f.page.evaluate(()=>window.attachmentHost.calls);
  assert.equal(calls.length,2);assert.deepEqual(calls[0],calls[1]);
  assert.deepEqual(JSON.parse(calls[1].payload),[first,{...markdown,mediaType:'text/markdown'}]);
  assert.deepEqual(await f.attachments(),[]);
});

test('100 MiB is an aggregate original-byte boundary; oversized files are rejected whole and can be retried after removal',async t=>{
  const f=await fixture(t);
  const half=50*1024*1024;
  await f.drop([{name:'一.bin',mediaType:'application/octet-stream',size:half,fill:137},
    {name:'二.bin',mediaType:'application/octet-stream',size:half,fill:255}]);
  const before=await f.page.evaluate(async()=>{
    const {state}=await import('/js/core/state.js');
    return state.pictures.map(p=>({name:p.name,bytes:atob(p.base64).length,first:atob(p.base64).charCodeAt(0),last:atob(p.base64).charCodeAt(atob(p.base64).length-1)}));
  });
  assert.deepEqual(before,[{name:'一.bin',bytes:half,first:137,last:137},{name:'二.bin',bytes:half,first:255,last:255}]);
  await f.drop([encoded('一字节.bin','application/octet-stream',[9])]);
  assert.equal(await f.page.$$eval('#pictureStrip button',items=>items.length),2);
  assert(await f.page.evaluate(()=>document.body.textContent.includes('100 MiB')));
  await f.page.click('#pictureStrip button');
  await f.drop([encoded('一字节.bin','application/octet-stream',[9])]);
  assert.deepEqual(await f.page.evaluate(async()=>(await import('/js/core/state.js')).state.pictures.map(p=>({name:p.name,bytes:p.byteLength}))),
    [{name:'二.bin',bytes:half},{name:'一字节.bin',bytes:1}]);
  await f.drop([{name:'过大.bin',mediaType:'application/octet-stream',size:100*1024*1024+1}]);
  assert.equal(await f.page.$$eval('#pictureStrip button',items=>items.length),2);
});
