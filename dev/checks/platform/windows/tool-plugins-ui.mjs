import { hostCards } from '../../support/card-write-fixture.cjs';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
import fs from 'node:fs/promises';
import path from 'node:path';
import {createHash} from 'node:crypto';

const require = createRequire(new URL('../../package.json', import.meta.url));
const switchFor = id => '[data-tool-plugin="'+id+'"] [role="switch"]';
const chooseGroup = (page,group) => page.click('input[name="pluginGroup"][value="'+group+'"]');

function launchBrowser() {
  return require('puppeteer-core').launch({
    executablePath: process.env.REDUCTION_TEST_BROWSER || process.env.CHROME_PATH || '/usr/bin/google-chrome',
    headless: true, args: ['--no-sandbox','--disable-dev-shm-usage']
  });
}

async function openTab(page, host) {
  const errors=[]; page.on('pageerror',e=>errors.push(e.message));
  await page.goto(host.base,{waitUntil:'domcontentloaded'});
  await page.waitForSelector('#splash',{hidden:true});
  await page.waitForSelector('#settingsBtn',{visible:true});
  if (await page.$eval('#settingsSheet', sheet => sheet.classList.contains('hidden'))) await page.click('#settingsBtn');
  try { await page.waitForSelector('#settings-page-tab-1',{visible:true,timeout:6000}); } catch(e) { throw Error(JSON.stringify({errors,details:await page.evaluate(()=>({sheet:document.getElementById('settingsSheet')?.className,tab:!!document.getElementById('settings-page-tab-1'),active:document.activeElement?.id}))}),{cause:e}); }
  await page.click('#settings-page-tab-1');
  await page.waitForSelector('[data-tool-plugin="github"]');
  assert(await page.$eval('[data-import-paper]', button => button.textContent.includes('导入')));
}

async function checked(page,id,expected) {
  await page.waitForFunction((selector,value) => {
    const control = document.querySelector(selector);
    const selectedPrivacy = control?.closest('[data-tool-plugin]')?.dataset.kind === 'privacy' && value === 'true';
    return control && control.disabled === selectedPrivacy && control.getAttribute('aria-checked') === value;
  },{},switchFor(id),String(expected));
}

async function checkCatalogLayout(page, catalog) {
  const ids = catalog.map(item => item.id);
  const interaction = ['eyetrax','eyegestures','webgazer','pen-input','pen-annotation'];
  const agents = ['mika-phone','opencode'];
  assert.deepEqual(await page.$$eval('.catalog-switch label', nodes=>nodes.map(n=>n.textContent)), ['全部','交互','工具','Agent']);
  await page.waitForSelector('[data-tool-plugin="hermes"]', {visible:true});
  assert.equal(await page.$eval('input[name="pluginGroup"]:checked', node=>node.value), 'all');
  assert.equal(await page.$eval('[data-tool-plugin="superagent"] h3', node=>node.textContent), 'SuperAgent');
  assert.equal(await page.$eval('[data-tool-plugin="hermes"] .catalog-availability', node=>node.textContent), '未接入');
  assert.equal(await page.$(switchFor('hermes')), null);
  assert.equal(await page.$(switchFor('superagent')), null);
  assert(await page.$('[data-tool-plugin="deepseek"][data-kind="model"]'));
  for (const [group,expected] of [
    ['interaction',ids.filter(id=>interaction.includes(id))],
    ['tools',ids.filter(id=>!interaction.includes(id) && !agents.includes(id))],
    ['agent',ids.filter(id=>agents.includes(id))],
  ]) {
    await chooseGroup(page,group);
    const layout = await page.evaluate(() => {
      const visible = [...document.querySelectorAll('[data-catalog-group]')].filter(s=>s.getClientRects().length);
      const rows = visible.flatMap(s=>[...s.querySelectorAll('.catalog-card')]).filter(r=>r.getClientRects().length);
      const boxes = rows.map(r=>r.getBoundingClientRect());
      return {groups:visible.map(s=>s.dataset.catalogGroup), plugins:rows.filter(r=>r.dataset.toolPlugin).map(r=>r.dataset.toolPlugin),
        singleColumn:boxes.every((box,i)=>!i || box.top >= boxes[i-1].bottom && Math.abs(box.left-boxes[0].left)<1)};
    });
    assert.deepEqual(layout.groups,[group]);
    assert(layout.singleColumn);
    assert.deepEqual(layout.plugins.filter(id=>ids.includes(id)),expected);
  }
}

export async function verifyToolPlugins(firstHost, restart) {
  const browser = await launchBrowser();
  let host = firstHost;
  const state = async id => (await host.post('/chief/tool-plugins',{})).plugins.find(plugin => plugin.id === id).enabled;
  try {
    const page = await browser.newPage();
    await page.setViewport({width:1024,height:900});
    await openTab(page,host);
    const catalog = (await host.post('/chief/tool-plugins',{})).plugins;
    const gazeIds = ['eyegestures','eyetrax','webgazer'];
    assert.deepEqual(catalog.filter(p=>p.exclusiveGroup === 'gaze').map(p=>p.id).sort(),gazeIds);
    assert.deepEqual(catalog.filter(p=>!p.exclusiveGroup).map(p=>p.id).sort(),
      ['alphaxiv','arxiv','card','github','mika-phone','opencode','pen-annotation','pen-input','zhihu']);
    assert(catalog.some(p=>p.id === 'card' && p.name === 'CARD' && p.builtIn && p.enabled));
    assert.equal(await page.$(switchFor('card')),null);
    await checkCatalogLayout(page,catalog);
    for (const plugin of catalog.filter(p=>!p.builtIn)) await checked(page,plugin.id,plugin.enabled);
    assert.equal(await page.$eval('[data-tool-plugin="opencode"]',card=>card.dataset.kind),'harness');
    await checked(page,'opencode',false);
    const directories = JSON.parse(await host.call('loadSettings',[])).agentDirectories;
    await chooseGroup(page,'agent');
    await page.click(switchFor('opencode'));
    await checked(page,'opencode',true);
    assert.equal(await state('opencode'),true);
    await page.click('[data-tool-plugin="opencode"] summary');
    assert.deepEqual(JSON.parse(await host.call('loadSettings',[])).agentDirectories,directories);
    const sessionInput = await page.waitForSelector('[data-tool-plugin="opencode"] #opencodeSessionInput',{visible:true});
    await sessionInput.type('ses_uiFixture');
    await page.click('#saveSettings');
    await page.waitForSelector('#settingsSheet',{hidden:true});
    assert.equal(JSON.parse(await host.call('loadSettings',[])).opencodeSessionId,'ses_uiFixture');
    await openTab(page,host);
    const autoStart = '[data-tool-plugin="pen-input"] [data-pen-auto-start]';
    async function checkAutoStart(view, selected, disabled) {
      await view.waitForFunction((selector, value, locked) => {
        const input = document.querySelector(selector);
        return input && input.checked === value && input.disabled === locked && !input.indeterminate;
      }, {}, autoStart, selected, disabled);
      const pen = (await host.post('/chief/tool-plugins',{})).plugins.find(plugin=>plugin.id==='pen-input');
      assert.equal(pen.autoStart,selected);
    }
    await checkAutoStart(page,false,true);
    for (const [id,kind] of [['pen-input','device'],['pen-annotation','skill']]) {
      assert.equal(await page.$eval('[data-tool-plugin="'+id+'"]',card=>card.dataset.kind),kind);
      await checked(page,id,false);
      await page.click(switchFor(id));
      await checked(page,id,true);
      assert.equal(await state(id),true);
    }
    await checkAutoStart(page,false,false);
    await page.click('[data-tool-plugin="pen-input"] summary');
    await page.click(autoStart);
    await checkAutoStart(page,true,false);
    await checked(page,'mika-phone',false);
    await chooseGroup(page,'agent');
    assert.match(await page.$eval('[data-tool-plugin="mika-phone"] a',link=>link.href),/^https:\/\/github\.com\/wangzan101\/Mika\//);
    await page.click(switchFor('mika-phone'));
    await checked(page,'mika-phone',true);
    await checked(page,'redact-private',true);
    await chooseGroup(page,'tools');
    await page.click(switchFor('block-private'));
    await checked(page,'block-private',true);
    await checked(page,'redact-private',false);
    for (const id of gazeIds) await checked(page,id,false);
    await chooseGroup(page,'interaction');
    await page.evaluate(() => {
      window.addEventListener('reduction-plugins-updated', ({detail}) => {
        document.body.dataset.activeGaze = detail
          .filter(plugin=>plugin.exclusiveGroup === 'gaze' && plugin.enabled)
          .map(plugin=>plugin.id).join(',');
      });
    });
    for (const id of gazeIds) {
      await page.click(switchFor(id));
      await page.waitForFunction(value=>document.body.dataset.activeGaze === value,{},id);
      for (const candidate of gazeIds) await checked(page,candidate,candidate === id);
    }
    assert.equal(await page.$$('.gaze-plugin-setup').then(nodes=>nodes.length),0);
    await page.evaluate(() => window.dispatchEvent(new CustomEvent('reduction-gaze-status', {
      detail:{id:'webgazer',message:'正在校准…'}
    })));
    await page.waitForSelector('[data-tool-plugin="webgazer"] .gaze-plugin-status',{visible:true});
    await page.click(switchFor('eyetrax'));
    await checked(page,'eyetrax',true);
    await checked(page,'webgazer',false);
    await page.waitForSelector('[data-tool-plugin="webgazer"] .gaze-plugin-status',{hidden:true});
    assert.equal(await page.$$eval('#settings-page-1 #alphaXivSettings',nodes=>nodes.length),1);
    await chooseGroup(page,'tools');
    await page.click('#alphaXivSettings summary');
    await page.waitForSelector('#alphaXivKey',{visible:true});
    await page.click(switchFor('zhihu'));
    await checked(page,'zhihu',false);
    assert.equal(await state('zhihu'),false);

    // Fail one write before the server sees it, then lose the reply to another after it committed.
    let mode = 'rejected';
    await page.setRequestInterception(true);
    page.on('request', async request => {
      if (request.url().endsWith('/chief/tool-plugins') && request.method() === 'POST') {
        const input = JSON.parse(request.postData());
        if (mode === 'unavailable') return request.respond({status:503,contentType:'application/json',body:'{}'});
        if (input.id === 'github' && mode === 'rejected') {
          mode='';
          return request.respond({status:503,contentType:'application/json',body:'{}'});
        }
        if ((input.id === 'arxiv' && mode === 'lost') ||
            (input.id === 'pen-input' && mode === 'lost-auto' && input.autoStart === false)) {
          mode='';
          await host.post('/chief/tool-plugins',input);
          return request.abort();
        }
      }
      return request.continue();
    });
    await page.click(switchFor('github'));
    await page.waitForFunction(()=>document.querySelector('[data-plugin-status]').textContent.includes('未保存'));
    await checked(page,'github',true);
    assert.equal(await state('github'),true);
    mode='unavailable';
    await page.click(switchFor('github'));
    await page.waitForSelector('[data-retry-plugins]',{visible:true});
    assert(await page.$eval(switchFor('github'),control=>control.disabled && !control.hasAttribute('aria-checked')));
    mode='';
    await page.click('[data-retry-plugins]');
    await checked(page,'github',true);
    mode='lost';
    await page.click(switchFor('arxiv'));
    await checked(page,'arxiv',false);
    assert.equal(await state('arxiv'),false);
    mode='lost-auto';
    await chooseGroup(page,'interaction');
    await page.click(autoStart);
    await checkAutoStart(page,false,false);
    assert.match(await page.$eval('[data-plugin-status]',node=>node.textContent),/M6 落笔自动启动已停用/);
    await page.click(autoStart);
    await checkAutoStart(page,true,false);

    await page.close();
    host=await restart();
    const recovered=await browser.newPage();
    await openTab(recovered,host);
    await chooseGroup(recovered,'agent');
    await checked(recovered,'opencode',true);
    assert.equal(await recovered.$eval('#opencodeSessionInput',input=>input.value),'ses_uiFixture');
    await recovered.click(switchFor('opencode'));
    await checked(recovered,'opencode',false);
    assert.deepEqual(JSON.parse(await host.call('loadSettings',[])).agentDirectories,directories);
    console.log('PASS independent OpenCode harness switch, session setting and restart preserve Company directory grants');
    await checked(recovered,'mika-phone',true);
    await recovered.click(switchFor('mika-phone'));
    await checked(recovered,'mika-phone',false);
    await checked(recovered,'zhihu',false);
    await checked(recovered,'arxiv',false);
    await checkAutoStart(recovered,true,false);
    await chooseGroup(recovered,'interaction');
    for (const id of ['pen-input','pen-annotation']) {
      await checked(recovered,id,true);
      await recovered.click(switchFor(id));
      await checked(recovered,id,false);
      assert.equal(await state(id),false);
      await checkAutoStart(recovered,false,true);
    }
    await checked(recovered,'eyetrax',true);
    await checked(recovered,'eyegestures',false);
    await checked(recovered,'webgazer',false);
    await checked(recovered,'block-private',true);
    await chooseGroup(recovered,'tools');
    await recovered.click(switchFor('redact-private'));
    await checked(recovered,'redact-private',true);
    await chooseGroup(recovered,'interaction');
    await recovered.click(switchFor('eyetrax'));
    for (const id of gazeIds) await checked(recovered,id,false);
    assert.equal(await state('zhihu'),false);
    await chooseGroup(recovered,'tools');
    await recovered.click(switchFor('zhihu'));
    await checked(recovered,'zhihu',true);
    assert.equal(await state('zhihu'),true);
    const privacy = {apiVersion:1,id:'ext-ui-copy',version:1,kind:'privacy',name:'Clipboard privacy',description:'Fixture',
      provider:{redact:['private-clipboard-fixture']}};
    await host.post('/chief/tool-plugins',{action:'install',manifest:privacy});
    await host.post('/chief/tool-plugins',{id:privacy.id,enabled:true});
    const plain = 'Visible clipboard fixture · private-clipboard-fixture · end';
    const note = '<span data-card-privacy="note">author annotation</span>';
    const paragraph = '<p>Visible clipboard fixture · private-<strong>clipboard</strong>-fixture · end' + note + '</p>';
    const source = '<pre data-card-source="example.js">  private-<code>clipboard</code>-fixture\n\tend\n</pre>';
    const table = '<table><caption>报销（元）</caption><thead><tr><th>项目</th>\n <th>金额</th></tr></thead>' +
      '<tbody><tr><td>长途<br>接驳</td>\n <td>68</td></tr></tbody></table>';
    const cardHtml = '<!doctype html><html><head><title>Head fixture</title></head><body>' + paragraph + source + table + '</body></html>';
    assert(await hostCards(host).put('Clipboard privacy fixture', '', cardHtml));
    const card = await host.call('resolveCardLink',['Clipboard privacy fixture']);
    const copyPage=await browser.newPage();
    await browser.defaultBrowserContext().overridePermissions(host.base,['clipboard-read','clipboard-write','clipboard-sanitized-write']);
    await copyPage.goto(host.base+'/?view=card&card='+encodeURIComponent(card),{waitUntil:'domcontentloaded'});
    await copyPage.waitForSelector('#splash',{hidden:true});
    if (await copyPage.$eval('#settingsSheet',el=>!el.classList.contains('hidden'))) await copyPage.click('#closeSettings');
    await copyPage.waitForSelector('#cardCopy',{visible:true});
    assert.equal(await host.call('canShareCard',[card]),true);
    assert.equal(await host.call('projectPublicCard',[plain]),plain.replace('private-clipboard-fixture',''));
    await copyPage.bringToFront();
    await copyPage.evaluate(async()=> { await navigator.clipboard.writeText('initial clipboard'); });
    await copyPage.click('#cardCopy');
    await copyPage.waitForFunction(async()=> (await navigator.clipboard.readText()).includes('Visible clipboard fixture'),{timeout:8000})
      .catch(async error => {
        const diagnostic=await copyPage.evaluate(async()=>({
          focused:document.hasFocus(), clipboard:await navigator.clipboard.readText(),
          activeCard:(await import('/js/core/state.js')).state.cardName,
          status:document.querySelector('#toast')?.textContent
        }));
        throw Error('Card clipboard did not update '+JSON.stringify(diagnostic),{cause:error});
      });
    const clipboard = await copyPage.evaluate(async()=> (await navigator.clipboard.readText()).replace(/\r\n/g,'\n'));
    assert(clipboard.includes('end') && !clipboard.includes('private-clipboard-fixture') &&
      !clipboard.includes('author annotation') && !clipboard.includes('Head fixture'));
    assert.equal(await host.call('readCard',[card]),cardHtml);
    await copyPage.waitForFunction(() => Boolean(document.querySelector('#cardLivePreview iframe')
      ?.contentDocument.querySelector('[data-card-privacy] [data-reduction-field]')));
    await copyPage.evaluate(() => {
      const clipboard = navigator.clipboard;
      const write = clipboard.writeText.bind(clipboard);
      window.fixtureClipboardWrites = [];
      window.fixtureClipboardErrors = [];
      window.addEventListener('unhandledrejection', event => window.fixtureClipboardErrors.push(String(event.reason)));
      Object.defineProperty(clipboard,'writeText',{value: value => {
        window.fixtureClipboardWrites.push(value);
        return window.fixtureClipboardDenied ? Promise.reject(new DOMException('Fixture', 'NotAllowedError')) : write(value);
      }});
    });
    async function copyBlock(selector, expected) {
      await copyPage.evaluate(selector => {
        window.fixtureClipboardWrites.length = 0;
        document.querySelector('#cardLivePreview iframe').contentDocument.querySelector(selector).click();
      }, selector);
      await copyPage.waitForFunction(expected => navigator.clipboard.readText().then(text => text.replace(/\r\n/g,'\n') === expected),
        {timeout:8000}, expected).catch(async error => {
          const diagnostic = await copyPage.evaluate(selector => ({
            writes:window.fixtureClipboardWrites, errors:window.fixtureClipboardErrors,
            focused:document.hasFocus(),
            control:document.querySelector('#cardLivePreview iframe').contentDocument.querySelector(selector)?.textContent
          }),selector);
          throw Error('Fixture block copy failed '+JSON.stringify({expected,...diagnostic}),{cause:error});
        });
      assert.deepEqual(await copyPage.evaluate(() => window.fixtureClipboardWrites),[expected]);
    }
    await copyBlock('p > [data-card-copy]','Visible clipboard fixture ·  · end');
    await copyBlock('.card-source-head [data-card-copy]','  \n\tend\n');
    const tableSelector = 'table + [data-card-copy]';
    const tableText = '报销（元）\n项目\t金额\n长途 接驳\t68';
    await copyBlock(tableSelector,tableText);
    assert(clipboard.includes(tableText));
    await copyPage.evaluate(selector => {
      window.fixtureClipboardWrites.length = 0;
      window.fixtureClipboardDenied = true;
      document.querySelector('#cardLivePreview iframe').contentDocument.querySelector(selector).click();
    }, tableSelector);
    await copyPage.waitForFunction(selector =>
      document.querySelector('#cardLivePreview iframe').contentDocument.querySelector(selector)?.textContent === '复制失败',
      {timeout:8000}, tableSelector);
    assert.deepEqual(await copyPage.evaluate(() => window.fixtureClipboardWrites),[tableText]);
    assert.deepEqual(await copyPage.evaluate(() => window.fixtureClipboardErrors),[]);
    assert.equal(await copyPage.evaluate(async() => (await navigator.clipboard.readText()).replace(/\r\n/g,'\n')),tableText);
    async function prepareCopy(request) {
      return JSON.parse(await host.call('publicCardCopy',[JSON.stringify(request)]));
    }
    const literal = '\n\t<card-private>literal</card-private> private-clipboard-fixture\n';
    assert.deepEqual(await prepareCopy({card:'',kind:'file',source:literal}),
      {text:literal.replace('private-clipboard-fixture','')});
    await host.post('/chief/tool-plugins',{id:'block-private',enabled:true});
    for (const kind of ['whole','block','source']) {
      const selection = {format:'html',start:cardHtml.indexOf(source),end:cardHtml.indexOf(source)+source.length,
        sourceSha256:createHash('sha256').update(cardHtml).digest('hex')};
      const result = await prepareCopy({card,kind,source:cardHtml,...(kind==='whole'?{}:{selection})});
      assert(typeof result.error === 'string' && !Object.hasOwn(result,'text'));
      assert.match(result.error,/当前隐私规则禁止公开导出/);
    }
    await host.post('/chief/tool-plugins',{id:privacy.id,enabled:true});
    await copyPage.close();
    const removedPrivacy=await host.post('/chief/tool-plugins',{action:'uninstall',id:privacy.id});
    const sharedPrivacy=removedPrivacy.plugins.find(p=>p.id===privacy.id);
    await assert.rejects(host.call('projectPublicCard',[plain]));
    await host.post('/chief/tool-plugins',{id:'redact-private',enabled:true});
    await host.post('/chief/tool-plugins',{action:'forget-shared',id:privacy.id,version:sharedPrivacy.libraryVersion,digest:sharedPrivacy.libraryDigest});
    console.log('PASS card, block and source clipboard use one projection and one system write');
    const extension = {apiVersion:1,id:'ext-ui-tool',version:1,kind:'tool',name:'测试文本工具',description:'用于独立测试',
      provider:{tool:'ext_ui_tool',before:'<',after:'>'}};
    async function importPackage(manifest) {
      await recovered.$eval('[data-capability-file]', (input, value) => {
        const files = new DataTransfer();
        files.items.add(new File([JSON.stringify(value)],value.id+'.json',{type:'application/json'}));
        input.files = files.files;
        input.dispatchEvent(new Event('change',{bubbles:true}));
      }, manifest);
    }
    const extRow = '[data-tool-plugin="ext-ui-tool"]';
    async function rowAction(label) {
      await recovered.waitForFunction((selector,text)=>[...document.querySelectorAll(selector+' button')].some(b=>!b.disabled && b.textContent===text),
        {},extRow,label);
      await recovered.$eval(extRow, (row, text) => [...row.querySelectorAll('button')].find(b=>b.textContent===text).click(),label);
    }
    await importPackage(extension);
    await checked(recovered, extension.id, false);
    await recovered.click(switchFor(extension.id));
    await checked(recovered, extension.id, true);
    await importPackage({...extension,version:2});
    await checked(recovered, extension.id, false);
    recovered.once('dialog', dialog=>dialog.accept());
    await rowAction('卸载');
    await rowAction('从个人库安装');
    await checked(recovered, extension.id, false);
    recovered.once('dialog', dialog=>dialog.accept());
    await rowAction('移除库中副本');
    await recovered.waitForFunction(selector=>![...document.querySelectorAll(selector+' button')].some(b=>b.textContent==='移除库中副本'),{},extRow);
    recovered.once('dialog', dialog=>dialog.accept());
    await rowAction('卸载');
    await recovered.waitForFunction(selector=>!document.querySelector(selector),{},extRow);
    await recovered.close();

    // Use the shipped page in phone mode with the fixture host supplying the Android bridge.
    const phone=await browser.newPage();
    await phone.setViewport({width:390,height:800,isMobile:true});
    await phone.setRequestInterception(true);
    let managementCalls=0;
    let phonePrivacy='redact-private';
    let mika;
    let mikaPolls=0;
    const mikaActions=[];
    const defaultMika = {enabled:false, configured:false, baseUrl:'http://127.0.0.1:8765', checking:false};
    phone.on('request',async request=>{
      if(request.url().endsWith('/bridge/mikaPhoneSettings')) {
        if (!mika) return request.respond({contentType:'application/json',body:'{"result":null}'});
        const [payload] = JSON.parse(request.postData());
        const change = JSON.parse(payload);
        mikaActions.push(change);
        if (change.action === 'save') mika = {...mika,configured:true,baseUrl:change.baseUrl};
        if (change.action === 'toggle') mika.enabled = change.enabled;
        if (change.action === 'check') mika.checking = true;
        if (change.action === 'status' && mika.checking && ++mikaPolls === 2) {
          mika.checking = false;
          mika.message = '已连接 Mika，手机控制助手已就绪';
        }
        if (change.action === 'clear') mika = {...defaultMika};
        return request.respond({contentType:'application/json',body:JSON.stringify({result:JSON.stringify(mika)})});
      }
      if(request.url().endsWith('/bridge/publicCardPrivacy')) {
        const [selection] = JSON.parse(request.postData());
        if (selection) phonePrivacy=selection;
        return request.respond({contentType:'application/json',body:JSON.stringify({result:phonePrivacy})});
      }
      if(request.url().endsWith('/bridge/getPetLongPressSettings')) {
        return request.respond({contentType:'application/json', body:JSON.stringify({result:JSON.stringify({selected:'',options:[]})})});
      }
      if(request.url().endsWith('/desktop.js')){
        const code=await (await fetch(request.url())).text();
        const marker="document.documentElement.classList.add('desktop-client');";
        assert(code.includes(marker));
        return request.respond({contentType:'text/javascript',body:code.replace(marker,'')});
      }
      if(request.url().endsWith('/chief/tool-plugins'))managementCalls++;
      return request.continue();
    });
    await openTab(phone,host);
    assert(await phone.$eval('[data-phone-plugins]',note=>!note.hidden && note.textContent.includes('配对电脑')));
    await checkCatalogLayout(phone,catalog);
    await chooseGroup(phone,'tools');
    assert.equal(await phone.$(switchFor('mika-phone')),null);
    assert.equal(await phone.$$eval('#settings-page-1 [role="switch"]',controls=>controls.length),2);
    await checked(phone,'redact-private',true);
    await phone.click(switchFor('block-private'));
    await checked(phone,'block-private',true);
    assert.equal(await state('redact-private'),true);
    assert.equal(await phone.$$eval('#settings-page-1 #alphaXivKey',controls=>controls.length),0);
    assert.equal(managementCalls,0);
    mika = {...defaultMika};
    await phone.click('#settings-page-tab-0');
    await phone.click('#settings-page-tab-1');
    const mikaRow = '[data-tool-plugin="mika-phone"]';
    const mikaSwitch = switchFor('mika-phone');
    await phone.waitForFunction(selector => document.querySelector(selector)?.disabled,{},mikaSwitch);
    await chooseGroup(phone,'agent');
    await phone.click(mikaRow+' .plugin-config summary');
    assert.equal(await phone.$eval(mikaRow+' [name=baseUrl]',field=>field.value),defaultMika.baseUrl);
    const tokenInput = mikaRow+' [name=token]';
    await phone.type(tokenInput,'fixture-only-mika-token');
    await phone.click(mikaRow+' [data-mika-save]');
    await checked(phone,'mika-phone',false);
    assert.equal(await phone.$eval(tokenInput,field=>field.value),'');
    assert.deepEqual(mikaActions.find(change=>change.action==='save'),{
      action:'save',baseUrl:defaultMika.baseUrl,token:'fixture-only-mika-token',
    });
    await phone.click(mikaRow+' [data-mika-check]');
    await phone.waitForFunction(selector=>document.querySelector(selector).textContent.includes('控制助手已就绪'),{},mikaRow+' [data-mika-status]');
    assert.equal(mikaPolls,2);
    await phone.click(mikaSwitch);
    await checked(phone,'mika-phone',true);
    await phone.click(mikaRow+' [data-mika-clear]');
    await phone.waitForFunction(selector=>document.querySelector(selector).disabled && document.querySelector(selector).getAttribute('aria-checked')==='false',{},mikaSwitch);
    assert.equal(mika.configured,false);
    assert.equal(managementCalls,0);
    console.log('PASS catalog, desktop switches, exclusive gaze providers, credential and import controls, failed/lost saves, restart and phone management location');
  } finally {
    await browser.close();
  }
}

// Restart a real installed distribution with the same config and exactly one JAR removed or restored.
export async function verifyMikaJarLifecycle(profile, distributionLib, open) {
  const lib = path.join(profile,'lib');
  const installed = path.join(lib,'mika.jar');
  const detached = path.join(profile,'detached-mika.jar');
  await fs.cp(distributionLib,lib,{recursive:true,errorOnExist:true,force:false});
  const browser = await launchBrowser();
  const id = 'mika-phone';
  const switches = path.join(profile,'config','tool-plugins.json');
  async function visit(test) {
    const host = await open(profile,lib,{...process.env,REDUCTION_TEST_CLASSES:''});
    try {
      const page = await browser.newPage();
      try {
        await openTab(page,host);
        await chooseGroup(page,'agent');
        await test(host,page);
      } finally { await page.close(); }
    } finally { await host.close(); }
  }
  try {
    await visit(async (host,page) => {
      await checked(page,id,false);
      await page.click(switchFor(id));
      await checked(page,id,true);
      assert((await host.post('/chief/tool-plugins',{})).plugins.find(p=>p.id===id).enabled);
    });
    const enabledSettings = await fs.readFile(switches,'utf8');
    await fs.rename(installed,detached);
    await visit(async (host,page) => {
      assert.equal(await page.$(switchFor(id)),null);
      assert(!(await host.post('/chief/tool-plugins',{})).plugins.some(p=>p.id===id));
      await assert.rejects(host.post('/chief/tool-plugins',{id,enabled:true}));
      assert.equal(await fs.readFile(switches,'utf8'),enabledSettings);
    });
    await fs.rename(detached,installed);
    await visit(async (host,page) => {
      await checked(page,id,true);
      await page.click(switchFor(id));
      await checked(page,id,false);
      assert.equal((await host.post('/chief/tool-plugins',{})).plugins.find(p=>p.id===id).enabled,false);
    });
    console.log('PASS physical mika.jar removal hid its UI and rejected activation; reinstall restored the saved opt-in and the normal switch revoked it');
  } finally { await browser.close(); }
}
