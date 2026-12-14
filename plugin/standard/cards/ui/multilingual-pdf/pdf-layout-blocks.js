// All geometry is in PDF.js viewport coordinates, independent of the card width.
export async function textBlocks(page, viewport) {
  const { items, styles } = await page.getTextContent();
  const runs = [];
  for (const item of items) {
    if (!item.str?.trim() || !item.width) continue;
    const [a,b,c,d,e,f] = item.transform;
    const [x,y] = viewport.convertToViewportPoint(e,f);
    const [endX,endY] = viewport.convertToViewportPoint(e+a,f+b);
    if (endX <= x || Math.abs(endY-y) > (endX-x)*0.15) continue;
    const size = Math.hypot(c,d) * viewport.scale;
    const ascent = styles[item.fontName]?.ascent ?? 0.8;
    runs.push({ x,y:y-ascent*size, w:item.width*viewport.scale, h:size, baseline:y,
      font:item.fontName, text:item.str.trim() });
  }
  runs.sort((a,b)=>a.baseline-b.baseline || a.x-b.x);
  const rows = [];
  for (const run of runs) {
    let row = rows.at(-1);
    if (!row || Math.abs(row[0].baseline-run.baseline)>Math.min(run.h,row[0].h)*0.23) {
      row=[];rows.push(row);
    }
    row.push(run);
  }
  const lines=[];
  for (const row of rows) {
    row.sort((a,b)=>a.x-b.x);
    let line;
    for (const run of row) {
      const gap=line ? run.x-line.x-line.w : Infinity;
      if (!line || run.font!==line.font || Math.abs(run.h-line.h)>run.h*.12 || gap>run.h*.72 || gap < -run.h*.2) {
        line={...run};lines.push(line);
      } else {
        line.text+=(gap>run.h*.12?' ':'')+run.text;
        line.w=Math.max(line.w,run.x+run.w-line.x);
      }
    }
  }
  const blocks=[];
  for (const line of lines) {
    if (!/[\p{Script=Latin}\p{Script=Cyrillic}\p{Script=Greek}\p{Script=Hiragana}\p{Script=Katakana}\p{Script=Hangul}\p{Script=Arabic}]{2}/u.test(line.text) ||
        /^[\d\s.+%×=()\-/]+$/.test(line.text) || /[=∫∑√]/u.test(line.text)) continue;
    const prev=blocks.findLast(block=>{
      const last=block.lines.at(-1),dy=line.baseline-last.baseline;
      return last.font===line.font && Math.abs(last.h-line.h)<line.h*.1 &&
        Math.abs(last.x-line.x)<line.h*.8 && dy>line.h*.85 && dy<line.h*1.65 &&
        last.w>line.h*11 && !/[.!?。！？:]$/.test(last.text);
    });
    if (prev) {
      prev.lines.push(line);prev.w=Math.max(prev.w,line.x+line.w-prev.x);
      prev.h=line.y+line.h-prev.y;prev.text+=(prev.text.endsWith('-')?'':' ')+line.text;
    } else blocks.push({x:line.x,y:line.y,w:line.w,h:line.h,fontSize:line.h,text:line.text,lines:[line]});
  }
  return blocks;
}

export function encodeBlock(block, translated, viewport) {
  const rect = r => [r.x/viewport.width,r.y/viewport.height,r.w/viewport.width,r.h/viewport.height]
    .map(v=>Number(v.toFixed(6)));
  return {box:rect(block), masks:block.lines.map(rect), size:block.fontSize/viewport.width, text:translated};
}

export function saveLayout(doc, ref, pages) {
  const details=doc.createElement('details');
  details.dataset.pdfTranslation=ref;
  details.lang='zh-CN';
  const summary=doc.createElement('summary');summary.textContent='中文译文';details.append(summary);
  pages.forEach((blocks,i)=>{
    const section=doc.createElement('section');section.dataset.pdfPage=String(i+1);
    for (const block of blocks) {
      const p=doc.createElement('p');
      p.dataset.pdfBox=JSON.stringify(block.box);
      p.dataset.pdfMasks=JSON.stringify(block.masks);
      p.dataset.pdfSize=String(block.size);p.textContent=block.text;section.append(p);
    }
    details.append(section);
  });
  return details;
}

export function validRect(r) {
  return Array.isArray(r) && r.length===4 && r.every(v=>Number.isFinite(v)&&Math.abs(v)<3) && r[2]>0 && r[3]>0;
}

export function validBlock(block) {
  return Boolean(block) && typeof block.text==='string' && block.text.trim().length>0 &&
    validRect(block.box) && Array.isArray(block.masks) && block.masks.every(validRect) &&
    Number.isFinite(block.size) && block.size>0 && block.size<1;
}

export function readLayout(details, pageCount) {
  if (!details) return null;
  try {
    const sections = details.querySelectorAll(':scope > section[data-pdf-page]');
    if (!sections.length) return null;
    const pages = new Array(pageCount);
    for (const section of sections) {
      const page = Number(section.dataset.pdfPage);
      if (!Number.isInteger(page) || page < 1 || page > pageCount || Object.hasOwn(pages, page - 1)) return null;
      pages[page - 1] = [...section.querySelectorAll(':scope > p[data-pdf-box]')].map(p=>{
        const block={box:JSON.parse(p.dataset.pdfBox),masks:JSON.parse(p.dataset.pdfMasks),size:Number(p.dataset.pdfSize),text:p.textContent};
        if (!validBlock(block)) throw Error();
        return block;
      });
    }
    for (let index = 0; index < pageCount; index++) if (pages[index] === undefined) return null;
    return pages;
  } catch { return null; }
}
