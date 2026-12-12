import { openPdf, drawTextLayer } from '../../../core/pdf.js';
import { cardMediaPath } from '../../../core/card-media.js';

export function bindPdfPageReader(dialog, report, showNotes) {
  const get = selector => dialog.querySelector(selector);
  const picker = get('nav select'), viewport = get('.card-pdf-viewport');
  const number = get('input[type=number]');
  const prev = get('[data-prev]'), next = get('[data-next]'), addNote = get('[data-note]');
  let pdf, loading = 0, drawing = 0, activeRef, page = 1, ready = false;
  const bookmarks = new Map();
  function controls() {
    const have = Boolean(pdf);
    number.disabled = !have;
    prev.disabled = !have || page <= 1;
    next.disabled = !have || page >= pdf.numPages;
    addNote.disabled = !ready;
    get('[data-copy]').disabled = !ready;
    number.value = have ? String(page) : '';
    number.max = String(pdf?.numPages || 1);
    get('[data-total]').textContent = have ? '共 ' + pdf.numPages + ' 页' : '';
  }
  async function draw(requested) {
    if (!pdf) return;
    const turn = ++drawing;
    page = Math.max(1, Math.min(pdf.numPages, Math.round(requested) || 1));
    bookmarks.set(activeRef, page);
    ready = false;
    controls();
    showNotes(activeRef, page);
    viewport.replaceChildren();
    get('[data-embedded]').replaceChildren();
    report('正在载入第 ' + page + ' 页…');
    try {
      const sheet = await pdf.getPage(page);
      if (turn !== drawing) return;
      const natural = sheet.getViewport({ scale: 1 });
      const scale = Math.min(2, Math.max(180, viewport.clientWidth - 16) / natural.width);
      const view = sheet.getViewport({ scale });
      const surface = document.createElement('div');
      surface.className = 'card-pdf-sheet';
      surface.style.width = view.width + 'px';
      surface.style.height = view.height + 'px';
      surface.style.setProperty('--scale-factor', scale);
      const canvas = document.createElement('canvas');
      const density = Math.min(devicePixelRatio || 1, 2);
      canvas.width = Math.ceil(view.width * density);
      canvas.height = Math.ceil(view.height * density);
      const layer = document.createElement('div');
      layer.className = 'card-pdf-text';
      surface.append(canvas, layer);
      viewport.replaceChildren(surface);
      await Promise.all([
        sheet.render({ canvasContext: canvas.getContext('2d'), viewport: view, transform: [density,0,0,density,0,0] }).promise,
        drawTextLayer(sheet, view, layer)
      ]);
      const annotations = await sheet.getAnnotations();
      if (turn !== drawing) return;
      for (const item of annotations) {
        if (item.subtype !== 'Text' || !item.contentsObj?.str) continue;
        const quote = document.createElement('blockquote');
        quote.textContent = item.contentsObj.str;
        get('[data-embedded]').append(quote);
      }
      ready = true;
      controls();
      report('');
    } catch (error) { if (turn === drawing) report('页面读取失败：' + error.message); }
  }
  async function select(reference, exactPage) {
    const path = cardMediaPath('a_' + reference, 'pdf');
    if (!path) return;
    const relative = pdf ? (page - 0.5) / pdf.numPages : 0;
    const turn = ++loading;
    ++drawing;
    const previous = pdf;
    pdf = null;
    ready = false;
    activeRef = picker.value = reference;
    page = 1;
    controls();
    viewport.replaceChildren();
    get('[data-notes]').replaceChildren();
    get('[data-embedded]').replaceChildren();
    report('正在打开 PDF…');
    try {
      await previous?.destroy();
      const response = await fetch(path);
      if (!response.ok) throw Error('这台设备缺少对应附件');
      if (turn !== loading) return;
      const opened = await openPdf(await response.arrayBuffer());
      if (turn !== loading) { await opened.destroy(); return; }
      pdf = opened;
      await draw(exactPage || bookmarks.get(reference) || Math.ceil(relative * pdf.numPages));
    } catch (error) { if (turn === loading) report('无法打开 PDF：' + error.message); }
  }
  picker.onchange = () => select(picker.value);
  number.onchange = () => draw(Number(number.value));
  prev.onclick = () => draw(page - 1);
  next.onclick = () => draw(page + 1);
  controls();
  return {
    select,
    get reference() { return activeRef; },
    get page() { return page; },
    get ready() { return ready; },
    getData() { return pdf.getData(); },
    close() {
      ++loading;
      ++drawing;
      void pdf?.destroy();
    }
  };
}
