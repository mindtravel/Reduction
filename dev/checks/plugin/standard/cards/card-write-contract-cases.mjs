import {importSource} from '../../../support/browser/source-modules.mjs';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {randomUUID} from 'node:crypto';
const {parseCardWriteReceipt,classifyCardWriteReceipt} = await importSource('js/features/cards/card-write-contract.js');
const {CardWriteQueue} = await importSource('js/features/cards/card-write-queue.js');
const cases=JSON.parse(readFileSync(process.argv[2],'utf8'));
const observed=[];
let retained=0;
for(const row of cases){
 const value=parseCardWriteReceipt(row.raw,row.action),kind=classifyCardWriteReceipt(value,row.action);
 assert.equal(kind,row.expected,row.id);
 assert.equal(value!==null,row.expected!=='unconfirmed',row.id);
 observed.push({id:row.id,kind});
 if(row.expected!=='unconfirmed')continue;
 const saved=new Map(),requests=[];
 const queue=new CardWriteQueue({storage:()=>({getItem:key=>saved.get(key)??null,setItem:(key,value)=>saved.set(key,value),removeItem:key=>saved.delete(key)}),
  scope:()=>'1'.repeat(64),newId:randomUUID,submit:raw=>{requests.push(raw);return row.raw;}});
 const action=row.action??'create';
 const first=queue.run('draft',{action,path:'保持草稿',content:'原文'});
 assert.equal(first.status,'pending',row.id);
 assert.ok(queue.pending('draft'),row.id);
 queue.run('draft',{action,path:'后来修改',content:'不能替换原请求'});
 assert.equal(requests[0],requests[1],row.id);
 assert.equal(queue.pending('draft').operationId,JSON.parse(requests[0]).operationId,row.id);
 retained++;
}
console.log(JSON.stringify({cases:observed,invalidReceiptsRetainRequests:retained}));
