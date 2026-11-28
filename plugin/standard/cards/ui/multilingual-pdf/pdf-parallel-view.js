import { textBlocks } from './pdf-layout-blocks.js';

export const parallelStyle = `
[data-pdf-group] [data-pdf-parallel] { container-type:inline-size; margin:0; }
[data-pdf-group] [data-pdf-pair] { display:grid; grid-template-columns:minmax(0,1fr) minmax(0,1fr); gap:1.5em; margin:.85em 0; align-items:start; }
[data-pdf-group] [data-pdf-pair] > * { margin:0; min-width:0; line-height:1.6; overflow-wrap:anywhere; }
[data-pdf-group] [data-pdf-pair] [lang=en] { color:inherit; opacity:.82; }
[data-pdf-group] [data-pdf-parallel] :is(figure,table) { margin:1em 0; max-width:100%; }
[data-pdf-group] [data-pdf-parallel] img { max-width:100%; height:auto; }
[data-pdf-group] [data-pdf-parallel] aside { font-size:.9em; margin:.35em 0 1em; color:inherit; opacity:.8; }
[data-pdf-group] [data-pdf-parallel] .pdf-note-source { margin-inline-end:.6em; text-decoration:underline; text-underline-offset:.18em; }
[data-pdf-group] .pdf-parallel-menu { display:flex; align-items:baseline; gap:.65em; flex-wrap:wrap; margin:.2em 0 .6em; }
[data-pdf-group] .pdf-parallel-menu strong { margin-inline-end:auto; }
[data-pdf-group] .pdf-parallel-menu button { background:transparent; border:0; padding:2px; color:inherit; font:inherit; cursor:pointer; }
[data-pdf-group] .pdf-parallel-menu button[aria-pressed=true] { text-decoration:underline; text-underline-offset:.2em; }
[data-pdf-parallel] .pdf-table-wide { max-width:100%; overflow-x:auto; }
@container(max-width:440px){ [data-pdf-group] [data-pdf-pair] {grid-template-columns:1fr;gap:.15em;margin:1em 0} }
`;

export function bindParallelView(doc, group, reader, article, title, onMode) {
  const menu=doc.createElement('div');
  menu.className='pdf-parallel-menu';
  menu.contentEditable='false';
  article.contentEditable='false';
  article.addEventListener('click',event=>{
    if(!event.target.closest('a'))event.stopPropagation();
  });
  const heading=doc.createElement('strong');heading.textContent=title;
  const compare=doc.createElement('button');compare.textContent='中英对照';
  const paper=doc.createElement('button');paper.textContent='原页';
  menu.append(heading,compare,paper);group.prepend(menu);
  const pairs=[...article.querySelectorAll('[data-pdf-pair-id]')];
  for(const note of group.querySelectorAll(':scope > blockquote[data-pdf-note][data-pdf-pair-id]')){
    const pair=pairs.find(el=>el.dataset.pdfPairId===note.dataset.pdfPairId);
    const source=note.querySelector('a[data-page]'),comment=note.querySelector('p');
    if(!pair||!source||!comment)continue;
    const aside=doc.createElement('aside');
    const link=source.cloneNode(false);link.className='pdf-note-source';link.textContent='批注 · 第 '+source.dataset.page+' 页';
    const text=comment.cloneNode(true);text.querySelectorAll('[data-card-copy]').forEach(el=>el.remove());
    aside.append(link,doc.createTextNode(text.textContent));
    pair.after(aside);note.hidden=true;
  }
  function show(compareMode){
    reader.hidden=compareMode;article.hidden=!compareMode;
    compare.setAttribute('aria-pressed',String(compareMode));paper.setAttribute('aria-pressed',String(!compareMode));
    onMode(compareMode);
  }
  menu.addEventListener('click',event=>event.stopPropagation());
  compare.onclick=()=>show(true);paper.onclick=()=>show(false);
  show(true);
  return menu;
}

export async function makeParallelArticle(doc,pdf,pages,stillCurrent) {
  const article=doc.createElement('article');article.dataset.pdfParallel='';
  for(let i=0;i<pages.length;i++){
    if(!stillCurrent())return null;
    if(!pages[i].length)continue;
    const page=await pdf.getPage(i+1);
    const source=await textBlocks(page,page.getViewport({scale:1}));
    if(source.length!==pages[i].length) return null;
    for(let j=0;j<source.length;j++){
      const pair=doc.createElement('div');pair.dataset.pdfPair='';
      const en=doc.createElement('p');en.lang='en';en.textContent=source[j].text;
      const zh=doc.createElement('p');zh.lang='zh-CN';zh.textContent=pages[i][j].text;
      pair.append(en,zh);article.append(pair);
    }
  }
  return stillCurrent()?article:null;
}
