// Selection lives in the editor frame. A gesture only moves the overlay; the host owns document edits.
export function bindTableSelection(frame, host) {
  let cachedSource, directory, active;
  const overlay=frame.createElement('div');
  overlay.style.cssText='position:fixed;pointer-events:none;border:2px solid Highlight;background:color-mix(in srgb,Highlight 12%,transparent);box-sizing:border-box;z-index:20';
  overlay.hidden=true;
  frame.body.append(overlay);
  function draw() {
    if (!active) return;
    const a=active.start.node.getBoundingClientRect(), b=active.end.node.getBoundingClientRect();
    const x=Math.min(a.left,b.left), y=Math.min(a.top,b.top);
    Object.assign(overlay.style,{left:x+'px',top:y+'px',width:(Math.max(a.right,b.right)-x)+'px',height:(Math.max(a.bottom,b.bottom)-y)+'px'});
    overlay.hidden=false;
  }
  function leave() {
    if(active) { active.actions.hidden=true; active.toggle.setAttribute('aria-pressed','false'); }
    active=null; overlay.hidden=true;
  }
  for(const table of frame.querySelectorAll('table[data-reduction-table-index]')) {
    if(table.parentElement.closest('table') || table.hasAttribute('data-chart')) continue;
    const bar=frame.createElement('div'), actions=frame.createElement('span'), feedback=frame.createElement('span');
    feedback.setAttribute('role','status');
    const button=(label,fn,parent)=>{
      const el=frame.createElement('button');el.type='button';el.textContent=label;el.addEventListener('click',fn);parent.append(el);return el;
    };
    const toggle=button('选区',()=>{
      if(active?.table===table){leave();return;}
      leave(); feedback.textContent='';
      const source=host.source();
      if(cachedSource!==source){directory=host.apply(source);cachedSource=source;}
      const entry=directory.blocks?.find(b=>b.sourceTableIndex===Number(table.dataset.reductionTableIndex));
      if(!entry?.tableEditable){feedback.textContent='当前表格不支持结构编辑';return;}
      const dom=Array.from(table.tBodies).flatMap(body=>Array.from(body.rows));
      const cells=new Map();
      if(dom.length!==entry.rows.length || entry.rows.some((line,r)=>line.length!==dom[r].cells.length ||
          line.some((cell,c)=>dom[r].cells[c].rowSpan!==cell.rowSpan || dom[r].cells[c].colSpan!==cell.colSpan))){
        feedback.textContent='表格已变化，请重新打开编辑器';return;
      }
      entry.rows.forEach((line,r)=>line.forEach((cell,c)=>{
        const node=dom[r].cells[c];cells.set(node,{...cell,node});
      }));
      const first=cells.values().next().value;
      if(!first)return;
      active={table,actions,toggle,entry,cells,start:first,end:first,source,revision:directory.revision,version:host.version?.()};
      table.tabIndex=0;table.focus();actions.hidden=false;toggle.setAttribute('aria-pressed','true');draw();
    },bar);
    toggle.setAttribute('aria-pressed','false');
    const run=(action,text)=>{
      const state=active;
      if(!state || state.table!==table)return;
      if(host.source()!==state.source || host.version?.()!==state.version){leave();feedback.textContent='草稿或版本已变化，请重新选择';return;}
      const a=state.start,b=state.end;
      const selection={start:{row:Math.min(a.row,b.row),column:Math.min(a.column,b.column)},
        end:{row:Math.max(a.row+a.rowSpan-1,b.row+b.rowSpan-1),column:Math.max(a.column+a.colSpan-1,b.column+b.colSpan-1)}};
      const base={revision:state.revision,tableRef:state.entry.tableRef};
      let op={...base,action,selection};
      if(text!==undefined)op.text=text;
      if(action==='clear'){
        const desc=host.apply(state.source,{...base,action:'table.range.describe',selection});
        if(desc.error || desc.partialMerge || desc.anchors.length>128){
          feedback.textContent=desc.error||'请选择完整合并区域，最多 128 格';return;
        }
        const refs=new Set(desc.anchors);
        op={...base,action:'table.cells.replace',changes:[...state.cells.values()].filter(c=>refs.has(c.cellRef))
          .map(c=>({cellRef:c.cellRef,old:c.text,text:''}))};
      }
      const result=host.apply(state.source,op);
      if(result.errorCode==='merge_text_conflict'){
        feedback.textContent=result.error;
        replacement.hidden=false;confirmText.hidden=false;replacement.focus();return;
      }
      if(typeof result.source!=='string'){feedback.textContent=result.error||'操作失败';return;}
      leave();host.commit(result.source);
    };
    function extent(){
      const a=active.start,b=active.end;
      return {top:Math.min(a.row,b.row),left:Math.min(a.column,b.column),
        bottom:Math.max(a.row+a.rowSpan-1,b.row+b.rowSpan-1),right:Math.max(a.column+a.colSpan-1,b.column+b.colSpan-1)};
    }
    function at(r,c){
      for(const cell of active.cells.values())
        if(r>=cell.row && c>=cell.column && r<cell.row+cell.rowSpan && c<cell.column+cell.colSpan)return cell;
    }
    function expand(rows){
      const area=extent();
      const first=rows?at(area.top,1):at(1,area.left);
      const last=rows?at(area.bottom,active.entry.columnCount):at(active.entry.rowCount,area.right);
      if(first && last){focus(first,false);focus(last,true);}
      else feedback.textContent='所选行列存在空洞';
    }
    button('整行',()=>expand(true),actions);
    button('整列',()=>expand(false),actions);
    button('合并',()=>run('table.merge'),actions);
    button('取消合并',()=>run('table.unmerge'),actions);
    button('清空',()=>run('clear'),actions);
    const replacement=frame.createElement('input');replacement.setAttribute('aria-label','合并后的文本');replacement.hidden=true;actions.append(replacement);
    const confirmText=button('使用此文本合并',()=>run('table.merge',replacement.value),actions);confirmText.hidden=true;
    actions.hidden=true;bar.append(actions,feedback);table.before(bar);
    function focus(cell,extend){
      if(!extend)active.start=cell;
      active.end=cell;replacement.hidden=true;confirmText.hidden=true;replacement.value='';feedback.textContent='';draw();
      table.setAttribute('aria-label','表格选区，第 '+active.start.row+' 行 '+active.start.column+' 列至第 '+cell.row+' 行 '+cell.column+' 列');
    }
    function hit(event){return active?.table===table && active.cells.get(event.target.closest?.('td,th'));}
    table.addEventListener('pointerdown',event=>{
      const cell=hit(event);if(!cell || event.button!==0)return;
      event.preventDefault();table.focus();focus(cell,event.shiftKey);
    });
    table.addEventListener('pointermove',event=>{
      const cell=hit(event);if(cell && (event.buttons&1) && cell!==active.end)focus(cell,true);
    });
    table.addEventListener('keydown',event=>{
      if(active?.table!==table)return;
      if(event.key==='Escape'){leave();toggle.focus();return;}
      const current=active.end;
      let r=current.row,c=current.column;
      switch(event.key){case 'ArrowRight':c+=current.colSpan;break;case 'ArrowLeft':c--;break;
        case 'ArrowDown':r+=current.rowSpan;break;case 'ArrowUp':r--;break;default:return;}
      event.preventDefault();
      const target=at(r,c);
      if(target)focus(target,event.shiftKey);
    });
    table.addEventListener('copy',event=>{
      if(active?.table!==table || !event.clipboardData)return;
      const {top,left,bottom,right}=extent();
      if((bottom-top+1)*(right-left+1)>65535){event.preventDefault();feedback.textContent='复制范围过大';return;}
      const values=Array.from({length:bottom-top+1},()=>Array(right-left+1).fill(''));
      for(const cell of active.cells.values()){
        if(cell.row>=top && cell.row<=bottom && cell.column>=left && cell.column<=right)
          values[cell.row-top][cell.column-left]=cell.text;
      }
      event.clipboardData.setData('text/plain',values.map(row=>row.join('\t')).join('\n'));
      event.preventDefault();
    });
  }
  frame.addEventListener('mousedown',e=>{if(active?.table.contains(e.target)){e.preventDefault();e.stopImmediatePropagation();}},true);
  frame.addEventListener('input',e=>{if(active && !active.actions.contains(e.target))leave();});
  frame.addEventListener('scroll',draw,true);frame.defaultView.addEventListener('resize',draw);
}
