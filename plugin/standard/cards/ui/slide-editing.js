// Read the slide data only. Never evaluate a drawing function in the card host.
function decode(html) {
  const header = /\bconst\s+slides\s*=\s*(?=\[)/g;
  if (!header.test(html)) throw Error('没有找到可编辑的分页数据');
  const start = header.lastIndex;
  const end = html.indexOf('\n', start);
  const data = html.slice(start, end < 0 ? undefined : end).match(/^(\[.*\])\s*;/);
  if (!data) throw Error('不支持这种演示格式');
  const slides = JSON.parse(data[1]);
  if (!slides.length || !slides.every(s => typeof s?.draw === 'string')) throw Error('分页数据不完整');
  return {slides, start, end:start+data[1].length};
}

function labels(draw) {
  const tokens = [];
  for (const match of draw.matchAll(/\b(?:node|label|paragraph)\(\s*('(?:[^'\\]|\\.)*'|"(?:[^"\\]|\\.)*")/g)) {
    const raw = match[1];
    const start = match.index + match[0].length - raw.length;
    const text = raw[0] === '"' ? JSON.parse(raw) : raw.slice(1,-1).replace(/\\(['\\])/g,'$1');
    tokens.push({start,end:start+raw.length,text});
  }
  return tokens;
}

const valid = value => typeof value === 'string' && !!value.trim() && value.length <= 1024;

export function openSlides(html, saved = []) {
  const {slides,start,end} = decode(html);
  const pages = slides.map(s=>labels(s.draw));
  let edits = new Map(), revision = 0;
  const undo = [], redo = [];
  function check({page,index,original}) {
    if (!Number.isInteger(page) || !Number.isInteger(index) || pages[page-1]?.[index]?.text !== original ||
        typeof original !== 'string') throw Error('原件已变化，请重新选择');
    return page + '/' + index;
  }
  for (const item of saved) {
    if (!valid(item.text)) throw Error('修改记录不完整');
    edits.set(check(item), {...item});
  }
  function apply({key,after}) {
    if (after) edits.set(key,after);
    else edits.delete(key);
    revision++;
  }
  function replace({page,index,text},value) {
    const original = pages[page-1]?.[index]?.text;
    const key = check({page,index,original});
    const before = edits.get(key);
    if (text !== (before?.text ?? original) || !valid(value) || text === value) return false;
    const after = value === original ? undefined : {page,index,original,text:value};
    const change = {key,before,after};
    apply(change);
    undo.push(change);
    if (undo.length > 100) undo.shift();
    redo.length = 0;
    return true;
  }
  return {
    count:slides.length,
    get canUndo(){return undo.length>0;},
    get canRedo(){return redo.length>0;},
    note:page=>slides[page-1].note,
    texts:page=>pages[page-1].map(({text},index)=>({page,index,text:edits.get(page+'/'+index)?.text ?? text})),
    changes:()=>Array.from(edits.values(),entry=>({...entry})),
    replace,
    invalidate(){revision++;},
    async ask(target,instruction,request) {
      const ticket = ++revision;
      const value = await request({text:target.text,instruction});
      return ticket === revision && replace(target,value);
    },
    undo(){
      const change = undo.pop();
      if (!change) return;
      apply({key:change.key,after:change.before});
      redo.push(change);
    },
    redo(){
      const change = redo.pop();
      if (!change) return;
      apply(change);
      undo.push(change);
    },
    exportHtml(){
      if (!edits.size) return html;
      const copy = slides.map((slide,i)=>{
        let draw = slide.draw;
        for (let j=pages[i].length-1;j>=0;j--) {
          const item = edits.get((i+1)+'/'+j);
          if (!item) continue;
          const token = pages[i][j];
          draw = draw.slice(0,token.start)+JSON.stringify(item.text)+draw.slice(token.end);
        }
        return {...slide,draw};
      });
      return html.slice(0,start)+JSON.stringify(copy).replaceAll('<','\\u003c')+html.slice(end);
    },
  };
}
