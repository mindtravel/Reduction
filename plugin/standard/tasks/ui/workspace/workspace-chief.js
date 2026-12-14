import { cardPaneActive, showPage, showTextMode, toast } from './js/ui/ui.js';
import { createWorkspaceClient } from './js/core/workspace-client.js';
import { renderSuperAgentWorkspace, renderWaitingQuestions } from './superagent-workspace.js';
import { sendText } from './js/features/chat/chat.js';
import { workspaceMentions } from './workspace-mentions.js';
import { registerFolderRowExtension, notifyFolderRowsChanged, registerFolderAdder } from './js/ui/folder-row-decorations.js';

// The folder page and the one task store behind it. A folder row opens the folder's permissions;
// the 全部任务 row opens the task list and every ticket's detail. Opening the directory never
// submits a request.
document.addEventListener('DOMContentLoaded', () => {
  const make = (tag, text, cls) => {
    const n=document.createElement(tag);
    if(text!==undefined)n.textContent=text;
    if(cls)n.className=cls;
    return n;
  };
  const button=(label,fn,cls='secondary-btn')=>{
    const n=make('button',label,cls);n.type='button';n.onclick=fn;return n;
  };
  const desktop=document.documentElement.classList.contains('desktop-client');
  const panel=document.getElementById('runProgress');
  const card=document.getElementById('cardPage'), list=document.getElementById('cardsPage');
  panel.tabIndex=-1;
  panel.setAttribute('aria-label','任务');
  panel.classList.add('hidden');
  const page=document.getElementById('runRows');
  page.className='chief-pane';
  function place() {
    const parent=card.classList.contains('hidden') ? list : card;
    if(panel.parentElement===parent)return;
    parent.prepend(panel);
  }
  new MutationObserver(place).observe(card,{attributes:true,attributeFilter:['class']});
  place();
  const header=make('header'),crumbs=make('nav',undefined,'chief-crumbs');
  crumbs.setAttribute('aria-label','任务目录路径');
  header.append(crumbs);
  const body=make('div',undefined,'chief-body'), actions=make('div',undefined,'chief-actions');
  const title=make('h2'),notice=make('p',undefined,'chief-notice'),content=make('div');
  notice.setAttribute('role','status');
  content.className='chief-content';
  body.append(title,actions,notice,content);page.replaceChildren(header,body);
  const taskStates=[['succeeded','成功','done'],['inProgress','进行中','running'],['waiting','等你','review'],['interrupted','中断','failed']];
  let screen='tasks',space,offset=0,revision=0,timer,last='';
  let nativeQuery=null;
  let folderTaskView=false,folderTasksReturnFocus=null;
  let waitingData=null,waitingFocus=null;
  let waitingEntries=new Map();
  const waitingDrafts=new Map(), waitingStatus=new Map(), waitingFull=new Map();
  const { api, workspaceArgs } = createWorkspaceClient(desktop);
  // 手机上仍从任务标签进入，共用桌面端的任务列表和详情。
  if (!desktop) {
    const tabs=document.querySelector('.topbar .tabs');
    const open=button('任务',openPhoneTasks,'tab');
    open.id='openTasks';
    open.setAttribute('aria-controls','runProgress');
    panel.setAttribute('aria-label','工作区与任务');
    document.getElementById('tabCards').before(open);
    const select=active=>{
      tabs.classList.toggle('task-focus',active);
      open.classList.toggle('active',active);
      if(active)open.setAttribute('aria-current','location');else open.removeAttribute('aria-current');
    };
    async function openPhoneTasks(){
      if(!cardPaneActive())showPage('cards');
      select(true);
      folderTaskView=true;
      list.classList.add('folder-tasks-open');
      panel.classList.remove('hidden');
      place();
      space=undefined;
      go('tasks');
      const seq=revision;
      page.setAttribute('aria-busy','true');
      notice.textContent='正在读取电脑工作区';
      try{
        const rows=await api('directory');
        if(seq!==revision)return;
        const available=rows.filter(row=>!row.folderOnly && row.scope);
        if(!available.length)throw Error('请在电脑上授权手机访问工作区。');
        const choose=row=>openFolderManagement(row,open);
        if(available.length===1){choose(available[0]);return;}
        notice.textContent='';
        for(const row of available)content.append(button(row.name||row.id,()=>choose(row)));
      }catch(error){
        if(seq===revision)showError(error);
      }finally{
        if(seq===revision)page.removeAttribute('aria-busy');
      }
    }
    for(const id of ['tabStream','tabCards'])document.getElementById(id).addEventListener('click',()=>{
      if(folderTaskView)closeFolderTasks();
    });
    window.addEventListener('open-staff-directory',openPhoneTasks);
    window.addEventListener('reduction-phone-workspace-access-changed',()=>{
      if(folderTaskView)openPhoneTasks();
    });
    panel.addEventListener('phone-task-closed',()=>select(false));
  }
  let folderRows=new Map(), folderRowsRevision=0;
  let allTasks=null;
  const allTasksRow=desktop?make('div',undefined,'directory-row directory-workspace all-tasks-row'):null;
  if(allTasksRow){
    allTasksRow.id='allTasksRow';allTasksRow.hidden=true;allTasksRow.tabIndex=0;
    allTasksRow.setAttribute('role','button');allTasksRow.setAttribute('aria-label','全部任务');
    allTasksRow.addEventListener('keydown',event=>{
      if(event.target!==allTasksRow)return;
      if(event.key==='Enter'||event.key===' '){event.preventDefault();allTasksRow.click();}
    });
    allTasksRow.addEventListener('click',event=>{
      if(!allTasks || event.target.closest('button'))return;
      openFolderManagement(allTasks,allTasksRow.querySelector('.directory-manage'));
    });
    document.getElementById('cardList').before(allTasksRow);
  }
  const folderCount=value=>Number.isSafeInteger(value) && value>=0;
  const hasFourCounts=counts=>Boolean(counts) && ['succeeded','inProgress','interrupted'].every(key=>folderCount(counts[key]));
  function taskCount(key,label,color,value,cls='chief-count'){
    const el=make('span',undefined,cls);
    el.dataset.taskCount=key;
    const dot=make('span',undefined,'tool-dot run-dot '+(color || 'pending'));
    dot.dataset.status=label;dot.setAttribute('role','img');dot.setAttribute('aria-label',label);dot.title=label;
    el.append(dot,String(value));
    return el;
  }
  function taskMetrics(counts, allowQuestions) {
    const metrics = make('span', undefined, 'directory-task-counts');
    for (const [key, label, color] of taskStates) {
      const value = folderCount(counts?.[key]) ? counts[key] : 0;
      const count = taskCount(key, label, color, value, 'directory-task-count');
      if (allowQuestions && key === 'waiting' && value > 0) {
        const entry = make('button', undefined, count.className + ' waiting-entry');
        entry.type = 'button';
        entry.dataset.taskCount = key;
        entry.setAttribute('aria-label', '等你回答 ' + value + ' 个问题');
        entry.append(...count.childNodes);
        entry.onclick = event => {
          event.stopPropagation();
          openWaitingQuestions();
        };
        metrics.append(entry);
      } else {
        metrics.append(count);
      }
    }
    return metrics;
  }

  function renderAllTasks(row) {
    allTasks=row || null;
    if(!allTasksRow)return;
    allTasksRow.hidden=!row;
    allTasksRow.replaceChildren();
    if(!row)return;
    const name=row.name || '全部任务';
    allTasksRow.setAttribute('aria-label',name);
    allTasksRow.append(make('span',name,'directory-label'));
    const meta=make('span',undefined,'directory-workspace-meta');
    meta.append(taskMetrics(row.taskCounts, true));
    const manage=make('button','管理','directory-manage');manage.type='button';
    manage.onclick=event=>{event.stopPropagation();openFolderManagement(row,manage);};
    meta.append(manage);
    allTasksRow.append(meta);
  }
  // A folder under the single-store harness has permissions only; its 管理 opens those settings,
  // while task management stays behind 全部任务.
  function openFolderPermissions(workspace) {
    window.dispatchEvent(new CustomEvent('open-folder-settings',{detail:{project:workspace.id,name:workspace.name}}));
  }
  function decorateFolderRow(name,row) {
    const workspace=folderRows.get(name);
    if(!workspace)return false;
    const available=workspace.folderOnly ? workspace.available!==false : workspace.bound;
    row.classList.add('directory-workspace');
    row.dataset.folderWorkspace=workspace.id;
    const meta=make('span',undefined,'directory-workspace-meta');
    meta.append(make('small',!available?'目录不可用':workspace.writable?'读写':'只读','directory-access'));
    if(!workspace.folderOnly && hasFourCounts(workspace.taskCounts)){
      meta.append(taskMetrics(workspace.taskCounts, false));
    }else if(!workspace.folderOnly && workspace.bound)meta.append(make('span','任务数未知','directory-unknown'));
    if(available){
      const folder=make('button',undefined,'directory-folder-button');
      folder.type='button';folder.title='打开文件夹';
      folder.setAttribute('aria-label','打开 '+workspace.name+' 文件夹');
      folder.onclick=async event=>{
        event.stopPropagation();
        try{await api('open-folder',{project:workspace.id});}
        catch(error){toast(error.message || '无法打开文件夹');}
      };
      meta.append(folder);
    }
    const manage=make('button','管理','directory-manage');manage.type='button';
    manage.onclick=event=>{
      event.stopPropagation();
      if(workspace.folderOnly)openFolderPermissions(workspace);
      else openFolderManagement(workspace,manage);
    };
    meta.append(manage);
    row.append(meta);
    return true;
  }
  registerFolderRowExtension({
    folderNames:()=>[...folderRows.values()].filter(workspace=>workspace.bound || workspace.folderOnly)
      .map(workspace=>workspace.name),
    decorate:(name,row)=>decorateFolderRow(name,row)
  });
  if(desktop)registerFolderAdder(()=>window.dispatchEvent(new Event('new-workspace')));
  async function refreshFolderRows(){
    if(!desktop)return null;
    const seq=++folderRowsRevision;
    try{
      const rows=await api('directory');
      if(seq!==folderRowsRevision)return null;
      const next=new Map();
      let nextAllTasks=null;
      for(const row of Array.isArray(rows)?rows:[]){
        const project=row.project || row.id;
        if(!project || project==='personal')continue;
        if(row.allTasks){
          nextAllTasks={...row,id:project,project,name:row.name||'全部任务',
            bound:Boolean(row.scope),
            taskCounts:row.taskCounts && typeof row.taskCounts==='object'?row.taskCounts:null};
          continue;
        }
        if(row.protocol!=='superagent-workspace-v1' && !row.bound)continue;
        const name=row.name || row.id || project;
        if(!name || name.includes('/'))continue;
        next.set(name,{...row,id:project,project,name,
          bound:row.protocol==='superagent-workspace-v1'?Boolean(row.scope):Boolean(row.bound),
          folderOnly:row.folderOnly===true,
          available:row.available!==false,
          taskCounts:row.taskCounts && typeof row.taskCounts==='object'?row.taskCounts:null});
      }
      folderRows=next;
      renderAllTasks(nextAllTasks);
      notifyFolderRowsChanged();
      return nextAllTasks;
    }catch(_){return null;/* keep the rows drawn before when the host cannot answer */}
  }
  const display=s=>s.allTasks?(s.name || '全部任务'):(s.id || '历史未归属');
  const showError=e=>notice.textContent=e.message;
  function openFolderManagement(workspace,manageButton) {
    folderTaskView=true;
    folderTasksReturnFocus=manageButton || null;
    space=workspace;offset=0;nativeQuery=null;
    panel.classList.remove('hidden');
    if(!cardPaneActive())showPage('cards');
    place();
    // The open task view is the only content of the cards area; the directory comes back on 关闭.
    list.classList.add('folder-tasks-open');
    go('tasks');
    panel.scrollTop=0;
    panel.focus({preventScroll:true});
  }
  // Leaving the folder's task view restores the card directory exactly as it was.
  function closeFolderTasks() {
    if(!desktop)panel.dispatchEvent(new Event('phone-task-closed'));
    const returnFocus=folderTasksReturnFocus;
    folderTasksReturnFocus=null;
    folderTaskView=false;
    list.classList.remove('folder-tasks-open');
    panel.classList.add('hidden');
    go('tasks');
    returnFocus?.focus({preventScroll:true});
  }

  // The 等你 entry opens the same task panel as a waiting-question list. It is one form per
  // waiting ticket; sending is the ordinary conversation send, not a new host answer route.
  function openWaitingQuestions(focusTicket,returnFocus) {
    if(!allTasks)return;
    folderTaskView=true;
    if(returnFocus)folderTasksReturnFocus=returnFocus;
    else if(!folderTasksReturnFocus)folderTasksReturnFocus=document.activeElement;
    space=allTasks;offset=0;nativeQuery=null;waitingFocus=focusTicket || null;
    panel.classList.remove('hidden');
    if(!cardPaneActive())showPage('cards');
    place();
    list.classList.add('folder-tasks-open');
    go('waiting');
    panel.scrollTop=0;
    panel.focus({preventScroll:true});
  }
  function waitingItem(id) {
    return [...content.querySelectorAll('[data-waiting-ticket]')]
      .find(item=>item.dataset.waitingTicket===id) || null;
  }
  function updateWaitingQuestion(id,text) {
    const question=[...content.querySelectorAll('[data-waiting-question]')]
      .find(element=>element.dataset.waitingQuestion===id);
    if(question)question.textContent=text;
  }
  async function loadWaitingQuestion(entry,binding) {
    const cache=String(entry.ticket_id)+'@'+entry.chars;
    if(waitingFull.has(cache)){updateWaitingQuestion(entry.ticket_id,waitingFull.get(cache));return;}
    let query=entry.read || 'ticket/'+entry.ticket_id+'/attention';
    let text='',pages=0;
    try {
      while(query && pages++<50){
        const data=await api('tasks',workspaceArgs(binding,{query}));
        if(!data || typeof data.text!=='string')return;
        text+=data.text;query=data.next_query || null;
      }
      waitingFull.set(cache,text);
      updateWaitingQuestion(entry.ticket_id,text);
    }catch(_){/* keep the host's preview when the full text cannot be read */}
  }
  function renderWaiting() {
    const active=document.activeElement, holder=active?.closest?.('[data-waiting-ticket]');
    const focus=holder?{id:holder.dataset.waitingTicket,button:active.tagName==='BUTTON',
      start:active.selectionStart,end:active.selectionEnd}:null;
    renderWaitingQuestions(content,waitingData,{
      draftOf:id=>waitingDrafts.get(id) || '',
      statusOf:id=>waitingStatus.get(id) || null,
      onDraft:(id,text)=>{
        waitingDrafts.set(id,text);
        const item=waitingItem(id),send=item?.querySelector('.waiting-send');
        if(send)send.disabled=!text.trim() || ['sending','sent'].includes(waitingStatus.get(id)?.status);
      },
      onSend:id=>sendWaitingAnswer(id),
      onBack:()=>{last='';go('tasks');}
    });
    if(focus){
      const item=waitingItem(focus.id);
      const target=focus.button?item?.querySelector('.waiting-send'):item?.querySelector('.waiting-answer');
      if(target && !target.disabled){
        target.focus({preventScroll:true});
        if(!focus.button && focus.start!=null)target.setSelectionRange(focus.start,focus.end);
      }
    }
  }
  async function sendWaitingAnswer(id) {
    const entry=waitingEntries.get(id),text=(waitingDrafts.get(id) || '').trim();
    const status=waitingStatus.get(id)?.status;
    if(!entry || !text || status==='sending' || status==='sent')return;
    waitingStatus.set(id,{status:'sending'});
    renderWaiting();
    let accepted=false;
    try {
      accepted=await sendText('回答「'+(entry.title || '任务')+'」的问题：'+text);
    }catch(_){accepted=false;}
    if(accepted===true){
      waitingDrafts.delete(id);
      waitingStatus.set(id,{status:'sent'});
    }else waitingStatus.set(id,{status:'failed',reason:'发送失败，请重试'});
    if(screen==='waiting')renderWaiting();
  }
  async function refreshWaiting() {
    if(screen!=='waiting' || !space)return;
    if(document.hidden || !panel.getClientRects().length)return;
    if(fetching==='waiting')return;
    fetching='waiting';
    const seq=++revision;
    try {
      // One directory read returns the row's number and this list from the same snapshot.
      const row=await refreshFolderRows();
      if(seq!==revision || screen!=='waiting' || !row)return;
      space=row;
      const next={waiting:Array.isArray(row.waiting)?row.waiting:[]};
      // The same questions as before are left as they are drawn: the box being typed in, with an
      // input method's unfinished word in it, is not replaced every few seconds.
      const same=content.querySelector('[data-waiting-ticket],.waiting-empty') &&
        JSON.stringify(next.waiting)===JSON.stringify(waitingData?.waiting);
      waitingData=next;
      waitingEntries=new Map(waitingData.waiting.map(entry=>[String(entry.ticket_id),entry]));
      for(const id of [...waitingDrafts.keys()])if(!waitingEntries.has(id))waitingDrafts.delete(id);
      for(const id of [...waitingStatus.keys()])if(!waitingEntries.has(id))waitingStatus.delete(id);
      if(!same)renderWaiting();
      if(waitingFocus){
        const input=waitingItem(waitingFocus)?.querySelector('.waiting-answer');
        if(input){input.focus({preventScroll:true});input.scrollIntoView({block:'nearest'});}
        waitingFocus=null;
      }
      notice.textContent='';
      for(const entry of waitingEntries.values())
        if(Number(entry.chars)>String(entry.question || '').length)loadWaitingQuestion(entry,space);
    }catch(e){
      if(seq===revision)showError(e);
    }finally{
      if(seq===revision)fetching='';
    }
  }
  window.addEventListener('workspace-bindings-saved',()=>{
    refreshFolderRows();
  });
  new IntersectionObserver(entries=>{
    clearInterval(timer);
    if(entries[0].isIntersecting && folderTaskView){ refresh();timer=setInterval(refresh,4000); }
  }).observe(panel);
  function go(next) {
    content.classList.remove('native-workspace');
    panel.classList.toggle('ledger-full',(next==='tasks'||next==='waiting') && space?.protocol==='superagent-workspace-v1');
    if(next==='tasks'||next==='waiting')nativeQuery=null;
    screen=next;revision++;fetching='';last='';content.replaceChildren();actions.replaceChildren();crumbs.replaceChildren();notice.textContent='';
    page.removeAttribute('aria-busy');
    if(next==='tasks'||next==='waiting')header.append(actions);
    header.hidden=false;panel.scrollTop=0;
    crumbs.append(button('任务',()=>closeFolderTasks(),'text-btn chief-crumb-home'));
    if(next!=='tasks' || space){
      const separator=()=>{
        const symbol=make('span','›','chief-crumb-separator');
        symbol.setAttribute('aria-hidden','true');
        return symbol;
      };
      const name=space?display(space):'';
      const workspace=button(name,()=>go('tasks'),'text-btn');
      workspace.title=name;
      crumbs.append(separator(),workspace);
      if(next==='tasks')workspace.setAttribute('aria-current','page');
      else {
        const current=make('span',next==='waiting'?'待回答的问题':'任务详情','chief-crumb-current');
        current.setAttribute('aria-current','page');
        crumbs.append(separator(),current);
      }
    }
    title.hidden=false;
    page.dataset.screen=next;
    title.textContent=desktop?(display(space)+(next==='waiting'?' · 待回答的问题':' · 任务')):'工作区任务';
    if(next==='tasks' && space?.protocol==='superagent-workspace-v1')actions.append(button('刷新',refresh,'text-btn'));
    if(folderTaskView && (next==='tasks'||next==='waiting'))actions.prepend(button('关闭',closeFolderTasks,'text-btn'));
    if(next==='waiting')refreshWaiting();else refresh();
  }
  let fetching='';
  async function refresh(){
    if(screen==='waiting')return refreshWaiting();
    if(screen!=='tasks' || !space)return;
    if(document.hidden || !panel.getClientRects().length)return;
    const binding=space;
    const keyForRequest=JSON.stringify([screen,binding.id,binding.scope,offset,nativeQuery]);
    if(fetching===keyForRequest)return;
    fetching=keyForRequest;
    const seq=++revision;
    try {
      const data=await api('tasks',workspaceArgs(binding,{query:nativeQuery,offset}));
      if(seq!==revision)return;
      if(data?.protocol==='superagent-workspace-v1'){
        const key=JSON.stringify(data);if(key===last)return;last=key;notice.textContent='';
        renderSuperAgentWorkspace(content,data,{
          desktop,
          read:query=>{nativeQuery=query;last='';return refresh();},
          change:async(action,id)=>{await api(action,workspaceArgs(binding,{id}));last='';return refresh();},
          page:next=>{offset=next;nativeQuery=null;last='';return refresh();},
          back:()=>{nativeQuery=null;last='';return refresh();},
          waiting:ticket=>openWaitingQuestions(ticket),
          fail:showError
        });
      }
    }catch(e){
      if(seq===revision)showError(e);
    }finally{
      if(seq===revision){fetching='';page.removeAttribute('aria-busy');}
    }
  }
  window.addEventListener('reduction-tasks-changed', () => {
    if (document.hidden) return;
    if (screen === 'waiting') { refreshWaiting(); return; }
    refreshFolderRows();
    last='';
    refresh();
  });
  if (desktop) window.addEventListener('reduction-task-harness-changed', () => {
    space=undefined;last='';
    refreshFolderRows();
  });
  workspaceMentions(()=>api('directory'),showTextMode);
  if(desktop){
    refreshFolderRows();
    document.getElementById('tabCards')?.addEventListener('click',()=>{
      if(folderTaskView)closeFolderTasks();else panel.classList.add('hidden');
    });
    document.getElementById('tabStream')?.addEventListener('click',()=>{panel.classList.add('hidden');});
    document.addEventListener('visibilitychange',()=>{if(!document.hidden)refreshFolderRows();});
  }
});
