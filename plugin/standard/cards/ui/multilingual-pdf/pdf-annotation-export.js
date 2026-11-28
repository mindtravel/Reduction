import { pageNotes } from './pdf-card-protocol.js';

export async function writeAnnotatedPdf(original, group, reference) {
  const { PDFDocument, PDFHexString } = await import('../../../../vendor/pdf-lib/pdf-lib.esm.min.js');
  const output = await PDFDocument.load(original, { updateMetadata: false });
  const pages = output.getPages();
  const clean = group.cloneNode(true);
  clean.querySelectorAll('card-private,[data-card-privacy]').forEach(el => el.remove());
  const counts = new Map();
  for (const note of pageNotes(clean, reference)) {
    const anchor = note.querySelector('a[data-attachment]');
    const page = pages[Number(anchor.dataset.page) - 1];
    const content = [note.querySelector('q')?.textContent, note.querySelector('p')?.textContent]
      .filter(text => text?.trim()).join('\n\n');
    if (!page || !content) continue;
    const { x, y, width, height } = page.getCropBox();
    const index = counts.get(page) || 0;
    const top = y + height - 12 - (index * 24) % Math.max(24, height - 32);
    const left = x + Math.max(0, width - 32);
    const annotation = output.context.obj({
      Type: 'Annot', Subtype: 'Text', Rect: [left, top - 18, left + 18, top],
      Name: 'Comment', Contents: PDFHexString.fromText(content), P: page.ref,
      NM: PDFHexString.fromText(note.dataset.pdfNote), F: 4
    });
    page.node.addAnnot(output.context.register(annotation));
    counts.set(page, index + 1);
  }
  if (!counts.size) throw Error('当前版本还没有可写入 PDF 的摘录或批注');
  return output.save();
}
