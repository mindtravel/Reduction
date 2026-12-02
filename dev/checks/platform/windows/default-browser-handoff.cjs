const {saveSettings} = require('../../support/desktop/settings-fixture.cjs');
// Windows: node dev/checks/platform/windows/default-browser-handoff.cjs
// Opens a synthetic loopback page with the system HTTP handler. REDUCTION_HANDOFF_EVIDENCE
// optionally names a new JSON receipt. REDUCTION_TEST_RELEASE_ID pins a specific installation.
const assert=require('node:assert/strict');
const fs=require('node:fs');
const os=require('node:os');
const path=require('node:path');
const http=require('node:http');
const {spawn,spawnSync}=require('node:child_process');
const {once}=require('node:events');
const {randomUUID,createHash}=require('node:crypto');
const repo=path.resolve(__dirname,'../../../..');
const digest=file=>createHash('sha256').update(fs.readFileSync(file)).digest('hex');
const pause=ms=>new Promise(r=>setTimeout(r,ms));

async function main(){
  const temp=fs.mkdtempSync(path.join(os.tmpdir(),'reduction-default-handoff-'));
  const install=path.join(process.env.LOCALAPPDATA,'Reduction');
  const config=JSON.parse(fs.readFileSync(path.join(install,'installation.json'),'utf8').replace(/^\uFEFF/,''));
  if(process.env.REDUCTION_TEST_RELEASE_ID)assert.equal(config.Package.releaseId,process.env.REDUCTION_TEST_RELEASE_ID);
  const compiled=path.join(temp,'probe.exe'),shell=path.join(temp,'ReductionPet.exe');
  for(const name of ['ReductionPet.exe','Microsoft.Web.WebView2.Core.dll','Microsoft.Web.WebView2.Wpf.dll','WebView2Loader.dll','reduction.ico']){
    fs.copyFileSync(path.join(install,name),path.join(temp,name));
  }
  const manifest=JSON.parse(fs.readFileSync(path.join(config.Library,'..','release-manifest.json'),'utf8'));
  assert.equal(digest(shell),manifest.files['shell/ReductionPet.exe']);
  assert.equal(digest(path.join(config.Library,'desktop.jar')),config.Package.desktopJarSha256);
  const win=process.env.WINDIR,fx=path.join(win,'Microsoft.NET','Framework64','v4.0.30319');
  const refs=['WPF/PresentationCore.dll','WPF/PresentationFramework.dll','WPF/WindowsBase.dll','System.Xaml.dll','System.Web.Extensions.dll','System.Drawing.dll'].map(n=>'/r:'+path.join(fx,n));
  refs.push('/r:'+path.join(temp,'Microsoft.Web.WebView2.Core.dll'),'/r:'+path.join(temp,'Microsoft.Web.WebView2.Wpf.dll'));
  const cc=spawnSync(path.join(fx,'csc.exe'),['/nologo','/platform:x64','/target:exe','/out:'+compiled,...refs,path.join(__dirname,'DefaultBrowserHandoffCheck.cs')],{windowsHide:true,encoding:'utf8'});
  assert.equal(cc.status,0,cc.stdout+cc.stderr);
  const nonce=randomUUID(),targetPath='/handoff/'+nonce+'?q=two%20words',fragment='#section-'+nonce;
  let java,native,modelCalls=0,target,settled=false,focusedAt=0,probeOutput='',javaError='';
  const arrivals=[],documentReceipts=[];
  const env=Object.fromEntries(Object.entries(process.env).filter(([k])=>!k.startsWith('REDUCTION_')&&k!=='DEEPSEEK_API_KEY'));
  Object.assign(env,{REDUCTION_CONFIG_DIR:path.join(temp,'config'),REDUCTION_DATA_DIR:path.join(temp,'data'),
    REDUCTION_TOOLS_DIR:path.join(temp,'tools'),REDUCTION_ROOT:repo,REDUCTION_WINDOWS_PACKAGE_ID:config.Package.releaseId});
  const server=http.createServer(async(req,res)=>{
    res.setHeader('Cache-Control','no-store');
    if(req.method==='GET'&&req.url===targetPath){
      arrivals.push({at:new Date().toISOString(),browser:(req.headers['user-agent']||'').match(/(?:Edg|Firefox|Chrome)\/[\d.]+/g)});
      // Only this randomly addressed synthetic tab can report its own focus and fragment.
      return res.writeHead(200,{'Content-Type':'text/html; charset=utf-8','Referrer-Policy':'no-referrer'}).end(
        '<!doctype html><title>Reduction external handoff fixture</title><p>Reduction 本机外链验证页。验证结束后可以关闭此页。</p><script>'+
        'async function beat(){try{let r=await fetch("/receipt/'+nonce+'",{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify({href:location.href,visible:document.visibilityState,focused:document.hasFocus()})});if((await r.json()).done){clearInterval(timer);window.close()}}catch{}}'+
        'const timer=setInterval(beat,250);addEventListener("focus",beat);addEventListener("visibilitychange",beat);beat()</script>');
    }
    if(req.method==='POST' && req.url==='/receipt/'+nonce){
      let raw='';for await(const chunk of req)raw+=chunk;
      const data=JSON.parse(raw);
      if(data.href===target){
        if(data.visible==='visible'&&data.focused)focusedAt=Date.now();
        if(documentReceipts.length===0 || (data.focused && !documentReceipts.some(x=>x.focused)))
          documentReceipts.push({href:data.href,visible:data.visible,focused:data.focused,at:new Date().toISOString()});
      }
      return res.writeHead(200,{'Content-Type':'application/json'}).end(JSON.stringify({done:settled}));
    }
    if(req.method==='GET' && req.url==='/proof/'+nonce)
      return res.writeHead(200,{'Content-Type':'application/json'}).end(JSON.stringify({arrived:arrivals.length>0&&documentReceipts.length>0,freshFocusedPage:Date.now()-focusedAt<1100}));
    if(req.method==='POST' && req.url==='/v1/chat/completions'){
      for await(const _ of req){}
      modelCalls++;
      const delta={content:'本机外链测试 ['+'打开合成页面'+']('+target+')'};
      return res.writeHead(200,{'Content-Type':'text/event-stream'}).end('data: '+JSON.stringify({choices:[{index:0,delta,finish_reason:'stop'}]})+'\n\ndata: [DONE]\n\n');
    }
    res.writeHead(404).end();
  });
  try {
    server.listen(0,'127.0.0.1');await once(server,'listening');
    const origin='http://127.0.0.1:'+server.address().port;target=origin+targetPath+fragment;
    const reserve=http.createServer();reserve.listen(0,'127.0.0.1');await once(reserve,'listening');
    const port=reserve.address().port;await new Promise(resolve=>reserve.close(resolve));
    const host='http://127.0.0.1:'+port;
    java=spawn(config.Java,['-Duser.home='+path.join(temp,'home'),'-cp',path.join(config.Library,'*'),'com.mindtravel.reduction.app.desktop.DesktopEntryKt',String(port)],{env,cwd:temp,stdio:['ignore','ignore','pipe'],windowsHide:true});
    java.stderr.on('data',b=>javaError=(javaError+b).slice(-1200));
    async function wait(check){for(let i=0;i<180;i++){if(java.exitCode!==null)throw Error('Isolated Java exited '+javaError);try{const value=await check();if(value)return value;}catch{}await pause(100);}throw Error('Timeout waiting for isolated host');}
    await wait(async()=>(await fetch(host+'/personal/health',{headers:{'X-Reduction':'1'}})).ok);
    async function bridge(method,args){const r=await fetch(host+'/bridge/'+method,{method:'POST',headers:{'X-Reduction':'1','Content-Type':'application/json'},body:JSON.stringify(args||[])});assert.equal(r.status,200);return (await r.json()).result;}
    const cfg=JSON.parse(await bridge('loadSettings'));cfg.autoSpeak=false;cfg.agentDirectories=[];
    for(const [role,row] of Object.entries(cfg.roleModels)){row.plugin='dsh';row.dsh={model:'fixture-'+role,baseUrl:origin+'/v1',key:'local-fixture'};}
    assert(await saveSettings(bridge, cfg));
    assert(await bridge('submitText',['生成本机合成测试链接']));
    const saved=await wait(async()=>JSON.parse(await bridge('loadHistory')).find(m=>m.role==='assistant'&&m.content.includes(target)));
    assert.equal(modelCalls,1);
    const proof=origin+'/proof/'+nonce;
    native=spawn(compiled,[shell,host,target,proof],{env,cwd:temp,windowsHide:true,stdio:['ignore','pipe','pipe']});
    native.stdout.on('data',b=>{probeOutput+=b;process.stdout.write(b);});native.stderr.on('data',b=>{probeOutput+=b;process.stderr.write(b);});
    const timer=setTimeout(()=>{if(native.exitCode===null && native.signalCode===null)native.kill();},55000);
    let exit;try{[exit]=await once(native,'exit');}finally{clearTimeout(timer);}
    const evidence={verifiedAt:new Date().toISOString(),releaseId:config.Package.releaseId,desktopJarSha256:config.Package.desktopJarSha256,
      shellSha256:digest(shell),messageId:saved.id,syntheticUrl:target,arrivals,documentReceipts,probeOutput,exit};
    if(process.env.REDUCTION_HANDOFF_EVIDENCE)fs.writeFileSync(process.env.REDUCTION_HANDOFF_EVIDENCE,JSON.stringify(evidence,null,2)+'\n');
    assert.equal(exit,0,probeOutput);
    assert(arrivals.length && documentReceipts.some(r=>r.href===target));
    assert.match(probeOutput,/sameMessageDom=true sameComposerDraft=true sameReplyDraft=true/);
    console.log('PASS actual default-browser loopback handoff and native pet restore, message '+saved.id);
  }finally{
    settled=true;await pause(850);
    if(native&&native.exitCode===null&&native.signalCode===null)native.kill();
    if(java&&java.exitCode===null&&java.signalCode===null){const end=once(java,'exit');java.kill();await end;}
    server.closeAllConnections();await new Promise(r=>server.close(r));
    const real=fs.realpathSync(temp);if(path.dirname(real)===fs.realpathSync(os.tmpdir())&&path.basename(real).startsWith('reduction-default-handoff-'))fs.rmSync(real,{recursive:true,force:true,maxRetries:8,retryDelay:200});
  }
}
main().catch(e=>{console.error(e);process.exitCode=1;});
