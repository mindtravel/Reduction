// A mention names an authorized workspace in the original Assistant message.
export function workspaceMentions(directory,showTextMode){
  const desktop=document.documentElement.classList.contains('desktop-client');
  const input=document.getElementById('textInput'),bar=document.getElementById('textMode');
  const trigger=document.createElement('button');trigger.type='button';trigger.className='mode-btn chief-mention';
  trigger.textContent='@';trigger.title=desktop?'选择文件夹':'选择工作区';trigger.setAttribute('aria-label',desktop?'选择文件夹':'选择工作区');
  input.before(trigger);
  const menu=document.createElement('div');menu.className='chief-mentions';menu.hidden=true;menu.id='workspaceMentions';
  menu.setAttribute('role','listbox');menu.setAttribute('aria-label',desktop?'文件夹':'工作区');bar.append(menu);
  trigger.setAttribute('aria-controls',menu.id);
  let sequence=0,active=-1;
  const prefix=/^@(?:\{[^}]*\}|[^\s{}]+)\s+/;
  const encode=name=>/\s/.test(name)?'@{'+name+'}':'@'+name;
  function close(){sequence++;menu.hidden=true;trigger.setAttribute('aria-expanded','false');active=-1;}
  function address(name){
    close();document.getElementById('tabStream').click();showTextMode();
    const draft=input.value;
    const rest=/^@[^\s]*$/.test(draft)?'':draft.replace(prefix,'');
    input.value=encode(name)+' '+rest;
    input.dispatchEvent(new Event('input',{bubbles:true}));input.focus();
  }
  async function open(filter=''){
    const version=++sequence;
    menu.hidden=false;trigger.setAttribute('aria-expanded','true');menu.textContent=desktop?'读取文件夹…':'读取工作区…';active=-1;
    try{
      const spaces=(await directory()).filter(s=>s.bound && s.id.toLowerCase().startsWith(filter.toLowerCase()));
      if(version!==sequence)return;
      menu.replaceChildren();
      for(const s of spaces){
        const item=document.createElement('button');item.type='button';item.setAttribute('role','option');
        item.textContent=encode(s.id);item.onclick=()=>address(s.id);menu.append(item);
      }
      if(!spaces.length)menu.textContent=desktop?'没有匹配的文件夹':'没有匹配的工作区';
    }catch(e){if(version===sequence)menu.textContent=e.message;}
  }
  trigger.onclick=()=>menu.hidden?open():close();
  input.addEventListener('input',()=>{
    const match=/^@\{?([^{}\s]*)$/.exec(input.value);
    if(match)open(match[1]);else close();
  });
  input.addEventListener('keydown',e=>{
    if(menu.hidden || e.isComposing)return;
    const items=[...menu.querySelectorAll('button')];
    if(e.key==='Escape'){close();e.stopImmediatePropagation();return;}
    if(items.length && ['ArrowDown','ArrowUp','Enter'].includes(e.key)){
      e.preventDefault();e.stopImmediatePropagation();
      if(e.key==='Enter'){items[Math.max(0,active)].click();return;}
      active=(active+(e.key==='ArrowDown'?1:-1)+items.length)%items.length;
      items.forEach((item,i)=>item.setAttribute('aria-selected',String(i===active)));
    }
  },true);
  document.addEventListener('pointerdown',e=>{if(!menu.hidden && !bar.contains(e.target))close();});
  return {address};
}
