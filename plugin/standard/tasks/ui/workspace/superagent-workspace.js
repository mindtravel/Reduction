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
export function renderSuperAgentWorkspace(target, data, {read, change, page, back, fail, waiting, session, reassign, cardUndo, desktop=false}) {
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
  const sessions=data.agentSessions;
  const sessionById=new Map((sessions?.sessions || []).map(item=>[item.id,item]));
  const executors=sessions?.executors || [];
  const executorLabel=id=>executors.find(item=>item.id===id)?.label || id;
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
    // Who does it, and what its session is doing now, belong to the ticket itself.
    if(ticket.worker?.executor)item.append(node('p','执行者：'+executorLabel(ticket.worker.executor),'waiting-status'));
    const own=sessionById.get(ticket.worker?.agentSession);
    if(own){
      const line=[sessionStates[own.state] || own.state,own.latest].filter(Boolean).join(' · ');
      if(line)item.append(node('p',line,'waiting-status'));
    }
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
    if(own)actions.append(readToggle(item,own.id,session,fail));
    item.append(actions);
    const others=executors.filter(choice=>choice.id!==ticket.worker?.executor);
    if(!ticket.ended && reassign && others.length){
      const line=node('div',undefined,'waiting-question-actions');
      const choice=node('select');choice.setAttribute('aria-label','换给谁做');
      for(const option of others)choice.append(new Option(option.label,option.id));
      if(sessionView.targets.has(ticket.ticket_id))choice.value=sessionView.targets.get(ticket.ticket_id);
      choice.addEventListener('change',()=>sessionView.targets.set(ticket.ticket_id,choice.value));
      line.append(choice,act('换人',()=>reassign(ticket.ticket_id,choice.value)));
      line.dataset.reassign='';
      item.append(line);
    }
    if(own && sessionView.reads.has(own.id))showRead(item,sessionView.reads.get(own.id));
    if(cardUndo)offerCardUndo(item,ticket.ticket_id,cardUndo,fail);
    target.append(item);
  }
  if(sessions)renderOtherSessions(target,sessions,new Set(tickets.map(t=>t.worker?.agentSession).filter(Boolean)),{session,fail});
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

const undoProblems = {undone:'已撤销', changed:'之后又被改过', deleted:'已被删除', protected:'受保护',
  path_conflict:'原位置已被别的卡占用', attachment_missing:'缺少原附件'};

/**
 * Undoes every card change this ticket made, after the person sees which cards go back and which
 * are skipped. A ticket that changed no card, or none that can still go back, offers nothing.
 */
function offerCardUndo(row, id, {preview, undo}, fail) {
  const batch=preview(id);
  const cards=batch?.status==='found' && Array.isArray(batch.cards) ? batch.cards : [];
  if(!cards.some(card=>card.state==='available'))return;
  const name=card=>card.path || card.cardId;
  const bar=node('div',undefined,'chief-actions');
  bar.dataset.cardUndo='';
  const open=button('撤销这次任务的卡片改动',()=>{
    open.hidden=true;
    const plan=node('div',undefined,'waiting-status');
    for(const card of cards){
      plan.append(node('p',card.state==='available' ? '撤回：'+name(card) : '跳过：'+name(card)+'（'+(undoProblems[card.state] || card.state)+'）'));
    }
    const confirm=button('确认撤销',()=>{
      let result;
      try{result=undo(id);}catch(error){fail(error);return;}
      const done=(result?.undone || []).length, skipped=(result?.skipped || []).length;
      plan.replaceChildren(node('p',done ? '已撤回 '+done+' 张卡'+(skipped?'，跳过 '+skipped+' 张':'') :
        skipped ? '没有撤回：'+skipped+' 张卡都已不能撤销' : '没有撤销：'+(result?.status || '不可用')));
      plan.querySelector('p').dataset.cardUndoResult='';
    });
    const cancel=button('取消',()=>{plan.remove();open.hidden=false;});
    plan.append(confirm,cancel);
    bar.append(plan);
  });
  bar.append(open);
  row.append(bar);
}

const sessionStates = {working:'进行中', blocked:'等人处理', waiting:'等人处理', done:'已结束'};
/** What the person opened or chose survives the panel's periodic re-render. */
const sessionView = {reads:new Map(), targets:new Map()};

/** Shows or hides a session's recent entries under [row]. */
function readToggle(row, id, session, fail) {
  const view=button(sessionView.reads.has(id)?'收起':'查看会话',async()=>{
    if(sessionView.reads.has(id)){
      sessionView.reads.delete(id);row.querySelector('.agent-session-read')?.remove();view.textContent='查看会话';return;
    }
    try{sessionView.reads.set(id,await session({action:'read',id,limit:20}));}catch(error){fail(error);return;}
    showRead(row,sessionView.reads.get(id));view.textContent='收起';
  });
  return view;
}

/**
 * The coding-assistant sessions no task uses: the ones the person opened in their own program. They
 * are only shown here, with what each is doing; the person works with them in that program.
 */
function renderOtherSessions(target, data, owned, {session, fail}) {
  const rows=(Array.isArray(data.sessions)?data.sessions:[]).filter(item=>!owned.has(item.id));
  const missing=data.unavailable || [];
  if(!rows.length && !missing.length)return;
  const section=node('section',undefined,'agent-sessions');
  section.dataset.agentSessions='';
  section.append(node('h3','其他编程助手会话'));
  for(const problem of missing)section.append(node('p',problem.reason,'chief-error'));
  for(const item of rows){
    const row=node('article',undefined,'chief-space');
    row.dataset.agentSession=item.id;
    const header=node('div',undefined,'chief-row-name');
    header.append(node('strong',item.title || item.agent),node('span',sessionStates[item.state] || item.state || '未知','chief-count'));
    row.append(header);
    const when=item.updatedAt?new Date(item.updatedAt):null;
    const place=[item.agent,item.folder,when && Number.isFinite(when.getTime())?when.toLocaleString():''].filter(Boolean).join(' · ');
    row.append(node('p',place,'waiting-status'));
    if(item.latest)row.append(node('p',item.latest));
    const bar=node('div',undefined,'chief-actions');bar.append(readToggle(row,item.id,session,fail));row.append(bar);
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
