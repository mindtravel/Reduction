import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {writeFile,mkdir} from 'node:fs/promises';
import path from 'node:path';
import {openPreview} from '../../../support/browser/browser-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';
import {checkHistoryImages} from './chat-history-images.mjs';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const digest=text=>createHash('sha256').update(text,'utf8').digest('hex');
const message=(id,content)=>({id,at:1,role:'assistant',content,diagnostic:{conversationId:'conversation-1',originMessageId:'origin-1',contentDigest:digest(content)}});
const saved=message('saved-1','已经保存 **诊断结果**');
async function waitForPersistedDraft(page,text) {
  await page.waitForFunction(expected=>{
    try{return JSON.parse(localStorage.getItem('reduction.chatComposer.v2'))?.payload?.draft===expected;}
    catch{return false;}
  },{},text);
}
const seed=[saved,{id:'optimistic',at:2,role:'assistant',content:'临时输出'},
  {...message('wrong-hash','原始正文'),content:'已经变化'}];
function installHost({seed,settings}) {
  window.diagnosticFixture={renders:[],drafts:[],pageStates:[],events:[],rejectDrafts:false,rejectRenders:false,
    deferRenders:false,rejectNextRender:false,renderResolvers:[],history:seed,historyReads:0};
  window.Android={loadSettings:()=>JSON.stringify(settings),listCards:()=> '[]',hasMicPermission:()=>true,
    loadHistory:()=>{window.diagnosticFixture.historyReads++;return JSON.stringify(window.diagnosticFixture.history);},
    chatPageState:raw=>{const state=JSON.parse(raw);const fixture=window.diagnosticFixture;
      fixture.pageStates.push(state);fixture.events.push({kind:'pageState',state});return true;},
    acknowledgeChatRender:raw=>{const row=JSON.parse(raw);const fixture=window.diagnosticFixture;
      fixture.renders.push(row);fixture.events.push({kind:'render',row});
      if(fixture.rejectNextRender){fixture.rejectNextRender=false;return Promise.reject(new Error('fixture transport failure'));}
      if(fixture.deferRenders)return new Promise(resolve=>fixture.renderResolvers.push(resolve));
      return !fixture.rejectRenders;},
    recordChatDraft:raw=>{window.diagnosticFixture.drafts.push(JSON.parse(raw));return !window.diagnosticFixture.rejectDrafts;}};
}
const preview=await openPreview();
const evidence={checks:[],passed:false,outboxTrace:[],renderTraces:[]};
const diagnosticsDoc=new URL('../../../../../docs/logging/diagnostics/README.md',import.meta.url);
const {machine:outboxMachine}=await readDocumentedMachine(diagnosticsDoc,{section:'浏览器草稿提交',labels:{
  DR01:'同次原子写入草稿与待投递元数据',DR02:'存储失败保留旧草稿',DR03:'确认失败或崩溃后按原身份重送',
  DR04:'收到宿主持久化确认',DR05:'下一次保存只清理已确认元数据',DR06:'尚未确认时继续保存并保留待投递',
}});
const {machine:renderMachine}=await readDocumentedMachine(diagnosticsDoc,{section:'页面显示确认',labels:{
  RA01:'登记可见页面，先于确认',RA02:'可见消息摘要与身份匹配，异步发出确认',
  RA03:'异步回执为真，按页面与消息版本记确认',RA04:'回执失败或拒绝，保留待确认供重试',
  RA05:'在途页面隐藏、注销或消息修订变化',RA06:'失效请求的迟到结果被忽略',
  RA07:'重新可见并登记同一待确认消息',RA08:'页面隐藏或注销',
  RA09:'同一页面与消息版本再次渲染不重复确认',RA10:'页面隐藏或注销',
}});
try {
  let page=await preview.newPage();
  await page.setViewport({width:1050,height:780});
  await page.evaluateOnNewDocument(installHost,{seed,settings:previewSettings()});
  await page.goto(preview.origin+'/?capture=1',{waitUntil:'load'});
  await page.waitForFunction(()=>window.diagnosticFixture.renders.length===1);
  assert.deepEqual(await page.evaluate(()=>window.diagnosticFixture.renders.map(row=>row.messageId)),['saved-1']);
  evidence.checks.push('Only persisted host metadata with matching content receives acknowledgement');
  const receipt=await page.evaluate(()=>window.diagnosticFixture.renders[0]);
  assert.equal(receipt.contentDigest,saved.diagnostic.contentDigest);assert.equal(receipt.originMessageId,'origin-1');
  assert((await page.evaluate(()=>window.diagnosticFixture.pageStates)).some(row=>row.visible&&row.subscribed&&row.pageInstanceId===receipt.pageInstanceId));
  await page.evaluate(async()=>{const ui=await import('/js/ui/ui.js');ui.renderAll();});
  await page.evaluate(()=>new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve))));
  assert.equal(await page.evaluate(()=>window.diagnosticFixture.renders.length),1);
  evidence.checks.push('Repeated rendering does not duplicate an accepted receipt');
  const hidden=message('hidden-1','等待切回对话再确认');
  await page.evaluate(async entry=>{const ui=await import('/js/ui/ui.js');const {state}=await import('/js/core/state.js');ui.showPage('cards');state.messages=[entry];ui.renderAll();window.diagnosticFixture.history=[entry];window.Native.onHistoryChanged();},hidden);
  await page.evaluate(()=>new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve))));
  assert.equal(await page.evaluate(()=>window.diagnosticFixture.renders.length),1);
  await page.evaluate(async()=>{(await import('/js/ui/ui.js')).showPage('stream');});
  await page.waitForFunction(()=>window.diagnosticFixture.renders.some(row=>row.messageId==='hidden-1'));
  evidence.checks.push('Hidden message nodes are acknowledged only after the conversation is displayed');
  const detached=message('detached-1','已经移除的结果');
  await page.evaluate(async entry=>{const ui=await import('/js/ui/ui.js');const {state}=await import('/js/core/state.js');state.messages=[entry];ui.renderAll();document.querySelector('#messages').replaceChildren();},detached);
  await page.evaluate(()=>new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve))));
  assert.equal(await page.evaluate(()=>window.diagnosticFixture.renders.some(row=>row.messageId==='detached-1')),false);
  evidence.checks.push('A detached node cannot produce a stale acknowledgement');

  await page.evaluate(entries=>{window.diagnosticFixture.history=entries;window.Native.onHistoryChanged();},seed);
  await page.evaluate(()=>new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve))));
  const unchanged=await page.evaluate(()=>{
    const fixture=window.diagnosticFixture;
    const rows=[...document.querySelector('#messages').children];
    const text=document.createTreeWalker(rows[0].querySelector('.bubble'),NodeFilter.SHOW_TEXT).nextNode();
    const selection=document.getSelection();
    selection.setBaseAndExtent(text,0,text,4);
    const selected=selection.toString();
    // JSONObject field order may differ while the decoded host history is identical.
    fixture.history=fixture.history.map(row=>Object.fromEntries(Object.entries(row).reverse()));
    const reads=fixture.historyReads;
    window.Native.onHistoryChanged();
    return {before:selected,after:selection.toString(),nodesRetained:rows.every((row,index)=>row===document.querySelector('#messages').children[index]),reads:fixture.historyReads-reads};
  });
  assert(unchanged.before.length>0);
  assert.equal(unchanged.after,unchanged.before,'An unchanged host history must preserve the reader selection');
  assert(unchanged.nodesRetained,'An unchanged host history must retain rendered message nodes');
  assert.equal(unchanged.reads,1,'A notification still reads the current authoritative history');
  evidence.checks.push('Identical decoded history preserves reader selection and existing nodes while reading the host once');

  const added=message('added-1','新同步的一条 **合成结果**');
  const appended=await page.evaluate(entry=>{
    const rows=[...document.querySelector('#messages').children],selection=document.getSelection(),before=selection.toString();
    window.diagnosticFixture.history=[...window.diagnosticFixture.history,entry];
    window.Native.onHistoryChanged();
    return {before,after:selection.toString(),retained:rows.every((row,index)=>row===document.querySelector('#messages').children[index]),count:document.querySelector('#messages').childElementCount};
  },added);
  assert.equal(appended.after,appended.before,'Appending a host message must preserve the selection in an unchanged row');
  assert(appended.retained);assert.equal(appended.count,seed.length+1);
  const trimmed=message('trimmed-1','截断历史之后的新结果');
  const shifted=await page.evaluate(entry=>{
    const rows=[...document.querySelector('#messages').children];
    const text=document.createTreeWalker(rows[1].querySelector('.bubble'),NodeFilter.SHOW_TEXT).nextNode();
    const selection=document.getSelection();selection.setBaseAndExtent(text,0,text,2);
    const before=selection.toString();
    window.diagnosticFixture.history=[...window.diagnosticFixture.history.slice(1),entry];
    window.Native.onHistoryChanged();
    return {before,after:selection.toString(),retained:rows.slice(1).every((row,index)=>row===document.querySelector('#messages').children[index])};
  },trimmed);
  assert(shifted.before.length>0);assert.equal(shifted.after,shifted.before);assert(shifted.retained);
  evidence.checks.push('Appending one message and trimming the oldest row retain all other nodes and their reader selection');

  const desktopReuse=await page.evaluate(()=>{
    document.documentElement.classList.add('desktop-client');
    const before=document.querySelector('#messages').firstElementChild;
    window.Native.onHistoryChanged();
    const retained=before===document.querySelector('#messages').firstElementChild;
    document.documentElement.classList.remove('desktop-client');
    window.Native.onHistoryChanged();
    return retained&&before===document.querySelector('#messages').firstElementChild;
  });
  assert(desktopReuse,'Desktop reconnect/readback reuses unchanged message rows');
  evidence.checks.push('Desktop reconnect reuses unchanged rows by identity instead of rebuilding the transcript');

  const retry=message('retry-1','需要重新确认的结果');
  await page.evaluate(entry=>{const f=window.diagnosticFixture;f.history=[entry];f.rejectRenders=true;window.Native.onHistoryChanged();},retry);
  await page.waitForFunction(()=>window.diagnosticFixture.renders.filter(row=>row.messageId==='retry-1').length===1);
  await page.evaluate(()=>{window.retainedRetryRow=document.querySelector('#messages').firstElementChild;window.diagnosticFixture.rejectRenders=false;window.Native.onHistoryChanged();});
  await page.waitForFunction(()=>window.diagnosticFixture.renders.filter(row=>row.messageId==='retry-1').length===2);
  assert(await page.evaluate(()=>window.retainedRetryRow===document.querySelector('#messages').firstElementChild));
  evidence.checks.push('An unchanged-history notification retries an unconfirmed render acknowledgement without replacing its node');

  const revised=message('retry-1','原身份的新正文 **必须显示**');
  await page.evaluate(entry=>{window.diagnosticFixture.history=[entry];window.Native.onHistoryChanged();},revised);
  await page.waitForFunction(digest=>window.diagnosticFixture.renders.some(row=>row.messageId==='retry-1'&&row.contentDigest===digest),{},revised.diagnostic.contentDigest);
  assert((await page.$eval('#messages',node=>node.textContent)).includes('原身份的新正文'));
  assert.equal(await page.evaluate(()=>window.retainedRetryRow===document.querySelector('#messages').firstElementChild),false);
  const rerouted={...revised,diagnostic:{...revised.diagnostic,conversationId:'conversation-2',originMessageId:'origin-2'}};
  await page.evaluate(entry=>{window.oldContextRow=document.querySelector('#messages').firstElementChild;window.diagnosticFixture.history=[entry];window.Native.onHistoryChanged();},rerouted);
  await page.waitForFunction(()=>window.diagnosticFixture.renders.some(row=>row.messageId==='retry-1'&&row.conversationId==='conversation-2'));
  assert.equal(await page.evaluate(()=>window.oldContextRow===document.querySelector('#messages').firstElementChild),false);
  evidence.checks.push('A changed conversation/origin identity with identical visible content gets its own node and acknowledgement');
  const originOnly={...rerouted,diagnostic:{...rerouted.diagnostic,originMessageId:'origin-3'}};
  await page.evaluate(entry=>{
    window.oldOriginRow=document.querySelector('#messages').firstElementChild;
    window.diagnosticFixture.history=[entry];window.Native.onHistoryChanged();
  },originOnly);
  await page.waitForFunction(()=>window.diagnosticFixture.renders.some(row=>row.messageId==='retry-1'&&row.conversationId==='conversation-2'&&row.originMessageId==='origin-3'),{timeout:2000})
    .catch(error=>{if(error.name!=='TimeoutError')throw error;});
  const originReceipts=await page.evaluate(()=>window.diagnosticFixture.renders
    .filter(row=>row.messageId==='retry-1'&&row.conversationId==='conversation-2').map(row=>row.originMessageId));
  assert.deepEqual(originReceipts,['origin-2','origin-3'],'Changing only originMessageId must acknowledge the new origin identity');
  assert.equal(await page.evaluate(()=>window.oldOriginRow===document.querySelector('#messages').firstElementChild),false);
  evidence.checks.push('A changed origin with the same conversation, message ID and content receives a distinct acknowledgement');
  const enriched={...originOnly,attachments:[{id:'attachment-1',name:'synthetic.txt',mime:'text/plain'}]};
  await page.evaluate(entry=>{window.diagnosticFixture.history=[entry];window.Native.onHistoryChanged();},enriched);
  assert.equal(await page.$eval('#messages .message-original',node=>node.textContent),'synthetic.txt');
  evidence.checks.push('Changed content, diagnostic identity and attachment metadata are rendered even when the message ID is retained');

  await page.evaluate(()=>document.querySelector('#messages').replaceChildren());
  await page.evaluate(()=>window.Native.onHistoryChanged());
  assert.equal(await page.$eval('#messages',node=>node.childElementCount),1);
  assert.equal(await page.$eval('#messages .message-original',node=>node.textContent),'synthetic.txt');
  evidence.checks.push('A missing rendered row is repaired despite unchanged history data');

  const concurrent=message('after-stream','宿主同步后的持久结果');
  const busy=await page.evaluate(entry=>{
    window.Native.onReplyBegin('in-flight','合成问题');
    window.Native.onChatToken('in-flight','正在回复');
    window.diagnosticFixture.history=[entry];
    const reads=window.diagnosticFixture.historyReads;
    const rows=[...document.querySelector('#messages').children];
    window.Native.onHistoryChanged();
    return {reads:window.diagnosticFixture.historyReads-reads,nodesRetained:rows.every((row,index)=>row===document.querySelector('#messages').children[index])};
  },concurrent);
  assert.equal(busy.reads,0);assert(busy.nodesRetained);
  await page.evaluate(()=>{window.Native.onChatAborted('in-flight');window.Native.onHistoryChanged();});
  assert.equal(await page.$eval('#messages',node=>node.childElementCount),1);
  assert((await page.$eval('#messages',node=>node.textContent)).includes(concurrent.content));
  evidence.checks.push('A live reply is preserved; the next history notification after it stops applies the authoritative data');
  const legacy=[{id:'legacy-1',at:1,role:'user',content:'重复旧消息'},{id:'legacy-2',at:2,role:'user',content:'重复旧消息'},{id:'legacy-3',at:3,role:'assistant',content:'旧格式正文'}];
  const legacyResult=await page.evaluate(entries=>{
    const f=window.diagnosticFixture;
    f.history=entries;window.Native.onHistoryChanged();
    const rows=[...document.querySelector('#messages').children];
    f.history=JSON.parse(JSON.stringify(entries));window.Native.onHistoryChanged();
    const retained=rows.every((row,index)=>row===document.querySelector('#messages').children[index]);
    f.history=[];window.Native.onHistoryChanged();
    const cleared=document.querySelector('#messages').childElementCount===0;
    f.history=entries;window.Native.onHistoryChanged();
    return {retained,cleared,recreated:rows.every(row=>!row.isConnected),count:document.querySelector('#messages').childElementCount};
  },legacy);
  assert(legacyResult.retained&&legacyResult.cleared&&legacyResult.recreated);
  assert.equal(legacyResult.count,3);
  evidence.checks.push('Legacy messages with duplicate text remain distinct, and cleared rows cannot be revived from a cache');

  const storageFailure=await page.evaluate(async()=>{
    const {ComposerDrafts}=await import('/js/features/chat/composer-drafts.js');
    const draft=new ComposerDrafts(localStorage,()=>false,'failure-fixture');
    const key='reduction.chatComposer.v2',before=localStorage.getItem(key),original=Storage.prototype.setItem;
    let failed=false;
    try {
      Storage.prototype.setItem=function(key,value){if(key==='reduction.chatComposer.v2')throw new DOMException('fixture','QuotaExceededError');return original.call(this,key,value);};
      try{draft.edit('must remain uncommitted');}catch(error){failed=error.name==='QuotaExceededError';}
    } finally {Storage.prototype.setItem=original;}
    return {failed,preserved:localStorage.getItem(key)===before};
  });
  assert(storageFailure.failed&&storageFailure.preserved);
  evidence.outboxTrace.push({event:'DR02',state:'Ready'});
  const privateText='private-draft-sentinel-9382';
  await page.$eval('#textInput',(input,value)=>{input.value=value;input.dispatchEvent(new Event('input',{bubbles:true}));},privateText);
  await page.waitForFunction(()=>window.diagnosticFixture.drafts.some(row=>row.event==='saved'));
  const draft=await page.evaluate(()=>({saved:window.diagnosticFixture.drafts.filter(row=>row.event==='saved').at(-1),snapshot:JSON.stringify(JSON.parse(localStorage.getItem('reduction.chatComposer.v2')).payload)}));
  assert.equal(draft.saved.sha256,digest(draft.snapshot));assert.equal(draft.saved.length,draft.snapshot.length);
  evidence.outboxTrace.push({event:'DR01',state:'Pending'},{event:'DR04',state:'Acknowledged'});
  assert(!JSON.stringify(draft.saved).includes(privateText));assert.equal(draft.saved.persisted,true);
  evidence.checks.push('Draft save hashes actual storage readback and does not send its text');
  await page.reload({waitUntil:'load'});
  await page.waitForFunction(()=>window.diagnosticFixture.drafts.some(row=>row.event==='restored'&&row.source==='local_storage'));
  const restored=await page.evaluate(()=>window.diagnosticFixture.drafts.find(row=>row.event==='restored'&&row.source==='local_storage'));
  assert.equal(restored.draftId,draft.saved.draftId);assert.equal(restored.revision,draft.saved.revision);assert.equal(restored.sha256,draft.saved.sha256);
  assert.equal(await page.$eval('#textInput',input=>input.value),privateText);
  evidence.checks.push('Reload restores the same draft identity, revision, digest and visible content');
  assert.deepEqual(page.previewErrors,[]);
  evidence.pageInstanceChanged=restored.pageInstanceId!==draft.saved.pageInstanceId;
  assert(evidence.pageInstanceChanged);
  await page.evaluate(()=>{window.diagnosticFixture.rejectDrafts=true;});
  let crashText='renderer-crash-draft-sentinel-6943';
  await page.$eval('#textInput',(input,value)=>{input.value=value;input.dispatchEvent(new Event('input',{bubbles:true}));},crashText);
  await waitForPersistedDraft(page,crashText);
  evidence.outboxTrace.push({event:'DR05',state:'Pending'});
  const unconfirmed=await page.evaluate(()=>JSON.parse(localStorage.getItem('reduction.chatComposer.v2')).diagnostic.pending.at(-1));
  assert.equal(unconfirmed.event,'saved');
  crashText+=' continued while offline';
  await page.$eval('#textInput',(input,value)=>{input.value=value;input.dispatchEvent(new Event('input',{bubbles:true}));},crashText);
  await waitForPersistedDraft(page,crashText);
  const beforeCrash=await page.evaluate(()=>JSON.parse(localStorage.getItem('reduction.chatComposer.v2')));
  // While the earlier save is still unconfirmed, the next save keeps one pending delivery for the latest draft.
  const pending=[...beforeCrash.diagnostic.pending].filter(row=>row.draftId===unconfirmed.draftId&&row.event==='saved').at(-1);
  assert(pending);assert.notEqual(pending.eventId,unconfirmed.eventId);
  evidence.outboxTrace.push({event:'DR06',state:'Pending'});
  assert.equal(pending.sha256,digest(JSON.stringify(beforeCrash.payload)));
  assert(!JSON.stringify(beforeCrash.diagnostic.pending).includes(crashText));
  const context=page.browserContext(),session=await page.createCDPSession();
  const crashed=new Promise(resolve=>page.once('error',resolve));
  session.send('Page.crash').catch(()=>{});
  let timer;
  try { await Promise.race([crashed,new Promise((_,reject)=>{timer=setTimeout(()=>reject(Error('Renderer did not crash')),5000);})]); }
  finally {clearTimeout(timer);}
  await page.close().catch(()=>{});
  page=await context.newPage();page.previewErrors=[];page.on('pageerror',error=>page.previewErrors.push(error.message));
  await page.setViewport({width:1050,height:780});
  await page.evaluateOnNewDocument(installHost,{seed,settings:previewSettings()});
  await page.goto(preview.origin+'/?capture=1',{waitUntil:'load'});
  await page.waitForFunction(eventId=>window.diagnosticFixture.drafts.some(row=>row.eventId===eventId),{},pending.eventId);
  const redelivered=await page.evaluate(eventId=>window.diagnosticFixture.drafts.find(row=>row.eventId===eventId),pending.eventId);
  const {observerPageInstanceId,...originalFact}=redelivered;
  assert.deepEqual(originalFact,pending);assert.notEqual(observerPageInstanceId,pending.pageInstanceId);
  evidence.outboxTrace.push({event:'DR03',state:'Pending'},{event:'DR04',state:'Acknowledged'});
  assert.equal(await page.$eval('#textInput',input=>input.value),crashText);
  evidence.checks.push('An actual renderer crash after rejected delivery preserves draft plus pending metadata and replays the same immutable event');
  await page.$eval('#textInput',input=>{input.value+=' next';input.dispatchEvent(new Event('input',{bubbles:true}));});
  await waitForPersistedDraft(page,crashText+' next');
  const compacted=await page.evaluate(()=>JSON.parse(localStorage.getItem('reduction.chatComposer.v2')));
  assert(!compacted.diagnostic.pending.some(row=>row.eventId===pending.eventId));
  assert(!compacted.diagnostic.pending.some(row=>row.eventId===unconfirmed.eventId));
  const compactedPending=[...compacted.diagnostic.pending].filter(row=>row.draftId===unconfirmed.draftId&&row.event==='saved');
  assert.equal(compactedPending.length,1);
  assert.equal(compactedPending[0].sha256,digest(JSON.stringify(compacted.payload)));
  evidence.outboxTrace.push({event:'DR05',state:'Pending'});
  evidence.checks.push('Only host-confirmed metadata is compacted during the next atomic business save');
  assert.deepEqual(page.previewErrors,[]);
  const voicePage=await preview.newPage();
  await voicePage.setViewport({width:1050,height:780});
  await voicePage.evaluateOnNewDocument(installHost,{seed:[],settings:previewSettings()});
  await voicePage.goto(preview.origin+'/?capture=1',{waitUntil:'load'});
  await voicePage.waitForFunction(()=>window.diagnosticFixture.historyReads>0);
  const voiceBefore=await voicePage.evaluate(async()=>{
    const fixture=window.diagnosticFixture;
    const initial=fixture.renders.length;
    window.Native.onUserMessageEcho('voice-sub-1','口述的一句话');
    const optimistic={rows:[...document.querySelectorAll('.msg-row.user .bubble')].map(node=>node.textContent),
      renders:fixture.renders.length-initial};
    window.Native.onUserMessageAccepted('voice-sub-1','voice-persisted');
    const accepted={rows:[...document.querySelectorAll('.msg-row.user .bubble')].map(node=>node.textContent),
      ids:(await import('/js/core/state.js')).state.messages.filter(row=>row.role==='user').map(row=>row.id),
      renders:fixture.renders.length-initial};
    return {initial,optimistic,accepted};
  });
  assert.deepEqual(voiceBefore.optimistic.rows,['口述的一句话']);
  assert.equal(voiceBefore.optimistic.renders,0,'an optimistic voice bubble without host metadata is not acknowledged');
  assert.deepEqual(voiceBefore.accepted,{rows:['口述的一句话'],ids:['voice-persisted'],renders:0});
  await voicePage.evaluate(async()=>{
    const fixture=window.diagnosticFixture;
    const content='口述的一句话';
    const digest=[...new Uint8Array(await crypto.subtle.digest('SHA-256',new TextEncoder().encode(content)))]
      .map(byte=>byte.toString(16).padStart(2,'0')).join('');
    fixture.history=[{id:'voice-persisted',at:1,role:'user',content,
      diagnostic:{conversationId:'conversation-1',originMessageId:'voice-persisted',contentDigest:digest}}];
    window.Native.onHistoryChanged();
  });
  await voicePage.waitForFunction(()=>window.diagnosticFixture.renders.filter(row=>row.messageId==='voice-persisted').length===1);
  await voicePage.evaluate(()=>new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve))));
  const voiceAfter=await voicePage.evaluate(async()=>({
    rows:[...document.querySelectorAll('.msg-row.user .bubble')].map(node=>node.textContent),
    ids:[...(await import('/js/core/state.js')).state.messages.filter(row=>row.role==='user').map(row=>row.id)],
    renders:window.diagnosticFixture.renders.filter(row=>row.messageId==='voice-persisted').map(row=>
      ({conversationId:row.conversationId,originMessageId:row.originMessageId}))
  }));
  assert.deepEqual(voiceAfter.rows,['口述的一句话']);
  assert.deepEqual(voiceAfter.ids,['voice-persisted']);
  assert.deepEqual(voiceAfter.renders,[{conversationId:'conversation-1',originMessageId:'voice-persisted'}],
    'reconnect history binds the same voice bubble once and acknowledges only the persisted message');
  assert.deepEqual(voicePage.previewErrors,[]);
  await voicePage.close();
  evidence.voiceEcho=voiceBefore;evidence.voiceRendered=voiceAfter;
  evidence.checks.push('A local voice bubble is not acknowledged until bound to the same persisted host message, then acknowledged once');
  const frames=async page=>page.evaluate(()=>new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve))));
  const tick=async page=>page.evaluate(()=>new Promise(resolve=>setTimeout(resolve,0)));
  const settleRender=async page=>{await tick(page);await frames(page);};
  const resolveRender=async(page,value)=>{
    await page.evaluate(value=>{
      const resolve=window.diagnosticFixture.renderResolvers.shift();
      if(!resolve)throw new Error('No deferred render acknowledgement');
      resolve(value);
    },value);
    await tick(page);
  };
  const renderPage=async seedHistory=>{
    const page=await preview.newPage();
    await page.setViewport({width:1050,height:780});
    await page.evaluateOnNewDocument(installHost,{seed:seedHistory,settings:previewSettings()});
    await page.goto(preview.origin+'/?capture=1',{waitUntil:'load'});
    await page.evaluate(()=>{window.diagnosticFixture.deferRenders=true;});
    return page;
  };
  const renderPage1=await renderPage([]);
  try {
    const trace=[];
    const initial1=await renderPage1.evaluate(()=>({
      pages:window.diagnosticFixture.pageStates,renders:window.diagnosticFixture.renders.length,
      kinds:window.diagnosticFixture.events.map(event=>event.kind)}));
    assert(initial1.pages.length>0&&initial1.pages.every(page=>page.subscribed&&page.visible));
    assert.equal(initial1.renders,0);
    trace.push({event:'RA01',state:'Registered'});
    const first=message('render-1','第一版显示结果');
    const firstRegistered=await renderPage1.evaluate(entry=>{
      window.diagnosticFixture.history=[entry];window.Native.onHistoryChanged();
      return {renders:window.diagnosticFixture.renders.length};
    },first);
    assert.equal(firstRegistered.renders,0);
    await renderPage1.waitForFunction(()=>window.diagnosticFixture.renders.length===1);
    const eventKinds=await renderPage1.evaluate(()=>window.diagnosticFixture.events.map(event=>event.kind));
    assert(eventKinds.includes('render'));
    assert(eventKinds.slice(0,eventKinds.indexOf('render')).every(kind=>kind==='pageState'),
      'docs/logging/diagnostics/README.md RA01: page registration must precede the acknowledgement');
    assert.equal(await renderPage1.evaluate(()=>window.diagnosticFixture.renderResolvers.length),1);
    trace.push({event:'RA02',state:'Sending'});
    await resolveRender(renderPage1,true);
    await settleRender(renderPage1);
    await renderPage1.evaluate(async()=>{(await import('/js/core/state.js'));window.Native.onHistoryChanged();});
    await frames(renderPage1);
    assert.equal(await renderPage1.evaluate(()=>window.diagnosticFixture.renders.length),1,
      'docs/logging/diagnostics/README.md RA03: an accepted acknowledgement must be marked only after the async result');
    trace.push({event:'RA03',state:'Acknowledged'});
    await renderPage1.evaluate(async()=>{const ui=await import('/js/ui/ui.js');ui.renderAll();});
    await frames(renderPage1);
    assert.equal(await renderPage1.evaluate(()=>window.diagnosticFixture.renders.length),1,
      'docs/logging/diagnostics/README.md RA09: the same page and message version must not acknowledge twice');
    trace.push({event:'RA09',state:'Acknowledged'});
    await renderPage1.evaluate(()=>window.dispatchEvent(new Event('pagehide')));
    await renderPage1.waitForFunction(()=>window.diagnosticFixture.pageStates.at(-1)?.subscribed===false);
    assert.equal(await renderPage1.evaluate(()=>window.diagnosticFixture.pageStates.at(-1).visible),false);
    trace.push({event:'RA10',state:'Unregistered'});
    evidence.renderTraces.push(trace);
  } finally {await renderPage1.close();}

  const renderPage2=await renderPage([]);
  try {
    const trace=[];
    const initial2=await renderPage2.evaluate(()=>({pages:window.diagnosticFixture.pageStates.length,renders:window.diagnosticFixture.renders.length}));
    assert(initial2.pages>0);assert.equal(initial2.renders,0);
    trace.push({event:'RA01',state:'Registered'});
    const retry=message('render-2','失败之后可以重试');
    const retryRegistered=await renderPage2.evaluate(entry=>{
      window.diagnosticFixture.rejectNextRender=true;
      window.diagnosticFixture.history=[entry];window.Native.onHistoryChanged();
      return {renders:window.diagnosticFixture.renders.length};
    },retry);
    assert.equal(retryRegistered.renders,0);
    await renderPage2.waitForFunction(()=>window.diagnosticFixture.renders.length===1);
    trace.push({event:'RA02',state:'Sending'});
    await tick(renderPage2);
    assert.equal(await renderPage2.evaluate(()=>window.diagnosticFixture.renderResolvers.length),0);
    trace.push({event:'RA04',state:'Registered'});
    await renderPage2.evaluate(()=>window.Native.onHistoryChanged());
    await renderPage2.waitForFunction(()=>window.diagnosticFixture.renders.length===2);
    trace.push({event:'RA02',state:'Sending'});
    await resolveRender(renderPage2,false);
    assert.equal(await renderPage2.evaluate(()=>window.diagnosticFixture.pageStates.at(-1).visible),true);
    trace.push({event:'RA04',state:'Registered'});
    await renderPage2.evaluate(()=>window.Native.onHistoryChanged());
    await renderPage2.waitForFunction(()=>window.diagnosticFixture.renders.length===3);
    trace.push({event:'RA02',state:'Sending'});
    await resolveRender(renderPage2,true);
    await settleRender(renderPage2);
    await renderPage2.evaluate(async()=>{const ui=await import('/js/ui/ui.js');ui.renderAll();});
    await frames(renderPage2);
    assert.equal(await renderPage2.evaluate(()=>window.diagnosticFixture.renders.length),3,
      'docs/logging/diagnostics/README.md RA03: a failed acknowledgement stays retryable until the host accepts it');
    trace.push({event:'RA03',state:'Acknowledged'});
    evidence.renderTraces.push(trace);
  } finally {await renderPage2.close();}

  const renderPage3=await renderPage([]);
  try {
    const trace=[];
    const initial3=await renderPage3.evaluate(()=>({pages:window.diagnosticFixture.pageStates.length,renders:window.diagnosticFixture.renders.length}));
    assert(initial3.pages>0);assert.equal(initial3.renders,0);
    trace.push({event:'RA01',state:'Registered'});
    const stale=message('render-3','在途时页面失效');
    await renderPage3.evaluate(entry=>{window.diagnosticFixture.history=[entry];window.Native.onHistoryChanged();},stale);
    await renderPage3.waitForFunction(()=>window.diagnosticFixture.renders.length===1);
    trace.push({event:'RA02',state:'Sending'});
    await renderPage3.evaluate(()=>window.dispatchEvent(new Event('pagehide')));
    await renderPage3.waitForFunction(()=>window.diagnosticFixture.pageStates.at(-1)?.subscribed===false);
    trace.push({event:'RA05',state:'Stale'});
    await resolveRender(renderPage3,true);
    await frames(renderPage3);
    assert.equal(await renderPage3.evaluate(()=>window.diagnosticFixture.renders.length),1,
      'docs/logging/diagnostics/README.md RA06: a late result for an invalidated page must be ignored');
    trace.push({event:'RA06',state:'Stale'});
    await renderPage3.evaluate(()=>window.dispatchEvent(new Event('pageshow')));
    const resumed=await renderPage3.evaluate(()=>({page:window.diagnosticFixture.pageStates.at(-1),renders:window.diagnosticFixture.renders.length}));
    assert.equal(resumed.page.subscribed,true);assert.equal(resumed.page.visible,true);assert.equal(resumed.renders,1);
    trace.push({event:'RA07',state:'Registered'});
    await renderPage3.waitForFunction(()=>window.diagnosticFixture.renders.length===2);
    trace.push({event:'RA02',state:'Sending'});
    await resolveRender(renderPage3,true);
    await settleRender(renderPage3);
    await renderPage3.evaluate(async()=>{const ui=await import('/js/ui/ui.js');ui.renderAll();});
    await frames(renderPage3);
    assert.equal(await renderPage3.evaluate(()=>window.diagnosticFixture.renders.length),2);
    trace.push({event:'RA03',state:'Acknowledged'});
    evidence.renderTraces.push(trace);
  } finally {await renderPage3.close();}

  const renderPage4=await renderPage([]);
  try {
    const trace=[];
    const initial4=await renderPage4.evaluate(()=>({pages:window.diagnosticFixture.pageStates.length,renders:window.diagnosticFixture.renders.length}));
    assert(initial4.pages>0);assert.equal(initial4.renders,0);
    trace.push({event:'RA01',state:'Registered'});
    const hidden=message('render-4','发出前隐藏');
    const hiddenResult=await renderPage4.evaluate(entry=>{
      window.diagnosticFixture.history=[entry];window.Native.onHistoryChanged();
      window.dispatchEvent(new Event('pagehide'));
      return {current:window.diagnosticFixture.pageStates.at(-1),renders:window.diagnosticFixture.renders.length};
    },hidden);
    assert.equal(hiddenResult.current.subscribed,false);assert.equal(hiddenResult.renders,0);
    trace.push({event:'RA08',state:'Unregistered'});
    await frames(renderPage4);
    assert.equal(await renderPage4.evaluate(()=>window.diagnosticFixture.renders.length),0,
      'docs/logging/diagnostics/README.md RA08: hiding the page before the frame stops its acknowledgement');
    evidence.renderTraces.push(trace);
  } finally {await renderPage4.close();}

  const renderPage5=await renderPage([]);
  try {
    const oldVersion=message('render-revised','同一消息的旧版本');
    await renderPage5.evaluate(entry=>{window.diagnosticFixture.history=[entry];window.Native.onHistoryChanged();},oldVersion);
    await renderPage5.waitForFunction(()=>window.diagnosticFixture.renders.length===1);
    const newVersion=message('render-revised','同一消息的新版本 **必须重发**');
    await renderPage5.evaluate(entry=>{window.diagnosticFixture.history=[entry];window.Native.onHistoryChanged();},newVersion);
    await resolveRender(renderPage5,true);
    await renderPage5.waitForFunction(()=>window.diagnosticFixture.renders.length===2);
    const requests=await renderPage5.evaluate(()=>window.diagnosticFixture.renders.map(row=>row.contentDigest));
    assert.deepEqual(requests,[oldVersion.diagnostic.contentDigest,newVersion.diagnostic.contentDigest],
      'A late result for one message revision must not mark a newer revision acknowledged');
    await resolveRender(renderPage5,true);
    await settleRender(renderPage5);
    await renderPage5.evaluate(async()=>{const ui=await import('/js/ui/ui.js');ui.renderAll();});
    await frames(renderPage5);
    assert.equal(await renderPage5.evaluate(()=>window.diagnosticFixture.renders.length),2);
    evidence.checks.push('A late acknowledgement for an older message revision cannot acknowledge the newer revision');
  } finally {await renderPage5.close();}
  const renderTraces=evidence.renderTraces;
  renderMachine.verifyCoverage(renderTraces);
  assert.throws(()=>renderMachine.verifyTrace([{event:'RA03',state:'Acknowledged'}]),/RA03/);
  evidence.renderEdges=[...new Set(renderTraces.flat().map(row=>row.event))].sort();
  evidence.checks.push('Visible page registration precedes asynchronous render acknowledgement; failures retry and invalidated pages ignore late results');
  evidence.checks.push('At most one acknowledgement is in flight per page and each page/message revision is acknowledged once');

  evidence.imageChecks=[];
  for(const kind of ['attachment','markdown','html']){
    const result=await checkHistoryImages({directory:process.argv[2],kind});
    evidence.imageChecks.push(...result.checks.map(check=>kind+': '+check));
  }
  evidence.passed=true;
  outboxMachine.verifyTrace(evidence.outboxTrace);outboxMachine.verifyCoverage([evidence.outboxTrace]);
  assert.throws(()=>outboxMachine.verifyTrace([{event:'DR04',state:'Acknowledged'}]),/DR04/);
  evidence.outboxEdges=[...new Set(evidence.outboxTrace.map(row=>row.event))].sort();
  const directory=process.argv[2];
  if(directory){await mkdir(directory,{recursive:true});await writeFile(path.join(directory,'chat-diagnostics.json'),JSON.stringify(evidence,null,2)+'\n');}
  console.log(JSON.stringify(evidence));
} finally {await preview.close();}
