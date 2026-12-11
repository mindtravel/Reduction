import { versions } from './pdf-card-protocol.js';
import { releaseAttachment } from '../attachment-insertion.js';
import { bindPdfPageReader } from './pdf-page-reader.js';
import { bindPdfPageNotes } from './pdf-page-notes.js';
import { bindPdfVersions, savePdfAttachment } from './pdf-versions.js';
import { writeAnnotatedPdf } from './pdf-annotation-export.js';

/** The dialog edits a copy of the authored section. Host chrome is never serialized. */
export function openMultilingualPdfDialog(initial, initialRef, initialPage, save, attachments = []) {
  let group = initial.cloneNode(true);
  const dialog = document.createElement('dialog');
  dialog.className = 'card-pdf-dialog';
  dialog.setAttribute('aria-label', '多语言 PDF');
  dialog.innerHTML = `
    <header><strong>多语言 PDF</strong><button type="button" data-close>关闭</button></header>
    <form data-import>
      <label>版本名称<input name="label" list="card-pdf-labels" value="原文" maxlength="60" required></label>
      <datalist id="card-pdf-labels"><option>原文</option><option>中文</option><option>中英对照</option></datalist>
      <label hidden>卡内 PDF<select name="existing"><option value="">选择已有附件</option></select></label>
      <label>PDF 文件<input type="file" name="pdf" accept=".pdf,application/pdf" required></label>
      <button>添加版本</button>
    </form>
    <nav aria-label="PDF 阅读"><select aria-label="阅读版本"></select>
      <button type="button" data-prev aria-label="上一页">上一页</button>
      <label>第 <input type="number" min="1" step="1" aria-label="PDF 页码"> 页</label>
      <span data-total></span><button type="button" data-next aria-label="下一页">下一页</button></nav>
    <div role="status" data-status></div>
    <div class="card-pdf-layout"><div class="card-pdf-viewport"></div>
      <aside><h3>本页摘录与批注</h3><div data-notes></div>
      <button type="button" data-note>添加摘录或批注</button>
      <button type="button" data-copy>保存批注版 PDF</button><div data-embedded></div></aside></div>`;
  const get = selector => dialog.querySelector(selector);
  const picker = get('nav select');
  const report = message => { get('[data-status]').textContent = message; };
  const getGroup = () => group;
  const update = save && (change => {
    const updated = group.cloneNode(true);
    change(updated);
    save(updated);
    group = updated;
  });
  const reader = bindPdfPageReader(dialog, report, (reference, page) => showNotes(reference, page));
  const showNotes = bindPdfPageNotes(dialog, reader, getGroup, update, report);
  const addVersion = bindPdfVersions(dialog, attachments, reader, getGroup, update, report);
  get('[data-copy]').hidden = !save;
  get('[data-copy]').onclick = async () => {
    if (!save || !reader.ready || dialog.inert) return;
    dialog.inert = true;
    report('正在写入 PDF 批注…');
    try {
      const targetPage = reader.page;
      const bytes = await writeAnnotatedPdf(await reader.getData(), group, reader.reference);
      if (!dialog.open) return;
      const base = picker.selectedOptions[0].textContent + '（批注版）';
      const labels = new Set(versions(group).map(link => link.textContent));
      let label = base;
      for (let i = 2; labels.has(label); i++) label = base + ' ' + i;
      const reference = savePdfAttachment(bytes, '批注版.pdf');
      try { addVersion(reference, label); }
      catch (error) {
        releaseAttachment(reference.slice('media:'.length));
        throw error;
      }
      await reader.select(reference, targetPage);
    } catch (error) { report(error.message); }
    finally { dialog.inert = false; }
  };
  get('[data-close]').onclick = () => dialog.close();
  dialog.onclose = () => {
    reader.close();
    dialog.remove();
  };
  document.body.append(dialog);
  dialog.showModal();
  if (picker.length) {
    const found = versions(group).some(link => link.dataset.asset?.slice(2) === initialRef);
    void reader.select(found ? initialRef : picker.value, initialPage);
  }
}
