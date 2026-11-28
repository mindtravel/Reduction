import {repositoryRoot} from '../../../support/repository.cjs';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import http from 'node:http';
import { fileURLToPath } from 'node:url';
import puppeteer from 'puppeteer-core';
import { skinAssets } from '../../../../build/build-skins.mjs';
import { verifyLetterSpacing } from './letter-spacing.mjs';

const root = repositoryRoot(import.meta.url);
const assetsRoot=path.join(root,'build/generated/webAssets');
const generated=skinAssets();
const catalog=JSON.parse(generated['skin-catalog.json']);
const output=path.resolve(process.argv.slice(2).find(arg=>arg!=='--letter-spacing') || path.join(root,'dev/checks/plugin/standard/ui/screenshots/controls'));
fs.mkdirSync(output,{recursive:true});
const html=fs.readFileSync(path.join(assetsRoot,'index.html'),'utf8').replace(/<script\b[^>]*>[\s\S]*?<\/script>/gi,'');
const settingsPages=fs.readFileSync(path.join(assetsRoot,'js/features/settings/settings-pages.js'),'utf8');
const camera=settingsPages.match(/cameraDebug\.innerHTML = `([\s\S]*?)`;/)?.[1];
assert(camera,'Missing production camera settings markup');
const mime={'.css':'text/css','.js':'text/javascript','.woff2':'font/woff2','.woff':'font/woff','.png':'image/png','.webp':'image/webp','.jpg':'image/jpeg'};
const server=http.createServer((req,res)=>{
  const key=decodeURIComponent(new URL(req.url,'http://localhost').pathname).slice(1);
  if(!key){res.setHeader('Content-Type','text/html; charset=utf-8');res.end(html);return;}
  if(key==='desktop.css'){res.setHeader('Content-Type','text/css');res.end(fs.readFileSync(path.join(root,'platform/windows/resources/desktop.css')));return;}
  const file=path.resolve(assetsRoot,key);
  if(!file.startsWith(assetsRoot+path.sep)){res.writeHead(403).end();return;}
  const bytes=Object.hasOwn(generated,key)?generated[key]:fs.existsSync(file)&&fs.statSync(file).isFile()?fs.readFileSync(file):null;
  if(bytes===null){res.writeHead(404).end();return;}
  res.setHeader('Content-Type',mime[path.extname(key)] || 'application/octet-stream');res.end(bytes);
});
await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
const origin='http://127.0.0.1:'+server.address().port;
const executablePath=process.env.CHROME_PATH || (process.platform==='win32'?'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe':'/usr/bin/google-chrome');
const browser=await puppeteer.launch({executablePath,headless:true});
const page=await browser.newPage();
await page.emulateMediaFeatures([{name:'prefers-reduced-motion',value:'reduce'}]);
const errors=[];page.on('pageerror',error=>errors.push(error.message));
const report={nativePopupVerified:false,skins:[],screenshots:[]};
const captureIds=new Set(['letter-paper','minimal','classic','study-spring','study-rivers','study-sashiko','study-darkroom']);
function rgb(hex){return 'rgb('+[1,3,5].map(i=>parseInt(hex.slice(i,i+2),16)).join(', ')+')';}
async function verifyControls() {
  await page.setViewport({width:760,height:850,deviceScaleFactor:1.5});
  await page.goto(origin,{waitUntil:'networkidle0'});
  await page.evaluate(markup=>{
    document.documentElement.classList.add('desktop-client');
    document.getElementById('splash')?.remove();
    document.getElementById('settingsBackdrop').classList.remove('hidden');
    document.getElementById('settingsSheet').classList.remove('hidden');
    const section=document.createElement('section');section.id='cameraDebugSettings';section.innerHTML=markup;
    document.querySelector('#settingsSheet .sheet-body').prepend(section);
    const device=document.getElementById('gazeDebugDevice');device.append(new Option('USB Camera','usb-fixture'));
    device.addEventListener('change',()=>{window.controlChanges=(window.controlChanges||0)+1;});
    const examples=document.createElement('div');examples.innerHTML='<select class="run-history-select"><option>最近的尝试</option></select><div class="chief-filter-options"><select><option>全部</option></select></div><div class="agent-directory"><select><option>只读</option></select></div><select multiple size="3"><option>全部</option><option selected>已选择</option><option disabled>不可用</option></select>';
    document.querySelector('#settingsSheet .sheet-body').append(examples);
  },camera);
  await page.addScriptTag({url:origin+'/js/core/skin-catalog.js'});
  await page.addScriptTag({url:origin+'/vendor/purify.min.js'});
  await page.evaluate(async id=>{
    document.documentElement.dataset.skin=id;
    const {mountHtml}=await import('/js/components/html/index.js');
    const target=document.createElement('div');document.getElementById('cardPage').append(target);
    await new Promise(resolve=>mountHtml(target,'<select id="card-control"><option>阅读版本</option></select><select id="card-disabled" disabled><option>不可用</option></select>',doc=>{window.controlCard=doc;resolve();}));
    const link=window.controlCard.querySelector('link[rel="stylesheet"]');
    if(!link.sheet)await new Promise((resolve,reject)=>{link.onload=resolve;link.onerror=reject;});
  },catalog.skins[0].id);
  for(const skin of catalog.skins){
    const controls=JSON.parse(fs.readFileSync(path.join(root,'plugin/skin',skin.id,'skin.json'),'utf8')).controls;
    await page.evaluate(id=>{document.documentElement.dataset.skin=id;document.activeElement?.blur();document.querySelector('#settingsSheet .sheet-body').scrollTop=0;},skin.id);
    await page.mouse.move(0,0);
    await page.evaluate(()=>document.fonts.ready);
    const sample=await page.evaluate(()=>{
      const inspect=node=>{const css=getComputedStyle(node),box=node.getBoundingClientRect();return {
        id:node.id,disabled:node.disabled,bg:css.backgroundColor,ink:css.color,border:css.borderTopColor,
        borderStyle:css.borderTopStyle,borderWidth:css.borderTopWidth,radius:css.borderRadius,arrow:css.backgroundImage,
        appearance:css.appearance,minHeight:css.minBlockSize,width:box.width,scroll:node.scrollWidth,paddingEnd:css.paddingInlineEnd
      };};
      return {camera:inspect(document.getElementById('gazeDebugDevice')),disabled:inspect(document.getElementById('gazeDebugProvider')),
        selects:[...document.querySelectorAll('select')].filter(n=>!n.closest('.card-export')).map(inspect),
        cardControls:[...window.controlCard.querySelectorAll('select')].map(inspect)};
    });
    assert.equal(sample.camera.bg,rgb(controls.surface),skin.id+' camera surface');
    assert.equal(sample.camera.ink,rgb(controls.ink),skin.id+' camera ink');
    assert.equal(sample.camera.border,rgb(controls.border),skin.id+' camera border');
    assert.equal(sample.camera.borderStyle,controls.borderStyle,skin.id+' edge');
    assert.equal(sample.camera.appearance,'none');
    assert(sample.camera.arrow.includes('linear-gradient'));
    assert.equal(sample.disabled.bg,rgb(controls.disabledSurface),skin.id+' disabled surface');
    assert.equal(sample.disabled.ink,rgb(controls.disabledInk),skin.id+' disabled ink');
    for(const select of [...sample.selects,...sample.cardControls]){
      assert.equal(select.bg,rgb(select.disabled?controls.disabledSurface:controls.surface),skin.id+' '+select.id+' global surface');
      assert.equal(select.ink,rgb(select.disabled?controls.disabledInk:controls.ink),skin.id+' '+select.id+' global ink');
      assert.equal(select.appearance,'none',skin.id+' '+select.id+' native frame');
    }
    if(captureIds.has(skin.id)){
      const file=skin.id+'.png';await (await page.$('#cameraDebugSettings')).screenshot({path:path.join(output,file)});
      report.screenshots.push({skin:skin.id,title:skin.zh,file});
      if(['letter-paper','classic','minimal'].includes(skin.id)) {
        const field=await page.$('#cameraDebugSettings .gaze-debug-fields');
        const box=await field.boundingBox();
        await page.screenshot({path:path.join(output,skin.id+'-device-closeup.png'),clip:{x:box.x-4,y:box.y-4,width:box.width+8,height:box.height+8}});
      }
    }
    await page.focus('#gazeDebugDevice');
    await page.keyboard.press('ArrowDown');await page.keyboard.press('Escape');
    assert.equal(await page.$eval('#gazeDebugDevice',n=>n.value),'usb-fixture',skin.id+' keyboard selection');
    const focus=await page.$eval('#gazeDebugDevice',n=>({color:getComputedStyle(n).outlineColor,width:getComputedStyle(n).outlineWidth,visible:n.matches(':focus-visible')}));
    assert.equal(focus.color,rgb(controls.focus));assert.equal(focus.width,'2px');assert(focus.visible);
    await page.select('#gazeDebugDevice','');
    report.skins.push({id:skin.id,...sample,focus});
  }
  for(const id of ['letter-paper','minimal','classic']){
    await page.setViewport({width:390,height:844,deviceScaleFactor:1.5});
    await page.evaluate(id=>{document.documentElement.dataset.skin=id;document.querySelector('#settingsSheet .sheet-body').scrollTop=0;},id);
    const size=await page.$eval('#gazeDebugDevice',n=>({width:n.getBoundingClientRect().width,parent:n.parentElement.clientWidth}));
    assert(size.width<=size.parent);
    await (await page.$('#cameraDebugSettings')).screenshot({path:path.join(output,id+'-narrow.png')});
  }
  const detached=await browser.newPage();
  await detached.goto(origin,{waitUntil:'networkidle0'});
  await detached.addScriptTag({url:origin+'/vendor/purify.min.js'});
  const independent=await detached.evaluate(async()=>{
    const {mountHtml}=await import('/js/components/html/index.js');
    const target=document.createElement('div');document.body.append(target);
    return new Promise(resolve=>mountHtml(target,'<select><option>Independent document</option></select>',doc=>resolve({
      theme:doc.documentElement.dataset.cardLiveTheme,sharedStyles:doc.querySelectorAll('link[rel="stylesheet"]').length
    })));
  });
  assert.equal(independent.theme,undefined);assert.equal(independent.sharedStyles,0);
  await detached.close();
  assert.deepEqual(errors,[]);
  fs.writeFileSync(path.join(output,'report.json'),JSON.stringify(report,null,2));
  const cards=report.screenshots.map(item=>'<figure><figcaption>'+item.title+'</figcaption><img src="data:image/png;base64,'+fs.readFileSync(path.join(output,item.file)).toString('base64')+'"></figure>').join('');
  await page.setViewport({width:1440,height:600,deviceScaleFactor:1});
  await page.setContent('<!doctype html><style>body{margin:0;padding:24px;background:#e7e5e1;font:15px system-ui}main{display:grid;grid-template-columns:repeat(3,1fr);gap:20px}figure{margin:0}figcaption{margin-bottom:8px;font-weight:600}img{display:block;width:100%;border:1px solid #bbb}</style><main>'+cards+'</main>');
  await page.screenshot({path:path.join(output,'control-skins.png'),fullPage:true});
  console.log('PASS '+report.skins.length+' skin palettes, page and card-frame selects, disabled states, keyboard/focus, three narrow layouts, and unchanged independent documents');
  console.log(output);
}
try {
  await verifyLetterSpacing(browser, origin, output);
  if (!process.argv.includes('--letter-spacing')) await verifyControls();
} finally { await browser.close(); await new Promise(resolve=>server.close(resolve)); }
