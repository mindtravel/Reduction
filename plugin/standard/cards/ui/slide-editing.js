import {parseSlideDocument, slideLabels} from './slide-format.js';

const valid = value => typeof value === 'string' && !!value.trim() && value.length <= 1024;

export function openSlides(html, saved = []) {
  const {slides} = typeof html === 'string' ? parseSlideDocument(html) : html;
  const pages = slides.map(s=>slideLabels(s.draw));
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
  };
}


// Rewrites the presentation webpage itself: the viewer's saved label changes replace
// their matching draw() literals and any static card-pages slots. The playback script
// and every other byte of the original file stay untouched.
export function applySlideChanges(html, saved = []) {
  const parsed = parseSlideDocument(html);
  const deck = openSlides(parsed, saved);
  const changes = deck.changes();
  if (!changes.length) return html;
  const {slides, start, end} = parsed;
  const edits = new Map(changes.map(item => [item.page + '/' + item.index, item]));
  const updated = slides.map((slide, pageIndex) => {
    const tokens = slideLabels(slide.draw);
    let draw = slide.draw;
    for (let index = tokens.length - 1; index >= 0; index--) {
      const item = edits.get((pageIndex + 1) + '/' + index);
      if (!item) continue;
      const token = tokens[index];
      draw = draw.slice(0, token.start) + JSON.stringify(item.text) + draw.slice(token.end);
    }
    return {...slide, draw};
  });
  let result = html.slice(0, start) + JSON.stringify(updated).replaceAll('<', '\\u003c') + html.slice(end);
  const marker = '<script type="application/json" id="card-pages">';
  const opened = result.lastIndexOf(marker);
  if (opened >= 0) {
    const closed = result.indexOf('</script>', opened + marker.length);
    if (closed >= 0 && closed - opened <= 2_000_000) {
      const data = JSON.parse(result.slice(opened + marker.length, closed));
      if (Array.isArray(data.drawings)) {
        for (const item of changes) {
          const at = item.page - 1;
          const svg = data.drawings[at];
          if (typeof svg !== 'string') continue;
          const escaped = item.text.replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('>', '&gt;');
          const pattern = new RegExp('(<text\\b[^>]*\\bdata-slot\\s*=\\s*(?:"' + item.index + '"|\'' + item.index + '\')[^>]*>)([\\s\\S]*?)(</text>)', 'i');
          data.drawings[at] = svg.replace(pattern, (_, open) => open + escaped + '</text>');
        }
        result = result.slice(0, opened + marker.length) + JSON.stringify(data).replaceAll('<', '\\u003c') + result.slice(closed);
      }
    }
  }
  return result;
}
