import assert from 'node:assert/strict';
import {openPreview} from '../../../support/browser/browser-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';

const preview = await openPreview();
const directory = [
  {id:'alpha', bound:true, scope:'scope-alpha'},
  {id:'beta', bound:true, scope:'scope-beta'}
];
const archived = {id:'archive', bound:false};
const empty = {items:[], total:0, offset:0, topicCounts:{}, internalLabels:[]};
const completed = {kind:'task', number:4, target:'task/4', title:'已结束的独立任务', status:'完成'};
const ready = {...empty, items:[completed], total:1, topicCounts:{bug:1}};
const refresh = '#runRows button::-p-text(刷新)';
const filter = '#runRows button[aria-controls="chiefFilterOptions"]';

async function newPhone() {
  const page = await preview.newPage();
  page.setDefaultTimeout(7000);
  await page.setViewport({width:390,height:844,deviceScaleFactor:1,isMobile:true,hasTouch:true});
  await page.emulateMediaFeatures([{name:'prefers-reduced-motion',value:'reduce'}]);
  await page.evaluateOnNewDocument(settings => {
    window.taskFixture = [];
    window.phoneConnectionState = 'connected';
    window.phoneConnectionFacts = {
      connected:{state:'connected',transport:'ssh',sshConnected:true,checkedAt:1000,validForMs:60000},
      disconnected:{state:'disconnected',transport:'ssh',sshConnected:false,checkedAt:0,validForMs:0}
    };
    window.deliverTaskReply = (id,payload) => window.Native.onTaskRead(id,JSON.stringify(payload));
    window.Android = {
      loadSettings:() => JSON.stringify(settings),
      publicCardPrivacy:() => 'redact-private',
      pcState:() => window.phoneConnectionState,
      pcConnectionStatus:() => JSON.stringify(window.phoneConnectionFacts[window.phoneConnectionState]),
      mikaPhoneSettings:() => JSON.stringify({enabled:false,configured:false,baseUrl:'http://127.0.0.1:8765'}),
      taskRead(id,action,raw) {
        if(action==='questions')queueMicrotask(()=>window.deliverTaskReply(id,{value:[]}));
        else window.taskFixture.push({id,action,args:JSON.parse(raw)});
      }
    };
  }, previewSettings());
  await page.goto(preview.origin+'/?capture=1', {waitUntil:'load'});
  await page.waitForSelector('#splash', {hidden:true});
  assert.deepEqual(await page.evaluate(()=>window.taskFixture),[]);
  return page;
}

async function request(page, action) {
  await page.waitForFunction(action=>window.taskFixture.some(item=>!item.claimed && item.action===action),{},action);
  return page.evaluate(action=>{
    const item=window.taskFixture.find(item=>!item.claimed && item.action===action);
    item.claimed=true;
    return item;
  },action);
}

const reply=(page,req,payload)=>page.evaluate((id,value)=>window.deliverTaskReply(id,value),req.id,payload);
const accessChanged=(page,state)=>page.evaluate(state=>{
  window.phoneConnectionState=state;
  window.Native.onPcConnection(state);
},state);
const authorizationChanged=page=>page.evaluate(()=>window.dispatchEvent(new Event('reduction-phone-workspace-access-changed')));
async function notice(page, text) {
  await page.waitForFunction(text=>document.querySelector('#runRows .chief-notice').textContent.includes(text),{},text);
}
async function content(page,text) {
  await page.waitForFunction(text=>document.querySelector('#runRows .chief-content').textContent.includes(text),{},text);
}

try {
  const page=await newPhone();
  try {
    const tabs=await page.$$eval('.topbar .tabs .tab',nodes=>nodes.map(node=>node.textContent.trim()));
    assert.deepEqual(tabs,['对话','任务'],'the phone top bar is 对话 and 任务, like the desktop');
    assert.equal(await page.$eval('#runProgress',node=>node.getAttribute('aria-label')),'工作区与任务',
      'the phone task pane keeps the old 工作区 wording');
    await page.tap('#openTasks');
    const first=await request(page,'directory');
    await page.waitForSelector('#runRows[aria-busy="true"]');
    await notice(page,'正在读取电脑工作区');
    assert.deepEqual(await page.evaluate(()=>window.taskFixture.map(r=>r.action)),['directory']);
    await reply(page,first,{value:[directory[0],archived]});
    const single=await request(page,'tasks');
    assert.deepEqual(single.args,{filter:'all',offset:0,topic:'all',overview:false,project:'alpha',scope:'scope-alpha'});
    await notice(page,'正在读取电脑任务');
    await reply(page,single,{value:ready});
    await content(page,completed.title);
    await page.waitForSelector('#runRows[aria-busy="true"]',{hidden:true});

    await page.tap('[data-task-target="task/4"]');
    const detail=await request(page,'record');
    assert.deepEqual(detail.args,{kind:'task',number:4,project:'alpha',scope:'scope-alpha'});
    await reply(page,detail,{value:{task:completed.title,result:'已保存的试验结果',dispatchError:''}});
    await content(page,'已保存的试验结果');
    await accessChanged(page,'connected');
    await accessChanged(page,'connected');
    assert.equal(await page.$eval('#runRows',n=>n.dataset.screen),'detail');
    await content(page,'已保存的试验结果');
    assert.equal(await page.evaluate(()=>window.taskFixture.filter(r=>r.action==='directory').length),1);
    await page.tap('#runRows .chief-crumbs button[title="alpha"]');
    await reply(page,await request(page,'tasks'),{value:ready});

    await page.tap(filter);
    await reply(page,await request(page,'topics'),{error:'类别服务不可用'});
    await notice(page,'无法读取工单类别');
    await content(page,completed.title);
    await page.tap(filter);
    await page.tap(filter);
    await reply(page,await request(page,'topics'),{value:{bug:'缺陷'}});
    await page.waitForFunction(()=>document.querySelector('[aria-label="筛选工单类别"] option[value=bug]')?.textContent==='缺陷（1）');
    await page.select('[aria-label="工单视图"]','orders');
    const orders=await request(page,'tasks');
    assert.equal(orders.args.overview,true);
    await reply(page,orders,{value:empty});
    await content(page,'此状态下暂无任务');

    await page.tap(refresh);
    const old=await request(page,'tasks');
    await authorizationChanged(page);
    const changed=await request(page,'directory');
    await reply(page,old,{value:ready});
    await reply(page,changed,{value:[...directory,archived]});
    await content(page,'选择工作区查看电脑任务');
    assert.equal(await page.$('[data-workspace="archive"]'),null);
    assert.equal(await page.$('[data-task-target="task/4"]'),null);
    assert.equal(await page.evaluate(()=>window.taskFixture.filter(r=>r.action==='tasks').length),4);

    await page.tap('[data-workspace="beta"]');
    const selected=await request(page,'tasks');
    assert.equal(selected.args.project,'beta');
    assert.equal(selected.args.scope,'scope-beta');
    await reply(page,selected,{error:'工作区绑定已变化，请重新打开工作区列表'});
    await notice(page,'无法读取电脑任务。工作区绑定已变化');
    assert.equal(await page.$eval('.chief-content',n=>n.textContent),'');
    await page.tap(refresh);
    await reply(page,await request(page,'tasks'),{value:empty});
    await content(page,'这个工作区暂无任务');
    assert.equal(await page.$eval('.chief-notice',n=>n.textContent),'');

    await accessChanged(page,'disconnected');
    await reply(page,await request(page,'directory'),{error:'请先连接电脑'});
    await notice(page,'无法读取电脑任务。请先连接电脑');
    assert.equal(await page.$eval('.chief-content',n=>n.textContent),'');
    await page.tap(refresh);
    await reply(page,await request(page,'directory'),{value:[]});
    await content(page,'没有可查看的工作区');
    assert.equal(await page.$eval('.chief-notice',n=>n.textContent),'');
    assert.deepEqual(page.previewErrors,[]);
  } finally {
    await page.browserContext().close();
  }
  console.log('PASS phone task navigation, completed standalone tasks, repeated connection state, authorization change, errors and retry');
} finally {
  await preview.close();
}
