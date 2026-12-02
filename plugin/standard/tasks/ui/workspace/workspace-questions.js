import { createTextField, fitTextArea } from './js/components/text-field.js';
import { chooseCard, readCardDirectory } from './js/features/cards/folder-menu.js';
import { cardLinkMarkdown } from './js/features/cards/card-link-text.js';
import { LEDGER_CARD } from './js/core/state.js';
import { toast } from './js/ui/ui.js';

// QI01–QI10: one view of host-owned questions. Closing the view never answers one.
export function userQuestions(api,displayText,changed) {
  const element=(tag,text)=>Object.assign(document.createElement(tag),{textContent:text || ''});
  const button=(text,action,cls='')=>{
    const node=element('button',text);node.type='button';node.className='secondary-btn'+(cls?' '+cls:'');node.onclick=action;return node;
  };
  const identity=q=>JSON.stringify([q.project || '',q.order || '',q.version]);
  const requestKey=q=>JSON.stringify([identity(q),q.text,q.decision,q.kind]);
  const drafts=new Map(),removedDrafts=new Set(),sending=new Map(),confirmed=new Map();
  const draftKey='reduction.questionDrafts.v1';
  let entries=[],snapshot='',loading=null,mutation=0,selected='',view=null,viewGeneration=0;
  let unreadableDrafts=false,draftSaveFailed=false,positionFrame=0;
  const saveWarning='回答草稿暂时无法保存，请保留此页。';

  function restoreDrafts(){
    const raw=localStorage.getItem(draftKey);
    const saved=raw===null?[]:JSON.parse(raw);
    if(!Array.isArray(saved) || saved.some(row=>!Array.isArray(row) || row.length!==2 || row.some(value=>typeof value!=='string')))
      throw new Error('回答草稿格式无法读取');
    for(const [id,text] of saved)if(!drafts.has(id) && !removedDrafts.has(id))drafts.set(id,text);
  }
  try{restoreDrafts();}catch(_){unreadableDrafts=true;draftSaveFailed=true;}
  function saveDrafts(){
    if(unreadableDrafts){restoreDrafts();unreadableDrafts=false;}
    if(drafts.size)localStorage.setItem(draftKey,JSON.stringify([...drafts]));
    else localStorage.removeItem(draftKey);
    draftSaveFailed=false;
  }
  function persist(){
    try{saveDrafts();return true;}catch(_){draftSaveFailed=true;return false;}
  }
  function draftFor(q){
    const id=identity(q);
    // Retain the existing storage format and adopt old version keys without cross-project aliases.
    if(!drafts.has(id) && drafts.has(q.version) && entries.filter(item=>item.version===q.version).length===1){
      drafts.set(id,drafts.get(q.version));drafts.delete(q.version);removedDrafts.add(q.version);
    }
    return drafts.get(id) || '';
  }
  function saveInput(q,value){
    const id=identity(q);removedDrafts.delete(id);
    if(value)drafts.set(id,value);else drafts.delete(id);
    persist();
  }
  function prepareUpdateInstall(){
    if(sending.size)return '回答正在发送，请完成后再安装更新';
    try{saveDrafts();return null;}
    catch(_){draftSaveFailed=true;return '回答草稿暂时无法保存，请稍后再点安装更新';}
  }
  const pending=()=>entries.filter(q=>!q.answered && confirmed.get(identity(q))!==requestKey(q));
  const hasDescription=q=>Object.hasOwn(q,'event') || Object.hasOwn(q,'decision');
  function description(q){
    const workspace=displayText(q.project || '对话');
    const decision=displayText(q.decision || q.text);
    const title=displayText(q.title || '');
    const event=hasDescription(q)?displayText(q.event || ''):
      (title && title!==decision && title.length<=60 && !/[？?]$/.test(title)?title:'');
    const context=event && event!==decision?event.replace(/[。；;\s]+$/,'')+'。':'';
    return {workspace,context,decision,full:workspace+'：'+context+decision};
  }
  function prompt(q,includeWorkspace=true){
    const {workspace,context,decision}=description(q);
    const text=element('span');text.className='question-description';
    if(includeWorkspace){
      const project=element('b',workspace+'：');project.className='question-workspace';text.append(project);
    }
    text.append(document.createTextNode(context),element('strong',decision));return text;
  }
  function questionSources(q){
    if(hasDescription(q))return q.sourceText?[displayText(q.sourceText)]:[];
    const title=q.title!==q.text?q.title:'';
    return [...new Set([q.sourceText || title,q.context].filter(Boolean).map(displayText))];
  }
  function formKey(q){return JSON.stringify([requestKey(q),description(q).full,questionSources(q),q.reviewAvailable,q.choices]);}
  function current(q){return pending().find(item=>identity(item)===identity(q) && requestKey(item)===requestKey(q));}

  const trigger=button('',()=>popover.open?closePopover():openInbox(),'user-question-trigger');
  trigger.id='userQuestionButton';trigger.setAttribute('aria-controls','userQuestionPopover');
  trigger.setAttribute('aria-haspopup','dialog');trigger.setAttribute('aria-expanded','false');
  const count=element('span','0');count.className='question-count';
  trigger.append(document.createTextNode('待答 '),count);
  const topbar=document.querySelector('.topbar-right') || document.querySelector('.topbar') || document.body;
  const headerActions=topbar.querySelector('.header-actions');
  if(headerActions?.parentElement===topbar)topbar.insertBefore(trigger,headerActions);else topbar.prepend(trigger);
  const popover=element('dialog');popover.id='userQuestionPopover';popover.className='question-popover';
  popover.setAttribute('aria-label','待你回答');popover.setAttribute('aria-modal','false');
  const header=element('header');header.className='question-popover-header';
  const source=element('span');source.className='question-source';
  const select=element('select');select.className='question-select';select.setAttribute('aria-label','选择待回答的问题');
  const close=button('×',()=>closePopover(),'question-close');
  close.setAttribute('aria-label','关闭');close.title='关闭';
  const pane=element('div');pane.className='question-popover-body';
  header.append(source,select,close);popover.append(header,pane);document.body.append(popover);

  const cardPickerOpen=()=>Boolean(document.querySelector('.card-folder-menu[open]'));
  const busy=()=>Boolean(view && sending.has(identity(view.q)));
  function status(text=''){
    if(view)view.status.textContent=[text,draftSaveFailed?saveWarning:''].filter(Boolean).join('。');
    schedulePosition();
  }
  function updateTrigger(){
    const total=pending().length;count.textContent=String(total);
    trigger.disabled=!total && !popover.open;
    trigger.dataset.empty=String(!total && !popover.open);
    trigger.setAttribute('aria-label','待答 '+total);
    trigger.setAttribute('aria-expanded',String(popover.open));
  }
  function lockControls(){
    const locked=busy();select.disabled=locked;close.disabled=locked;
    if(!view)return;
    const stale=!current(view.q);
    view.note.disabled=locked;
    for(const control of view.form.querySelectorAll('button'))control.disabled=locked || (stale && control!==view.cite);
    if(stale && !locked)status('这题已更新或已处理，原草稿仍保留。请从上方选择当前待答问题。');
  }
  function position(){
    positionFrame=0;if(!popover.open)return;
    const viewport=window.visualViewport;
    const left=(viewport?.offsetLeft || 0)+8,top=(viewport?.offsetTop || 0)+8;
    const width=Math.max(0,(viewport?.width || window.innerWidth)-16);
    const height=Math.max(0,(viewport?.height || window.innerHeight)-16);
    popover.style.position='fixed';popover.style.margin='0';
    popover.style.maxWidth=width+'px';popover.style.maxHeight=height+'px';
    if(view && view.note.clientWidth){
      const note=view.note,limit=Math.max(48,Math.min(160,height*.3)),sizing=view.noteSizing;
      if(!sizing || sizing.value!==note.value || sizing.width!==note.clientWidth || sizing.limit!==limit){
        // height:auto briefly shrinks the form; retain the user's scroll while measuring it.
        const bodyScroll=pane.scrollTop,noteScroll=note.scrollTop;
        fitTextArea(note,limit);
        pane.scrollTop=bodyScroll;note.scrollTop=noteScroll;
        view.noteSizing={value:note.value,width:note.clientWidth,limit};
      }
    }
    const anchor=trigger.getBoundingClientRect();
    const bounds=popover.getBoundingClientRect();
    const below=Math.max(top,anchor.bottom+6),above=anchor.top-6-bounds.height;
    const y=below+bounds.height<=top+height?below:above>=top?above:Math.max(top,Math.min(below,top+height-bounds.height));
    popover.style.left=Math.max(left,Math.min(anchor.right-bounds.width,left+width-bounds.width))+'px';
    popover.style.top=y+'px';
  }
  function schedulePosition(){
    if(popover.open && !positionFrame)positionFrame=requestAnimationFrame(position);
  }
  if(typeof ResizeObserver==='function')new ResizeObserver(schedulePosition).observe(popover);
  window.addEventListener('resize',schedulePosition);
  window.addEventListener('scroll',event=>{
    if(!(event.target instanceof Node) || !popover.contains(event.target))schedulePosition();
  },{capture:true,passive:true});
  window.visualViewport?.addEventListener('resize',schedulePosition);
  window.visualViewport?.addEventListener('scroll',schedulePosition);
  function closePopover(returnFocus=true){
    if(!popover.open)return;
    if(busy()){status('回答正在发送，请等待回执');return;}
    popover.close();trigger.setAttribute('aria-expanded','false');
    pane.replaceChildren();view=null;viewGeneration++;updateTrigger();
    if(returnFocus && !trigger.disabled)trigger.focus({preventScroll:true});
  }
  popover.addEventListener('cancel',event=>{event.preventDefault();closePopover();});
  popover.addEventListener('toggle',schedulePosition);
  document.addEventListener('keydown',event=>{
    if(event.key==='Escape' && popover.open && !cardPickerOpen()){
      event.preventDefault();closePopover();
    }
  });
  document.addEventListener('pointerdown',event=>{
    if(!popover.open || popover.contains(event.target) || trigger.contains(event.target) || cardPickerOpen())return;
    closePopover(false);
  });

  function updateSelection(){
    const items=pending();
    const stale=Boolean(view && !current(view.q));
    const options=items.map(q=>new Option(description(q).full,identity(q)));
    if(stale){
      const old=new Option('原问题已更新或已处理','');old.disabled=true;options.unshift(old);
    }
    select.replaceChildren(...options);select.value=stale?'':selected;
    source.textContent=view?description(view.q).workspace:'待答';
    select.hidden=items.length<2 && !stale;
    lockControls();schedulePosition();
  }
  function render(q){
    const generation=++viewGeneration;
    const form=element('form');form.className='user-question';
    form.dataset.questionId=identity(q);form.dataset.questionVersion=q.version;
    const note=createTextField({multiline:true,rows:2,maxLength:2000,label:'你的回答'});
    note.placeholder=q.kind==='review'?'需要修改时，请写明哪里要改':'写下你的回答';
    note.value=draftFor(q);note.dataset.questionVersion=q.version;
    const feedback=element('p');feedback.className='question-status';feedback.setAttribute('role','status');
    const actions=element('div');actions.className='question-actions';
    const cite=button('引用卡片',()=>{
      if(busy())return;
      const start=note.selectionStart,end=note.selectionEnd;
      let cards;
      try{cards=(readCardDirectory() || []).filter(card=>card.id && card.name && card.name!==LEDGER_CARD);}
      catch(_){status('无法读取卡片列表，请重试');return;}
      if(!cards.length){status('暂无可引用的卡片');return;}
      status();
      chooseCard(cite,'',cards,id=>{
        if(view?.generation!==generation || !note.isConnected || note.disabled)return;
        const card=cards.find(item=>item.id===id);if(!card)return;
        const reference=cardLinkMarkdown(card.name,card.id);
        if(note.value.length-(end-start)+reference.length>note.maxLength){status('加入卡片后会超过 2000 字，请缩短回答');note.focus();return;}
        note.setRangeText(reference,start,end,'end');note.dispatchEvent(new Event('input',{bubbles:true}));note.focus();
      });
      document.querySelector('.card-folder-menu')?.addEventListener('close',()=>{syncOpenView();schedulePosition();},{once:true});
    },'question-cite');
    note.oninput=()=>{saveInput(q,note.value);status();if(!current(q))lockControls();schedulePosition();};
    actions.append(cite);
    for(const option of q.choices || [])actions.append(button(option,()=>{
      if(!current(q) || busy()){lockControls();return;}
      note.value=option;note.dispatchEvent(new Event('input',{bubbles:true}));answer('input');
    }));
    const sources=questionSources(q);
    if(sources.length){
      const context=element('details');context.className='question-context';
      context.append(element('summary','查看上文'),...sources.map(text=>element('p',text)));
      context.addEventListener('toggle',schedulePosition);actions.append(context);
    }
    if(q.kind==='input'){
      const more=element('details');more.className='question-more';
      const confirmation=element('div');confirmation.className='question-archive-confirmation';confirmation.hidden=true;
      confirmation.append(element('p','不再等待这题的回答：'+description(q).full+'。这不表示批准操作或完成任务。'),
        button('确认无需再问',()=>answer('archive')),
        button('取消',()=>{confirmation.hidden=true;schedulePosition();}));
      more.append(element('summary','更多'),button('无需再问',()=>{
        if(!current(q) || busy()){lockControls();return;}
        confirmation.hidden=false;schedulePosition();confirmation.querySelector('button')?.focus({preventScroll:true});
      }),confirmation);
      more.addEventListener('toggle',()=>{if(!more.open)confirmation.hidden=true;schedulePosition();});actions.append(more);
    }
    const choices=q.kind==='review'?[['符合要求','accepted'],['需要修改','returned']]:[[q.subject==='mention'?'回复主管':'回复助手','input']];
    for(const [label,decision] of choices){
      if(decision==='accepted' && q.reviewAvailable===false)continue;
      actions.append(button(label,()=>answer(decision),'question-primary'));
    }
    form.append(prompt(q,false),note,actions,feedback);
    form.onsubmit=event=>event.preventDefault();
    view={q,form,note,status:feedback,cite,generation,key:formKey(q)};
    pane.replaceChildren(form);selected=identity(q);status();updateSelection();

    async function answer(decision){
      const id=identity(q),live=current(q);
      if(sending.has(id))return;
      if(!live || (decision==='accepted' && live.reviewAvailable===false)){lockControls();return;}
      const raw=note.value,value=decision==='archive'?'':raw.trim();
      if((decision==='input' || decision==='returned') && !value){status('请先填写回答');note.focus();return;}
      if(value.length>2000){status('回答不能超过 2000 字');note.focus();return;}
      saveInput(q,raw);
      const operation={generation,key:requestKey(q)};sending.set(id,operation);lockControls();status('正在发送…');
      try{
        const reply={project:q.project,order:q.order,version:q.version,questionText:q.text,decision,note:value};
        if(q.decision)reply.displayedDecision=q.decision;
        const receipt=await api('answer',reply);
        if(receipt?.ok!==true || ['project','order','version'].some(key=>Object.hasOwn(receipt,key) && receipt[key]!==reply[key]))
          throw Error('未收到有效的回答回执，请重试');
      }catch(error){
        sending.delete(id);
        if(view?.generation===generation){lockControls();status((error?.message || '回答发送失败')+(!current(q)?'。这题已更新或已处理，原草稿仍保留。':''));}
        refresh(true).catch(()=>{});return;
      }
      sending.delete(id);
      // Resolve only this submitted identity; a newer question or draft is never cleared by its callback.
      mutation++;confirmed.set(id,operation.key);
      if(drafts.get(id)===raw){drafts.delete(id);removedDrafts.add(id);}
      const saved=persist();
      const sameView=view?.generation===generation && selected===id;
      updateTrigger();
      if(sameView){
        status(saved?'已收到你的回答':'已收到你的回答。草稿记录暂时无法更新，请保留此页。');
        closePopover();
      }
      const draftWarning=saved?'':'草稿记录暂时无法更新，请保留此页。';
      if(draftWarning)toast('回答已收到。'+draftWarning);
      changed();
      try{await refresh(true);}
      catch(error){toast('回答已收到。'+draftWarning+'刷新待答失败：'+(error?.message || '请稍后重试'));}
    }
  }
  function syncOpenView(){
    if(!popover.open || !view)return;
    const live=current(view.q);
    if(live && formKey(live)!==view.key && !busy() && !cardPickerOpen()){
      const focused=document.activeElement===view.note;
      const start=view.note.selectionStart,end=view.note.selectionEnd;
      render(live);
      if(focused){view.note.focus({preventScroll:true});view.note.setSelectionRange(start,end);}
    }else updateSelection();
  }
  select.onchange=()=>{
    if(busy()){select.value=selected;return;}
    const q=pending().find(item=>identity(item)===select.value);
    if(q)render(q);
  };
  function openInbox(preferred){
    if(busy())return;
    const items=pending();
    const id=preferred?identity(preferred):selected;
    const q=items.find(item=>identity(item)===id) || preferred || items[0];
    if(!q)return;
    if(!view || identity(view.q)!==identity(q) || view.key!==formKey(q))render(q);
    if(!popover.open)popover.show();
    updateTrigger();position();
    (select.hidden?close:select).focus({preventScroll:true});
    refresh().catch(error=>status(error?.message || '读取问题失败'));
  }
  function refresh(afterMutation=false){
    if(loading)return afterMutation?loading.catch(()=>{}).then(()=>refresh()):loading;
    const revision=mutation;
    loading=Promise.resolve().then(()=>api('questions')).then(items=>{
      if(revision!==mutation)return;
      if(!Array.isArray(items))throw Error('待答列表暂时无法读取');
      const key=JSON.stringify(items);if(key===snapshot)return;
      snapshot=key;entries=items;updateTrigger();syncOpenView();changed();
    }).finally(()=>{loading=null;});
    return loading;
  }
  function entry(q){
    const node=button('',()=>openInbox(q),'question-entry');
    node.setAttribute('aria-label',description(q).full);
    node.append(prompt(q),element('small',q.kind==='review'?'确认交付 ›':'回答 ›'));return node;
  }
  function list(project){
    const section=element('section');section.className='task-question-list';section.setAttribute('aria-label','待你回答');
    const items=pending().filter(q=>project===undefined || q.project===project);
    if(!items.length){section.append(element('p',snapshot?'暂无待确认的问题':'正在读取问题…'));return section;}
    const rows=element('ul');
    for(const q of items){const row=element('li');row.append(entry(q));rows.append(row);}
    section.append(rows);return section;
  }
  updateTrigger();
  const poll=()=>{if(!document.hidden)refresh().catch(()=>{});};
  poll();setInterval(poll,15000);document.addEventListener('visibilitychange',poll);
  return {find:(project,order)=>pending().find(q=>q.project===project && q.order===order),entry,refresh,list,
    hasUnsentDrafts:()=>sending.size>0 || draftSaveFailed || [...drafts.values()].some(value=>value.length>0),prepareUpdateInstall};
}
