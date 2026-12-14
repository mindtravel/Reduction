import assert from 'node:assert/strict';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';
import {openPreview,previewTaskActivity} from '../../../support/browser/playwright-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';

const {machine}=await readDocumentedMachine(new URL('../../../../../docs/plugin/harness/codex-subscription.md',import.meta.url),
  {section:'设置里的同一份状态',labels:{CA01:'两角色选用订阅',CA02:'改变模型与工具配置',CA03:'清空覆盖',CA04:'配置读取失败'}});
const preview=await openPreview();
try {
  const page=await preview.newPage({viewport:{width:840,height:850}});
  page.setDefaultTimeout(5500);
  await page.addInitScript(({settings,activity})=>{
    const observer=new MutationObserver(()=>{
      if(document.documentElement){document.documentElement.classList.add('desktop-client');observer.disconnect();}
    });
    observer.observe(document,{childList:true});
    window.Android={loadSettings:()=>settings, loadHistory:()=>'[]', agentActivity:()=>activity,listCards:()=>'[]',
      publicCardPrivacy:()=>'redact-private', voiceState:()=>'{"state":"IDLE"}', updateState:()=>'idle',
      getAppInfo:()=>'', pcConnected:()=>true, requestMicPermission:()=>{}};
  },{settings:JSON.stringify(previewSettings()),activity:previewTaskActivity()});
  let model='gpt-6.3-astra',enabled=false,fail=false;
  await page.route('**/tool-plugins',r=>r.fulfill({json:{plugins:[]}}));
  await page.route('**/task-harness',r=>{
    if(fail)return r.fulfill({status:503,body:'{}'});
    const profile={provider:'fixture',override:!!model,model,configured:true};
    return r.fulfill({json:{kind:'selected',active:'selected',providers:[{id:'selected',label:'当前任务'}],
      configuration:{roles:{assistant:profile,worker:profile},tools:[
        {id:'example',name:'自定义助手',provider:'fixture',installed:true,enabled:false},
        {id:'extra',name:'另一个程序',installed:true,enabled}
      ]}}});
  });
  await page.goto(preview.origin,{waitUntil:'networkidle'});
  await page.click('#settingsBtn');
  const active=page.locator('[data-harness-model]:not([hidden])');
  await active.first().waitFor({state:'attached'});
  const draft=await page.inputValue('#assistantModel');
  assert.equal(await active.count(),2);
  await page.click('#settings-page-tab-1');
  await page.click('input[name="pluginGroup"][value="agent"]');
  const tool=page.locator('[data-tool-plugin="local-example"]');
  const extra=page.locator('[data-tool-plugin="local-extra"] .catalog-availability');
  await tool.waitFor();
  assert.match(await tool.textContent(),/gpt-6.3-astra/);
  assert.match(await extra.textContent(),/未启用/);
  const selected={event:'CA01',state:'Selected'};
  const refresh=()=>page.evaluate(()=>window.dispatchEvent(new Event('reduction-task-harness-changed')));
  model='another-model';enabled=true;await refresh();
  await tool.getByText(/another-model/).first().waitFor({state:'attached'});
  assert.ok((await active.allTextContents()).every(value=>value.includes(model)));
  assert.match(await extra.textContent(),/已配置/);
  assert.doesNotMatch(await tool.textContent(),/gpt-6.3-astra/);
  model='';await refresh();
  await active.first().waitFor({state:'detached'});
  assert.equal(await page.inputValue('#assistantModel'),draft);
  model='gpt-6.3-astra';await refresh();
  await active.first().waitFor({state:'attached'});
  fail=true;await refresh();
  await tool.waitFor({state:'detached'});
  assert.doesNotMatch((await active.allTextContents()).join(' '),/gpt-6.3-astra/);
  console.log(machine.verifyCoverage([[selected,{event:'CA02',state:'Selected'},{event:'CA03',state:'Shared'}],
    [selected,{event:'CA04',state:'Unknown'}]]));
} finally {await preview.close();}
