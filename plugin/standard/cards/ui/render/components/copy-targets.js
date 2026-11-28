import {Parser} from '../../../plugins/card/privacy-parser.js';

const bindings = new WeakMap();
const attribute = 'data-card-copy-origin';
const hash = async text => [...new Uint8Array(await crypto.subtle.digest('SHA-256', new TextEncoder().encode(text)))].map(n => n.toString(16).padStart(2,'0')).join('');

function parse(source) { const parser=new Parser({sourceCodeLocationInfo:true}); parser.tokenizer.write(source,true); return parser.document; }
function bodyOf(root) { return root.childNodes.find(n=>n.tagName==='html')?.childNodes.find(n=>n.tagName==='body'); }

/** The editor owns these live source elements. Recompute ranges from its current source. */
export function prepareEditorCopyTargets(sourceDoc, preview, originalSource) {
  const nonce=crypto.randomUUID();
  const initial='<!doctype html>\n'+sourceDoc.documentElement.outerHTML;
  const originals=[...sourceDoc.body.querySelectorAll('*')];
  preview.body.querySelectorAll('*').forEach((node,index)=>node.setAttribute('data-card-editor-copy-origin',nonce+':'+index));
  return frame => {
    for(const node of frame.querySelectorAll('[data-card-editor-copy-origin]')) {
      const value=node.getAttribute('data-card-editor-copy-origin'); node.removeAttribute('data-card-editor-copy-origin');
      if(!value.startsWith(nonce+':')) continue;
      const original=originals[Number(value.slice(nonce.length+1))];
      if(!original) continue;
      bindings.set(node,{async selection(source) {
        const serialized='<!doctype html>\n'+sourceDoc.documentElement.outerHTML;
        if(!original.isConnected || source !== serialized && !(source === originalSource && serialized === initial))
          throw Error('原文已变化，请刷新阅读内容后再复制');
        const path=[];
        for(let at=original;at!==sourceDoc.body;at=at.parentElement) {
          if(!at?.parentElement) throw Error('原组件已移除');
          path.unshift([...at.parentElement.children].indexOf(at));
        }
        let parsed=bodyOf(parse(source));
        for(const index of path) parsed=parsed?.childNodes.filter(n=>n.tagName)[index];
        const loc=parsed?.sourceCodeLocation;
        if(parsed?.tagName!==original.localName || !loc?.startTag || !(loc.endTag || loc.endOffset===loc.startTag.endOffset))
          throw Error('无法核对原始组件范围');
        return {format:'html',start:loc.startOffset,end:loc.endOffset,sourceSha256:await hash(source)};
      }});
    }
  };
}

/** Transient renderer identities. Authored attributes never authorize a selection. */
export function createCopyTargets(source, format = 'html') {
  const nonce = crypto.randomUUID();
  const ranges = new Map();
  let digest;
  function register(start, end) {
    const key = nonce + ':' + ranges.size;
    ranges.set(key, {start,end});
    return key;
  }
  function firstTag(html, key) {
    return html.replace(/^(\s*<[a-z][^\s/>]*)/i, '$1 ' + attribute + '="' + key + '"');
  }
  function annotateHtml(html = source, offset = 0, offsets) {
    const parser = new Parser({sourceCodeLocationInfo:true});
    parser.tokenizer.write(html,true);
    const inserts=[];
    function visit(node) {
      const loc=node.sourceCodeLocation;
      if (node.tagName && loc?.startTag && (loc.endTag || loc.endOffset === loc.startTag.endOffset)) {
        const start=offsets ? offsets[loc.startOffset] : offset+loc.startOffset;
        const end=offsets ? (offsets[loc.endOffset-1] + 1) : offset+loc.endOffset;
        if (Number.isInteger(start) && Number.isInteger(end)) {
          const at=loc.startTag.startOffset+1+node.tagName.length;
          inserts.push([at,' '+attribute+'="'+register(start,end)+'"']);
        }
      }
      for(const child of node.childNodes || []) visit(child);
    }
    visit(parser.document);
    let result=html;
    for(const [at,text] of inserts.sort((a,b)=>b[0]-a[0])) result=result.slice(0,at)+text+result.slice(at);
    return result;
  }
  function markdownTokens(tokens, normalized) {
    const offsets=[];
    for(let at=0;at<source.length;at++) { offsets.push(at); if(source[at]==='\r' && source[at+1]==='\n') at++; }
    const sub=(view,start,end)=>({text:view.text.slice(start,end),offsets:view.offsets.slice(start,end)});
    function unprefix(view,text) {
      const lines=text.split('\n'), mapped=[];
      let cursor=0;
      for(let i=0;i<lines.length;i++) {
        const next=view.text.indexOf('\n',cursor), end=next<0?view.text.length:next;
        const column=view.text.slice(cursor,end).indexOf(lines[i]);
        if(column<0) throw Error('无法定位 Markdown 原组件');
        mapped.push(...view.offsets.slice(cursor+column,cursor+column+lines[i].length));
        if(i<lines.length-1) mapped.push(view.offsets[end]);
        cursor=end+1;
      }
      return {text,offsets:mapped};
    }
    function bind(token,part) {
      let end=part.text.length;
      while(end>0 && /[\r\n]/.test(part.text[end-1])) end--;
      if(!end) return;
      token.copyOrigin=register(part.offsets[0],part.offsets[end-1]+1);
    }
    function walk(list,view) {
      let cursor=0;
      for(const token of list) {
        let raw=token.raw || '', start=view.text.indexOf(raw,cursor);
        if(start<0 && typeof token.text==='string') { raw=token.text; start=view.text.indexOf(raw,cursor); }
        if(start<0 || !raw) throw Error('无法定位 Markdown 原组件');
        cursor=start+raw.length;
        const part=sub(view,start,cursor);
        if(token.type==='html') token.text=annotateHtml(token.text || raw,0,part.offsets);
        else if(!['space','def'].includes(token.type)) bind(token,part);
        if(token.type==='blockquote') walk(token.tokens,unprefix(part,token.text));
        if(token.type==='list') {
          let itemCursor=0;
          for(const item of token.items) {
            const at=part.text.indexOf(item.raw,itemCursor);
            if(at<0) throw Error('无法定位 Markdown 列表原组件');
            itemCursor=at+item.raw.length;
            const itemView=sub(part,at,itemCursor);bind(item,itemView);
            walk(item.tokens,unprefix(itemView,item.text));
          }
        }
      }
    }
    walk(tokens,{text:normalized,offsets});
    return tokens;
  }
  return {annotateHtml, markdownTokens, firstTag,
    bind(doc) {
      for(const node of doc.querySelectorAll('['+attribute+']')) {
        const range=ranges.get(node.getAttribute(attribute));
        node.removeAttribute(attribute);
        if(range) bindings.set(node,{source,format,...range,digest:()=>digest ??= hash(source)});
      }
    }
  };
}

export async function originalCopySelection(node, source) {
  for(let at=node;at;at=at.parentElement) {
    const binding=bindings.get(at);
    if(!binding) continue;
    if(binding.selection) return binding.selection(source);
    if(binding.source!==source) throw Error('原文已变化，请刷新阅读内容后再复制');
    return {format:binding.format,start:binding.start,end:binding.end,sourceSha256:await binding.digest()};
  }
  return null;
}
