import { callBridge } from '../../../core/bridge.js';
import { textBlocks, encodeBlock } from './pdf-layout-blocks.js';

async function translate(input,signal) {
  signal.throwIfAborted();
  const id=callBridge('startPdfTranslation',JSON.stringify(input));
  if (!id) throw Error('当前客户端缺少翻译服务，请更新客户端并配置对话模型');
  const cancel = () => callBridge('cancelPdfTranslation',id);
  signal.addEventListener('abort',cancel,{once:true});
  try {
    let readFailures = 0;
    for (;;) {
      await new Promise(resolve=>setTimeout(resolve,450));
      signal.throwIfAborted();
      let result;
      try {
        result=JSON.parse(callBridge('pollPdfTranslation',id));
        readFailures = 0;
      } catch (error) {
        if (++readFailures >= 3) throw error;
        continue;
      }
      if(result.error) throw Error(result.error);
      if(result.translations) return result.translations;
    }
  } finally {
    signal.removeEventListener('abort',cancel);
    try { cancel(); } catch { /* The host expires jobs whose connection was lost. */ }
  }
}

export async function translateDocument(pdf,progress,signal,pages=[]) {
  for(let n=pages.length+1;n<=pdf.numPages;n++) {
    signal.throwIfAborted();progress(n,pdf.numPages);
    const page=await pdf.getPage(n), view=page.getViewport({scale:1});
    const blocks=await textBlocks(page,view);
    const translated=[];
    for(let begin=0;begin<blocks.length;) {
      let end=begin, length=0;
      while(end<blocks.length && end-begin<48 && (end===begin||length+blocks[end].text.length<6500)) {
        length+=blocks[end++].text.length;
      }
      const batch=blocks.slice(begin,end);
      const values=await translate(batch.map(block=>block.text),signal);
      if(values.length!==batch.length || values.some(v=>typeof v!=='string'||!v.trim())) throw Error('译文与原页文本块无法对应');
      batch.forEach((block,i)=>translated.push(encodeBlock(block,values[i],view)));
      begin=end;
    }
    pages.push(translated);
  }
  if(!pages.some(blocks=>blocks.length)) throw Error('未找到可翻译的横排文字；扫描 PDF 需要先做 OCR');
  return pages;
}

export function drawChinese(surface, canvas, blocks) {
  const doc=surface.ownerDocument,ctx=canvas.getContext('2d');
  const w=canvas.width,h=canvas.height;
  const width=surface.clientWidth || parseFloat(surface.style.width);
  const ink=v=>(Math.max(0,Math.min(255,Math.round(v))));
  function background([x,y,rw,rh]) {
    const pixels=[];
    for(const offset of [.15,.5,.85]){
      const px=Math.max(0,Math.min(w-1,Math.floor((x+rw*offset)*w)));
      const py=Math.max(0,Math.min(h-1,Math.floor(y*h)-1));
      pixels.push(ctx.getImageData(px,py,1,1).data);
    }
    return [0,1,2].map(i=>ink(pixels.map(p=>p[i]).sort((a,b)=>a-b)[1]));
  }
  function position(el,[x,y,rw,rh]) {
    Object.assign(el.style,{position:'absolute',left:x*100+'%',top:y*100+'%',width:rw*100+'%',height:rh*100+'%'});
  }
  for(const block of blocks){
    let bg=[255,255,255];
    for(const mask of block.masks){
      bg=background(mask);
      const cover=doc.createElement('span');position(cover,mask);
      cover.style.backgroundColor='rgb('+bg.join(',')+')';surface.append(cover);
    }
    const text=doc.createElement('span');position(text,block.box);
    Object.assign(text.style,{display:'block',color:bg.reduce((a,b)=>a+b,0)>390?'#111':'#fff',fontFamily:'system-ui,sans-serif',lineHeight:'1.02',overflowWrap:'anywhere',whiteSpace:'pre-wrap',overflow:'hidden',textAlign:'left',textIndent:'0'});
    text.lang='zh-CN';text.textContent=block.text;text.title=block.text;
    surface.append(text);
    let size=width*block.size;text.style.fontSize=size+'px';
    for(let i=0;i<40 && (text.scrollHeight>text.clientHeight+1||text.scrollWidth>text.clientWidth+1);i++){
      size*=.94;text.style.fontSize=size+'px';
    }
  }
}
