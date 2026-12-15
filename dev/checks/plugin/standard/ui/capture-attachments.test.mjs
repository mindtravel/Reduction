import assert from 'node:assert/strict';
import { runInNewContext } from 'node:vm';
import { test } from 'node:test';
import { currentAssets } from '../../../support/browser/read-asset.mjs';

async function moduleSource(url, exports) {
  return (await currentAssets()).get(url).toString('utf8').replace(/^import .*;\r?\n/gm,'')
    .replace(/^export /gm,'') + '\nglobalThis.api = {' + exports.join(',') + '};';
}

const tick = () => new Promise(resolve => setImmediate(resolve));

test('captured Page speech submits current image and Markdown attachments once and retains them on rejection',async()=>{
  const markdown = '\uFEFF# 资料\r\n原始文字 <sample> 🐈';
  const original = [{name:'notes.md',mediaType:'text/markdown',base64:Buffer.from(markdown).toString('base64')},
    {name:'image.jpg',mediaType:'image/jpeg',base64:'AQID',url:'blob:fixture'}];
  const state = {recId:'capture-id',pictures:[...original],loadingAttachments:false,settings:{},messages:[]};
  let accepted=false,taken=0;
  const calls=[];
  const ui={hideRecordingBar(){},clearVoicePartial(){},toast(){},
    appendMessage(role,content){const message={role,content};state.messages.push(message);return {message,bubble:{}};},
    removeMessage(message){const index=state.messages.indexOf(message);if(index>=0)state.messages.splice(index,1);}};
  let local=0;
  const chatContext={state,ui,uid:()=>'local-'+(++local),assistantConfigured:()=>true,
    requestAnimationFrame:callback=>{callback(0);return 1;},
    setTimeout:callback=>{callback();return 0;},
    callBridgeAsync:(...args)=>{calls.push(args);return Promise.resolve(accepted);},
    pictures:{
      take(){taken++;const items=state.pictures;state.pictures=[];return items;},
      restore(items){if(state.pictures.length)return false;state.pictures=[...items];return true;}
    }};
  runInNewContext(await moduleSource('js/features/chat/chat.js',['sendText']),chatContext);
  const voiceContext={state,ui,chat:chatContext.api};
  runInNewContext(await moduleSource('js/features/voice/voice.js',['handleCaptureText']),voiceContext);
  voiceContext.api.handleCaptureText('other-capture','submission-id','spoken words');
  assert.equal(calls.length,0);
  voiceContext.api.handleCaptureText('capture-id','submission-id','spoken words');
  await tick();
  assert.equal(taken,1);
  assert.equal(state.recId,'capture-id');
  assert.deepEqual(state.pictures,original);
  accepted=true;
  voiceContext.api.handleCaptureText('capture-id','submission-id','spoken words');
  voiceContext.api.handleCaptureText('capture-id','submission-id','spoken words');
  await tick();
  assert.equal(calls.length,2);
  assert.deepEqual(calls[0],calls[1]);
  assert.deepEqual(calls[1].slice(0,3),['submitVoice','submission-id','spoken words']);
  assert.deepEqual(JSON.parse(calls[1][3]),[
    {name:'notes.md',mediaType:'text/markdown',base64:Buffer.from(markdown).toString('base64')},
    {name:'image.jpg',mediaType:'image/jpeg',base64:'AQID'}]);
  assert.equal(taken,2);
  assert.deepEqual(state.pictures,[]);
  assert.equal(state.recId,'');
});
