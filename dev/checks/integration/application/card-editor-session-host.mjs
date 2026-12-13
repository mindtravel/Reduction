import {importSource} from '../../support/browser/source-modules.mjs';
import assert from 'node:assert/strict';
import {execFileSync} from 'node:child_process';
import {readFileSync,writeFileSync,existsSync} from 'node:fs';
import {randomUUID} from 'node:crypto';
const {CardWriteQueue} = await importSource('js/features/cards/card-write-queue.js');
const {CardEditorSession,editorBase} = await importSource('js/features/cards/editor-session.js');
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const [url,output,storageFile]=process.argv.slice(2);
assert.equal(new URL(url).hostname,'127.0.0.1');
const rpc=payload=>JSON.parse(execFileSync(process.execPath,['--input-type=module','-e',
  'const r=await fetch(process.argv[1],{method:"POST",body:process.argv[2]});const text=await r.text();if(!r.ok)throw Error(text);process.stdout.write(text);',
  url,JSON.stringify(payload)],{encoding:'utf8',timeout:15000})).value;
const readStore=()=>existsSync(storageFile)?JSON.parse(readFileSync(storageFile,'utf8')):{};
let offline=false,failWrites=false,dropNext=false,switchDuringSubmit=false,failedRead=false;
let requestReads=0,failRequestReadAt=0;
const submitted=[],traces=[],checks=[];
const storage={
 getItem(key){if(key.startsWith('reduction.card.write:')&&++requestReads===failRequestReadAt)throw Error('read unavailable');return readStore()[key]??null;},
 setItem(key,value){if(failWrites)throw Error('disk full');const rows=readStore();rows[key]=value;writeFileSync(storageFile,JSON.stringify(rows));},
 removeItem(key){if(failWrites)throw Error('disk full');const rows=readStore();delete rows[key];writeFileSync(storageFile,JSON.stringify(rows));},
 get length(){return Object.keys(readStore()).length;},key(index){return Object.keys(readStore())[index];}
};
const snapshot=id=>JSON.parse(rpc({action:'snapshot',id}));
const scope=()=>rpc({action:'scope'});
const body=text=>'<!doctype html><html><body><p>'+text+'</p></body></html>';
const writes=new CardWriteQueue({storage:()=>storage,newId:randomUUID,
 scope:()=>offline?undefined:scope(),submit:raw=>{
   submitted.push(raw);
   if(switchDuringSubmit){switchDuringSubmit=false;rpc({action:'switch',second:true});}
   const result=rpc({action:'submit',raw});
   if(dropNext){dropNext=false;throw Error('receipt lost after host commit');}
   return result;
 }});
let trace;
const session=(id='',fields={name:'会话测试',text:body('初稿')})=>{
 const s=new CardEditorSession({storage:()=>storage,writes,snapshot,observe:event=>trace.push(event)});
 const base=id?editorBase(snapshot(id)):{text:'',path:'',scope:scope()};
 s.open({id,base,fields});return s;
};
const start=()=>{trace=[];traces.push(trace);};
const rows=()=>rpc({action:'cards'});
const external=(fields)=>JSON.parse(rpc({action:'submit',raw:JSON.stringify({scope:scope(),operationId:randomUUID(),...fields})}));

start();
let s=session(),fields={name:'离线/保留',text:body('初稿')};
s.record(fields);offline=true;
assert.equal(s.save(fields).status,'unavailable');assert.equal(submitted.length,0);
offline=false;s=session();
assert.equal(s.current.text,fields.text);
s.record({...fields,text:body('可撤销')});
const undo=s.takeUndo();assert.equal(undo.text,fields.text);s.record(undo,false,{undo:true});
dropNext=true;assert.equal(s.save(fields).status,'pending');
const firstRaw=submitted.at(-1),id=rows()[0].id;
assert.equal(rows().length,1);assert.equal(writes.pending(s.key).operationId,JSON.parse(firstRaw).operationId);
rpc({action:'reopen'});start();s=session();
const later={...fields,text:body('等待回执期间新增')};s.record(later);
const recovered=s.save(later,{retry:true});
assert.equal(recovered.cardId,id);assert.equal(recovered.laterEdit,true);assert.equal(submitted.at(-1),firstRaw);
assert.equal(snapshot(id).content,fields.text);assert.equal(s.current.text,later.text);
assert.equal(s.save(later).status,'saved');assert.equal(rows().length,1);
rpc({action:'reopen'});assert.equal(snapshot(id).content,later.text);
checks.push('offline edit, undo, lost committed receipt, host/session reopen and later edits retain one CardId');

start();s=session(id,{name:snapshot(id).path,text:snapshot(id).content});
const before=snapshot(id),conflicting={name:'旧窗口/另一个名称',text:body('旧窗口新增')};s.record(conflicting);
assert.equal(external({action:'move',cardId:id,revision:before.revision,path:'另一窗口/已移动'}).status,'moved');
assert.equal(s.save(conflicting).status,'version_conflict');
assert.equal(snapshot(id).path,'另一窗口/已移动');assert.equal(snapshot(id).content,later.text);
assert.equal(JSON.parse(storage.getItem(s.key)).text,conflicting.text);
start();s=session(id,{name:snapshot(id).path,text:snapshot(id).content});
assert.equal(s.current.text,conflicting.text);assert.equal(s.base.revision,before.revision);
const latest=snapshot(id);s.rebase(editorBase(latest));
const reviewed={name:latest.path,text:conflicting.text};s.record(reviewed);
assert.equal(s.save(reviewed).status,'saved');assert.equal(snapshot(id).content,reviewed.text);
checks.push('concurrent move rejects stale revision; reopen keeps draft and old baseline until explicit reconciliation');

start();s=session(id,{name:snapshot(id).path,text:snapshot(id).content});
fields={name:snapshot(id).path,text:body('原库的待确认保存')};s.record(fields);dropNext=true;s.save(fields);
const pendingRaw=submitted.at(-1),count=submitted.length;
rpc({action:'switch',second:true});
assert.equal(s.save(fields,{retry:true}).status,'scope_changed');assert.equal(submitted.length,count);assert.equal(rows().length,0);
assert.equal(writes.pending(s.key).scope,JSON.parse(pendingRaw).scope);
rpc({action:'switch',second:false});
checks.push('library switch keeps original pending request and performs no write in the new library');

// Recover the old request in its original library before testing a new unsent attempt.
start();s=session(id,{name:snapshot(id).path,text:snapshot(id).content});
const applied=s.save(s.current,{retry:true});assert.equal(applied.cardId,id);

start();s=session(id,{name:snapshot(id).path,text:snapshot(id).content});
s.record({name:snapshot(id).path,text:body('未发送的新库检查')});
rpc({action:'switch',second:true});
assert.equal(s.save(s.current).status,'scope_changed');assert.equal(rows().length,0);
rpc({action:'switch',second:false});

start();s=session(id,{name:snapshot(id).path,text:snapshot(id).content});
fields={name:snapshot(id).path,text:body('事务开始前切库')};s.record(fields);switchDuringSubmit=true;
assert.equal(s.save(fields).status,'scope_changed');assert.equal(rows().length,0);
rpc({action:'switch',second:false});s.stopRetry(fields);
checks.push('scope is checked again by the real transaction after request preparation');

start();s=session(id,{name:snapshot(id).path,text:snapshot(id).content});
failWrites=true;assert.equal(s.record({name:fields.name,text:body('磁盘失败仍保留')}).status,'storage_error');
assert.equal(s.current.text,body('磁盘失败仍保留'));failWrites=false;
start();s=session(id,{name:snapshot(id).path,text:snapshot(id).content});
s.rebase(editorBase(snapshot(id)));fields={name:snapshot(id).path,text:body('读取失败原请求')};s.record(fields);
dropNext=true;s.save(fields);
requestReads=0;failRequestReadAt=2;
assert.equal(s.save(fields,{retry:true}).status,'storage_error');
failRequestReadAt=0;
assert.ok(writes.pending(s.key));
checks.push('storage failures do not dispatch or discard original request');

// A stored receipt is already committed. Corruption must not turn into a consumable
// business rejection or cause the original operation to execute again.
start();
const countBeforeCorrupt=rows().length;
s=session('',{name:'缓存回执测试',text:body('只能创建一次')});
fields={name:'缓存回执测试',text:body('只能创建一次')};s.record(fields);dropNext=true;
assert.equal(s.save(fields).status,'pending');
const protectedWire=submitted.at(-1),protectedOperation=JSON.parse(protectedWire).operationId;
const protectedId=rows().find(row=>row.path==='缓存回执测试').id;
const protectedSnapshot=snapshot(protectedId);
const goodReceipt=rpc({action:'receipt',operation:protectedOperation});
const damaged=[
 JSON.stringify({...JSON.parse(goodReceipt),path:7}),
 JSON.stringify({...JSON.parse(goodReceipt),status:'saved'}),
 JSON.stringify({...JSON.parse(goodReceipt),status:'unknown'}),
 goodReceipt+' trailing',
 '{',
];
for(const raw of damaged){
 rpc({action:'replace-receipt',operation:protectedOperation,raw});
 assert.equal(s.save(fields,{retry:true}).status,'pending');
 assert.equal(submitted.at(-1),protectedWire);
 assert.equal(writes.pending(s.key).operationId,protectedOperation);
 assert.equal(rows().length,countBeforeCorrupt+1);
 assert.deepEqual(snapshot(protectedId),protectedSnapshot);
}
rpc({action:'replace-receipt',operation:protectedOperation,raw:goodReceipt});
assert.equal(s.save(fields,{retry:true}).cardId,protectedId);
assert.equal(submitted.at(-1),protectedWire);
assert.equal(rows().length,countBeforeCorrupt+1);
assert.deepEqual(snapshot(protectedId),protectedSnapshot);
checks.push('damaged committed receipts stay pending across real host failures; restored receipt reuses the same operation and card revision');

const documented=await readDocumentedMachine(new URL('../../../../docs/data/storage/card-management.md',import.meta.url),
 {section:'网页卡片编辑会话',labels:{
 CE01:'持久化完整请求后提交',CE02:'应用成功回执且无后续编辑',CE03:'未取得有效回执',
 CE04:'显式重试原序列化请求',CE05:'明确拒绝且保留草稿',CE06:'本机记录失败停止提交',
 CE07:'保存前卡库变化',CE08:'重开恢复原请求',CE09:'等待期间保存新草稿',
 CE10:'应用回执并保留后续编辑',CE11:'重开恢复草稿',CE12:'撤销并保存本机草稿',
 CE13:'卡库变化保留原请求',CE14:'宿主事务拒绝不同卡库',CE15:'原请求无法读取停止重试',
 }});
for(const observed of traces)if(observed.length)documented.machine.verifyTrace(observed);
const coverage=documented.machine.verifyCoverage(traces.filter(rows=>rows.length));
const bad=structuredClone(traces.find(rows=>rows.some(row=>row.event==='CE03')));
bad.find(row=>row.event==='CE03').state='Saved';
assert.throws(()=>documented.machine.verifyTrace(bad),/CE03|Pending|Saved/);
const result={status:'passed',checks,traces,coverage,negativeEvidenceRejected:true,submitted:submitted.map(raw=>JSON.parse(raw).operationId)};
writeFileSync(output,JSON.stringify(result,null,2));console.log(JSON.stringify({status:'passed',checks}));
