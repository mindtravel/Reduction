import {openSlides} from './slide-editing.js';
import {parseSlideDocument} from './slide-format.js';
import {drawing} from './slide-artwork.js';
import {rewrite} from './slide-rewrite.js';
import {cardMediaPath} from '../../core/card-media.js';

function show(block,ref,html,{save,canShare}) {
  const doc=block.ownerDocument;
  let saved=block.dataset.changes||'[]';
  const parsed=parseSlideDocument(html);
  const deck=openSlides(parsed,JSON.parse(saved));
  const {first,drawings,image}=parsed;
  const key='reduction.slide.'+ref;
  let page=Math.min(deck.count,Math.max(1,parseInt(sessionStorage.getItem(key)||first,10)||1));
  let selected,job;
  const el=(tag,label)=>{const node=doc.createElement(tag);if(label)node.textContent=label;return node;};
  function button(label,click){
    const b=el('button',label);b.type='button';b.onclick=click;return b;
  }
  function input(label){
    const field=el('input');field.placeholder=label;field.setAttribute('aria-label',label);
    field.maxLength=1024;field.style.cssText='min-width:0;flex:1 1 160px';
    return field;
  }
  const art=el('div'), bar=el('div'), edit=el('div'), status=el('div'), notes=el('div');
  const number=input('页码'), text=input('选中文字'), instruction=input('修改要求');
  number.type='number';number.min='1';number.max=String(deck.count);number.dataset.slideNumber='';
  number.style.cssText='width:4em;min-width:0;text-align:center;appearance:textfield';
  const prev=button('上一页',()=>go(page-1)),next=button('下一页',()=>go(page+1));
  const undo=button('撤销',()=>commit('undo')),redo=button('重做',()=>commit('redo'));
  const ai=button('AI 修改',ask);
  const note=button('讲稿',()=>{notes.hidden=!notes.hidden;});
  bar.className='slide-bar';
  notes.style.whiteSpace='pre-wrap';notes.hidden=true;
  status.setAttribute('role','status');
  bar.append(prev,number,el('span','/ '+deck.count),next,note);
  if(save)bar.append(undo,redo);
  function cancel(){
    deck.invalidate();job?.abort();job=null;ai.disabled=false;status.textContent='';
  }
  function close(){
    cancel();selected=null;edit.style.display='none';text.value='';instruction.value='';
  }
  function choose(label){
    cancel();selected=label;text.value=label.text;instruction.value='';
    edit.style.display='flex';text.focus();text.select();
  }
  function paint(animate=false){
    const reduce=matchMedia('(prefers-reduced-motion: reduce)').matches;
    const previous=art.querySelector('[data-motion]');
    for(const animation of art.getAnimations({subtree:true}))animation.cancel();
    const labels=deck.texts(page);
    block.dataset.pointerPage=String(page);
    block.dataset.pointerText=labels.map(label=>label.text).filter(Boolean).join(' ');
    number.value=String(page);prev.disabled=page===1;next.disabled=page===deck.count;
    undo.disabled=!deck.canUndo;redo.disabled=!deck.canRedo;
    notes.textContent=deck.note(page)||'此页没有讲稿';
    const svg=drawings?.[page-1];
    if(svg)art.replaceChildren(drawing(doc,svg,image,labels,save?choose:null));
    else art.replaceChildren(el('small','此文件未附静态画面，显示可编辑文字'),...labels.map(label=>
      save?button(label.text,()=>choose(label)):el('p',label.text)));
    if(!animate||reduce)return;
    const motion=art.querySelector('[data-motion]');
    if(previous&&motion){
      for(const [i,part] of Array.from(motion.children).entries()){
        const old=previous.children[i];
        if(!old||old.localName!==part.localName||!['circle','ellipse'].includes(part.localName))continue;
        const fields=part.localName==='circle'?['cx','cy','r']:['cx','cy','rx','ry'];
        const pose=node=>Object.fromEntries(fields.map(k=>[k,Number(node.getAttribute(k))+'px']));
        part.animate([pose(old),pose(part)],{duration:650,easing:'cubic-bezier(.65,0,.35,1)'});
      }
      motion.nextElementSibling?.animate([{opacity:0},{opacity:1}],{duration:380,delay:190,fill:'backwards'});
    }else art.animate([{opacity:0.25},{opacity:1}],{duration:230});
  }
  function go(n){
    const dest=Math.min(deck.count,Math.max(1,Math.trunc(n)||page));
    if(dest===page){number.value=String(page);return;}
    close();page=dest;sessionStorage.setItem(key,String(page));paint(true);
  }
  function commit(action){
    if(action==='undo')deck.undo();
    if(action==='redo')deck.redo();
    const changes=JSON.stringify(deck.changes());
    try {
      save(source=>{
        const targets=[...source.querySelectorAll('section[data-slides]')].filter(s=>s.querySelector('a[data-asset]')?.dataset.asset===ref);
        if(targets.length>1)throw Error('存在多个相同原件，请先移除重复项');
        const target=targets[0];
        if(!target||(target.dataset.changes||'[]')!==saved)throw Error('演示已有其他修改，请重新打开');
        if(changes==='[]')delete target.dataset.changes;
        else target.dataset.changes=changes;
      });
      saved=changes;close();paint();
    } catch(e){
      if(action==='undo')deck.redo();else deck.undo();
      status.textContent=e.message;
    }
  }
  async function ask(){
    if(!selected||!instruction.value.trim()||!canShare?.()){status.textContent='请填写修改要求，确认已保存且无私密内容';return;}
    cancel();
    const control=job=new AbortController();
    ai.disabled=true;status.textContent='正在改写…';
    try {
      const ok=await deck.ask(selected,instruction.value,input=>rewrite(input,control.signal));
      if(job!==control||!block.isConnected)return;
      if(ok)commit();else status.textContent='没有可用的修改，原文已保留';
    }catch(e){if(job===control)status.textContent=e.message;}
    finally{if(job===control){ai.disabled=false;job=null;}}
  }
  number.onchange=()=>go(Number(number.value));
  edit.style.cssText='display:none;gap:6px;flex-wrap:wrap';
  text.oninput=instruction.oninput=cancel;
  edit.append(text,button('应用',()=>{cancel();if(deck.replace(selected,text.value))commit();}),instruction,ai,button('取消',close));
  block.classList.add('slide-reader');
  block.contentEditable='false';
  block.tabIndex=0;
  for(const event of ['click','input','beforeinput','compositionend','paste','keydown'])
    block.addEventListener(event,e=>e.stopPropagation());
  block.onkeydown=e=>{
    if(e.target.closest('input,button')||e.isComposing)return;
    const direction={ArrowLeft:-1,ArrowRight:1,PageUp:-1,PageDown:1,' ':1}[e.key];
    if(direction){e.preventDefault();go(page+direction);}
  };
  block.replaceChildren(art,edit,status,bar,notes);paint();
  return {go:delta=>go(page+delta),cancel};
}

export function mountSlides(doc,options={}) {
  const blocks=[...doc.querySelectorAll('section[data-slides]')];
  if(!blocks.length)return;
  const frame=doc.defaultView.frameElement;
  const controller=new AbortController(),views=[];
  const observer=new MutationObserver(()=>{if(!frame.isConnected)dispose();});
  function dispose(){
    observer.disconnect();controller.abort();views.forEach(view=>view.cancel());
  }
  observer.observe(frame.parentNode,{childList:true});
  doc.defaultView.addEventListener('pagehide',dispose,{once:true});
  for(const block of blocks){
    const ref=block.querySelector('a[data-asset]')?.dataset.asset;
    const path=/^a_[a-f0-9]{32}$/.test(ref)?cardMediaPath(ref):null;
    if(!path)continue;
    async function load(){
      block.textContent='正在打开演示…';
      try{
        const response=await fetch(path,{signal:controller.signal});
        if(!response.ok)throw Error('原件尚未就绪');
        const html=await response.text();
        if(!controller.signal.aborted)views.push(show(block,ref,html,options));
      }catch(error){
        if(controller.signal.aborted)return;
        const retry=doc.createElement('button');retry.textContent='重试';retry.onclick=load;
        block.replaceChildren(error.message,retry);
      }
    }
    void load();
  }
  return direction=>views[0]?.go(direction);
}
