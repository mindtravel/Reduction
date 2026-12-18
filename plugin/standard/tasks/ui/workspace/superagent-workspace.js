import { renderText } from './js/rendering/text.js';

const labels = {
  working:'任务执行中', 'working/queued':'等待执行器', idle:'等待后续', interrupted:'执行器已中断',
  'person/review':'待查看', 'person/blocked':'需要补充', 'person/failed':'执行遇到问题',
  'person/answer':'等待答复', 'person/delivery':'输入尚未送达', ready:'已完成', completed:'已完成', merged:'已合并',
  dropped:'已结束', cancelled:'已停止', stopped:'已停止'
};
const node = (tag, text, cls) => {
  const result=document.createElement(tag);if(text!==undefined)result.textContent=String(text);if(cls)result.className=cls;return result;
};
const button = (text, action) => {
  const result=node('button',text,'secondary-btn');result.type='button';
  result.onclick=async()=>{result.disabled=true;try{await action();}finally{result.disabled=false;}};
  return result;
};

function ensureStyles(target){
  // These controls belong to the native resource view, not the directory's horizontal row.
  if(target.ownerDocument.getElementById('native-workspace-style'))return;
  const style=node('style',`
    .native-workspace {overflow-wrap:anywhere}
    .native-workspace [data-native-ticket] {display:block;padding:12px 0;min-width:0}
    .native-workspace [data-native-ticket] p {white-space:pre-wrap;margin:8px 0}
    .native-workspace .chief-actions {margin:10px 0 0}
    .native-workspace button {flex:none;height:auto;min-height:36px;min-width:64px;padding:6px 10px;
      border:1px solid var(--border);border-radius:6px;background:var(--panel);color:var(--text);font:inherit}
    .native-workspace button:enabled:hover {background:var(--panel-2)}
    .native-workspace button:focus-visible {outline:2px solid var(--field-focus,var(--accent));outline-offset:-2px}
    .native-workspace .waiting-question {display:block;padding:14px 0;min-width:0;border-top:1px solid var(--border)}
    .native-workspace .waiting-question:first-of-type {border-top:0}
    .native-workspace .waiting-question-title {display:block;font-weight:600;margin-bottom:6px}
    .native-workspace .waiting-question-text {white-space:pre-wrap;margin:8px 0;overflow-wrap:anywhere}
    .native-workspace .waiting-confirmation-line {margin:4px 0;overflow-wrap:anywhere}
    .native-workspace .waiting-confirmation-commits {font-weight:600}
    .native-workspace .waiting-answer {display:block;width:100%;min-height:64px;resize:vertical;margin:0}
    .native-workspace .waiting-question-actions {display:flex;align-items:center;gap:8px;flex-wrap:wrap;margin:8px 0 0}
    .native-workspace .waiting-status {color:var(--muted);font-size:.9em}
    .native-workspace .waiting-empty {padding:24px 0;color:var(--muted)}
  `);
  style.id='native-workspace-style';target.ownerDocument.head.append(style);
}

/** Native Core records and real Session facts; no legacy Plan or review inference. */
export function renderSuperAgentWorkspace(target, data, {read, change, page, back, fail, waiting, session, desktop=false}) {
  ensureStyles(target);
  target.classList.add('native-workspace');
  target.replaceChildren();
  const master=data.master || {}, status=master.turnStatus?.state;
  const summary=node('p', master.running ? '主会话正在处理' :
    master.lastError && status==='failed' ? '主会话执行失败' :
    master.needsResume ? '主会话等待恢复' : master.exists ? '主会话空闲' : (desktop?'等待模型配置':'等待工作区模型配置'));
  summary.dataset.nativeSessionStatus=master.running?'running':status || 'unavailable';
  target.append(summary);
  if(master.lastError?.message)target.append(node('p','最近一次错误：'+master.lastError.message,'chief-error'));
  for(const [name,health] of Object.entries(data.health || {})){
    if(health.state==='error')target.append(node('p',health.detail || name,'chief-error'));
  }
  if(typeof data.text==='string'){
    target.append(button('返回任务',back));
    const body=node('div',undefined,'chief-detail');body.style.whiteSpace='pre-wrap';body.style.overflowWrap='anywhere';
    renderText(body,data.text);target.append(body);
    if(data.next_query)target.append(button('下一段',()=>read(data.next_query)));
    return;
  }
  if(data.engine?.evaluatingCount)target.append(node('p','待完成评估的需求：'+data.engine.evaluatingCount));
  if(data.waiting_total)target.append(node('p','等待设备确认的消息：'+data.waiting_total));
  const tickets=data.tickets || [];
  for(const ticket of tickets){
    const item=node('article',undefined,'chief-space');
    item.dataset.nativeTicket=ticket.ticket_id;
    const header=node('div',undefined,'chief-row-name');
    const status=ticket.ended && ticket.worker?.running ? '任务已结束，执行器正在退出' :
      ticket.state==='working' && ticket.worker?.turnStatus?.state==='failed' ? '执行器发生错误' :
      labels[ticket.state] || ticket.state;
    header.append(node('strong',ticket.title),node('span',status,'chief-count'));
    item.append(header);
    const progress=ticket.worker?.progress;
    if(!ticket.ended && ticket.state==='working' && ticket.worker?.running && progress){
      const time=new Date(progress.at);
      const when=Number.isFinite(time.getTime())?' · '+time.toTimeString().slice(0,5):'';
      const repeats=progress.attempts>1?'（连续 '+progress.attempts+' 次）':'';
      const phase=progress.phase==='started'?'等待结果':progress.phase==='returned'?'已返回':
        (progress.reason || '执行失败')+repeats;
      const step=node('p',progress.step+' · '+phase+when,'waiting-status');
      step.dataset.workerProgress='';
      item.append(step);
    }
    const failureMessage=ticket.failure?.message || ticket.failure?.user_message || '';
    if(failureMessage)item.append(node('p',failureMessage,'chief-error'));
    else if(!ticket.ended && ticket.worker?.turnStatus?.state==='failed' && ticket.worker.lastError?.message)
      item.append(node('p',ticket.worker.lastError.message,'chief-error'));
    if(ticket.migrationFailure?.message)item.append(node('p',ticket.migrationFailure.message,'chief-error'));
    if(ticket.preview)item.append(node('p',ticket.preview));
    if(ticket.attention?.question)item.append(node('p',ticket.attention.question));
    const actions=node('div',undefined,'chief-actions');
    for(const [id,name] of Object.entries(ticket.resultCards || {})){
      const link=node('a',name,'card-link');
      link.href='#card='+encodeURIComponent(id);
      link.dataset.cardId=id;
      actions.append(link);
    }
    const act=(name,fn)=>button(name,async()=>{try{await fn();}catch(error){fail(error);}});
    if(!ticket.ended && ticket.attention && waiting)actions.append(act('回答',()=>waiting(ticket.ticket_id)));
    actions.append(act('查看结果',()=>read(ticket.read || 'ticket/'+ticket.ticket_id+'/result')));
    if(!ticket.ended)actions.append(act('停止',()=>change('cancel',ticket.ticket_id)));
    if(ticket.ended || ticket.state==='idle' || ticket.state.startsWith('person/'))
      actions.append(act('重试',()=>change('retry',ticket.ticket_id)));
    item.append(actions);target.append(item);
  }
  if(data.agentSessions)renderAgentSessions(target,data.agentSessions,tickets,{session,fail});
  if(!tickets.length)target.append(node('p',desktop?
    '暂无任务。可以在对话中点名这个文件夹并说明需求。':
    '暂无任务。可以在对话中点名这个工作区并说明需求。'));
  const offset=Number(data.offset || 0);
  if(offset>0 || data.has_more){
    const navigation=node('div',undefined,'chief-pager');
    const previous=button('上一页',()=>page(Math.max(0,offset-30)));
    previous.disabled=offset===0;
    const next=button('下一页',()=>page(offset+30));next.disabled=!data.has_more;
    navigation.append(previous,node('span','共 '+data.tickets_total+' 项'),next);target.append(navigation);
  }
}

/** The 等你 list. It is the same task panel, one form per waiting ticket. */
export function renderWaitingQuestions(target, data, {draftOf, statusOf, onDraft, onSend, onConfirm, onBack}) {
  ensureStyles(target);
  target.classList.add('native-workspace');
  target.replaceChildren();
  const entries=Array.isArray(data?.waiting)?data.waiting:[];
  if(!entries.length){
    target.append(node('p','没有等你回答的问题','waiting-empty'));
    target.append(button('回到全部任务',onBack));
    return;
  }
  for(const entry of entries){
    const confirmation=entry.kind==='confirmation';
    const id=String(confirmation ? entry.id || '' : entry.ticket_id || '');
    const state=statusOf(id), title=entry.title || (confirmation ? '当前对话' : '任务');
    const item=node('article',undefined,'waiting-question'+(confirmation?' waiting-confirmation':''));
    item.dataset.waitingTicket=id;
    if(confirmation)item.dataset.waitingKind='confirmation';
    if(state?.status)item.dataset.waitingStatus=state.status;
    item.append(node('strong',confirmation ? '任务：'+title : title,'waiting-question-title'));
    if(confirmation){
      const scope=entry.scope_value
        ? '同意范围（'+(entry.scope_parameter || '范围')+'）：'+entry.scope_value
        : '同意范围：未指定';
      item.append(node('p',scope,'waiting-confirmation-line waiting-confirmation-scope'));
      item.append(node('p','动作：'+(entry.tool || '')+(entry.description ? '（'+entry.description+'）' : ''),
        'waiting-confirmation-line waiting-confirmation-action'));
      item.append(node('p','是否会提交：'+(entry.commits ? '会提交' : '不会提交'),
        'waiting-confirmation-line waiting-confirmation-commits'));
      const actions=node('div',undefined,'waiting-question-actions');
      const locked=state?.status==='sending' || state?.status==='sent' || state?.status==='handled';
      const allow=node('button','同意','secondary-btn waiting-confirm-allow');
      allow.type='button';allow.disabled=locked;
      allow.onclick=()=>{if(!allow.disabled)onConfirm(id,'allow');};
      const deny=node('button','拒绝','secondary-btn waiting-confirm-deny');
      deny.type='button';deny.disabled=locked;
      deny.onclick=()=>{if(!deny.disabled)onConfirm(id,'deny');};
      actions.append(allow,deny);
      if(state?.status==='sending')actions.append(node('span','处理中…','waiting-status'));
      else if(state?.status==='sent')actions.append(node('span',state.label || '已处理','waiting-status'));
      else if(state?.status==='handled')actions.append(node('span','已处理','waiting-status'));
      else if(state?.status==='failed')actions.append(node('span',state.reason || '处理失败，请重试','waiting-status'));
      if(actions.children.length>2)actions.lastChild.setAttribute('role','status');
      item.append(actions);
    }else{
      const question=node('p',entry.question || '','waiting-question-text');
      question.dataset.waitingQuestion=id;
      item.append(question);
      const input=node('textarea',undefined,'waiting-answer');
      input.rows=2;input.value=draftOf(id) || '';input.placeholder='写下你的回答';
      input.setAttribute('aria-label','回答「'+title+'」的问题');
      input.disabled=state?.status==='sending' || state?.status==='sent';
      input.addEventListener('input',()=>onDraft(id,input.value));
      item.append(input);
      const actions=node('div',undefined,'waiting-question-actions');
      const send=node('button','发送','secondary-btn waiting-send');
      send.type='button';
      send.disabled=input.disabled || !input.value.trim();
      send.onclick=()=>{if(!send.disabled)onSend(id);};
      actions.append(send);
      if(state?.status==='sending')actions.append(node('span','发送中…','waiting-status'));
      else if(state?.status==='sent')actions.append(node('span','已发送，等待处理','waiting-status'));
      else if(state?.status==='failed')actions.append(node('span',state.reason || '发送失败，请重试','waiting-status'));
      if(actions.children.length>1)actions.lastChild.setAttribute('role','status');
      item.append(actions);
    }
    target.append(item);
  }
}

const sessionStates = {working:'进行中', blocked:'等人处理', waiting:'等人处理', done:'已结束'};
/** What the person opened or typed for each session survives the panel's periodic re-render. */
const sessionView = {reads:new Map(), drafts:new Map(), targets:new Map(), notes:new Map()};

/**
 * Every coding-assistant session on this computer, the ones tasks use and the person's own, in one
 * list with one set of actions. The program that runs them is their only record; nothing is kept here
 * beyond what this panel is showing.
 */
function renderAgentSessions(target, data, tickets, {session, fail}) {
  const sessions=Array.isArray(data.sessions)?data.sessions:[];
  const owners=new Map(tickets.filter(t=>t.worker?.agentSession).map(t=>[t.worker.agentSession,t.title]));
  const section=node('section',undefined,'agent-sessions');
  section.dataset.agentSessions='';
  section.append(node('h3','编程助手会话'));
  for(const missing of data.unavailable || [])section.append(node('p',missing.reason,'chief-error'));
  if(!sessions.length && !(data.unavailable || []).length)section.append(node('p','电脑上没有编程助手会话','waiting-status'));
  for(const item of sessions){
    const row=node('article',undefined,'chief-space');
    row.dataset.agentSession=item.id;
    const header=node('div',undefined,'chief-row-name');
    header.append(node('strong',item.title || item.agent),node('span',sessionStates[item.state] || item.state || '未知','chief-count'));
    row.append(header);
    const when=item.updatedAt?new Date(item.updatedAt):null;
    const place=[item.agent,item.folder,when && Number.isFinite(when.getTime())?when.toLocaleString():''].filter(Boolean).join(' · ');
    row.append(node('p',place,'waiting-status'));
    if(owners.has(item.id))row.append(node('p','任务：'+owners.get(item.id),'waiting-status'));
    if(item.latest)row.append(node('p',item.latest));
    const actions=new Set(item.actions || []);
    if(!actions.size)row.append(node('p','这个会话还没有向运行它的程序报到，只能在那边查看','waiting-status'));
    const run=async(args,after)=>{
      try{const result=await session({...args,id:item.id});sessionView.notes.set(item.id,after(result));}
      catch(error){sessionView.notes.set(item.id,'');fail(error);}
    };
    const bar=node('div',undefined,'chief-actions');
    if(actions.has('read')){
      const view=button(sessionView.reads.has(item.id)?'收起':'查看',async()=>{
        if(sessionView.reads.has(item.id)){
          sessionView.reads.delete(item.id);row.querySelector('.agent-session-read')?.remove();view.textContent='查看';return;
        }
        try{sessionView.reads.set(item.id,await session({action:'read',id:item.id,limit:20}));}catch(error){fail(error);return;}
        showRead(row,sessionView.reads.get(item.id));view.textContent='收起';
      });
      bar.append(view);
    }
    if(actions.has('stop') && item.state==='working')bar.append(button('停止',()=>run({action:'stop'},()=>'已请它停下')));
    row.append(bar);
    if(actions.has('send')){
      const input=node('textarea',undefined,'waiting-answer');
      input.rows=1;input.placeholder='发一句话给这个会话';input.value=sessionView.drafts.get(item.id) || '';
      input.addEventListener('input',()=>sessionView.drafts.set(item.id,input.value));
      const line=node('div',undefined,'waiting-question-actions');
      line.append(button('发送',()=>{
        const text=input.value.trim();if(!text)return;
        return run({action:'send',text},()=>{sessionView.drafts.delete(item.id);input.value='';return '已发送';});
      }));
      row.append(input,line);
    }
    // A session is handed to another assistant of the same program, as that program lists them.
    const takers=(data.agents?.[item.id.split('/')[0]] || []).filter(agent=>agent!==item.agent);
    if(actions.has('hand_off') && takers.length){
      const line=node('div',undefined,'waiting-question-actions');
      const choice=node('select');choice.setAttribute('aria-label','接手的助手');
      for(const agent of takers)choice.append(new Option(agent,agent));
      if(sessionView.targets.has(item.id))choice.value=sessionView.targets.get(item.id);
      choice.addEventListener('change',()=>sessionView.targets.set(item.id,choice.value));
      line.append(choice,button('转交',()=>run({action:'hand_off',agent:choice.value},result=>'已交给 '+choice.value+'：'+result.session)));
      row.append(line);
    }
    const note=sessionView.notes.get(item.id);
    if(note){const status=node('p',note,'waiting-status');status.setAttribute('role','status');row.append(status);}
    if(sessionView.reads.has(item.id))showRead(row,sessionView.reads.get(item.id));
    section.append(row);
  }
  target.append(section);
}

function showRead(row, data) {
  row.querySelector('.agent-session-read')?.remove();
  const body=node('div',undefined,'agent-session-read chief-detail');
  for(const entry of data?.entries || []){
    body.append(entry.kind==='tool' ? node('p','［'+entry.name+' · '+entry.state+'］','waiting-status') :
      node('p',(entry.role==='assistant'?'助手：':'用户：')+entry.text));
  }
  if(!body.children.length)body.append(node('p','没有内容','waiting-status'));
  row.append(body);
}
