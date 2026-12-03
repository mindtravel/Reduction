import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import path from 'node:path';

// Exercise the shipped phone HTML without the desktop host's injected CSS and scripts.
// The isolated host supplies persisted settings, appearance and activity records.
async function usePhonePage(page, host) {
  const html = await readFile(new URL('../../../../build/generated/webAssets/index.html', import.meta.url), 'utf8');
  await page.setRequestInterception(true);
  page.on('request', request => {
    if (request.isNavigationRequest() && request.frame() === page.mainFrame() && new URL(request.url()).origin === host) {
      return request.respond({contentType:'text/html; charset=utf-8', body:html});
    }
    return request.continue();
  });
  await page.evaluateOnNewDocument(() => {
    window.Android = Object.fromEntries(['loadSettings', 'saveSettings', 'loadAppearance', 'setAppearance', 'agentActivity', 'agentActivityHistory'].map(name =>
      [name, (...args) => {
        const request = new XMLHttpRequest();
        request.open('POST', '/bridge/' + name, false);
        request.setRequestHeader('X-Reduction','1');
        request.send(JSON.stringify(args));
        if (request.status !== 200) throw Error('Fixture bridge failed: ' + name);
        return JSON.parse(request.responseText).result;
      }]
    ));
  });
}

const copy = {
  en:{title:'Settings', save:'Save', close:'Close', language:'Interface language', advanced:'Advanced settings', pending:'Needs setup'},
  zh:{title:'设置', save:'保存', close:'关闭', language:'界面语言', advanced:'高级设置', pending:'待配置'}
};

// Check the visible home header after the picker closes, including artwork served by the host.
async function captureHomeLogo(page, skin) {
  const logo = await page.waitForSelector('.topbar .logo[aria-label="Reduction"]', {visible:true});
  const colors = await logo.$eval('.logo-art', async (art, skin) => {
    const css = getComputedStyle(art);
    if (skin.pet.shape === 'paper') {
      const expected = new URL('skin-logos/' + skin.id + '.svg', document.baseURI).href;
      if (css.backgroundImage !== 'url("' + expected + '")') throw Error('Wrong header artwork for ' + skin.id);
      const image = new Image();
      image.src = expected;
      await image.decode();
      return ['#fff9e9'];
    }
    if (css.backgroundImage !== 'none') throw Error('Unexpected paper artwork for ' + skin.id);
    return [skin.pet.ink, skin.pet.surface];
  }, skin);
  const png = await logo.screenshot({encoding:'base64'});
  const counts = await page.evaluate(async (png, colors) => {
    const bytes = Uint8Array.from(atob(png), char => char.charCodeAt(0));
    const image = await createImageBitmap(new Blob([bytes], {type:'image/png'}));
    const context = new OffscreenCanvas(image.width, image.height).getContext('2d');
    context.drawImage(image, 0, 0);
    const {data} = context.getImageData(0, 0, image.width, image.height);
    image.close();
    return colors.map(hex => {
      const rgb = parseInt(hex.slice(1), 16);
      let count = 0;
      for (let i = 0; i < data.length; i += 4) {
        if (((data[i] << 16) | (data[i+1] << 8) | data[i+2]) === rgb) count++;
      }
      return count;
    });
  }, png, colors);
  assert(counts.every(count => count >= 5), skin.id + ' logo pixels missing ' + colors);
  return png;
}

export async function verifyHomeLogos(page) {
  await page.waitForSelector('#splash', {hidden:true});
  const skins = await page.evaluate(() => ReductionSkinCatalog.skins);
  const images = new Map();
  if (await page.$eval('#settingsSheet', sheet => !sheet.classList.contains('hidden'))) await page.click('#closeSettings');
  for (const skin of skins) {
    await page.click('#settingsBtn');
    await page.click('#settings-page-tab-1');
    await page.select('#skinSelect', skin.id);
    await page.click('#closeSettings');
    await page.waitForFunction(id => document.documentElement.dataset.skin === id &&
      document.querySelector('#settingsSheet').classList.contains('hidden'), {}, skin.id);
    images.set(skin.id, await captureHomeLogo(page, skin));
  }
  const plainPaper = skins.find(skin => skin.pet.shape === 'paper' && !skin.pet.illustration);
  if (plainPaper) {
    for (const skin of skins.filter(skin => skin.pet.illustration)) {
      assert.notEqual(images.get(skin.id), images.get(plainPaper.id), skin.id + ' is missing its illustrated mark');
    }
  }
  const last = skins.at(-1);
  await page.reload({waitUntil:'load'});
  await page.waitForSelector('#splash', {hidden:true});
  assert.equal(await page.$eval('html', root => root.dataset.skin), last.id);
  if (await page.$eval('#settingsSheet', sheet => !sheet.classList.contains('hidden'))) await page.click('#closeSettings');
  assert.equal(await captureHomeLogo(page, last), images.get(last.id), last.id + ' home logo changed on reload');
}

export async function verifySettingsAppearance(browser, host, loadSettings, screenshot) {
  for (const [device, width, height] of [['desktop',1120,900], ['phone',390,844]]) {
    const page = await browser.newPage();
    page.setDefaultTimeout(7000);
    const errors = [];
    page.on('pageerror', error => errors.push(error.message));
    const phone = device === 'phone';
    const pan = '#settingsSheet';
    const role = '[data-model-role="assistant"]';
    const status = role + ' .plugin-status';
    const advanced = '#advancedSettings';
    const get = selector => page.$eval(selector, element => element.value);
    const text = selector => page.$eval(selector, element => element.textContent.trim());
    const waitText = (selector, value) => page.waitForFunction((s,v) => document.querySelector(s)?.textContent.trim() === v, {}, selector, value);
    const open = async () => {
      await page.waitForSelector('#splash', {hidden:true});
      await page.click('#settingsBtn');
      await page.waitForSelector(pan, {visible:true});
    };
    const type = async (selector, value) => {
      await page.click(selector,{clickCount:3});
      await page.keyboard.press('Backspace');
      if (value) await page.keyboard.sendCharacter(value);
    };
    const accessibleName = async selector => {
      const handle = await page.$(selector);
      const node = await page.accessibility.snapshot({root:handle, interestingOnly:false});
      return node?.name;
    };
    async function checkLanguage(lang) {
      const labels = copy[lang];
      await waitText('#settingsTitle',labels.title);
      await waitText(advanced+' > summary', labels.advanced);
      assert.equal(await page.$eval('html',e=>e.lang),lang==='zh'?'zh-CN':'en');
      assert.equal(await get('#languageSelect'),lang);
      assert.equal(await accessibleName(pan),labels.title);
      assert.equal(await accessibleName('#saveSettings'),labels.save);
      assert.equal(await accessibleName('#closeSettings'),labels.close);
      assert((await accessibleName('#languageSelect')).includes(labels.language));
      for(const selector of ['#assistantProfile','#chiefProfile','#staffPlugin']) {
        const values=await page.$$eval(selector+' optgroup[label="GPT"] option',os=>os.map(o=>[o.value,o.textContent]));
        assert.deepEqual(values,[
          ['chatgpt','GPT · API'], ['codex-sol','GPT-6.2-Sol'], ['codex-astra','GPT-6.2-Astra'],
          ['codex-6-1-terra','GPT-6.1 Terra'], ['codex-6-1-sol','GPT-6.1 Sol'],
          ['codex-6-astra','GPT-6 Astra'], ['codex-6-sol','GPT-6 Sol'], ['codex-6-luna','GPT-6 Luna'],
          ['codex-5-6-sol','GPT-5.6 Sol'], ['codex-5-6-terra','GPT-5.6 Terra'], ['codex-5-6-luna','GPT-5.6 Luna'],
          ['dot-astra','GPT-Dot · GPT-6.2-Astra'], ['dot-sol','GPT-Dot · GPT-6.2-Sol'],
          ['dot-6-astra','GPT-Dot · GPT-6-Astra (legacy)']
        ]);
      }
    }
    async function openSkinPlugin() {
      await page.click('#settings-page-tab-1');
      await page.click('input[name="pluginGroup"][value="tools"]');
      await page.waitForSelector('[data-import-paper]',{visible:true});
      await page.click('input[name="pluginGroup"][value="interaction"]');
      await page.waitForSelector('#settings-page-1 #skinSelect',{visible:true});
    }
    async function selectSkin(skin) {
      await openSkinPlugin();
      await page.select('#skinSelect',skin);
      await page.click('#settings-page-tab-0');
    }
    async function checkPalette(skin) {
      await selectSkin(skin);
      const palette = await page.$eval(pan,dialog=>{
        const style=getComputedStyle(dialog);
        return {surface:style.backgroundColor, ink:style.color, width:dialog.clientWidth,
          contentWidth:dialog.scrollWidth, skin:document.documentElement.dataset.skin};
      });
      assert.equal(palette.skin,skin);
      assert(palette.contentWidth <= palette.width+1,device+' settings overflow');
      const rgb = color => color.match(/[\d.]+/g).slice(0,3).map(Number);
      for (const color of [palette.surface,palette.ink]) {
        const channels=rgb(color);
        assert(Math.max(...channels)-Math.min(...channels)<=3,device+' tinted settings '+color);
      }
      const light=skin==='white_minimal', surface=rgb(palette.surface)[0], ink=rgb(palette.ink)[0];
      assert(light?surface>=240 && ink<=50:surface<=45 && ink>=210,JSON.stringify(palette));
    }
    async function checkCircles(skin) {
      const ids=await page.$$eval(pan+' input[type=checkbox]',boxes=>boxes.filter(b=>b.getClientRects().length).map(b=>b.id));
      assert.equal(ids.length,phone?6:3);
      for(const id of ids){
        const box='#'+id;
        const label=await page.$eval(box,b=>b.closest('label').querySelector('span').textContent.trim());
        assert.equal(await accessibleName(box),label);
        const checked=()=>page.$eval(box,b=>b.checked);
        async function checkState(){
          const state=await page.$eval(box,b=>{
            const css=getComputedStyle(b),dot=getComputedStyle(b,'::before'),bounds=b.getBoundingClientRect();
            return {checked:b.checked,appearance:css.appearance,width:bounds.width,height:bounds.height,radius:css.borderRadius,
              border:css.borderTopColor,edge:css.borderTopStyle,fill:css.backgroundColor,content:dot.content,dot:dot.backgroundColor,
              diameter:dot.width,dotHeight:dot.height,dotRadius:dot.borderRadius,label:b.closest('label').getBoundingClientRect().height};
          });
          assert.equal(state.appearance,'none');
          assert.equal(state.width,state.height);
          assert.equal(state.radius,'50%');
          assert.equal(state.edge,'solid');
          assert.equal(state.fill,'rgba(0, 0, 0, 0)');
          assert(state.label>=44,id+' label');
          const channels=state.border.match(/\d+/g).slice(0,3).map(Number);
          assert(Math.max(...channels)-Math.min(...channels)<=3 && (skin==='white_minimal'?channels[0]<100:channels[0]>180),id+' outline');
          if(state.checked){
            assert.equal(state.content,'""');
            assert.equal(state.diameter,state.dotHeight);
            assert(parseFloat(state.diameter)>0 && parseFloat(state.diameter)<state.width);
            assert.equal(state.dotRadius,'50%');
            assert.equal(state.dot,state.border);
          }else assert.equal(state.content,'none');
        }
        await checkState();
        const initial=await checked();
        await page.click('label:has('+box+') > span');
        assert.equal(await checked(),!initial);
        await checkState();
        await page.focus(box);
        await page.keyboard.press('Space');
        assert.equal(await checked(),initial);
        await checkState();
      }
    }
    async function capture(name) {
      await page.waitForSelector('#toast',{hidden:true});
      await page.$eval(pan,d=>{
        d.scrollTop=0;
        for(const e of d.querySelectorAll('.sheet-body'))e.scrollTop=0;
      });
      await page.evaluate(()=>document.fonts.ready);
      await page.screenshot({path:path.join(path.dirname(screenshot),'settings-'+device+'-'+name+'.png')});
    }
    try {
      await page.setViewport({width,height,deviceScaleFactor:1,isMobile:phone,hasTouch:phone});
      if(phone)await usePhonePage(page,host);
      await page.goto(host+'/?capture=1',{waitUntil:'load'});
      await verifyHomeLogos(page);
      await open();
      assert.equal(await page.$$eval('#skinSelect',nodes=>nodes.length),1);
      assert.equal(await page.$$eval('#settings-page-0 #skinSelect',nodes=>nodes.length),0);
      await openSkinPlugin();
      await page.click('#settings-page-tab-0');
      assert.equal(await page.$eval(advanced,d=>d.open),false);
      assert.deepEqual(await page.$$eval('[data-model-role]',ds=>ds.map(d=>[d.dataset.modelRole,d.open])),
        [['assistant',true],['orchestrator',false],['worker',false]]);
      await page.select('#languageSelect','en');
      await checkLanguage('en');
      await checkPalette('white_minimal');
      await capture('en-white');
      await page.select('#assistantProfile','chatgpt');
      await type('#assistantBase','https://fixture.example/v1');
      await type('#assistantModel','');
      await waitText(status,copy.en.pending);
      await type('#assistantName','保存');
      await page.select('#languageSelect','zh');
      await checkLanguage('zh');
      await waitText(status,copy.zh.pending);
      await checkPalette('black_minimal');
      await capture('zh-black');
      await type('#assistantModel','待配置');
      await page.select('#languageSelect','en');
      await checkLanguage('en');
      assert.equal(await text(status),'待配置');
      assert.equal(await get('#assistantModel'),'待配置');
      assert.equal(await get('#assistantName'),'保存');
      await page.click(advanced+' > summary');
      await page.waitForSelector('#promptText',{visible:true});
      await checkCircles('black_minimal');
      await selectSkin('white_minimal');
      await checkCircles('white_minimal');
      await selectSkin('black_minimal');
      await type('#promptText','设置 / Save');
      const speak=await page.$eval('#autoSpeakInput',e=>e.checked);
      await page.click('#autoSpeakInput');
      await page.focus(advanced+' > summary');
      await page.keyboard.press('Enter');
      assert.equal(await page.$eval(advanced,e=>e.open),false);
      if(phone) {
        await page.click('#settingsPc');
        await page.waitForSelector('#pcSheet',{visible:true});
        assert.equal(await accessibleName('#closePc'),'Back to Settings');
        await page.click('#closePc');
      } else {
        await page.click('#desktopPhoneAssistant');
        await page.waitForSelector('dialog[open][aria-labelledby="desktopPhoneAssistantTitle"]',{visible:true});
        await page.keyboard.press('Escape');
      }
      assert.equal(await get('#assistantName'),'保存');
      await page.click('#saveSettings');
      await page.waitForSelector(pan,{hidden:true});
      const saved=await loadSettings();
      assert.equal(saved.assistantName,'保存');
      assert.equal(saved.autoSpeak,!speak);
      assert.equal(saved.roleModels.assistant.chatgpt.model,'待配置');
      assert.equal(saved.promptLibrary.versions.find(v=>v.id===saved.promptLibrary.assistantId)?.text,'设置 / Save');
      await open();
      await checkLanguage('en');
      await page.click('#closeSettings');
      await page.reload({waitUntil:'load'});
      await open();
      await checkLanguage('en');
      await openSkinPlugin();
      assert.equal(await get('#skinSelect'),'black_minimal');
      await page.click('#settings-page-tab-0');
      assert.equal(await text(status),'待配置');
      await page.click(advanced+' > summary');
      assert.equal(await get('#promptText'),'设置 / Save');
      assert.equal(await page.$eval('#autoSpeakInput',e=>e.checked),!speak);
      await page.$eval(advanced+' > summary',e=>e.scrollIntoView({block:'start'}));
      await page.screenshot({path:path.join(path.dirname(screenshot),'settings-'+device+'-en-advanced.png')});
      assert.deepEqual(errors,[]);
      console.log('PASS '+device+' bilingual settings, accessible controls, grayscale themes, navigation and saved user values at '+width+'x'+height);
    } finally { await page.close(); }
  }
}
