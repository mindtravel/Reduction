import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import test from 'node:test';
import {openPreview, previewTaskActivity} from '../../../support/browser/browser-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const desktopSource=readFileSync(new URL('../../../../../app/desktop-host/resources/desktop.js',import.meta.url),'utf8');
const line=(id,role,content,at=1)=>({id,role,content,at});
const packet=(sequence,history,active=null,epoch='host-a')=>({signal:'chatSnapshot',epoch,sequence,history,active,speaking:false});
const reply=(id,originMessageId,content='',phase='thinking',tools=[])=>({id,originMessageId,content,phase,tools,status:phase==='tools'?'使用工具…':'回复中…'});
const event=(sequence,fn,args,extra={})=>({epoch:'host-a',sequence,fn,args,...extra});
const recovery=readDocumentedMachine(new URL('../../../../../docs/plugin/standard/chat/chat-stream-recovery.md',import.meta.url),{
  section:'恢复状态',labels:{CR01:'连接时没有进行中回复',CR02:'首次连接遇到进行中回复',CR03:'收到新回复开始',
    CR04:'按序接收正文和工具状态',CR05:'回复结束失败或取消',CR06:'断流或订阅队列已满',
    CR07:'重连时恢复当前回复',CR08:'重连时后台已经结束',CR09:'历史读取失败后重试',CR10:'忽略完成前的历史刷新窗口'}
});
const observedState=result=>result.transport.phase==='live'?(result.busy?'Active':'Idle'):'Detached';

async function fixture() {
  const preview=await openPreview({sourceAssets:process.env.REDUCTION_TEST_SOURCE_ASSETS==='1'});
  const page=await preview.newPage();
  await page.setViewport({width:1120,height:900});
  await page.evaluateOnNewDocument(({settings,activity})=>{
    window.__history=[];
    window.Android={loadSettings:()=>JSON.stringify(settings),loadHistory:()=>JSON.stringify(window.__history),
      listCards:()=> '[]',cardSourceShortcuts:()=> '[]',agentActivity:()=>activity,voiceState:()=>JSON.stringify({state:'IDLE'})};
  },{settings:previewSettings(),activity:previewTaskActivity()});
  await page.goto(preview.origin+'/?capture=1',{waitUntil:'load'});
  await page.evaluate(async()=>{
    const {bridgeMethods}=await import('/js/core/bridge-contract.js');
    const original=window.Android;
    window.__streamFixture={sources:[],calls:[],ready:window.ReductionChatStream};
    window.ReductionChatStream=null;
    window.XMLHttpRequest=class {
      open(method,path){this.path=path;}setRequestHeader(){}
      send(raw){
        const method=this.path.split('/').pop(),args=JSON.parse(raw);
        window.__streamFixture.calls.push({method,args});
        const type=bridgeMethods[method]?.[0];
        const result=method==='nativeAudio'?true:typeof original[method]==='function'?original[method](...args):
          type==='boolean'?false:type==='string'?'':type==='int'?0:null;
        this.status=200;this.responseText=JSON.stringify({result:result??null});
      }
    };
    window.EventSource=class {
      constructor(url){this.url=url;this.closed=false;window.__streamFixture.sources.push(this);}
      close(){this.closed=true;}
      send(value){this.onmessage?.({data:JSON.stringify(value)});}
      fail(){this.onerror?.(new Event('error'));}
    };
  });
  await page.addScriptTag({content:desktopSource});
  await page.waitForFunction(()=>Boolean(window.ReductionDesktopStream));
  assert.equal(await page.evaluate(()=>window.__streamFixture.sources.length),0,'Native handlers alone must not open SSE');
  await page.evaluate(()=>{window.ReductionChatStream=window.__streamFixture.ready;window.dispatchEvent(new Event('reduction-chat-ready'));});
  await page.waitForFunction(()=>window.__streamFixture.sources.length===1);
  const send=(value,index=-1)=>page.evaluate(({value,index})=>window.__streamFixture.sources.at(index).send(value),{value,index});
  async function reconnect(){
    const previous=await page.evaluate(()=>{const sources=window.__streamFixture.sources;sources.at(-1).fail();return sources.length;});
    await page.waitForFunction(count=>window.__streamFixture.sources.length>count,{},previous);
    return previous-1;
  }
  async function observed(){
    return page.evaluate(async()=>{
      const {state}=await import('/js/core/state.js');
      return {busy:state.busy,id:state.chatId,content:state.assistantMsg?.content??null,speaking:state.speaking,
        connected:state.assistantBubble?.isConnected??false,cursors:document.querySelectorAll('#messages .bubble.streaming').length,
        status:document.getElementById('status').textContent,page:state.page,draft:document.getElementById('textInput').value,
        pictures:state.pictures,messages:state.messages.map(({id,at,role,content})=>({id,at,role,content})),
        rowCount:document.querySelectorAll('#messages > .msg-row').length,
        toolLabels:[...document.querySelectorAll('#messages .tool-time')].map(node=>node.textContent),
        toolDurations:[...document.querySelectorAll('#messages .tool-line')].map(node=>
          [...node.querySelectorAll('.tool-section')].find(section=>section.querySelector('.tool-label').textContent==='用时')?.querySelector('.tool-text').textContent??null),
        tools:[...document.querySelectorAll('#messages .tool-line')].map(node=>({name:node.dataset.name,
          state:node.classList.contains('running')?'running':node.classList.contains('done')?'done':'failed',
          result:[...node.querySelectorAll('.tool-section')].find(section=>section.querySelector('.tool-label').textContent==='输出')?.querySelector('.tool-text').textContent??null})),
        transport:window.ReductionDesktopStream.state,calls:window.__streamFixture.calls};
    });
  }
  return {page,send,reconnect,observed,close:()=>preview.close()};
}

test('CR02/CR04/CR06/CR07: a missed A finish and B begin recover the real reply, tools, draft and uploads without replay',async()=>{
  const f=await fixture();
  try {
    const trace=[];
    const draft='  还没发送的草稿\n';
    const pictures=[{name:'未发送.md',mediaType:'text/markdown',base64:Buffer.from('# 原始附件\n','utf8').toString('base64')}];
    await f.page.evaluate(async({draft,pictures})=>{
      const {state}=await import('/js/core/state.js');
      document.getElementById('textInput').value=draft;
      document.getElementById('textInput').dispatchEvent(new Event('input',{bubbles:true}));
      state.pictures=pictures;
    },{draft,pictures});
    const userA=line('user-a','user','A问题');
    await f.send(packet(10,[userA],reply('reply-a','user-a','正在核对资料。\n','text')));
    trace.push({event:'CR02',state:observedState(await f.observed())});
    await f.send(event(11,'onToolStarted',['reply-a','read_card','读取资料','{}']));
    let result=await f.observed();
    assert.equal(result.busy,true);assert.equal(result.content,'');assert.equal(result.cursors,0);
    assert.equal(result.tools[0].state,'running');
    trace.push({event:'CR04',state:observedState(result)});
    await f.send(event(12,'onHistoryChanged',[]));
    result=await f.observed();assert.equal(result.id,'reply-a');assert.equal(result.tools[0].state,'running');
    trace.push({event:'CR10',state:observedState(result)});
    await f.page.evaluate(async()=>{(await import('/js/ui/ui.js')).showPage('cards');});
    const old=await f.reconnect();
    trace.push({event:'CR06',state:observedState(await f.observed())});
    const history=[userA,line('answer-a','assistant','A已完成',2),line('user-b','user','B问题',3),line('queued-c','user','C已排队',4)];
    await f.send(packet(20,history,reply('reply-b','user-b','    B原文\n\n','text')));
    trace.push({event:'CR07',state:observedState(await f.observed())});
    await f.send(event(12,'onChatDone',['reply-a','迟到A完成']),old);
    await f.send(event(21,'onChatToken',['reply-b','尾部 \n']));
    await f.send(event(21,'onChatToken',['reply-b','重复正文不得出现']));
    result=await f.observed();
    assert.equal(result.id,'reply-b');assert.equal(result.content,'    B原文\n\n尾部 \n');
    assert.equal(result.connected,true);assert.equal(result.cursors,1);
    assert.deepEqual(result.messages.map(row=>[row.role,row.content]),[
      ['user','A问题'],['assistant','A已完成'],['user','B问题'],['assistant','    B原文\n\n尾部 \n'],['user','C已排队']]);
    assert.equal(result.draft,draft);assert.deepEqual(result.pictures,pictures);assert.equal(result.page,'cards');
    trace.push({event:'CR04',state:observedState(result)});
    await f.send(event(22,'onToolStarted',['reply-b','lookup','第一次','{"index":1}']));
    await f.send(event(23,'onToolStarted',['reply-b','lookup','第二次','{"index":2}']));
    await f.send(event(24,'onToolFinished',['reply-b','lookup',10,true,'  第一份回执\n']));
    result=await f.observed();
    assert.deepEqual(result.tools,[{name:'lookup',state:'done',result:'  第一份回执\n'},{name:'lookup',state:'running',result:null}]);
    await f.send(event(25,'onToolFinished',['reply-b','lookup',20,false,'第二份失败回执']));
    await f.send(event(26,'onChatToken',['reply-b','\t新的正文\n']));
    const status=(await f.observed()).status;
    await f.send(event(27,'onStatus',['reply-a','旧轮状态不得覆盖']));
    assert.equal((await f.observed()).status,status);
    await f.send(event(29,'onChatToken',['reply-b','缺少第28帧']));
    await f.page.waitForFunction(()=>window.__streamFixture.sources.length===3);
    assert.equal((await f.observed()).content,'\t新的正文\n');
    trace.push({event:'CR06',state:observedState(await f.observed())});
    await f.send(packet(29,history,reply('reply-b','user-b','\t已恢复的完整正文\n','text',[
      {name:'lookup',summary:'第一次',argumentsJson:'{"index":1}',state:'done',durationMs:10,result:'  第一份回执\n'},
      {name:'lookup',summary:'第二次',argumentsJson:'{"index":2}',state:'failed',durationMs:20,result:'第二份失败回执'}
    ])));
    trace.push({event:'CR07',state:observedState(await f.observed())});
    await f.send(event(28,'onChatToken',['reply-b','旧连接迟到正文']),1);
    await f.send(event(30,'onChatToken',['reply-b','    最后一行\n']));
    result=await f.observed();
    assert.equal(result.content,'\t已恢复的完整正文\n    最后一行\n');
    assert.deepEqual(result.tools.map(tool=>tool.state),['done','failed']);
    assert.equal(result.transport.sequence,30);
    trace.push({event:'CR04',state:observedState(result)});
    const {machine}=await recovery;
    machine.verifyTrace(trace);
    assert.throws(()=>machine.verifyTrace([...trace.slice(0,-1),{event:'CR04',state:'Idle'}]),/CR04/);
    assert.equal(result.calls.some(call=>['submitText','submitVoice','submitPictures','interrupt'].includes(call.method)),false);
    assert.deepEqual(f.page.previewErrors,[]);
  } finally {await f.close();}
});

test('the restored display window keeps the latest 100 historical rows and reuses queued origins without changing drafts',async()=>{
  const f=await fixture();
  try {
    const history=Array.from({length:130},(_,index)=>line('history-'+index,'user','历史问题 '+index,index+1));
    const draft='  仍未发送的草稿\n';
    const pictures=[{name:'待发送.md',mediaType:'text/markdown',base64:Buffer.from('# 原文\n','utf8').toString('base64')}];
    await f.page.evaluate(async({draft,pictures})=>{
      const {state}=await import('/js/core/state.js');
      document.getElementById('textInput').value=draft;
      document.getElementById('textInput').dispatchEvent(new Event('input',{bubbles:true}));
      state.pictures=pictures;
    },{draft,pictures});
    await f.send(packet(0,history,reply('active-tail','history-128','当前活动正文','text')));
    let result=await f.observed();
    const trace=[{event:'CR02',state:observedState(result)}];
    assert.deepEqual(result.messages.filter(row=>row.role==='user'),history.slice(-100));
    assert.equal(result.messages.length,101);assert.equal(result.rowCount,101);
    const origin=result.messages.findIndex(row=>row.id==='history-128');
    assert.equal(result.messages[origin+1].content,'当前活动正文');
    assert.equal(result.messages[origin+2].id,'history-129');
    assert.equal(result.draft,draft);assert.deepEqual(result.pictures,pictures);
    await f.reconnect();trace.push({event:'CR06',state:observedState(await f.observed())});
    await f.send(packet(5,history));
    result=await f.observed();trace.push({event:'CR08',state:observedState(result)});
    assert.equal(result.messages.length,100);assert.equal(result.rowCount,100);
    await f.send(event(6,'onReplyBegin',['queued-tail','历史问题 129'],{originMessageId:'history-129'}));
    result=await f.observed();trace.push({event:'CR03',state:observedState(result)});
    assert.equal(result.messages.filter(row=>row.id==='history-129').length,1);
    assert.equal(result.messages.filter(row=>row.role==='user').length,100);
    assert.equal(result.messages.length,101);assert.equal(result.rowCount,101);
    assert.equal(result.id,'queued-tail');assert.equal(result.draft,draft);assert.deepEqual(result.pictures,pictures);
    (await recovery).machine.verifyTrace(trace);
    assert.deepEqual(f.page.previewErrors,[]);
  } finally {await f.close();}
});

test('restored tool receipts show completion labels while live receipts retain their actual completion clock',async()=>{
  const f=await fixture();
  try {
    const tools=[
      {name:'lookup',summary:'已完成读取',argumentsJson:'{}',state:'done',durationMs:1200,result:'  第一份原始回执\n'},
      {name:'lookup',summary:'失败读取',argumentsJson:'{}',state:'failed',durationMs:2500,result:'第二份原始失败回执'},
    ];
    await f.send(packet(10,[line('tool-origin','user','查资料')],reply('tools-reply','tool-origin','','tools',tools)));
    let result=await f.observed();
    const trace=[{event:'CR02',state:observedState(result)}];
    assert.deepEqual(result.toolLabels,['已完成','失败']);
    assert.deepEqual(result.toolDurations,['1.2 秒','2.5 秒']);
    assert.deepEqual(result.tools.map(tool=>tool.result),tools.map(tool=>tool.result));
    await f.send(event(11,'onToolStarted',['tools-reply','lookup','新读取','{}']));
    await f.send(event(12,'onToolFinished',['tools-reply','lookup',1700,true,'新回执\n']));
    await f.send(event(13,'onToolStarted',['tools-reply','lookup','另一新读取','{}']));
    await f.send(event(14,'onToolFinished',['tools-reply','lookup',3400,false,'新失败回执']));
    result=await f.observed();trace.push({event:'CR04',state:observedState(result)});
    assert.deepEqual(result.toolLabels.slice(0,2),['已完成','失败']);
    assert.match(result.toolLabels[2],/^\d{2}:\d{2}$/);
    assert.match(result.toolLabels[3],/^失败 \d{2}:\d{2}$/);
    assert.deepEqual(result.toolDurations,['1.2 秒','2.5 秒','1.7 秒','3.4 秒']);
    assert.deepEqual(result.tools.map(tool=>tool.result),[...tools.map(tool=>tool.result),'新回执\n','新失败回执']);
    (await recovery).machine.verifyTrace(trace);
    assert.deepEqual(f.page.previewErrors,[]);
  } finally {await f.close();}
});

test('CR01/CR03/CR05/CR08: queued user identities are reused and offline terminal snapshots clear old cursors',async()=>{
  const f=await fixture();
  try {
    const {machine}=await recovery;
    const trace=[];
    const queued=line('queued-user','user','相同的问题');
    const later=line('later-user','user','相同的问题',2);
    await f.send(packet(0,[queued,later]));
    trace.push({event:'CR01',state:observedState(await f.observed())});
    await f.send(event(1,'onReplyBegin',['queued-reply','相同的问题'],{originMessageId:'queued-user'}));
    let result=await f.observed();
    assert.equal(result.messages.filter(row=>row.id==='queued-user').length,1);
    assert.deepEqual(result.messages.map(row=>row.role),['user','assistant','user']);
    trace.push({event:'CR03',state:observedState(result)});
    await f.send(event(2,'onChatToken',['queued-reply',' 完整回答\n']));
    trace.push({event:'CR04',state:observedState(await f.observed())});
    await f.send(event(3,'onChatDone',['queued-reply',' 完整回答\n']));
    result=await f.observed();assert.equal(result.busy,false);assert.equal(result.cursors,0);
    trace.push({event:'CR05',state:observedState(result)});machine.verifyTrace(trace);
    let sequence=10;
    for(const terminal of ['completed','failed','cancelled']) {
      await f.reconnect();
      const user=line('origin-'+terminal,'user',terminal);
      await f.send(packet(sequence,[user],reply('reply-'+terminal,user.id,'旧的部分输出','text')));
      const terminalTrace=[{event:'CR02',state:observedState(await f.observed())}];
      await f.reconnect();
      terminalTrace.push({event:'CR06',state:observedState(await f.observed())});
      const history=terminal==='completed'?[user,line('done','assistant','离线完成的全文\n',2)]:[user];
      await f.send(packet(sequence+2,history));
      result=await f.observed();
      assert.equal(result.busy,false,terminal);assert.equal(result.id,null,terminal);assert.equal(result.cursors,0,terminal);
      assert.equal(result.status,'',terminal);assert.deepEqual(result.messages,history,terminal);
      terminalTrace.push({event:'CR08',state:observedState(result)});machine.verifyTrace(terminalTrace);
      sequence+=10;
    }
    await f.reconnect();
    await f.send(packet(0,[queued,later],reply('legacy','','旧生产者的正文','text'),'new-host'));
    result=await f.observed();assert.equal(result.messages.at(-1).content,'旧生产者的正文');
    await f.page.evaluate(()=>window.Native.onReplyBegin('legacy-direct','相同的问题'));
    result=await f.observed();
    assert.equal(result.messages.filter(row=>row.role==='user').length,3,'legacy callbacks without IDs must not guess by equal text');
    assert.equal(result.calls.some(call=>['submitText','submitVoice','submitPictures','interrupt'].includes(call.method)),false);
    assert.deepEqual(f.page.previewErrors,[]);
  } finally {await f.close();}
});

// Speech/response regression is part of the existing chat UI test entry.
import './speech-message-menu.test.mjs';
