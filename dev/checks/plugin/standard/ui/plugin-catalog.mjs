import assert from 'node:assert/strict';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';
import {openPreview, previewTaskActivity} from '../../../support/browser/playwright-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';

const {machine, location} = await readDocumentedMachine(
  new URL('../../../../../docs/plugin/standard/settings/plugin-catalog.md', import.meta.url),
  {section:'浏览工具', labels:{PC01:'选择工具', PC02:'展开小红书', PC03:'收起说明', PC04:'图标加载失败', PC05:'点击项目标签'}});
const {machine: radioMachine} = await readDocumentedMachine(
  new URL('../../../../../docs/plugin/standard/settings/plugin-catalog.md', import.meta.url),
  {section:'互斥的一组选项', labels:{RD01:'组内至少有一项已安装', RD02:'组内没有已安装项', RD03:'点击同组另一项', RD04:'重新读取设置仍显示这一项'}});
const preview = await openPreview();
try {
 for (const desktop of [false,true]) {
  let plainPlugins = [];
  const page = await preview.newPage({viewport:{width:desktop ? 840 : 390,height:844}});
  const keyActions = [];
  if (desktop) {
    await page.addInitScript(() => {
      const observer = new MutationObserver(() => {
        if (document.documentElement) {
          document.documentElement.classList.add('desktop-client');
          observer.disconnect();
        }
      });
      observer.observe(document,{childList:true});
    });
    const plugins = (await (await fetch(preview.origin+'/plugins/tool-catalog.json')).json())
      .map(item=>({...item,enabled:item.exclusiveGroup!=='computer-use',installed:true,kind:'tool',mcp:Boolean(item.mcp),
        accountMode:item.id==='mcp-rss'?'connection':['mcp-xhs','mcp-outlook'].includes(item.id)?'login':''}));
    plugins.push({id:'tailscale',kind:'device',enabled:true,name:'Tailscale',mark:'TS',description:'fixture'});
    const privacy = (await (await fetch(preview.origin+'/plugins/privacy-catalog.json')).json())
      .map((item, index)=>({...item,kind:'privacy',enabled:index===0}));
    const gaze = (await (await fetch(preview.origin+'/plugins/device-catalog.json')).json())
      .filter(item=>item.exclusiveGroup)
      .map((item, index)=>({...item,kind:'device',enabled:index===0}));
    plugins.push(...gaze,...privacy);
    plugins.push({id:'mcp-keyed',kind:'tool',enabled:true,installed:true,name:'密钥示例',mark:'K',
      description:'需要密钥的测试服务',tools:['keyed_check'],mcp:{keyed_check:{}},keyRequired:true,keyConfigured:false});
    plainPlugins = plugins.filter(item=>!item.exclusiveGroup);
    await page.route('**/tool-plugins',async route=>{
      const change = route.request().postDataJSON();
      if (change?.id) {
        const next = plugins.find(item=>item.id===change.id);
        if (next?.exclusiveGroup) plugins.filter(item=>item.exclusiveGroup===next.exclusiveGroup)
          .forEach(item=>{ item.enabled = item.id===change.id; });
      }
      await route.fulfill({json:{plugins}});
    });
    await page.route('**/mcp-account',route=>route.fulfill({json:{identity:'required'}}));
    await page.route('**/mcp-key',route=>{
      const change = route.request().postDataJSON();
      keyActions.push(change);
      const keyed = plugins.find(item=>item.id==='mcp-keyed');
      keyed.keyConfigured = change.action==='save';
      void route.fulfill({json:{configured:keyed.keyConfigured}});
    });
    await page.route('**/task-harness',route=>route.fulfill({json:{providers:[]}}));
  }
  await page.route('**/icons/tailscale.svg', route => route.abort());
  await page.addInitScript(({settings, activity}) => {
    window.Android = {loadSettings:()=>settings, loadHistory:()=>'[]', agentActivity:()=>activity,
      publicCardPrivacy:()=>'redact-private', voiceState:()=>'{"state":"IDLE"}', updateState:()=>'idle',
      getAppInfo:()=>'', pcConnected:()=>true, requestMicPermission:()=>{}};
  }, {settings:JSON.stringify(previewSettings()), activity:previewTaskActivity()});
  page.setDefaultTimeout(4500);
  await page.goto(preview.origin, {waitUntil:'networkidle'});
  await page.locator('#splash').waitFor({state:'hidden'});
  await page.click('#settingsBtn');
  await page.click('#settings-page-tab-1');
  await page.locator('[data-tool-plugin="mcp-xhs"]').waitFor({state:'attached'});
  await page.click('input[name="pluginGroup"][value="tools"]');
  const tools = page.locator('#toolPlugins');
  const ids = await page.locator('#toolPlugins [data-tool-plugin]').evaluateAll(rows=>rows.map(r=>r.dataset.toolPlugin));
  assert.equal(new Set(ids).size,ids.length,location('PC01'));
  assert.equal(await tools.locator('.catalog-actions a.catalog-tag[data-mcp]').count(),6,location('PC01'));
  const xhs = tools.locator('[data-tool-plugin="mcp-xhs"]');
  assert.equal(await xhs.locator('[role=switch]').count(),0,location('PC01'));
  const link = xhs.locator('.catalog-actions a');
  assert(await link.isVisible(),location('PC01'));
  await xhs.locator('summary').click();
  assert.equal(await xhs.locator('a').first().getAttribute('href'),'https://github.com/xpzouying/xiaohongshu-mcp',location('PC02'));
  assert(await xhs.locator('img').evaluate(img=>img.naturalWidth>0),location('PC02'));
  assert.equal(await xhs.locator('[aria-checked=true]').count(),0,location('PC02'));

  await xhs.locator('summary').click();
  assert(await xhs.locator('.catalog-description:not([role])').isHidden(),location('PC03'));
  assert.equal(await page.locator('[data-tool-plugin="tailscale"] .catalog-icon').textContent(),'TS',location('PC04'));
  await page.context().route('https://github.com/**',route=>route.fulfill({body:'fixture'}));
  const [project] = await Promise.all([page.waitForEvent('popup'),link.click()]);
  await project.waitForLoadState();
  assert.equal(project.url(),'https://github.com/xpzouying/xiaohongshu-mcp',location('PC05'));
  assert(await xhs.locator('.catalog-description:not([role])').isHidden(),location('PC05'));
  assert.equal(await xhs.locator('[aria-checked=true]').count(),0,location('PC05'));
  await project.close();
  if (desktop) {
    const privacyGroup = page.locator('[data-exclusive-group="public-card"]');
    await privacyGroup.waitFor({state:'visible'});
    const privacyRadios = privacyGroup.locator('input[type=radio]');
    assert.equal(await privacyRadios.count(),2,location('PC01'));
    assert.equal(await privacyRadios.evaluateAll(nodes=>new Set(nodes.map(node=>node.name)).size),1,location('PC01'));
    assert.equal(await page.locator('[data-tool-plugin="redact-private"] [role=switch]').count(),0,location('PC01'));
    assert.equal(await page.locator('[data-tool-plugin="block-private"] [role=switch]').count(),0,location('PC01'));
    await privacyGroup.locator('input[value="block-private"]').check();
    await page.waitForFunction(()=>document.querySelector('[data-exclusive-group="public-card"] input[value="block-private"]')?.checked &&
      !document.querySelector('[data-exclusive-group="public-card"] input[value="redact-private"]')?.checked);
    await page.click('input[name="pluginGroup"][value="interaction"]');
    const gazeGroup = page.locator('[data-exclusive-group="gaze"]');
    await gazeGroup.waitFor({state:'visible'});
    assert.equal(await gazeGroup.locator('input[type=radio]').count(),3,location('PC01'));
    await gazeGroup.locator('input[value="webgazer"]').check();
    await page.waitForFunction(()=>document.querySelector('[data-exclusive-group="gaze"] input[value="webgazer"]')?.checked &&
      document.querySelectorAll('[data-exclusive-group="gaze"] input:checked').length===1);
    const style = await gazeGroup.locator('input[value="webgazer"]').evaluate(node=>{
      const css=getComputedStyle(node);return {border:css.borderStyle,background:css.backgroundColor};
    });
    assert.equal(style.border,'solid',location('PC01'));
    await page.click('input[name="pluginGroup"][value="tools"]');
    const computerUse = page.locator('[data-exclusive-group="computer-use"]');
    await computerUse.waitFor({state:'visible'});
    assert.equal(await computerUse.locator('input[type=radio]').count(),2,location('PC01'));
    assert.equal(await computerUse.locator('input[type=radio]:checked').count(),0,location('PC01'));
    await computerUse.locator('input[value="mcp-cua"]').check();
    await page.waitForFunction(()=>document.querySelector('[data-exclusive-group="computer-use"] input[value="mcp-cua"]')?.checked);
    assert.equal(await computerUse.locator('input[type=radio]:checked').count(),1,location('PC01'));
    const keyed = tools.locator('[data-tool-plugin="mcp-keyed"]');
    await keyed.locator('.mcp-key-status').filter({hasText:'需要填写密钥'}).waitFor();
    await keyed.locator('summary').click();
    await keyed.locator('input[name=key]').fill('fixture-key');
    await keyed.locator('button[type=submit]').click();
    await keyed.locator('.mcp-key-status').filter({hasText:'密钥已保存'}).waitFor();
    assert.equal(keyActions.at(-1).action,'save');
    assert.equal(keyActions.at(-1).id,'mcp-keyed');
    assert.equal(keyActions.at(-1).key,'fixture-key');
    await keyed.locator('summary').click();
    await keyed.locator('button.text-btn').click();
    await keyed.locator('.mcp-key-status').filter({hasText:'需要填写密钥'}).waitFor();
    assert.equal(keyActions.at(-1).action,'clear');
    const empty = await preview.newPage();
    await empty.route('**/tool-plugins',route=>route.fulfill({json:{plugins:plainPlugins}}));
    await empty.route('**/task-harness',route=>route.fulfill({json:{providers:[]}}));
    await empty.addInitScript(()=>{
      const observer=new MutationObserver(()=>{if(document.documentElement){document.documentElement.classList.add('desktop-client');observer.disconnect();}});
      observer.observe(document,{childList:true});
    });
    await empty.addInitScript(({settings, activity}) => {
      window.Android = {loadSettings:()=>settings, loadHistory:()=>'[]', agentActivity:()=>activity,
        publicCardPrivacy:()=>'redact-private', voiceState:()=>'{"state":"IDLE"}', updateState:()=>'idle',
        getAppInfo:()=>'', pcConnected:()=>true, requestMicPermission:()=>{}};
    }, {settings:JSON.stringify(previewSettings()), activity:previewTaskActivity()});
    await empty.goto(preview.origin,{waitUntil:'networkidle'});
    await empty.locator('#splash').waitFor({state:'hidden'});
    await empty.click('#settingsBtn');
    await empty.click('#settings-page-tab-1');
    await empty.waitForSelector('[data-tool-plugin="mcp-xhs"]');
    assert.equal(await empty.locator('[data-exclusive-group]').count(),0,'a group with no installed item stays hidden');
    await empty.close();
  }
  if (desktop) {
    radioMachine.verifyTrace([{event:'RD01',state:'Options'},{event:'RD03',state:'Selected'},{event:'RD04',state:'Options'}]);
    radioMachine.verifyTrace([{event:'RD02',state:'Hidden'}]);
    assert.throws(()=>radioMachine.verifyTrace([{event:'RD03',state:'Selected'}]));
  }
  console.log(machine.verifyCoverage([[{event:'PC01',state:'Tools'}, {event:'PC02',state:'Detail'},
    {event:'PC03',state:'Tools'}, {event:'PC04',state:'Tools'}, {event:'PC05',state:'Tools'}]]));
  if (process.argv[2]) await page.screenshot({path:(desktop?'desktop-':'')+process.argv[2]});
  await page.locator('[id^="settings-page-tab-"]').filter({hasText:'作者'}).click();
  const website = page.getByRole('link',{name:/Reduction 官网/});
  assert.equal(await website.getAttribute('href'),'https://ai.7-sunday.com/Reduction/');
  assert.equal(await website.getAttribute('target'),'_blank');
  await page.close();
 }
} finally { await preview.close(); }
