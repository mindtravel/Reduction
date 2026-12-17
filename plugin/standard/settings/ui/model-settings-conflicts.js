import {readModelSettingsConflict,resolveModelSettingsConflict,settingsFailure} from './settings-store.js';
import {registerUpdateBlocker} from '../chat/update-install.js';

const roleTitles={assistant:'助手',orchestrator:'主管',worker:'员工'};
export function createModelConflictView({original,token,draft,isDirty,commit,scopeChanged,busyChanged}) {
  const dialog=document.getElementById('modelSettingsConflict');
  const choices=document.getElementById('modelConflictChoices'),message=document.getElementById('modelConflictMessage');
  const close=document.getElementById('modelConflictClose'),reload=document.getElementById('modelConflictReload');
  let session=null,epoch=0,state='Closed',priorBack,busy=false;
  function mark(next,text='') {
    state=next;dialog.dataset.state=next;message.textContent=text;
    busy=next==='Reading'||next==='Resolving';
    busyChanged?.(busy);
    close.disabled=busy;reload.disabled=next!=='Unavailable';
    dialog.setAttribute('aria-busy',String(busy));
    for(const button of choices.querySelectorAll('[data-resolve-candidate]'))button.disabled=next!=='Choosing';
  }
  function clear() {
    session=null;choices.replaceChildren();document.getElementById('modelConflictRole').textContent='';
  }
  function closeView() {
    if(busy)return;
    ++epoch;clear();mark('Closed');
    if(dialog.open)dialog.close();
    if(window.onAndroidBack===back)window.onAndroidBack=priorBack;
  }
  function back(...args) {
    if(dialog.open){closeView();return true;}
    return typeof priorBack==='function'?priorBack.apply(this,args):false;
  }
  function current(request,turn) {
    return session===request && epoch===turn && token()===request.token &&
      original()?.settingsContext?.libraryId===request.libraryId;
  }
  function fail(result) {
    mark('Unavailable',result.message);
    if(result.code==='library_changed')scopeChanged();
  }
  function field(label,value,secret=false) {
    const row=document.createElement('label');row.className='field';
    const caption=document.createElement('span');caption.textContent=label;row.append(caption);
    const input=document.createElement('input');input.readOnly=true;input.value=value;input.translate=false;
    input.type=secret?'password':'text';input.autocomplete='off';input.spellcheck=false;row.append(input);
    if(secret){
      const toggle=document.createElement('button');toggle.type='button';toggle.className='secondary-btn';
      toggle.textContent='显示密钥';toggle.setAttribute('aria-pressed','false');
      toggle.onclick=()=>{const show=input.type==='password';input.type=show?'text':'password';
        toggle.textContent=show?'隐藏密钥':'显示密钥';toggle.setAttribute('aria-pressed',String(show));};
      row.append(toggle);
    }
    return row;
  }
  function card(label,configuration,candidateId,selectable=true,number) {
    const section=document.createElement('section');section.className='model-conflict-candidate';
    section.dataset.configurationSource=selectable?(candidateId===null?'current':'candidate'):'draft';
    const title=document.createElement('h3');title.textContent=label;
    if(number!==undefined){const ordinal=document.createElement('span');ordinal.translate=false;ordinal.textContent=' '+number;title.append(ordinal);}
    section.append(title);
    section.append(field('服务',configuration.plugin));
    for(const [id,api] of Object.entries(configuration).filter(([id])=>id!=='plugin').sort(([a],[b])=>a.localeCompare(b))){
      const details=document.createElement('details'),heading=document.createElement('summary');
      heading.textContent=id;heading.translate=false;details.append(heading);details.open=id===configuration.plugin;
      details.append(field('API 地址',api.baseUrl),field('模型 ID',api.model),field('API 密钥',api.key,true));
      if(api.pluginOptions!==undefined){
        const label=document.createElement('p'),options=document.createElement('pre');
        label.textContent='供应商选项';options.translate=false;options.textContent=JSON.stringify(api.pluginOptions,null,2);
        details.append(label,options);
      }
      section.append(details);
    }
    if(selectable){
      const choose=document.createElement('button');choose.type='button';choose.className='primary-btn';
      choose.dataset.resolveCandidate=candidateId===null?'current':candidateId;
      choose.textContent=candidateId===null?'保留当前已保存配置':'采用这份完整配置';
      choose.onclick=()=>resolve(candidateId);section.append(choose);
    }
    return section;
  }
  function paint(receipt) {
    choices.replaceChildren();
    const local=draft(session.role);
    if(isDirty(session.role)){
      const details=document.createElement('details'),title=document.createElement('summary');
      title.textContent='本页草稿（选择后将替换）';details.append(title,card('本页未保存修改',local,null,false));choices.append(details);
    }
    choices.append(card('当前已保存配置',receipt.current.configuration,null));
    receipt.candidates.forEach((candidate,index)=>choices.append(card('冲突候选',candidate.configuration,candidate.id,true,index+1)));
  }
  function read() {
    if(!session||busy)return;
    const request=session,turn=++epoch;request.token=token();
    mark('Reading','正在读取完整冲突配置…');
    const result=readModelSettingsConflict(request.role,original());
    if(!current(request,turn))return;
    if(!result.ok){fail(result);return;}
    request.context=result.settingsContext;
    paint(result);mark('Choosing','请选择一份完整配置。只有确认选择后才会保存。');
  }
  function resolve(candidateId) {
    if(!session||state!=='Choosing')return;
    const request=session,turn=++epoch;
    mark('Resolving','正在提交配置选择…');
    const result=resolveModelSettingsConflict(request.role,candidateId,request.context);
    if(!current(request,turn))return;
    if(!result.ok){fail(result);return;}
    clear();mark('Closed');commit(request.role,result.settings);
    if(dialog.open)dialog.close();
    if(window.onAndroidBack===back)window.onAndroidBack=priorBack;
  }
  close.addEventListener('click',closeView);
  reload.addEventListener('click',read);
  dialog.addEventListener('cancel',event=>{event.preventDefault();closeView();});
  registerUpdateBlocker(()=>busy?'正在处理模型配置冲突，请等待确认后再安装更新':null);
  return {
    open(role){
      if(!Object.hasOwn(roleTitles,role)||busy)return;
      ++epoch;clear();mark('Closed');
      session={role,token:token(),libraryId:original()?.settingsContext?.libraryId,context:null};
      document.getElementById('modelConflictRole').textContent=roleTitles[role];
      priorBack=window.onAndroidBack;window.onAndroidBack=back;
      if(!dialog.open)dialog.showModal();
      close.focus({preventScroll:true});read();
    },
    invalidate(){
      if(!session)return;
      ++epoch;choices.replaceChildren();session.context=null;
      mark('Unavailable',settingsFailure('library_changed').message);
    },
    close:closeView,
    get busy(){return busy;}
  };
}
