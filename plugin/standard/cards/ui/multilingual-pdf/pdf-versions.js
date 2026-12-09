import { openPdf } from '../../../core/pdf.js';
import { cardMediaPath } from '../../../core/card-media.js';
import { releaseAttachment, stageOriginalAttachment } from '../attachment-insertion.js';
import { versions, appendPdfVersion } from './pdf-card-protocol.js';

export function savePdfAttachment(bytes, name) {
  if (bytes.byteLength > 20 * 1024 * 1024) throw Error('PDF 附件上限为 20 MB');
  return 'media:' + stageOriginalAttachment(name, 'application/pdf', bytes);
}

export function bindPdfVersions(dialog, attachments, reader, getGroup, update, report) {
  const form = dialog.querySelector('form'), picker = dialog.querySelector('nav select');
  const save = Boolean(update);
  form.hidden = !save;
  const existing = form.elements.existing;
  for (const { reference, label } of attachments) {
    if (cardMediaPath('a_' + reference, 'pdf') && ![...existing.options].some(option => option.value === reference))
      existing.add(new Option(label, reference));
  }
  existing.parentElement.hidden = existing.length < 2;
  existing.onchange = () => {
    form.elements.pdf.required = !existing.value;
    if (existing.value) form.elements.pdf.value = '';
  };
  form.elements.pdf.onchange = () => { existing.value = ''; form.elements.pdf.required = true; };
  function listVersions() {
    dialog.querySelector('header strong').textContent = getGroup().querySelector(':scope > h3')?.textContent || '多语言 PDF';
    picker.replaceChildren(...versions(getGroup()).map(link => new Option(link.textContent, link.dataset.asset?.slice(2))));
    picker.disabled = !picker.length;
    if (reader.reference) picker.value = reader.reference;
  }
  function addVersion(reference, label, title) {
    update(copy => appendPdfVersion(copy, reference, label, title));
    listVersions();
    return reference;
  }
  form.onsubmit = async event => {
    event.preventDefault();
    if (!save || form.inert) return;
    const file = form.elements.pdf.files[0];
    const label = form.elements.label.value.trim();
    if ((!file && !existing.value) || !label) { report('请选择 PDF 并填写版本名称'); return; }
    if (versions(getGroup()).some(link => link.textContent === label)) { report('请为这个版本使用不同的名称'); return; }
    if (file?.size > 20 * 1024 * 1024) { report('PDF 附件上限为 20 MB'); return; }
    if (existing.value && versions(getGroup()).some(link => link.dataset.asset?.slice(2) === existing.value)) {
      report('组件已包含这个附件'); return;
    }
    form.inert = true;
    report('正在检查 PDF…');
    try {
      let reference = existing.value;
      if (!reference) {
        const bytes = await file.arrayBuffer();
        const checked = await openPdf(bytes.slice(0));
        await checked.destroy();
        if (!dialog.open) return;
        reference = savePdfAttachment(bytes, file.name);
      }
      const title = (file?.name || existing.selectedOptions[0].textContent).replace(/\.pdf$/i, '');
      try { addVersion(reference, label, title); }
      catch (error) {
        if (file) releaseAttachment(reference.slice('media:'.length));
        throw error;
      }
      form.elements.pdf.value = '';
      existing.value = '';
      form.elements.pdf.required = true;
      form.elements.label.value = '';
      await reader.select(reference);
    } catch (error) { report(error.message); }
    finally { form.inert = false; }
  };
  listVersions();
  return addVersion;
}
