import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {test} from 'node:test';
import vm from 'node:vm';
import {sourceVmFile} from '../../support/browser/source-modules.mjs';

const source=readFileSync(new URL('../../../../app/desktop-host/resources/desktop.js',import.meta.url),'utf8');
const filename=sourceVmFile('desktop.js');
const snapshot=(epoch='host-a',sequence=0)=>({signal:'chatSnapshot',epoch,sequence,history:[],active:null,playingId:null});
const native=(fn,args,sequence,epoch='host-a',extra={})=>({fn,args,sequence,epoch,playingId:null,...extra});

async function desktop({ready=true,browserAudio=false}={}) {
  const sockets=[],received=[],snapshots=[],signals=[],posts=[],commands=[],warnings=[],audioStarts=[],dialogs=[];
  const timers=new Map(),listeners=new Map();let nextTimer=0,throwHandler=false,throwSnapshot=false;
  const makeElement = tag => {
    const node = {tagName:String(tag).toUpperCase(), className:'', dataset:{}, children:[], textContent:'', disabled:false,
      attributes:{}, open:false, listeners:new Map(), parentNode:null,
      setAttribute(name,value){this.attributes[name]=String(value);},
      append(...children){for(const child of children){child.parentNode=this;this.children.push(child);}},
      addEventListener(name,handler){if(!this.listeners.has(name))this.listeners.set(name,[]);this.listeners.get(name).push(handler);},
      show(){this.open=true;}, close(){this.open=false;},
      remove(){if(this.parentNode)this.parentNode.children=this.parentNode.children.filter(child=>child!==this);
        const index=dialogs.indexOf(this);if(index>=0)dialogs.splice(index,1);}};
    return node;
  };
  const body = {children:[],append(node){node.parentNode=body;body.children.push(node);dialogs.push(node);}};
  const document = {addEventListener(){},documentElement:{classList:{add(){}}},
    createElement:makeElement,body};
  const findButton = (node, className) => {
    if(typeof node.className === 'string' && node.className.split(/\s+/).includes(className)) return node;
    for(const child of node.children||[]){const found=findButton(child,className);if(found)return found;}
    return null;
  };
  // The payload decoder is imported asynchronously. Wait for the real subscription
  // even when this fixture deliberately withholds the application's ready event.
  const subscribed = Promise.withResolvers();
  const window={addEventListener(name,handler){
      if(!listeners.has(name))listeners.set(name,[]);
      listeners.get(name).push(handler);
      if(name==='reduction-chat-ready')subscribed.resolve();
    },
    dispatchEvent(event){signals.push(event.type);for(const handler of listeners.get(event.type)||[])handler(event);},Native:{}};
  for(const name of ['onStatus','onChatToken','onReplyBegin','onCardsChanged'])window.Native[name]=(...args)=>{
    if(throwHandler){throwHandler=false;throw Error('synthetic handler failure');}received.push([name,...args]);
  };
  function markReady(){window.ReductionChatStream={
    applySnapshot(value){if(throwSnapshot){throwSnapshot=false;throw Error('synthetic snapshot failure');}snapshots.push(value);},
    disconnected(){signals.push('display-disconnected');},
    applyEvent(event){const handler=window.Native[event.fn];if(!handler)throw Error('unknown event');handler(...event.args);},
  };window.dispatchEvent(new Event('reduction-chat-ready'));}
  if(ready)markReady();
  class XMLHttpRequest {open(method,path){this.path=path;}setRequestHeader(){}send(body){commands.push({path:this.path,body});this.status=200;this.responseText=JSON.stringify({result:!browserAudio});}}
  class AudioContext {
    constructor(){this.state='running';this.currentTime=0;this.destination={};}
    resume(){return Promise.resolve();}
    createBuffer(channels,length,rate){return {duration:length/rate,getChannelData:()=>new Float32Array(length)};}
    createBufferSource(){return {connect(){},start(){audioStarts.push('started');},stop(){}};}
  }
  window.AudioContext=AudioContext;
  class EventSource {
    constructor(url){this.url=url;this.closed=false;sockets.push(this);}
    close(){this.closed=true;}
    send(value){this.onmessage?.({data:typeof value==='string'?value:JSON.stringify(value)});}
    fail(){this.onerror?.(new Event('error'));}
  }
  const fetch=async(path,options)=>{posts.push({path,body:JSON.parse(options.body)});return {ok:true,json:async()=>({})};};
  vm.runInNewContext(source,{window,document,
    XMLHttpRequest,EventSource,Event,CustomEvent,AudioContext,fetch,navigator:{},performance,AbortController,
    crypto:globalThis.crypto,Uint8Array,Int16Array,Float32Array,DataView,atob:value=>Buffer.from(value,'base64').toString('binary'),
    setTimeout(fn){const id=++nextTimer;timers.set(id,fn);return id;},clearTimeout(id){timers.delete(id);},setInterval(){},clearInterval(){},
    console:{warn:(...args)=>warnings.push(args.map(String).join(' '))},
  },{filename,importModuleDynamically:vm.constants.USE_MAIN_CONTEXT_DEFAULT_LOADER});
  await subscribed.promise;
  return {window,sockets,received,snapshots,signals,posts,commands,warnings,audioStarts,dialogs,
    clickDialog(id, action){const dialog=dialogs.find(item=>item.dataset.approvalId===id);assert.ok(dialog,'approval dialog '+id);
      const button=findButton(dialog,'approval-'+action);assert.ok(button,'approval '+action+' button');
      for(const handler of button.listeners.get('click')||[])handler();},
    markReady,
    failHandler(){throwHandler=true;},failSnapshot(){throwSnapshot=true;},
    state:()=>({...window.ReductionDesktopStream.state}),
    reconnect(){const [id,fn]=timers.entries().next().value||[];assert.ok(fn,'a fresh connection must be scheduled');timers.delete(id);fn();return sockets.at(-1);}};
}

test('the desktop stream waits for app readiness and a snapshot, then rejects duplicates and heals sequence gaps',async()=>{
  const f=await desktop({ready:false});
  assert.equal(f.sockets.length,0,'window.Native alone is not app readiness');
  f.markReady();assert.equal(f.sockets.length,1);
  const early=f.sockets[0];early.send(native('onChatToken',['a','too early'],1));
  assert.equal(early.closed,true);assert.deepEqual(f.received,[]);
  const first=await f.reconnect();assert.equal(f.state().phase,'disconnected');
  first.send(snapshot());assert.equal(f.state().phase,'live');
  first.send(native('onChatToken',['a','  first\n'],1));
  first.send(native('onChatToken',['a','duplicate'],1));
  first.send(native('onChatToken',['a','gap'],3));
  assert.deepEqual(f.received,[['onChatToken','a','  first\n']]);
  assert.equal(first.closed,true);assert.equal(f.state().sequence,1);
  const resumed=await f.reconnect();first.send(native('onChatToken',['a','late old socket'],2));
  resumed.send(snapshot('host-a',3));
  resumed.send(native('onChatToken',['a','next\n'],4));
  assert.deepEqual(f.received.filter(row=>row[0]==='onChatToken'),[['onChatToken','a','  first\n'],['onChatToken','a','next\n']]);
  assert.equal(f.state().sequence,4);assert.equal(f.snapshots.length,2);
  assert.equal(f.signals.filter(name=>name==='reduction-desktop-reconnected').length,1);
});

test('new host epochs and failed handlers require fresh snapshots without accepting old connection callbacks',async()=>{
  const f=await desktop();const first=f.sockets[0];first.send(snapshot('host-a',10));
  first.send(native('onStatus',['a','old host'],11,'host-old'));
  const second=await f.reconnect();second.send(snapshot('host-b',0));
  first.send(snapshot('host-a',99));first.send(native('onStatus',['a','late'],100));
  second.send(native('onReplyBegin',['b','question'],1,'host-b',{originMessageId:'origin-b'}));
  f.failHandler();second.send(native('onStatus',['b','handler fails'],2,'host-b'));
  assert.equal(second.closed,true);assert.equal(f.state().sequence,1);
  const third=await f.reconnect();f.failSnapshot();third.send(snapshot('host-b',2));
  assert.equal(third.closed,true);
  const fourth=await f.reconnect();fourth.send(snapshot('host-b',2));
  fourth.send(native('onStatus',['b','resumed'],3,'host-b'));
  fourth.send(snapshot('host-b',2));
  assert.equal(f.state().epoch,'host-b');assert.equal(f.state().sequence,3);assert.equal(f.state().phase,'live');
  assert.equal(f.snapshots.length,3);
  assert.deepEqual(f.received.filter(row=>row[0]==='onStatus'),[['onStatus','b','resumed']]);
  assert.equal(f.warnings.length,2);
});

test('reconnecting neither resubmits user work nor replays audio or approvals from the former socket',async()=>{
  const f=await desktop({browserAudio:true});const old=f.sockets[0];old.send(snapshot());
  const approval={signal:'approval',id:'approve-once',title:'fixture',message:'synthetic approval'};
  const audio={signal:'audio',session:1,playbackGeneration:'audio-host',pcm:'AQACAAMA'};
  old.send(approval);old.send(audio);
  assert.equal(f.dialogs.length,1);assert.equal(f.dialogs[0].dataset.approvalId,'approve-once');
  assert.equal(f.audioStarts.length,1);
  f.clickDialog('approve-once','deny');
  await new Promise(resolve=>setImmediate(resolve));
  assert.deepEqual(f.posts.filter(row=>row.path==='/approve').map(row=>row.body),[{id:'approve-once',allowed:false}]);
  assert.equal(f.dialogs.length,0,'the first answer closes the dialog');
  old.fail();const current=await f.reconnect();current.send(snapshot('host-b',0));
  old.send(approval);old.send(audio);old.send(native('onReplyBegin',['old','must not repeat'],1));
  assert.equal(f.dialogs.length,0);
  assert.equal(f.audioStarts.length,1);
  assert.equal(f.posts.filter(row=>row.path==='/approve').length,1);
  assert.deepEqual(f.commands.map(row=>row.path),['/bridge/nativeAudio']);
  assert.equal(f.received.some(row=>row[0]==='onReplyBegin'),false);
});
