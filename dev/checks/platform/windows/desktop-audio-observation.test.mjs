import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {test} from 'node:test';
import {fileURLToPath} from 'node:url';
import vm from 'node:vm';
import {sourceVmFile} from '../../support/browser/source-modules.mjs';

const source=readFileSync(new URL('../../../../app/desktop-host/resources/desktop.js',import.meta.url),'utf8');
const filename=sourceVmFile('desktop.js');
const settled=async()=>{for(let i=0;i<8;i++)await new Promise(resolve=>setImmediate(resolve));};
async function player({rejectFirst=false}={}) {
  const posts=[],nodes=[],timers=[];let socket,attempts=0;
  let ready;const connected=new Promise(resolve=>{ready=resolve;});
  class AudioContext {
    constructor(){this.state='suspended';this.currentTime=0;this.destination={};}
    resume(){return Promise.resolve();}
    createBuffer(channels,length,rate){return {duration:length/rate,getChannelData:()=>new Float32Array(length)};}
    createBufferSource(){const node={connect(){},start(at){this.at=at;},stop(){this.stopRequested=true;},end(){this.onended?.();}};nodes.push(node);return node;}
  }
  class XMLHttpRequest {open(){}setRequestHeader(){}send(){this.status=200;this.responseText='{"result":false}';}}
  const window={AudioContext,addEventListener(){},dispatchEvent(){},Native:{}};
  window.ReductionChatStream={applySnapshot(){},disconnected(){},applyEvent(event){window.Native[event.fn](...event.args);}};
  const fetch=async(path,options)=>{posts.push({path,body:JSON.parse(options.body)});if(path==='/audio-observed'&&rejectFirst&&attempts++===0)throw Error('lost reply');return {ok:true,json:async()=>({})};};
  vm.runInNewContext(source,{window,document:{addEventListener(){},documentElement:{classList:{add(){}}}},XMLHttpRequest,fetch,
    EventSource:class{constructor(){socket=this;ready();}},navigator:{},AudioContext,Uint8Array,Int16Array,Float32Array,DataView,
    atob:value=>Buffer.from(value,'base64').toString('binary'),setTimeout:fn=>{timers.push(fn);return timers.length;},clearTimeout(){},setInterval(){},clearInterval(){},
    performance,AbortController,crypto:globalThis.crypto,Event,CustomEvent,
  },{filename,importModuleDynamically:vm.constants.USE_MAIN_CONTEXT_DEFAULT_LOADER});
  await connected;
  const emit=event=>socket.onmessage({data:JSON.stringify(event)});
  emit({signal:'chatSnapshot',epoch:'fixture',sequence:0,history:[],active:null,speaking:false,playingId:null});
  const chunk=(session=7,playbackGeneration='generation-a')=>emit({signal:'audio',session,playbackGeneration,pcm:'AQACAAMA'});
  return {posts,nodes,timers,emit,chunk,open:()=>socket.onopen(),facts:()=>posts.filter(row=>row.path==='/audio-observed').map(row=>row.body)};
}

test('duration timer cannot confirm completion while actual audio sources have not ended',async()=>{
  const p=await player();p.chunk();p.emit({signal:'audioEnd',session:7,playbackGeneration:'generation-a'});
  for(const tick of p.timers)tick();await settled();
  assert(p.posts.some(row=>row.path==='/audio-done?session=7'));assert.equal(p.facts().length,0);
  p.nodes[0].end();await settled();
  assert.deepEqual(p.facts(),[{session:7,playbackGeneration:'generation-a',kind:'completed',sourceCount:1,endedCount:1,observation:'audio_buffer_source_onended'}]);
});

test('stop requests wait for every actual onended callback and late audioEnd does not change the result',async()=>{
  const p=await player();p.chunk();p.chunk();p.emit({signal:'audioStop',session:7,playbackGeneration:'generation-a'});
  assert(p.nodes.every(node=>node.stopRequested));assert.equal(p.facts().length,0);
  p.nodes[0].end();await settled();assert.equal(p.facts().length,0);
  p.nodes[1].end();await settled();assert.equal(p.facts()[0].kind,'stopped');assert.equal(p.facts()[0].endedCount,2);
  p.emit({signal:'audioEnd',session:7,playbackGeneration:'generation-a'});await settled();assert.equal(p.facts().length,1);
});

test('source completion before audioEnd leaves the stream open for later chunks',async()=>{
  const p=await player();p.chunk();p.nodes[0].end();await settled();assert.equal(p.facts().length,0);
  p.chunk();p.emit({signal:'audioEnd',session:7,playbackGeneration:'generation-a'});await settled();assert.equal(p.facts().length,0);
  p.nodes[1].end();await settled();assert.equal(p.facts()[0].sourceCount,2);assert.equal(p.facts()[0].kind,'completed');
});

test('lost observation replies retry the same fact without starting audio again',async()=>{
  const p=await player({rejectFirst:true});p.chunk();p.emit({signal:'audioEnd',session:7,playbackGeneration:'generation-a'});p.nodes[0].end();await settled();
  assert.equal(p.facts().length,1);p.open();await settled();
  assert.equal(p.facts().length,2);assert.deepEqual(p.facts()[0],p.facts()[1]);assert.equal(p.nodes.length,1);
  p.open();await settled();assert.equal(p.facts().length,2);
});

test('a reused numeric session in a new host generation cannot inherit an old completion',async()=>{
  const p=await player();p.chunk(7,'old-host');p.chunk(7,'new-host');
  p.emit({signal:'audioEnd',session:7,playbackGeneration:'old-host'});p.emit({signal:'audioEnd',session:7,playbackGeneration:'new-host'});
  p.emit({signal:'audioStop',session:7,playbackGeneration:'old-host'});
  assert.equal(p.nodes[0].stopRequested,true);assert.equal(p.nodes[1].stopRequested,undefined);
  p.nodes[0].end();await settled();assert.deepEqual(p.facts().map(f=>f.playbackGeneration),['old-host']);
  p.nodes[1].end();await settled();assert.deepEqual(p.facts().map(f=>f.playbackGeneration),['old-host','new-host']);
});

test('empty audio completion states its actual empty-queue basis',async()=>{
  const p=await player();p.emit({signal:'audioEnd',session:9,playbackGeneration:'generation-a'});await settled();
  assert.deepEqual(p.facts(),[{session:9,playbackGeneration:'generation-a',kind:'completed',sourceCount:0,endedCount:0,observation:'empty_audio_queue'}]);
});
