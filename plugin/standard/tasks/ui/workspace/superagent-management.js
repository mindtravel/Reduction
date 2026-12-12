import {copy,same,createDraft} from './superagent-management-draft.js';
import {element as el,button,input,select,field,modelFields,schemaFields,admissionFields,words,lineDiff} from './superagent-management-fields.js';

const groups=[['overview','运行'],['eval','评估'],['policy','规则'],['sources','来源'],['executor','执行'],['prompts','提示词']];
const teamNames={communication:'沟通方式',scope:'任务范围',delivery:'交付要求'};
const number=text=>String(text).trim()?Number(text):null;
const revision=value=>Number.isSafeInteger(value)&&value>=0;
const promptConfig=config=>({...copy(config),overrides:copy(config.overrides??{})});
const rawBlock=(id,value)=>id==='executor'?{...copy(value),maxWorkers:String(value.maxWorkers),blockedCommands:value.blockedCommands.join(' ')}:
  id==='eval'?{...copy(value),timeoutSeconds:String(value.timeoutSeconds)}:copy(value);
const wireBlock=(id,value)=>id==='executor'?{...copy(value),maxWorkers:number(value.maxWorkers),blockedCommands:value.blockedCommands.split(/[\s,]+/).filter(Boolean)}:
  id==='eval'?{...copy(value),timeoutSeconds:number(value.timeoutSeconds)}:copy(value);

/** A view of the native management adapter. The host owns all settings, policy and version effects. */
export function mountSuperAgentManagement(target,{binding,request,onBack}){
  if(!document.getElementById('superagent-management-css')){
    const link=el('link');link.id='superagent-management-css';link.rel='stylesheet';link.href=new URL('./css/superagent-management.css',import.meta.url).href;document.head.append(link);
  }
  const dialog=el('dialog',undefined,'management-dialog'),root=el('section',undefined,'superagent-management');
  const header=el('header',undefined,'management-header'),notice=el('p',undefined,'management-status'),nav=el('nav',undefined,'management-nav'),body=el('div',undefined,'management-content');
  const heading=el('h2',binding.id+' · 工作区管理'),back=button('返回任务',()=>onBack(detached)),restartNotice=el('p','已保存，正在观察工作区读取恢复。','management-note');
  heading.id='management-title-'+crypto.randomUUID();dialog.setAttribute('aria-labelledby',heading.id);back.dataset.managementBack='true';restartNotice.hidden=true;
  const titleRow=el('div',undefined,'management-title');titleRow.append(heading,back);
  root.dataset.managementState='Loading';notice.setAttribute('role','status');nav.setAttribute('aria-label','工作区管理分组');
  header.append(titleRow,nav,notice,restartNotice);root.append(header,body);dialog.append(root);document.body.append(dialog);
  target.replaceChildren(el('p','工作区管理已打开。'));dialog.showModal();
  const drafts=new Map(),bars=new Map(),scope={workspaceId:binding.id,workspaceBinding:binding.scope};
  const ownedDialogs=new Set([dialog]);
  let alive=true,detached=false,view,group='overview',pauseBusy=false,promptTab='edit',section='communication',preview,previewSerial=0;
  let queue=Promise.resolve(),timer,restartTimer,restarting=false,restartDown=false,readError,skillName='',skillNameError='';
  let historyLoadBusy=false,historyMoreBusy=false;
  let historyRows=[],historyOffset=null;
  let previewRequestKey,previewBusy=false,previewError,previewTarget='orchestrator',previewCompare='default';
  dialog.addEventListener('cancel',event=>{event.preventDefault();onBack(detached);});
  const storageKey=id=>'reduction/superagent-management/'+JSON.stringify([scope.workspaceId,scope.workspaceBinding,id]);
  function message(text,error=false){notice.textContent=text;notice.classList.toggle('management-error',error);}
  function detach(){
    detached=true;root.dataset.managementState='Detached';for(const draft of drafts.values())draft.detach();
    clearTimeout(timer);clearTimeout(restartTimer);
    for(const modal of ownedDialogs)if(modal!==dialog){modal.close();modal.remove();ownedDialogs.delete(modal);}
    message('工作区身份或授权已变化。输入仍按原工作区保留，请返回目录重新打开。',true);updateBars();
    back.textContent='返回工作区';nav.querySelectorAll('button').forEach(control=>control.disabled=true);
    body.querySelectorAll('input,select,textarea,button').forEach(control=>control.disabled=true);
  }
  async function call(action,args={}){
    if(!alive||detached)throw Object.assign(Error('工作区管理已停止接收操作。'),{ignored:true});
    const result=await request({...scope,action,...args});
    if(!alive)throw Object.assign(Error('页面已关闭'),{ignored:true});
    if(!result||result.workspaceId!==scope.workspaceId||result.workspaceBinding!==scope.workspaceBinding||result.action!==action){detach();throw Object.assign(Error('宿主回复的工作区身份不匹配。'),{ignored:true});}
    if(result.error){
      if(result.error.code==='forbidden')detach();
      throw Object.assign(Error(result.error.message||'操作未完成。'),{code:result.error.code,response:result,mayHaveCommitted:result.error.operationMayHaveCommitted});
    }
    return result;
  }
  function draftFor(id,value,version){
    if(!revision(version))throw Error('宿主未提供有效的配置版本。');
    if(!drafts.has(id))drafts.set(id,createDraft(storageKey(id),value,version));else drafts.get(id).receive(value,version);
    return drafts.get(id);
  }
  function receiveSettings(settings){
    if(!settings?.blocks||!settings.blocks.pause||!settings.blocks.eval||!settings.blocks.executor||!settings.blocks.policy)throw Error('宿主配置读回不完整。');
    for(const id of ['eval','executor','policy'])draftFor(id,rawBlock(id,settings.blocks[id].value),settings.blocks[id].revision);
    for(const source of settings.sources??[])draftFor('source:'+source.id,source.value,source.revision);
    if(view)view.settings=settings;
  }
  function receivePrompts(prompts){
    if(!prompts?.current?.config||!prompts.builtIn?.parts||!revision(prompts.current.revision)||
      !revision(prompts.status?.revision)||typeof prompts.status.notificationPending!=='boolean'||!Array.isArray(prompts.status.sessions))throw Error('宿主提示词读回不完整。');
    const before=drafts.get('prompts')?.state.value;
    draftFor('prompts',promptConfig(prompts.current.config),prompts.current.revision);
    if(before&&!same(before,drafts.get('prompts').state.value))clearPreview();
    if(!view||view.prompts.current.revision!==prompts.current.revision){historyRows=copy(prompts.history?.revisions??[]);historyOffset=prompts.history?.next_offset??null;}
    if(view)view.prompts=prompts;
  }
  function finishRestart(recovered){
    restarting=false;clearTimeout(restartTimer);restartNotice.hidden=true;root.dataset.restartState=recovered?'recovered':'observation-ended';
  }
  function restartTimeout(){clearTimeout(restartTimer);restartTimer=setTimeout(()=>{finishRestart(false);void refresh();},30000);}
  function observeRestart(){restarting=true;restartDown=false;restartNotice.hidden=false;root.dataset.restartState='waiting';restartTimeout();void refresh();}
  async function once(){
    if(!alive||detached)return;
    clearTimeout(timer);
    try{
      const result=await call('read');
      if(!Array.isArray(result.models?.groups))throw Error('宿主未返回本机模型目录。');
      const next={settings:result.settings,prompts:result.prompts,models:result.models},first=!view,changed=!same(view,next),failed=!!readError;
      const beforeDrafts=JSON.stringify([...drafts].map(([id,draft])=>[id,draft.state]));
      receiveSettings(result.settings);receivePrompts(result.prompts);view=next;readError=undefined;
      const draftsChanged=beforeDrafts!==JSON.stringify([...drafts].map(([id,draft])=>[id,draft.state]));
      if(restarting&&restartDown)finishRestart(true);
      root.dataset.managementState='Ready';message('');
      if(first)render();else if(changed||failed||draftsChanged)renderBody();else updateBars();
    }catch(error){if(!alive||error.ignored||detached)return;
      readError=error;
      if(restarting&&!restartDown){restartDown=true;root.dataset.restartState='unavailable';restartTimeout();}
      if(!view){root.dataset.managementState='Failed';body.replaceChildren(button('重试读取',refresh));}
      message(error.message,true);
    }finally{if(alive&&!detached)timer=setTimeout(refresh,(restarting?1000:5000)*(document.hidden?6:1));}
  }
  // The same queue semantics as upstream usePoll: a post-save read follows any current poll.
  function refresh(){return queue=queue.then(once);}
  const shown=()=>{if(!document.hidden)void refresh();};document.addEventListener('visibilitychange',shown);
  function edit(id,mutate,redraw=false,meta){
    const draft=drafts.get(id),before=draft.state.value;
    draft.edit(typeof mutate==='function'?mutate(copy(before)):mutate,id==='prompts'?{from:draft.state.meta?.from,selection:section,...meta}:undefined);
    if(id==='prompts'&&!same(before,draft.state.value))clearPreview();
    if(redraw)renderBody();else updateBars();
  }
  function updateBars(){
    for(const [id,nodes]of bars){
      const state=drafts.get(id).state,note=state.notice;
      nodes.form.dataset.draftState=state.detached?'Detached':({clean:'Clean',editing:'Editing',saving:'Saving',awaitingRevision:'AwaitingRevision'})[state.phase];
      nodes.form.dataset.draftNotice=note?.kind??'';if(nodes.fields)nodes.fields.disabled=state.busy||nodes.readonly||state.detached;
      nodes.save.disabled=!state.dirty||state.busy||nodes.readonly||detached;nodes.discard.disabled=!state.dirty||state.busy||detached;
      const error=['conflict','failed','invalid','unstored'].includes(note?.kind);
      const text=note?.kind==='conflict'?'同一版本有字段同时被修改，已保留你的输入。可核对后再次保存。\n'+state.conflicts.map(path=>path.join(' / ')).join('、'):
        note?.kind==='failed'?note.error:note?.kind==='invalid'?'请检查这些字段：'+note.fields.join('、'):
        note?.kind==='unstored'?'浏览器无法暂存草稿，请保留当前页面。':note?.kind==='merged'?'已合并其他位置的修改，请核对后保存。':note?.kind==='rebasing'?'正在读取并合并最新版本。':
        state.phase==='awaitingRevision'?(state.sent.restarting?'已保存，等待运行时恢复及版本读回。':'已保存，等待版本 '+state.sent.revision+' 的实际读回。'):
        state.phase==='saving'?'正在提交…':state.phase==='clean'?'已保存版本 '+state.revision:note?.kind==='restored'?'已恢复本次会话的草稿。':'有未保存修改，基于版本 '+state.revision;
      const from=state.meta?.from,origin=from==='defaults'?'草稿来自当前默认内容。':from?.revision!==undefined?'草稿来自历史版本 '+from.revision+'。':from?.reset?'已在草稿中恢复段落默认内容。':'';
      nodes.status.textContent=state.detached?'工作区身份已失效，原输入已保留。':[text,origin].filter(Boolean).join('\n');nodes.status.classList.toggle('management-error',error);
      nodes.actions.hidden=!state.dirty&&!state.busy&&!error;
    }
  }
  async function save(id){
    const draft=drafts.get(id);let sent;
    if(draft.state.phase!=='editing'||detached)return;
    try{
      sent=draft.begin();if(!sent)return;updateBars();
      const result=await call(id==='prompts'?'prompts_save':'settings_save',id==='prompts'?{config:sent.value,baseRevision:sent.revision}:{block:id,value:wireBlock(id,sent.value),revision:sent.revision});
      if(detached)return;
      if(!revision(result.revision)||(id==='prompts'?result.effect!=='next-request':result.saved!==true))throw Error('宿主未返回有效的保存回执，输入已保留。');
      draft.saved(result.revision,!!result.restarting);updateBars();
      if(result.restarting)observeRestart();else await refresh();
      if(alive&&!detached)renderBody();
    }catch(error){
      if(!alive||error.ignored||detached)return;
      const conflict=error.code==='conflict';
      if(conflict){
        await refresh();draft.refused({kind:'rebasing'});
      }else draft.fail(error.mayHaveCommitted?'请求未完整完成，部分修改可能已保存。输入已保留，请刷新核对。':error.message);
      if(alive&&!detached)renderBody();
    }
  }
  function form(id,title,build,{readonly=false}={}){
    const draft=drafts.get(id),form=el('form',undefined,'management-block'),fields=el('fieldset'),status=el('p',undefined,'management-status');
    form.dataset.managementBlock=id;status.setAttribute('role','status');form.append(el('h3',title),fields);
    build(fields,draft.state.value);
    attachSaveBar(id,form,fields,status,readonly);
    form.addEventListener('submit',event=>{event.preventDefault();if(form.reportValidity())void save(id);});
    form.addEventListener('invalid',event=>{for(let node=event.target.parentElement;node&&node!==form;node=node.parentElement)if(node.tagName==='DETAILS')node.open=true;},true);
    return form;
  }
  function attachSaveBar(id,owner,fields,status=el('p',undefined,'management-status'),readonly=false){
    owner.dataset.managementBlock=id;status.setAttribute('role','status');
    const actions=el('div',undefined,'management-actions'),saveButton=button('保存',()=>{if(owner.tagName!=='FORM')void save(id);}),discard=button('放弃修改',()=>{drafts.get(id).discard();renderBody();});
    if(owner.tagName==='FORM')saveButton.type='submit';actions.append(saveButton,discard);owner.append(status,actions);
    bars.set(id,{form:owner,fields,save:saveButton,discard,actions,status,readonly});
  }
  function render(){
    nav.replaceChildren(...groups.map(([id,label])=>{
      const item=button(label,()=>{if(group==='prompts'&&promptTab==='preview'&&group!==id)clearPreview();group=id;render();});if(id===group)item.setAttribute('aria-current','page');return item;
    }),button('刷新',refresh));renderBody();
  }
  function renderBody(){
    if(!alive||!view)return;
    const active=document.activeElement,targetName=root.contains(active)?active.name:null,caret=active?.selectionStart,end=active?.selectionEnd;
    const activeBlock=root.contains(active)?active.closest('[data-management-block]')?.dataset.managementBlock:null;
    const detailKey=node=>(node.closest('[data-management-block]')?.dataset.managementBlock??'')+':'+(node.dataset.ruleId??node.dataset.managementDetail??node.querySelector('summary')?.textContent);
    const opened=new Set([...body.querySelectorAll('details[open]')].map(detailKey));
    bars.clear();body.replaceChildren();
    if(group==='overview')renderOverview();
    if(group==='eval')body.append(form('eval','评估设置',(fields,value)=>{
      fields.append(field('主动处理模式',select('mode',value.mode,[{value:'off',label:'关闭主动评估'},{value:'observe',label:'仅观察'},{value:'auto',label:'自动处理候选'}],mode=>edit('eval',value=>({...value,mode}))), '明确交给工作区的请求仍按原入口处理。'));
      fields.append(field('评估超时（秒）',input('timeoutSeconds',value.timeoutSeconds,timeoutSeconds=>edit('eval',value=>({...value,timeoutSeconds})),{type:'number',required:true,min:30,max:600})));
      fields.append(modelFields(value.model,view.models,model=>edit('eval',value=>({...value,model})),'orchestrator'));
    }));
    if(group==='executor')body.append(form('executor','执行设置',(fields,value)=>{
      fields.append(modelFields(value.model,view.models,model=>edit('executor',value=>({...value,model})),'worker'));
      fields.append(field('同时执行的任务数',input('maxWorkers',value.maxWorkers,maxWorkers=>edit('executor',value=>({...value,maxWorkers})),{type:'number',required:true,min:1,max:16})));
      fields.append(field('执行目录',input('directory',value.directory,directory=>edit('executor',value=>({...value,directory})),{pattern:'/.*',spellcheck:false}), '留空使用宿主默认目录：'+(view.settings.environment?.root??'未提供')));
      const prepare=input('prepare',value.prepare,prepare=>edit('executor',value=>({...value,prepare})),{multiline:true,rows:4,maxLength:4000,spellcheck:false});
      fields.append(field('准备命令',prepare,'这里只保存准备命令，不会因查看或编辑而执行。'));
      const variables=el('details');variables.append(el('summary','可用环境变量'));
      for(const owner of view.settings.environment?.variables??[])for(const variable of owner.variables??[]){
        const row=el('p');row.append(button(variable.key,()=>{
          const previous=drafts.get('executor').state.value.prepare,start=prepare.selectionStart??previous.length,end=prepare.selectionEnd??start;
          const text='"$'+variable.key+'"',next=previous.slice(0,start)+text+previous.slice(end);
          edit('executor',value=>({...value,prepare:next}));prepare.value=next;prepare.focus();prepare.setSelectionRange(start+text.length,start+text.length);
        }),el('span',' '+words(variable.description)+(variable.ticket?'（随任务提供）':'')));variables.append(row);
      }
      fields.append(variables,field('禁用命令',input('blockedCommands',value.blockedCommands,blockedCommands=>edit('executor',value=>({...value,blockedCommands})),{spellcheck:false}), '以空格或逗号分隔命令名。git、gh、lark-cli 不能禁用。'));
    }));
    if(group==='policy')renderPolicy();
    if(group==='sources')renderSources();
    if(group==='prompts')renderPrompts();
    updateBars();
    body.querySelectorAll('details').forEach(node=>{if(opened.has(detailKey(node)))node.open=true;});
    if(targetName){const control=[...body.querySelectorAll('[name]')].find(node=>node.name===targetName);if(control&&!control.disabled){control.focus({preventScroll:true});if(caret!==null)try{control.setSelectionRange(caret,end);}catch{}}}
    else if(activeBlock){const block=[...body.querySelectorAll('[data-management-block]')].find(node=>node.dataset.managementBlock===activeBlock);if(block){block.tabIndex=-1;block.focus({preventScroll:true});}}
  }
  function renderOverview(){
    const pause=view.settings.blocks.pause,paused=pause.value.paused===true;
    const state=el('p',paused?'处理已暂停':'处理未暂停');state.dataset.pauseState=paused?'paused':'active';body.append(state);
    const control=button(paused?'恢复处理':'暂停处理',()=>confirmPause(!paused));control.disabled=pauseBusy||detached;
    body.append(control,el('p','暂停状态与执行设置分别保存。任务是否仍在执行，请查看任务页的实际状态。','management-note'));
    body.append(promptStatus());
  }
  function confirmPause(paused){
    const modal=el('dialog',undefined,'management-confirm'),heading=el('h2',paused?'暂停处理':'恢复处理'),actions=el('div',undefined,'management-actions');
    modal.dataset.managementConfirm='pause';heading.id='pause-confirm-'+crypto.randomUUID();modal.setAttribute('aria-labelledby',heading.id);
    const close=()=>{modal.close();modal.remove();ownedDialogs.delete(modal);};
    const confirm=button('确认',async()=>{
      if(pauseBusy)return;pauseBusy=true;confirm.disabled=true;renderBody();
      try{const result=await call('pause',{paused});if(typeof result.paused!=='boolean')throw Error('宿主未返回暂停状态。');
        await refresh();if(alive&&!detached)close();
      }catch(error){if(alive&&!error.ignored&&!detached)message(error.message,true);}
      finally{pauseBusy=false;if(confirm.isConnected)confirm.disabled=false;if(alive&&group==='overview'&&!detached)renderBody();}
    });
    actions.append(button('取消',close),confirm);modal.append(heading,el('p',paused?'确认暂停工作区的后续处理？':'确认恢复工作区处理？'),actions);
    modal.addEventListener('cancel',event=>{event.preventDefault();close();});ownedDialogs.add(modal);document.body.append(modal);modal.showModal();
  }
  function renderSources(){
    for(const source of view.settings.sources??[]){
      const id='source:'+source.id;
      body.append(form(id,words(source.title)||source.id,(fields,value)=>{
        fields.append(el('p',words(source.description),'management-note'));
        if(!source.installed)fields.append(el('p','此来源未安装，不能在这里保存设置。','management-error'));
        fields.append(field('启用来源',input(id+'.enabled',value.enabled,enabled=>edit(id,value=>({...value,enabled})),{type:'checkbox'})));
        if(!source.fields?.length)fields.append(el('p','此来源没有额外的账户或配置字段。','management-note'));
        fields.append(schemaFields(source.fields,value.config,{labels:source.labels,facts:source.facts,onChange:config=>edit(id,value=>({...value,config})),rerender:renderBody}));
      },{readonly:!source.installed}));
    }
  }
  function renderPolicy(){
    body.append(form('policy','处理规则',(fields,value)=>{
      const rules=el('div');
      const set=(id,patch)=>edit('policy',value=>({...value,rules:value.rules.map(rule=>rule.id===id?{...rule,...patch}:rule)}));
      for(const rule of value.rules){
        const details=el('details',undefined,'management-rule'),summary=el('summary',rule.name||'未命名规则');details.dataset.ruleId=rule.id;details.append(summary);
        details.append(field('启用规则',input('rule.'+rule.id+'.enabled',rule.enabled,enabled=>set(rule.id,{enabled}),{type:'checkbox'})));
        details.append(field('规则名称',input('rule.'+rule.id+'.name',rule.name,name=>{set(rule.id,{name});summary.textContent=name||'未命名规则';},{required:true,maxLength:100})));
        details.append(field('规则说明',input('rule.'+rule.id+'.instruction',rule.instruction,instruction=>set(rule.id,{instruction}),{multiline:true,required:true,rows:4,maxLength:2000})));
        const actions=el('div',undefined,'management-actions');
        actions.append(button('复制规则',()=>edit('policy',value=>{const index=value.rules.findIndex(item=>item.id===rule.id);value.rules.splice(index+1,0,{...value.rules[index],id:crypto.randomUUID()});return value;},true)),
          button('删除规则',()=>edit('policy',value=>({...value,rules:value.rules.filter(item=>item.id!==rule.id)}),true)));details.append(actions);rules.append(details);
      }
      fields.append(rules,button('添加规则',()=>edit('policy',value=>({...value,rules:[...value.rules,{id:crypto.randomUUID(),name:'',enabled:true,instruction:''}]}),true)));
      for(const source of view.settings.sources??[]){
        if(!source.installed||!source.policy)continue;
        const part=value.sources?.[source.id]??{allowed:[],admission:{}};
        const change=next=>edit('policy',value=>({...value,sources:{...value.sources,[source.id]:next}}));
        fields.append(el('h3',words(source.title)||source.id));
        const specs=source.policy.fields;
        fields.append(schemaFields(specs,part,{labels:source.labels,onChange:next=>{
          const latest=drafts.get('policy').state.value.sources?.[source.id]??part;
          change({...latest,...Object.fromEntries(specs.map(spec=>[spec.key,next[spec.key]]))});
        },rerender:renderBody}));
        if(source.policy?.rows)fields.append(admissionFields(source.policy,part.admission??{},admission=>change({...drafts.get('policy').state.value.sources[source.id],admission})));
        else fields.append(el('p','此来源未声明额外的接收范围表；已有范围值会保留。','management-note'));
      }
    }));
  }
  function promptStatus(){
    const status=view.prompts.status,box=el('div',undefined,'management-version');box.dataset.promptBindingStatus='true';
    box.append(el('p','最近读回的提示词版本：'+view.prompts.current.revision));
    box.append(el('p',status?.notificationPending?'等待向会话传入更新。':'没有等待传入的提示词通知。','management-note'));
    if(!status?.sessions?.length)box.append(el('p','尚无模型请求使用版本的记录。','management-note'));
    for(const session of status?.sessions??[])box.append(el('p',(session.role==='orchestrator'?'主会话':'执行器')+'最近请求采用版本 '+session.revision+'（'+(session.running?'会话运行中':'当前未运行')+'）'));
    return box;
  }
  function renderPrompts(){
    const draft=drafts.get('prompts'),built=view.prompts.builtIn;body.append(promptStatus());
    const tabs=el('div',undefined,'management-toolbar');for(const [id,label]of [['edit','编辑'],['preview','完整预览'],['history','历史版本']]){
      const item=button(label,()=>openPromptTab(id));if(id===promptTab)item.setAttribute('aria-current','page');tabs.append(item);
    }body.append(tabs);
    if(promptTab==='preview'||promptTab==='history'){
      const owner=el('section',undefined,'management-block'),content=el('div');owner.append(content);body.append(owner);
      if(promptTab==='preview')renderPreview(content);else renderHistory(content);
      attachSaveBar('prompts',owner);return;
    }
    body.append(form('prompts','提示词草稿',(fields,config)=>{
      const parts=built.parts,options=[...(built.sections??Object.keys(teamNames)).map(id=>({value:id,label:teamNames[id]??id})),
        ...parts.map(part=>({value:'part/'+part.key,label:'内置段落 · '+part.key})),...Object.keys(config.skills).map(id=>({value:'skill/'+id,label:'技能 · '+id}))];
      if(!options.some(option=>option.value===section))section='communication';
      fields.append(field('编辑内容',select('promptSection',section,options,value=>{section=value;renderBody();})));
      const part=section.startsWith('part/')?parts.find(part=>part.key===section.slice(5)):null,skill=section.startsWith('skill/');
      const text=part?(config.overrides?.[part.key]?.text??part.text):skill?config.skills[section.slice(6)]:config[section];
      const editor=input('promptText',text,text=>{
        edit('prompts',config=>{
          if(part){const previous=config.overrides?.[part.key];config.overrides={...config.overrides};if(text===part.text)delete config.overrides[part.key];else config.overrides[part.key]={text,base:previous?.base??part.base};}
          else if(skill)config.skills={...config.skills,[section.slice(6)]:text};else config[section]=text;return config;
        });
      },{multiline:true,rows:12,spellcheck:false});editor.className='management-editor';fields.append(field('正文',editor));
      if(part?.placeholders?.length)fields.append(el('p','请保留这些占位符：'+part.placeholders.join('、'),'management-note'));
      if(part&&config.overrides?.[part.key]?.base&&config.overrides[part.key].base!==part.base){
        fields.append(el('p','此段落的内置默认文本已有更新。你的文本仍然保留。','management-error'));
        const base=config.overrides[part.key].base,previous=view.prompts.defaultChanged.find(item=>item.part===part.key&&item.base===base)?.previous;
        fields.append(diffNode(previous??config.overrides[part.key].text,part.text));
        fields.append(button('保留我的文本并确认新默认版',()=>edit('prompts',config=>({...config,overrides:{...config.overrides,[part.key]:{text:config.overrides[part.key].text,base:part.base}}}),true)));
      }
      fields.append(button(skill?'删除此技能':'将此段落恢复默认',()=>edit('prompts',config=>{
        if(part)delete config.overrides[part.key];else if(skill)delete config.skills[section.slice(6)];else config[section]=built.defaults[section];return config;
      },true,{from:{reset:section}})));
      const skillError=el('p',skillNameError,'management-error');skillError.setAttribute('role','alert');skillError.hidden=!skillNameError;
      const name=input('newSkill',skillName,value=>{skillName=value;skillNameError='';skillError.hidden=true;},{spellcheck:false,placeholder:'例如 team-review'}),add=button('添加技能',()=>{
        const id=name.value.trim(),config=draft.state.value;
        if(!(new RegExp(built.skillName)).test(id)||Object.hasOwn(config.skills,id)||(built.builtin??[]).includes(id)){skillNameError='技能名无效、重复或属于内置技能。';skillError.textContent=skillNameError;skillError.hidden=false;return;}
        skillNameError='';skillName='';section='skill/'+id;edit('prompts',config=>({...config,skills:{...config.skills,[id]:''}}),true);
      });fields.append(field('新技能名称',name),skillError,add);
      fields.append(el('p','编辑与恢复只改变草稿。保存后是否已被会话使用，以实际版本记录为准。','management-note'));
    }));
  }
  function clearPreview(){preview=null;previewRequestKey=undefined;previewBusy=false;previewError=undefined;previewSerial++;root.dataset.previewState='Idle';}
  function openPromptTab(tab){
    if(tab!==promptTab){clearPreview();if(tab==='preview'){previewTarget='orchestrator';previewCompare=drafts.get('prompts').state.dirty?'saved':'default';}
      if(tab==='history'){historyRows=copy(view.prompts.history.revisions);historyOffset=view.prompts.history.next_offset;}}
    promptTab=tab;renderBody();
  }
  function diffNode(before,after){
    const node=el('pre',undefined,'management-preview management-diff');node.dataset.promptComparison='true';
    for(const line of lineDiff(before,after)){
      if(line.kind==='fold')node.append(el('span','… '+line.count+' 行相同 …\n'));
      else if(line.kind==='ins'||line.kind==='del')node.append(el(line.kind,line.text+'\n'));
      else node.append(line.text+'\n');
    }
    return node;
  }
  function sectionText(config,name){return name.startsWith('skill/')?config.skills[name.slice(6)]:Object.hasOwn(config,name)&&typeof config[name]==='string'?config[name]:undefined;}
  function partText(config,part){return config.overrides?.[part.key]?.text??part.text;}
  function renderPreview(output){
    const config=copy(drafts.get('prompts').state.value),key=JSON.stringify(config);
    if(previewRequestKey!==key){
      previewRequestKey=key;previewBusy=true;previewError=undefined;const serial=++previewSerial;root.dataset.previewState='Loading';
      void call('prompts_preview',{config}).then(result=>{
        if(!alive||detached||group!=='prompts'||promptTab!=='preview'||serial!==previewSerial||!same(config,drafts.get('prompts').state.value))return;
        if(typeof result.preview?.orchestrator!=='string'||typeof result.preview.worker!=='string'||!Array.isArray(result.preview.parts?.orchestrator)||!Array.isArray(result.preview.parts?.worker))throw Error('宿主未返回完整的分段预览。');
        preview={config,value:result.preview};previewBusy=false;root.dataset.previewState='Ready';renderBody();
      }).catch(error=>{if(alive&&!error.ignored&&!detached&&group==='prompts'&&promptTab==='preview'&&serial===previewSerial){previewBusy=false;previewError=error.message;root.dataset.previewState='Idle';renderBody();}});
    }
    output.append(el('p','这里预览团队内容、技能和内置段落，不保存草稿。执行器还会继承宿主和工作区的说明。','management-note'));
    if(previewError){output.append(el('p',previewError,'management-error'));return;}
    if(previewBusy||!preview){output.append(el('p','正在生成预览…','management-note'));return;}
    const dirty=drafts.get('prompts').state.dirty,shown=dirty?previewCompare:'default';
    const options=[{value:'orchestrator',label:'主会话'},{value:'worker',label:'执行器'},...Object.keys(preview.value.skills??{}).map(name=>({value:'skill/'+name,label:'技能 · '+name}))];
    if(!options.some(option=>option.value===previewTarget))previewTarget='orchestrator';
    output.append(field('预览对象',select('previewTarget',previewTarget,options,value=>{previewTarget=value;renderBody();})),
      field('比较内容',select('previewCompare',shown,[...(dirty?[{value:'saved',label:'与已保存内容比较'}]:[]),{value:'default',label:'与默认内容比较'}],value=>{previewCompare=value;renderBody();})));
    const skill=previewTarget.startsWith('skill/'),custom=skill&&Object.hasOwn(preview.config.skills,previewTarget.slice(6));
    const parts=skill?[{name:previewTarget,kind:custom?'team':'fixed',...custom?{}:{key:previewTarget},text:preview.value.skills[previewTarget.slice(6)]??''}]:preview.value.parts[previewTarget];
    const copyAll=button('复制全文',async()=>{try{await navigator.clipboard.writeText(parts.map(part=>part.text).join('\n\n'));message('已复制预览全文。');}catch(error){message('复制失败：'+error.message,true);}});
    output.append(el('p',(dirty?'当前草稿预览':'已保存版本 '+drafts.get('prompts').state.revision+' 的预览')+' · '+parts.length+' 段','management-note'),copyAll);
    const previewBody=el('div');previewBody.dataset.promptPreview='true';
    for(const part of parts){
      const entry=part.key?view.prompts.builtIn.parts.find(item=>item.key===part.key):undefined,sectionBox=el('section',undefined,'management-preview-part');
      sectionBox.append(el('h3',teamNames[part.name]??part.name));
      const baseConfig=shown==='saved'?view.prompts.current.config:view.prompts.builtIn.defaults;
      const base=part.kind==='team'?(part.heading===undefined?(sectionText(baseConfig,part.name)??''):part.heading+'\n'+(sectionText(baseConfig,part.name)??'')):
        part.kind==='fixed'&&entry?partText(baseConfig,entry):undefined;
      const template=part.kind==='generated'&&entry&&preview.config.overrides?.[entry.key]?.text!==view.prompts.current.config.overrides?.[entry.key]?.text;
      if(part.kind==='team'||entry)sectionBox.append(button('编辑此段',()=>{section=entry?'part/'+entry.key:part.name;openPromptTab('edit');}));
      if(base!==undefined&&base!==part.text)sectionBox.append(diffNode(base,part.text));
      else if(shown==='saved'&&!template)sectionBox.append(el('p',part.kind==='generated'?'运行时生成的内容。':'与已保存内容相同。','management-note'));
      else sectionBox.append(el('pre',part.text,'management-preview'));
      previewBody.append(sectionBox);
    }
    output.append(previewBody);
  }
  function renderHistory(output){
    const list=el('ul',undefined,'management-history');
    for(const version of historyRows){
      const load=button('载入版本 '+version.revision+' 为草稿',async()=>{
          if(historyLoadBusy||drafts.get('prompts').state.busy)return;historyLoadBusy=true;renderBody();
          try{const result=await call('prompts_read',{revision:version.revision});
            if(result.prompts?.selected?.revision!==version.revision)throw Error('历史版本读回不匹配。');
            const config=promptConfig(result.prompts.selected.config),keys=new Set(view.prompts.builtIn.parts.map(part=>part.key));
            config.overrides=Object.fromEntries(Object.entries(config.overrides).filter(([key])=>keys.has(key)));
            edit('prompts',config,false,{from:{revision:version.revision}});
          }catch(error){if(alive&&!error.ignored&&!detached)message(error.message,true);}
          finally{historyLoadBusy=false;if(alive&&!detached)renderBody();}
        });load.disabled=historyLoadBusy||drafts.get('prompts').state.busy||drafts.get('prompts').state.meta?.from?.revision===version.revision;
      const row=el('li');row.append(el('p','版本 '+version.revision+(version.savedAt?' · '+version.savedAt:'')),el('small',(version.changed??[]).join('、')),load);list.append(row);
    }output.append(el('p','载入历史版本只改变草稿；再次保存后才形成新版本。','management-note'),list);
    const defaults=button('将全部默认内容载入草稿',()=>{edit('prompts',promptConfig(view.prompts.builtIn.defaults),true,{from:'defaults'});});
    defaults.disabled=historyLoadBusy||drafts.get('prompts').state.busy||drafts.get('prompts').state.meta?.from==='defaults';output.append(defaults);
    if(historyOffset!==null){const more=button('更早的版本',async()=>{
      if(historyMoreBusy)return;historyMoreBusy=true;renderBody();
      try{const result=await call('prompts_read',{offset:historyOffset});
        if(result.prompts.current.revision!==view.prompts.current.revision){await refresh();message('提示词已有新版本，已重新读取历史。');return;}
        historyRows=[...new Map([...historyRows,...result.prompts.history.revisions].map(row=>[row.revision,row])).values()];historyOffset=result.prompts.history.next_offset;renderBody();
      }catch(error){if(alive&&!error.ignored&&!detached)message(error.message,true);}
      finally{historyMoreBusy=false;if(alive&&!detached)renderBody();}
    });more.disabled=historyMoreBusy;output.append(more);}
  }
  void refresh();
  return {refresh,dispose(){alive=false;previewSerial++;clearTimeout(timer);clearTimeout(restartTimer);document.removeEventListener('visibilitychange',shown);
    for(const modal of ownedDialogs){modal.close();modal.remove();}ownedDialogs.clear();},invalidate:detach};
}
