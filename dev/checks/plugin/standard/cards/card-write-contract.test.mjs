import {importSource} from '../../../support/browser/source-modules.mjs';
import assert from 'node:assert/strict';
import test from 'node:test';
const {CardWriteQueue} = await importSource('js/features/cards/card-write-queue.js');
const {classifyCardWriteReceipt} = await importSource('js/features/cards/card-write-contract.js');

test('unknown and inherited property names are unconfirmed and never consume the persisted request',()=>{
 for(const status of ['future-status','constructor','toString','__proto__']){
  const data=new Map(),calls=[];
  const queue=new CardWriteQueue({storage:()=>({getItem:k=>data.get(k)??null,setItem:(k,v)=>data.set(k,v),removeItem:k=>data.delete(k)}),
   scope:()=>'1'.repeat(64),newId:()=>crypto.randomUUID(),submit:raw=>{calls.push(raw);return JSON.stringify({status,cardId:'id'});}});
  assert.equal(classifyCardWriteReceipt({status,cardId:'id'}),'unconfirmed');
  assert.equal(queue.run('draft',{action:'create',path:'test',content:'kept'}).status,'pending');
  assert.ok(queue.pending('draft'));
  queue.run('draft',{action:'create',path:'changed',content:'later'});
  assert.equal(calls[0],calls[1]);
 }
});
test('a success without stable card identity stays pending',()=>{
 assert.equal(classifyCardWriteReceipt({status:'created'}),'unconfirmed');
 assert.equal(classifyCardWriteReceipt({status:'version_conflict'}),'rejected');
});

test('a success for a different action cannot acknowledge the original request',()=>{
 assert.equal(classifyCardWriteReceipt({status:'deleted',cardId:'id'},'create'),'unconfirmed');
 assert.equal(classifyCardWriteReceipt({status:'created',cardId:'id'},'create'),'success');
});
