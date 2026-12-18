import assert from 'node:assert/strict';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';
import {openPreview,previewTaskActivity} from '../../../support/browser/playwright-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';

const {machine,location}=await readDocumentedMachine(
  new URL('../../../../../docs/plugin/harness/task-progress.md',import.meta.url),
  {section:'接收与进度',labels:{TP01:'宿主确认保存',TP02:'保存被拒',TP03:'原消息开始回应',
    TP04:'工具开始',TP05:'收到错误',TP06:'重试返回',TP07:'工单结束',TP08:'旧会话已退出'}});
const preview=await openPreview();
try {
  for(const width of [1024,390]) {
    const page=await preview.newPage({viewport:{width,height:810}});
    await page.addInitScript(({settings,activity})=>{
      const history=[];
      window.Android={loadSettings:()=>JSON.stringify(settings),listCards:()=> '[]',agentActivity:()=>activity,
        loadHistory:()=>JSON.stringify(history),hasMicPermission:()=>true,voiceState:()=>JSON.stringify({state:'IDLE'}),
        submitText:content=>new Promise(resolve=>{window.accept=ok=>{
          if(ok)history.push({role:'user',content,id:'original',at:1});
          window.accept=null; resolve(ok);
        };})};
    },{settings:previewSettings(),activity:previewTaskActivity()});
    await page.goto(preview.origin+'/?capture=1');
    await page.waitForSelector('#splash',{state:'hidden'});
    const input=page.locator('#textInput');
    if(!await input.isVisible())await page.click('#micBtn');
    const receipt=page.locator('.msg-row.user [data-received]');
    const trace=[];
    const edge=(event,state)=>trace.push({event,state});
    for(const ok of [false,true]) {
      await input.fill('帮我检查代码');
      await input.press('Enter');
      await page.waitForFunction(()=>!!window.accept);
      assert.equal(await receipt.count(),0);
      await page.evaluate(ok=>window.accept(ok),ok);
      if(!ok) {
        await page.waitForFunction(()=>!document.querySelector('.msg-row.user'));
        assert.equal(await receipt.count(),0,location('TP02'));edge('TP02','Local');
      }
    }
    assert.equal(await page.evaluate(()=>JSON.parse(window.Android.loadHistory()).length),1);
    await receipt.waitFor({state:'visible',timeout:2000}).catch(()=>assert.fail(location('TP01')+' 未在原消息显示已收到'));
    assert.equal(await receipt.count(),1,location('TP01'));
    assert.equal(await receipt.textContent(),'已收到');
    assert(await receipt.isVisible());
    await page.evaluate(()=>window.Native.onReplyBegin('turn','帮我检查代码'));
    assert.equal(await page.locator('.msg-row.user').count(),1);
    assert.equal(await receipt.count(),1);
    edge('TP01','Accepted');
    await page.evaluate(()=>window.Native.onChatDone('turn','开始核对'));
    assert.equal(await receipt.count(),0,location('TP03'));edge('TP03','Responding');
    const render=async (phase, extra={})=>page.evaluate(async ({phase,extra})=>{
      const {renderSuperAgentWorkspace}=await import('/superagent-workspace.js');
      const target=document.querySelector('#fixture')||document.body.appendChild(document.createElement('div'));
      target.id='fixture';
      const progress={step:'处理卡片',at:'2026-12-14T09:42:15Z',phase,
        ...(phase==='failed'?{reason:'参数不符',attempts:2}:{})};
      const worker={running:true,progress,...extra.worker};
      renderSuperAgentWorkspace(target,{tickets:[{title:'隔离任务',ticket_id:'one',state:'working',...extra,worker}]},{});
      return target.querySelector('[data-worker-progress]')?.textContent || '';
    },{phase,extra});
    const failureCard=await page.evaluate(async()=>{
      const {renderSuperAgentWorkspace}=await import('/superagent-workspace.js');
      const target=document.querySelector('#fixture')||document.body.appendChild(document.createElement('div'));
      target.id='fixture';
      renderSuperAgentWorkspace(target,{tickets:[{title:'失败任务',ticket_id:'two',state:'working',
        failure:{code:'execution_environment_unavailable',user_message:'执行环境没能启动',
          message:'执行环境没能启动（execution_environment_unavailable）：fatal: failed to stat \'~/.local/share/reduction/native-runtime/superagent-beta\': Permission denied'},
        worker:{running:false,turnStatus:{state:'failed'},lastError:{message:'raw detail'}}}]},{});
      return {text:target.textContent,errors:[...target.querySelectorAll('p')].filter(node=>node.textContent.includes('Permission denied')).length};
    });
    assert(failureCard.text.includes('Permission denied'),'task failure detail was not shown');
    assert(failureCard.text.includes('执行环境没能启动（execution_environment_unavailable）'));
    assert.equal(failureCard.errors,1,'task failure detail should not repeat the raw worker error');
    const started=await render('started');
    assert.match(started,/处理卡片.*等待结果/,location('TP04'));
    assert.match(started,/\d\d:\d\d/,location('TP04'));
    edge('TP04','Started');
    assert.equal(await render('started',{worker:{running:false}}),'',location('TP08'));
    const second=[...trace,{event:'TP08',state:'Clear'}];
    assert.match(await render('failed'),/参数不符.*2/,location('TP05'));edge('TP05','Failed');
    assert.match(await render('returned'),/已返回/,location('TP06'));edge('TP06','Returned');
    assert.equal(await render('returned',{ended:{outcome:'completed'}}),'',location('TP07'));edge('TP07','Clear');
    const ready={ended:{outcome:'completed'},resultCards:{'id/一':'论文 <对照>'}};
    await render('returned',ready);
    await render('returned',ready);
    const link=page.locator('#fixture a.card-link');
    assert.equal(await link.count(),1);
    assert.equal(await link.textContent(),'论文 <对照>');
    assert.equal(await link.getAttribute('href'),'#card='+encodeURIComponent('id/一'));
    await render('returned',{ended:ready.ended});
    assert.equal(await link.count(),0);
    // Coding-assistant sessions sit in the same task list: a ticket's own and the person's, one set of actions.
    const sessions=await page.evaluate(async()=>{
      const {renderSuperAgentWorkspace}=await import('/superagent-workspace.js');
      const target=document.querySelector('#fixture');
      const calls=[];
      const session=async args=>{calls.push(args);return args.action==='read'?
        {entries:[{kind:'message',role:'assistant',text:'改好了'},{kind:'tool',name:'shell',state:'completed'}]}:{session:'p/s9'};};
      renderSuperAgentWorkspace(target,{tickets:[{title:'修测试',ticket_id:'t',state:'working',worker:{agentSession:'p/s1'}}],
        agentSessions:{agents:{p:['a','b']},unavailable:[],sessions:[
          {id:'p/s1',agent:'a',state:'working',folder:'C:/w',title:'修测试',latest:'正在改',updatedAt:1,actions:['read','send','stop','hand_off']},
          {id:'p/pane:7',agent:'b',state:'working',title:'自己开的终端',actions:[]}]}},{session,fail:error=>{throw error;}});
      const rows=[...target.querySelectorAll('[data-agent-session]')];
      const first=rows[0];
      const press=text=>[...first.querySelectorAll('button')].find(b=>b.textContent===text).click();
      press('查看');await new Promise(r=>setTimeout(r,0));
      const read=first.querySelector('.agent-session-read')?.textContent || '';
      press('转交');await new Promise(r=>setTimeout(r,0));
      return {count:rows.length,owner:first.textContent.includes('任务：修测试'),read,calls,
        buttons:[...first.querySelectorAll('button')].map(b=>b.textContent),
        options:[...first.querySelectorAll('option')].map(o=>o.value),
        bare:rows[1].querySelectorAll('button,textarea,select').length};
    });
    assert.equal(sessions.count,2);
    assert(sessions.owner,'a ticket\'s session should name its task');
    assert.match(sessions.read,/助手：改好了.*shell/);
    assert.deepEqual(sessions.options,['b']);
    assert.deepEqual(sessions.calls.map(c=>c.action),['read','hand_off']);
    assert.equal(sessions.calls[1].agent,'b');
    assert(sessions.buttons.includes('停止') && sessions.buttons.includes('发送'));
    assert.equal(sessions.bare,0,'an unreported session offers no actions');
    console.log(width,machine.verifyCoverage([trace,second]));
    await page.close();
  }
} finally {await preview.close();}
