// Real isolated desktop host + local scripted model + the shipped desktop.js/app.js.
// Only the test page loses its SSE connection. Recovery must never resubmit or cancel work.
const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const path = require('node:path');
const os = require('node:os');
const http = require('node:http');
const {once} = require('node:events');
const {createHash} = require('node:crypto');
const {setTimeout: delay} = require('node:timers/promises');
const puppeteer = require('puppeteer-core');
const {open} = require('../../support/desktop/isolated-host.cjs');
const {saveSettings} = require('../../support/desktop/settings-fixture.cjs');

const repo = path.resolve(__dirname, '../../../..');
const hash = value => createHash('sha256').update(value).digest('hex');
const prompts = {A:'STREAM-RECOVERY-A', B:'STREAM-RECOVERY-B', C:'STREAM-RECOVERY-C'};
const prefixes = {A:'## A 回复\n\nA 流式前缀，保留 空格。\n\n', B:'## B 回复\n\nB 完整前缀，保留 空格。\n\n', C:'C 离线完成前缀。\n'};
const suffixes = {A:'A 正常结束。', B:'B 正常结束。', C:'C 后台已完成。'};
const draft = '尚未发送的草稿，保留  两个空格。\n下一行。';
const attachment = {name:'未发送附件.md', text:'# Unsent fixture\n\nDo not submit this attachment.\n'};
const queries = {A:'no-such-stream-fixture-A', B:'no-such-stream-fixture-B'};
// CardReadTools inherits ChatTool.describe; without a declared summary the visible fallback is its name.
const summaries = {A:'search_cards', B:'search_cards'};
const modelName = 'chat-stream-recovery-fixture';

function instrumentEvents() {
  // Observe real EventSource frames; never replace Native callbacks or supply model/snapshot data.
  const Original = window.EventSource;
  const observed = window.recoveryObservation = {sources:[], frames:[], errors:0, submissions:[]};
  window.EventSource = class extends Original {
    constructor(url, options) {
      super(url, options);
      if (new URL(url, location.href).pathname !== '/events') return;
      observed.sources.push(this);
      this.addEventListener('message', event => {
        try { observed.frames.push(JSON.parse(event.data)); } catch (_) {}
      });
      this.addEventListener('error', () => observed.errors++);
    }
  };
}

async function inspectPage(page) {
  return page.evaluate(async () => {
    const {state} = await import('/js/core/state.js');
    const rows = [...document.querySelectorAll('#messages .msg-row')];
    return {
      stream:window.ReductionDesktopStream?.state,
      busy:state.busy, chatId:state.chatId, speaking:state.speaking,
      activeContent:state.assistantMsg?.content ?? null,
      messages:state.messages.map(({id,role,content}) => ({id,role,content})),
      rows:rows.map(row => ({role:row.classList.contains('user')?'user':'assistant',
        text:row.querySelector('.bubble')?.innerText ?? '',
        streaming:!!row.querySelector('.bubble.streaming')})),
      tools:[...(state.assistantTrace?.querySelectorAll('.tool-line') || [])].map(line => ({
        name:line.dataset.name, state:line.classList.contains('running')?'running':line.classList.contains('done')?'done':'failed',
        summary:line.querySelector('.tool-summary')?.textContent,
        body:line.querySelector('.tool-body')?.textContent
      })),
      draft:document.getElementById('textInput').value,
      attachments:(state.pictures || []).map(({name,mediaType,base64}) => ({name,mediaType,base64})),
      attachmentNames:[...document.querySelectorAll('#pictureStrip .attachment-name')].map(node => node.textContent),
      snapshots:window.recoveryObservation.frames.filter(frame => frame.signal === 'chatSnapshot'),
      frames:window.recoveryObservation.frames.filter(frame => frame.fn).map(({epoch,sequence,fn,args}) => ({
        epoch,sequence,fn,id:typeof args?.[0] === 'string' ? args[0] : null
      })),
      sources:window.recoveryObservation.sources.length, transportErrors:window.recoveryObservation.errors
    };
  });
}

function metadata(view) {
  if (!view) return null;
  return {stream:view.stream,busy:view.busy,chatId:view.chatId,speaking:view.speaking,
    activeChars:view.activeContent?.length ?? null,activeSha256:view.activeContent === null ? null : hash(view.activeContent),
    messages:view.messages.map(row => ({id:row.id,role:row.role,chars:row.content.length,sha256:hash(row.content)})),
    rows:view.rows.map(row => ({role:row.role,streaming:row.streaming,chars:row.text.length,sha256:hash(row.text)})),
    tools:view.tools.map(tool => ({name:tool.name,state:tool.state})),
    draftSha256:hash(view.draft),attachments:view.attachments.map(file => ({name:file.name,mediaType:file.mediaType,
      sha256:hash(Buffer.from(file.base64,'base64'))})),
    sources:view.sources,transportErrors:view.transportErrors,frames:view.frames,
    snapshots:view.snapshots.map(snapshot => ({epoch:snapshot.epoch,sequence:snapshot.sequence,
      activeId:snapshot.active?.id ?? null,originMessageId:snapshot.active?.originMessageId ?? null,
      phase:snapshot.active?.phase ?? null,historyIds:snapshot.history.map(row=>row.id)}))};
}

async function firstSnapshot(host) {
  const response = await fetch(host.base + '/events', {signal:AbortSignal.timeout(5000)});
  assert.equal(response.status,200,'snapshot subscription status');
  const reader = response.body.getReader(), decoder = new TextDecoder();
  let text = '';
  try {
    while (true) {
      const {done,value} = await reader.read();
      if (done) throw Error('SSE ended before its first frame');
      text += decoder.decode(value,{stream:true});
      const match = /^data:\s*(.+)$/m.exec(text);
      if (!match || !text.includes('\n\n')) continue;
      const snapshot = JSON.parse(match[1]);
      assert.equal(snapshot.signal,'chatSnapshot','first SSE frame must be the real host snapshot');
      assert(Number.isSafeInteger(snapshot.sequence));
      assert.match(snapshot.epoch,/^[0-9a-f-]{36}$/);
      return snapshot;
    }
  } finally { await reader.cancel().catch(()=>{}); }
}

async function main() {
  const evidence = process.argv[2] ? path.resolve(process.argv[2]) :
    await fs.mkdtemp(path.join(os.tmpdir(),'reduction-chat-stream-recovery-'));
  await fs.mkdir(evidence,{recursive:true});
  const profile = await fs.mkdtemp(path.join(evidence,'profile-'));
  const library = process.env.REDUCTION_TEST_LIBRARY || path.join(repo,'platform/windows/build/install/reduction/lib');
  const report = {synthetic:true,profile,library,startedAt:new Date().toISOString(),status:'running',steps:[],modelRequests:[],servedAssets:{}};
  const reportFile = path.join(evidence,'report.json');
  const persist = () => fs.writeFile(reportFile,JSON.stringify(report,null,2)+'\n');
  let host, browser, page, secondPage, modelFailure, currentStep = '';
  const gates = new Map(), toolReceipts = new Map(), rounds = new Map();
  const browserErrors = [], submissions = [];
  const model = http.createServer(async (request,response) => {
    try {
      assert.equal(request.method,'POST');
      assert.equal(request.url,'/v1/chat/completions');
      let body = '';
      for await (const chunk of request) body += chunk;
      const payload = JSON.parse(body);
      assert.equal(payload.model,modelName);
      const lastUser = payload.messages.findLastIndex(message=>message.role==='user');
      const label = Object.keys(prompts).find(key=>payload.messages[lastUser]?.content===prompts[key]);
      assert(label,'unexpected synthetic user message');
      const round = (rounds.get(label)||0)+1;rounds.set(label,round);
      report.modelRequests.push({label,round,tools:payload.tools.map(tool=>tool.function.name)});
      const event = (delta,finish_reason=null) => response.write('data: '+JSON.stringify({choices:[{index:0,delta,finish_reason}]})+'\n\n');
      const finish = reason => { event({},reason);response.end('data: [DONE]\n\n'); };
      response.writeHead(200,{'Content-Type':'text/event-stream','Cache-Control':'no-cache'});
      response.flushHeaders();
      if (label!=='C' && round===1) {
        const tool = payload.tools.find(tool=>tool.function.name==='search_cards');
        assert(tool,'production search_cards declaration missing');
        const args = {query:queries[label]};
        for (const field of tool.function.parameters.required || []) assert(Object.hasOwn(args,field),'missing declared tool argument '+field);
        for (const [field,value] of Object.entries(args)) {
          assert(Object.hasOwn(tool.function.parameters.properties,field),'undeclared tool argument '+field);
          assert.equal(typeof value,tool.function.parameters.properties[field].type,'tool argument type '+field);
        }
        event({content:label+' 工具前序言。'});
        event({tool_calls:[{index:0,id:'recovery-search-'+label,type:'function',
          function:{name:'search_cards',arguments:JSON.stringify(args)}}]});
        finish('tool_calls');
      } else {
        assert.equal(round,label==='C'?1:2,'reconnect must not duplicate model inference');
        if (label!=='C') {
          const receipts = payload.messages.slice(lastUser+1).filter(message=>message.role==='tool');
          assert.equal(receipts.length,1);
          assert.equal(receipts[0].tool_call_id,'recovery-search-'+label);
          toolReceipts.set(label,receipts[0].content);
        }
        // Include independent whitespace deltas in the real model stream.
        for (const part of prefixes[label].match(/\s+|\S+/g)) event({content:part});
        const held = {released:false,closedBeforeRelease:false,response,
          release() { if(this.released)return;this.released=true;event({content:suffixes[label]});finish('stop'); }};
        response.on('close',()=>{if(!held.released)held.closedBeforeRelease=true;});
        gates.set(label,held);
      }
    } catch (error) {
      modelFailure=error;
      if(!response.headersSent)response.writeHead(500,{'Content-Type':'application/json'});
      response.end('{}');
    }
  });

  async function wait(check,description,timeout=20000) {
    const until = Date.now()+timeout;
    while(Date.now()<until) {
      if(modelFailure)throw modelFailure;
      const result=await check();if(result)return result;
      await delay(60);
    }
    const view=page&&!page.isClosed()?await inspectPage(page).catch(()=>null):null;
    throw Error(description+'; '+JSON.stringify({step:currentStep,stream:view?.stream,activeId:view?.chatId,busy:view?.busy,
      snapshots:view?.snapshots.length,modelRequests:report.modelRequests}));
  }
  async function step(edge,title,run) {
    currentStep=edge;
    const entry={edge,title,status:'running',startedAt:new Date().toISOString()};
    report.steps.push(entry);await persist();
    try { await run();entry.status='passed'; }
    catch(error) { entry.status='failed';throw error; }
    finally {
      entry.finishedAt=new Date().toISOString();
      if(page&&!page.isClosed())entry.page=metadata(await inspectPage(page).catch(()=>null));
      await persist();
    }
  }
  const history = async () => JSON.parse(await host.call('loadHistory',[]));
  const contents = rows => rows.map(({role,content})=>({role,content}));
  const expected = labels => labels.flatMap(label=>[
    {role:'user',content:prompts[label]}, {role:'assistant',content:prefixes[label]+suffixes[label]}
  ]);
  async function newPage() {
    const context=await browser.createBrowserContext(),created=await context.newPage();
    await created.setViewport({width:1120,height:900});
    await created.evaluateOnNewDocument(instrumentEvents);
    created.on('pageerror',error=>browserErrors.push(error.message));
    await created.setRequestInterception(true);
    created.on('request',request=>{
      const url=new URL(request.url());
      if(request.method()==='POST' && ['/bridge/submitText','/bridge/submitPictures'].includes(url.pathname))
        submissions.push({page:page===created?'primary':'secondary',method:url.pathname});
      if(url.origin!==host.base && !['data:','blob:','about:'].includes(url.protocol))
        return request.abort();
      request.continue().catch(()=>{});
    });
    await created.goto(host.base+'/?capture=1',{waitUntil:'load'});
    await wait(async()=>{
      const view=await inspectPage(created);
      return view.stream?.phase==='live' && view.snapshots.length ? view : null;
    },'waiting for production stream readiness');
    return created;
  }
  function assertDraft(view) {
    assert.equal(view.draft,draft);
    assert.deepEqual(view.attachments,[{name:attachment.name,mediaType:'text/markdown',base64:Buffer.from(attachment.text,'utf8').toString('base64')}]);
    assert.deepEqual(Buffer.from(view.attachments[0].base64,'base64'),Buffer.from(attachment.text,'utf8'));
    assert.deepEqual(view.attachmentNames,[attachment.name]);
  }
  function assertActive(view,snapshot,label) {
    assert.equal(view.stream.phase,'live');
    assert.equal(view.stream.epoch,snapshot.epoch);
    assert(view.stream.sequence>=snapshot.sequence);
    assert.equal(view.busy,true);assert.equal(view.speaking,false);
    assert.equal(view.chatId,snapshot.active.id);
    assert.equal(view.activeContent,prefixes[label]);
    assert.equal(view.rows.filter(row=>row.streaming).length,1);
    assert(view.rows.find(row=>row.streaming).text.includes(label+' 完整前缀'));
    assert.equal(view.tools.length,1);
    assert.equal(view.tools[0].name,'search_cards');assert.equal(view.tools[0].state,'done');
    assert.equal(view.tools[0].summary,summaries[label]);
    assert(view.tools[0].body.includes(queries[label]));
    assert(view.tools[0].body.includes(toolReceipts.get(label)));
    const user=view.messages.filter(row=>row.role==='user'&&row.content===prompts[label]);
    assert.equal(user.length,1);assert.equal(user[0].id,snapshot.active.originMessageId);
    assert.equal(view.messages.filter(row=>row.role==='assistant'&&row.content===prefixes[label]).length,1);
  }
  async function disconnect() {
    const before=await inspectPage(page);
    await page.setOfflineMode(true);
    // Chromium can keep an established SSE socket alive under offline emulation.
    // Close only this page's transport and fire its transport error; no Native/app callback is forged.
    await page.evaluate(()=>{
      const source=window.recoveryObservation.sources.at(-1);
      source.close();source.dispatchEvent(new Event('error'));
    });
    await wait(async()=>{
      const view=await inspectPage(page);
      return view.stream?.phase==='disconnected' && view.transportErrors>before.transportErrors;
    },'waiting for page-local disconnection');
    return before;
  }
  async function reconnect(activeId) {
    const count=(await inspectPage(page)).snapshots.length;
    await page.setOfflineMode(false);
    return wait(async()=>{
      const view=await inspectPage(page);
      const snapshot=view.snapshots.at(-1);
      return view.snapshots.length>count && view.stream?.phase==='live' &&
        (snapshot.active?.id??null)===activeId ? view : null;
    },'waiting for real reconnect snapshot');
  }
  async function assertFinal(created,labels) {
    return wait(async()=>{
      const view=await inspectPage(created),saved=await history();
      if(view.busy || view.rows.some(row=>row.streaming) || JSON.stringify(contents(view.messages))!==JSON.stringify(expected(labels)))return null;
      assert.deepEqual(contents(saved),expected(labels));
      assert.deepEqual(view.messages,saved.map(({id,role,content})=>({id,role,content})));
      assert.equal(new Set(saved.map(row=>row.id)).size,saved.length);
      for(const label of labels)assert.equal(view.rows.filter(row=>row.role==='assistant'&&row.text.includes(suffixes[label])).length,1);
      return view;
    },'matching UI terminal history and persisted messages');
  }

  try {
    report.desktopJarSha256=hash(await fs.readFile(path.join(library,'desktop.jar')));
    report.testSha256=hash(await fs.readFile(__filename));
    model.listen(0,'127.0.0.1');await once(model,'listening');
    const clean=Object.fromEntries(Object.entries(process.env).filter(([key])=>!key.startsWith('REDUCTION_')&&key!=='DEEPSEEK_API_KEY'));
    host=await open(profile,library,{...clean,REDUCTION_TOOLS_DIR:path.join(profile,'tools')});
    report.host={base:host.base,pid:host.diagnostics().pid};
    assert.equal(new URL(host.base).hostname,'127.0.0.1');
    for(const [url,source] of [
      ['/desktop.js','app/desktop-host/resources/desktop.js'],
      ['/js/app.js','build/generated/webAssets/js/app.js'],
      ['/js/features/chat/chat.js','build/generated/webAssets/js/features/chat/chat.js']
    ]) {
      const response=await fetch(host.base+url);assert.equal(response.status,200);
      const served=hash(Buffer.from(await response.arrayBuffer()));
      assert.equal(served,hash(await fs.readFile(path.join(repo,source))),'test must use current production asset '+url);
      report.servedAssets[url]=served;
    }
    const settings=JSON.parse(await host.call('loadSettings',[]));
    delete settings.modelSettings;
    settings.autoSpeak=false;settings.apiKey='';settings.agentDirectories=[];
    settings.wakeWordEnabled=false;settings.webSearchEnabled=false;settings.calculatorEnabled=false;
    for(const role of Object.values(settings.roleModels)) {
      role.plugin='deepseek';delete role.dsh;
      role.deepseek={baseUrl:'http://127.0.0.1:'+model.address().port+'/v1',model:modelName,key:'fixture-only'};
    }
    assert.equal(await saveSettings(host.call.bind(host),settings),true);
    assert.equal(JSON.parse(await host.call('loadSettings',[])).modelSettings.roles.assistant.configured,true);
    const executablePath=process.env.REDUCTION_TEST_BROWSER||process.env.CHROME_PATH||
      (process.platform==='win32'?'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe':'/usr/bin/google-chrome');
    browser=await puppeteer.launch({executablePath,headless:true,args:['--disable-background-networking','--disable-sync','--no-first-run']});
    report.browser=await browser.version();
    page=await newPage();
    let initialA,bSnapshot;
    await step('CR01/CR03/CR04','A streams through a real search_cards call while the page keeps an unsent draft and attachment',async()=>{
      assert.deepEqual(await history(),[]);
      await page.evaluate(async()=>{(await import('/js/ui/ui.js')).showTextMode();});
      await page.type('#textInput',prompts.A);await page.click('#sendBtn');
      await wait(()=>gates.has('A'),'A model response held after real tool receipt');
      await wait(async()=>{const view=await inspectPage(page);return view.busy&&view.activeContent===prefixes.A;},'A visible prefix');
      initialA=await firstSnapshot(host);
      assert.equal(initialA.active.content,prefixes.A);assert.equal(initialA.active.tools[0].state,'done');
      await page.focus('#textInput');
      await page.keyboard.sendCharacter(draft); // CDP text insertion; an Enter key would submit it.
      const file=path.join(profile,attachment.name);await fs.writeFile(file,attachment.text);
      const picker=await page.$('#pictureInput');await picker.uploadFile(file);
      await wait(async()=>{const view=await inspectPage(page);return view.attachments.length===1;},'unsent attachment');
      assertDraft(await inspectPage(page));
      assert.equal(submissions.length,1,'preparing an unsent draft and attachment must not submit');
    });
    await step('CR06/CR07','Page misses A completion and B begin; snapshot restores B without another submission',async()=>{
      await disconnect();
      assert.equal(await host.call('submitText',[prompts.B]),true);
      assert.equal(gates.get('A').closedBeforeRelease,false,'disconnect must not cancel backend A');
      gates.get('A').release();
      await wait(()=>gates.has('B'),'queued B reached held response');
      // A completed model-server write is not proof that Java has consumed its deltas.
      // Synchronize on the receiving host, retaining every exact content/tool assertion below.
      report.hostPrefixObservations=[];
      bSnapshot=await wait(async()=>{
        const snapshot=await firstSnapshot(host), active=snapshot.active;
        report.hostPrefixObservations.push({epoch:snapshot.epoch,sequence:snapshot.sequence,
          activeId:active?.id??null,phase:active?.phase??null,chars:active?.content.length??null,
          sha256:active?hash(active.content):null});
        return active && active.id!==initialA.active.id && active.content===prefixes.B ? snapshot : null;
      },'receiving host has consumed the complete B prefix');
      assert.notEqual(bSnapshot.active.id,initialA.active.id);
      assert.equal(bSnapshot.active.content,prefixes.B);
      assert.equal(bSnapshot.active.phase,'text');
      assert.equal(bSnapshot.active.tools.length,1);
      assert.equal(bSnapshot.active.tools[0].name,'search_cards');
      assert.equal(bSnapshot.active.tools[0].summary,summaries.B);
      assert.deepEqual(JSON.parse(bSnapshot.active.tools[0].argumentsJson),{query:queries.B});
      assert.equal(bSnapshot.active.tools[0].state,'done');
      assert(bSnapshot.active.tools[0].durationMs>=0);
      assert.equal(bSnapshot.active.tools[0].result,toolReceipts.get('B'));
      assert.deepEqual(contents(bSnapshot.history),[...expected(['A']),{role:'user',content:prompts.B}]);
      assert.equal(report.modelRequests.length,4);
      const restored=await reconnect(bSnapshot.active.id);
      assertActive(restored,bSnapshot,'B');assertDraft(restored);
      assert.equal(submissions.length,1,'only explicit UI submission A is allowed');
      assert.equal(report.modelRequests.length,4);
    });
    await step('CR02','A second page first opens while B is active and receives the same snapshot',async()=>{
      secondPage=await newPage();
      const second=await inspectPage(secondPage);
      assertActive(second,bSnapshot,'B');
      assert.equal(second.snapshots[0].active.id,bSnapshot.active.id);
      assert.equal(second.draft,'');assert.deepEqual(second.attachments,[]);
      assertDraft(await inspectPage(page));assert.equal(report.modelRequests.length,4);
    });
    await step('CR04/CR05','B finishes once; both pages exactly match persisted history',async()=>{
      assert.equal(gates.get('B').closedBeforeRelease,false);
      gates.get('B').release();
      assertDraft(await assertFinal(page,['A','B']));
      await assertFinal(secondPage,['A','B']);
      assert.equal((await firstSnapshot(host)).active,null);
      assert.equal(report.modelRequests.length,4);assert.equal(submissions.length,1);
    });
    await step('CR06/CR08','C finishes while the primary page is offline and reconnect clears the old busy state',async()=>{
      assert.equal(await host.call('submitText',[prompts.C]),true);
      await wait(()=>gates.has('C'),'C held');
      await wait(async()=>{const view=await inspectPage(page);return view.busy&&view.activeContent===prefixes.C;},'C visible before disconnect');
      await disconnect();
      assert.equal(gates.get('C').closedBeforeRelease,false);
      gates.get('C').release();
      await wait(async()=>JSON.stringify(contents(await history()))===JSON.stringify(expected(['A','B','C'])),'offline C persisted');
      await assertFinal(secondPage,['A','B','C']);
      const terminal=await firstSnapshot(host);assert.equal(terminal.active,null);
      await reconnect(null);
      assertDraft(await assertFinal(page,['A','B','C']));
      assert.deepEqual(Object.fromEntries(rounds),{A:2,B:2,C:1});
      assert.equal(submissions.length,1);
    });
    for(const created of [page,secondPage]) {
      const view=await inspectPage(created);
      for(let index=1;index<view.frames.length;index++) {
        const previous=view.frames[index-1],current=view.frames[index];
        if(previous.epoch===current.epoch)assert(current.sequence>previous.sequence,'Native stream sequence must advance');
      }
    }
    assert.deepEqual(browserErrors,[]);
    report.status='passed';report.modelRequestCount=report.modelRequests.length;report.uiSubmissions=submissions;
    report.finalHistory=(await history()).map(row=>({id:row.id,role:row.role,chars:row.content.length,sha256:hash(row.content)}));
    console.log('PASS chat stream recovery: A/B reconnect, active second page, offline completion, draft and attachment; '+reportFile);
  } catch(error) {
    report.status='failed';report.failure={step:currentStep,message:error.message};
    if(page&&!page.isClosed())report.failure.page=metadata(await inspectPage(page).catch(()=>null));
    report.failure.browserErrors=browserErrors;
    console.error('FAIL chat stream recovery: '+JSON.stringify(report.failure));
    process.exitCode=1;
  } finally {
    if(browser)await browser.close().catch(()=>{});
    for(const held of gates.values())if(!held.released)held.response.destroy();
    if(host)await host.close().catch(error=>{report.cleanupError=error.message;process.exitCode=1;});
    model.closeAllConnections();await new Promise(resolve=>model.close(resolve));
    report.finishedAt=new Date().toISOString();await persist();
  }
}
main().catch(error=>{console.error(error.message);process.exitCode=1;});
