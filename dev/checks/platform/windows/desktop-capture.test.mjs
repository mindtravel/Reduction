import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { randomUUID } from 'node:crypto';
import vm from 'node:vm';
import {sourceVmFile} from '../../support/browser/source-modules.mjs';

const proxy = readFileSync(new URL('../../../../app/desktop-host/resources/desktop.js', import.meta.url), 'utf8');
const mountedProxy = sourceVmFile('desktop.js');
const settle = async () => { for(let i=0;i<15;i++) await new Promise(resolve => setImmediate(resolve)); };
const response = value => ({ok:true,status:200,text:async()=>JSON.stringify(value),json:async()=>value});
const failure = error => ({ok:false,json:async()=>({error})});

function desktopWindow({browser=false,microphone,holdBegin,holdUpload,failRenew=()=>false,failClose=()=>false,eventSource=class{},beginFailure,bridgeAck=null}={}) {
  const events=[],signals=[],commands=[],uploads=[],contexts=[],intervals=[],xhrCalls=[],bridgeCalls=[];
  const owners=new Map(); let submissions=0;
  const snapshot=owner=>({epoch:'fixture-epoch',ownerId:owner.id,closed:owner.closed,released:[...owner.captures.values()].every(c=>c.state==='Released'),captures:[...owner.captures.values()]});
  const window={addEventListener(){},dispatchEvent(event){signals.push([event.type,event.detail?.id,event.detail?.epoch]);},Native:{
    onAsrResult:(...args)=>events.push(['result',...args]),onRecordingStart:(...args)=>events.push(['start',...args]),
    onCaptureDiscarded:(...args)=>events.push(['discarded',...args]),onStatus:(...args)=>events.push(['status',...args]),
  }};
  window.ReductionChatStream={applySnapshot(){},disconnected(){},applyEvent(event){window.Native[event.fn](...event.args);}};
  class XMLHttpRequest { open(method,path){this.path=path;} setRequestHeader(){} send(){xhrCalls.push(this.path);this.status=200;this.responseText=JSON.stringify({result:!browser});} }
  class AudioContext {
    constructor(){this.state='running';this.sampleRate=48000;this.destination={};contexts.push(this);}
    createMediaStreamSource(){return {connect(){}};}
    createScriptProcessor(){this.tap={connect(){}};return this.tap;}
    async close(){this.state='closed';}
  }
  const document={addEventListener(){},documentElement:{classList:{add(){}}}};
  const fetch=async(path,options)=>{
    if(path.startsWith('/bridge/')) {
      bridgeCalls.push({path,body:JSON.parse(options.body)});
      if(path==='/bridge/acknowledgeChatRender') {
        if(bridgeAck) await bridgeAck;
        return response({result:true});
      }
    }
    if(path.startsWith('/capture/v2/audio/')) {
      uploads.push(options.body);
      if(holdUpload) await holdUpload;
      const owner=owners.get(options.headers['X-Capture-Owner']);
      if(owner.closed)return failure('OwnerExpired');
      return response({audioReady:true});
    }
    const body=JSON.parse(options.body);
    if(path==='/capture/v2/owners'){
      assert.equal(body.protocol,2);assert.equal(body.kind,'Page');
      const owner={id:body.ownerId,closed:false,captures:new Map()};owners.set(body.ownerId,owner);
      return response({epoch:'fixture-epoch',ownerId:body.ownerId,token:'fixture-token',sources:browser?['BrowserStream']:['HostMicrophone','BrowserStream']});
    }
    if(path.endsWith('/renew')){
      if(failRenew())return failure('ServiceUnavailable');
      const owner=owners.get(path.split('/')[4]);
      return owner.closed?failure('OwnerExpired'):response(snapshot(owner));
    }
    assert.equal(path,'/capture/v2/commands');
    commands.push(body);
    const owner=owners.get(body.ownerId);
    if(owner.closed&&body.action!=='GetReceipt')return failure('OwnerExpired');
    let capture=owner.captures.get(body.captureId);
    if(body.action==='Begin'){
      capture={id:body.captureId,state:beginFailure?'Released':'Recording',decision:beginFailure?'Discarded':'Undecided',
        ...(beginFailure?{reason:beginFailure}:{}),source:body.source};owner.captures.set(capture.id,capture);
      if(holdBegin?.id===body.captureId)await holdBegin.promise;
    } else if(body.action==='Discard'){
      if(capture?.decision==='Submitted')return failure('AlreadySubmitted');
      if(capture){capture.state='Released';capture.decision='Discarded';}
    } else if(body.action==='PrepareSend'){
      if(capture.source==='BrowserStream')assert(contexts.every(ctx=>ctx.state==='closed'));
      capture.state='Released';capture.ticket=randomUUID();
    } else if(body.action==='CommitSend'){
      if(capture.decision==='Discarded')return failure('Cancelled');
      if(capture.decision!=='Submitted'){capture.decision='Submitted';capture.submissionId=randomUUID();submissions++;}
    } else if(body.action==='CloseOwner'){
      if(failClose())return failure('ServiceUnavailable');
      owner.closed=true;
    }
    return response({...snapshot(owner),capture});
  };
  vm.runInNewContext(proxy,{window,document,XMLHttpRequest,navigator:{mediaDevices:{getUserMedia:microphone}},
    EventSource:eventSource,Event,CustomEvent,fetch,crypto:{randomUUID},performance,AbortController,AudioContext,
    setTimeout,clearTimeout,setInterval:(...args)=>{intervals.push(args[0]);return setInterval(...args).unref();},clearInterval,
  },{filename:mountedProxy,importModuleDynamically:vm.constants.USE_MAIN_CONTEXT_DEFAULT_LOADER});
  return {client:window.Android,events,commands,signals,uploads,contexts,xhrCalls,bridgeCalls,
    renew:()=>Promise.all(intervals.map(fn=>fn())),get submissions(){return submissions;}};
}

test('desktop receiver forwards confirmed gaze bindings and rejects malformed epochs',async()=>{
  let connect;const stream=new Promise(resolve=>{connect=resolve;});
  const {signals}=desktopWindow({eventSource:class{constructor(){connect(this);}}});
  const socket=await stream;
  socket.onmessage({data:JSON.stringify({signal:'chatSnapshot',epoch:'fixture',sequence:0,history:[],active:null,playingId:null})});
  socket.onmessage({data:JSON.stringify({signal:'gazeSelection',id:'ext-eye',epoch:'local-epoch'})});
  socket.onmessage({data:JSON.stringify({signal:'gazeSelection',id:'ext-eye',epoch:{invalid:true}})});
  assert.deepEqual(signals,[['reduction-gaze-selection','ext-eye','local-epoch'],['reduction-gaze-selection','','']]);
});

test('release before native readiness discards that capture; the next capture commits once',async()=>{
  let accept;const promise=new Promise(resolve=>{accept=resolve;});
  const old=randomUUID(),next=randomUUID();
  const fixture=desktopWindow({holdBegin:{id:old,promise}});
  fixture.client.beginCapture(old);await settle();
  fixture.client.submitCapture(old);await settle();
  fixture.client.beginCapture(next);await settle();
  accept();await settle();
  fixture.client.discardCapture(old);
  fixture.client.submitCapture(next);fixture.client.submitCapture(next);await settle();
  assert.equal(fixture.submissions,1);
  assert.deepEqual(fixture.commands.filter(c=>c.action==='CommitSend').map(c=>c.captureId),[next]);
  assert(!fixture.events.some(e=>e[0]==='start'&&e[1]===old));
  assert(fixture.commands.some(c=>c.action==='Discard'&&c.captureId===old));
});

test('a browser stream arriving after cancellation has every track stopped and cannot submit',async()=>{
  let open;let stopped=0;const pending=new Promise(resolve=>{open=resolve;});
  const fixture=desktopWindow({browser:true,microphone:()=>pending});const id=randomUUID();
  fixture.client.beginCapture(id);await settle();
  fixture.client.discardCapture(id);await settle();
  const track={readyState:'live',stop(){this.readyState='ended';stopped++;}};
  open({getTracks:()=>[track]});await settle();
  assert.equal(stopped,1);assert.equal(fixture.submissions,0);
  assert(!fixture.events.some(e=>e[0]==='start'));
  assert(fixture.events.some(e=>e[0]==='discarded'&&e[2]==='Cancelled'));
});

test('browser sends only after tracks and context close and audio ticket upload completes',async()=>{
  const track={readyState:'live',stop(){this.readyState='ended';}};
  const fixture=desktopWindow({browser:true,microphone:async()=>({getTracks:()=>[track]})});const id=randomUUID();
  fixture.client.beginCapture(id);await settle();
  fixture.contexts[0].tap.onaudioprocess({inputBuffer:{getChannelData:()=>new Float32Array(16000)}});
  fixture.client.submitCapture(id);await settle();
  assert.equal(track.readyState,'ended');assert.equal(fixture.contexts[0].state,'closed');
  assert.equal(fixture.uploads.length,1);assert(fixture.uploads[0].byteLength>6444);assert.equal(fixture.submissions,1);
  assert.equal(fixture.commands.filter(c=>c.action==='PrepareSend').length,1);
});

test('cancellation while upload is pending prevents the late completion from committing',async()=>{
  let finish;const pending=new Promise(resolve=>{finish=resolve;});
  const track={readyState:'live',stop(){this.readyState='ended';}};
  const fixture=desktopWindow({browser:true,holdUpload:pending,microphone:async()=>({getTracks:()=>[track]})});const id=randomUUID();
  fixture.client.beginCapture(id);await settle();
  fixture.contexts[0].tap.onaudioprocess({inputBuffer:{getChannelData:()=>new Float32Array(16000)}});
  fixture.client.submitCapture(id);await settle();
  assert.equal(fixture.uploads.length,1);
  fixture.client.discardCapture(id);await settle();finish();await settle();
  assert.equal(fixture.submissions,0);assert(!fixture.commands.some(c=>c.action==='CommitSend'));
});

test('renewal failure permanently ends the local capture even when close fails and the upload later succeeds',async()=>{
  let finish,unavailable=false;const pending=new Promise(resolve=>{finish=resolve;});
  const track={readyState:'live',stop(){this.readyState='ended';}};
  const fixture=desktopWindow({browser:true,holdUpload:pending,failRenew:()=>unavailable,failClose:()=>true,
    microphone:async()=>({getTracks:()=>[track]})});const id=randomUUID();
  fixture.client.beginCapture(id);await settle();
  fixture.contexts[0].tap.onaudioprocess({inputBuffer:{getChannelData:()=>new Float32Array(16000)}});
  fixture.client.submitCapture(id);await settle();assert.equal(fixture.uploads.length,1);
  unavailable=true;await fixture.renew();await settle();
  assert(fixture.events.some(e=>e[0]==='result'&&e[1]===id&&e[2]===false));
  unavailable=false;finish();await settle();
  assert.equal(track.readyState,'ended');assert.equal(fixture.submissions,0);
  assert(!fixture.commands.some(c=>c.action==='CommitSend'));
});

test('a speaker that cannot stop shows a readable reason instead of the internal code',async()=>{
  const fixture=desktopWindow({beginFailure:'SpeakerBusy'});
  const id=randomUUID();
  fixture.client.beginCapture(id);
  for(let i=0;i<100&&!fixture.events.some(event=>event[0]==='result'&&event[1]===id);i++) await settle();
  const result=fixture.events.find(event=>event[0]==='result'&&event[1]===id);
  assert.deepEqual(result?.slice(0,3),[ 'result', id, false ]);
  assert.equal(result?.[3],'扬声器没能停下，请稍后再试');
});

test('render acknowledgement uses the asynchronous bridge and resolves only after the host answers',async()=>{
  let release;const gate=new Promise(resolve=>{release=resolve;});
  const fixture=desktopWindow({bridgeAck:gate});
  const pending=fixture.client.acknowledgeChatRender(JSON.stringify({
    messageId:'message-1',contentDigest:'a'.repeat(64),pageInstanceId:'page-a',
    conversationId:'conversation-1',originMessageId:'origin-1'
  }));
  assert.equal(typeof pending.then,'function','acknowledgeChatRender must return the async transport result');
  let settled=false;
  const result=pending.then(value=>{settled=true;return value;});
  await settle();
  assert.equal(settled,false,'the caller must wait for the host response');
  assert.deepEqual(fixture.bridgeCalls.map(call=>call.path),['/bridge/acknowledgeChatRender']);
  assert.equal(fixture.xhrCalls.includes('/bridge/acknowledgeChatRender'),false,'acknowledgeChatRender must not use a synchronous XMLHttpRequest');
  release();
  assert.equal(await result,true);
  assert.equal(settled,true);
});
