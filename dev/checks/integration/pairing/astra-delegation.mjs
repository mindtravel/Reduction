import savedApi from '../../support/desktop/saved-api-fixture.cjs';
import assert from 'node:assert/strict';
import http from 'node:http';
import fs from 'node:fs/promises';
import path from 'node:path';
import {once} from 'node:events';

export async function createAstraFixture(lab,env){
  const project='invite-only',profiles=['codex-astra','dot-astra'];
  const goals=profiles.map(profile=>'隔离模型 '+profile+' 核对合成样本');
  const result=goal=>'已核对测试样本 '+goal;
  const modelFor=profile=>profile==='codex-astra'?'gpt-6.2-astra':'gpt-6.2-astra-dot';
  const work=new Map(),calls=[],phases=[];
  let failure;
  const server=http.createServer(async(req,res)=>{
    try{
      const bytes=[];for await(const part of req)bytes.push(part);
      const body=JSON.parse(Buffer.concat(bytes).toString('utf8'));
      const answer=(text='',name,args)=>{
        if(req.url==='/codex'){
          res.writeHead(200,{'Content-Type':'application/json'}).end(JSON.stringify({text,calls:name?[{name,arguments:args}]:[]}));return;
        }
        res.writeHead(200,{'Content-Type':'text/event-stream'});
        if(req.url==='/v1/responses'){
          const item=name?{type:'function_call',call_id:'dispatch-call',name,arguments:JSON.stringify(args)}
            :{type:'message',content:[{type:'output_text',text}]};
          res.end('data: '+JSON.stringify({type:'response.completed',response:{output:[item]}})+'\n\n');return;
        }
        const delta=name?{tool_calls:[{index:0,id:'chief-result',type:'function',function:{name,arguments:JSON.stringify(args)}}]}:{content:text};
        res.end('data: '+JSON.stringify({choices:[{index:0,delta,finish_reason:name?'tool_calls':'stop'}]})+'\n\ndata: [DONE]\n\n');
      };
      if(req.url==='/v1/chat/completions'){
        const input=JSON.parse(body.messages.findLast(m=>m.role==='user').content);
        assert(goals.includes(input.goal));
        const names=(body.tools||[]).map(t=>t.function.name);
        if(body.model==='fixture-orchestrator' && names.includes('submit_plan')){
          phases.push([input.goal,'plan']);answer('','submit_plan',{nodes:[
            {title:'读取样本',task:'读取合成数据',deliverables:[{kind:'text',subject:'样本记录'}]},
            {title:'核对样本',task:'核对读取结果',deps:[1],deliverables:[{kind:'text',subject:'核对结果'}]}
          ]});
        }else if(body.model==='fixture-orchestrator' && names.includes('submit_report')){
          phases.push([input.goal,'report']);answer('','submit_report',{summary:result(input.goal),report:result(input.goal)});
        }else{
          assert.equal(body.model,'fixture-worker');phases.push([input.goal,'work']);
          if(!work.has(input.goal))await new Promise(resolve=>work.set(input.goal,resolve));
          answer(result(input.goal));
        }
        return;
      }
      const provider=req.url==='/codex'?'codex-astra':'dot-astra';
      assert(req.url==='/codex'||req.url==='/v1/responses');assert.equal(body.model,modelFor(provider));
      const latest=body.input.findLast(m=>m.role==='user')?.content?.find(p=>p.text)?.text;
      const tools=(body.tools||[]).map(t=>t.name);
      calls.push({provider,goal:latest});
      if(goals.includes(latest)){
        assert.equal(latest,goals[profiles.indexOf(provider)]);
        assert.deepEqual(tools,['send_request','read_result','read_card']);
        answer('','send_request',{chief:project,message:latest});
      }else if(latest==='旧版电脑兼容检查')answer('旧版 Dot 可用');
      else {
        const summary=JSON.parse(latest);
        assert(goals.includes(summary.用户需求));assert(summary.Chief回复.includes(result(summary.用户需求)));
        answer(result(summary.用户需求));
      }
    }catch(error){failure=error;res.writeHead(400).end('Synthetic model packet mismatch');}
  });
  server.listen(0,'127.0.0.1');await once(server,'listening');
  const endpoint='http://127.0.0.1:'+server.address().port;
  env.REDUCTION_ASTRA_FIXTURE_URL=endpoint+'/codex';
  env.REDUCTION_CODEX_EXE=path.join(lab,'fixture-codex.mjs');
  await fs.copyFile(new URL('../../support/pairing/astra-codex-fixture.mjs',import.meta.url),env.REDUCTION_CODEX_EXE);
  await fs.chmod(env.REDUCTION_CODEX_EXE,0o700);

  async function verify({phone,until,host,desktop,user,restartDesktop}){
    await savedApi.saveLocalApi(savedApi.postTo(host),'dot',endpoint+'/v1/responses');
    async function post(route,input){
      const response=await fetch(host+'/chief/'+route,{method:'POST',headers:{'X-Reduction':'1','Content-Type':'application/json'},body:JSON.stringify(input)});
      assert.equal(response.status,200);return response.json();
    }
    const phoneState=()=>phone('JSON.parse(Android.loadHistory())');
    const directCommands=()=>fs.readFile(path.join(lab,'unsealed-model-route'),'utf8')
      .then(text=>text.trim().split('\n').length,error=>{if(error.code==='ENOENT')return 0;throw error;});
    const settings=JSON.parse(await desktop('loadSettings',[]));
    for(const role of ['orchestrator','worker']){
      settings.roleModels[role].plugin='dsh';
      settings.roleModels[role].dsh={baseUrl:endpoint+'/v1',model:'fixture-'+role,key:'synthetic'};
    }
    settings.autoSpeak=false;assert(await desktop('saveSettings',[JSON.stringify(settings)]));
    assert.equal(await phone('JSON.parse(Android.loadSettings()).pcUser'),user);
    await phone(`(()=>{const events=window.Native;window.Native={...events,onChatError(id,message){
      window.fixtureError=message;events.onChatError(id,message);
    }};})()`);
    async function select(profile){
      await phone('document.getElementById("settingsBtn").click()');
      await until('Android settings sheet',()=>phone('!!document.getElementById("settingsSheet").getClientRects().length'));
      assert(await phone(`(()=>{const el=document.getElementById('assistantProfile');
        const option=[...el.options].find(o=>o.value===${JSON.stringify(profile)});if(!option||option.disabled)return false;
        el.value=option.value;el.dispatchEvent(new Event('change',{bubbles:true}));
        document.getElementById('autoSpeakInput').checked=false;document.getElementById('saveSettings').click();return true;})()`),profile);
      assert.equal(await phone('JSON.parse(Android.loadSettings()).roleModels.assistant.plugin'),profile);
    }
    async function send(text){
      assert(await phone(`(()=>{window.fixtureError=null;document.getElementById('tabStream').click();
        const field=document.getElementById('textInput');field.value=${JSON.stringify(text)};
        field.dispatchEvent(new Event('input',{bubbles:true}));const send=document.getElementById('sendBtn');
        if(send.disabled)return false;send.click();return true;})()`));
    }
    const historyCount=(rows,goal)=>rows.filter(row=>row.role==='assistant' && (/^(?:chief|workspace)-result-/.test(row.id||'')) && row.content===result(goal)).length;
    for(const [i,profile] of profiles.entries()){
      const goal=goals[i];await select(profile);await send(goal);
      const entered=await until(profile+' started desktop Staff',async()=>failure || await phone('window.fixtureError') || work.has(goal),60);
      assert.equal(entered,true,String(entered));
      const pending=await post('list',{project});const matches=pending.filter(row=>row.goal===goal);
      assert.equal(matches.length,1);assert.equal(matches[0].status,'running');
      await until('dispatch acknowledgement under original question',async()=>{
        const rows=await phoneState(),index=rows.findIndex(r=>r.role==='user' && r.content===goal);
        return index>=0 && rows[index+1]?.content==='已交给 '+project+'。';
      });
      assert.equal(historyCount(await phoneState(),goal),0);
      work.get(goal)();
      await until('original Chief completed',async()=>(await post('detail',{project,id:matches[0].id})).status==='done');
      await until('one phone delivery after real Chief work',async()=>historyCount(await phoneState(),goal)===1,100);
      const rows=await phoneState(),start=rows.findIndex(r=>r.role==='user' && r.content===goal);
      const delivered=rows.findIndex(r=>(/^(?:chief|workspace)-result-/.test(r.id||'')) && r.content===result(goal));
      assert(delivered>start+1);assert(!rows.slice(start+1,delivered).some(r=>r.role==='user'));
      assert.deepEqual(phases.filter(p=>p[0]===goal).map(p=>p[1]),['plan','work','work','report']);
      assert.equal(calls.filter(c=>c.provider===profile && c.goal===goal).length,1);
      assert.equal(await directCommands(),0,'The phone used the SSH account’s other model endpoint');
      console.log('PASS '+profile+' selected in Android settings; '+user+' delivered send_request to Chief '+matches[0].id+'; original question has one notification '+rows[delivered].id);
    }
    if (process.env.REDUCTION_TEST_OLD_LIBRARY) {
      await restartDesktop(process.env.REDUCTION_TEST_OLD_LIBRARY);
      const before = calls.length;
      await select('codex-astra');
      await send('旧版电脑兼容检查');
      const error=await until('older desktop Codex compatibility response',()=>phone('window.fixtureError'));
      if(user!=='reduction-sync' && process.env.REDUCTION_TEST_LEGACY_SSH_CODEX==='1'){
        // The compatibility build retains the full account's old inference route only for an authorized older host.
        assert.match(error,/404|unbound fixture host/);
        assert.equal(await directCommands(),1);
      }else{
        assert.equal(await directCommands(),0);
      }
      assert.equal(calls.length,before);
      await select('dot-astra');await send('旧版电脑兼容检查');
      await until('older desktop GPT-Dot reply',async()=>(await phoneState()).some(r=>r.content==='旧版 Dot 可用'));
      for(const goal of goals)assert.equal(historyCount(await phoneState(),goal),1);
    }
    await restartDesktop();
    assert.equal((await post('phone-assistant-settings',{action:'revoke'})).paired,false);
    const directBeforeRevoke=await directCommands();
    for(const profile of profiles){
      const count=calls.length;await select(profile);await send('撤权测试 '+profile);
      assert.match(await until('revoked mobile role rejected',()=>phone('window.fixtureError')),/授权|获准|配对/);
      assert.equal(calls.length,count);assert.equal(await directCommands(),directBeforeRevoke);
    }
    assert.equal((await post('list',{project})).length,2);if(failure)throw failure;
    console.log('PASS both providers used scoped control; revocation stopped model use for '+user);
  }
  return {verify,async close(){for(const release of work.values())release();server.closeAllConnections();await new Promise(r=>server.close(r));}};
}
