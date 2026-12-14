import assert from 'node:assert/strict';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';
import {openPreview,previewTaskActivity} from '../../../support/browser/playwright-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';

const {machine}=await readDocumentedMachine(new URL('../../../../../docs/plugin/harness/codex-subscription.md',import.meta.url),
  {section:'设置里的同一份状态',labels:{CA01:'两角色选用订阅',CA02:'改变模型与工具配置',CA03:'清空覆盖',CA04:'配置读取失败',
    CA05:'查看电脑派工与执行',CA06:'电脑模型更新',CA07:'电脑状态失效'}});
const preview=await openPreview();
try {
  const page=await preview.newPage({viewport:{width:840,height:850}});
  page.setDefaultTimeout(5500);
  await page.addInitScript(({settings,activity})=>{
    const observer=new MutationObserver(()=>{
      if(document.documentElement){document.documentElement.classList.add('desktop-client');observer.disconnect();}
    });
    observer.observe(document,{childList:true});
    window.Android={loadSettings:()=>settings,
      saveSettings:raw=>{window.sharedSave=raw;return JSON.stringify({version:1,ok:true,settings:JSON.parse(settings)});}, loadHistory:()=>'[]', agentActivity:()=>activity,listCards:()=>'[]',
      publicCardPrivacy:()=>'redact-private', voiceState:()=>'{"state":"IDLE"}', updateState:()=>'idle',
      getAppInfo:()=>'', pcConnected:()=>true, requestMicPermission:()=>{}};
  },{settings:JSON.stringify(previewSettings()),activity:previewTaskActivity()});
  let model='gpt-6.3-astra',enabled=false,fail=false,revision=5;
  let login='ready',harnessReads=0,refreshing=true,workerFails=false;
  const capabilities={inputs:['text','image'],outputs:['text'],tools:true,source:'fixture'};
  const models=['gpt-6.3-astra','another-model'].map((model,index)=>({
    provider:'fixture',name:'自定义助手',model,installed:true,
    capabilities:index?{...capabilities,inputs:['text'],tools:false}:capabilities
  }));
  const workspace={project:'test',workspaceId:'id',workspaceBinding:'scope'};
  await page.route('**/chief/voice-service-settings',r=>r.fulfill({json:{
    ok:true,service:'separate',revision:0,doubaoVoice:'',doubaoCredentialSet:false
  }}));
  await page.route('**/chief/panel',r=>{
    const req=r.request().postDataJSON();
    assert.equal(req.workspaceBinding,workspace.workspaceBinding);
    assert.equal(req.workspaceId,workspace.workspaceId);
    const reply=body=>r.fulfill({json:{status:200,body:JSON.stringify(body)}});
    if(req.method==='GET')return reply({blocks:{
      eval:{revision,value:{mode:'observe',model:model?{provider:'fixture',model}:null}},
      executor:{revision:5,value:{maxWorkers:2}}
    }});
    if(req.path==='settings/executor'){
      assert(workerFails);
      assert.equal(JSON.parse(req.body).value.maxWorkers,2);
      return r.fulfill({json:{status:409,body:'{}'}});
    }
    assert.equal(req.path,'settings/eval');
    const edit=JSON.parse(req.body);
    assert.equal(edit.value.mode,'observe');
    assert.equal(edit.revision,revision);
    model=edit.value.model?.model||'';
    return reply({saved:true,revision:++revision});
  });
  await page.route('**/tool-plugins',r=>r.fulfill({json:{plugins:[]}}));
  await page.route('**/task-harness',r=>{
    harnessReads++;
    if(fail)return r.fulfill({status:503,body:'{}'});
    const shared={provider:'deepseek',model:'deepseek-flash',override:false,configured:true,revision:5,
      capabilities:{...capabilities,inputs:['text','audio']}};
    const profile=model?{provider:'fixture',override:true,model,configured:true,revision,
      capabilities:models.find(item=>item.model===model).capabilities}:{...shared,revision};
    const pending=refreshing;
    refreshing=false;
    return r.fulfill({json:{kind:'selected',active:'selected',providers:[{id:'selected',label:'当前任务'}],
      configuration:{workspace,refreshing:pending,models:pending?[]:models.map(item=>({...item,login})),
        roles:{assistant:profile,worker:revision===5?profile:shared},tools:[
        {id:'example',name:'自定义助手',provider:'fixture',defaultModel:'never-use-tool-default',installed:true,enabled:false},
        {id:'extra',name:'另一个程序',installed:true,enabled}
      ]}}});
  });
  await page.goto(preview.origin,{waitUntil:'networkidle'});
  await page.click('#settingsBtn');
  const active=page.locator('[data-harness-model]:not([hidden])');
  await active.first().waitFor({state:'attached'});
  const draft=await page.inputValue('#assistantModel');
  assert.equal(await active.count(),2);
  const select=page.locator('#assistantProfile');
  const info=page.locator('[data-model-role="assistant"] [data-model-capabilities]');
  await info.filter({hasText:'已登录'}).waitFor({state:'attached'});
  assert(harnessReads>=2);
  assert.match(await info.textContent(),/输入.*文字.*图片.*输出.*文字.*工具/);
  assert.doesNotMatch(await info.textContent(),/输出.*图片/);
  assert.doesNotMatch(await select.textContent(),/never-use-tool-default/);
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
  const {machine:choices}=await readDocumentedMachine(new URL('../../../../../docs/plugin/harness/codex-subscription.md',import.meta.url),
    {section:'保存角色选择',labels:{MS01:'选择另一种模型',MS02:'读回订阅',MS03:'读回共享配置',MS04:'版本变化或读回不符',
      MS05:'放弃修改',MS06:'切换同一服务下的模型',MS07:'刷新能力与登录状态',MS08:'另一角色保存失败'}});
  fail=false;model='';await refresh();
  const subscription=select.locator('option').filter({hasText:'gpt-6.3-astra'});
  await subscription.waitFor({state:'attached'});
  assert.equal(await select.locator('option').filter({hasText:'自定义助手'}).count(),2);
  const id=await subscription.getAttribute('value');
  const alternate=await select.locator('option').filter({hasText:'another-model'}).getAttribute('value');
  assert.notEqual(id,alternate);
  const api=page.locator('[data-model-role="assistant"] [data-model-api]');
  const change=async value=>{
    await select.selectOption(value);
    assert.equal(await select.inputValue(),value);
    assert.equal(await api.isVisible(),value==='deepseek');
  };
  await page.click('#settings-page-tab-0');
  await page.click('[data-model-role="assistant"] summary');
  assert.equal(await select.inputValue(),'deepseek');
  assert.match(await info.textContent(),/文字、音频/);
  assert.equal(await select.locator('option[value="deepseek"]').count(),1);
  assert.equal(draft,'deepseek-flash');
  await page.fill('#assistantBase','https://custom.example/v1');
  assert.doesNotMatch(await info.textContent(),/图片|音频/);
  await page.fill('#assistantBase',previewSettings().roleModels.assistant.deepseek.baseUrl);
  assert.match(await info.textContent(),/文字、音频/);
  await change(id);
  await change(alternate);
  assert.match(await info.textContent(),/已登录/);
  assert.doesNotMatch(await info.textContent(),/图片|工具/);
  login='signed_out';await refresh();
  await info.filter({hasText:'未登录'}).waitFor({state:'attached'});
  assert.equal(await select.inputValue(),alternate);
  login='ready';
  await page.click('#discardSettingsDraft');
  const reopen=async value=>{
    await page.waitForSelector('#settingsSheet',{state:'hidden'});
    await page.click('#settingsBtn');
    await page.waitForFunction(value=>document.querySelector('#assistantProfile [data-task]')&&
      document.querySelector('#assistantProfile').value===value,value);
  };
  await reopen('deepseek');
  await change(id);
  await page.click('#saveSettings');
  await reopen(id);
  assert.equal(model,'gpt-6.3-astra');
  assert.equal(await page.inputValue('#workerPlugin'),'deepseek');
  assert.equal(await api.isVisible(),false);
  await change('deepseek');
  assert.equal(await page.inputValue('#assistantModel'),draft);
  assert.doesNotMatch(await info.textContent(),/已登录|工具调用/);
  await page.click('#saveSettings');
  await reopen('deepseek');
  assert.equal(model,'');
  await change(alternate);
  await page.click('#saveSettings');
  await reopen(alternate);
  assert.equal(model,'another-model');
  await change(id);
  workerFails=true;
  await page.click('[data-model-role="worker"] summary');
  await page.selectOption('#workerPlugin',id);
  await page.click('#saveSettings');
  await page.locator('#modelSettingsMessage').filter({hasText:/重新读取/}).waitFor({state:'attached'});
  assert.equal(model,'another-model');
  assert.equal(await select.inputValue(),id);
  assert.equal(await page.inputValue('#workerPlugin'),id);
  await page.click('#discardSettingsDraft');
  await reopen(alternate);
  await change('deepseek');
  await page.click('#saveSettings');
  await reopen('deepseek');
  assert.equal(model,'');
  await change(id);
  revision++;
  login='wrong_auth';await refresh();
  await info.filter({hasText:'登录方式'}).waitFor({state:'attached'});
  await page.click('#saveSettings');
  await page.locator('#modelSettingsMessage').filter({hasText:/重新读取/}).waitFor({state:'attached'});
  assert.equal(model,'');
  assert.equal(await select.inputValue(),id);
  const saved=await page.evaluate(()=>JSON.parse(window.sharedSave));
  assert.deepEqual(saved.settings.roleModels,saved.original.roleModels);
  const edit={event:'MS01',state:'Draft'};
  console.log(choices.verifyCoverage([[edit,{event:'MS02',state:'Saved'}],[edit,{event:'MS03',state:'Saved'}],
    [edit,{event:'MS04',state:'Failed'}],[edit,{event:'MS06',state:'Draft'},{event:'MS07',state:'Draft'},{event:'MS05',state:'Dropped'}],
    [edit,{event:'MS08',state:'Failed'}]]));

  const phone=await preview.newPage({viewport:{width:390,height:844},isMobile:true,hasTouch:true});
  await phone.addInitScript(({settings,activity,capabilities})=>{
    window.remote='demo';
    window.Android={loadSettings:()=>settings,loadHistory:()=>'[]',agentActivity:()=>activity,listCards:()=>'[]',
      voiceState:()=>'{"state":"IDLE"}',updateState:()=>'idle',pcConnected:()=>true,requestMicPermission:()=>{},
      getAppInfo:()=>'',resolveModelProfile:(role,raw)=>{
        const draft=JSON.parse(raw);
        return JSON.stringify({version:1,plugin:draft.plugin,model:draft[draft.plugin].model,known:true,
          route:'local',localReady:true,taskRole:window.remote?{
            provider:'fixture',model:window.remote+'-'+role,configured:true,capabilities
          }:undefined});
      }};
  },{settings:JSON.stringify(previewSettings()),activity:previewTaskActivity(),capabilities});
  await phone.goto(preview.origin,{waitUntil:'networkidle'});
  await phone.click('#settingsBtn');
  await phone.click('[data-model-role="assistant"] summary');
  await phone.click('[data-model-role="worker"] summary');
  const remote=phone.locator('[data-paired-task]');
  assert.match(await remote.nth(0).innerText(),/电脑派工.*demo-assistant.*图片/);
  assert.match(await remote.nth(1).innerText(),/电脑执行.*demo-worker.*工具调用/);
  await phone.fill('#assistantModel','unchanged-draft');
  await phone.evaluate(()=>{window.remote='new';window.Native.onPcTaskModelsChanged();});
  assert.match(await remote.nth(0).innerText(),/new-assistant/);
  assert.equal(await phone.inputValue('#assistantModel'),'unchanged-draft');
  await phone.evaluate(()=>{window.remote='';window.dispatchEvent(new Event('reduction-phone-workspace-access-changed'));});
  assert.deepEqual(await remote.allTextContents(),['','']);
  assert.equal(await phone.inputValue('#assistantProfile'),'deepseek');
  assert.equal(await phone.inputValue('#assistantModel'),'unchanged-draft');
  console.log(machine.verifyCoverage([[selected,{event:'CA02',state:'Selected'},{event:'CA03',state:'Shared'}],
    [selected,{event:'CA04',state:'Unknown'}],[{event:'CA05',state:'Paired'},
      {event:'CA06',state:'Paired'},{event:'CA07',state:'Unknown'}]]));
} finally {await preview.close();}
