import { fixtureCards } from '../../support/card-write-fixture.cjs';
import assert from 'node:assert/strict';
import http from 'node:http';
import fs from 'node:fs/promises';
import path from 'node:path';
import {randomUUID} from 'node:crypto';
import {execFileSync} from 'node:child_process';
import submitReply from '../../support/model/submit-reply-packet.cjs';

// Uses the already isolated Android profile and its normal settings and chat bridges.
// The synthetic account is changed to sync-only before testing both model routes.
export async function checkModelRoute(phone, adb, until, mention) {
  let healthy=false;
  let calls=0;
  const declaredTools=[];
  let systemText;
  const responses=[];
  const consultations=[];
  const delegatedGoal='今天下午的深度学习在哪个教室？';
  const classroom='下午第 5–6 节，深度学习在 13 号楼 303 教室。';
  let dispatchCalls=0, followupRounds=0, finishWork;
  const dispatchReply='课表问题已交给 personal。';
  const releaseStaff=new Promise(resolve=>{finishWork=resolve;});
  const completedNodes=[];
  const server=http.createServer(async(req,res)=>{
    if(req.url!=='/v1/chat/completions' || req.method!=='POST'){res.writeHead(404).end();return;}
    const parts=[];
    for await(const part of req)parts.push(part);
    const body=JSON.parse(Buffer.concat(parts).toString('utf8'));
    declaredTools.push((body.tools || []).map(tool=>tool.function.name));
    systemText=body.messages[0].content;
    calls++;
    responses.push({at:new Date().toISOString(),host:'127.0.0.1',status:healthy?200:401});
    if(!healthy){
      res.writeHead(401,{'Content-Type':'application/json'}).end(JSON.stringify({error:{message:'fixture-private-detail'}}));
      return;
    }
    let reply='fixture-model-online';
    let localTurn=false;
    const latestUser=body.messages.findLast(message=>message.role==='user')?.content;
    const assistantTools=['send_request','read_result','read_card','submit_reply'];
    const requestTool=(name,args)=>{
      const call={index:0,id:'call_phone_'+calls,type:'function',function:{name,
        arguments:JSON.stringify(args)}};
      res.writeHead(200,{'Content-Type':'text/event-stream'}).end('data: '+JSON.stringify({choices:[{delta:{tool_calls:[call]},finish_reason:'tool_calls'}]})+'\n\ndata: [DONE]\n\n');
    };
    const tools=(body.tools || []).map(tool=>tool.function.name);
    if(body.model==='fixture-desktop-orchestrator'){
      const input=JSON.parse(latestUser);
      if(tools.includes('submit_report')){
        assert.equal(input.recipient,'assistant');
        completedNodes.push('report');
        return requestTool('submit_report',{summary:classroom,report:'已核对测试课表。'+classroom});
      }
      assert(tools.includes('submit_plan'));
      completedNodes.push('plan');
      return requestTool('submit_plan',{nodes:[
        {title:'读取课表',task:'定位测试课程',deliverables:[{kind:'text',subject:'课程记录'}]},
        {title:'核对教室',task:'核对摘要',deps:[1],deliverables:[{kind:'text',subject:'教室核对'}]}
      ]});
    }else if(body.model==='fixture-desktop-worker'){
      const input=JSON.parse(latestUser);
      assert.equal(input.role,'worker');
      completedNodes.push('work');
      await releaseStaff;
      reply=classroom;
    }else if(latestUser===delegatedGoal){
      assert.deepEqual(tools,assistantTools);
      const fields=body.tools[0].function.parameters.properties;
      for(const project of [mention.project,'personal'])assert(fields.chief.description.includes(project));
      if(body.messages.at(-1).role!=='tool'){
        dispatchCalls++;
        return requestTool('send_request',{chief:'personal',message:delegatedGoal,brief:delegatedGoal});
      }
      followupRounds++;
      localTurn=true;
      reply=dispatchReply;
    }else if(body.messages[0].content.includes('简短总结 Chief 已交付的结果')){
      assert.deepEqual(tools,[]);
      const delivery=JSON.parse(latestUser);
      assert.equal(delivery.用户需求,delegatedGoal);
      assert(delivery.Chief回复.includes(classroom));
      reply=classroom;
    }else if(mention && body.model==='fixture-model' && latestUser?.startsWith('{') && JSON.parse(latestUser).workspace===mention.project && typeof JSON.parse(latestUser).question==='string'){
      consultations.push(body);
      reply=consultations.length===2?'需要哪份样本？':'工作区答复 '+consultations.length;
    }else{
      localTurn=true;
    }
    if(localTurn){
      res.writeHead(200,{'Content-Type':'text/event-stream'}).end(submitReply.frame(randomUUID(),reply,reply));
    }else{
      const stream=JSON.stringify({choices:[{delta:{content:reply},finish_reason:'stop'}]});
      res.writeHead(200,{'Content-Type':'text/event-stream'}).end('data: '+stream+'\n\ndata: [DONE]\n\n');
    }
  });
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
  const port=server.address().port;
  try {
    adb('reverse','tcp:'+port,'tcp:'+port);
    const pairedUser=await phone('JSON.parse(Android.loadSettings()).pcUser');
    const configure=async(plugin,user='reduction-sync')=>{
      const model={baseUrl:'http://127.0.0.1:'+port+'/v1',model:'fixture-model',key:''};
      const saved=await phone('(()=>{const s=JSON.parse(Android.loadSettings());s.autoSpeak=false;s.roleModels.assistant.plugin='+
        JSON.stringify(plugin)+';s.pcUser='+JSON.stringify(user)+';s.opencodeEnabled=false;s.agentDirectories=[];s.roleModels.assistant.deepseek='+JSON.stringify(model)+
        ';s.roleModels.orchestrator.plugin="deepseek";s.roleModels.orchestrator.deepseek='+JSON.stringify(model)+
        ';return Android.saveSettings(JSON.stringify(s))})()');
      assert(saved);
    };
    const observeReplies=()=>phone(`(()=>{
      const events=window.Native;
      window.Native={...events,
        onChatError(id,message){window.fixtureReply={error:message};events.onChatError(id,message);},
        onChatDone(id,message){window.fixtureReply={reply:message};events.onChatDone(id,message);}
      };
    })()`);
    await observeReplies();
    const send=async(message='fixture connectivity check')=>{
      assert(await phone('(()=>{window.fixtureReply=null;return Android.submitText('+JSON.stringify(message)+')})()'));
      return until('model reply or error',()=>phone('window.fixtureReply'),35);
    };
    await configure('dot-astra');
    const denied=await send();
    assert.match(denied.error,/配对|授权/);
    assert.equal(calls,0);

    await configure('deepseek');
    const unauthorized=await send();
    assert.match(unauthorized.error,/127\.0\.0\.1.*HTTP 401/);
    assert(!unauthorized.error.includes('fixture-private-detail'));
    assert.equal(calls,1);
    healthy=true;
    assert.equal((await send()).reply,'fixture-model-online');
    assert.equal(calls,2);
    assert.deepEqual(declaredTools,[['submit_reply'],['submit_reply']]);
    await configure('deepseek',pairedUser);
    if(mention){
      await phone('Android.pcConnect()');
      await until('paired SSH session active',()=>phone('Android.pcConnected()'));
      const assistantAccess=async args=>{
        const response=await fetch(mention.host+'/chief/phone-assistant-settings',{method:'POST',
          headers:{'X-Reduction':'1','Content-Type':'application/json'},body:JSON.stringify(args)});
        assert.equal(response.status,200);
        return response.json();
      };
      const peer=await until('existing library peer identified on desktop',async()=>(await assistantAccess({action:'status'})).peer);
      assert.equal((await assistantAccess({action:'grant',peer})).paired,true);
      await phone(`(()=>{const sheet=document.getElementById('settingsSheet');if(!sheet.getClientRects().length)document.getElementById('settingsBtn').click();})()`);
      await until('visible Android plugins settings tab',()=>phone(`(()=>{
        const tab=document.getElementById('settings-page-tab-1');
        if(!tab?.getClientRects().length || tab.textContent.trim()!=='插件')return false;
        tab.click();return tab.getAttribute('aria-selected')==='true';
      })()`));
      const catalog=await until('phone tool catalog rendered from the APK',()=>phone(`(()=>{
        const panel=document.getElementById('settings-page-1');
        panel.querySelector('input[value="tools"]').click();
        const rows=[...panel.querySelectorAll('[data-tool-plugin]')].filter(el=>el.getClientRects().length);
        if(rows.length<4)return false;
        const note=panel.querySelector('[data-phone-plugins]');
        return {entries:Object.fromEntries(rows.map(el=>[el.dataset.toolPlugin,el.querySelector('h3').textContent.trim()])),
          guidance:note?.getClientRects().length?note.textContent.trim():'',
          switches:panel.querySelectorAll('[role="switch"]').length,
          credentials:[...panel.querySelectorAll('input[type="password"]')].filter(el=>el.getClientRects().length).length};
      })()`));
      for(const [id,title] of Object.entries({zhihu:'知乎',arxiv:'arXiv',github:'GitHub',alphaxiv:'alphaXiv'}))
        assert.equal(catalog.entries[id],title);
      assert.match(catalog.guidance,/配对电脑.*管理/);
      assert.equal(catalog.switches,0);assert.equal(catalog.credentials,0);
      await phone('document.getElementById("closeSettings").click()');
      console.log('PASS Android settings displayed 知乎, arXiv, GitHub, alphaXiv and desktop-management guidance, without local switches or credentials');
      await mention.seedOrder(phone);
      const name='提示词/工作流/assistant';
      const doc='<!doctype html><html><body><pre data-workflow-prompt="1">synced-user-prompt {{place}}</pre></body></html>';
      assert(await fixtureCards((method,args) => mention.desktop(method,args)).put(name, '', doc));
      await phone('Android.pcConnect()');
      await until('edited prompt synced to the paired phone',()=>phone('Android.readCard('+JSON.stringify(name)+').includes("synced-user-prompt")'),120);
    }
    assert.equal((await send()).reply,'fixture-model-online');
    if(mention){assert(systemText.includes('synced-user-prompt 安卓手机'));console.log('PASS paired Android used desktop-edited prompt CARD text in its next model request');}
    assert.deepEqual(declaredTools,[['submit_reply'],['submit_reply'],['send_request','read_result','read_card','submit_reply']]);
    if(mention){
      const {host,project,lab,desktop,sshRelay,dotRequests}=mention;
      await mention.changeRoute();
      for (const family of ['astra', 'sol']) {
        await configure('dot-' + family, pairedUser);
        assert.deepEqual(await send(), {reply:'relayed gpt-6.2-' + family + '-dot'});
      }
      assert.deepEqual(dotRequests, ['gpt-6.2-astra-dot', 'gpt-6.2-sol-dot']);
      await configure('deepseek', pairedUser);
      console.log('PASS paired Android received both simulated GPT-Dot replies through the desktop Responses relay');
      const desktopSettings=JSON.parse(await desktop('loadSettings',[]));
      const personalRoot=path.join(lab,'personal');
      await fs.mkdir(personalRoot);
      desktopSettings.agentDirectories.push({projectId:'personal',path:personalRoot,writable:false});
      const endpoint='http://127.0.0.1:'+port+'/v1';
      for(const [role,model] of [['orchestrator','fixture-desktop-orchestrator'],['worker','fixture-desktop-worker']]){
        desktopSettings.roleModels[role].plugin='deepseek';
        desktopSettings.roleModels[role].deepseek={baseUrl:endpoint,model,key:''};
      }
      assert(await desktop('saveSettings',[JSON.stringify(desktopSettings)]));
      async function post(route,body){
        const response=await fetch(host+route,{method:'POST',headers:{'X-Reduction':'1','Content-Type':'application/json'},body:JSON.stringify(body)});
        assert(response.ok);return response.json();
      }
      const tickets=async()=>{
        const response=await fetch(host+'/chief/list',{method:'POST',headers:{'X-Reduction':'1','Content-Type':'application/json'},body:JSON.stringify({project})});
        assert(response.ok);return (await response.json()).map(t=>t.id).sort();
      };
      await phone('window.fixtureReply=null');
      assert(await phone('Android.submitText('+JSON.stringify(delegatedGoal)+')'));
      await until('computer Staff started',()=>completedNodes.includes('work'));
      await until('named dispatch receipt on phone',()=>phone('JSON.parse(Android.loadHistory()).some(m=>m.role==="assistant" && m.content==='+
        JSON.stringify(dispatchReply)+')'));
      assert.equal((await send()).reply,'fixture-model-online');
      const deliveryCount=()=>phone('JSON.parse(Android.loadHistory()).filter(m=>m.role==="assistant" && m.content==='+JSON.stringify(classroom)+').length');
      sshRelay.disconnect();
      await until('live SSH socket disconnected',()=>phone('Android.pcConnected()===false'),35);
      finishWork();
      await until('desktop Chief and Staff completed the mobile handoff',async()=>{
        const rows=await post('/chief/list',{project:'personal'});
        const match=rows.filter(row=>row.goal===delegatedGoal);
        assert(match.length<=1);
        return match.length===1 && match[0].status==='done';
      },60);
      assert.deepEqual(completedNodes,['plan','work','work','report']);
      await until('desktop can continue the phone conversation while the phone is offline',async()=>{
        const rows=JSON.parse(await desktop('loadHistory',[]));
        return rows.filter(row=>(/^(?:chief|workspace)-result-/.test(row.id||'')) && row.content===classroom).length===1;
      });
      assert.equal(await deliveryCount(),0);
      // Block only the phone ACK at its commit boundary in this disposable desktop.
      // Other encrypted calls (including tool discovery and listing notifications)
      // can run in any order during reconnect.
      const ticketDb=path.join(lab,'data','workspace-chiefs','tickets.sqlite3');
      const fixtureSql=sql=>execFileSync('python3',['-c',
        'import sqlite3,sys; db=sqlite3.connect(sys.argv[1]); db.execute(sys.argv[2]); db.commit(); db.close()',ticketDb,sql]);
      fixtureSql(`CREATE TRIGGER fixture_hold_phone_ack BEFORE UPDATE OF acknowledged ON chief_notification_delivery
        WHEN NEW.acknowledged=1 AND EXISTS (SELECT 1 FROM chief_notification_subscription WHERE id=NEW.subscription AND source LIKE 'phone/%')
        BEGIN SELECT RAISE(ABORT,'fixture: offline phone acknowledgement'); END`);
      sshRelay.resume();
      await until('SSH reconnected without opening settings',()=>phone('Android.pcConnected()'),60);
      await until('original conversation saved before ACK',async()=>await deliveryCount()===1,130);
      phone=await mention.restartPhone();
      await observeReplies();
      await fs.writeFile(path.join(lab,'lose-committed-ack-once'),'');
      fixtureSql('DROP TRIGGER fixture_hold_phone_ack');
      await until('retried notification acknowledged',()=>fs.stat(path.join(lab,'delivery-acknowledged')),130);
      assert.equal(await deliveryCount(),1);
      await fs.stat(path.join(lab,'committed-ack-reply-lost'));
      assert.equal(dispatchCalls,1);
      assert.equal(followupRounds,1,'one hand-over must buy exactly one extra Assistant round');
      console.log('PASS one phone classroom question dispatched once, released chat, took zero Assistant polling rounds and received one answer across disconnection, restart and ACK retry');
      const before=await tickets();
      async function click(selector,condition='true'){
        return until('Android visible control '+selector,()=>phone('(()=>{const node=[...document.querySelectorAll('+JSON.stringify(selector)+')].find(el=>el.getClientRects().length && ('+condition+'));if(!node || node.disabled)return false;node.click();return true;})()'));
      }
      async function type(value){
        await phone('(()=>{const box=document.querySelector("#textInput");box.value='+JSON.stringify(value)+';box.dispatchEvent(new Event("input",{bubbles:true}));})()');
      }
      async function sendDraft(){
        await phone('window.fixtureReply=null');
        await click('#sendBtn');
        return until('addressed Chief reply',()=>phone('window.fixtureReply'),35);
      }
      async function openTasksComposer() {
        await click('#openTasks');
        await until('paired Android opened the Chief workspace',()=>phone(`(()=>{
          const project=${JSON.stringify(project)};
          const crumb=document.querySelector('#runRows[data-screen="tasks"] button[aria-current="page"]');
          if(crumb?.textContent===project)return true;
          const entry=[...document.querySelectorAll('#runRows [data-workspace]')]
            .find(row=>row.dataset.workspace===project && row.getClientRects().length);
          entry?.click();return false;
        })()`));
        await click('#runRows button','el.textContent==='+JSON.stringify('@'+project));
      }
      await openTasksComposer();
      assert.equal(await phone('document.querySelector("#textInput").value'),'@'+project+' ');
      await type('@'+project+' 测试工单资料');assert.equal((await sendDraft()).reply,'工作区答复 1');
      await type('@des');await click('#workspaceMentions [role=option]','el.textContent==='+JSON.stringify('@'+project));
      await fs.writeFile(path.join(lab,'lose-question-ack'),'');
      await type('@'+project+' 上次说了什么');assert.equal((await sendDraft()).reply,'需要哪份样本？');
      assert.equal(consultations.length,2);
      for(const body of consultations){
        assert.deepEqual(body.tools || [],[]);
        assert(!JSON.stringify(body.messages).includes('fixture connectivity check'));
        const data=JSON.parse(body.messages.at(-1).content);
        assert.equal(data.workspace,project);
        assert(data.reports.some(r=>r.title==='测试工单资料'));
      }
      assert(JSON.parse(consultations[0].messages.at(-1).content).reports.some(r=>r.excerpt?.includes('首段说明')));
      assert(consultations[1].messages.some(m=>m.role==='assistant' && m.content==='工作区答复 1'));
      const questions=()=>post('/chief/questions',{});
      const question=await until('phone-originated Chief question in the desktop inbox',async()=>{
        const matching=(await questions()).filter(q=>q.text==='需要哪份样本？');
        assert(matching.length<=1);return matching[0];
      });
      assert.equal(question.subject,'mention');assert.equal(question.project,project);
      const plain=await fetch(host+'/control/exchange',{method:'POST',headers:{'X-Reduction':'1','Content-Type':'application/json'},body:JSON.stringify({operation:'register-question'})});
      assert.equal(plain.status,403);
      await until('test relay dropped an encrypted reply after the host saved the question',()=>fs.stat(path.join(lab,'question-reply-lost')));
      phone=await mention.restartPhone();
      await fs.unlink(path.join(lab,'lose-question-ack'));
      await observeReplies();
      await phone('Android.pcConnect()');
      await until('phone retired the durable pending question after restart',async()=>{
        const pending=adb('shell','run-as','com.mindtravel.deepseekassistant.debug','find','files/workspace-questions','-type','f');
        return pending.trim()==='' && (await questions()).filter(q=>q.version===question.version).length===1;
      });
      await openTasksComposer();
      const count=calls;await type('@unbound-project 查询进度');
      assert.match((await sendDraft()).error,/未绑定/);assert.equal(calls,count);
      const cfg=JSON.parse(await desktop('loadSettings',[]));
      cfg.roleModels.orchestrator.plugin='deepseek';cfg.roleModels.orchestrator.deepseek={baseUrl:'http://127.0.0.1:'+port+'/v1',model:'fixture-model',key:''};
      assert(await desktop('saveSettings',[JSON.stringify(cfg)]));
      await click('#openTasks');
      await click('#userQuestionButton');
      await phone('(()=>{const select=document.querySelector("#userQuestionPopover .question-select");select.value='+
        JSON.stringify(JSON.stringify([question.project,question.order,question.version]))+
        ';select.dispatchEvent(new Event("change",{bubbles:true}));})()');
      await phone('(()=>{const input=document.querySelector("#userQuestionPopover textarea");input.value="使用样本甲";input.dispatchEvent(new Event("input",{bubbles:true}));})()');
      await click('#userQuestionPopover[open] button','el.textContent==="回复主管"');
      await until('scoped reply delivered to Chief',()=>consultations.length===3);
      const responseToChief=JSON.parse(consultations[2].messages.at(-1).content);
      assert.equal(responseToChief.workspace,project);assert(responseToChief.question.includes('使用样本甲'));
      assert.deepEqual(consultations[2].tools || [],[]);
      await until('answered question cleared',async()=>!(await questions()).some(q=>q.version===question.version));
      const duplicate=await phone('new Promise(resolve=>{const id=crypto.randomUUID();const listener=e=>{if(e.detail.id===id){window.removeEventListener("reduction-task-read",listener);resolve(JSON.parse(e.detail.payload));}}; window.addEventListener("reduction-task-read",listener); Android.taskRead(id,"answer",'+JSON.stringify(JSON.stringify({project,order:question.order,version:question.version,decision:'input',note:'使用样本甲'}))+');})');
      assert(duplicate.value.ok);assert.equal(consultations.length,3);
      await post('/chief/phone-assistant-settings',{action:'revoke'});
      assert.equal((await send()).reply,'fixture-model-online');
      assert.deepEqual(declaredTools.at(-1),[]);
      assert.equal(await deliveryCount(),1);
      console.log('PASS control authorization survived a relay route change and revocation removed the tools');
      assert.deepEqual(await tickets(),before);
      console.log('PASS phone Chief question survived a lost acknowledgement, appeared once on both devices and returned to the named Chief without dispatch');
      console.log('PASS Android workspace @ entry and composer picker, scoped report excerpt, same-workspace follow-up without Assistant chat history, no tools or new tickets, unbound project rejected before model access');
    }
    for(const event of responses)console.log('Model response',event.at,event.host,'HTTP',event.status);
    console.log('PASS Android used ordinary chat before phone Assistant pairing and the three workspace tools after pairing');
    console.log('PASS sync-only Dot diagnosis, direct model HTTP 401 redaction, successful streamed reply after recovery');
  } finally {
    finishWork();
    try {adb('reverse','--remove','tcp:'+port);} finally {server.closeAllConnections();await new Promise(resolve=>server.close(resolve));}
  }
}
