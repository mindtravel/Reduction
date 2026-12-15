// PDF pages are read from the stored original by pdf.js, the same on a phone and on a computer.

const VENDOR = new URL('../../vendor/pdfjs/', import.meta.url).href;
let library = null;

async function pdfjs() {
  if (!library) {
    library = await import(VENDOR + 'pdf.min.mjs');
    library.GlobalWorkerOptions.workerSrc = VENDOR + 'pdf.worker.min.mjs';
  }
  return library;
}

export async function openPdf(data) {
  const { getDocument } = await pdfjs();
  return getDocument({ data, isEvalSupported: false, cMapUrl: VENDOR + 'cmaps/', cMapPacked: true, standardFontDataUrl: VENDOR + 'standard_fonts/' }).promise;
}

export async function drawTextLayer(page, viewport, container) {
  const { TextLayer } = await pdfjs();
  await new TextLayer({ textContentSource: page.streamTextContent(), container, viewport }).render();
}
