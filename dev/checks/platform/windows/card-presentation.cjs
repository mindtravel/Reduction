const { hostCards } = require('../../support/card-write-fixture.cjs');
const assert=require('node:assert/strict');
const fs=require('node:fs/promises');
const path=require('node:path');
const net=require('node:net');
const {spawn}=require('node:child_process');
const {once}=require('node:events');
const {setTimeout:delay}=require('node:timers/promises');
const {createHash}=require('node:crypto');
const {chromium}=require('playwright');

module.exports=async function verifyCardPresentation(host,profile){
  const title='合成演示验收样本';
  const html='<html><body><h1>演示验收开场</h1>'+Array.from({length:72},(_,i)=>
    '<p>合成内容第 '+String(i+1).padStart(2,'0')+' 行 · '+['天气观察','阅读记录','合唱练习'][Math.floor(i/8)%3]+'</p>').join('')+'</body></html>';
  assert(await hostCards(host).put(title, 'fixture', html));
  const id=await host.call('resolveCardLink',[title]);assert(id && id!==title);
  const address=host.base+'/?view=card&card='+encodeURIComponent(id);
  const output=process.env.REDUCTION_PRESENT_EVIDENCE;
  const launcher=process.env.REDUCTION_TEST_PANEL_PROBE;
  let child,exited,browser,page;
  const webProfile=path.join(profile,'presentation-webview');
  try{
    if(launcher){
      const server=net.createServer().listen(0,'127.0.0.1');await once(server,'listening');
      const port=server.address().port;await new Promise(resolve=>server.close(resolve));
      const shell=process.env.REDUCTION_TEST_PANEL_EXE;assert(shell);
      const env={...process.env,PATH:path.dirname(shell)+path.delimiter+process.env.PATH,
        WEBVIEW2_USER_DATA_FOLDER:webProfile,WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS:'--remote-debugging-address=127.0.0.1 --remote-debugging-port='+port+
          ' --disable-background-networking --disable-backgrounding-occluded-windows --disable-renderer-backgrounding'};
      child=spawn(launcher,[shell,address,webProfile],{env,windowsHide:true,stdio:['ignore','ignore','inherit']});
      exited=once(child,'exit');
      for(let i=0;i<160;i++){
        if(child.exitCode!==null || child.signalCode!==null)throw Error('Panel exited before navigation');
        try{if((await fetch('http://127.0.0.1:'+port+'/json/list')).ok)break;}catch{}
        await delay(125);
      }
      browser=await chromium.connectOverCDP('http://127.0.0.1:'+port);
      for(let i=0;i<180 && !page;i++){
        page=browser.contexts().flatMap(ctx=>ctx.pages()).find(p=>p.url().startsWith(host.base+'/'));
        if(!page)await delay(100);
      }
      assert(page,'The installed panel did not open the isolated loopback host');
    }else{
      browser=await chromium.launch({headless:true,executablePath:process.env.REDUCTION_TEST_BROWSER,
        args:['--disable-background-networking','--disable-sync','--no-first-run']});
      page=await browser.newPage({viewport:{width:1100,height:800},reducedMotion:'no-preference'});
      await page.goto(address);
    }
    await page.locator('#splash').waitFor({state:'hidden'});
    if(await page.locator('#settingsSheet').isVisible())await page.locator('#closeSettings').click();
    await page.emulateMedia({reducedMotion:'no-preference'});
    await page.getByRole('button',{name:'演示',exact:true}).click();
    const dialog=page.getByRole('dialog',{name:'逐页演示'});await dialog.waitFor();
    const outer=await (await dialog.locator('iframe[title="演示内容"]').elementHandle()).contentFrame();
    await outer.locator('main > iframe').waitFor();
    const inner=await (await outer.locator('main > iframe').elementHandle()).contentFrame();
    await inner.getByText('演示验收开场',{exact:true}).waitFor();await inner.evaluate(()=>document.fonts.ready.then(()=>true));
    const roles=async frame=>frame.evaluate(()=>({visibility:document.visibilityState,android:typeof window.Android,
      nativeEvents:typeof window.Native,webview:typeof window.chrome?.webview,webviewPostMessage:typeof window.chrome?.webview?.postMessage,present:typeof window.showOverlayCard,
      turn:typeof window.turnCardPage,draw:typeof window.drawCard}));
    const maps={application:await roles(page.mainFrame()),renderer:await roles(outer),content:await roles(inner)};
    assert.equal(maps.application.android,'object');assert.equal(maps.application.nativeEvents,'object');
    assert.equal(maps.renderer.present,'function');assert.equal(maps.renderer.turn,'function');assert.equal(maps.renderer.draw,'function');
    assert.equal(maps.renderer.android,'undefined');assert.equal(maps.content.android,'undefined');
    assert.equal(maps.content.nativeEvents,'undefined');assert.equal(maps.content.present,'undefined');assert.equal(maps.content.turn,'undefined');
    if(launcher)assert.equal(maps.application.webview,'object');
    const sandbox=await outer.locator('main > iframe').getAttribute('sandbox');assert.equal(sandbox,'allow-same-origin');
    const csp=await inner.locator('meta[http-equiv="Content-Security-Policy"]').getAttribute('content');
    assert(csp.includes("default-src 'none'") && csp.includes("form-action 'none'"));
    const sample=async()=>inner.evaluate(()=>({offset:document.scrollingElement.scrollTop,step:document.documentElement.clientHeight,
      height:document.scrollingElement.scrollHeight,opacity:Number(getComputedStyle(document.body).opacity),
      running:document.body.getAnimations().map(a=>({state:a.playState,duration:a.effect.getTiming().duration})),
      text:[...document.querySelectorAll('h1,p')].find(el=>{
        const r=el.getBoundingClientRect();return r.bottom>0 && r.top<document.documentElement.clientHeight;
      })?.textContent?.trim().slice(0,65)}));
    async function settledAt(offset){
      let view;
      for(let i=0;i<60;i++){
        view=await sample();
        if(view.offset===offset && view.opacity===1 && view.running.length===0)return view;
        await delay(50);
      }
      assert.fail('Presentation did not settle: '+JSON.stringify(view));
    }
    const initial=await sample();assert.equal(initial.offset,0);assert(initial.height>2*initial.step);
    const next=dialog.getByRole('button',{name:'下一页',exact:true}),prev=dialog.getByRole('button',{name:'上一页',exact:true});
    await next.click();const moving=await sample();
    assert.equal(moving.offset,initial.step);assert(moving.opacity<1 && moving.running.some(a=>a.duration===300));
    if(output){await fs.mkdir(output,{recursive:true});await page.screenshot({path:path.join(output,'turn.png'),animations:'allow'});}
    const settled=await settledAt(moving.offset);assert.notEqual(settled.text,initial.text);
    if(output)await page.screenshot({path:path.join(output,'settled.png'),animations:'allow'});
    const identicalAtEnd=await outer.locator('main > iframe').getAttribute('sandbox');assert.equal(identicalAtEnd,sandbox);
    await prev.click();const returned=await settledAt(0);assert.equal(returned.text,initial.text);
    await page.emulateMedia({reducedMotion:'reduce'});await next.click();const reduced=await sample();
    assert.equal(reduced.offset,initial.step);assert.equal(reduced.opacity,1);assert.deepEqual(reduced.running,[]);
    await dialog.getByRole('button',{name:'关闭',exact:true}).click();await dialog.waitFor({state:'detached'});
    assert(await page.getByRole('button',{name:'演示',exact:true}).isVisible());
    const receipt={synthetic:true,host:launcher?'installed WPF Panel / WebView2':'Chromium / desktop web entry',browser:await browser.version(),
      card:id,roles:maps,rendererPath:new URL(outer.url()).pathname,innerDocument:inner.url(),sandbox,csp,initial,moving,settled,returned,reduced,
      sourceSha256:createHash('sha256').update(html).digest('hex')};
    if(output){await fs.writeFile(path.join(output,'runtime.json'),JSON.stringify(receipt,null,2)+'\n');await fs.writeFile(path.join(output,'sample.html'),html);}
    console.log('PASS '+receipt.host+' normal presentation next/back, visible 300 ms fade, reduced motion, content policy and direct per-frame property types');
  }finally{
    if(child){
      await fs.mkdir(webProfile,{recursive:true}).catch(()=>{});await fs.writeFile(path.join(webProfile,'done'),'');
      if(child.exitCode===null && child.signalCode===null)await Promise.race([exited,delay(6000)]);
      if(child.exitCode===null && child.signalCode===null){child.kill();await exited;}
    }
    if(browser)await browser.close().catch(()=>{});
    if(child){
      const owned=await fs.realpath(webProfile);
      assert.equal(path.dirname(owned),await fs.realpath(profile));assert.equal(path.basename(owned),'presentation-webview');
      await fs.rm(owned,{recursive:true,force:true,maxRetries:15,retryDelay:125});
    }
  }
};
