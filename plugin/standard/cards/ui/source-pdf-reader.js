import { openPdf } from '../../core/pdf.js';

function mountSourcePdf(target, name, loadBytes, unavailable = '无法打开 PDF。请在文件管理器中查看。') {
  const controller = new AbortController();
  const panel = document.createElement('div');
  panel.className = 'source-pdf';
  const actions = document.createElement('div');
  actions.className = 'source-actions';
  const status = document.createElement('span');
  status.setAttribute('role', 'status');
  status.textContent = '正在打开 PDF…';
  const previous = document.createElement('button');
  previous.type = 'button';
  previous.textContent = '上一页';
  const next = document.createElement('button');
  next.type = 'button';
  next.textContent = '下一页';
  previous.disabled = next.disabled = true;
  actions.append(previous, status, next);
  const canvas = document.createElement('canvas');
  canvas.setAttribute('aria-label', name);
  panel.append(actions, canvas);
  target.replaceChildren(panel);

  let pdf;
  let pageNumber = 1;
  async function draw(number) {
    previous.disabled = next.disabled = true;
    try {
      const page = await pdf.getPage(number);
      if (controller.signal.aborted) return;
      const natural = page.getViewport({ scale: 1 });
      const viewport = page.getViewport({ scale: Math.min(2, 1800 / Math.max(natural.width, natural.height)) });
      canvas.width = Math.ceil(viewport.width);
      canvas.height = Math.ceil(viewport.height);
      await page.render({ canvasContext: canvas.getContext('2d'), viewport }).promise;
      page.cleanup();
      pageNumber = number;
      status.textContent = '第 ' + number + ' / ' + pdf.numPages + ' 页';
      panel.scrollTop = 0;
    } catch (_) {
      if (!controller.signal.aborted) status.textContent = '这一页无法显示。';
    }
    if (!controller.signal.aborted) {
      previous.disabled = pageNumber <= 1;
      next.disabled = pageNumber >= pdf.numPages;
    }
  }
  previous.onclick = () => draw(pageNumber - 1);
  next.onclick = () => draw(pageNumber + 1);
  (async () => {
    try {
      pdf = await openPdf(await loadBytes(controller.signal));
      if (controller.signal.aborted) await pdf.destroy();
      else await draw(1);
    } catch (_) {
      if (!controller.signal.aborted) status.textContent = unavailable;
    }
  })();
  return () => {
    controller.abort();
    if (pdf) pdf.destroy().catch(() => {});
  };
}

export default {
  id: 'source-pdf', label: 'PDF', formats: ['pdf'], priority: 0,
  mount: (target, source, { readBytes, unavailable }) => mountSourcePdf(target, source.name, readBytes, unavailable),
};
