import { cardPaneActive, showPage, showTextMode, toast } from './js/ui/ui.js';
import { createWorkspaceClient } from './js/core/workspace-client.js';
import { callBridge } from './js/core/bridge.js';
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
  let directoryReading=false,directoryAgain=false,directoryWaiters=[];
  let wakeWaiting=false,wakeTasks=false,deferredDirectory=false,deferredReconnect=false;
  let nativeQuery=null;
  let folderTaskView=false,folderTasksReturnFocus=null;
  let waitingData=null,waitingFocus=null;
  let waitingEntries=new Map();
  const waitingDrafts=new Map(), waitingStatus=new Map(), waitingFull=new Map();
  const { api, workspaceArgs } = createWorkspaceClient(desktop);
  const parseBridge=raw=>{try{return typeof raw==='string'?JSON.parse(raw):null;}catch{return null;}};
  let folderRows=new Map();
  let allTasks=null;
  const allTasksRow=make('div',undefined,'directory-row directory-workspace all-tasks-row');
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
  const metricValue = (counts, key) => folderCount(counts?.[key]) ? counts[key] : 0;
  function metricElement(counts, allowQuestions, [key, label, color]) {
    const value = metricValue(counts, key);
    const count = taskCount(key, label, color, value, 'directory-task-count');
    if (!(allowQuestions && key === 'waiting' && value > 0)) return count;
    const entry = make('button', undefined, count.className + ' waiting-entry');
    entry.type = 'button';
    entry.dataset.taskCount = key;
    entry.setAttribute('aria-label', '等你回答 ' + value + ' 个问题');
    entry.append(...count.childNodes);
    entry.onclick = event => {
      event.stopPropagation();
      openWaitingQuestions();
    };
    return entry;
  }
  function taskMetrics(counts, allowQuestions) {
    const metrics = make('span', undefined, 'directory-task-counts');
    for (const state of taskStates) metrics.append(metricElement(counts, allowQuestions, state));
    return metrics;
  }
  function setMetricText(element, value) {
    const text = String(value);
    const node = [...element.childNodes].find(child => child.nodeType === 3);
    if (node) { if (node.textContent !== text) node.textContent = text; }
    else element.append(text);
  }
  function metricsShapeMatches(metrics, counts, allowQuestions) {
    if (!metrics || metrics.children.length !== taskStates.length) return false;
    return taskStates.every(([key], index) => {
      const node = metrics.children[index];
      return node.dataset.taskCount === key &&
        node.classList.contains('directory-task-count') &&
        (node.tagName === 'BUTTON') === Boolean(allowQuestions && key === 'waiting' && metricValue(counts, key) > 0);
    });
  }
  function syncTaskMetrics(container, counts, allowQuestions) {
    const metrics = container.querySelector(':scope > .directory-task-counts');
    if (!metricsShapeMatches(metrics, counts, allowQuestions)) {
      const next = taskMetrics(counts, allowQuestions);
      if (metrics) metrics.replaceWith(next);
      else container.append(next);
      return next;
    }
    for (const [key] of taskStates) {
      const value = metricValue(counts, key);
      const node = metrics.querySelector(':scope > [data-task-count="' + key + '"]');
      setMetricText(node, value);
      if (allowQuestions && key === 'waiting' && value > 0) {
        const label = '等你回答 ' + value + ' 个问题';
        if (node.getAttribute('aria-label') !== label) node.setAttribute('aria-label', label);
      }
    }
    return metrics;
  }
  function updateFolderBadge(meta, workspace) {
    const metrics = meta.querySelector(':scope > .directory-task-counts');
    if (hasFourCounts(workspace.taskCounts)) {
      if (metrics) { syncTaskMetrics(meta, workspace.taskCounts, false); return; }
      const next = taskMetrics(workspace.taskCounts, false);
      const unknown = meta.querySelector(':scope > .directory-unknown');
      if (unknown) unknown.replaceWith(next);
      else meta.append(next);
    } else if (workspace.bound && metrics) {
      metrics.replaceWith(make('span', '任务数未知', 'directory-unknown'));
    }
  }

  function renderAllTasks(row) {
    allTasks=row || null;
    if(!allTasksRow)return;
    allTasksRow.hidden=!row;
    if(!row){allTasksRow.replaceChildren();delete allTasksRow.dataset.name;return;}
    const name=row.name || '全部任务';
    allTasksRow.setAttribute('aria-label',name);
    const meta=allTasksRow.querySelector(':scope > .directory-workspace-meta');
    if(meta && allTasksRow.dataset.name===name){ syncTaskMetrics(meta,row.taskCounts,true); return; }
    allTasksRow.replaceChildren();
    allTasksRow.dataset.name=name;
    allTasksRow.append(make('span',name,'directory-label'));
    const nextMeta=make('span',undefined,'directory-workspace-meta');
    nextMeta.append(taskMetrics(row.taskCounts, true));
    const manage=make('button','管理','directory-manage');manage.type='button';
    manage.onclick=event=>{event.stopPropagation();openFolderManagement(row,manage);};
    nextMeta.append(manage);
    allTasksRow.append(nextMeta);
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
    meta.append(make('small',!available?'目录不可用':workspace.access==='full'?'完全权限':workspace.writable?'读写':'只读','directory-access'));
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
  if(desktop)registerFolderRowExtension({
    folderNames:()=>[...folderRows.values()].filter(workspace=>workspace.bound || workspace.folderOnly)
      .map(workspace=>workspace.name),
    decorate:(name,row)=>decorateFolderRow(name,row)
  });
  if(desktop)registerFolderAdder(()=>window.dispatchEvent(new Event('new-workspace')));
  const workspaceStructure = workspace => JSON.stringify([workspace.id,workspace.project,workspace.name,
    workspace.bound,workspace.folderOnly,workspace.available,workspace.writable,workspace.access]);
  function folderRowsStructureChanged(before,after){
    if(before.size!==after.size)return true;
    for(const [name,row] of after){
      const previous=before.get(name);
      if(!previous || workspaceStructure(previous)!==workspaceStructure(row))return true;
    }
    return false;
  }
  function updateFolderBadges(){
    for(const workspace of folderRows.values()){
      if(workspace.folderOnly)continue;
      const folder=[...document.querySelectorAll('#cardList .card-folder')]
        .find(element=>element.dataset.folderWorkspace===workspace.id);
      const meta=folder?.querySelector('.directory-workspace-meta');
      if(meta)updateFolderBadge(meta,workspace);
    }
  }
  async function refreshFolderRows(){
    if(!desktop && typeof window.Android?.taskRead !== 'function')return null;
    if(directoryReading){
      directoryAgain=true;
      return new Promise(resolve=>directoryWaiters.push(resolve));
    }
    directoryReading=true;
    let result=null;
    try{
      do{
        directoryAgain=false;
        const rows=await api('directory');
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
        const structural=folderRowsStructureChanged(folderRows,next);
        folderRows=next;
        renderAllTasks(nextAllTasks);
        if(structural)notifyFolderRowsChanged();
        else updateFolderBadges();
        result=nextAllTasks;
      }while(directoryAgain);
    }catch(_){/* keep the rows drawn before when the host cannot answer */}
    finally{
      directoryReading=false;
      const waiters=directoryWaiters;directoryWaiters=[];
      for(const resolve of waiters)resolve(result);
    }
    return result;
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
    const returnFocus=folderTasksReturnFocus;
    folderTasksReturnFocus=null;
    folderTaskView=false;
    list.classList.remove('folder-tasks-open');
    panel.classList.add('hidden');
    go('tasks');
    returnFocus?.focus({preventScroll:true});
    if(desktop)refreshFolderRows();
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
  const waitingKey = entry => entry?.kind === 'confirmation' ? String(entry.id || '') : String(entry.ticket_id || '');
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
      onConfirm:(id,decision)=>sendWaitingConfirmation(id,decision),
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
  async function sendWaitingConfirmation(id, decision) {
    const entry=waitingEntries.get(id), status=waitingStatus.get(id)?.status;
    if(!entry || !['allow','deny'].includes(decision) || ['sending','sent','handled'].includes(status))return;
    waitingStatus.set(id,{status:'sending'});
    if(screen==='waiting')renderWaiting();
    let outcome='';
    try {
      const result=await api('answer',{confirmation:id,decision});
      outcome=result?.outcome || '';
    } catch(_) {
      waitingStatus.set(id,{status:'failed',reason:'处理失败，请重试'});
      if(screen==='waiting')renderWaiting();
      return;
    }
    if(outcome==='handled') {
      waitingStatus.set(id,{status:'handled'});
      if(screen==='waiting')renderWaiting();
      return;
    }
    waitingStatus.set(id,{status:'sent',label:outcome==='approved'?'已同意':outcome==='denied'?'已拒绝':'已处理'});
    if(screen==='waiting')renderWaiting();
    await refreshWaiting();
  }
  async function refreshWaiting() {
    if(screen!=='waiting' || !space)return;
    if(document.hidden || !panel.getClientRects().length){wakeWaiting=true;return;}
    if(fetching==='waiting'){wakeWaiting=true;return;}
    fetching='waiting';wakeWaiting=false;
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
      waitingEntries=new Map(waitingData.waiting.map(entry=>[waitingKey(entry),entry]));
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
        if(entry.kind!=='confirmation' && Number(entry.chars)>String(entry.question || '').length)loadWaitingQuestion(entry,space);
    }catch(e){
      if(seq===revision)showError(e);
    }finally{
      if(seq===revision){
        fetching='';
        if(wakeWaiting && screen==='waiting' && !document.hidden && panel.getClientRects().length){
          wakeWaiting=false;queueMicrotask(()=>refreshWaiting());
        }
      }
    }
  }
  window.addEventListener('workspace-bindings-saved',()=>{
    if(document.hidden)deferredDirectory=true;
    else refreshFolderRows();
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
    if(desktop && folderTaskView && (next==='tasks'||next==='waiting'))actions.prepend(button('关闭',closeFolderTasks,'text-btn'));
    if(next==='waiting')refreshWaiting();else refresh();
  }
  let fetching='';
  async function refresh(){
    if(screen==='waiting')return refreshWaiting();
    if(screen!=='tasks' || !space)return;
    if(document.hidden || !panel.getClientRects().length){wakeTasks=true;return;}
    const binding=space;
    const keyForRequest=JSON.stringify([screen,binding.id,binding.scope,offset,nativeQuery]);
    if(fetching===keyForRequest){wakeTasks=true;return;}
    fetching=keyForRequest;wakeTasks=false;
    const seq=++revision;
    try {
      const [data,sessions]=await Promise.all([api('tasks',workspaceArgs(binding,{query:nativeQuery,offset})),
        nativeQuery || !desktop?null:api('agent-sessions',{action:'list'}).catch(error=>({sessions:[],unavailable:[{reason:error.message}]}))]);
      if(seq!==revision)return;
      if(data?.protocol==='superagent-workspace-v1'){
        if(sessions)data.agentSessions=sessions;
        // Never replace a box the person is typing in; the next refresh paints the change.
        if(content.contains(document.activeElement) && /^(TEXTAREA|INPUT|SELECT)$/.test(document.activeElement.tagName))return;
        const key=JSON.stringify(data);if(key===last)return;last=key;notice.textContent='';
        renderSuperAgentWorkspace(content,data,{
          desktop,
          read:query=>{nativeQuery=query;last='';return refresh();},
          change:async(action,id)=>{await api(action,workspaceArgs(binding,{id}));last='';return refresh();},
          page:next=>{offset=next;nativeQuery=null;last='';return refresh();},
          back:()=>{nativeQuery=null;last='';return refresh();},
          waiting:ticket=>openWaitingQuestions(ticket),
          session:args=>api('agent-sessions',args),
          reassign:async(id,executor)=>{await api('reassign',workspaceArgs(binding,{id,executor}));last='';return refresh();},
          cardUndo:{
            preview:id=>parseBridge(callBridge('undoCard',JSON.stringify({taskId:id,preview:true}))),
            undo:id=>parseBridge(callBridge('undoCard',JSON.stringify({taskId:id})))
          },
          fail:showError
        });
      }
    }catch(e){
      if(seq===revision)showError(e);
    }finally{
      if(seq===revision){
        fetching='';page.removeAttribute('aria-busy');
        if(wakeTasks && screen==='tasks' && !document.hidden && panel.getClientRects().length){
          wakeTasks=false;queueMicrotask(()=>refresh());
        }
      }
    }
  }
  function checkReconnect(){
    if(document.hidden){deferredReconnect=true;return;}
    if(screen==='waiting' && folderTaskView){refreshWaiting();return;}
    refreshFolderRows();
    if(screen==='tasks' && folderTaskView && panel.getClientRects().length)refresh();
  }
  function onShown(){
    if(deferredReconnect){deferredReconnect=false;deferredDirectory=false;checkReconnect();return;}
    if(!folderTaskView){deferredDirectory=false;refreshFolderRows();return;}
    if(screen==='waiting'){deferredDirectory=false;refreshWaiting();return;}
    if(deferredDirectory){deferredDirectory=false;refreshFolderRows();}
    if(screen==='tasks')refresh();
  }
  window.addEventListener('reduction-tasks-changed', () => {
    if(document.hidden){deferredDirectory=true;wakeWaiting=true;wakeTasks=true;return;}
    if(screen==='waiting' && folderTaskView){refreshWaiting();return;}
    if(screen==='tasks' && folderTaskView && panel.getClientRects().length){refresh();return;}
    refreshFolderRows();
  });
  if (desktop) window.addEventListener('reduction-task-harness-changed', () => {
    space=undefined;last='';
    if(document.hidden)deferredDirectory=true;else refreshFolderRows();
  });
  if (desktop) window.addEventListener('reduction-desktop-reconnected', checkReconnect);
  workspaceMentions(()=>api('directory'),showTextMode);
  refreshFolderRows();
  if(desktop){
    document.getElementById('tabCards')?.addEventListener('click',()=>{
      if(folderTaskView)closeFolderTasks();else panel.classList.add('hidden');
    });
    document.getElementById('tabStream')?.addEventListener('click',()=>{panel.classList.add('hidden');});
  }
  document.addEventListener('visibilitychange',()=>{if(!document.hidden)onShown();});
});
