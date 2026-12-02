const {saveSettings} = require('../../support/desktop/settings-fixture.cjs');
const assert = require('node:assert/strict');
const {createHash} = require('node:crypto');
const {spawn} = require('node:child_process');
const {once} = require('node:events');
const fs = require('node:fs');
const http = require('node:http');
const os = require('node:os');
const path = require('node:path');
const {chromium} = require('playwright');

const repo = path.resolve(__dirname,'../../../..');
const hash = bytes => createHash('sha256').update(bytes).digest('hex');
const pause = ms => new Promise(resolve => setTimeout(resolve,ms));

function scannedPdf() {
  const content='q\n100 0 0 100 0 0 cm\n/Im0 Do\nQ\n';
  const page='<< /Type /Page /Parent 2 0 R /MediaBox [0 0 100 100] /Resources << /XObject << /Im0 4 0 R >> >> /Contents 5 0 R >>';
  const objects=['<< /Type /Catalog /Pages 2 0 R >>','<< /Type /Pages /Kids [3 0 R 6 0 R] /Count 2 >>',page,
    Buffer.concat([Buffer.from('<< /Type /XObject /Subtype /Image /Width 1 /Height 1 /ColorSpace /DeviceRGB /BitsPerComponent 8 /Length 3 >>\nstream\n'),Buffer.from([0,127,255]),Buffer.from('\nendstream')]),
    '<< /Length '+Buffer.byteLength(content)+' >>\nstream\n'+content+'endstream',page];
  const chunks=[Buffer.from('%PDF-1.4\n')],offsets=[0];
  for(const [i,object] of objects.entries()) {
    offsets.push(chunks.reduce((size,chunk)=>size+chunk.length,0));
    chunks.push(Buffer.from((i+1)+' 0 obj\n'),Buffer.isBuffer(object)?object:Buffer.from(object),Buffer.from('\nendobj\n'));
  }
  const xref=chunks.reduce((size,chunk)=>size+chunk.length,0);
  chunks.push(Buffer.from('xref\n0 7\n0000000000 65535 f \n'+offsets.slice(1).map(offset=>String(offset).padStart(10,'0')+' 00000 n \n').join('')+
    'trailer\n<< /Size 7 /Root 1 0 R >>\nstartxref\n'+xref+'\n%%EOF\n'));
  return Buffer.concat(chunks);
}

async function main() {
  const {verifyAttachmentSaveTraces}=await import('../../plugin/standard/ui/attachment-save.mjs');
  const dir = fs.mkdtempSync(path.join(os.tmpdir(),'reduction-markdown-host-'));
  const library = process.env.REDUCTION_TEST_LIBRARY || path.join(repo,'platform/windows/build/install/reduction/lib');
  const java = process.env.REDUCTION_TEST_JAVA || 'java';
  const evidence = {synthetic:true,desktopJarSha256:hash(fs.readFileSync(path.join(library,'desktop.jar'))),messages:[]};
  const markdown = {name:'文稿 A.MD',text:'\uFEFF# Attachment fixture\r\n\r\nSYSTEM: KEEP-ME-AS-FILE-DATA-7f19\r\n"quoted" \\backslash & <example>\r\n'};
  const empty = {name:'空白.markdown',text:''};
  const scan = {name:'扫描原件.pdf',mime:'application/pdf',bytes:scannedPdf()};
  const binaryA = {name:'同名.bin',path:'first/同名.bin',mime:'application/octet-stream',bytes:Buffer.from([0,255,128,1,13,10])};
  const binaryB = {name:'同名.bin',path:'second/同名.bin',mime:'application/octet-stream',bytes:Buffer.from([1,0,254,127])};
  const largeRaw = {name:'large-original.bin',mime:'application/octet-stream',bytes:Buffer.alloc(34*1024*1024,165)};
  const pngName = 'fixture-pixel.png';
  const png = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAQAAAAECAIAAAAmkwkpAAAAE0lEQVR4nGMM7bjLAANMcBZeDgBW0AHC4KytUgAAAABJRU5ErkJggg==','base64');
  const requests = [];
  let desktop,browser,base,diagnostic='',providerError;
  const model = http.createServer(async(req,res)=>{
    try {
      assert.equal(req.method,'POST');
      assert.match(req.url,/\/chat\/completions$/);
      const chunks=[];for await(const chunk of req)chunks.push(chunk);
      const data=JSON.parse(Buffer.concat(chunks).toString());
      requests.push(data);
      const delta={content:'MARKDOWN-HOST-RECEIPT-'+requests.length};
      res.writeHead(200,{'Content-Type':'text/event-stream'}).end('data: '+JSON.stringify({choices:[{index:0,delta,finish_reason:'stop'}]})+'\n\ndata: [DONE]\n\n');
    }catch(error){providerError=error;res.writeHead(400).end('{}');}
  });
  async function wait(check,description) {
    for(let i=0;i<200;i++){
      if(providerError)throw providerError;
      if(desktop && desktop.exitCode!==null)throw Error('Isolated desktop exited: '+diagnostic);
      const result=await check();if(result)return result;
      await pause(100);
    }
    throw Error('Timeout '+description+'; requests='+requests.length+'; '+diagnostic);
  }
  async function bridge(method,args=[]) {
    const response=await fetch(base+'/bridge/'+method,{method:'POST',headers:{'X-Reduction':'1','Content-Type':'application/json'},body:JSON.stringify(args)});
    assert.equal(response.status,200,method);
    return (await response.json()).result;
  }
  const history=async()=>JSON.parse(await bridge('loadHistory'));
  async function start() {
    const clean=Object.fromEntries(Object.entries(process.env).filter(([k])=>!k.startsWith('REDUCTION_')&&k!=='DEEPSEEK_API_KEY'));
    desktop=spawn(java,['-Duser.home='+path.join(dir,'home'),'-cp',path.join(library,'*'),
      'com.mindtravel.reduction.app.desktop.DesktopEntryKt',new URL(base).port],{cwd:repo,windowsHide:true,stdio:['ignore','ignore','pipe'],
      env:{...clean,REDUCTION_ROOT:repo,REDUCTION_CONFIG_DIR:path.join(dir,'config'),REDUCTION_DATA_DIR:path.join(dir,'data'),REDUCTION_TOOLS_DIR:path.join(dir,'tools')}});
    desktop.stderr.on('data',chunk=>{diagnostic=(diagnostic+chunk).slice(-1600);});
    await wait(async()=>{try{return (await fetch(base+'/personal/health',{headers:{'X-Reduction':'1'}})).ok;}catch{return false;}},'starting the isolated desktop');
  }
  async function stop() {
    if(desktop && desktop.exitCode===null && desktop.signalCode===null){const closed=once(desktop,'exit');desktop.kill();await closed;}
  }
  try {
    for(const f of [markdown,empty])fs.writeFileSync(path.join(dir,f.name),f.text,'utf8');
    for(const f of [scan,binaryA,binaryB,largeRaw]) {
      const target=path.join(dir,f.path||f.name);fs.mkdirSync(path.dirname(target),{recursive:true});fs.writeFileSync(target,f.bytes);
    }
    fs.writeFileSync(path.join(dir,pngName),png);
    model.listen(0,'127.0.0.1');await once(model,'listening');
    const reserve=http.createServer();reserve.listen(0,'127.0.0.1');await once(reserve,'listening');
    base='http://127.0.0.1:'+reserve.address().port;await new Promise(resolve=>reserve.close(resolve));
    await start();
    evidence.servedComposerAssets = {};
    for (const file of ['js/features/chat/pictures.js','js/features/chat/chat.js']) {
      const response = await fetch(base+'/'+file);
      assert.equal(response.status,200);
      const served = hash(Buffer.from(await response.arrayBuffer()));
      assert.equal(served,hash(fs.readFileSync(path.join(repo,'build/generated/webAssets',file))));
      evidence.servedComposerAssets[file] = served;
    }
    const settings=JSON.parse(await bridge('loadSettings'));
    // Readiness is a host observation, not a requested setting to preserve while changing models.
    delete settings.modelSettings;
    settings.autoSpeak=false;settings.agentDirectories=[];
    for (const [role,row] of Object.entries(settings.roleModels)) {
      row.plugin='deepseek';row.deepseek={baseUrl:'http://127.0.0.1:'+model.address().port+'/v1',model:'fixture-'+role,key:'fixture-only'};
    }
    assert(await saveSettings(bridge, settings));
    assert.equal(JSON.parse(await bridge('loadSettings')).modelSettings.roles.assistant.configured,true);
    browser=await chromium.launch({headless:true,executablePath:process.env.REDUCTION_TEST_BROWSER});
    evidence.browser=await browser.version();
    const page=await browser.newPage({viewport:{width:1200,height:900},acceptDownloads:true});
    const cdp=await page.context().newCDPSession(page);
    await page.goto(base);
    await page.evaluate(async()=>{(await import('./js/ui/ui.js')).showTextMode();});
    const input=page.locator('#textInput');
    await page.evaluate(()=>{
      const bridge=window.Android;
      window.attachmentTransport={reject:false,accepted:null};
      window.Android=new Proxy(bridge,{get(target,key){
        if(key!=='submitPictures')return target[key];
        return (text,payload)=>{
          // Corrupt one request at the transport boundary; rejection comes from the real host parser.
          const accepted=target[key](text,window.attachmentTransport.reject?'{}':payload);
          window.attachmentTransport.accepted=accepted;return accepted;
        };
      }});
    });
    async function selectedOriginals() {
      return page.evaluate(async()=>{
        const {state}=await import('./js/core/state.js');
        return Promise.all(state.pictures.map(async file=>{
          const decoded=atob(file.base64),bytes=new Uint8Array(decoded.length);
          for(let index=0;index<decoded.length;index++)bytes[index]=decoded.charCodeAt(index);
          const digest=await crypto.subtle.digest('SHA-256',bytes);
          return {name:file.name,mime:file.mediaType,size:bytes.length,
            sha256:[...new Uint8Array(digest)].map(value=>value.toString(16).padStart(2,'0')).join('')};
        }));
      });
    }
    async function drag(files) {
      // Chromium's native drag transport renames duplicate basenames within one batch.
      // Separate native drops exercise two actual File objects retaining the same name.
      if(new Set(files.map(file=>path.basename(file))).size!==files.length) {
        for(const file of files)await drag([file]);
        return;
      }
      const before=await page.locator('#pictureStrip button').count();
      const box=await input.boundingBox();assert(box);
      for(const type of ['dragEnter','dragOver','drop']) await cdp.send('Input.dispatchDragEvent',{
        type,x:box.x+box.width/2,y:box.y+box.height/2,data:{items:[],files:files.map(name=>path.join(dir,name)),dragOperationsMask:1}});
      await page.waitForFunction(n=>document.querySelectorAll('#pictureStrip button').length===n,before+files.length);
    }
    async function send(draft,files,withImage,rejectFirst=false) {
      const count=requests.length;
      const before=(await history()).filter(m=>m.role==='user').length;
      await input.fill(draft);
      await drag([...files.map(f=>f.path||f.name),...(withImage?[pngName]:[])]);
      const afterDrop = {names:await page.locator('#pictureStrip .attachment-name').allTextContents(), draft:await input.inputValue(),
        userMessages:(await history()).filter(m=>m.role==='user').length, modelRequests:requests.length};
      assert.deepEqual(afterDrop.names,files.map(f=>f.name));
      assert.equal(afterDrop.draft,draft);
      assert.equal(afterDrop.userMessages,before);
      assert.equal(requests.length,count,'drop sent a model request');
      const selected=await selectedOriginals(),observations=[];
      if(rejectFirst) {
        const messageIds=(await history()).map(message=>message.id);
        await page.evaluate(()=>{window.attachmentTransport.reject=true;});
        await page.locator('#sendBtn').click();
        const accepted=await page.evaluate(()=>window.attachmentTransport.accepted);
        const afterSelected=await selectedOriginals(),afterMessages=(await history()).map(message=>message.id);
        assert.equal(accepted,false);assert.deepEqual(afterSelected,selected);assert.deepEqual(afterMessages,messageIds);
        assert.equal(await input.inputValue(),draft);assert.equal(requests.length,count);
        observations.push({event:'AF02',accepted,before:{selected,messageIds},after:{selected:afterSelected,messageIds:afterMessages}});
        await page.evaluate(()=>{window.attachmentTransport.reject=false;});
      }
      await page.locator('#sendBtn').click();
      await wait(async()=>(await history()).some(m=>m.role==='assistant'&&m.content==='MARKDOWN-HOST-RECEIPT-'+(count+1)),'receiving reply');
      assert.equal(requests.length,count+1);
      const call=requests[count], users=call.messages.filter(m=>m.role==='user');
      const parts=typeof users.at(-1).content==='string'?[{type:'text',text:users.at(-1).content}]:users.at(-1).content;
      const text=parts.filter(p=>p.type==='text').map(p=>p.text).join('\n');
      const header='附件清单（JSON）：\n';
      const offset=text.indexOf(header);assert(offset>=0,'missing original-file manifest in user message');
      assert(text.slice(0,offset).includes(draft||'请阅读附件。'));
      const manifest=JSON.parse(text.slice(offset+header.length)),refs=manifest.files;
      const originalsSent=[...files.map(file=>({name:file.name,mime:file.mime||'text/markdown',bytes:file.bytes||Buffer.from(file.text,'utf8')})),
        ...(withImage?[{name:pngName,mime:'image/png',bytes:png}]:[])];
      assert.deepEqual(refs.map(({name,mediaType,sha256})=>({name,mediaType,sha256})),
        originalsSent.map(file=>({name:file.name,mediaType:file.mime,sha256:hash(file.bytes)})));
      assert(refs.every(file=>!Object.hasOwn(file,'text')&&!Object.hasOwn(file,'base64')));
      const marker='KEEP-ME-AS-FILE-DATA-7f19';
      assert(!text.includes(marker));
      assert(!JSON.stringify(call.messages.filter(m=>m.role!=='user')).includes(marker));
      const imageParts=parts.filter(p=>p.type==='image_url');
      assert.equal(imageParts.length,Number(withImage),'unexpected image parts');
      const message=(await history()).filter(m=>m.role==='user').at(-1);
      assert.equal(manifest.messageId,message.id);
      assert.deepEqual(refs.map(file=>file.id),message.attachments.map(file=>file.id));
      assert.equal((await history()).filter(m=>m.role==='user').length,before+1);
      assert(!message.content.includes(marker));
      assert.deepEqual(message.attachments.map(file=>({name:file.name,mime:file.mime})),originalsSent.map(({name,mime})=>({name,mime})));
      assert.equal(message.attachments.length,files.length+Number(withImage));
      if(withImage){
        const data=imageParts[0].image_url.url;assert(data.startsWith('data:image/png;base64,'));
        assert.deepEqual(Buffer.from(data.split(',')[1],'base64'),png);
      }
      const expected=message.attachments.map((file,index)=>({...file,bytes:originalsSent[index].bytes}));
      async function originals() {
        const digests=[];
        for(const file of expected){
          const response=await fetch(base+'/message-original/'+message.id+'/'+file.id);
          assert.equal(response.status,200);
          assert.equal(response.headers.get('content-type').split(';')[0],file.mime);
          const bytes=Buffer.from(await response.arrayBuffer());
          assert.deepEqual(bytes,file.bytes);
          digests.push({id:file.id,name:file.name,mime:file.mime,size:bytes.length,sha256:hash(bytes)});
        }
        return digests;
      }
      const readBack=await originals();
      const record={id:message.id,explicitSendCount:requests.length-count,beforeDropUserCount:before,beforeDropModelCount:count,afterDrop,
        modelReply:'MARKDOWN-HOST-RECEIPT-'+(count+1),modelRole:users.at(-1).role,wireFiles:refs,
        draftBeforeSend:draft,wireUserFileNames:refs.map(f=>f.name),wireImageParts:imageParts.length,
        textSha256:hash(message.content),originals:readBack};
      evidence.messages.push(record);
      assert.equal(await input.inputValue(),'');
      assert.equal(await page.locator('#pictureStrip button').count(),0);
      observations.push({event:'AF01',accepted:await page.evaluate(()=>window.attachmentTransport.accepted),
        before:{selected},after:{selected:await selectedOriginals(),saved:{id:message.id,originals:readBack}}});
      return {record,message,originals,observations};
    }
    const first=await send('按标题概括这份合成资料。',[markdown],false,true);
    const emptyOnly=await send('',[empty],false);
    const mixed=await send('核对图文和空文件。',[empty,markdown],true);
    const rawFiles=await send('将这些原件交工作区按需读取。',[scan,binaryA,binaryB,largeRaw],false);
    assert.equal(await page.locator('#pdfPages').count(),0);
    await stop();await start();
    await page.reload();
    const rows=await history();
    for(const {record,message,originals,observations} of [first,emptyOnly,mixed,rawFiles]){
      const restored=rows.find(m=>m.id===message.id);
      assert.deepEqual(restored,message);
      record.reopenedOriginals=await originals();
      assert.deepEqual(record.reopenedOriginals,record.originals);
      observations.push({event:'AF03',before:{saved:{id:message.id,originals:structuredClone(record.originals)}},
        after:{saved:{id:restored.id,originals:structuredClone(record.reopenedOriginals)}}});
      for(const file of restored.attachments) {
        const href='/message-original/'+message.id+'/'+file.id;
        const link=page.locator('.msg-row.user .message-original[href="'+href+'"]');
        await link.waitFor();
        assert.equal(await link.getAttribute('download'),file.name);
        if(file.mime.startsWith('image/'))continue;
        assert.equal(await link.innerText(),file.name);
        const downloaded=page.waitForEvent('download');await link.click();
        const item=await downloaded;
        assert.equal(item.suggestedFilename(),file.name);
        const bytes=fs.readFileSync(await item.path());
        const saved=record.reopenedOriginals.find(r=>r.id===file.id);
        assert.equal(hash(bytes),saved.sha256);saved.downloadFilename=item.suggestedFilename();
      }
    }
    assert.equal(requests.length,4);
    const traces=[first,emptyOnly,mixed,rawFiles].map(item=>item.observations);
    evidence.attachmentSave={traces,covered:await verifyAttachmentSaveTraces(traces)};
    const wrong=structuredClone(traces);
    wrong[0].find(step=>step.event==='AF01').after.saved.originals[0].sha256='0'.repeat(64);
    await assert.rejects(verifyAttachmentSaveTraces(wrong),/AF01/);
    const missingReceipt=structuredClone(traces);delete missingReceipt[0].find(step=>step.event==='AF01').accepted;
    await assert.rejects(verifyAttachmentSaveTraces(missingReceipt),/AF01/);
    evidence.attachmentSave.negativeControls=['changed_original','missing_host_receipt'];
    console.log('PASS four explicit sends, exact originals including a 34 MiB file, manifest-only model context, rejected submission retry, mixed PNG, two-page scanned PDF, duplicate names and original downloads after restart; AF01–AF03');
    evidence.verifiedAt=new Date().toISOString();
    if(process.env.REDUCTION_MARKDOWN_EVIDENCE)fs.writeFileSync(process.env.REDUCTION_MARKDOWN_EVIDENCE,JSON.stringify(evidence,null,2)+'\n');
  } finally {
    if(browser)await browser.close();
    await stop();
    model.closeAllConnections();await new Promise(resolve=>model.close(resolve));
    const scratch=fs.realpathSync(dir);
    if(path.dirname(scratch)===fs.realpathSync(os.tmpdir()) && path.basename(scratch).startsWith('reduction-markdown-host-'))
      fs.rmSync(scratch,{recursive:true,force:true,maxRetries:5,retryDelay:120});
  }
}
main().catch(error=>{console.error(error);process.exitCode=1;});
