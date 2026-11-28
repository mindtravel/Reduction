import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {writeFile,mkdir} from 'node:fs/promises';
import path from 'node:path';
import {openPreview} from '../../../support/browser/browser-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const digest=text=>createHash('sha256').update(text,'utf8').digest('hex');
const message=(id,content)=>({id,at:1,role:'assistant',content,diagnostic:{conversationId:'conversation-1',originMessageId:'origin-1',contentDigest:digest(content)}});
const saved=message('saved-1','已经保存 **诊断结果**');
const seed=[saved,{id:'optimistic',at:2,role:'assistant',content:'临时输出'},
  {...message('wrong-hash','原始正文'),content:'已经变化'}];
function installHost({seed,settings}) {
  window.diagnosticFixture={renders:[],drafts:[],pageStates:[],rejectDrafts:false};
  window.Android={loadSettings:()=>JSON.stringify(settings),listCards:()=> '[]',hasMicPermission:()=>true,
    loadHistory:()=>JSON.stringify(seed),
    chatPageState:raw=>{window.diagnosticFixture.pageStates.push(JSON.parse(raw));return true;},
    acknowledgeChatRender:raw=>{window.diagnosticFixture.renders.push(JSON.parse(raw));return true;},
    recordChatDraft:raw=>{window.diagnosticFixture.drafts.push(JSON.parse(raw));return !window.diagnosticFixture.rejectDrafts;}};
}
const preview=await openPreview();
const evidence={checks:[],passed:false,outboxTrace:[]};
const {machine:outboxMachine}=await readDocumentedMachine(new URL('../../../../../docs/logging/diagnostics/README.md',import.meta.url),{section:'浏览器草稿提交',labels:{
  DR01:'同次原子写入草稿与待投递元数据',DR02:'存储失败保留旧草稿',DR03:'确认失败或崩溃后按原身份重送',
  DR04:'收到宿主持久化确认',DR05:'下一次保存只清理已确认元数据',DR06:'尚未确认时继续保存并保留待投递',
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
  await page.evaluate(async entry=>{const ui=await import('/js/ui/ui.js');const {state}=await import('/js/core/state.js');ui.showPage('cards');state.messages=[entry];ui.renderAll();},hidden);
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
  evidence.outboxTrace.push({event:'DR05',state:'Pending'});
  const unconfirmed=await page.evaluate(()=>JSON.parse(localStorage.getItem('reduction.chatComposer.v2')).diagnostic.pending.at(-1));
  crashText+=' continued while offline';
  await page.$eval('#textInput',(input,value)=>{input.value=value;input.dispatchEvent(new Event('input',{bubbles:true}));},crashText);
  const beforeCrash=await page.evaluate(()=>JSON.parse(localStorage.getItem('reduction.chatComposer.v2')));
  assert(beforeCrash.diagnostic.pending.some(row=>row.eventId===unconfirmed.eventId));
  evidence.outboxTrace.push({event:'DR06',state:'Pending'});
  const pending=beforeCrash.diagnostic.pending.at(-1);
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
  const compacted=await page.evaluate(()=>JSON.parse(localStorage.getItem('reduction.chatComposer.v2')));
  assert(!compacted.diagnostic.pending.some(row=>row.eventId===pending.eventId));
  assert(!compacted.diagnostic.pending.some(row=>row.eventId===unconfirmed.eventId));
  evidence.outboxTrace.push({event:'DR05',state:'Pending'});
  evidence.checks.push('Only host-confirmed metadata is compacted during the next atomic business save');
  assert.deepEqual(page.previewErrors,[]);
  evidence.passed=true;
  outboxMachine.verifyTrace(evidence.outboxTrace);outboxMachine.verifyCoverage([evidence.outboxTrace]);
  assert.throws(()=>outboxMachine.verifyTrace([{event:'DR04',state:'Acknowledged'}]),/DR04/);
  evidence.outboxEdges=[...new Set(evidence.outboxTrace.map(row=>row.event))].sort();
  const directory=process.argv[2];
  if(directory){await mkdir(directory,{recursive:true});await writeFile(path.join(directory,'chat-diagnostics.json'),JSON.stringify(evidence,null,2)+'\n');}
  console.log(JSON.stringify(evidence));
} finally {await preview.close();}
