import assert from 'node:assert/strict';
import {setTimeout as delay} from 'node:timers/promises';

export async function checkPhoneDot({phone, until, host, liveDot, sshRelay, dotRequests, finishDotReply, answerAfterRestart, liveEvidence}) {
  async function authority(action, peer) {
    const response=await fetch(host+'/chief/phone-assistant-settings',{method:'POST',
      headers:{'X-Reduction':'1','Content-Type':'application/json'},body:JSON.stringify({action,peer})});
    assert.equal(response.status,200);
    return response.json();
  }
  async function select(profile) {
    await phone('document.getElementById("settingsBtn").click()');
    await until('phone model settings',()=>phone('!!document.getElementById("settingsSheet").getClientRects().length'));
    await phone(`(() => {
      const el = document.getElementById('assistantProfile');
      el.value=${JSON.stringify(profile)}; el.dispatchEvent(new Event('change',{bubbles:true}));
      document.getElementById('autoSpeakInput').checked=false;
      document.getElementById('saveSettings').click();
    })()`);
    assert.equal(await phone('JSON.parse(Android.loadSettings()).roleModels.assistant.plugin'),profile);
  }
  await phone(`(() => {
    const events=window.Native;
    window.Native={...events,
      onChatToken(id,text) { window.dotTokens.push(text); events.onChatToken(id,text); },
      onChatError(id,message) { window.dotEnd={error:message}; events.onChatError(id,message); },
      onChatDone(id,message) { window.dotEnd={text:message}; events.onChatDone(id,message); }
    };
  })()`);
  async function send(message, streamedFamily = '') {
    assert(await phone('(() => {window.dotEnd=null;window.dotTokens=[];return Android.submitText('+JSON.stringify(message)+')})()'));
    if (streamedFamily) {
      await until('first Android token while upstream is still open', () => phone('window.dotEnd===null && window.dotTokens.join("")==="relayed "'),18);
      if (streamedFamily === 'astra') {
        sshRelay.disconnect();
        await delay(1_400);
        sshRelay.resume();
      }
      finishDotReply();
    }
    return until('phone chat reply',()=>phone('window.dotEnd'),200);
  }
  await select('dot-astra');
  const denied=await send('fixture connectivity check');
  assert.match(denied.error,/授权|获准/);
  assert.equal(dotRequests.length,0);
  if(liveEvidence) assert.equal((await liveEvidence.events()).length,0);
  const state=await authority('status');
  assert.match(state.peer,/^[a-f0-9]{64}$/);
  assert((await authority('grant',state.peer)).paired);
  for(const family of ['astra','sol']) {
    await select('dot-'+family);
    const reply=await send(liveDot?'Reply with exactly: Reduction relay OK':'fixture connectivity check', liveDot ? '' : family);
    if(liveDot) {
      assert.match(reply.text||'',/Reduction relay OK/i,reply.error);
      if(liveEvidence) assert((await liveEvidence.events()).some(e=>
        e.model==='gpt-6.2-'+family+'-dot' && e.phase==='chat' && e.event==='upstream' && e.status===200));
    }
    else {
      assert.equal(reply.text,'relayed gpt-6.2-'+family+'-dot',reply.error);
      const tokens=await phone('window.dotTokens');
      assert.equal(tokens[0],'relayed ');
      assert.equal(tokens.join(''),reply.text);
    }
    console.log('PASS Android settings selected '+family+' and ordinary chat returned its '+(liveDot?'live GPT-Dot':'fixture')+' reply');
    if(family==='astra') {
      sshRelay.disconnect();
      await until('Android observes disconnect',()=>phone('!Android.pcConnected()'),35);
      sshRelay.resume();
      await phone('Android.pcConnect()');
      await until('same paired phone reconnected',()=>phone('Android.pcConnected()'),60);
    }
  }
  if(!liveDot) {
    assert.deepEqual(dotRequests,['gpt-6.2-astra-dot','gpt-6.2-sol-dot']);
  }
  if(!liveDot || liveEvidence) await answerAfterRestart(send);
  const beforeRevocation = liveEvidence && (await liveEvidence.events()).length;
  assert.equal((await authority('revoke')).paired,false);
  assert.match((await send('fixture connectivity check')).error,/授权|获准/);
  if(liveEvidence) {
    const audit=await liveEvidence.events();
    assert.equal(audit.length,beforeRevocation);
    const receipts=audit.filter(e=>e.event==='end').map(e=>({model:e.model,phase:e.phase,status:e.status,terminal:e.terminal}));
    console.log('PASS real Windows Dot receipts and zero upstream calls after revocation',JSON.stringify(receipts));
  }
  console.log('PASS denied before authorization and after revocation, reply survived reconnect and model change');
}
