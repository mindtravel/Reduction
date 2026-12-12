import {PANEL_PROTOCOL,validateRequest,validateReply} from './protocol.js';

function theme(){
 const styles=getComputedStyle(document.documentElement),body=getComputedStyle(document.body);
 const read=(name,fallback)=>styles.getPropertyValue(name).trim()||fallback;
 const bg=read('--bg','#ffffff'),panel=read('--panel','#f6f6f6'),ink=read('--text','#222222'),muted=read('--muted','#666666'),border=read('--border','#cccccc'),brand=read('--field-focus',read('--accent','#315b66'));
 const result={'--panel-font':body.fontFamily,'--panel-field-surface':read('--field-surface',bg),'--panel-field-border':read('--field-border',border),'--panel-field-arrow':read('--field-arrow',ink),'--panel-field-hover':read('--field-hover',panel),
  '--panel-field-ink':read('--field-ink',ink),'--panel-field-focus':brand,'--panel-field-disabled-surface':read('--field-disabled-surface',panel),
  '--panel-field-disabled-ink':read('--field-disabled-ink',muted),'--panel-field-disabled-border':read('--field-disabled-border',border)};
 const groups=[
  [bg,['bg-base','bg-layer-1']],[panel,['bg-layer-2','bg-layer-3','bg-module-platform','interactive-bg-hover','interactive-bg-active','button-ghost-active-fill','toast-bg','tooltip-bg']],
  [ink,['label-primary','button-primary-fill']],[muted,['label-secondary','label-tertiary','label-caption','label-dimmed']],
  [border,['border-l2','border-l3','border-l4','button-ghost-active-border']],[brand,['brand-primary','link','button-primary-hover','state-business-primary']],
  [bg,['label-primary-foreground']],[read('--danger',ink),['state-error-primary']],[brand,['state-warn-primary']],[ink,['state-success-primary']],[muted,['state-idle-primary']]
 ];
 for(const [value,names]of groups)for(const name of names)result['--dsw-alias-'+name]=value;
 Object.assign(result,{'--dsw-alias-bg-mask-1':'rgba(0,0,0,.25)','--dsw-elevation-prominent':'0 10px 32px rgba(0,0,0,.2)',
  '--dsw-elevation-soft':'0 4px 16px rgba(0,0,0,.12)','--dsw-shadow-lv3':'0 10px 32px rgba(0,0,0,.2)','--dsw-mask-blur':'0px','--dsw-static-neutral-bluish-00':'#ffffff'});
 return result;
}
/** Mount one native workspace; request returns the original API status and body in the scoped carrier. */
export function mountSuperAgentPanel({binding,request,openSession,onClose=()=>{},language=document.documentElement.lang}){
 const english=language?.startsWith('en');
 if(typeof binding?.id!=='string'||!binding.id||typeof binding.project!=='string'||!binding.project||typeof binding.scope!=='string'||!binding.scope)throw Error('A current workspace directory and authority are required');
 if(!document.getElementById('superagent-panel-host-css')){const link=document.createElement('link');link.id='superagent-panel-host-css';link.rel='stylesheet';link.href=new URL('./host.css',import.meta.url).href;document.head.append(link);}
 const scope=Object.freeze({project:binding.project,workspaceId:binding.workspaceId??binding.id,workspaceBinding:binding.scope}),dialog=document.createElement('dialog'),header=document.createElement('header'),title=document.createElement('h2'),close=document.createElement('button'),frame=document.createElement('iframe');
 dialog.className='superagent-panel-shell';header.className='superagent-panel-title';title.textContent=binding.id+' · SuperAgent';close.textContent=english?'Close':'关闭';close.type='button';close.className='secondary-btn';header.append(title,close);
 frame.className='superagent-panel-frame';frame.title=binding.id+' · SuperAgent 管理';frame.src=new URL('./frame.html',import.meta.url).href;
 // Trusted packaged application, separate from the script-disabled user CARD renderer.
 frame.setAttribute('sandbox','allow-scripts allow-same-origin allow-forms');frame.setAttribute('allow','clipboard-write');dialog.append(header,frame);
 const channel=new MessageChannel(),seen=new Set();let active=true,bound=false;
 const respond=value=>{if(active)channel.port1.postMessage({protocol:PANEL_PROTOCOL,...value});};
 channel.port1.onmessage=async event=>{
  const packet=event.data;if(!active||packet?.protocol!==PANEL_PROTOCOL||typeof packet.id!=='string'||seen.has(packet.id))return;
  seen.add(packet.id);
  try{
   if(packet.type==='request'){
    const value=validateRequest(packet.value),reply=validateReply(await request({...scope,...value}),scope);
    respond({type:'response',id:packet.id,status:reply.status,body:reply.body});
   }else if(packet.type==='open-session'){
    if(typeof packet.value?.sessionId!=='string'||!packet.value.sessionId)throw Error('Invalid session identity');
    if(!openSession)throw Error(english?'The internal Session viewer is not available in this host.':'当前宿主尚未提供内部会话查看入口。');
    await openSession(packet.value.sessionId,scope);respond({type:'response',id:packet.id,status:204,body:''});
   }else throw Error('Unknown panel capability');
  }catch(error){respond({type:'failure',id:packet.id,message:error instanceof Error?error.message:String(error)});}
 };
 function ready(event){
  if(!active||bound||event.source!==frame.contentWindow||event.origin!==location.origin||event.data?.protocol!==PANEL_PROTOCOL||event.data.type!=='ready')return;
  bound=true;window.removeEventListener('message',ready);
  frame.contentWindow.postMessage({protocol:PANEL_PROTOCOL,type:'bind',binding:{...scope,language:language?.startsWith('en')?'en':'zh',theme:theme()}},location.origin,[channel.port2]);
 }
 window.addEventListener('message',ready);
 channel.port1.start();
 const observer=new MutationObserver(()=>{if(active&&bound)respond({type:'theme',theme:theme()});});observer.observe(document.documentElement,{attributes:true,attributeFilter:['class','style','data-skin','data-theme']});
 function dispose(){if(!active)return;respond({type:'closed'});active=false;window.removeEventListener('message',ready);observer.disconnect();channel.port1.close();channel.port2.close();dialog.close();dialog.remove();onClose();}
 dialog.addEventListener('cancel',event=>{event.preventDefault();dispose();});close.addEventListener('click',dispose);document.body.append(dialog);dialog.showModal();
 return {element:dialog,frame,scope,dispose};
}
