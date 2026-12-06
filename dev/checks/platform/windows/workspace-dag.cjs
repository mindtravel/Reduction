const savedApi = require('../../support/desktop/saved-api-fixture.cjs');
const { postCards } = require('../../support/card-write-fixture.cjs');
const {seedMemos} = require('../../support/desktop/personal-fixture.cjs');
const {saveSettings} = require('../../support/desktop/settings-fixture.cjs');
// Run against the built desktop distribution with: node dev/checks/platform/windows/workspace-dag.cjs
const assert = require('node:assert/strict');
const fs = require('node:fs');
const http = require('node:http');
const os = require('node:os');
const path = require('node:path');
const {randomUUID, createHash} = require('node:crypto');
const {spawn} = require('node:child_process');
const {once} = require('node:events');

async function main() {
  const temp = fs.mkdtempSync(path.join(os.tmpdir(), 'reduction-chief-test-'));
  const repo = path.resolve(__dirname, '../../../..');
  const roots = Object.fromEntries(['alpha', 'beta'].map(id => {
    const root = path.join(temp, id); fs.mkdirSync(root);
    fs.writeFileSync(path.join(root, 'sample.md'), id + ' marker');
    return [id, root];
  }));
  const roleConfig = path.join(temp,'config','workflow');
  fs.mkdirSync(roleConfig,{recursive:true});
  fs.writeFileSync(path.join(roleConfig,'workspaces.json'),JSON.stringify({beta:{profile:'personal',card:['read','deliver','export','edit']}}));
  const promptMarkers=Object.fromEntries(['assistant','consult','question-wording','plan','work','report']
    .map(stage=>[stage,`role-prompt-fixture:${stage}:end`]));
  const configuredPrompts = {};
  const promptSources=JSON.parse(fs.readFileSync(path.join(repo,'plugin/skill/prompt-pack.json'),'utf8')).workflowPrompts;
  fs.mkdirSync(path.join(roleConfig,'prompts'));
  for(const [stage,marker] of Object.entries(promptMarkers)){
    const source=fs.readFileSync(path.join(repo,promptSources.find(entry=>entry.name===stage).source),'utf8');
    configuredPrompts[stage] = source.trimEnd()+'\n'+marker;
    fs.writeFileSync(path.join(roleConfig,'prompts',stage+'.txt'),configuredPrompts[stage]+'\n');
  }
  const routes={
    assistant:{model:'assistant-test',key:'assistant-fixture-key',path:'/v1'},
    chief:{model:'chief-test',key:'chief-fixture-key',path:'/v1'},
    staff:{model:'staff-test',key:'staff-fixture-key',path:'/v1'}
  };
  const assistantPromptVersion='fixed assistant prompt version';
  const otherPromptVersion='different archived prompt version';
  let changedChiefRequests;
  function checkRoute(req,body,role,stage){
    const expected=routes[role];
    assert.equal(body.model,expected.model,stage);
    assert.equal(req.url,expected.path+'/chat/completions',stage);
    assert.equal(req.headers.authorization,'Bearer '+expected.key,stage);
    const system=body.messages[0].content;
    assert(system.includes(promptMarkers[stage]),stage);
    for(const [other,marker] of Object.entries(promptMarkers))if(other!==stage)assert(!system.includes(marker),stage);
    if (['consult','report','question-wording'].includes(stage)) {
      assert.equal(system, configuredPrompts[stage], stage);
    }
    if(stage==='assistant'){
      assert(system.includes(assistantPromptVersion));
      assert(!system.includes(otherPromptVersion));
    }
    changedChiefRequests?.push(stage);
  }
  const selectedMemo={id:1,uid:randomUUID(),text:'fixture appointment',due:'2027-02-04',part:'AFTERNOON',done:false,createdAt:1};
  const otherMemo={...selectedMemo,id:2,uid:randomUUID(),text:'other-memo-private'};
  let interruptMaterial=true, materialWaiting=false;
  const events = [];
  const duplicateHandoffCalls = [];
  const receivedReview=new Set();
  let hold = true, failure, delegated, deliveredHref;
  const dispatchPrompt='交办 alpha 查阅 sample.md';
  const instantDispatchPrompt='再次交办 alpha，沿用 sample.md';
  const dispatchReceipt='已交给 alpha、beta。';
  const alphaResult='甲工作区已经核对样本。';
  const betaResult='乙工作区已经核对样本。';
  const dispatchGoal='delegate from chat · 只读核对 sample.md，给出可复核的交付';
  const assistantTools=['send_request','read_result','read_card'];
  let commonStaffTools=[];
  let researchAndPersonalToolsEnabled=true;
  function configureStaffExpectations(settings) {
    commonStaffTools=[
      ...(settings.webSearchEnabled?(settings.apiKey?['web_search','github_repository']:['github_repository']):[]),
      ...(settings.calculatorEnabled?['calculator']:[]),
    ];
  }
  const staffToolsFor=workspace=>researchAndPersonalToolsEnabled?[
    ...commonStaffTools,
    ...(workspace==='beta'?['card']:[]),
    'arxiv_pdf','alphaxiv_discover',
    ...(workspace==='beta'?['organize_cards']:[]), 'shell','read',
  ]:[...commonStaffTools, 'shell','read'];
  const boundaryGoals=['第一份资料准备好了吗？','第二份资料准备好了吗？'];
  const replyRef=(project,ticket)=>project+'/'+ticket+'//0';
  let dispatchRequests=0, instantDispatchRequests=0, releaseDelegatedReport, releaseAssistantReply;
  let releaseFirstRound;
  let interruptionRequests = 0;
  let cancelledModelRequests = 0, cancelledModelDisconnected = false;
  let dotRequests = 0;
  let roleProbe;
  let sourceReport, integratedTicket;
  const assistantQuestion='你希望使用哪份测试资料？';
  const userAnswer='使用样本甲。\n不需要调整顺序。';
  const privateAnswer=`助手的问题：${assistantQuestion}\n用户答复：${userAnswer}\n请按这次答复继续对话。`;
  let assistantAnswerRequests=0;
  function chiefTools(stage, input) {
    return ['submit_'+stage,...(input.readState?['read_material']:[])];
  }
  function chiefOutput(stage, text) {
    assert(['plan','report'].includes(stage));
    let fields;
    try { fields=JSON.parse(text); } catch (_) { fields={report:text}; }
    if (fields._read) {
      const {_read,...options}=fields;
      return {name:'read_material',arguments:JSON.stringify({ref:_read,...options})};
    }
    return {name:'submit_'+stage,arguments:JSON.stringify(fields)};
  }
  function streamChoice(res, content, output) {
    const delta=output ? {tool_calls:[{index:0,id:'fixture-output',type:'function',function:output}]} : {content};
    res.writeHead(200,{'Content-Type':'text/event-stream'});
    res.end('data: '+JSON.stringify({choices:[{index:0,delta,finish_reason:output?'tool_calls':'stop'}]})+'\n\ndata: [DONE]\n\n');
  }
  const api = http.createServer(async (req,res) => {
    try {
      req.setEncoding('utf8');
      let raw=''; for await (const part of req) raw+=part;
      const body=JSON.parse(raw);
      const dot=req.url==='/v1/responses';
      const lastUserIndex=dot?body.input.findLastIndex(m=>m.role==='user'):body.messages.findLastIndex(m=>m.role==='user');
      // Tool outputs already returned in this same Assistant turn. A hand-over therefore gets one more round.
      const toolTurns=dot
        ?body.input.slice(lastUserIndex+1).filter(m=>m.type==='function_call_output')
        :body.messages.slice(lastUserIndex+1).filter(m=>m.role==='tool');
      const system=dot?body.input.find(m=>m.role==='system')?.content[0]?.text:body.messages[0].content;
      const input=dot?body.input.findLast(m=>m.role==='user')?.content[0].text:body.messages.findLast(m=>m.role==='user')?.content;
      if (system?.includes('简短总结 Chief 已交付的结果')) {
        assert(!body.tools);
        const content=JSON.parse(input).Chief回复;
        if (dot) {
          res.writeHead(200,{'Content-Type':'text/event-stream'});
          res.end('data: '+JSON.stringify({type:'response.completed',response:{output:[
            {type:'message',content:[{type:'output_text',text:content}]}
          ]}})+'\n\n');
        } else streamChoice(res,content);
        return;
      }
      if(roleProbe){
        const stage=['assistant','plan','work','report'].find(name=>system?.includes(promptMarkers[name]));
        if(stage && (stage==='assistant'?input===roleProbe.goal:JSON.parse(input).goal===roleProbe.goal)){
          const role=stage==='assistant'?'assistant':'chief';
          const {model,plugin}=roleProbe[role];
          assert.equal(body.model,model,role);
          assert.equal(dot,plugin.startsWith('dot-'),role);
          assert.equal(req.headers.authorization,dot?undefined:'Bearer fixture-'+role,role);
          if(!dot)assert.equal(req.url,'/'+role+'/v1/chat/completions');
          if(stage==='assistant' && toolTurns.length){
            // The hand-over is followed by exactly one model round; this replay writes its own reply.
            roleProbe.followups=(roleProbe.followups||0)+1;
            const content='role fixture delivered';
            if(dot){
              res.writeHead(200,{'Content-Type':'text/event-stream'});
              res.end('data: '+JSON.stringify({type:'response.completed',response:{output:[{type:'message',content:[{type:'output_text',text:content}]}]}})+'\n\n');
            }else streamChoice(res,content);
            return;
          }
          const names=(body.tools || []).map(t=>dot?t.name:t.function.name);
          assert.deepEqual(names,stage==='assistant'?assistantTools:stage==='work'?staffToolsFor('beta'):chiefTools(stage,JSON.parse(input)),stage);
          roleProbe.seen.push(stage);
          const task={chief:'beta',message:roleProbe.goal,brief:roleProbe.goal};
          const plan={nodes:[{title:'Inspect',task:'Inspect the sample',deliverables:[{kind:'text',subject:'Sample inspection'}]}]};
          const content=stage==='plan'?JSON.stringify(plan):stage==='work'?'staff fixture output':'role fixture delivered';
          const output=stage==='assistant'?{name:'send_request',arguments:JSON.stringify(task)}
            :stage==='work'?null:chiefOutput(stage,content);
          if(dot){
            res.writeHead(200,{'Content-Type':'text/event-stream'});
            const item=output
              ?{type:'function_call',call_id:'probe-call',...output}
              :{type:'message',content:[{type:'output_text',text:content}]};
            res.end('data: '+JSON.stringify({type:'response.completed',response:{output:[item]}})+'\n\n');
          }else{
            streamChoice(res,content,output);
          }
          return;
        }
      }
      if(body.messages?.[0]?.content.includes(promptMarkers.consult)){
        checkRoute(req,body,'chief','consult');
        assert.equal(body.tools?.length || 0,0);
        const briefing=JSON.parse(body.messages.at(-1).content);
        assert.equal(briefing.workspace,'alpha');
        assert(briefing.reports.some(r=>r.title==='Scoped delivery'));
        assert(!JSON.stringify(briefing).includes('private B'));
        if(briefing.question==='再问一次')assert(body.messages.some(m=>m.role==='assistant' && m.content==='Chief scoped reply'));
        res.writeHead(200,{'Content-Type':'text/event-stream'});
        const reply=briefing.question==='更换 Chief 模型后还有记录吗？'?'已用新的 Chief 模型答复':briefing.question==='请我选择'?'要采用哪份验收资料？':briefing.question.includes('用户答复：资料乙')?'已收到资料乙':'Chief scoped reply';
        res.end('data: '+JSON.stringify({choices:[{index:0,delta:{content:reply},finish_reason:'stop'}]})+'\n\ndata: [DONE]\n\n');return;
      }
      if(req.url==='/v1/responses'){
        assert.equal(body.model,'gpt-6.2-astra-dot');
        assert.deepEqual(body.tools.map(t=>t.name),assistantTools);
        const system=body.input.find(m=>m.role==='system').content[0].text;
        assert(system.includes(promptMarkers.assistant) && system.includes(assistantPromptVersion) && !system.includes(otherPromptVersion));
        res.writeHead(200,{'Content-Type':'text/event-stream'});
        if (++dotRequests === 1) {
          res.end('data: ' + JSON.stringify({type:'error',message:'Upstream WebSocket closed'}) + '\n\n');
          return;
        }
        res.end('data: '+JSON.stringify({type:'response.completed',response:{output:[{type:'message',content:[{type:'output_text',text:'dot-chat-reply'}]}]}})+'\n\n');return;
      }
      if(body.tools?.some(t=>t.function.name==='send_request')){
        checkRoute(req,body,'assistant','assistant');
        assert.deepEqual(body.tools.map(t=>t.function.name),assistantTools);
        const lastUser=body.messages.findLastIndex(m=>m.role==='user');
        const turns=body.messages.slice(lastUser+1).filter(m=>m.role==='tool');
        const ask=(name,args,index=0)=>({index,id:'call_'+turns.length+'_'+index,type:'function',function:{name,arguments:JSON.stringify(args)}});
        const send=(chief,message,index)=>ask('send_request',{chief,message,brief:message},index);
        const read=reply_ref=>ask('read_result',{reply_ref});
        let delta;
        const latestUser=body.messages[lastUser]?.content;
        if(latestUser==='Collect the delivered card'){
          if(!turns.length)delta={tool_calls:[read(replyRef('beta',integratedTicket))]};
          else {
            const href=deliveredHref;
            if(turns.length===1){
              const receipt=JSON.parse(turns[0].content);
              assert.deepEqual(receipt.cards,[href]);
              delta={tool_calls:[ask('read_card',{card_ref:href})]};
            }else{
              assert(turns[1].content.includes('later user edit'));
              delta={content:'[Open card]('+href+')'};
            }
          }
        }else if(latestUser==='round boundary first'){
          assert.equal(++interruptionRequests,1,'super started another model round before yielding');
          await new Promise(resolve => { releaseFirstRound = resolve; });
          delta={tool_calls:boundaryGoals.map((goal,index)=>send('alpha',goal,index))};
        }else if(latestUser==='round boundary second'){
          const list=await post('/chief/list',{project:'alpha'});
          for(const goal of boundaryGoals)assert.equal(list.filter(row=>row.goal===goal).length,1);
          delta={content:'second turn received'};
        }else if(latestUser==='Resume receipt fixture'){
          if(!turns.length)delta={tool_calls:[read(replyRef('alpha',delegated))]};
          else{
            const receipt=JSON.parse(turns[0].content);
            assert.equal(receipt.status,'done');
            assert(receipt.result.includes('alpha delivery'));
            delta={content:'已有交付可读'};
          }
        }else if(latestUser==='role routing after Chief change'){
          if(!turns.length)delta={tool_calls:[send('alpha','Independent role routing after Chief change')]};
          else delta={content:'已交给 alpha。'};
        }else if(latestUser==='question fixture'){
          assert.equal(turns.length,0);
          delta={content:assistantQuestion};
        }else if(latestUser.includes('用户答复：仅保存这份样本')){
          assert(latestUser.includes('要保存这份样本吗？'));
          assert(!latestUser.includes('开放卡库写入权限'));
          delta={content:'已收到本次选择'};
        }else if(latestUser.includes(`用户答复：${userAnswer}`)){
          assert.equal(latestUser,privateAnswer);
          assert.equal(++assistantAnswerRequests,1);
          delta={content:'已收到样本甲'};
        }else if(latestUser===dispatchPrompt){
          if(!turns.length){
            assert.equal(++dispatchRequests,1,'Assistant must make one hand-over request');
            delta={tool_calls:[send('alpha',dispatchGoal,0),send('alpha',dispatchGoal,1),send('beta','parallel delegation notification',2)]};
          }else{
            assert.equal(++dispatchRequests,2,'Assistant must make exactly one extra round after dispatch');
            delta={content:dispatchReceipt};
          }
        }else if(latestUser===instantDispatchPrompt){
          if(!turns.length){
            assert.equal(++instantDispatchRequests,1,'Assistant must make one hand-over request');
            delta={tool_calls:[send('alpha',dispatchGoal)]};
          }else{
            assert.equal(++instantDispatchRequests,2,'Assistant must make exactly one extra round after dispatch');
            delta={content:'已交给 alpha。'};
          }
        }else if(latestUser==='while Chief is working'){
          await new Promise(resolve=>{releaseAssistantReply=resolve;});
          delta={content:'Assistant can answer a new input'};
        }else if(latestUser==='Read existing status and refuse an undeclared tool'){
          if(turns.length===0){
            delta={tool_calls:[read(replyRef('alpha',delegated)),ask('calculator',{expression:'1+1'},1),
              ask('read_card',{card_ref:'Unmentioned private fixture'},2)]};
          }else{
            assert.equal(JSON.parse(turns[0].content).status,'done');
            assert(turns[1].content.includes('未知工具'));
            assert(turns[2].content.includes('请指定用户点名或 Chief 已交付的卡片'));
            delta={content:'Read-only status replied'};
          }
        }else if(latestUser.includes('Browser card fixture')){
          if(!turns.length)delta={tool_calls:[send('beta',latestUser)]};
          else delta={content:'已交给 beta。'};
        }else if(latestUser==='personal schema enabled' || latestUser==='personal schema disabled'){
          const fields=body.tools.map(t=>Object.keys(t.function.parameters.properties).sort());
          assert.deepEqual(fields,[researchAndPersonalToolsEnabled?['chief','message','use_reply']:['chief','message'],['reply_ref'],['card_ref']]);
          delta={content:'observed-'+latestUser};
        }else if(body.messages.some(m=>m.role==='user' && m.content==='read Chief briefing fixture')){
          const since=body.messages.slice(body.messages.findLastIndex(m=>m.role==='user' && m.content==='read Chief briefing fixture')+1).filter(m=>m.role==='tool');
          if(!since.length){delta={tool_calls:[read('alpha')]};}
          else if(since.length===1){
            const index=JSON.parse(since[0].content);const report=index.replies.find(x=>x.title==='Scoped delivery');
            assert(report);delta={tool_calls:[read(report.reply_ref)]};
          }else{
            const reply=JSON.parse(since.at(-1).content);
            if(reply.next)delta={tool_calls:[read(reply.next)]};
            else{
              assert(since.slice(1).map(turn=>JSON.parse(turn.content).result).join('').includes('one checked result'));
              delta={content:'briefing-received'};
            }
          }
        } else throw Error('Unexpected Assistant request: '+latestUser);
        res.writeHead(200,{'Content-Type':'text/event-stream'});
        res.end('data: '+JSON.stringify({choices:[{index:0,delta,finish_reason:delta.tool_calls?'tool_calls':'stop'}]})+'\n\ndata: [DONE]\n\n');return;
      }
      const data=JSON.parse(body.messages[1].content);
      if(Array.isArray(data.items)){
        checkRoute(req,body,'assistant','question-wording');
        assert.equal(body.tools,undefined);
        assert(data.items.length > 0);
        for(const item of data.items){
          assert(Number.isInteger(item.slot));
          assert(['input','review'].includes(item.kind));
          for (const key of ['title','requested','originalQuestion','source','latestNote']) assert.equal(typeof item[key], 'string', key);
          assert(Array.isArray(item.staffFindings));
        }
        const items=data.items.map(item=>item.title==='Consent wording fixture'?{slot:item.slot,question:'要保存这份样本吗？'}:item.kind==='review'?{slot:item.slot,reviewSubject:'样本核对'}:{slot:item.slot,skip:true});
        const content=JSON.stringify({items});
        res.writeHead(200,{'Content-Type':'text/event-stream'}).end('data: '+JSON.stringify({choices:[{delta:{content},finish_reason:'stop'}]})+'\n\ndata: [DONE]\n\n');
        return;
      }
      if(data.goal==='Edit cards fixture' && data.assignment==='first'){
        checkRoute(req,body,'staff','work');
        assert.deepEqual(body.tools.map(t=>t.function.name),staffToolsFor('beta'));
        const out=body.messages.filter(m=>m.role==='tool').map(m=>m.content);
        const source='Test cards/Original',target='Test cards/Moved';
        const sourceFile=data.files[0];
        assert.equal(sourceFile.sourceWorkspace,'alpha');
        assert.equal(sourceFile.sha256,sourceReport.revision);
        const marker=(sourceFile.text.preview || sourceFile.text).match(/alpha delivery/)[0];
        const content='<!doctype html><html><body><p>你好 · '+marker+'</p><p>'+'资料'.repeat(2100)+'</p></body></html>';
        let args;
        switch(out.length){
          case 0: args={do:{list:true,folder:'Test cards'}};break;
          case 1: assert.deepEqual(JSON.parse(out[0]),[]);args={card:source,do:{create:content}};break;
          case 2: assert.equal(JSON.parse(out[1]).status,'created');args={card:source};break;
          case 3: assert(JSON.parse(out[2]).source.includes(marker));args={card:source,do:{replace:content.replace('你好','已修改'),revision:JSON.parse(out[2]).revision}};break;
          case 4: assert.equal(out[3],'已保存');args={card:source,do:{action:'card.move',to:target,revision:JSON.parse(out[2]).lifecycleRevision}};break;
          case 5: assert(/版本|变化/.test(out[4]));args={card:source};break;
          case 6: args={card:source,do:{action:'card.move',to:target,revision:JSON.parse(out[5]).lifecycleRevision}};break;
          case 7: assert.equal(JSON.parse(out[6]).action,'card.move'); assert.equal(JSON.parse(out[6]).toPath,target);args={card:target};break;
          case 8:
            assert(JSON.parse(out[7]).source.includes('已修改') && JSON.parse(out[7]).source.includes(marker));
            args={card:target,do:{media:path.join(roots.alpha,'sample.md')}};break;
          case 9:assert(/范围|工作区/.test(out[8]));args={card:'Test cards/Disposable',do:{create:'待删样本'}};break;
          case 10:args={card:'Test cards/Disposable'};break;
          case 11:args={card:'Test cards/Disposable',do:{action:'card.delete',revision:JSON.parse(out[10]).lifecycleRevision}};break;
          case 12:assert.equal(JSON.parse(out[11]).action,'card.delete');assert(JSON.parse(out[11]).trashId);args={card:target,do:{attach:path.join(roots.alpha,'sample.md')}};break;
          case 13:assert(/范围|工作区/.test(out[12]));args={card:target,do:{attach:path.join(roots.beta,'fixture-image.png')}};break;
          case 14:assert.equal(out[13],'已挂载');args={card:target,do:{deliver:true}};break;
          default:assert.equal(JSON.parse(out[14]).title,target);
        }
        const delta=args?{tool_calls:[{index:0,id:'edit-'+out.length,type:'function',function:{name:'card',arguments:JSON.stringify(args)}}]}:{content:'beta-a'};
        res.writeHead(200,{'Content-Type':'text/event-stream'}).end('data: '+JSON.stringify({choices:[{delta,finish_reason:args?'tool_calls':'stop'}]})+'\n\ndata: [DONE]\n\n');return;
      }
      if(data.goal==='Network outage fixture'){checkRoute(req,body,'chief','plan');res.destroy();return;}
      if(data.cards && data.goal==='Cancel organization fixture'){
        assert(!body.tools);assert.equal(body.model,routes.staff.model);
        cancelledModelRequests++;
        res.on('close',()=>{cancelledModelDisconnected=true;});
        res.writeHead(200,{'Content-Type':'text/event-stream'});
        res.flushHeaders();
        return;
      }
      if(data.cards && data.goal==='Organize fixture'){
        assert(!body.tools);assert.equal(body.model,routes.staff.model);
        assert.equal(req.headers.authorization,'Bearer '+routes.staff.key);
        assert.equal(data.cards.length,1);
        const result={cards:[{card:data.cards[0].card,changes:[{block:0,style:'h2',reason:'章节标题'}]}]};
        res.writeHead(200,{'Content-Type':'text/event-stream'});
        res.end('data: '+JSON.stringify({choices:[{index:0,delta:{content:JSON.stringify(result)},finish_reason:'stop'}]})+'\n\ndata: [DONE]\n\n');return;
      }
      const ws=data.workspace;
      const step=data.recipient==='assistant'?'report':data.assignment || 'plan';
      const chiefStage=step==='plan' || step==='report';
      checkRoute(req,body,data.role,chiefStage?step:'work');
      assert.equal(data.role,chiefStage?'chief':'staff');
      if(step==='plan')assert.equal(data.sender,'assistant');
      else assert.equal(data.recipient,step==='report'?'assistant':'chief');
      events.push(ws+':'+step);
      if(data.goal===dispatchGoal)duplicateHandoffCalls.push(step);
      assert(!data.recentDeliveries);
      const revising=data.goal==='Scoped delivery' && data.linkedReports?.length===2;
      if(data.goal==='Scoped delivery'){
        const packed=data.workOrder;
        const order=typeof packed==='string'?JSON.parse(packed):null;
        if(order) {
          assert.equal(order.acceptance,'one checked result');
          assert.deepEqual(order.evidence.map(row=>row.note),['verified A','prior staff report',...(revising?['verify the revised result']:[])]);
        } else {assert.equal(packed.ref,'order/context');assert(!JSON.stringify(packed).includes('private B'));}
        assert.equal(data.linkedReports.length,revising?2:1);assert(data.linkedReports[0].report);
      }
      if (data.files?.length && data.goal!=='paged' && data.goal!=='Edit cards fixture') assert.equal(data.files[0].text, ws+' marker');
      if(chiefStage){
        assert.deepEqual(body.tools?.map(t=>t.function.name),chiefTools(step,data));
        if(step==='plan')assert.deepEqual(data.workspaceTools,staffToolsFor(ws));
      }else assert.deepEqual((body.tools||[]).map(t=>t.function.name),staffToolsFor(ws));
      if(data.goal==='Material snapshot' && (step==='plan' || step==='first') && data.pages.length===4){
        const text=data.pages.map(p=>p.text).join('\n');
        assert(text.includes('original-card-marker') && text.includes('replay-marker') && text.includes('selected-session'));
        const replayPage=data.pages.find(page=>page.ref===data.materials.find(m=>m.kind==='replay').text.ref);
        assert.deepEqual(replayPage.text.trim().split('\n').map(row=>JSON.parse(row).data),['replay-marker-early','replay-marker-late']);
        assert(!JSON.stringify(data).includes('other-session-private'));
        const snapshot=JSON.parse(data.pages.find(page=>page.ref===data.materials.find(m=>m.kind==='memo').text.ref).text);
        assert.equal(snapshot.uid,selectedMemo.uid);
        assert.equal(snapshot.text,'fixture appointment');
        assert.equal(snapshot.due,'2027-02-04');
        assert.equal(snapshot.done,false);
        assert(!JSON.stringify(data).includes('other-memo-private'));
        if(step==='first' && interruptMaterial){materialWaiting=true;return;}
        assert(!text.includes('other-session-private') && !text.includes('changed-card-marker'));
      }
      let result;
      if(revising && (step==='plan' || step==='first')){
        const packed=data.workOrder;
        const raw=typeof packed==='string'?packed:data.pages?.find(page=>page.ref===packed.ref)?.text;
        if(!raw){
          const read={_read:packed.ref,offset:0};
          const text=JSON.stringify(read);
          streamChoice(res,text,chiefStage?chiefOutput(step,text):null);return;
        }
        assert(raw.includes('verify the revised result'));
        receivedReview.add(step);
      }
      if(data.goal==='paged' && step==='plan' && !data.pages.length) {
        assert.equal(data.files[0].text.preview.length,240);
        result=JSON.stringify({_read:'file/0',offset:4000});
      } else if(data.goal==='Material snapshot' && (step==='plan' || step==='first') && data.pages.length<4){
        const pick=data.materials.find(m=>m.kind===['card','session','replay','memo'][data.pages.length]);
        result=JSON.stringify({_read:pick.text.ref,offset:pick.kind==='card'?pick.text.chars-100:0});
      } else if(data.goal==='Recall report' && step==='plan' && !data.pages.length){
        assert.equal(data.workspaceDocument.ref,'workspace/index');
        result=JSON.stringify({_read:data.workspaceDocument.ref,offset:0});
      } else if(data.goal==='Recall report' && step==='plan' && data.pages.at(-1).ref==='workspace/index'){
        const entries=JSON.parse(data.pages.at(-1).text);
        assert(!entries.some(r=>r.title==='private B'));
        const prev=entries.find(r=>r.title==='Scoped delivery');
        assert(prev);result=JSON.stringify({_read:prev.ref,offset:0});
      } else if(step==='plan') {
        if(data.goal==='Recall report')assert(data.pages.at(-1).text.includes('one checked result'));
        if(data.goal==='paged') assert(data.pages[0].text.includes('far evidence'));
        const deps=data.goal==='cycle'?[2]:[];
        const first=data.requiredOutput
          ? {kind:'card',subject:'Test cards/Moved'}
          : {kind:'text',subject:'First result'};
        result=JSON.stringify({nodes:[{title:'A',task:'first',deps,deliverables:[first]},
          {title:'B',task:'second',deps:[1],deliverables:[{kind:'text',subject:'Second result'}]}]});
      } else if(step==='report') {
        assert.deepEqual(data.outputs,{n1:ws+'-a',n2:ws+'-b'},data.goal);
        assert.deepEqual(data.deliveryProgress.missing,[],data.goal);
        assert.deepEqual(data.execution.map(n=>[n.id,n.status]),[['n1','done'],['n2','done']]);
        assert(data.execution.every(n=>n.attempts>=1));assert(data.executionLog);
        if(data.goal===dispatchGoal)await new Promise(resolve=>{releaseDelegatedReport=resolve;});
        const pushed=data.goal===dispatchGoal?alphaResult:data.goal==='parallel delegation notification'?betaResult:null;
        result=pushed?JSON.stringify({summary:pushed,report:ws+' delivery'}):data.goal==='Consent wording fixture'?JSON.stringify({summary:'样本已备好',report:'资料已就绪',question:'可以开放卡库写入权限吗？'}):data.goal==='Scoped delivery'?JSON.stringify({summary:'Checked scoped delivery',report:ws+' delivery\n\n'+'evidence '.repeat(1100)+'🌠'}):ws+' delivery';
      } else {
        if(step==='second') {
          assert.equal(data.upstream.n1,ws+'-a');
          if(hold && ws==='alpha') return; // Server shutdown interrupts this model turn.
        }
        result=ws+(step==='first'?'-a':'-b');
      }
      streamChoice(res,result,chiefStage?chiefOutput(step,result):null);
    } catch(e) { failure=e;res.writeHead(400);res.end('fixture error'); }
  });
  api.listen(0,'127.0.0.1');await once(api,'listening');
  const probe=http.createServer();probe.listen(0,'127.0.0.1');await once(probe,'listening');
  const port=probe.address().port;await new Promise(r=>probe.close(r));
  const host='http://127.0.0.1:'+port;
  const java=process.env.REDUCTION_TEST_JAVA || (process.env.JAVA_HOME?path.join(process.env.JAVA_HOME,'bin','java'):'java');
  const library = process.env.REDUCTION_TEST_LIBRARY || path.join(repo,'platform/windows/build/install/reduction/lib');
  let service, stderr='';
  async function wait(test, checks=160) {
    for(let i=0;i<checks;i++){if(failure)throw failure;if(await test())return;await new Promise(r=>setTimeout(r,100));}
    throw Error('deadline exceeded: '+events.join(','));
  }
  async function start(researchKey='',profile=temp){
    stderr='';
    service=spawn(java,['-Duser.home='+path.join(profile,'state'),'-cp',path.join(library,'*'),'com.mindtravel.reduction.app.desktophost.DesktopEntryKt',String(port)],{cwd:repo,windowsHide:true,stdio:['ignore','ignore','pipe'],env:{...process.env,REDUCTION_ALPHAXIV_API_KEY:researchKey,DEEPSEEK_API_KEY:'',REDUCTION_ROOT:repo,REDUCTION_CONFIG_DIR:path.join(profile,'config'),REDUCTION_DATA_DIR:path.join(profile,'data')}});
    service.stderr.setEncoding('utf8').on('data',chunk=>{stderr=(stderr+chunk).slice(-4000);});
    await wait(async()=>{
      if(service.exitCode!==null || service.signalCode!==null)throw Error('Desktop exited during startup: '+(service.exitCode ?? service.signalCode)+'\n'+stderr);
      try{return (await fetch(host,{headers:{Connection:'close'}})).ok;}catch{return false;}
    });
    await savedApi.saveLocalApi(savedApi.postTo(host),'dot','http://127.0.0.1:'+api.address().port+'/v1/responses');
  }
  async function stop(){if(service && service.exitCode===null && service.signalCode===null){const end=once(service,'exit');service.kill();await end;}}
  async function post(url,data,code=200){
    const headers={'X-Reduction':'1','Content-Type':'application/json',Connection:'close'};
    if(url.startsWith('/assistant/'))headers.Authorization=fs.readFileSync(path.join(temp,'config','assistant-'+port+'.header'),'utf8').trim().slice('Authorization: '.length);
    const resp=await fetch(host+url,{method:'POST',headers,body:JSON.stringify(data)});
    const value=await resp.json();assert.equal(resp.status,code,JSON.stringify(value)+'\n'+stderr.slice(-1200));return value;
  }
  const history=async()=>JSON.parse((await post('/bridge/loadHistory',[])).result);
  async function selectedCard(title) {
    const options=await post('/chief/materials',{project:'beta',kind:'card',query:title});
    const matches=options.items.filter(option=>option.title===title);
    assert.equal(matches.length,1);
    return matches[0].key;
  }
  async function ticketFor(project,goal){
    let job;
    await wait(async()=>{
      const matches=(await post('/chief/list',{project})).filter(row=>row.goal===goal);
      assert(matches.length<=1,'Duplicate ticket for '+goal);
      job=matches[0];
      return Boolean(job);
    });
    return job.id;
  }
  const handoff=(project,goal='report')=>({project,goal,files:['sample.md'],request:randomUUID()});
  async function verifyBusyDelivery() {
    const {DatabaseSync}=require('node:sqlite');
    const db=new DatabaseSync(path.join(temp,'data','workspace-chiefs','tickets.sqlite3'));
    try {
      // Observe actual acknowledgement writes in the isolated host, including any replay after restart.
      db.exec(`CREATE TABLE test_ack_writes(delivery TEXT NOT NULL);
        CREATE TRIGGER test_ack_write AFTER UPDATE OF acknowledged ON chief_notification_delivery
        BEGIN INSERT INTO test_ack_writes VALUES(NEW.id); END`);
      const deliveries=db.prepare(`SELECT d.id, s.origin_message_id AS origin, d.acknowledged,
        (SELECT count(*) FROM test_ack_writes WHERE delivery=d.id) AS writes
        FROM chief_notification_delivery d JOIN chief_notification_subscription s ON s.id=d.subscription
        JOIN chief_notification n ON n.id=d.event
        WHERE n.ticket=? AND n.kind='delivery' AND s.source='desktop'`);

      assert((await post('/bridge/submitText',[dispatchPrompt])).result);
      delegated=await ticketFor('alpha',dispatchGoal);
      await ticketFor('beta','parallel delegation notification');
      await wait(async()=>(await history()).some(m=>m.role==='assistant' && m.content===dispatchReceipt));
      await wait(()=>Boolean(releaseDelegatedReport));
      assert((await post('/bridge/submitText',['while Chief is working'])).result);
      await wait(()=>Boolean(releaseAssistantReply));
      releaseDelegatedReport();
      await wait(()=>deliveries.all(delegated).length>0);
      const initial=deliveries.all(delegated);
      assert.equal(initial.length,1);
      const pending=initial[0];
      assert.equal(pending.acknowledged,0);
      assert.equal(pending.writes,0);
      const lineId='workspace-result-'+pending.id, legacyLineId='chief-result-'+pending.id;
      async function verifyPending(){
        assert.deepEqual(deliveries.all(delegated),initial);
        const lines=await history();
        assert.equal(lines.find(m=>m.content===dispatchPrompt)?.id,pending.origin);
        assert(lines.some(m=>m.role==='user' && m.content==='while Chief is working'));
        assert(!lines.some(m=>m.id===lineId || m.id===legacyLineId || m.content.includes(alphaResult) || m.content==='Assistant can answer a new input'));
      }
      await verifyPending();
      // Keep the same assistant turn active across the host's two-second redelivery interval.
      await new Promise(resolve=>setTimeout(resolve,2200));
      await verifyPending();
      releaseAssistantReply();
      await wait(async()=>(await history()).some(m=>m.content==='Assistant can answer a new input'));
      await wait(()=>deliveries.get(delegated)?.acknowledged===1);
      await wait(async()=>(await history()).some(m=>m.role==='assistant' && m.content.includes(betaResult)));
      async function verifyDelivered(){
        const rows=deliveries.all(delegated);
        assert.deepEqual(rows.map(r=>[r.id,r.origin,r.acknowledged,r.writes]),[[pending.id,pending.origin,1,1]]);
        const lines=await history();
        const question=lines.findIndex(m=>m.id===pending.origin && m.content===dispatchPrompt);
        const newer=lines.findIndex(m=>m.role==='user' && m.content==='while Chief is working');
        assert(newer>question && question>=0);
        assert.equal(lines[question+1].content,dispatchReceipt);
        for(const result of [alphaResult,betaResult]){
          const replies=lines.filter(m=>m.role==='assistant' && m.content.includes(result));
          assert.equal(replies.length,1);
          assert(lines.indexOf(replies[0])>question && lines.indexOf(replies[0])<newer);
          assert((/^(?:chief|workspace)-result-/.test(replies[0].id)));
          if(result===alphaResult)assert(replies[0].id===lineId || replies[0].id===legacyLineId);
        }
        assert.equal(dispatchRequests,2);
      }
      await verifyDelivered();
      await stop();await start();
      await verifyDelivered();
      db.exec('DROP TRIGGER test_ack_write; DROP TABLE test_ack_writes');
      console.log('PASS Chief delivery '+pending.id+' stayed pending during an active assistant reply; after idle and restart the original question had one reply and one acknowledgement write');
    } finally {
      releaseAssistantReply?.();
      db.close();
    }
  }
  async function verifyDotRoles(){
    const original=JSON.parse((await post('/bridge/loadSettings',[])).result);
    const cfg=structuredClone(original);
    cfg.autoSpeak=false;
    cfg.opencodeEnabled=false;
    cfg.opencodeWriteEnabled=false;
    configureStaffExpectations(cfg);
    cfg.agentDirectories=Object.entries(roots).map(([projectId,path])=>({projectId,path,writable:false}));
    const cases=[
      ['dot-astra','dot-sol','dot-astra'],
      ['dot-sol','dot-astra','dot-sol'],
      ['deepseek','dot-sol','deepseek'],
      ['dot-sol','deepseek','dot-sol']
    ];
    try{
      for(const plugins of cases){
        roleProbe={goal:'Check role routing '+plugins.join(' '),seen:[]};
        for(const [i,role] of ['assistant','chief','staff'].entries()){
          const plugin=plugins[i];
          const model=plugin==='dot-astra'?'gpt-6.2-astra-dot':'gpt-6.2-sol-dot';
          roleProbe[role]={plugin,model};
          cfg.roleModels[role].plugin=plugin;
          cfg.roleModels[role][plugin]={model,key:'fixture-'+role,baseUrl:'http://127.0.0.1:'+api.address().port+'/'+role+'/v1'};
        }
        assert((await saveSettings(async (method,args)=>(await post('/bridge/'+method,args)).result, cfg)));
        assert((await post('/bridge/submitText',[roleProbe.goal])).result);
        const id=await ticketFor('beta',roleProbe.goal);
        const detail=()=>post('/chief/detail',{project:'beta',id});
        await wait(async()=>(await detail()).status==='done');
        const ticket=await detail();
        assert.equal(ticket.chiefModel,roleProbe.chief.model);
        assert.deepEqual(ticket.nodes.map(n=>n.model),[roleProbe.chief.model]);
        assert.deepEqual(roleProbe.seen,['assistant','plan','work','report']);
        assert.equal(roleProbe.followups,1,'Assistant must make exactly one extra round after the hand-over');
      }
      console.log('PASS Astra and Sol on each role; GPT API with the same Sol slug used its own endpoint and key; Assistant, Chief and Staff exposed their assigned tools');
    }finally{
      roleProbe=undefined;
      assert((await saveSettings(async (method,args)=>(await post('/bridge/'+method,args)).result, original)));
    }
  }
  try {
    await start();
    if(process.argv.includes('--dot-roles'))return await verifyDotRoles();
    for(const body of ['', '{}', '[', '[] trailing', "['not JSON']", '[{}]', '[[1]]']){
      const response=await fetch(host+'/bridge/loadHistory',{method:'POST',headers:{'X-Reduction':'1'},body});
      assert.equal(response.status,400);
      assert.deepEqual(await response.json(),{error:'invalid_arguments'});
    }
    assert.equal(typeof (await post('/bridge/loadHistory',[])).result,'string');
    assert.deepEqual(await post('/bridge/addCardSuggestion',['Absent card fixture','{}'],500),{error:'execution_failed'});
    assert.deepEqual(await post('/bridge/unlistedFixture',[],404),{error:'unknown_method'});
    await post('/chief/submit',{},404);
    await post('/chief/resume',{},404);
    assert.equal((await fetch(host+'/assistant/submit',{method:'POST',headers:{'X-Reduction':'1'},body:'{}'})).status,403);
    const configFile=path.join(temp,'config','integrations.json');
    fs.writeFileSync(configFile,JSON.stringify({other:'retained-fixture'}));
    const research=body=>post('/chief/research-settings',body);
    assert.deepEqual(await research({action:'status'}),{source:'none'});
    const placeholder='synthetic-research-key';
    assert.deepEqual(await research({action:'save',key:placeholder}),{source:'file'});
    assert.deepEqual(JSON.parse(fs.readFileSync(configFile,'utf8')),{other:'retained-fixture',REDUCTION_ALPHAXIV_API_KEY:placeholder});
    if(process.platform!=='win32')assert.equal(fs.statSync(configFile).mode & 0o077,0);
    const mobileAdmin=await post('/sync',{protocol:'task-read-v1',operation:'research-settings',args:{action:'status'}},426);
    assert(mobileAdmin.error && !mobileAdmin.value);
    for(const title of ['接入/知乎','接入/邮件','接入/微信通知']){
      const html=(await post('/bridge/readCard',[title])).result;
      assert(html.includes('integrations.json') && !html.includes(temp) && !html.includes(placeholder));
    }
    assert(!(await post('/bridge/loadSettings',[])).result.includes(placeholder));
    await stop();await start('environment-fixture');
    assert.deepEqual(await research({action:'status'}),{source:'file'});
    assert.deepEqual(await research({action:'save',key:'second-private-fixture'}),{source:'file'});
    await stop();await start();
    assert.deepEqual(await research({action:'status'}),{source:'file'});
    assert.deepEqual(await research({action:'clear'}),{source:'none'});
    assert.equal(JSON.parse(fs.readFileSync(configFile,'utf8')).other,'retained-fixture');
    console.log('PASS private research credential save, restart, ignored environment credential, write-only UI response and isolated sync route');
    seedMemos(path.join(temp,'data','personal.sqlite3'),[selectedMemo,otherMemo]);
    const cfg=JSON.parse((await post('/bridge/loadSettings',[])).result);
    configureStaffExpectations(cfg);
    cfg.opencodeEnabled=false;
    cfg.opencodeWriteEnabled=false;
    const modelOrigin='http://127.0.0.1:'+api.address().port;
    for(const [role,{model,key,path}] of Object.entries(routes)){
      cfg.roleModels[role].plugin='deepseek';
      cfg.roleModels[role].deepseek={model,baseUrl:modelOrigin+path,key};
    }
    cfg.promptLibrary={versions:[
      {id:'selected',model:routes.assistant.model,text:assistantPromptVersion},
      {id:'other',model:'gpt-6.2-astra-dot',text:otherPromptVersion}
    ],assistantId:'selected'};
    cfg.agentDirectories=Object.entries(roots).map(([projectId,path])=>({projectId,path,writable:false}));
    assert((await saveSettings(async (method,args)=>(await post('/bridge/'+method,args)).result, cfg)));
    assert(fs.existsSync(path.join(temp,'config','settings-key.v1')));assert(fs.existsSync(path.join(temp,'data','workspace-chiefs','tickets.sqlite3')));
    assert.equal((await post('/chief/workspaces',{})).length,2);
    assert.deepEqual((await post('/chief/directory',{})).map(w=>[w.id,w.total]),[['alpha',0],['beta',0]]);
    if (process.argv.includes('--prompt-collision')) {
      hold=false;
      const {DatabaseSync}=require('node:sqlite');
      const db=new DatabaseSync(path.join(temp,'data','personal.sqlite3'));
      const ids=[randomUUID(),randomUUID()];
      const plan=fs.readFileSync(path.join(roleConfig,'prompts','plan.txt'),'utf8').trim();
      const equivalent='\r\n'+plan.replace(/\r?\n/g,'\r\n')+'\r\n';
      try {
        db.exec('PRAGMA busy_timeout=5000; BEGIN IMMEDIATE');
        for(const [index,id] of ids.entries()){
          db.prepare("INSERT INTO records(kind,id,deleted) VALUES('card',?,0)").run(id);
          db.prepare("INSERT INTO card_names(id,title,folder,updated) VALUES(?,'plan','提示词/工作流',1)").run(id);
          db.prepare("INSERT INTO content_parts(kind,id,part,body) VALUES('card',?,0,?)")
            .run(id,JSON.stringify([index===0?plan:equivalent,'']));
        }
        db.exec('COMMIT');
      } finally {db.close();}
      const plans=()=>events.filter(event=>event==='alpha:plan').length;
      async function atState(ref,status){
        let detail;
        await wait(async()=>{detail=await post('/chief/detail',ref);return detail.status===status;});
        return detail;
      }
      const first=await post('/assistant/submit',handoff('alpha','等价编排提示词回归'));
      await atState({project:'alpha',id:first.id},'done');
      assert.equal(plans(),1);
      const alternative='<html><body><pre>不同的编排正文</pre></body></html>';
      assert.equal(await postCards(post).put(ids[1], '', alternative),true);
      const second=await post('/assistant/submit',handoff('alpha','冲突编排提示词回归'));
      const ref={project:'alpha',id:second.id};
      const paused=await atState(ref,'paused');
      assert(paused.error.includes('提示词/工作流/plan') && ids.every(id=>paused.error.includes(id)),paused.error);
      assert.equal(plans(),1,'Conflicting cards must stop before the planner request');
      assert.equal(((await postCards(post).move(ids[1], '提示词/草稿/plan-候选')).status === 'moved'),true);
      await post('/assistant/resume',ref);
      await atState(ref,'done');
      assert.equal(plans(),2,'The same ticket must retry planning once after the conflict is resolved');
      const saved=new DatabaseSync(path.join(temp,'data','personal.sqlite3'),{readOnly:true});
      try {
        const row=saved.prepare("SELECT body FROM content_parts WHERE kind='card' AND id=? AND part=0");
        assert.equal(JSON.parse(row.get(ids[0]).body)[0],plan);
        assert.equal(JSON.parse(row.get(ids[1]).body)[0],alternative);
      } finally {saved.close();}
      console.log('PASS Chief plans with equal cards, pauses before inference on conflict, and resumes the same ticket after rename');
      return;
    }
    if (process.argv.includes('--windows-upgrade')) {
      await stop();
      return await require('./windows-workspace-upgrade.cjs')({
        temp, port, host, post, wait, roots, handoff, events, releaseWork:()=>{ hold=false; }
      });
    }
    if (process.argv.includes('--organizer-approval')) {
      return await require('./card-organization-approval.cjs')({host, post, wait, selectedCard, stop, start});
    }
    if (process.argv.includes('--busy-chief-notification')) {
      hold=false;
      cfg.autoSpeak=false;
      assert((await saveSettings(async (method,args)=>(await post('/bridge/'+method,args)).result, cfg)));
      return await verifyBusyDelivery();
    }
    if (process.argv.includes('--resume-queue-phase')) {
      const {verifyTicketLifecycle} = await import('./ticket-lifecycle.mjs');
      return await verifyTicketLifecycle({
        filename:path.join(temp,'data','workspace-chiefs','tickets.sqlite3'),
        post, wait, handoff, events, stop, start, releaseWork:() => { hold=false; },
      });
    }
    if (process.argv.includes('--executor-cancel')) {
      const source = '<!doctype html><html><body><p>章节标题</p></body></html>';
      assert(await postCards(post).put('cancel fixture notes', 'sample', source));
      const request = {project:'beta',goal:'Cancel organization fixture',request:randomUUID(),files:[],
        skill:'organize_cards',materials:[{kind:'card',key:await selectedCard('cancel fixture notes')}]};
      const original = await post('/assistant/submit',request);
      const target = {project:'beta',id:original.id};
      await wait(()=>cancelledModelRequests===1);
      const next = await post('/assistant/submit',{...request,goal:'Organize fixture',request:randomUUID()});
      await post('/assistant/cancel',target);
      await wait(()=>cancelledModelDisconnected);
      await wait(async()=>(await post('/chief/detail',{project:'beta',id:next.id})).status==='done');
      await stop();await start();
      assert.deepEqual(await post('/assistant/submit',request),original);
      const cancelled = await post('/chief/detail',target);
      assert.equal(cancelled.status,'cancelled');
      assert.equal(cancelled.protocol,'workspace/1'); assert.equal(cancelled.toolCall.name,'organize_cards');
      assert(!cancelled.proposals && !cancelled.result);
      assert.equal(cancelledModelRequests,1);
      const completed = await post('/chief/detail',{project:'beta',id:next.id});
      assert.equal(completed.protocol,'workspace/1'); assert.equal(completed.toolCall.name,'organize_cards');
      assert.equal(completed.nodes[0].attempts,1);
      assert.equal(completed.proposals.length,1);
      assert.equal((await post('/bridge/readCard',['cancel fixture notes'])).result,source);
      console.log('PASS cancellation closed the model stream, allowed the next job and survived restart without publishing the cancelled result');

      const interrupted = await post('/assistant/submit',{...request,request:randomUUID()});
      await wait(()=>cancelledModelRequests===2);
      await stop();
      const {DatabaseSync} = require('node:sqlite');
      const editStoppedTicket = update => {
        const db = new DatabaseSync(path.join(temp,'data','workspace-chiefs','tickets.sqlite3'));
        try {
          const record = db.prepare('SELECT body FROM ticket WHERE id=?').get(interrupted.id);
          const ticket = JSON.parse(record.body);
          update(ticket);
          db.prepare('UPDATE ticket SET body=? WHERE id=?').run(JSON.stringify(ticket),interrupted.id);
        } finally { db.close(); }
      };
      editStoppedTicket(ticket=>{delete ticket.protocol;});
      await start();
      const resumed = {project:'beta',id:interrupted.id};
      await post('/assistant/resume',resumed,400);
      assert.equal((await post('/chief/detail',resumed)).status,'paused');
      assert.equal(cancelledModelRequests,2);
      console.log('PASS a job from the previous protocol retained its history and could not execute');
      return;
    }
    await post('/assistant/submit',{...handoff('alpha'),files:['../beta/sample.md']},400);
    await post('/assistant/submit',{...handoff('alpha'),files:['sample.md'],arxivId:'1706.03762v7'},400);
    await post('/assistant/submit',{...handoff('beta'),files:[],arxivId:'https://example.com/paper'},400);
    const a=handoff('alpha'),alias={...a,request:randomUUID()};
    const [first,replay,another]=await Promise.all([a,a,alias].map(t=>post('/assistant/submit',t)));
    assert.equal(first.id,replay.id);assert.equal(first.id,another.id);
    await post('/assistant/submit',{...a,goal:'different'},400);
    const ref={project:'alpha',id:first.id};
    await wait(()=>events.includes('alpha:second'));
    assert.deepEqual(events.filter(e=>e.startsWith('alpha:')),['alpha:plan','alpha:first','alpha:second']);
    const b=await post('/assistant/submit',handoff('beta'));
    await wait(async()=>(await post('/chief/detail',{project:'beta',id:b.id})).status==='done');
    await post('/chief/detail',{project:'beta',id:first.id},400);
    await post('/chief/receipt',{project:'beta',id:first.id},400);
    const deniedDetail=await post('/sync',{protocol:'task-read-v1',operation:'detail',args:{project:'beta',id:first.id}},426);
    assert(deniedDetail.error && !('value' in deniedDetail));
    await stop();hold=false;await start();
    const interrupted=await post('/chief/detail',ref);
    assert.equal(interrupted.status,'paused');
    assert.deepEqual(interrupted.nodes.map(n=>[n.id,n.attempts]),[['n1',1],['n2',1]]);
    await post('/assistant/resume',ref);
    await wait(async()=>(await post('/chief/detail',ref)).status==='done');
    const final=await post('/chief/detail',ref);
    assert.deepEqual(events.filter(e=>e.startsWith('alpha:')),['alpha:plan','alpha:first','alpha:second','alpha:second','alpha:report']);
    assert.deepEqual(final.nodes.map(n=>[n.id,n.attempts]),[['n1',1],['n2',2]]);
    console.log('PASS three concurrent submissions started each node once; after restart only the interrupted node ran again');
    const directory=await post('/chief/directory',{});
    assert.deepEqual(directory.map(w=>[w.id,w.total,w.counts.done]),[['alpha',1,1],['beta',1,1]]);
    const rejectedPhoneAction=(operation,args={})=>post('/sync',{protocol:'task-read-v1',operation,args},426);
    for(const operation of ['directory','tasks','detail','cancel']) {
      const rejected=await rejectedPhoneAction(operation,ref);
      assert(rejected.error && !('value' in rejected));
    }
    assert.equal((await post('/chief/detail',ref)).status,'done');
    const mine=await post('/chief/tasks',{project:'alpha',filter:'done',offset:0});
    assert.deepEqual(mine.items.map(t=>t.id),[first.id]);
    assert.equal((await post('/chief/tasks',{project:'beta',filter:'running',offset:0})).total,0);
    assert.deepEqual(final.nodes.map(n=>n.actor),['staff','staff']);
    assert.equal(final.result,'alpha delivery');assert.equal(final.nodes[1].attempts,2);
    const retryRow=(await post('/chief/tasks',{project:'alpha'})).items.find(row=>row.id===first.id);
    assert.equal(retryRow.attemptCount,3);
    assert.equal(events.filter(v=>v==='alpha:first').length,1);
    assert.equal(fs.readFileSync(path.join(final.artifactDir,final.nodes[0].artifact),'utf8'),'alpha-a');
    assert.equal((await post('/assistant/submit',alias)).id,first.id);
    const beforeSnapshotReplay=events.length;
    assert.equal((await post('/assistant/submit',{...alias,request:randomUUID()})).id,first.id);
    assert.equal(events.length,beforeSnapshotReplay);
    await post('/chief/topic',{project:'alpha',target:'chief/'+first.id,topic:'research'});
    const facet=await post('/chief/tasks',{project:'alpha',filter:'done',topic:'research',offset:0});
    assert.deepEqual(facet.items.map(t=>t.id),[first.id]);
    await post('/chief/topic',{project:'beta',target:'chief/'+first.id,topic:'docs'},400);
    fs.writeFileSync(path.join(roots.alpha,'sample.md'),'Q'.repeat(4500)+'far evidence');
    const paged=await post('/assistant/submit',{...handoff('alpha','paged'),topic:'docs'});
    await wait(async()=>(await post('/chief/detail',{project:'alpha',id:paged.id})).status==='done');
    fs.writeFileSync(path.join(roots.alpha,'sample.md'),'alpha marker');
    const invalid=await post('/assistant/submit',handoff('alpha','cycle'));
    await wait(async()=>(await post('/chief/detail',{project:'alpha',id:invalid.id})).status==='paused');
    cfg.autoSpeak=false;
    assert((await saveSettings(async (method,args)=>(await post('/bridge/'+method,args)).result, cfg)));
    {
      const {DatabaseSync}=require('node:sqlite');
      const db=new DatabaseSync(path.join(temp,'data','workspace-chiefs','work-orders.sqlite3'));
      try {
        db.prepare('INSERT INTO delivery_order VALUES(?,?,?,?,?,?,?,?)')
          .run('dispatch-order-alpha','alpha',dispatchGoal,'只读样本核对','可复核的交付','docs','open',1);
      } finally { db.close(); }
    }
    const count=(await post('/chief/list',{project:'alpha'})).length;
    await verifyBusyDelivery();
    assert((await post('/bridge/submitText',[instantDispatchPrompt])).result);
    await wait(async()=>{
      const lines=await history();
      const question=lines.findIndex(m=>m.role==='user' && m.content===instantDispatchPrompt);
      return question>=0 && lines.slice(question+1).some(m=>m.role==='assistant' && m.content.includes(alphaResult));
    });
    const afterInstant=await history();
    const instantIndex=afterInstant.findIndex(m=>m.role==='user' && m.content===instantDispatchPrompt);
    assert.equal(afterInstant[instantIndex+1].content,'已交给 alpha。');
    assert.equal(afterInstant.slice(instantIndex+1).filter(m=>m.role==='assistant' && m.content.includes(alphaResult)).length,1);
    assert.equal(instantDispatchRequests,2);
    console.log('PASS immediate delivery of a reused completed task followed its receipt and required no polling');
    assert.equal((await post('/chief/list',{project:'alpha'})).length,count+1);
    assert.deepEqual(duplicateHandoffCalls,['plan','first','second','report']);
    assert((await post('/bridge/submitText',['Read existing status and refuse an undeclared tool'])).result);
    await wait(async()=>(await history()).some(m=>m.content==='Read-only status replied'));
    await post('/assistant/resume',{project:'alpha',id:delegated},400);
    assert((await post('/bridge/submitText',['Resume receipt fixture'])).result);
    await wait(async()=>JSON.parse((await post('/bridge/loadHistory',[])).result).some(m=>m.content==='已有交付可读'));
    assert.equal((await post('/chief/list',{project:'alpha'})).length,count+1);
    assert.deepEqual(duplicateHandoffCalls,['plan','first','second','report']);
    console.log('PASS resuming a completed execution was refused, its reply stayed readable, and no Staff restarted');
    await post('/chief/receipt',{project:'beta',id:delegated},400);
    cfg.roleModels.assistant.plugin='dot-astra';
    assert((await saveSettings(async (method,args)=>(await post('/bridge/'+method,args)).result, cfg)));
    assert((await post('/bridge/submitText',['hello'])).result);
    await wait(async()=>(await post('/bridge/loadHistory',[])).result.includes('dot-chat-reply'));
    assert.equal(dotRequests,2);
    console.log('PASS Assistant exposed the three assigned tools on both protocols, deduplicated requests, and refused unauthorized tools and cards');
    console.log('PASS explicit handoff, idempotence, two isolated Chief lanes, upstream evidence, cycle rejection, restart/resume and artifact delivery');
    cfg.roleModels.assistant.plugin='deepseek';
    await saveSettings(async (method,args)=>(await post('/bridge/'+method,args)).result, cfg);
    const {DatabaseSync}=require('node:sqlite');
    const orderDb=new DatabaseSync(path.join(temp,'data','workspace-chiefs','work-orders.sqlite3'));
    try {
      for(const [id,project] of [['order-a','alpha'],['order-b','beta']]){
        orderDb.prepare('INSERT INTO delivery_order VALUES(?,?,?,?,?,?,?,?)')
          .run(id,project,'Scoped delivery','simple deliverable','one checked result','docs','open',1);
      }
    } finally { orderDb.close(); }
    const note={project:'alpha',order:'order-a',request:randomUUID(),source:'test',note:'verified A'};
    await post('/chief/order-evidence',note);
    await post('/chief/order-evidence',note);
    await post('/chief/order-evidence',{...note,note:'changed'},400);
    await post('/chief/order-evidence',{...note,project:'beta'},400);
    await post('/chief/order-evidence',{...note,project:'beta',order:'order-b',request:randomUUID(),note:'private B'});
    await post('/chief/order-evidence',{...note,request:randomUUID(),source:'delivery',note:'prior staff report',ticket:first.id});
    await post('/chief/order-evidence',{...note,project:'beta',order:'order-b',request:randomUUID(),ticket:first.id},400);
    fs.writeFileSync(path.join(roots.alpha,'sample.md'),'alpha marker');
    const orderJob=handoff('alpha','Scoped delivery');
    const assigned=await post('/assistant/submit',orderJob);
    await wait(async()=>(await post('/chief/detail',{project:'alpha',id:assigned.id})).status==='done');
    const beforeReplay=events.length;
    assert.deepEqual(await post('/assistant/submit',{...orderJob,orderTitle:'Scoped delivery',request:randomUUID()}),assigned);
    assert.equal(events.length,beforeReplay);
    const overview=await post('/chief/tasks',{project:'alpha',overview:true});
    const row=overview.items.find(t=>t.id==='order-a');
    assert.equal(row.status,'待验收');assert.equal(row.attemptCount,5);
    assert(!overview.items.some(t=>t.id===assigned.id));
    const orderView=await post('/chief/order',{project:'alpha',id:'order-a'});
    assert.equal(orderView.members.filter(m=>m.target==='chief/'+assigned.id).length,1);
    assert.equal(orderView.summary,'Checked scoped delivery');
    assert((await rejectedPhoneAction('order',{project:'alpha',id:'order-a'})).error);
    await stop();await start();
    assert.deepEqual(await post('/assistant/submit',{...orderJob,request:randomUUID()}),assigned);
    const index=await post('/assistant/report',{project:'alpha',reportPage:0});
    const published=index.reports.find(r=>r.ticket===assigned.id);
    assert(index.orders.some(o=>o.title==='Scoped delivery' && o.status==='待验收'));
    assert.equal(published.unread,true);assert.equal(published.summary,'Checked scoped delivery');
    const reportRef={project:'alpha',ticket:assigned.id,revision:published.revision,reportPage:0};
    await post('/assistant/report',{...reportRef,received:true},400);
    let page=await post('/assistant/report',reportRef);
    assert(page.nextPage);
    await post('/assistant/report',{...reportRef,received:true},400);
    let full=page.markdown;
    assert(page.markdown.includes('one checked result') && page.markdown.includes('alpha delivery'));
    await post('/assistant/report',{...reportRef,project:'beta'},400);
    await post('/assistant/report',{...reportRef,received:true,revision:'obsolete'},400);
    const workspaces=path.join(temp,'data','workspace-chiefs','reports');
    const file=(await fs.promises.readdir(workspaces)).map(dir=>path.join(workspaces,dir,published.revision+'.md')).find(fs.existsSync);
    while(page.nextPage){page=await post('/assistant/report',{...reportRef,reportPage:page.nextPage});full+=page.markdown;}
    assert.equal(full.length,page.chars);assert(full.includes('prior staff report'));
    assert(file && full===fs.readFileSync(file,'utf8'));
    assert(fs.readFileSync(path.join(path.dirname(file),'workspace.md'),'utf8').includes('Scoped delivery'));
    const countBeforeRead=(await post('/chief/list',{project:'alpha'})).length;
    await post('/bridge/submitText',['read Chief briefing fixture']);
    await wait(async()=>JSON.parse((await post('/bridge/loadHistory',[])).result).some(m=>m.content==='briefing-received'));
    assert.equal((await post('/chief/list',{project:'alpha'})).length,countBeforeRead);
    assert((await post('/assistant/report',{...reportRef,received:true})).received);
    assert.equal((await post('/assistant/report',{project:'alpha',reportPage:0})).reports.find(r=>r.ticket===assigned.id).unread,false);
    const recall=await post('/assistant/submit',handoff('alpha','Recall report'));
    await wait(async()=>(await post('/chief/detail',{project:'alpha',id:recall.id})).status==='done');
    const firstGrant=cfg.agentDirectories.find(grant=>grant.projectId==='alpha');
    const oldPath=firstGrant.path;
    firstGrant.path=path.join(temp,'rebound-alpha');fs.mkdirSync(firstGrant.path);
    await saveSettings(async (method,args)=>(await post('/bridge/'+method,args)).result, cfg);
    assert.equal((await post('/assistant/report',{project:'alpha',reportPage:0})).reports.length,0);
    await post('/assistant/report',reportRef,400);
    assert.equal((await post('/chief/list',{project:'alpha'})).length,0);
    assert(!('summary' in await post('/chief/order',{project:'alpha',id:'order-a'})));
    await post('/chief/detail',{project:'alpha',id:assigned.id},400);
    const reboundView=await post('/chief/detail',{project:'alpha',id:assigned.id},400);
    assert(reboundView.error && !reboundView.value);
    firstGrant.path=oldPath;await saveSettings(async (method,args)=>(await post('/bridge/'+method,args)).result, cfg);
    assert.equal((await post('/chief/order',{project:'alpha',id:'order-a'})).summary,orderView.summary);
    console.log('PASS workspace Chief read its previous report on demand during planning');
    console.log('PASS durable Chief reports, scope isolation, revision acknowledgement and actual Assistant retrieval');
    console.log('PASS original delivery order, scoped durable evidence and no repeat after restart');
    await post('/bridge/voiceStart',['selected-session']);
    assert(await postCards(post).put('fixture paper', 'fixture', 'x'.repeat(4200)+' original-card-marker'));
    const replayDir=path.join(temp,'data','turn-replay','turns');fs.mkdirSync(replayDir,{recursive:true});
    // Deliberately reverse filename and timestamp order. The replay has no journal entry.
    for(const [file,at,data] of [['ffffffff-ffff-ffff-ffff-ffffffffffff',100,'replay-marker-early'],
                                 ['00000000-0000-0000-0000-000000000000',200,'replay-marker-late']]){
      const row=JSON.stringify({session:'replay-only',at,data});
      const foreign=JSON.stringify({session:'other-session',data:'other-session-private'});
      fs.writeFileSync(path.join(replayDir,file+'.jsonl'),row+'\n'+foreign+'\n');
    }
    const replays=await post('/chief/materials',{project:'beta',kind:'replay',query:''});
    assert(replays.items.some(x=>x.key==='replay-only' && x.title.includes('2 段回放')));
    assert(!replays.items.some(x=>x.key==='selected-session'));
    fs.writeFileSync(path.join(replayDir,randomUUID()+'.jsonl'),JSON.stringify({session:'other-session',data:'other-session-private'})+'\n');
    const material={...handoff('beta','Material snapshot'),materials:[{kind:'memo',key:selectedMemo.uid},{kind:'card',key:await selectedCard('fixture paper')},{kind:'session',key:'selected-session'},{kind:'replay',key:'replay-only'}]};
    assert((await post('/chief/materials',{project:'beta',kind:'card',query:'fixture paper'})).items.some(r=>r.title==='fixture paper' && r.key!==r.title));
    await post('/chief/materials',{project:'alpha',kind:'session'},400);
    await post('/assistant/submit',{...material,project:'alpha'},400);
    await post('/assistant/submit',{...material,materials:[{kind:'session',key:'*'}]},400);
    await post('/assistant/submit',{...material,files:[],skill:'alphaxiv_discover'},400);
    const matches=await post('/chief/materials',{project:'beta',kind:'memo',query:'fixture appointment'});
    assert.deepEqual(matches.items.map(x=>x.key),[selectedMemo.uid]);
    assert(matches.items[0].title.includes(selectedMemo.due));
    await post('/chief/materials',{project:'alpha',kind:'memo'},400);
    await post('/assistant/submit',{...material,materials:[{kind:'memo',key:randomUUID()}]},400);
    const frozen=await post('/assistant/submit',material);
    assert.deepEqual(await post('/assistant/submit',{...material,request:randomUUID()}),frozen);
    await postCards(post).put('fixture paper', 'fixture', 'changed-card-marker');
    await wait(()=>materialWaiting);
    await stop();
    interruptMaterial=false;
    const memosDb = new DatabaseSync(path.join(temp,'data','personal.sqlite3'));
    try { memosDb.prepare("UPDATE records SET deleted=1 WHERE kind='memo' AND id=?").run(selectedMemo.uid); }
    finally { memosDb.close(); }
    await start();
    assert.equal((await post('/chief/materials',{project:'beta',kind:'memo',query:'fixture appointment'})).total,0);
    await post('/assistant/resume',{project:'beta',id:frozen.id});
    await wait(async()=>(await post('/chief/detail',{project:'beta',id:frozen.id})).status==='done');
    assert.deepEqual(await post('/assistant/submit',material),frozen);
    console.log('PASS selected memo, card, journal and replay stayed scoped and immutable across restart and source deletion');
    const originalHtml='<!doctype html><html><body><p>标题</p><p><a href="https://example.test">Conserved link</a></p></body></html>';
    await postCards(post).put('editor fixture', 'purpose', originalHtml);
    const organize={project:'beta',goal:'Organize fixture',request:randomUUID(),files:[],skill:'organize_cards',materials:[{kind:'card',key:await selectedCard('editor fixture')}]};
    await post('/assistant/submit',{...organize,project:'alpha'},400);
    const job=await post('/assistant/submit',organize);
    const target={project:'beta',id:job.id};
    let proposal,batch;
    await wait(async()=>{const t=await post('/chief/detail',target);proposal=t.proposals?.[0];batch=t.proposalBatch;return t.status==='done';});
    assert(proposal && proposal.diff.length===1);
    assert.equal((await post('/chief/tasks',{project:'beta',overview:true})).items.find(t=>t.id===job.id)?.status,'待验收');
    assert.deepEqual(await post('/assistant/submit',{...organize,request:randomUUID()}),job);
    assert.equal(await post('/bridge/readCard',['editor fixture']).then(r=>r.result),originalHtml);
    const accept={...target,batch,card:proposal.card,revision:proposal.revision};
    await post('/chief/approve-organization',{...accept,revision:'changed'},400);
    const edited=originalHtml.replace('标题','新的编辑');
    await postCards(post).put('editor fixture', 'purpose', edited);await post('/chief/approve-organization',accept,400);
    assert.equal((await post('/bridge/readCard',['editor fixture'])).result,edited);
    const revise={...target,batch,request:randomUUID(),feedback:'按当前原文改标题'};
    await post('/chief/revise-organization',revise);
    await post('/chief/revise-organization',revise);
    await wait(async()=>(await post('/chief/detail',target)).status==='done');
    const revised=await post('/chief/detail',target);
    assert.deepEqual(revised.nodes.map(node=>[node.status,node.attempts]),[['done',1],['done',1]]);
    assert.notEqual(revised.proposalBatch,batch);
    await post('/chief/approve-organization',accept,400);
    accept.batch=revised.proposalBatch;accept.revision=revised.proposals[0].revision;
    assert.equal((await post('/chief/approve-organization',accept)).receipt,'saved');
    const organizedCards=(await post('/chief/receipt',{project:'beta',id:job.id})).cardDeliveries;
    assert.deepEqual(organizedCards.map(c=>c.title),['editor fixture']);
    assert.equal(organizedCards[0].sha256,createHash('sha256').update((await post('/bridge/readCard',['editor fixture'])).result).digest('hex'));
    const after=edited.replace('<p>新的编辑</p>','<h2>新的编辑</h2>');
    assert.equal((await post('/bridge/readCard',['editor fixture'])).result,after);
    await stop();await start();assert.equal((await post('/chief/approve-organization',accept)).receipt,'saved');
    assert.equal((await post('/bridge/readCard',['editor fixture'])).result,after);
    assert(!(await post('/chief/tasks',{project:'beta',overview:true})).items.some(t=>t.id===job.id));
    console.log('PASS selected-card proposal, protected and stale cards, human apply and restart replay');
    const originalOrder={project:'alpha',id:'order-a'};
    const review=(await post('/chief/order',originalOrder)).delivery;
    assert(review.canReview);
    const materialsQuery={project:'alpha',order:'order-a',ticket:review.ticket,revision:review.revision};
    const evidencePage=await post('/chief/order-review-material',{...materialsQuery,kind:'evidence'});
    assert(evidencePage.items.some(row=>row.note==='verified A'));
    assert(!JSON.stringify(evidencePage).includes('private B'));
    const humanReport=await post('/chief/order-review-material',{...materialsQuery,kind:'report',page:0});
    assert(humanReport.markdown.includes('alpha delivery') && humanReport.nextPage);
    assert((await rejectedPhoneAction('order-review-material',materialsQuery)).error);
    for(const invalid of [{project:'beta'},{order:'order-b'},{revision:'old'}]){
      const denied=await post('/chief/order-review-material',{...materialsQuery,kind:'report',page:0,...invalid},400);
      assert(denied.error && !('value' in denied));
    }
    const decision={project:'alpha',order:'order-a',ticket:review.ticket,revision:review.revision,decision:'returned',note:'verify the revised result'};
    await post('/chief/order-review',{...decision,note:' '},400);
    const staleReview=await post('/chief/order-review',{...decision,revision:'obsolete'},400);
    assert.match(staleReview.error,/交付已更新/);
    console.log('PASS stale handoff review returned HTTP 400: '+staleReview.error);
    await post('/chief/order-review',{...decision,project:'beta'},400);
    const beforeWording=(await post('/chief/questions',{})).find(q=>q.project==='alpha' && q.order==='order-a');
    assert((await post('/assistant/refresh-question-wording',{project:'alpha'})).updated>0);
    assert.equal((await post('/assistant/refresh-question-wording',{project:'alpha'})).updated,0);
    const firstQuestions=await post('/chief/questions',{});
    const question=firstQuestions.find(q=>q.project==='alpha' && q.order==='order-a');
    assert.notEqual(question.version,beforeWording.version);
    await post('/chief/answer',{project:'alpha',order:'order-a',version:beforeWording.version,decision:'accepted',note:''},400);
    assert.equal(question.text,'「样本核对」可以算完成了吗？');
    await post('/chief/answer',{project:'alpha',order:'order-a',version:question.version,questionText:beforeWording.text,decision:'accepted',note:''},400);
    assert.equal(question.kind,'review');assert.equal(question.ticket,review.ticket);
    assert((await rejectedPhoneAction('questions')).error);
    const answer={project:'alpha',order:'order-a',version:question.version,decision:'returned',note:decision.note};
    await post('/chief/answer',{...answer,order:'order-b'},400);
    await post('/chief/answer',{...answer,version:'outdated'},400);
    const jobsBeforeQuestion=(await post('/chief/list',{project:'alpha'})).length;
    assert((await post('/bridge/submitVoice',[randomUUID(),'question fixture','[]'])).result);
    await wait(async()=>(await post('/chief/questions',{})).some(q=>q.text===assistantQuestion));
    await wait(async()=>(await history()).some(m=>m.content===assistantQuestion));
    await stop();await start();
    const persisted=(await post('/chief/questions',{})).filter(q=>q.text===assistantQuestion);
    assert.equal(persisted[0].sourceText,'question fixture');
    assert.equal(persisted.length,1);
    assert.equal(persisted[0].project,'');
    const voiceAnswer={project:persisted[0].project,order:persisted[0].order,version:persisted[0].version,questionText:assistantQuestion,decision:'input',note:userAnswer};
    const answerId='answer-'+voiceAnswer.version;
    await post('/sync',{protocol:'task-answer-v1',args:voiceAnswer},426);
    const desktopAnswer=()=>post('/chief/answer',voiceAnswer);
    assert((await desktopAnswer()).ok);assert((await desktopAnswer()).ok);
    await wait(async()=>(await history()).some(m=>m.content==='已收到样本甲'));
    assert.equal(assistantAnswerRequests,1);
    const personalDb = new DatabaseSync(path.join(temp,'data','personal.sqlite3'),{readOnly:true});
    const readParts = (kind,key) => JSON.parse(personalDb.prepare(
      'SELECT body FROM content_parts WHERE kind=? AND id=? ORDER BY part'
    ).all(kind,key).map(row=>row.body).join(''));
    const localAnswer=(await history()).find(row=>row.id===answerId);
    try {
      assert.equal(readParts('device','history.local.'+answerId).modelContent,privateAnswer);
      assert.equal(readParts('message',answerId)[1],userAnswer);
    } finally { personalDb.close(); }
    const assertVisibleAnswer=lines=>{
      const [reply,...duplicates]=lines.filter(m=>m.id===answerId);
      assert.deepEqual(reply,{role:'user',content:userAnswer,id:answerId,at:localAnswer.at});
      assert.equal(duplicates.length,0);
      assert(lines.every(m=>!m.content.includes(`用户答复：${userAnswer}`)));
    };
    assertVisibleAnswer(await history());
    await stop();await start();
    assertVisibleAnswer(await history());
    assert((await desktopAnswer()).ok);
    assert(!(await post('/chief/questions',{})).some(q=>q.version===voiceAnswer.version));
    assert.equal((await post('/chief/list',{project:'alpha'})).length,jobsBeforeQuestion);
    const emptySnapshot={version:1,cards:{cards:[],deleted:{}},memos:{next:1,items:[],deleted:{}},history:{clearedAt:0,lines:[]},media:[]};
    assert((await post('/sync',emptySnapshot,426)).error);
    assert.equal(assistantAnswerRequests,1);
    console.log('PASS native voice submission created a Assistant question; the desktop answer persisted once across restart and private routing remained in local metadata');
    const beforeReview=(await post('/chief/list',{project:'alpha'})).length;
    const reviewDb=new DatabaseSync(path.join(temp,'data','workspace-chiefs','tickets.sqlite3'));
    try {
      reviewDb.exec("CREATE TRIGGER test_fail_review_receipt BEFORE INSERT ON order_review_answer BEGIN SELECT RAISE(ABORT,'review receipt unavailable'); END");
      const refused=await fetch(host+'/chief/answer',{method:'POST',headers:{'X-Reduction':'1','Content-Type':'application/json'},body:JSON.stringify(answer)});
      assert(!refused.ok);
      assert.equal(reviewDb.prepare('SELECT COUNT(*) AS n FROM order_review WHERE ticket=? AND revision=?').get(review.ticket,review.revision).n,0);
      assert.equal(reviewDb.prepare('SELECT COUNT(*) AS n FROM order_review_answer WHERE version=?').get(answer.version).n,0);
      assert.equal((await post('/chief/list',{project:'alpha'})).length,beforeReview);
      reviewDb.exec('DROP TRIGGER test_fail_review_receipt');
    } finally { reviewDb.close(); }
    await stop();await start();
    await Promise.all([post('/chief/answer',answer),post('/chief/answer',answer)]);
    await wait(async()=>{const d=(await post('/chief/order',originalOrder)).delivery;return d.canReview && d.ticket!==review.ticket;});
    assert.deepEqual([...receivedReview].sort(),['first','plan']);
    assert.equal((await post('/chief/list',{project:'alpha'})).length,beforeReview+1);
    await post('/chief/answer',answer);
    await post('/chief/answer',{...answer,decision:'accepted'},400);
    assert(!(await post('/chief/questions',{})).some(q=>q.version===answer.version));
    const revisedDelivery=(await post('/chief/order',originalOrder)).delivery;
    const approval={...decision,ticket:revisedDelivery.ticket,revision:revisedDelivery.revision,decision:'accepted',note:'reviewed fixture'};
    let reviewPage=0;
    do {
      const query={...materialsQuery,ticket:approval.ticket,revision:approval.revision,kind:'report',page:reviewPage};
      const page=await post('/chief/order-review-material',query);
      assert.equal(typeof page.markdown, 'string');
      reviewPage=page.nextPage;
    } while(reviewPage!=null);
    await post('/assistant/report',{project:'alpha',ticket:approval.ticket,revision:approval.revision,reportPage:0,received:true},400);
    const remoteWrite=await rejectedPhoneAction('order-review',approval);
    assert(remoteWrite.error && !remoteWrite.value);
    if(process.argv.includes('--browser')){
      await require('./card-organizer-ui.cjs')(host,post);
      await require('./dock-workspace-ui.cjs')(host,post);
      const longCard = 'Pane drag fixture';
      assert(await postCards(post).put(longCard, 'fixture', '<html><body>'+('<p>Scrollable content</p>'.repeat(120))+'</body></html>'));
      await require('./pane-drag-ui.cjs')(host,longCard);
      await require('./text-field-ui.cjs')(host);
      await require('./table-click-ui.cjs')(host,post);
      await require('./prompt-card-ui.cjs')(host,post);
    }
    await post('/chief/order-review',approval);
    await stop();await start();
    const accepted=await post('/chief/order',originalOrder);
    assert.equal(accepted.stage,'done');
    assert(fs.readFileSync(path.join(path.dirname(file),'workspace.md'),'utf8').includes('Scoped delivery · 已验收'));
    assert.equal(accepted.delivery.review.note,approval.note);
    const reviewedReport=await post('/assistant/report',{project:'alpha',ticket:approval.ticket,revision:approval.revision,reportPage:0});
    assert.equal(reviewedReport.humanReview.note,approval.note);
    assert((await rejectedPhoneAction('order',originalOrder)).error);
    assert.equal((await post('/chief/tasks',{project:'alpha',overview:true})).items.find(t=>t.id==='order-a').status,'已验收');
    await post('/assistant/submit',{...handoff('alpha','new work against accepted order'),orderTitle:'Scoped delivery'},400);
    console.log('PASS version-bound human review, one linked revision after repeated return, Chief and Staff feedback, durable acceptance and desktop-only review');
    if(process.argv.includes('--online-arxiv')){
      const paper=await post('/assistant/submit',{...handoff('beta','获取原文 PDF'),orderTitle:'Scoped delivery',arxivId:'1706.03762',files:[]});
      const query={project:'beta',id:paper.id};
      let receipt;
      for(let n=0;n<120;n++){
        receipt=await post('/chief/detail',query);
        if(['done','paused'].includes(receipt.status))break;
        await new Promise(r=>setTimeout(r,1000));
      }
      assert.equal(receipt.status,'done',receipt.error);
      assert.equal(receipt.nodes.length,1);
      assert.equal(receipt.nodes[0].model,'arxiv_pdf');
      assert.equal(receipt.requestedArxivId,'1706.03762');
      assert.match(receipt.arxivId,/^1706\.03762v[1-9]\d*$/);
      assert.equal(receipt.result,'https://arxiv.org/pdf/'+receipt.arxivId);
      const order={project:'beta',id:'order-b'};
      const before=(await post('/chief/order',order)).papers;
      assert.equal(before.length,1);
      assert.deepEqual([before[0].id,before[0].arxivId,before[0].pdfSha256],[paper.id,receipt.arxivId,receipt.papers.find(p=>p.arxivId===receipt.arxivId).pdfSha256]);
      assert(!before[0].card);
      assert(!(await post('/chief/order',{project:'alpha',id:'order-a'})).papers);
      assert.equal(receipt.card,undefined);
      const original=fs.readFileSync(path.join(receipt.artifactDir,'original.pdf'));
      assert.equal(original.subarray(0,5).toString(),'%PDF-');
      const sha256=require('node:crypto').createHash('sha256').update(original).digest('hex');
      assert.equal(receipt.papers.find(p=>p.arxivId===receipt.arxivId).pdfSha256,sha256);
      await stop();await start();
      assert.deepEqual((await post('/chief/order',order)).papers,before);
      const localPdf=await fetch(host+'/chief/paper-original',{method:'POST',headers:{'X-Reduction':'1','Content-Type':'application/json'},body:JSON.stringify({...query,sha256})});
      assert.equal(localPdf.headers.get('content-type'),'application/pdf');
      const received=Buffer.from(await localPdf.arrayBuffer());assert.deepEqual(received,original);
      await post('/chief/paper-original',{...query,project:'alpha',sha256},400);
      await post('/chief/paper-original',{...query,sha256:'stale'},400);
      await post('/chief/approve-paper',{...query,sha256:'stale'},400);
      if(process.argv.includes('--browser'))await require('./order-paper-ui.cjs')(host,receipt.arxivId,sha256);
      const result=await post('/chief/approve-paper',{...query,sha256});
      const [paperCard]=(await post('/chief/receipt',query)).cardDeliveries;
      assert.equal(paperCard.title,result.card);
      const paperPage=await post('/assistant/report',{project:'beta',ticket:paper.id,revision:paperCard.sha256,deliveryCard:paperCard.id,cardPage:0});
      assert(paperPage.document.includes('media:m'+sha256.slice(0,12)+'.pdf'));
      assert.deepEqual(await post('/chief/approve-paper',{...query,sha256}),result);
      const saved=(await post('/chief/order',order)).papers;
      assert.equal(saved.length,1);assert.equal(saved[0].card,result.card);
      assert((await rejectedPhoneAction('order',order)).error);
      console.log('PASS version-pinned arXiv original from the order, explicit idempotent import and desktop-only readback',receipt.arxivId,original.length,sha256);
    }
    async function observeSchema(state){
      const input='personal schema '+state;
      assert((await post('/bridge/submitText',[input])).result);
      await wait(async()=>JSON.parse((await post('/bridge/loadHistory',[])).result).some(m=>m.content==='observed-'+input));
    }
    const imageBytes=Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aZ9kAAAAASUVORK5CYII=','base64');
    fs.writeFileSync(path.join(roots.beta,'fixture-image.png'),imageBytes);
    sourceReport={project:'alpha',ticket:approval.ticket,revision:approval.revision};
    const cross={...handoff('beta','Edit cards fixture'),files:[],sourceReports:[sourceReport]};
    await post('/assistant/submit',{...cross,sourceReports:[{...sourceReport,revision:'0'.repeat(64)}]},400);
    await post('/assistant/submit',{...cross,project:'alpha'},400);
    integratedTicket=(await post('/assistant/submit',cross)).id;
    const edit={id:integratedTicket};
    await wait(async()=>{
      const job = await post('/chief/detail',{project:'beta',id:edit.id});
      if (['failed','paused','cancelled'].includes(job.status))
        throw Error('Workspace card delivery stopped: '+JSON.stringify({phase:job.phase,error:job.error,progress:job.deliveryProgress,calls:job.toolCalls}));
      return job.status==='done';
    },450);
    assert(!(await post('/bridge/readCard',['Test cards/Moved'])).result);
    assert(!(await post('/bridge/readCard',['Test cards/Original'])).result);
    assert(!(await post('/bridge/readCard',['Test cards/Disposable'])).result);
    const delivered=(await post('/chief/receipt',{project:'beta',id:edit.id})).cardDeliveries;
    assert.equal(delivered.length,1);
    assert.equal(delivered[0].title,'Test cards/Moved');
    assert(!delivered[0].href);
    const publish={project:'beta',id:edit.id,cardId:delivered[0].id,packageRevision:delivered[0].packageRevision};
    await post('/chief/publish-card',{...publish,packageRevision:'0'.repeat(64)},400);
    const publishedCard=await post('/chief/publish-card',publish);
    assert.deepEqual(await post('/chief/publish-card',publish),publishedCard);
    deliveredHref=publishedCard.href;
    const personalId=decodeURIComponent(deliveredHref.slice('#card='.length));
    assert.notEqual(personalId,delivered[0].id);
    const document=(await post('/bridge/readCard',[personalId])).result;
    assert(document.includes('alpha delivery') && document.includes('已修改'));
    assert.equal(createHash('sha256').update(document).digest('hex'),delivered[0].sha256);
    const cardQuery={project:'beta',ticket:edit.id,deliveryCard:delivered[0].id,revision:delivered[0].sha256,cardPage:0};
    await post('/assistant/report',{...cardQuery,revision:'0'.repeat(64)},400);
    await post('/assistant/report',{...cardQuery,project:'alpha'},400);
    assert.equal(await postCards(post).put(personalId, '', 'later user edit'),true);
    await stop();await start();
    let cardOffset=0;
    const snapshotPages=[];
    do {
      const part=await post('/assistant/report',{...cardQuery,cardPage:cardOffset});
      snapshotPages.push(part.document);
      cardOffset=part.nextPage;
    } while(cardOffset!==undefined);
    assert(snapshotPages.length>1);
    assert.equal(snapshotPages.join(''),document);
    assert.equal(createHash('sha256').update(snapshotPages.join('')).digest('hex'),delivered[0].sha256);
    await post('/bridge/submitText',['Collect the delivered card']);
    await wait(async()=>(await post('/bridge/loadHistory',[])).result.includes('[Open card]('+deliveredHref+')'));
    assert.equal((await post('/assistant/submit',{...cross,request:randomUUID()})).id,edit.id);
    console.log('PASS authenticated handoff retained the source revision, and after restart the host served the exact delivered snapshot while Assistant read the current card');
    const originals = new DatabaseSync(path.join(temp,'data','personal.sqlite3'),{readOnly:true});
    let attachmentId;
    try {
      attachmentId = originals.prepare("SELECT id FROM attachments WHERE owner_kind='card' AND owner_id=? AND filename='fixture-image.png'").get(personalId).id;
    } finally { originals.close(); }
    const asset=await fetch(host+'/card-media/file/'+attachmentId);
    assert(asset.ok);assert.deepEqual(Buffer.from(await asset.arrayBuffer()),imageBytes);
    console.log('PASS workspace delivery required explicit publication, preserved an unembedded image and rejected stale edits');
    await verifyDotRoles();
    await observeSchema('enabled');
    await stop();
    const policyPath=path.join(roleConfig,'tools.json'),policy=JSON.parse(fs.readFileSync(policyPath,'utf8'));
    policy.personal=[];
    policy.staff=policy.staff.filter(name=>!['arxiv_pdf','alphaxiv_discover'].includes(name));
    fs.writeFileSync(policyPath,JSON.stringify(policy));
    researchAndPersonalToolsEnabled=false;
    await start();
    const personal=(await post('/chief/directory',{})).find(w=>w.id==='beta');
    for(const flag of ['materials','organize','alphaXiv','arxivPdf'])assert.equal(personal[flag],false);
    const baseJob={...handoff('beta','Disabled research fixture'),files:[]};
    await post('/assistant/submit',{...baseJob,sourceReports:[sourceReport]},400);
    await post('/chief/materials',{project:'beta',kind:'card'},400);
    await post('/assistant/submit',{...baseJob,arxivId:'1706.03762v7'},400);
    await post('/assistant/submit',{...baseJob,skill:'alphaxiv_discover'},400);
    await post('/assistant/submit',{...baseJob,skill:'organize_cards',materials:organize.materials},400);
    await observeSchema('disabled');
    const beforeMention=(await post('/chief/list',{project:'alpha'})).length;
    for(const [index,prompt] of ['@alpha 查看进展','@alpha 再问一次'].entries()){
      assert((await post('/bridge/submitText',[prompt])).result);
      await wait(async()=>JSON.parse((await post('/bridge/loadHistory',[])).result).filter(m=>m.content==='Chief scoped reply').length===index+1);
    }
    assert.equal((await post('/chief/list',{project:'alpha'})).length,beforeMention);
    assert((await post('/bridge/submitText',['@alpha 请我选择'])).result);
    await wait(async()=>(await post('/chief/questions',{})).some(q=>q.text==='要采用哪份验收资料？'));
    const pending=(await post('/chief/questions',{})).filter(q=>q.text==='要采用哪份验收资料？');
    assert.equal(pending.length,1);assert.equal(pending[0].project,'alpha');assert.equal(pending[0].subject,'mention');
    assert.equal(pending[0].sourceText,'请我选择');
    await post('/chief/answer',{project:'alpha',order:pending[0].order,version:pending[0].version,decision:'input',note:'资料乙'});
    await wait(async()=>JSON.parse((await post('/bridge/loadHistory',[])).result).some(m=>m.content==='已收到资料乙'));
    assert.equal((await post('/chief/list',{project:'alpha'})).length,beforeMention);
    console.log('PASS desktop @Chief confirmation stayed with its named Chief through inbox answer');
    console.log('PASS @Chief consulted only the named workspace, retained follow-up context and created no ticket');
    const outage=await post('/assistant/submit',handoff('alpha','Network outage fixture'));
    const failedRef={project:'alpha',id:outage.id};
    await wait(async()=>(await post('/chief/detail',failedRef)).status==='paused', 1250);
    assert.equal((await post('/chief/detail',failedRef)).networkRetries,3);
    const outageQuestion=(await post('/chief/questions',{})).find(q=>q.order===outage.id);
    assert.equal(outageQuestion,undefined);
    console.log('PASS connection retries stay on the interrupted ticket and do not require a user answer');
    const wordingOrder='consent-fixture';
    const openOrders=()=>new DatabaseSync(path.join(temp,'data','workspace-chiefs','work-orders.sqlite3'));
    const db=openOrders();
    try{
      db.prepare('INSERT INTO delivery_order VALUES(?,?,?,?,?,?,?,?)')
        .run(wordingOrder,'alpha','Consent wording fixture','fixture','fixture','docs','open',1);
    }finally{db.close();}
    const consentJob=await post('/assistant/submit',{...handoff('alpha','Consent wording fixture'),files:[]});
    await wait(async()=>(await post('/chief/detail',{project:'alpha',id:consentJob.id})).status==='paused');
    const currentQuestion=async()=>(await post('/chief/questions',{})).find(q=>q.order===wordingOrder);
    const original=await currentQuestion();
    const executionStatus=async()=> (await post('/chief/tasks',{project:'alpha',offset:0})).items.find(t=>t.id===consentJob.id)?.status;
    assert.equal(await executionStatus(),'paused');
    assert.equal((await post('/chief/list',{project:'alpha'})).find(t=>t.id===consentJob.id).status,'paused');
    assert.equal((await post('/chief/tasks',{project:'alpha',overview:true})).items.find(t=>t.id===wordingOrder).status,'待处理');
    assert.equal(original.text,'可以开放卡库写入权限吗？');
    await post('/assistant/refresh-question-wording',{project:'alpha'});
    const displayed=await currentQuestion();assert.equal(displayed.text,'要保存这份样本吗？');
    assert.notEqual(displayed.version,original.version);assert(!('sourceVersion' in displayed || 'originalQuestion' in displayed));
    const reply={project:'alpha',order:wordingOrder,version:displayed.version,decision:'input',note:'仅保存这份样本'};
    await post('/chief/answer',{...reply,version:original.version},400);
    assert((await post('/chief/answer',reply)).ok);
    await wait(async()=>JSON.parse((await post('/bridge/loadHistory',[])).result).some(m=>m.content==='已收到本次选择'));
    const audit=openOrders();
    try{
      const entry=audit.prepare('SELECT shown_question,source_question FROM user_answer WHERE version=?').get(displayed.version);
      assert.equal(entry.shown_question,displayed.text);assert.equal(entry.source_question,original.text);
    }finally{audit.close();}
    await stop();await start();
    assert((await currentQuestion()).answered);
    assert.equal(await executionStatus(),'paused');
    assert((await post('/chief/answer',reply)).ok);
    const previousFormat=openOrders();
    let olderVersion;
    try{
      olderVersion=previousFormat.prepare('SELECT version FROM question_wording WHERE text=?').get(displayed.text).version;
      previousFormat.exec('BEGIN IMMEDIATE');
      // Historical receipts predate answer_delivery. Only convert a fully delivered fixture.
      assert.equal(previousFormat.prepare("DELETE FROM answer_delivery WHERE version=? AND pending=''").run(displayed.version).changes,1);
      previousFormat.prepare('UPDATE user_answer SET version=?,shown_question=NULL,source_question=NULL WHERE version=?').run(olderVersion,displayed.version);
      previousFormat.exec('COMMIT');
    }finally{previousFormat.close();}
    assert((await currentQuestion()).answered);
    assert((await post('/chief/answer',{...reply,version:olderVersion})).ok);
    const afterReplay=JSON.parse((await post('/bridge/loadHistory',[])).result);
    assert.equal(afterReplay.filter(m=>m.role==='user' && m.content==='仅保存这份样本').length,1);
    console.log('PASS a reply binds to the question the user saw; stale wording refused, original retained for audit and retry deduplicated after restart');
    console.log('PASS personal policy disabled all four host capabilities while Assistant retained its three-tool contract');
    cfg.opencodeEnabled=true;
    cfg.roleModels.assistant.plugin='deepseek';
    await saveSettings(async (method,args)=>(await post('/bridge/'+method,args)).result, cfg);
    await post('/bridge/submitText',['round boundary first']);
    await wait(()=>Boolean(releaseFirstRound));
    await post('/bridge/submitText',['round boundary second']);
    releaseFirstRound();
    await wait(async()=>JSON.parse((await post('/bridge/loadHistory',[])).result).some(m=>m.content==='second turn received'));
    const afterYield=await post('/chief/list',{project:'alpha'});
    for(const goal of boundaryGoals)
      assert.equal(afterYield.filter(row=>row.goal===goal).length,1,'queued input interrupted or duplicated a tool in the batch');
    console.log('PASS queued input let the active model finish both tool calls before starting the next turn');

    await wait(async()=>{
      const jobs=await post('/chief/list',{project:'alpha'});
      return boundaryGoals.every(goal=>jobs.some(row=>row.goal===goal && row.status==='done'));
    });
    const unchangedAssistant=structuredClone(cfg.roleModels.assistant);
    const unchangedStaff=structuredClone(cfg.roleModels.staff);
    routes.chief={model:'chief-replacement-test',key:'chief-replacement-key',path:'/chief-only/v1'};
    cfg.roleModels.chief.deepseek={model:routes.chief.model,key:routes.chief.key,baseUrl:modelOrigin+routes.chief.path};
    assert((await saveSettings(async (method,args)=>(await post('/bridge/'+method,args)).result, cfg)));
    const savedModels=JSON.parse((await post('/bridge/loadSettings',[])).result).roleModels;
    assert.deepEqual(savedModels.assistant,unchangedAssistant);
    assert.deepEqual(savedModels.staff,unchangedStaff);
    changedChiefRequests=[];
    assert((await post('/bridge/submitText',['role routing after Chief change'])).result);
    const changedChiefTicket=await ticketFor('alpha','Independent role routing after Chief change');
    await wait(async()=>(await post('/chief/detail',{project:'alpha',id:changedChiefTicket})).status==='done');
    const changedDetail=await post('/chief/detail',{project:'alpha',id:changedChiefTicket});
    assert.equal(changedDetail.chiefModel,routes.chief.model);
    assert(changedDetail.nodes.every(node=>node.model===routes.staff.model));
    assert((await post('/bridge/submitText',['@alpha 更换 Chief 模型后还有记录吗？'])).result);
    await wait(async()=>(await history()).some(m=>m.content==='已用新的 Chief 模型答复'));
    assert.deepEqual([...new Set(changedChiefRequests)].sort(),['assistant','consult','plan','report','work']);
    console.log('PASS same-provider model, URL, key, prompt and tool routing were independent; changing only Chief affected planning, reporting and @Chief');
  } finally {
    await stop();api.closeAllConnections();await new Promise(resolve=>api.close(resolve));
    const target=fs.realpathSync(temp);
    if(path.dirname(target)===fs.realpathSync(os.tmpdir()) && path.basename(target).startsWith('reduction-chief-test-')){
      fs.rmSync(target,{recursive:true,force:true,maxRetries:4,retryDelay:200});
    }
  }
}
async function run() {
  if (process.argv.includes('--paged-continuation')) return require('./workspace-paged-continuation.cjs')();
  await main();
  if (process.argv.length === 2) await require('./workspace-paged-continuation.cjs')();
}
run().catch(e=>{console.error(e);process.exitCode=1;});
