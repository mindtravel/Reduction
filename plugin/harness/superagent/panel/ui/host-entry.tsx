import {createRoot} from 'react-dom/client';
import {App} from './upstream/src/client/app.tsx';
import {en,zh} from './upstream/src/client/locales.ts';
import type {T} from './upstream/src/client/text.ts';
import {connectHost} from './host-transport.ts';

const target=document.getElementById('root')!;
try{
 const host=await connectHost(),dictionary=host.binding.language==='en'?en:zh;
 const labels:Record<string,string>=host.binding.language==='en'?{
  defaultModel:'Current local role default: {model}',defaultModelUnavailable:'Local role default unavailable',modelInherit:'Use the local role default'
 }:{defaultModel:'本机角色默认值：{model}',defaultModelUnavailable:'本机角色默认模型暂不可用',modelInherit:'使用本机角色默认值'};
 const t=((key:string,params?:Record<string,unknown>)=>{
  const template=labels[key]??(dictionary as Record<string,string>)[key]??key;
  return params?template.replace(/\{(\w+)\}/g,(match,name)=>Object.hasOwn(params,name)?String(params[name]):match):template;
 }) as T;
 const root=createRoot(target);
 root.render(<App t={t} openSession={host.openSession} deploymentForm={undefined}/>);
 window.addEventListener('pagehide',()=>{root.unmount();host.dispose();},{once:true});
 document.documentElement.dataset.panelHost='bound';
}catch(error){target.textContent=error instanceof Error?error.message:String(error);target.setAttribute('role','alert');}
