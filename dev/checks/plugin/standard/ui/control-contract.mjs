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
const assetsRoot=path.resolve(process.env.REDUCTION_WEB_ASSETS || path.join(root,'build/generated/webAssets'));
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
  if(key==='desktop.css'){res.setHeader('Content-Type','text/css');res.end(fs.readFileSync(path.join(root,'app/desktop-host/resources/desktop.css')));return;}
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
const report={nativePopupVerified:false,skins:[],screenshots:[],negativeControls:[]};
const captureIds=new Set(['handwritten_letter','white_minimal','black_minimal']);
function rgb(hex){return 'rgb('+[1,3,5].map(i=>parseInt(hex.slice(i,i+2),16)).join(', ')+')';}
// Compare rendered control semantics, not the spelling of CSS declarations.
function imageLayers(value) {
  const result=[];let depth=0,start=0;
  for(let i=0;i<value.length;i++){
    if(value[i]==='(')depth++;
    else if(value[i]===')')depth--;
    else if(value[i]===','&&depth===0){result.push(value.slice(start,i).trim());start=i+1;}
  }
  result.push(value.slice(start).trim());return result;
}
function backgroundPosition(value, label) {
  const percentage=value.match(/^(-?[\d.]+)%$/);
  if(percentage)return {fraction:Number(percentage[1])/100,pixels:0};
  const calculation=value.match(/^calc\((-?[\d.]+)%\s*([+-])\s*([\d.]+)px\)$/);
  assert(calculation,label+' resolvable computed background position: '+value);
  return {fraction:Number(calculation[1])/100,pixels:Number(calculation[3])*(calculation[2]==='-'?-1:1)};
}
function assertChevronStroke(image, dimensions, label) {
  const pieces=imageLayers(image.slice('linear-gradient('.length,-1));
  const angle=pieces.shift();
  assert(/^-?[\d.]+deg$/.test(angle),label+' diagonal chevron arm');
  const degrees=Number(angle.slice(0,-3));
  assert(degrees===45||degrees===135,label+' diagonal chevron arm');
  const stops=pieces.map(piece=>{
    const match=piece.match(/^(rgba?\(([^)]+)\))\s+([\d.]+)%$/);
    assert(match,label+' computed chevron color stop: '+piece);
    const channels=match[2].split(',').map(Number);
    return {alpha:channels.length===4?channels[3]:1,position:Number(match[3])};
  });
  assert(stops.length>=4&&stops[0].alpha===0&&stops.at(-1).alpha===0,
    label+' hollow chevron has transparent space on both sides');
  const ink=stops.slice(1,-1);
  assert(ink.length>=2&&ink.every(stop=>stop.alpha===1),label+' solid narrow chevron stroke');
  assert(stops.every((stop,index)=>index===0||stop.position>=stops[index-1].position),label+' ordered chevron stops');
  const first=ink[0].position,last=ink.at(-1).position;
  assert(first>=25&&last<=75&&last>first&&last-first<=25,label+' narrow centered chevron stroke');
  assert(stops[0].position===first&&stops.at(-1).position===last,label+' hollow chevron stroke edges');
  const radians=degrees*Math.PI/180;
  const gradientLength=Math.abs(dimensions[0]*Math.sin(radians))+Math.abs(dimensions[1]*Math.cos(radians));
  assert((last-first)/100*gradientLength<=2,label+' chevron stroke stays at most two pixels');
  return degrees;
}
async function focusComposerByKeyboard(inspectFocus) {
  const hidden=await page.evaluate(()=>{
    const ids=['settingsSheet','settingsBackdrop','textMode','voiceMode'];
    const saved=Object.fromEntries(ids.map(id=>[id,document.getElementById(id)?.classList.contains('hidden')]));
    document.getElementById('settingsSheet').classList.add('hidden');
    document.getElementById('settingsBackdrop').classList.add('hidden');
    document.getElementById('textMode').classList.remove('hidden');
    document.getElementById('voiceMode')?.classList.add('hidden');
    return saved;
  });
  try {
    // Use the actual preceding attachment button and native Tab navigation.
    await page.focus('#pictureBtn');await page.keyboard.press('Tab');
    const reached=await page.$eval('#textInput',node=>({active:document.activeElement===node,id:node.id,
      visible:node.getBoundingClientRect().width>0&&node.getBoundingClientRect().height>0}));
    assert(reached.active&&reached.visible,'Tab reaches the visible real #textInput');
    return {...await page.$eval('#textInput',inspectFocus),activeId:reached.id,via:'Tab from #pictureBtn'};
  } finally {
    await page.evaluate(saved=>{
      document.activeElement?.blur();
      for(const [id,hidden] of Object.entries(saved))if(hidden!==undefined)document.getElementById(id).classList.toggle('hidden',hidden);
    },hidden);
  }
}
function assertPlainControl(field, controls, label, composer=false) {
  assert.equal(field.bg,rgb(field.disabled?controls.disabledSurface:controls.surface),label+' solid surface');
  assert.equal(field.ink,rgb(field.disabled?controls.disabledInk:controls.ink),label+' readable ink');
  assert.equal(field.border,rgb(field.disabled?controls.disabledBorder:controls.border),label+' border color');
  assert.deepEqual(field.edgeWidths,['1px','1px','1px','1px'],label+' one-pixel edge');
  assert.deepEqual(field.edgeStyles,['solid','solid','solid','solid'],label+' solid edge');
  assert.equal(field.shadow,'none',label+' no additional decorative frame');
  assert.equal(field.texture,'none',label+' no control texture token');
  // The existing composer is a larger writing surface with its own 8/16px corners.
  if(composer)assert.equal(field.radius,field.skin==='white_minimal'?'8px':'16px',label+' skin-specific composer corners');
  else assert.equal(field.radius,'6px',label+' base control corners');
  const images=imageLayers(field.arrow),sizes=imageLayers(field.backgroundSize),repeats=imageLayers(field.backgroundRepeat);
  const positionsX=imageLayers(field.backgroundPositionX),positionsY=imageLayers(field.backgroundPositionY);
  const painted=images.map((image,index)=>({image,size:sizes[index%sizes.length],repeat:repeats[index%repeats.length],
    x:positionsX[index%positionsX.length],y:positionsY[index%positionsY.length]})).filter(layer=>layer.image!=='none');
  if(field.tag!=='select'||field.multiple||field.size>1) {
    assert.equal(painted.length,0,label+' input/textarea/listbox has no background decoration');
  } else {
    assert(painted.length>=1&&painted.length<=2,label+' only a compact select arrow');
    const angles=[];
    for(const layer of painted) {
      assert(layer.image.startsWith('linear-gradient('),label+' native select arrow glyph');
      const dimensions=layer.size.split(/\s+/);
      assert.equal(dimensions.length,2,label+' arrow dimensions');
      assert(dimensions.every(value=>/^\d+(?:\.\d+)?px$/.test(value)&&parseFloat(value)>0&&parseFloat(value)<=12),
        label+' arrow must remain a small glyph, never a full-field pattern: '+layer.size);
      assert(layer.repeat.split(/\s+/).every(value=>value==='no-repeat'),label+' select arrow never repeats');
      const x=backgroundPosition(layer.x,label),y=backgroundPosition(layer.y,label);
      assert(x.fraction===1&&x.pixels<0&&-x.pixels<=parseFloat(field.paddingEnd)-parseFloat(dimensions[0]),
        label+' select arrow stays in its right-hand reserved space');
      assert(y.fraction===.5&&y.pixels===0,label+' select arrow is vertically centered');
      angles.push(assertChevronStroke(layer.image,dimensions.map(parseFloat),label));
    }
    assert.deepEqual(angles,[45,135],label+' two opposing arms form a hollow chevron');
  }
}
function assertControlFocus(focus, controls, label) {
  assert.equal(focus.color,rgb(controls.focus),label+' focus color');
  assert.equal(focus.width,'2px',label+' visible focus width');
  assert.equal(focus.offset,'-2px',label+' focus joins the existing edge');
  assert.equal(focus.style,'solid',label+' solid focus');
  assert(focus.visible,label+' keyboard focus remains visible');
}
async function verifyComputedRejections(controls, inspectFocus) {
  const cases=[
    {name:'input-texture',selector:'#control-input',css:'background-image:repeating-linear-gradient(90deg,currentColor 0 1px,transparent 1px 4px)!important',
      reason:/no background decoration/},
    {name:'textarea-texture',selector:'#control-textarea',css:'background-image:linear-gradient(90deg,currentColor,transparent)!important',
      reason:/no background decoration/},
    {name:'select-wide-pattern',selector:'#gazeDebugDevice',css:'background-image:linear-gradient(90deg,currentColor,transparent)!important;background-size:100% 100%!important',
      reason:/arrow must remain a small glyph/},
    {name:'double-border',selector:'#control-input',css:'border-style:double!important;border-width:3px!important',
      reason:/one-pixel edge/},
    {name:'detached-focus-ring',selector:'#control-input',css:'outline-offset:2px!important',focus:true,
      reason:/focus joins the existing edge/},
    {name:'missing-focus',selector:'#control-textarea',css:'outline-width:0!important',focus:true,
      reason:/visible focus width/},
    {name:'repeated-select-arrow',selector:'#gazeDebugDevice',css:'background-repeat:repeat!important',
      reason:/select arrow never repeats/},
    {name:'left-select-arrow',selector:'#gazeDebugDevice',css:'background-position:left center!important',
      reason:/right-hand reserved space/},
    {name:'filled-select-triangle',selector:'#gazeDebugDevice',
      css:'background-image:linear-gradient(45deg,transparent 50%,var(--field-arrow) 50%),linear-gradient(135deg,var(--field-arrow) 50%,transparent 50%),none!important',
      reason:/hollow chevron has transparent space/},
    {name:'minimal-composer-wrong-radius',selector:'#textInput',skin:'white_minimal',composer:true,css:'border-radius:16px!important',
      reason:/skin-specific composer corners/},
    {name:'classic-composer-wrong-radius',selector:'#textInput',skin:'black_minimal',composer:true,css:'border-radius:8px!important',
      reason:/skin-specific composer corners/},
    {name:'real-composer-missing-focus',selector:'#textInput',cssSelector:'#textInput:focus-visible',composer:true,
      css:'outline-width:0!important',focus:true,reason:/visible focus width/}
  ];
  for(const scenario of cases){
    const previousSkin=await page.$eval('html',node=>node.dataset.skin);
    if(scenario.skin)await page.evaluate(id=>{document.documentElement.dataset.skin=id;},scenario.skin);
    const palette=scenario.skin?JSON.parse(fs.readFileSync(path.join(root,'plugin/skin',scenario.skin,'skin.json'),'utf8')).controls:controls;
    await page.evaluate(()=>document.activeElement?.blur());
    const style=await page.addStyleTag({content:(scenario.cssSelector||scenario.selector)+'{'+scenario.css+'}'});
    try {
      if(scenario.focus&&!scenario.composer)await page.focus(scenario.selector);
      const actual=scenario.focus?(scenario.composer?await focusComposerByKeyboard(inspectFocus):await page.$eval(scenario.selector,inspectFocus)):
        await page.evaluate(selector=>window.inspectPlainControl(document.querySelector(selector)),scenario.selector);
      let rejection;
      assert.throws(()=>{
        try {
          if(scenario.focus)assertControlFocus(actual,palette,scenario.name);
          else assertPlainControl(actual,palette,scenario.name,scenario.composer);
        } catch(error){rejection=error.message;throw error;}
      },scenario.reason,scenario.name+' must fail the same computed-style check as a production regression');
      report.negativeControls.push({name:scenario.name,skin:scenario.skin||previousSkin,rejected:true,reason:rejection,actual});
    } finally { await style.evaluate(node=>node.remove());await style.dispose(); }
    const restored=scenario.focus?(scenario.composer?await focusComposerByKeyboard(inspectFocus):await page.$eval(scenario.selector,inspectFocus)):
      await page.evaluate(selector=>window.inspectPlainControl(document.querySelector(selector)),scenario.selector);
    if(scenario.focus)assertControlFocus(restored,palette,scenario.name+' restored');
    else assertPlainControl(restored,palette,scenario.name+' restored',scenario.composer);
    report.negativeControls.at(-1).restored=true;
    await page.evaluate(id=>{document.documentElement.dataset.skin=id;},previousSkin);
  }
  await page.evaluate(()=>document.activeElement?.blur());
}
async function verifyControls() {
  const inspectFocus=n=>{const css=getComputedStyle(n);return {color:css.outlineColor,width:css.outlineWidth,
    offset:css.outlineOffset,style:css.outlineStyle,visible:n.matches(':focus-visible')};};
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
    examples.innerHTML+='<input id="control-input" aria-label="文字字段" value="普通文字"><input id="control-input-disabled" aria-label="禁用文字字段" value="不可用" disabled>'+
      '<textarea id="control-textarea" aria-label="多行文字">普通正文</textarea><textarea id="control-textarea-disabled" aria-label="禁用多行文字" disabled>不可用</textarea>';
    document.querySelector('#settingsSheet .sheet-body').append(examples);
  },camera);
  await page.addScriptTag({url:origin+'/js/core/skin-catalog.js'});
  await page.addScriptTag({url:origin+'/vendor/purify.min.js'});
  await page.evaluate(async id=>{
    document.documentElement.dataset.skin=id;
    const {mountHtml}=await import('/js/components/html/index.js');
    const target=document.createElement('div');document.getElementById('cardPage').append(target);
    await new Promise(resolve=>mountHtml(target,'<select id="card-control"><option>阅读版本</option></select><select id="card-disabled" disabled><option>不可用</option></select>'+
      '<input id="card-input" aria-label="卡片文字" value="普通文字"><input id="card-input-disabled" aria-label="卡片禁用文字" value="不可用" disabled>'+
      '<textarea id="card-textarea" aria-label="卡片正文">普通正文</textarea><textarea id="card-textarea-disabled" aria-label="卡片禁用正文" disabled>不可用</textarea>',doc=>{window.controlCard=doc;resolve();}));
    const link=window.controlCard.querySelector('link[rel="stylesheet"]');
    if(!link.sheet)await new Promise((resolve,reject)=>{link.onload=resolve;link.onerror=reject;});
  },catalog.skins[0].id);
  for(const skin of catalog.skins){
    const controls=JSON.parse(fs.readFileSync(path.join(root,'plugin/skin',skin.id,'skin.json'),'utf8')).controls;
    await page.evaluate(id=>{document.documentElement.dataset.skin=id;document.activeElement?.blur();document.querySelector('#settingsSheet .sheet-body').scrollTop=0;},skin.id);
    await page.mouse.move(0,0);
    await page.evaluate(()=>document.fonts.ready);
    const sample=await page.evaluate(()=>{
      const inspect=node=>{const css=node.ownerDocument.defaultView.getComputedStyle(node),box=node.getBoundingClientRect();return {
        id:node.id,skin:document.documentElement.dataset.skin,tag:node.localName,multiple:node.multiple,size:node.size,disabled:node.disabled,
        bg:css.backgroundColor,ink:css.color,border:css.borderTopColor,
        borderStyle:css.borderTopStyle,borderWidth:css.borderTopWidth,radius:css.borderRadius,arrow:css.backgroundImage,
        edgeWidths:[css.borderTopWidth,css.borderRightWidth,css.borderBottomWidth,css.borderLeftWidth],
        edgeStyles:[css.borderTopStyle,css.borderRightStyle,css.borderBottomStyle,css.borderLeftStyle],
        texture:css.getPropertyValue('--field-texture').trim(),shadow:css.boxShadow,backgroundSize:css.backgroundSize,
        backgroundRepeat:css.backgroundRepeat,backgroundPositionX:css.backgroundPositionX,backgroundPositionY:css.backgroundPositionY,
        appearance:css.appearance,minHeight:css.minBlockSize,width:box.width,scroll:node.scrollWidth,paddingEnd:css.paddingInlineEnd
      };};
      window.inspectPlainControl=inspect;
      return {camera:inspect(document.getElementById('gazeDebugDevice')),disabled:inspect(document.getElementById('gazeDebugProvider')),
        selects:[...document.querySelectorAll('select')].filter(n=>!n.closest('.card-export')).map(inspect),
        fields:[...document.querySelectorAll('#control-input,#control-input-disabled,#control-textarea,#control-textarea-disabled')].map(inspect),
        composer:inspect(document.getElementById('textInput')),
        cardControls:[...window.controlCard.querySelectorAll('select')].map(inspect),
        cardFields:[...window.controlCard.querySelectorAll('input,textarea')].map(inspect)};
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
    assert.equal(sample.fields.length,4,skin.id+' page enabled/disabled input and textarea fixtures');
    assert.equal(sample.cardFields.length,4,skin.id+' iframe enabled/disabled input and textarea survive rendering');
    for(const field of [...sample.selects,...sample.fields,...sample.cardControls,...sample.cardFields])
      assertPlainControl(field,controls,skin.id+' '+field.id);
    assertPlainControl(sample.composer,controls,skin.id+' composer',true);
    if(captureIds.has(skin.id)){
      const file=skin.id+'.png';await (await page.$('#cameraDebugSettings')).screenshot({path:path.join(output,file)});
      report.screenshots.push({skin:skin.id,title:skin.zh,file});
      if(['handwritten_letter','black_minimal','white_minimal'].includes(skin.id)) {
        const field=await page.$('#cameraDebugSettings .gaze-debug-fields');
        const box=await field.boundingBox();
        await page.screenshot({path:path.join(output,skin.id+'-device-closeup.png'),clip:{x:box.x-4,y:box.y-4,width:box.width+8,height:box.height+8}});
      }
    }
    await page.focus('#gazeDebugDevice');
    await page.keyboard.press('ArrowDown');await page.keyboard.press('Escape');
    assert.equal(await page.$eval('#gazeDebugDevice',n=>n.value),'usb-fixture',skin.id+' keyboard selection');
    const focus=await page.$eval('#gazeDebugDevice',inspectFocus);
    assertControlFocus(focus,controls,skin.id+' select');
    await page.select('#gazeDebugDevice','');
    const fieldFocus={};
    for(const selector of ['#control-input','#control-textarea']){
      await page.focus(selector);fieldFocus[selector]=await page.$eval(selector,inspectFocus);
      assertControlFocus(fieldFocus[selector],controls,skin.id+' '+selector);
    }
    const composerFocus=await focusComposerByKeyboard(inspectFocus);
    assertControlFocus(composerFocus,controls,skin.id+' real composer');
    report.skins.push({id:skin.id,...sample,focus,fieldFocus,composerFocus});
  }
  await verifyComputedRejections(JSON.parse(fs.readFileSync(path.join(root,'plugin/skin',catalog.skins.at(-1).id,'skin.json'),'utf8')).controls,inspectFocus);
  for(const id of ['handwritten_letter','white_minimal','black_minimal']){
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
  console.log('PASS '+report.skins.length+' skin palettes, plain page/card-frame input/textarea/select controls, disabled states, inset keyboard focus, three narrow layouts, and unchanged independent documents');
  console.log(output);
}
try {
  await verifyLetterSpacing(browser, origin, output);
  if (!process.argv.includes('--letter-spacing')) await verifyControls();
} finally { await browser.close(); await new Promise(resolve=>server.close(resolve)); }
