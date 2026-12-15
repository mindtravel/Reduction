import { openPdf, drawTextLayer } from '../../../core/pdf.js';
import { cardMediaPath } from '../../../core/card-media.js';
import { versions, pageNotes } from './pdf-card-protocol.js';
import { loadTranslationParts } from './pdf-translation-storage.js';
import { readLayout, saveLayout } from './pdf-layout-blocks.js';
import { drawChinese, translateDocument } from './pdf-page-translation.js';
import { parallelStyle } from './pdf-parallel-view.js';

const translationJobs = new Map();

function notifyJob(job) {
  for (const listener of [...job.listeners]) listener(job);
}

function persistJob(job) {
  let persisted = false;
  for (const saver of [...job.savers]) {
    try {
      if (saver(job.reference, job.pages) !== false) { persisted = true; break; }
    } catch { /* The translation pages stay in this job for a later write retry. */ }
  }
  job.persisted = persisted;
  job.running = false;
  job.done = true;
  job.progress = null;
  job.error = null;
  if (persisted && translationJobs.get(job.reference) === job) translationJobs.delete(job.reference);
  notifyJob(job);
  return persisted;
}

async function runTranslation(job) {
  let loaded;
  try {
    const path = cardMediaPath('a_' + job.reference, 'pdf');
    if (!path) throw Error('PDF 附件引用无效');
    const response = await fetch(path);
    if (!response.ok) throw Error('当前设备缺少附件');
    loaded = await openPdf(await response.arrayBuffer());
    await translateDocument(loaded, (page, count) => {
      job.progress = {page, count};
      notifyJob(job);
    }, job.controller.signal, job.pages);
    if (job.controller.signal.aborted) return;
    persistJob(job);
  } catch (error) {
    job.running = false;
    job.progress = null;
    if (job.controller.signal.aborted) {
      job.error = null;
      job.stopped = true;
      job.done = false;
      if (translationJobs.get(job.reference) === job) translationJobs.delete(job.reference);
    } else {
      job.error = error;
    }
    notifyJob(job);
  } finally {
    await loaded?.destroy().catch(() => {});
  }
}

function startTranslation(job, saver) {
  if (saver) job.savers.add(saver);
  if (!job.running) {
    job.running = true;
    job.done = false;
    job.stopped = false;
    job.error = null;
    job.progress = null;
    job.controller = new AbortController();
    notifyJob(job);
    void runTranslation(job);
  }
  return job;
}

const readerStyle = `
.card-inline-pdf { container-type:inline-size; position:relative; margin:0; }
.card-inline-pdf[hidden], [data-pdf-parallel][hidden] { display:none; }
.card-inline-pdf header { display:flex; align-items:center; flex-wrap:wrap; gap:.25em .5em; padding:0 0 .35em; }
.card-inline-pdf header strong { margin-inline-end:auto; overflow-wrap:anywhere; }
.card-inline-pdf :is(button,select,input) { font:inherit; color:inherit; background:transparent; border:0; box-shadow:none; border-radius:0; padding:2px 3px; }
.card-inline-pdf option {color:#111;background:white}
.card-inline-pdf button[aria-pressed=true],.card-inline-pdf :is(button,select,input):focus-visible {text-decoration:underline;text-underline-offset:.2em}
.card-inline-pdf button:disabled {opacity:.55}
.card-inline-pdf input {width:3ch;text-align:center;appearance:textfield}
.card-inline-pdf input::-webkit-inner-spin-button {appearance:none}
.card-inline-pdf header small { min-width:5ch; }
.card-inline-pdf .pdf-options { margin-inline-start:auto; }
.card-inline-pdf .pdf-options > summary { cursor:pointer; list-style:none; }
.card-inline-pdf .pdf-options > summary::-webkit-details-marker { display:none; }
.card-inline-pdf .pdf-option-actions { display:flex; align-items:center; gap:.4em; flex-wrap:wrap; }
.card-inline-pdf .pdf-status { position:absolute; z-index:3; margin:0; padding:.2em .6em; background:#222; color:white; font-size:.86em; }
.card-inline-pdf .pdf-status:empty { display:none; }
.card-inline-pdf .pdf-scroll { container-type:size; position:relative; width:100%; aspect-ratio:1 / 1.42; overflow:clip; }
.card-inline-pdf .pdf-scroll[data-zoomed] { overflow:auto; }
.card-inline-pdf .pdf-scroll[data-zoomed] .pdf-page { width:calc(100% * var(--pdf-zoom)); }
.card-inline-pdf .pdf-sheet { position:relative; width:100%; min-width:0; background:white; color:#111; }
.card-inline-pdf [data-facing=true] .pdf-page:not([hidden]) { display:grid; grid-template-columns:1fr 1fr; gap:0; }
.card-inline-pdf .pdf-page { margin:0 auto;position:relative;width:min(100%, calc(100cqh * var(--paper-ratio, .7071)));background:white;color:#111;overflow:hidden; }
.card-inline-pdf .pdf-note-control { position:absolute; right:2%; z-index:1; color:#68410e; }
.card-inline-pdf .pdf-note-control button { color:inherit; background:#fff0bb; padding:1px 5px; font:600 13px/1.4 system-ui; cursor:pointer; }
.card-inline-pdf .pdf-note-body { position:absolute; right:0; width:max-content; max-width:min(28ch,72cqw); padding:.55em .7em; background:#fff3ca; color:#34280d; font:14px/1.5 system-ui; white-space:pre-wrap; }
.card-inline-pdf .pdf-page-image { display:block; width:100%; height:100%; }
.card-inline-pdf .pdf-text {position:absolute;inset:0;line-height:1;overflow:hidden;text-align:initial; transform-origin:0 0; }
.card-inline-pdf .pdf-text :is(span,br) {position:absolute;white-space:pre;color:transparent;cursor:text;transform-origin:0 0}
.card-inline-pdf .pdf-text .markedContent {display:contents}
.card-inline-pdf .pdf-text ::selection {background:#3284ff66}
`;

function authoredText(element) {
  if (!element) return '';
  const copy=element.cloneNode(true);
  copy.querySelectorAll('[data-card-copy]').forEach(button=>button.remove());
  return copy.textContent.trim();
}

function showPageNotes(slot,notes,pageNumber) {
  if(!notes.length)return;
  const doc=slot.ownerDocument;
  const normalize=s=>s.replace(/[\s\u00ad]/gu,'').toLowerCase();
  const spans=[...slot.querySelectorAll('.pdf-text span:not(.markedContent), :scope > span[lang]')];
  const strings=spans.map(s=>normalize(s.textContent));
  const full=strings.join('');
  notes.forEach((note,index)=>{
    const quote=normalize(authoredText(note.querySelector('q')));
    const at=quote ? full.indexOf(quote) : -1;
    let sum=0;
    const target=at<0 ? null : spans[strings.findIndex(s=>(sum+=s.length)>at)];
    const top=target ? target.getBoundingClientRect().top-slot.getBoundingClientRect().top : 8+index*25;
    const wrap=doc.createElement('div');wrap.className='pdf-note-control';wrap.style.top=top+'px';
    const button=doc.createElement('button');button.type='button';button.textContent='注 '+(index+1);
    button.setAttribute('aria-label','第 '+pageNumber+' 页批注 '+(index+1));
    const body=doc.createElement('div');body.className='pdf-note-body';body.hidden=true;
    body.textContent=authoredText(note.querySelector('p')) || authoredText(note.querySelector('q'));
    button.setAttribute('aria-expanded','false');
    button.onclick=()=>{
      body.hidden=!body.hidden;
      button.setAttribute('aria-expanded',String(!body.hidden));
      wrap.style.zIndex=body.hidden?'1':'2';
    };
    wrap.append(button,body);slot.append(wrap);
  });
}

function mountReader(doc, anchor, editions, options) {
  const { save, editNotes, onDispose }=options;
  const panel=doc.createElement('div');panel.className='card-inline-pdf';panel.contentEditable='false';
  panel.innerHTML='<header><strong></strong><select aria-label="PDF 版本"></select><button data-original>原文</button><button data-chinese>翻译为中文</button><label>第 <input type="number" min="1" aria-label="跳到 PDF 页"> 页</label><small></small></header><p class="pdf-status" role="status"></p><div class="pdf-scroll" tabindex="0" aria-label="PDF 全文"></div>';
  const header=panel.querySelector('header'), title=header.querySelector('strong'), picker=header.querySelector('select');
  const previous=doc.createElement('button'),next=doc.createElement('button');
  previous.type=next.type='button';previous.textContent='‹';next.textContent='›';
  previous.setAttribute('aria-label','上一页');next.setAttribute('aria-label','下一页');
  const original=header.querySelector('[data-original]'), chinese=header.querySelector('[data-chinese]');
  const number=header.querySelector('input'), total=header.querySelector('small');
  number.parentElement.before(previous);total.after(next);
  const zoom=doc.createElement('select');
  zoom.setAttribute('aria-label','PDF 缩放');
  for(const factor of [1,1.5,2,3,4]){
    zoom.add(new Option(factor===1?'适应宽度':factor*100+'%',String(factor)));
  }
  next.after(zoom);
  const status=panel.querySelector('.pdf-status'),scroll=panel.querySelector('.pdf-scroll');
  for(const edition of editions) picker.add(new Option(edition.label,edition.ref));
  picker.hidden=editions.length===1;
  title.textContent=anchor.matches('img') ? anchor.alt||'PDF' : authoredText(anchor.querySelector(':scope > h3'))||'PDF';
  const container=anchor.matches('img')?anchor.parentElement:anchor;
  const saved=new Map(), layouts=new Map();
  scroll.title='Alt + ↑ / ↓ 逐像素滚动';
  for(const details of container.querySelectorAll(':scope > details[data-pdf-translation]')){
    const links=[...details.querySelectorAll(':scope > a[data-asset]')];
    layouts.set(details.dataset.pdfTranslation, {details, links});
    details.hidden=true;
  }
  if(anchor.matches('img')) anchor.replaceWith(panel);
  else {
    anchor.prepend(panel);
    for(const child of anchor.querySelectorAll(':scope > h3, :scope > p[data-pdf-version]')) child.hidden=true;
  }
  panel.addEventListener('click',event=>event.stopPropagation());
  if(editNotes){
    const button=doc.createElement('button');button.textContent='批注与版本';
    button.onclick=()=>editNotes(picker.value,Number(number.value)||1);header.append(button);
  }
  const optionsMenu=doc.createElement('details');
  optionsMenu.className='pdf-options';
  const more=doc.createElement('summary');more.textContent='⋯';more.setAttribute('aria-label','阅读选项');
  const actions=doc.createElement('div');actions.className='pdf-option-actions';
  const notesButton=editNotes && header.lastElementChild;
  actions.append(picker,original,chinese);
  if(notesButton)actions.append(notesButton);
  optionsMenu.append(more,actions);header.append(optionsMenu);
  let pdf, sequence=0, jobListener=null, currentPage=1, translated=false;
  const active=new Map(), slots=[];
  const viewKeys = ['compare','original','chinese'];
  const labels = ['对照','原文','中文'];
  const views = viewKeys.map((key,index)=>{
    const button=doc.createElement('button');
    button.type='button';button.textContent=labels[index];button.dataset.pdfMode=key;
    header.insertBefore(button,previous);return button;
  });
  const spread=editions.find(item=>item.label==='原页中英对照');
  const english=editions.find(item=>item.label==='英文原件') || editions[0];
  const overlay=editions.find(item=>item.label==='原页中文');
  const pairedFiles=Boolean(spread && overlay);
  picker.value=pairedFiles?spread.ref:english.ref;
  const paragraphView=anchor.querySelector(':scope > [data-pdf-parallel]');
  if(paragraphView){
    const optional=doc.createElement('details');
    const summary=doc.createElement('summary');summary.textContent='逐段译文';
    optional.append(summary);paragraphView.before(optional);optional.append(paragraphView);
  }
  let facing=false;
  zoom.onchange=()=>{
    scroll.toggleAttribute('data-zoomed',zoom.value!=='1');
    scroll.style.setProperty('--pdf-zoom',zoom.value);
    repaint();
  };
  const saver=save?((reference,pages)=>save(reference,saveLayout(doc,reference,pages),pages)):null;
  function flags(){
    const runningJob=translationJobs.get(picker.value);
    const retryable=Boolean(save && runningJob?.done && !runningJob.persisted);
    original.setAttribute('aria-pressed',String(!translated));chinese.setAttribute('aria-pressed',String(translated));
    chinese.textContent=runningJob?.running?'停止翻译':retryable?'重试写入':saved.has(picker.value)?'中文':'翻译为中文';
    chinese.disabled=!pdf;original.disabled=!pdf;
    const mode=pairedFiles ? (picker.value===spread.ref?'compare':picker.value===overlay.ref?'chinese':'original') :
      facing?'compare':translated?'chinese':'original';
    for(const button of views) {
      button.disabled=!pdf;
      button.setAttribute('aria-pressed',String(button.dataset.pdfMode===mode));
    }
  }
  function release(slot){
    const job=active.get(slot);
    if(job){job.render?.cancel();active.delete(slot);}
    slot.replaceChildren();
  }
  async function paint(slot){
    active.get(slot)?.render?.cancel();
    const job={}; active.set(slot,job);
    try{
      const n=Number(slot.dataset.page),page=await pdf.getPage(n);
      if(active.get(slot)!==job)return;
      const natural=page.getViewport({scale:1});
      slot.style.setProperty('--paper-ratio',natural.width*(facing?2:1)/natural.height);
      slot.style.aspectRatio=natural.width*(facing?2:1)+' / '+natural.height;
      const scale=(slot.clientWidth||600)/(facing?2:1)/natural.width;
      const view=page.getViewport({scale});
      // PDF.js loads its FontFaces into the host document, outside CARD's sandboxed frame.
      const buffer=document.createElement('canvas');
      const screenDensity=(window.devicePixelRatio||1)*(window.visualViewport?.scale||1);
      // Keep fine strokes legible at fit width and bound memory for very large zoomed pages.
      const density=Math.min(Math.max(2,screenDensity),Math.sqrt(8_000_000/(view.width*view.height)),8192/Math.max(view.width,view.height));
      buffer.width=Math.max(1,Math.ceil(view.width*density));buffer.height=Math.max(1,Math.ceil(view.height*density));
      job.render=page.render({canvasContext:buffer.getContext('2d'),viewport:view,transform:[density,0,0,density,0,0]});
      await job.render.promise;
      if(active.get(slot)!==job)return;
      // A canvas copied into the CARD iframe can have readable pixels but paint blank in WebView.
      const image=doc.createElement('img');
      image.className='pdf-page-image';image.alt='';image.draggable=false;
      image.width=buffer.width;image.height=buffer.height;image.src=buffer.toDataURL('image/png');
      await image.decode();
      if(active.get(slot)!==job)return;
      const sheet=doc.createElement('div');sheet.className='pdf-sheet';
      sheet.append(image);slot.replaceChildren(sheet);
      const blocks=translated && saved.get(picker.value)?.[n-1];
      let translatedSheet=sheet;
      if(facing){
        translatedSheet=doc.createElement('div');translatedSheet.className='pdf-sheet';
        translatedSheet.append(image.cloneNode());slot.append(translatedSheet);
      }
      if(blocks?.length)drawChinese(translatedSheet,buffer,blocks);
      buffer.width=buffer.height=0;
      if(facing || !blocks?.length){
        const layer=doc.createElement('div');layer.className='pdf-text';layer.style.setProperty('--scale-factor',scale);
        sheet.append(layer);await drawTextLayer(page,view,layer);
      }
      if(active.get(slot)===job)showPageNotes(sheet,pageNotes(container,picker.value,n),n);
    }catch(e){if(active.get(slot)===job)status.textContent='页面读取失败：'+e.message;}
  }
  function repaint(){
    scroll.dataset.facing=String(facing);
    const slot=slots[currentPage-1];
    if(slot){
      scroll.style.aspectRatio=String(Number(slot.dataset.ratio)*(facing?2:1));
      void paint(slot);
    }
    flags();
  }
  const resize=new ResizeObserver(entries=>{
    const width=entries[0]?.contentRect.width;
    if(width && width!==lastWidth){lastWidth=width;repaint();}
  });
  let lastWidth=0;resize.observe(scroll);
  let lastDensity=(window.devicePixelRatio||1)*(window.visualViewport?.scale||1), zoomTimer;
  function screenZoomChanged(){
    const density=(window.devicePixelRatio||1)*(window.visualViewport?.scale||1);
    if(density===lastDensity)return;
    lastDensity=density;
    clearTimeout(zoomTimer);zoomTimer=setTimeout(repaint,120);
  }
  window.addEventListener('resize',screenZoomChanged);
  window.visualViewport?.addEventListener('resize',screenZoomChanged);
  function updateFromJob(job){
    const ref=job.reference;
    if(ref!==picker.value)return;
    if(job.running){
      status.textContent=job.progress?'正在翻译第 '+job.progress.page+' / '+job.progress.count+' 页…':'正在翻译…';
    }else if(job.stopped){
      status.textContent='已停止翻译';
    }else if(job.error){
      status.textContent='翻译失败：'+job.error.message;
    }else if(job.done){
      saved.set(ref,job.pages);translated=true;
      const skipped=job.pages.filter(blocks=>!blocks.length).length;
      status.textContent=(job.persisted?'中文译文已写入卡片':'中文译文暂未写入卡片，已保留，稍后再试')+(skipped?'；'+skipped+' 页显示原页':'');
      repaint();
    }
    flags();
  }
  function watchJob(job){
    unwatchJob();
    const listener=()=>updateFromJob(job);
    job.listeners.add(listener);
    jobListener=()=>job.listeners.delete(listener);
    updateFromJob(job);
  }
  function unwatchJob(){
    if(jobListener){jobListener();jobListener=null;}
  }
  function clear(){
    unwatchJob();
    for(const slot of slots)release(slot);
    slots.length=0;scroll.replaceChildren();void pdf?.destroy();pdf=null;
  }
  onDispose(()=>{
    ++sequence;clear();resize.disconnect();clearTimeout(zoomTimer);
    window.removeEventListener('resize',screenZoomChanged);
    window.visualViewport?.removeEventListener('resize',screenZoomChanged);
  });
  async function load(requested=1){
    const turn=++sequence;clear();flags();status.textContent='正在打开 PDF…';total.textContent='';number.disabled=true;
    try{
      const ref=picker.value, path=cardMediaPath('a_' + ref,'pdf');
      if (!path) throw Error('PDF 附件引用无效');
      const resp=await fetch(path);
      if(!resp.ok)throw Error('当前设备缺少附件');
      const opened=await openPdf(await resp.arrayBuffer());
      if(turn!==sequence){await opened.destroy();return;}
      pdf=opened;const first=await pdf.getPage(1);if(turn!==sequence)return;
      let layoutProblem='';
      if(layouts.has(ref)&&!saved.has(ref)){
        const {details,links}=layouts.get(ref);
        try {
          const pages=links.length ? await loadTranslationParts(links,ref,pdf.numPages) : readLayout(details,pdf.numPages);
          if (!pages) throw Error('译文页码或内容与原件不匹配');
          saved.set(ref,pages);
        }
        catch(e){layoutProblem=e.message;}
        if(turn!==sequence)return;
      }
      const view=first.getViewport({scale:1});translated=saved.has(ref);
      facing=translated && !pairedFiles;scroll.dataset.facing=String(facing);
      currentPage=Math.max(1,Math.min(pdf.numPages,requested));
      scroll.style.aspectRatio=(view.width*(facing?2:1))+' / '+view.height;
      for(let i=1;i<=pdf.numPages;i++){
        const slot=doc.createElement('div');slot.className='pdf-page';slot.dataset.page=String(i);
        slot.setAttribute('aria-label','PDF 第 '+i+' 页');slot.dataset.ratio=String(view.width/view.height);slot.style.aspectRatio=view.width+' / '+view.height;slot.hidden=i!==currentPage;slots.push(slot);
      }
      scroll.append(...slots);number.value=String(currentPage);number.disabled=false;number.max=String(pdf.numPages);
      previous.disabled=currentPage===1;next.disabled=currentPage===pdf.numPages;
      total.textContent='/ '+pdf.numPages;status.textContent=layoutProblem;
      repaint();
      let existingJob=translationJobs.get(ref);
      if(existingJob?.done && !existingJob.persisted && saver){
        existingJob.savers.add(saver);
        persistJob(existingJob);
      }
      if(existingJob?.running || existingJob?.done)watchJob(existingJob);
      if(options.compare && turn===1 && !translated && !layoutProblem)views[0].click();
    }catch(e){if(turn===sequence)status.textContent='PDF 打开失败：'+e.message;}
  }
  picker.onchange=()=>load(currentPage);
  function jump(requested){
    const nextPage=Math.max(1,Math.min(slots.length,Number(requested)||1));
    if(!slots.length)return;
    release(slots[currentPage-1]);
    slots[currentPage-1].hidden=true;
    currentPage=nextPage;number.value=String(nextPage);
    slots[nextPage-1].hidden=false;
    previous.disabled=nextPage===1;next.disabled=nextPage===slots.length;repaint();
  }
  number.onchange=()=>jump(number.value);
  previous.onclick=()=>jump(currentPage-1);next.onclick=()=>jump(currentPage+1);
  original.onclick=()=>{facing=false;translated=false;repaint();};
  chinese.onclick=()=>{
    const ref=picker.value;
    const runningJob=translationJobs.get(ref);
    if(runningJob?.running){runningJob.controller?.abort();return;}
    if(runningJob?.done && !runningJob.persisted){
      if(saver)runningJob.savers.add(saver);
      watchJob(runningJob);
      persistJob(runningJob);
      flags();
      return;
    }
    if(saved.has(ref)){translated=true;repaint();return;}
    let job=translationJobs.get(ref);
    if(!job){
      job={reference:ref,pages:[],controller:null,running:false,done:false,stopped:false,error:null,
        progress:null,persisted:false,savers:new Set(),listeners:new Set()};
      translationJobs.set(ref,job);
    }
    watchJob(job);
    startTranslation(job,saver);
    flags();
  };
  for(const button of views)button.onclick=()=>{
    const mode=button.dataset.pdfMode;
    if(pairedFiles){
      const ref=({compare:spread,original:english,chinese:overlay})[mode].ref;
      if(picker.value!==ref){picker.value=ref;void load(currentPage);}
      return;
    }
    if(mode==='original')original.click();
    else {
      facing=mode==='compare';
      if(translationJobs.get(picker.value)?.running)flags();
      else chinese.click();
    }
  };
  void load();
}

export function mountCardPdfs(doc,{save,editNotes,host,comparison}={}) {
  const candidates=[...doc.querySelectorAll('section[data-pdf-group], img[data-asset$=".pdf"]')];
  if(!candidates.length)return;
  const style=doc.createElement('style');style.textContent=readerStyle+parallelStyle;doc.head.append(style);
  const cleanup=[];
  const frame=doc.defaultView.frameElement;
  const observer=host&&new MutationObserver(()=>{if(!frame?.isConnected)dispose();});
  function dispose(){observer?.disconnect();while(cleanup.length)cleanup.pop()();}
  observer?.observe(host,{childList:true});
  doc.defaultView.addEventListener('pagehide',dispose,{once:true});
  const counts=new Map();
  for(const anchor of candidates){
    const group=anchor.dataset.pdfGroup, reference=anchor.dataset.asset?.slice(2);
    const index=counts.get(reference)||0;
    if(reference)counts.set(reference,index+1);
    const editions=group?versions(anchor).map(a=>({ref:a.dataset.asset?.slice(2),label:a.textContent})):
      cardMediaPath('a_' + reference,'pdf')?[{ref:reference,label:anchor.alt||'原文'}]:[];
    if(!editions.length)continue;
    mountReader(doc,anchor,editions,{compare:!!save&&!!comparison&&comparison.group===group&&comparison.ref===editions[0].ref,
      save:save&&((ref,details,pages)=>save({group,reference,index},ref,details,pages)),
      editNotes:group&&editNotes&&((ref,page)=>editNotes(group,ref,page)),onDispose:fn=>cleanup.push(fn)});
  }
}
