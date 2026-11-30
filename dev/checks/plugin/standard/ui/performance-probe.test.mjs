import test from 'node:test';
import assert from 'node:assert/strict';
import {createMutationTracker,analyzeTrace} from './performance-probe.mjs';

function node(type=1,data='',row=null){
  return {nodeType:type,data:type===3?data:undefined,childNodes:[],parentNode:null,
    dataset:row?{name:row}:{},classList:{contains:name=>Boolean(row&&name==='card-row')}};
}
function append(parent,child){
  assert.equal(child.parentNode,null);
  const previous=parent.childNodes.at(-1)??null;parent.childNodes.push(child);child.parentNode=parent;
  return {type:'childList',target:parent,addedNodes:[child],removedNodes:[],previousSibling:previous,nextSibling:null};
}
function remove(parent,child){
  const index=parent.childNodes.indexOf(child);assert(index>=0);
  const previous=parent.childNodes[index-1]??null,next=parent.childNodes[index+1]??null;
  parent.childNodes.splice(index,1);child.parentNode=null;
  return {type:'childList',target:parent,addedNodes:[],removedNodes:[child],previousSibling:previous,nextSibling:next};
}
function changeText(target,value){const oldValue=target.data;target.data=value;return {type:'characterData',target,oldValue};}

test('each insertion/removal counts even when the identical node is reused',()=>{
  const root=node(),text=node(3,'a'),tracker=createMutationTracker({clock:()=>0});tracker.reset([root]);
  const records=[];for(let i=0;i<3;i++){records.push(append(root,text));records.push(remove(root,text));}
  tracker.capture(records);const result=tracker.summary();
  assert.equal(result.addedNodes,3);assert.equal(result.removedNodes,3);
  assert.equal(result.textWorkChars,6);assert.equal(result.textWorkBytes,6);assert.equal(result.newNodes,1);
});
test('text at insertion is reconstructed before later characterData changes',()=>{
  const root=node(),text=node(3,'a'),tracker=createMutationTracker({clock:()=>0});tracker.reset([root]);
  tracker.capture([append(root,text),changeText(text,'abc')]);
  const result=tracker.summary();assert.equal(result.addedNodes,1);assert.equal(result.textWorkChars,3);assert.equal(result.textWorkBytes,3);
  text.data='unobserved later value';assert.equal(tracker.summary().textWorkChars,3,'Snapshots must not read live final node.data');
});
test('nested insertion is not counted as already present in its parent at an earlier operation',()=>{
  const root=node(),box=node(),text=node(3,'a'),tracker=createMutationTracker({clock:()=>0});tracker.reset([root]);
  tracker.capture([append(root,box),append(box,text)]);
  const result=tracker.summary();assert.equal(result.addedNodes,2);assert.equal(result.textWorkChars,1);
});
test('missing characterData oldValue is unobservable, not zero work',()=>{
  const root=node(),text=node(3,'new');append(root,text);
  const tracker=createMutationTracker({clock:()=>0});tracker.reset([root]);tracker.capture([{type:'characterData',target:text,oldValue:null}]);
  assert.throws(()=>tracker.summary(),/oldValue/);
});
test('all 500 logical rows are touched by removal/reinsertion despite final identity retention',()=>{
  const list=node(),rows=Array.from({length:500},(_,i)=>node(1,'','card-'+i));
  for(const row of rows){append(row,node(3,row.dataset.name));append(list,row);}
  const tracker=createMutationTracker({clock:()=>0});tracker.reset([list]);
  const records=[];for(const row of rows)records.push(remove(list,row));for(const row of rows)records.push(append(list,row));
  tracker.capture(records);
  const result=tracker.summary();assert.equal(result.newNodes,0);assert.equal(result.touchedRows.length,500);
  assert.equal(result.addedNodes,1000);assert.equal(result.removedNodes,1000);
  assert(rows.every((row,i)=>row===list.childNodes[i]));
});
test('detached removed text retains its logical row owner',()=>{
  const list=node(),row=node(1,'','card-one'),text=node(3,'old');append(row,text);append(list,row);
  const tracker=createMutationTracker({clock:()=>0});tracker.reset([list]);const record=remove(row,text);
  tracker.capture([record]);assert.deepEqual(tracker.summary().touchedRows,['card-one']);
});

const prefix='test';
const mark=(kind,id,ts)=>({name:prefix+':'+kind+(id===null?'':':'+id),pid:1,tid:2,ph:'R',ts});
const task=(ts,dur)=>({name:'RunTask',pid:1,tid:2,ph:'X',ts,dur});
function fixture(secondTask=true){
  return {traceEvents:[mark('phase-start','measure',0),task(10,25),
    mark('handler-start',1,15),mark('handler-end',1,20),
    ...(secondTask?[task(40,40)]:[]),mark('handler-start',2,45),mark('handler-end',2,50),
    mark('bridge',9,55),mark('xhr','request',56),mark('phase-end','measure',100)]};
}
const events=[{spans:[{id:1}]},{spans:[{id:2}]}];
test('every required handler needs a complete task, not merely one handler in the sample',()=>{
  const missing=analyzeTrace(fixture(false),prefix,events,[{id:9}],[],[{id:'request',async:false}]);
  assert.equal(missing.supported,false);assert.equal(missing.sameTaskBridgeCalls,null);
  const complete=analyzeTrace(fixture(true),prefix,events,[{id:9}],[],[{id:'request',async:false}]);
  assert.equal(complete.supported,true);assert.equal(complete.sameTaskBridgeCalls,1);assert.deepEqual(complete.syncRequestIds,['request']);
});
test('a missing bridge task cannot be classified as outside input and silently become zero',()=>{
  const input=fixture(true);input.traceEvents=input.traceEvents.filter(row=>row.name!==prefix+':bridge:9');input.traceEvents.push(mark('bridge',9,90));
  assert.equal(analyzeTrace(input,prefix,events,[{id:9}],[]).supported,false);
});
test('a span endpoint outside its task is incomplete',()=>{
  const input=fixture(true);input.traceEvents.find(row=>row.name===prefix+':handler-end:2').ts=85;
  assert.equal(analyzeTrace(input,prefix,events,[],[]).supported,false);
});
test('style and layout use interval union, including nested handler spans',()=>{
  const input={traceEvents:[mark('phase-start','measure',0),task(100,8000),
    mark('handler-start',1,200),mark('handler-end',1,5200),
    mark('handler-start',2,400),mark('handler-end',2,4800),
    {name:'Layout',pid:1,tid:2,ph:'X',ts:1000,dur:1000},
    {name:'UpdateLayoutTree',pid:1,tid:2,ph:'X',ts:2000,dur:1500},
    {name:'UpdateLayoutTree',pid:1,tid:2,ph:'X',ts:2200,dur:500},
    mark('phase-end','measure',9000)]};
  const result=analyzeTrace(input,prefix,[{spans:[{id:1},{id:2}]}],[],[]);
  assert.equal(result.supported,true);assert.deepEqual(result.forcedLayoutMs,[1]);
  assert.deepEqual(result.forcedStyleAndLayoutMs,[2.5]);assert(result.forcedStyleAndLayoutMs[0]>=2);
});

test('helper markers do not become storage mutation attempts',()=>{
  const input=fixture(true);input.traceEvents.push(mark('helper',40,56));
  const result=analyzeTrace(input,prefix,events,[],[],[],[]);
  assert.equal(result.supported,true);assert.equal(result.sameTaskFlushCalls,0);
  assert.equal(result.sameTaskStorageReads,0);
});
test('actual storage API attempts include same-task microtasks and exclude later tasks',()=>{
  const input=fixture(true);
  const storage=[
    {id:11,area:'local',method:'setItem',failed:false},
    {id:12,area:'session',method:'getItem',failed:false},
    {id:13,area:'session',method:'removeItem',failed:true},
    {id:14,area:'local',method:'clear',failed:false},
    {id:15,area:'session',method:'setItem',failed:false}
  ];
  for(const [id,ts] of [[11,52],[12,54],[13,56],[14,58],[15,90]])input.traceEvents.push(mark('storage',id,ts));
  for(const [id,ts] of [[11,52],[13,56],[14,58],[15,90]])input.traceEvents.push(mark('flush',id,ts));
  input.traceEvents.push(task(85,10));
  const result=analyzeTrace(input,prefix,events,[],storage.filter(x=>x.method!=='getItem'),[],storage);
  assert.equal(result.supported,true);assert.equal(result.sameTaskFlushCalls,3);
  assert.equal(result.sameTaskStorageReads,1);
  assert.deepEqual(result.sameTaskStorage.local,{getItem:0,setItem:1,removeItem:0,clear:1,failedAttempts:0});
  assert.deepEqual(result.sameTaskStorage.session,{getItem:1,setItem:0,removeItem:1,clear:0,failedAttempts:1});
});
test('unattributed storage reads fail rather than silently counting zero',()=>{
  const input=fixture(true);input.traceEvents.push(mark('storage',12,90));
  assert.equal(analyzeTrace(input,prefix,events,[],[],[],[{id:12,area:'local',method:'getItem'}]).supported,false);
});
test('legacy helper flush records cannot be interpreted as actual storage attempts',()=>{
  const input=fixture(true);input.traceEvents.push(mark('flush',12,56));
  const result=analyzeTrace(input,prefix,events,[],[{id:12,name:'flushDiagnostics'}]);
  assert.equal(result.supported,false);assert.equal(result.sameTaskFlushCalls,null);
});
test('storage attempts and compatibility flush records must be the same operations',()=>{
  const input=fixture(true);input.traceEvents.push(mark('storage',12,56));
  const result=analyzeTrace(input,prefix,events,[],[],[],[{id:12,area:'local',method:'setItem'}]);
  assert.equal(result.supported,false);assert.match(result.reason,/differ/);
});
