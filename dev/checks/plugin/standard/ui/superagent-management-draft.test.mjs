import test from 'node:test';
import assert from 'node:assert/strict';
import {merge3,createDraft} from '../../../../../plugin/standard/tasks/ui/workspace/superagent-management-draft.js';

const storage=()=>{const values=new Map();return {getItem:key=>values.get(key)??null,setItem:(key,value)=>values.set(key,value),removeItem:key=>values.delete(key)};};
test('disjoint remote changes merge while raw local command separators survive',()=>{
 const draft=createDraft('workspace', {blockedCommands:'curl',maxWorkers:'3'},1,storage());
 draft.edit({...draft.state.value,blockedCommands:'curl,  wget'});
 draft.receive({blockedCommands:'curl',maxWorkers:'4'},2);
 assert.deepEqual(draft.state.value,{blockedCommands:'curl,  wget',maxWorkers:'4'});
 assert.equal(draft.state.phase,'editing');assert.equal(draft.begin().revision,2);
 draft.fail('network unavailable');assert.equal(draft.state.value.blockedCommands,'curl,  wget');
});
test('same-field conflict is a notice and can be submitted again without another confirmation',()=>{
 const draft=createDraft('workspace',{directory:'/old'},1,storage());draft.edit({directory:'/mine'});
 draft.receive({directory:'/theirs'},2);assert.equal(draft.state.phase,'editing');assert.equal(draft.state.notice.kind,'conflict');
 assert.deepEqual(draft.state.conflicts,[['directory']]);assert.equal(draft.state.value.directory,'/mine');
 assert.deepEqual(draft.begin(),{value:{directory:'/mine'},revision:2});
 draft.edit({directory:'/late'});assert.equal(draft.state.value.directory,'/mine');
 draft.saved(3);assert.equal(draft.state.phase,'awaitingRevision');draft.receive({directory:'/mine'},3);assert.equal(draft.state.phase,'clean');
 assert.equal(draft.receive({directory:'/stale'},1),false);assert.equal(draft.state.value.directory,'/mine');
});
test('stored drafts are isolated by binding and reconcile after an interrupted save',()=>{
 const memory=storage(),first=createDraft('workspace/binding-a',{text:'saved'},1,memory);
 first.edit({text:'mine'});first.begin();
 const other=createDraft('workspace/binding-b',{text:'new library'},1,memory);assert.equal(other.state.phase,'clean');
 const restored=createDraft('workspace/binding-a',{text:'mine'},2,memory);assert.equal(restored.state.phase,'clean');assert.equal(restored.state.revision,2);
});
test('stable record identities merge additions and report removal-versus-edit conflicts',()=>{
 const base={rules:[{id:'a',text:'old'},{id:'b',text:'same'}]},mine={rules:[{id:'a',text:'mine'},{id:'b',text:'same'},{id:'c',text:'new'}]},theirs={rules:[{id:'b',text:'remote'}]},conflicts=[];
 assert.deepEqual(merge3(base,mine,theirs,conflicts),{rules:[{id:'a',text:'mine'},{id:'b',text:'remote'},{id:'c',text:'new'}]});
 assert.deepEqual(conflicts,[['rules','a']]);
});
test('literal prototype-looking keys remain data',()=>{
 const base=JSON.parse('{"__proto__":{"text":"old"},"other":0}'),mine=JSON.parse('{"__proto__":{"text":"mine"},"other":0}');
 const result=merge3(base,mine,{...base,other:1});assert.equal(Object.getPrototypeOf(result),Object.prototype);
 assert.equal(Object.hasOwn(result,'__proto__'),true);assert.equal(result.__proto__.text,'mine');assert.equal({}.text,undefined);
});
test('old readback keeps submitted input and detached owners cannot submit',()=>{
 const draft=createDraft('workspace',{text:'saved'},2,storage());draft.edit({text:'mine'});draft.begin();
 draft.saved(3);draft.receive({text:'saved'},2);assert.equal(draft.state.phase,'awaitingRevision');assert.equal(draft.state.value.text,'mine');
 draft.detach();assert.equal(draft.begin(),undefined);draft.edit({text:'new'});draft.discard();
 assert.equal(draft.state.detached,true);assert.equal(draft.state.value.text,'mine');
});
test('a newer read received during save cannot be replaced by the older save receipt',()=>{
 const draft=createDraft('workspace',{text:'old'},1,storage());draft.edit({text:'mine'});draft.begin();
 draft.receive({text:'newer remote'},3);assert.equal(draft.state.value.text,'mine');
 draft.saved(2);assert.equal(draft.state.revision,3);assert.equal(draft.state.value.text,'newer remote');
});
test('an actual equal-revision readback settles a successful no-op save',()=>{
 const draft=createDraft('workspace',{raw:'curl wget'},1,storage());draft.edit({raw:'curl, wget'});draft.begin();draft.saved(1);
 assert.equal(draft.state.phase,'awaitingRevision');assert.equal(draft.state.value.raw,'curl, wget');
 draft.receive({raw:'curl wget'},1);assert.equal(draft.state.phase,'clean');assert.equal(draft.state.value.raw,'curl wget');
});
