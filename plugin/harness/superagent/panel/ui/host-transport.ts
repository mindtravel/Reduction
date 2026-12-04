import {API_PREFIX,PANEL_PROTOCOL,validateRequest} from './protocol.js';

export interface Binding {
 project:string;workspaceId:string;workspaceBinding:string;language:'zh'|'en';theme:Record<string,string>;
}
interface Reply {protocol:string;id:string;type:'response'|'failure'|'closed'|'theme';status?:number;body?:string;message?:string;theme?:Record<string,string>}
export interface PanelHost {binding:Binding;openSession:(id:string)=>Promise<void>;dispose:()=>void}

/** One trusted document and one native authority. Nothing is installed in the parent window. */
export function connectHost():Promise<PanelHost>{
 return new Promise((resolve,reject)=>{
  const bind=(event:MessageEvent)=>{
   if(event.source!==parent||event.origin!==location.origin||event.data?.protocol!==PANEL_PROTOCOL||event.data?.type!=='bind'||event.ports.length!==1)return;
   const binding=event.data.binding as Binding;
   if(!binding||typeof binding.project!=='string'||!binding.project||typeof binding.workspaceId!=='string'||typeof binding.workspaceBinding!=='string'||!binding.workspaceId||!binding.workspaceBinding)return;
   window.removeEventListener('message',bind);
   const port=event.ports[0]!,pending=new Map<string,{resolve:(value:Reply)=>void;reject:(error:Error)=>void}>();let sequence=0,closed=false;
   const browserFetch=window.fetch.bind(window);let nativeStorage:Storage;
   try{nativeStorage=window.sessionStorage;}catch(error){port.close();reject(error);return;}
   const prefix='reduction/superagent-panel/'+JSON.stringify([binding.workspaceId,binding.workspaceBinding])+'/';
   const scopedStorage:Storage={get length(){return keys().length;},key:index=>keys()[index]??null,
    getItem:key=>nativeStorage.getItem(prefix+key),setItem:(key,value)=>nativeStorage.setItem(prefix+key,String(value)),
    removeItem:key=>nativeStorage.removeItem(prefix+key),clear:()=>{for(const key of keys())nativeStorage.removeItem(prefix+key);}};
   function keys(){const values:string[]=[];for(let i=0;i<nativeStorage.length;i++){const key=nativeStorage.key(i);if(key?.startsWith(prefix))values.push(key.slice(prefix.length));}return values;}
   try{Object.defineProperty(window,'sessionStorage',{configurable:true,value:scopedStorage});}catch(error){port.close();reject(error);return;}
   function theme(values:Record<string,string>){for(const [key,value]of Object.entries(values??{}))if(/^--(?:dsw-|panel-)[a-z0-9-]+$/.test(key)&&typeof value==='string')document.documentElement.style.setProperty(key,value);}
   theme(binding.theme);document.documentElement.lang=binding.language==='en'?'en':'zh-CN';
   function dispose(){if(closed)return;closed=true;for(const item of pending.values())item.reject(Error('Workspace panel was closed'));pending.clear();port.close();}
   function request(type:string,value:unknown){
    if(closed)return Promise.reject(Error('Workspace panel was closed'));
    const id=String(++sequence);return new Promise<Reply>((resolve,reject)=>{pending.set(id,{resolve,reject});try{port.postMessage({protocol:PANEL_PROTOCOL,type,id,value});}catch(error){pending.delete(id);reject(error);}});
   }
   port.onmessage=(event:MessageEvent<Reply>)=>{
    const reply=event.data;if(reply?.protocol!==PANEL_PROTOCOL)return;
    if(reply.type==='closed'){dispose();return;}
    if(reply.type==='theme'){theme(reply.theme??{});return;}
    const item=pending.get(reply.id);if(!item)return;pending.delete(reply.id);
    if(reply.type==='failure')item.reject(Error(reply.message||'Native panel request failed'));
    else if(reply.type==='response'&&Number.isInteger(reply.status)&&typeof reply.body==='string')item.resolve(reply);
    else item.reject(Error('Invalid native panel response'));
   };port.start();
   window.fetch=async(input:RequestInfo|URL,init?:RequestInit)=>{
    const url=new URL(input instanceof Request?input.url:String(input),location.href);
    if(url.origin!==location.origin||!url.pathname.startsWith(API_PREFIX))return browserFetch(input,init);
    const method=(init?.method??(input instanceof Request?input.method:'GET')).toUpperCase();
    const body=init?.body??(input instanceof Request&&method!=='GET'?await input.clone().text():undefined);
    if(body!==undefined&&typeof body!=='string')throw Error('Panel API body must be the original JSON text');
    const value=validateRequest({method,path:url.pathname.slice(API_PREFIX.length)+url.search,...body===undefined?{}:{body}});
    const reply=await request('request',value);
    return new Response(reply.status===204||reply.status===205||reply.status===304?null:reply.body,{status:reply.status,headers:{'content-type':'application/json'}});
   };
   window.addEventListener('pagehide',dispose,{once:true});
   resolve({binding,openSession:async id=>{await request('open-session',{sessionId:id});},dispose});
  };
  window.addEventListener('message',bind);
  parent.postMessage({protocol:PANEL_PROTOCOL,type:'ready'},location.origin);
 });
}
