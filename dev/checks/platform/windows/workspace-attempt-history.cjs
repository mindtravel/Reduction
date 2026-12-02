const {saveSettings} = require('../../support/desktop/settings-fixture.cjs');
// Run with a built desktop distribution, Playwright and Chromium. All data, profiles and model settings are synthetic.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const os = require('node:os');
const http = require('node:http');
const {spawn} = require('node:child_process');
const {once} = require('node:events');
const {createHash,randomUUID} = require('node:crypto');
const {DatabaseSync} = require('node:sqlite');
const {seedAgentLedger} = require('../../support/desktop/agent-ledger-fixture.cjs');
const {chromium} = require('playwright');

const repo=path.resolve(__dirname,'../../../..');
const root=fs.mkdtempSync(path.join(os.tmpdir(),'reduction-workspace-attempts-'));
const dir=name=>{const p=path.join(root,name);fs.mkdirSync(p,{recursive:true});return p;};
const hash=bytes=>createHash('sha256').update(bytes).digest('hex');
const sleep=ms=>new Promise(r=>setTimeout(r,ms));
const project='history-fixture',other='unrelated-fixture',folder=dir('workspace'),second=dir('second');
const samples=[
  [41,'旧尝试查阅','失败','First attempt could not finish.\n\n'+'Synthetic diagnostic details. '.repeat(20)+'FAILURE-END',{dispatchError:'FIRST-DISPATCH-ERROR'}],
  [42,'旧尝试查阅','完成','successful second attempt',{previousAttempt:41}],
  [43,'旧尝试查阅','失败','later failed attempt',{previousAttempt:42}],
  [49,'前置节点','完成','source output',{workflowId:'plan',nodeId:'source'}],
  [51,'历史节点','失败','not delivered',{workflowId:'plan',nodeId:'node',phase:'not_sent',dispatchError:'NODE-DISPATCH-ERROR\n\n'+'Synthetic dispatch details. '.repeat(20)+'NODE-ERROR-END'}],
  [52,'历史节点','完成','node result',{workflowId:'plan',nodeId:'node',previousAttempt:51}],
  [53,'节点的独立复核','待验收','independent review',{reviewOf:52,reviewVerdict:'PASS'}],
  [61,'旧接口详情','失败','old interface first',{}],
  [62,'旧接口详情','完成','old interface latest',{previousAttempt:61}],
  [81,'别处任务','完成','UNRELATED-MARKER',{projectId:other,folder:second}],
];
const oldHistory={kind:'task',number:61};
const env={...Object.fromEntries(Object.entries(process.env).filter(([k])=>!k.startsWith('REDUCTION_'))),
  REDUCTION_ROOT:repo,REDUCTION_CONFIG_DIR:dir('config'),REDUCTION_DATA_DIR:dir('data'),REDUCTION_TOOLS_DIR:dir('tools'),
  USERPROFILE:dir('home'),APPDATA:dir('roaming'),LOCALAPPDATA:dir('local'),TMP:dir('tmp'),TEMP:dir('tmp'),DEEPSEEK_API_KEY:''};
const library=process.env.REDUCTION_TEST_LIBRARY||path.join(repo,'platform/windows/build/install/reduction/lib');
const cp=[process.env.REDUCTION_TEST_CLASSES,path.join(library,'*')].filter(Boolean).join(path.delimiter);
const evidence={synthetic:true,jarSha256:hash(fs.readFileSync(path.join(library,'desktop.jar'))),screens:[]};
let host,browser,origin,stderr='';
async function post(route,input){
  const res=await fetch(origin+route,{method:'POST',headers:{'X-Reduction':'1','Content-Type':'application/json'},body:JSON.stringify(input)});
  const json=await res.json();assert.equal(res.status,200,JSON.stringify(json));return json;
}
async function start(){
  const runs=samples.map(([number,taskTitle,outcome,result,extra])=>({number,id:'fixture-'+number,task:'Goal of '+number,taskTitle,
    projectId:project,folder,folderName:'Bound',phase:'observed',startedAt:number*10,endedAt:number*10+5,
    write:false,outcome,result,...extra}));
  seedAgentLedger(path.join(env.REDUCTION_DATA_DIR,'harness.sqlite3'),{schemaVersion:1,last:81,runs,conflicts:[]});
  fs.writeFileSync(path.join(env.REDUCTION_DATA_DIR,'agent-workflow.json'),JSON.stringify({plans:{plan:{title:'Plan',nodes:[
    {id:'source',title:'前置节点',task:'Synthetic prerequisite',deps:[],status:'已验收',runNumber:49,attempts:1,updatedAt:500},
    {id:'node',title:'历史节点',task:'Node goal',deps:['source'],status:'已验收',runNumber:52,attempts:2,result:'node result',updatedAt:535}
  ]}}}));
  const reserve=http.createServer();reserve.listen(0,'127.0.0.1');await once(reserve,'listening');
  const port=reserve.address().port;await new Promise(r=>reserve.close(r));origin='http://127.0.0.1:'+port;
  host=spawn(process.env.REDUCTION_TEST_JAVA||'java',['-XX:-UsePerfData','-Djava.io.tmpdir='+env.TEMP,'-Duser.home='+env.USERPROFILE,
    '-cp',cp,'com.mindtravel.reduction.app.desktop.DesktopEntryKt',String(port)],{env,cwd:root,stdio:['ignore','ignore','pipe'],windowsHide:true});
  host.stderr.on('data',b=>stderr=(stderr+b).slice(-1200));
  let ready=false;for(let n=0;n<150;n++){try{if((await fetch(origin+'/personal/health',{headers:{'X-Reduction':'1'}})).ok){ready=true;break;}}catch{}if(host.exitCode!==null)throw Error(stderr);await sleep(100);}
  assert(ready,'Isolated host unavailable');
  const cfg=JSON.parse((await post('/bridge/loadSettings',[])).result);
  cfg.autoSpeak=false;cfg.agentDirectories=[{projectId:project,path:folder,writable:false},{projectId:other,path:second,writable:false}];
  for(const role of Object.values(cfg.roleModels)){role.plugin='dsh';role.dsh={model:'fixture',key:'synthetic',baseUrl:'http://127.0.0.1:1/v1'};}
  assert((await saveSettings(async (method,args)=>(await post('/bridge/'+method,args)).result, cfg)));
  const db=new DatabaseSync(path.join(env.REDUCTION_DATA_DIR,'workspace-chiefs','tickets.sqlite3'));
  try{
    db.exec('PRAGMA busy_timeout=5000');
    const insert=db.prepare('INSERT INTO ticket(id,project,intent,status,updated,body) VALUES(?,?,?,?,?,?)');
    for(const [goal,nodes] of [
      ['原生依赖样本',[{id:'n1',title:'收集样本',deps:[]},{id:'n2',title:'检查样本',deps:['n1']},{id:'n3',title:'独立节点',deps:[]}]],
      ['历史无边样本',[{id:'n1',title:'没有依赖字段'},{id:'n2',title:'没有前置',deps:[]}]]
    ]){
      const id=randomUUID(),updated=Date.now();
      const body={id,goal,root:fs.realpathSync.native(folder),project,status:'done',phase:'已交付',epoch:1,
        updated,sources:[],nodes:nodes.map(n=>({...n,status:'done',attempts:1})),result:goal+' 已完成'};
      insert.run(id,project,id,'done',updated,JSON.stringify(body));
    }
  }finally{db.close();}
  const listing=await post('/chief/tasks',{project,filter:'all',overview:false});
  assert.equal(listing.items.filter(r=>r.kind==='task'&&r.title==='旧尝试查阅').length,1);
  assert.equal(listing.items.filter(r=>r.title==='历史节点').length,1);
  assert(!JSON.stringify(listing).includes('UNRELATED-MARKER'));
  const code=await fetch(origin+'/workspace-chief.js');
  evidence.servedJsSha256=hash(Buffer.from(await code.arrayBuffer()));
  evidence.checkoutJsSha256=hash(fs.readFileSync(path.join(repo,'build/generated/webAssets/workspace-chief.js')));
}
async function exercise(width){
  const page=await browser.newPage({viewport:{width,height:850}}),reads=[];
  const row=title=>page.locator('#runRows .chief-row[data-task-kind]').filter({hasText:title});
  const panel=page.locator('#runRows');
  try{
    await page.route('**/bridge/agentActivityDetail',async route=>{
      const key=JSON.parse(route.request().postDataJSON()[0]);reads.push(key);
      if (key.kind==='task' && ((key.number===41 && width===390) || key.number===oldHistory.number)){
        const response=await route.fetch();
        const wrapper=await response.json(),parsed=JSON.parse(wrapper.result);
        if(key.number===oldHistory.number)delete parsed.history;
        else if(width===390)parsed.history.splice(1,0,parsed.history[0]);
        wrapper.result=JSON.stringify(parsed);
        await route.fulfill({response,json:wrapper});
      }else await route.continue();
    });
    await page.goto(origin);
    await page.locator('#splash').waitFor({state:'hidden'});
    await page.locator('#openChief').click();
    await page.locator('[data-workspace="'+project+'"]').click();
    await panel.getByRole('button',{name:'筛选',exact:true}).click();
    await panel.getByLabel('工单视图',{exact:true}).selectOption('originals');
    await row('旧尝试查阅').waitFor();
    assert.equal(reads.length,0,'Task list prefetched detail');
    assert.equal(await row('旧尝试查阅').count(),1);
    assert.equal(await row('历史节点').count(),1);
    await row('旧尝试查阅').focus();await page.keyboard.press('Enter');
    const rows=panel.locator('.chief-attempt');
    await rows.first().waitFor({timeout:4000});
    const headers=()=>rows.locator('summary strong').allTextContents();
    const taskHeaders=await headers();
    assert.deepEqual(taskHeaders,['#41-0 · 执行 · 失败','#41-1 · 执行 · 完成','#41-2 · 执行 · 失败']);
    assert.deepEqual(reads,[{kind:'task',number:41}]);
    const first=rows.nth(0),firstToggle=first.locator('summary');
    assert((await firstToggle.innerText()).includes('FIRST-DISPATCH-ERROR'));
    assert(!(await panel.innerText()).includes('FAILURE-END'));
    await firstToggle.focus();await page.keyboard.press('Enter');
    await first.locator('pre').filter({hasText:'FAILURE-END'}).waitFor();
    const firstResult=await first.locator('pre').filter({hasText:'FAILURE-END'}).innerText();
    assert.equal(firstResult,samples[0][3]);
    assert.deepEqual(reads.at(-1),{kind:'attempt',number:41});
    assert((await first.innerText()).includes('FIRST-DISPATCH-ERROR'));
    await page.keyboard.press('Escape');
    assert.equal(await first.evaluate(e=>e.open),false);
    assert(await firstToggle.evaluate(e=>document.activeElement===e));
    await firstToggle.click();await first.locator('pre').first().waitFor();await firstToggle.click();
    assert.equal(reads.filter(k=>k.kind==='attempt'&&k.number===41).length,1,'Cached attempt was fetched twice');
    const third=rows.nth(2);
    await third.locator('summary').click();await third.locator('pre').filter({hasText:'later failed attempt'}).waitFor();
    await page.keyboard.press('Escape');await page.keyboard.press('Escape');
    await row('旧尝试查阅').waitFor();await page.waitForFunction(()=>document.activeElement?.dataset.taskTarget==='task/41');
    await row('历史节点').click();
    await rows.first().waitFor();const nodeHeaders=await headers();
    assert.deepEqual(nodeHeaders,['#51-0 · 执行 · 失败','#51-1 · 执行 · 完成','#53-0 · 复核 · 待验收']);
    assert.deepEqual(reads.at(-1),{kind:'node',planId:'plan',nodeId:'node'});
    await rows.first().locator('summary').click();
    await rows.first().locator('pre').filter({hasText:'NODE-ERROR-END'}).waitFor();
    assert.deepEqual(reads.at(-1),{kind:'attempt',number:51});
    const overflow=await rows.first().evaluate(e=>e.scrollWidth-e.clientWidth);
    assert(overflow<=2,'Attempt detail overflow '+overflow+' px');
    let screenshot;
    if(process.env.REDUCTION_ATTEMPTS_EVIDENCE){
      const file=process.env.REDUCTION_ATTEMPTS_EVIDENCE+'.'+width+'.png';
      const png=await page.screenshot({path:file});
      screenshot={file:path.basename(file),sha256:hash(png)};
    }
    await page.keyboard.press('Escape');await page.keyboard.press('Escape');
    await row('历史节点').waitFor();await page.waitForFunction(()=>document.activeElement?.dataset.taskTarget==='node/plan/node');
    await row('旧接口详情').click();await panel.locator('.chief-content > p').filter({hasText:'old interface latest'}).waitFor();
    assert.equal(await panel.locator('.chief-attempt summary strong').count(),0);
    const ordinary=panel.locator('.chief-attempt').filter({hasText:'查看完整记录'});
    await ordinary.locator('summary').click();
    assert.equal(await ordinary.locator('pre').filter({hasText:'old interface latest'}).innerText(),'old interface latest');
    assert(!reads.some(x=>x.number===81));
    evidence.screens.push({width,reads,taskHeaders,nodeHeaders,firstResultSha256:hash(firstResult),noHistoryFallback:true,overflow,escapeRestoredFocus:true,screenshot});
    console.log('PASS '+width+'px ordered task/node attempts, full receipts on demand, older interface, Escape and focus');
  }finally{await page.close();}
}
async function exerciseStandaloneActivity() {
  const snapshot=(await post('/bridge/agentActivityHistory',[])).result;
  const details={};
  for(const target of [{kind:'task',number:41},{kind:'attempt',number:41},{kind:'attempt',number:43}]){
    const key=JSON.stringify(target);
    details[key]=(await post('/bridge/agentActivityDetail',[key])).result;
  }
  const page=await browser.newPage({viewport:{width:1440,height:900}});
  try{
    await page.addInitScript(({snapshot,details})=>{
      window.activityReads=[];
      window.Android={
        agentActivityHistory:()=>snapshot,
        agentActivityDetail:key=>{
          window.activityReads.push(JSON.parse(key));
          return details[key] || '{}';
        }
      };
    },{snapshot,details});
    const fixture=origin+'/__standalone-activity-fixture';
    await page.route(fixture,route=>route.fulfill({contentType:'text/html; charset=utf-8',body:
      '<link rel="stylesheet" href="/css/app.css"><link rel="stylesheet" href="/css/skins.css">'+
      '<style>#cardsPage{display:flex;flex-direction:column;height:calc(100vh - 24px)}</style>'+
      '<button id="agentActivity"></button><section id="cardsPage"><section id="runProgress"><div id="runRows"></div></section></section><section id="cardPage" class="hidden"><div id="cardBody"></div></section>'
    }));
    await page.goto(fixture);
    await page.evaluate(async raw=>{
      const activity=await import('/js/features/agents/activity.js');
      activity.update(raw);
      activity.setLedgerView(true);
    },snapshot);
    const task=page.locator('.run-item').filter({hasText:'旧尝试查阅'});
    const node=page.locator('.run-node-title').filter({hasText:'历史节点'});
    assert.equal(await task.locator('.run-item-name').innerText(),'#41-1 旧尝试查阅');
    assert.equal(await node.innerText(),'#51-1 历史节点');
    await page.locator('.run-dependency-details summary').click();
    assert.deepEqual(await page.locator('.run-graph svg text').allTextContents(),['49-0','51-1']);
    assert.equal(await page.locator('.run-graph .run-edge').count(),1);
    await task.locator('summary[data-detail]').click();
    await task.locator('.run-history summary').click();
    const attempts=task.locator('select.run-history-select');
    assert.deepEqual(await attempts.locator('option').allTextContents(),[
      '#41-2 · 执行 · 失败','#41-1 · 执行 · 完成','#41-0 · 执行 · 失败'
    ]);
    await attempts.selectOption('41');
    await task.locator('pre').filter({hasText:'FAILURE-END'}).waitFor();
    const reads=await page.evaluate(()=>window.activityReads);
    assert.deepEqual(reads.at(-1),{kind:'attempt',number:41});
    const themes=[];
    const panel=page.locator('#runProgress.ledger-full');
    const disclosure=task.locator('details.run-record');
    const toggle=disclosure.locator(':scope > summary');
    for(const skin of ['white_minimal','original']){
      await page.evaluate(skin=>{document.documentElement.dataset.skin=skin;},skin);
      if(await disclosure.evaluate(d=>d.open))await toggle.click();
      assert.equal(await disclosure.evaluate(d=>d.open),false);
      await toggle.click();
      assert.equal(await disclosure.evaluate(d=>d.open),true);
      const styles=await panel.evaluate(el=>{
        const s=getComputedStyle(el);
        return {background:s.backgroundColor,border:[s.borderTopWidth,s.borderRightWidth,s.borderBottomWidth,s.borderLeftWidth],
          radius:s.borderRadius,shadow:s.boxShadow,palette:s.getPropertyValue('--bg').trim(),height:el.getBoundingClientRect().height};
      });
      let screenshot;
      if(process.env.REDUCTION_ATTEMPTS_EVIDENCE){
        const file=process.env.REDUCTION_ATTEMPTS_EVIDENCE+'.ledger-'+skin+'.png';
        screenshot={file:path.basename(file),sha256:hash(await page.screenshot({path:file}))};
      }
      await toggle.click();
      assert.equal(await disclosure.evaluate(d=>d.open),false);
      themes.push({skin,styles,screenshot,expandAndCollapse:true});
    }
    assert.notEqual(themes[0].styles.palette,themes[1].styles.palette);
    for(const {skin,styles} of themes){
      assert(styles.height>800,skin+' ledger did not fill the fixture viewport');
      assert.deepEqual(styles.border,['0px','0px','0px','0px'],skin+' ledger border');
      assert.equal(styles.radius,'0px',skin+' ledger radius');
      assert.equal(styles.shadow,'none',skin+' ledger shadow');
      assert.equal(styles.background,'rgba(0, 0, 0, 0)',skin+' ledger background');
    }
    evidence.standalone={task:'#41-1',node:'#51-1',dependencyLabel:'51-1',reads,themes};
    console.log('PASS standalone activity list, attempt selector and dependency graph use ledger labels');
  }finally{await page.close();}
}
async function exerciseWorkspaceGraphs() {
  const page=await browser.newPage({viewport:{width:390,height:850}});
  const panel=page.locator('#runRows');
  const graphReads=[];
  page.on('request',request=>{
    if(request.url()===origin+'/chief/record')graphReads.push(request.postDataJSON());
  });
  try{
    await page.goto(origin);
    await page.locator('#splash').waitFor({state:'hidden'});
    await page.locator('#openChief').click();
    await panel.locator('[data-workspace="'+project+'"]').click();
    await page.locator('#runRows[data-screen="tasks"]').waitFor();
    const alias=await page.evaluateHandle(()=>{
      const link=document.createElement('a');link.href='#card=%2Ftask-ledger';
      link.textContent='任务账本';document.body.prepend(link);return link;
    });
    await alias.asElement().evaluate(link=>link.click());
    await page.locator('#runRows[data-screen="directory"]').waitFor();
    await panel.locator('[data-workspace="'+project+'"]').click();
    await panel.getByRole('button',{name:'筛选',exact:true}).click();
    await panel.getByLabel('工单视图',{exact:true}).selectOption('originals');
    const open=async title=>{
      await panel.locator('.chief-row[data-task-kind]').filter({hasText:title}).click();
      const group=panel.locator('.run-dependency-details');await group.locator('summary').click();
      await group.locator('.run-nodes').waitFor();return group;
    };
    const back=()=>panel.getByRole('button',{name:project,exact:true}).click();
    const captureGraph=async (group, name)=>{
      const proof={
        nodes:await group.locator('.run-nodes li').count(),
        edges:await group.locator('.run-edge title').allTextContents()
      };
      if(process.env.REDUCTION_ATTEMPTS_EVIDENCE){
        const file=process.env.REDUCTION_ATTEMPTS_EVIDENCE+'.'+name+'.png';
        const png=await panel.screenshot({path:file});
        proof.screenshot={file:path.basename(file),sha256:hash(png)};
      }
      return proof;
    };
    evidence.workspaceGraphs={};
    const native=await open('原生依赖样本');
    assert.deepEqual(await native.locator('svg text').allTextContents(),['n1','n2','n3']);
    assert.deepEqual(await native.locator('.run-edge title').allTextContents(),['收集样本 → 检查样本']);
    assert.equal(await native.locator('.run-nodes li').count(),3);
    assert.equal(await native.locator('.run-dot[aria-label="已交付"]').count(),3);
    evidence.workspaceGraphs.native=await captureGraph(native,'native-graph');
    await back();
    const parallel=await open('历史无边样本');
    assert.deepEqual(await parallel.locator('.run-nodes strong').allTextContents(),['没有依赖字段','没有前置']);
    assert.equal(await parallel.locator('svg').count(),0);
    evidence.workspaceGraphs.parallel={
      nodes:await parallel.locator('.run-nodes strong').allTextContents(),
      edges:await parallel.locator('.run-edge').count()
    };
    await back();
    assert.equal(graphReads.length,0);
    const legacy=await open('历史节点');
    assert.deepEqual(await legacy.locator('svg text').allTextContents(),['49-0','51-1']);
    assert.deepEqual(await legacy.locator('.run-edge title').allTextContents(),['前置节点 → 历史节点']);
    assert.equal(graphReads.length,1);
    assert.equal(graphReads[0].project,project);assert(graphReads[0].scope);
    assert.equal(graphReads[0].planId,'plan');assert.equal(graphReads[0].nodeId,'node');
    assert.equal(graphReads[0].view,'dependencies');
    await legacy.locator('summary').click();await legacy.locator('summary').click();
    assert.equal(graphReads.length,1);
    evidence.workspaceGraphs.legacy=await captureGraph(legacy,'legacy-graph');
    evidence.workspaceGraphs.lookupCount=graphReads.length;
    console.log('PASS task ledger alias, native ticket edges and independent nodes, historical missing deps, scoped lazy workflow graph');
  }finally{await page.close();}
}

(async()=>{try{
  await start();
  browser=await chromium.launch({headless:true,executablePath:process.env.REDUCTION_TEST_BROWSER,env,args:['--disable-background-networking','--disable-sync','--no-first-run']});
  evidence.browser=await browser.version();
  for(const width of [390,900])await exercise(width);
  await exerciseStandaloneActivity();
  await exerciseWorkspaceGraphs();
  if(process.env.REDUCTION_ATTEMPTS_EVIDENCE)fs.writeFileSync(process.env.REDUCTION_ATTEMPTS_EVIDENCE,JSON.stringify(evidence,null,2)+'\n');
} finally{
  if(browser)await browser.close();
  if(host&&host.exitCode===null&&host.signalCode===null){const exited=once(host,'exit');host.kill();await exited;}
  const target=fs.realpathSync(root);if(path.dirname(target)===fs.realpathSync(os.tmpdir())&&path.basename(target).startsWith('reduction-workspace-attempts-'))fs.rmSync(target,{recursive:true,force:true,maxRetries:5,retryDelay:200});
}})().catch(e=>{console.error(e,stderr);process.exitCode=1;});
