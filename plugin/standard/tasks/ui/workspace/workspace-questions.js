import { createTextField } from './js/components/text-field.js';
import { chooseCard, readCardDirectory } from './js/features/cards/folder-menu.js';
import { cardLinkMarkdown } from './js/features/cards/card-link-text.js';
import { LEDGER_CARD } from './js/core/state.js';
// Questions exist on the host. Opening or dismissing their view never answers one.
export function userQuestions(api,displayText,changed) {
  const element=(tag,text)=>Object.assign(document.createElement(tag),{textContent:text || ''});
  const button=(text,action)=>{
    const node=element('button',text);node.type='button';node.className='secondary-btn';node.onclick=action;return node;
  };
  const banner=element('section');banner.className='user-question-notice';banner.hidden=true;
  banner.setAttribute('aria-label','助手的问题');
  const caption=element('strong'), more=button('其他问题',openInbox),inline=element('div');
  banner.append(caption,more,inline);document.getElementById('streamPage').prepend(banner);
  let entries=[],snapshot='',loading=null,dialog,updateDialog;
  const draftKey='reduction.questionDrafts.v1';
  const drafts=new Map(),removedDrafts=new Set();
  let unreadableDrafts=false,answering=0;
  function restoreDrafts(){
    const raw=localStorage.getItem(draftKey);
    const entries=raw===null?[]:JSON.parse(raw);
    if(!Array.isArray(entries) || entries.some(row=>!Array.isArray(row) || row.length!==2 || row.some(value=>typeof value!=='string')))
      throw new Error('回答草稿格式无法读取');
    for(const [id,text] of entries)if(!drafts.has(id) && !removedDrafts.has(id))drafts.set(id,text);
  }
  try{restoreDrafts();}catch(_){unreadableDrafts=true;}
  function saveDrafts(){
    if(unreadableDrafts){restoreDrafts();unreadableDrafts=false;}
    if(drafts.size)localStorage.setItem(draftKey,JSON.stringify([...drafts]));
    else localStorage.removeItem(draftKey);
  }
  function prepareUpdateInstall(){
    if(answering)return '回答正在发送，请完成后再安装更新';
    try{saveDrafts();return null;}
    catch(_){return '回答草稿暂时无法保存，请稍后再点安装更新';}
  }
  const taskPage=document.getElementById('runRows');
  const inboxView=element('details');inboxView.className='task-inbox';
  const tab=element('summary','待你回答'),rows=element('div');inboxView.append(tab,rows);
  taskPage.before(inboxView);
  inboxView.ontoggle=()=>{
    taskPage.hidden=inboxView.open;
    if(inboxView.open){rows.replaceChildren(list());refresh().catch(e=>{if(!snapshot)rows.textContent=e.message;});}
  };
  const pending=()=>entries.filter(q=>!q.answered);
  const hasDescription=q=>Object.hasOwn(q,'event') || Object.hasOwn(q,'decision');
  function description(q) {
    const workspace = displayText(q.project || '对话');
    const decision = displayText(q.decision || q.text);
    // Already-open clients may briefly receive a question from an older host.
    const title = displayText(q.title || '');
    const event = hasDescription(q) ? displayText(q.event || '') :
      (title && title !== decision && title.length <= 60 && !/[？?]$/.test(title) ? title : '');
    const context = event && event !== decision ? event.replace(/[。；;\s]+$/,'') + '。' : '';
    return { workspace, context, decision, full: workspace + '：' + context + decision };
  }
  function prompt(q) {
    const {workspace,context,decision} = description(q);
    const text = element('span');
    text.className = 'question-description';
    const project = element('b',workspace + '：');
    project.className = 'question-workspace';
    text.append(project,document.createTextNode(context),element('strong',decision));
    return text;
  }
  function questionSources(q) {
    if (hasDescription(q)) return q.sourceText ? [displayText(q.sourceText)] : [];
    const title = q.title !== q.text ? q.title : '';
    const sources = [q.sourceText || title, q.context].filter(Boolean).map(displayText);
    return [...new Set(sources)];
  }
  function formKey(q) { return JSON.stringify([q.version, description(q).full, questionSources(q), q.reviewAvailable, q.choices]); }
  function refresh(afterMutation=false){
    if(loading)return afterMutation ? loading.catch(()=>{}).then(()=>refresh()) : loading;
    loading=api('questions').then(items=>{
      const key=JSON.stringify(items);
      if(key===snapshot)return;
      snapshot=key;entries=items;
      const questions=pending();banner.hidden=!questions.length;
      tab.textContent='待你回答（'+questions.length+'）';
      if(inboxView.open)rows.replaceChildren(list());
      const q=questions[0];more.hidden=questions.length<2;
      if(q){
        caption.textContent='待你回答';
        if(inline.dataset.formKey!==formKey(q)){inline.replaceChildren(form(q));inline.dataset.formKey=formKey(q);}
      }else{inline.replaceChildren();delete inline.dataset.formKey;}
      updateDialog?.();changed();
    }).finally(()=>{loading=null;});
    return loading;
  }
  function form(q){
    const form=element('form');form.className='user-question';
    const question=prompt(q);
    const details=element('details');
    const sources=questionSources(q);
    if (sources.length) details.append(element('summary','查看上文'),...sources.map(text=>element('p',text)));
    const note=createTextField({ multiline: true, rows: 2, maxLength: 2000, label: '你的回答' });
    note.placeholder=q.kind==='review'?'需要修改时，请写明哪里要改':'写下你的回答';
    note.value=drafts.get(q.version) || '';
    note.dataset.questionVersion=q.version;
    note.oninput=()=>{
      removedDrafts.delete(q.version);
      if(note.value)drafts.set(q.version,note.value);else drafts.delete(q.version);
      try{saveDrafts();status.textContent='';}
      catch(_){status.textContent='回答草稿暂时无法保存，请保留此页。';}
      // The same question can be open in the banner, task detail and inbox.
      for(const field of document.querySelectorAll('.user-question textarea')){
        if(field!==note && field.dataset.questionVersion===q.version)field.value=note.value;
      }
    };
    const status=element('p');status.setAttribute('role','status');
    const actions=element('div');actions.className='chief-actions';
    const cite=button('引用卡片',()=>{
      const start=note.selectionStart, end=note.selectionEnd;
      let cards;
      try {
        cards=(readCardDirectory() || []).filter(card=>card.id && card.name && card.name!==LEDGER_CARD);
      } catch {
        status.textContent='无法读取卡片列表，请重试';return;
      }
      if(!cards.length){status.textContent='暂无可引用的卡片';return;}
      status.textContent='';
      chooseCard(cite,'',cards,id=>{
        if(!note.isConnected || note.disabled)return;
        const card=cards.find(entry=>entry.id===id);
        const reference=cardLinkMarkdown(card.name,card.id);
        if(note.value.length-(end-start)+reference.length>note.maxLength){
          status.textContent='加入卡片后会超过 2000 字，请缩短回答';note.focus();return;
        }
        note.setRangeText(reference,start,end,'end');
        note.dispatchEvent(new Event('input',{bubbles:true}));
        note.focus();
      });
    });
    actions.append(cite);
    const choices=q.kind==='review'?[['符合要求','accepted'],['需要修改','returned']]:[[q.subject==='mention'?'回复主管':'回复助手','input']];
    async function answer(decision){
      const value=decision==='archive'?'':note.value.trim();
      if((decision==='returned' || decision==='input') && !value){status.textContent='请先填写回答';note.focus();return;}
      const controls=actions.querySelectorAll('button');
      controls.forEach(b=>b.disabled=true);note.disabled=true;
      answering++;
      try{
        const reply = {project:q.project,order:q.order,version:q.version,questionText:q.text,decision,note:value};
        if (q.decision) reply.displayedDecision = q.decision;
        await api('answer',reply);
      }catch(e){
        status.textContent=e.message;controls.forEach(b=>b.disabled=false);note.disabled=false;
        refresh(true).catch(()=>{});return;
      }finally{answering--;}
      drafts.delete(q.version);removedDrafts.add(q.version);
      status.textContent=decision==='archive'?'已从待回答中收起':'已收到你的回答';
      try{saveDrafts();}catch(_){status.textContent+='。草稿记录暂时无法更新，请保留此页。';}
      await refresh(true).catch(e=>{status.textContent+='。刷新失败：'+e.message;});
      if(decision==='input'){
        if(dialog?.open)dialog.close();
        document.getElementById('tabStream').click();
      }
    }
    for(const option of q.choices || [])actions.append(button(option,()=>{note.value=option;answer('input');}));
    for(const [label,decision] of choices) {
      if (decision === 'accepted' && q.reviewAvailable === false) continue;
      actions.append(button(label,()=>answer(decision)));
    }
    if(q.kind==='input')actions.append(button('无需再问',()=>answer('archive')));
    form.onsubmit=e=>e.preventDefault();
    form.append(question,note,actions,status);
    if(sources.length)form.append(details);
    return form;
  }
  function openInbox(selected){
    if(dialog?.open)return;
    dialog=element('dialog');dialog.className='chief-review question-inbox';
    const select=element('select');select.setAttribute('aria-label','选择待回答的问题');
    const pane=element('div');
    function show(){
      const previous=select.value || selected;
      const items=pending();
      if(!items.length){dialog.close();return;}
      select.replaceChildren(...items.map(q=>new Option(description(q).full,q.version)));
      if(items.some(q=>q.version===previous))select.value=previous;
      function choose(){
        const q=items.find(q=>q.version===select.value);
        if(q && pane.dataset.formKey!==formKey(q)){pane.replaceChildren(form(q));pane.dataset.formKey=formKey(q);}
      }
      select.onchange=choose;choose();
    }
    dialog.append(element('h3','待你回答'),select,pane,button('关闭',()=>dialog.close()));
    updateDialog=show;
    dialog.onclose=()=>{dialog.remove();dialog=null;updateDialog=null;};
    document.body.append(dialog);dialog.showModal();show();refresh().catch(()=>{});
  }
  function list(project){
    const section=element('section');section.className='task-question-list';
    section.setAttribute('aria-label','待你回答');
    const items=pending().filter(q=>project===undefined || q.project===project);
    if(!items.length){
      section.append(element('p',snapshot?'暂无待确认的问题':'正在读取问题…'));return section;
    }
    const ul=element('ul');
    for (const q of items) {
      const li=element('li'), entry=button('',()=>openInbox(q.version));
      entry.setAttribute('aria-label',description(q).full);
      entry.append(prompt(q),element('small',q.kind==='review'?'确认交付 ›':'回答 ›'));
      li.append(entry);ul.append(li);
    }
    section.append(ul);
    return section;
  }
  const poll=()=>{if(!document.hidden)refresh().catch(()=>{});};
  poll();setInterval(poll,15000);document.addEventListener('visibilitychange',poll);
  return {find:(project,order)=>entries.find(q=>q.project===project && q.order===order),form,refresh,list,
    hasUnsentDrafts:()=>answering>0 || [...drafts.values()].some(value=>value.length>0),prepareUpdateInstall};
}
