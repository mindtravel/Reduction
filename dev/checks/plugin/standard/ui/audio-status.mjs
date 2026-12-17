import assert from 'node:assert/strict';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';
import {openPreview,previewTaskActivity} from '../../../support/browser/playwright-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';

const {machine,location} = await readDocumentedMachine(
  new URL('../../../../../docs/plugin/standard/settings/audio-status.md',import.meta.url),
  {section:'设备与策略',labels:{AS01:'展开手机音频',AS02:'切换并回读录音策略',AS03:'蓝牙断开',
    AS04:'设备读取失败',AS05:'设备重连并刷新',AS06:'收起后停止刷新',AS07:'查看本机输入',AS08:'拒绝保存并恢复选择'}});
const preview=await openPreview();
try {
  const traces=[];
  for (const desktop of [false,true]) {
    const trace=[];
    traces.push(trace);
    const page=await preview.newPage({viewport:{width:desktop?900:390,height:800}});
    page.setDefaultTimeout(6000);
    await page.addInitScript(({desktop,settings,activity})=>{
      if(desktop) {
        const mark=new MutationObserver(()=>{
          if(document.documentElement){document.documentElement.classList.add('desktop-client');mark.disconnect();}
        });
        mark.observe(document,{childList:true});
      }
      const f=window.audioFixture={policy:'music',calls:0,writes:[],blocked:false,
        status:{bluetooth:true,music:true,state:'ACTIVE',owner:'TURN',input:'phone',generation:1}};
      window.Android={loadSettings:()=>settings,loadHistory:()=>'[]',agentActivity:()=>activity,
        publicCardPrivacy:()=>'redact-private',voiceState:()=>'{"state":"IDLE"}',updateState:()=>'idle',
        getAppInfo:()=>'',pcConnected:()=>true,requestMicPermission:()=>{throw Error('unexpected capture');},
        capabilitySettings:raw=>{
          const change=JSON.parse(raw);
          f.calls++;
          if(change.action==='audioStatus')return JSON.stringify(f.status);
          if(change.id){f.writes.push(change);if(!f.blocked)f.policy=change.id;}
          const provider=(id,name,group='recording-priority')=>({id,name,description:name,mark:'音',local:true,
            enabled:group==='microphone'||id===f.policy,kind:'device',deviceProvider:group,exclusiveGroup:group});
          return JSON.stringify([provider('music','音乐优先'),provider('phone','手机麦克风优先'),
            provider('default','系统麦克风','microphone')]);
        }};
    },{desktop,settings:JSON.stringify(previewSettings()),activity:previewTaskActivity()});
    await page.route('**/capture/v2/microphones',r=>r.fulfill({json:{selected:'system',devices:[{id:'system',name:'系统默认'}]}}));
    await page.route('**/tool-plugins',r=>r.fulfill({json:{plugins:[]}}));
    await page.route('**/task-harness',r=>r.fulfill({json:{providers:[]}}));
    await page.goto(preview.origin,{waitUntil:'networkidle'});
    await page.locator('#splash').waitFor({state:'hidden'});
    await page.click('#settingsBtn');
    const group=page.locator('[data-phone-audio]');
    if(desktop){
      assert(await group.isHidden(),location('AS07'));
      await page.click('[data-audio-computer]');
      await page.locator('#windowsMicrophone').waitFor({state:'visible'});
      assert.equal(await page.locator('#windowsMicrophone').inputValue(),'system',location('AS07'));
      assert.equal(await page.evaluate(()=>audioFixture.calls),0);
      trace.push({event:'AS07',state:'Desktop'});
      await page.close();
      continue;
    }
    const status=group.locator('[role=status]');
    const policy=group.locator('[data-audio-group="recording-priority"]');
    await group.locator('summary').click();
    await status.filter({hasText:'蓝牙已连接'}).waitFor();
    assert.match(await status.innerText(),/蓝牙已连接.*媒体播放中.*手机麦克风/,location('AS01'));
    assert.equal(await policy.inputValue(),'music');
    assert.equal(await group.locator('#headsetMicInput').count(),1);
    trace.push({event:'AS01',state:'Open'});
    await policy.selectOption('phone');
    assert.equal(await policy.inputValue(),'phone',location('AS02'));
    assert.deepEqual(await page.evaluate(()=>audioFixture.writes),[{id:'phone',enabled:true}]);
    trace.push({event:'AS02',state:'Open'});
    await page.evaluate(()=>audioFixture.blocked=true);
    await policy.selectOption('music');
    assert.equal(await policy.inputValue(),'phone',location('AS08'));
    assert.match(await group.innerText(),/未保存/);
    trace.push({event:'AS08',state:'Open'});
    await page.evaluate(()=>audioFixture.status={bluetooth:false,music:false,state:'IDLE',generation:2});
    await status.filter({hasText:'蓝牙未连接'}).waitFor();
    assert.doesNotMatch(await status.innerText(),/手机麦克风|媒体播放中/,location('AS03'));
    trace.push({event:'AS03',state:'Offline'});
    await page.evaluate(()=>audioFixture.status=null);
    await status.filter({hasText:'暂不可用'}).waitFor();
    assert.doesNotMatch(await status.innerText(),/蓝牙未连接/,location('AS04'));
    trace.push({event:'AS04',state:'Unknown'});
    await page.evaluate(()=>audioFixture.status={bluetooth:true,music:false,state:'IDLE',generation:3});
    await status.filter({hasText:'蓝牙已连接'}).waitFor();
    trace.push({event:'AS05',state:'Open'});
    await group.locator('summary').click();
    const calls=await page.evaluate(()=>audioFixture.calls);
    await page.waitForTimeout(3200);
    assert.equal(await page.evaluate(()=>audioFixture.calls),calls,location('AS06'));
    trace.push({event:'AS06',state:'Closed'});
    await page.click('#settings-page-tab-1');
    await page.locator('[data-tool-plugin="mcp-xhs"]').waitFor({state:'attached'});
    assert.equal(await page.locator('[data-tool-plugin="music"]').count(),0);
    await page.close();
  }
  console.log(machine.verifyCoverage(traces));
}finally{await preview.close();}
