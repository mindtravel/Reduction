import {importSource} from '../../../support/browser/source-modules.mjs';
import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {test} from 'node:test';
const {ComposerDrafts} = await importSource('js/features/chat/composer-drafts.js');
const {sha256Text} = await importSource('js/features/chat/draft-digest.js');

const key='reduction.chatComposer.v2';
function storage() {
  const values=new Map();
  return {values,getItem:key=>values.get(key)??null,setItem:(key,value)=>values.set(key,value),removeItem:key=>values.delete(key)};
}
const hash=value=>createHash('sha256').update(value,'utf8').digest('hex');
const body=store=>JSON.stringify(JSON.parse(store.getItem(key)).payload);

test('synchronous SHA-256 matches independent Node crypto and published short test vectors',()=>{
  assert.equal(sha256Text(''),'e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855');
  assert.equal(sha256Text('abc'),'ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad');
  for(const text of ['中文🙂换行\n末尾','a'.repeat(1000000),'x'.repeat(55),'x'.repeat(56),'x'.repeat(63),'x'.repeat(64),'x'.repeat(65),'a'+String.fromCharCode(0xd800)])assert.equal(sha256Text(text),hash(text));
});

test('draft and pending receipt share one atomic write while old draft bytes remain untouched',async()=>{
  const store=storage(),events=[];
  store.setItem('reduction.chatDraft','older draft');
  const before=[...store.values];
  const drafts=new ComposerDrafts(store,event=>{events.push(event);return false;},'page-1');
  assert.equal(drafts.text,'older draft');assert.deepEqual([...store.values],before);
  assert.equal(events[0].source,'legacy_local_storage');
  drafts.edit('new private draft');await drafts.flushDiagnostics();
  const container=JSON.parse(store.getItem(key)),saved=container.diagnostic.pending.at(-1);
  assert.equal(container.payload.draft,'new private draft');assert.equal(saved.event,'saved');
  assert.equal(saved.sha256,hash(body(store)));assert.equal(saved.digestScope,'business_payload');
  assert(!JSON.stringify(container.diagnostic.pending).includes('new private draft'));
  assert.equal(store.getItem('reduction.chatDraft'),'older draft');
});

test('pending receipt survives an unavailable bridge and reopens with exactly the same event identity',async()=>{
  const store=storage();const first=new ComposerDrafts(store,()=>false,'page-before-crash');
  first.edit('saved before the renderer disappeared');await first.flushDiagnostics();
  const pending=JSON.parse(store.getItem(key)).diagnostic.pending[0];
  const deliveries=[];const observed=new Set();
  const accept=event=>{deliveries.push(event);if(event.event==='saved')observed.add(event.eventId);return true;};
  const reopened=new ComposerDrafts(store,accept,'page-after-crash');await reopened.flushDiagnostics();
  const repeated=new ComposerDrafts(store,accept,'another-page');await repeated.flushDiagnostics();
  assert.equal(reopened.text,'saved before the renderer disappeared');
  assert.equal(observed.size,1);
  for(const sent of deliveries.filter(event=>event.event==='saved'))assert.deepEqual(sent,pending);
  reopened.edit('next revision');await reopened.flushDiagnostics();
  const latest=JSON.parse(store.getItem(key));
  assert(!latest.diagnostic.pending.some(row=>row.eventId===pending.eventId));
  assert.equal(latest.payload.draft,'next revision');
});

test('failed or mismatched storage writes preserve the previously saved business state',async()=>{
  for(const mode of ['throw','discard']) {
    const store=storage(),events=[];const drafts=new ComposerDrafts(store,event=>{events.push(event);return false;});
    drafts.edit('previous');await drafts.flushDiagnostics();const before=store.getItem(key);
    store.setItem=()=>{if(mode==='throw')throw Object.assign(Error('fixture'),{name:'QuotaExceededError'});};
    assert.throws(()=>drafts.edit('unsaved new input'));
    assert.equal(events.at(-1).event,'failed');assert.equal(events.at(-1).persisted,false);
    assert.equal(store.getItem(key),before);assert.equal(new ComposerDrafts(store).text,'previous');
  }
});

test('a failed diagnostic callback cannot change a successful business draft commit',async()=>{
  const store=storage();const drafts=new ComposerDrafts(store,()=>{throw Error('diagnostics unavailable');});
  drafts.edit('kept');await drafts.flushDiagnostics();
  assert.equal(new ComposerDrafts(store).text,'kept');
  assert.equal(JSON.parse(store.getItem(key)).diagnostic.pending.length,1);
});

test('acknowledgement never rewrites another window newer draft asynchronously',async()=>{
  const store=storage();let resolveAck;
  const a=new ComposerDrafts(store,event=>event.event==='saved'?new Promise(resolve=>{resolveAck=resolve;}):false,'page-a');
  a.edit('first');
  const b=new ComposerDrafts(store,()=>false,'page-b');b.edit('other window newer');
  const before=store.getItem(key);resolveAck(true);await a.flushDiagnostics();
  assert.equal(store.getItem(key),before);assert.equal(new ComposerDrafts(store).text,'other window newer');
});

test('empty v2 payload prevents old drafts from reappearing and unknown versions are not overwritten',async()=>{
  const store=storage();store.setItem('reduction.chatDraft','old private draft');
  const drafts=new ComposerDrafts(store,()=>true);drafts.accepted();await drafts.flushDiagnostics();
  assert.equal(new ComposerDrafts(store).text,'');
  store.setItem(key,JSON.stringify({schemaVersion:99,payload:{draft:'preserve'}}));
  const before=store.getItem(key);assert.throws(()=>new ComposerDrafts(store),/Unsupported/);assert.equal(store.getItem(key),before);
});
