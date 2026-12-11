import { renderText } from './js/rendering/text.js';

const labels = {
  working:'已派工', 'working/queued':'等待执行器', idle:'等待后续', interrupted:'执行器已中断',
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

/** Native Core records and real Session facts; no legacy Plan or review inference. */
export function renderSuperAgentWorkspace(target, data, {read, change, page, back, fail, desktop=false}) {
  // These controls belong to the native resource view, not the directory's horizontal row.
  if(!target.ownerDocument.getElementById('native-workspace-style')){
    const style=node('style',`
      .native-workspace {overflow-wrap:anywhere}
      .native-workspace [data-native-ticket] {display:block;padding:12px 0;min-width:0}
      .native-workspace [data-native-ticket] p {white-space:pre-wrap;margin:8px 0}
      .native-workspace .chief-actions {margin:10px 0 0}
      .native-workspace button {flex:none;height:auto;min-height:36px;min-width:64px;padding:6px 10px;
        border:1px solid var(--border);border-radius:6px;background:var(--panel);color:var(--text);font:inherit}
      .native-workspace button:enabled:hover {background:var(--panel-2)}
      .native-workspace button:focus-visible {outline:2px solid var(--field-focus,var(--accent));outline-offset:-2px}
    `);
    style.id='native-workspace-style';target.ownerDocument.head.append(style);
  }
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
    const status=ticket.ended && ticket.worker?.running ? '工单已结束，执行器正在退出' :
      ticket.state==='working' && ticket.worker?.turnStatus?.state==='failed' ? '执行器发生错误' :
      labels[ticket.state] || ticket.state;
    header.append(node('strong',ticket.title),node('span',status,'chief-count'));
    item.append(header);
    if(!ticket.ended && ticket.worker?.turnStatus?.state==='failed' && ticket.worker.lastError?.message)
      item.append(node('p',ticket.worker.lastError.message,'chief-error'));
    if(ticket.preview)item.append(node('p',ticket.preview));
    if(ticket.attention?.question)item.append(node('p',ticket.attention.question));
    const actions=node('div',undefined,'chief-actions');
    const act=(name,fn)=>button(name,async()=>{try{await fn();}catch(error){fail(error);}});
    actions.append(act('查看结果',()=>read(ticket.read || 'ticket/'+ticket.ticket_id+'/result')));
    if(!ticket.ended)actions.append(act('停止',()=>change('cancel',ticket.ticket_id)));
    if(ticket.ended || ticket.state==='idle' || ticket.state.startsWith('person/'))
      actions.append(act('重试',()=>change('retry',ticket.ticket_id)));
    item.append(actions);target.append(item);
  }
  if(!tickets.length)target.append(node('p',desktop?
    '暂无工单。可以在对话中点名这个文件夹并说明需求。':
    '暂无工单。可以在对话中点名这个工作区并说明需求。'));
  const offset=Number(data.offset || 0);
  if(offset>0 || data.has_more){
    const navigation=node('div',undefined,'chief-pager');
    const previous=button('上一页',()=>page(Math.max(0,offset-30)));
    previous.disabled=offset===0;
    const next=button('下一页',()=>page(offset+30));next.disabled=!data.has_more;
    navigation.append(previous,node('span','共 '+data.tickets_total+' 项'),next);target.append(navigation);
  }
}
