import { createTextField } from './js/components/text-field.js';
// Only the current workspace's selected items go in a handoff. The catalogue contains labels.
export function materialPicker(project, request, initial=[]) {
  const element=document.createElement('details');
  const summary=document.createElement('summary');
  const kind=document.createElement('select'),query=createTextField({ type: 'search', placeholder: '搜索资料', label: '搜索应用资料' });
  const list=document.createElement('div'),pager=document.createElement('div');
  const feedback=document.createElement('span');
  const chosen=new Map(initial.map(item=>[JSON.stringify([item.kind,item.key]),item]));
  let offset=0,sequence=0,debounce;
  kind.setAttribute('aria-label','资料类型');
  for(const [id,label] of [['card','卡片正文'],['memo','待办事项'],['session','会话日志'],['replay','模型回放（含当时上下文）']])kind.add(new Option(label,id));
  feedback.setAttribute('role','status');
  element.className='chief-materials';
  element.append(summary,kind,query,list,pager,feedback);
  function label(){summary.textContent=chosen.size?'已引用 '+chosen.size+' 份应用资料':'引用资料';element.dispatchEvent(new Event('selectionchange'));}
  function pageButton(text,target){
    const b=document.createElement('button');b.type='button';b.className='text-btn';b.textContent=text;
    b.onclick=()=>{offset=target;load();};return b;
  }
  async function load(){
    const sequenceId=++sequence, selectedKind=kind.value;
    list.replaceChildren();pager.replaceChildren();feedback.textContent='读取中…';
    try{
      const data=await request('materials',{project,kind:selectedKind,query:query.value,offset});
      if(sequenceId!==sequence || !element.isConnected || !element.open)return;
      for(const item of data.items){
        const row=document.createElement('label'),check=document.createElement('input');
        const key=JSON.stringify([selectedKind,item.key]);
        check.type='checkbox';check.checked=chosen.has(key);
        check.onchange=()=>{
          if(check.checked && chosen.size>=16){check.checked=false;feedback.textContent='每单最多引用 16 份资料';return;}
          if(check.checked)chosen.set(key,{kind:selectedKind,key:item.key});else chosen.delete(key);
          feedback.textContent='';label();
        };
        row.append(check,document.createTextNode(item.title));list.append(row);
      }
      feedback.textContent=data.items.length?'':'没有匹配的资料';
      if(offset>0)pager.append(pageButton('上一页',Math.max(0,offset-40)));
      if(offset+data.items.length<data.total)pager.append(pageButton('下一页',offset+data.items.length));
    }catch(error){if(sequenceId===sequence && element.isConnected)feedback.textContent=error.message;}
  }
  element.ontoggle=()=>{if(element.open)load();else{sequence++;clearTimeout(debounce);}};
  kind.onchange=()=>{offset=0;load();};
  query.oninput=()=>{offset=0;sequence++;clearTimeout(debounce);debounce=setTimeout(load,180);};
  label();
  return {element, selection:()=>Array.from(chosen.values())};
}
