import { callBridge } from '../core/bridge.js';
import { attachmentReferences } from '../../plugins/card/components.js';
import { openPdf } from '../core/pdf.js';
import { appendPdfVersion } from '../features/cards/multilingual-pdf/pdf-card-protocol.js';
import { releaseAttachment, stageOriginalAttachment } from '../features/cards/attachment-insertion.js';
import { forgetCardWrite, pendingCardWrite, runCardWrite } from '../features/cards/card-write.js';

const editions = [
  ['bilingual.pdf','中英逐段对照'], ['original.pdf','英文原件'], ['zh.pdf','中文译本']
];

const IMPORT_WRITE = 'paperhelper:import';
export const pendingPaperHelperImport = () => pendingCardWrite(IMPORT_WRITE);

function submitImport(input) {
  const result = runCardWrite(IMPORT_WRITE, input);
  if (result.status === 'unavailable') throw Error('个人库暂未就绪，论文卡尚未提交');
  if (result.status === 'pending') throw Error('导入结果待核对，请重试上次导入');
  if (result.status === 'scope_changed') throw Error('个人库已变化，请返回原来的库核对导入结果');
  forgetCardWrite(IMPORT_WRITE, result.request);
  if (result.status === 'created') return {id:result.cardId, name:result.path || result.request.path};
  if (result.status === 'path_conflict') throw Error('已存在同名卡片：' + (result.request?.path || input?.path));
  throw Error('未能新建论文卡，请检查可用空间');
}

function releaseSettledAttachments(ids) {
  const outstanding = new Set(attachmentReferences(pendingPaperHelperImport()?.content));
  for (const id of ids) {
    if (!outstanding.has(id)) releaseAttachment(id);
  }
}

export function retryPaperHelperImport() {
  const source = pendingPaperHelperImport()?.content || '';
  const ids = attachmentReferences(source);
  try { return submitImport(); }
  finally { releaseSettledAttachments(ids); }
}

export async function importPaperHelper(files) {
  if (pendingPaperHelperImport()) return retryPaperHelperImport();
  const rootFiles = new Map();
  for (const file of files) {
    const path = file.webkitRelativePath.split('/');
    if (path.length === 2) rootFiles.set(path[1],file);
  }
  if (!rootFiles.has('meta.json') || !rootFiles.has('original.pdf'))
    throw Error('请选择含 meta.json 和 original.pdf 的单篇论文目录');
  const meta = JSON.parse(await rootFiles.get('meta.json').text());
  const rawTitle = [meta.title_en,meta.title_zh,meta.id].find(value=>typeof value==='string' && value.trim());
  if (!rawTitle) throw Error('meta.json 缺少论文标题或编号');
  const title = rawTitle.trim().replace(/[\\/\x00-\x1f]/g,' ').trim();
  const name = '论文精读/' + title.slice(0,55).trim();
  if (callBridge('readCard',name)) throw Error('已存在同名卡片：'+name);
  const notes = rootFiles.has('notes.md') ? await rootFiles.get('notes.md').text() : '';
  const doc = document.implementation.createHTMLDocument('');
  const group = doc.createElement('section');
  group.dataset.pdfGroup = crypto.randomUUID();
  doc.body.append(group);
  if (notes.trim()) {
    const heading=doc.createElement('h3');heading.textContent='阅读笔记';
    const pre=doc.createElement('pre');pre.textContent=notes;
    doc.body.append(heading,pre);
  }
  if (doc.documentElement.outerHTML.length>58000) throw Error('阅读笔记超过单张卡片容量');
  const pending=[];
  for (const [filename,label] of editions) {
    const file=rootFiles.get(filename);
    if (!file) continue;
    if (file.size>20*1024*1024) throw Error(filename+' 超过 20 MB 附件上限');
    const bytes = await file.arrayBuffer();
    const pdf = await openPdf(bytes.slice(0));
    await pdf.destroy();
    pending.push({bytes,label,filename});
  }
  const staged = [];
  try {
    for (const {bytes,label,filename} of pending) {
      const id = stageOriginalAttachment(filename, 'application/pdf', bytes);
      staged.push(id);
      appendPdfVersion(group, 'media:' + id, label, title);
    }
    const source='<!doctype html>\n'+doc.documentElement.outerHTML;
    return submitImport({action:'create', path:name, content:source, rejectExistingPath:true});
  } finally {
    releaseSettledAttachments(staged);
  }
}
