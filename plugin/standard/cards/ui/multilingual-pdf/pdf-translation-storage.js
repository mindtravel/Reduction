import { releaseAttachment, stageOriginalAttachment } from '../attachment-insertion.js';
import { cardMediaPath } from '../../../core/card-media.js';

// Keep large page maps in ordinary CARD attachments, so the card body stays editable.
export function storeTranslationParts(doc, reference, pages) {
  const details = doc.createElement('details');
  details.dataset.pdfTranslation = reference;
  const summary = doc.createElement('summary');
  summary.textContent = '中文译文';
  details.append(summary);
  let start = 0, part = [], bytes = 0;
  const encoder = new TextEncoder();
  const staged = [];
  function flush() {
    const raw = encoder.encode(JSON.stringify({version:1,reference,start,pages:part}));
    const label = '中文译文 · 第 ' + (start + 1) + '–' + (start + part.length) + ' 页';
    const id = stageOriginalAttachment(label + '.json', 'application/json', raw);
    staged.push(id);
    const link = doc.createElement('a');
    link.dataset.attachment = 'media:' + id;
    link.textContent = label;
    details.append(link);
    start += part.length; part = []; bytes = 0;
  }
  try {
    for (const page of pages) {
      const length = encoder.encode(JSON.stringify(page)).length;
      if (part.length && bytes + length > 1024*1024) flush();
      part.push(page); bytes += length;
    }
    if (part.length) flush();
  } catch (error) {
    staged.forEach(releaseAttachment);
    throw error;
  }
  return details;
}

export async function loadTranslationParts(links, reference, count) {
  const pages = [];
  for (const link of links) {
    const path = cardMediaPath(link.dataset.attachment, 'json');
    if (!path) throw Error('译文附件引用无效');
    const response = await fetch(path);
    if (!response.ok) throw Error('这台设备缺少译文附件');
    const part = await response.json();
    if (part.version!==1 || part.reference!==reference || part.start!==pages.length ||
        !Array.isArray(part.pages) || !part.pages.every(page=>Array.isArray(page) && page.every(validBlock)))
      throw Error('译文附件与原页不匹配');
    pages.push(...part.pages);
  }
  if (pages.length!==count) throw Error('译文页数与原件不匹配');
  return pages;
}

function validBlock(block) {
  const rect = r => Array.isArray(r) && r.length===4 && r.every(n=>Number.isFinite(n)&&Math.abs(n)<3) && r[2]>0 && r[3]>0;
  return block && typeof block.text==='string' && rect(block.box) && Array.isArray(block.masks) &&
    block.masks.every(rect) && Number.isFinite(block.size) && block.size>0 && block.size<1;
}
