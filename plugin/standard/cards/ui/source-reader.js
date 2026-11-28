import { mountHtml } from '../../components/html/index.js';

function mountSourceDocument(target, documentSource) {
  const block = document.createElement('pre');
  block.dataset.cardSource = documentSource.relative || documentSource.name;
  block.dataset.language = documentSource.language;
  block.setAttribute('contenteditable', 'false');
  block.textContent = documentSource.text;

  mountHtml(target, block.outerHTML, doc => {
    doc.scrollingElement.scrollTop = 0;
    doc.addEventListener('keydown', event => {
      if (!event.altKey || event.ctrlKey || event.metaKey || event.shiftKey) return;
      if (event.key !== 'ArrowUp' && event.key !== 'ArrowDown') return;
      event.preventDefault();
      doc.scrollingElement.scrollBy({ top: event.key === 'ArrowDown' ? 1 : -1, behavior: 'instant' });
    });
  }, '', {readCopy: () => ({kind:'file', source:documentSource.text})});
}

export default {
  id: 'source-text', label: '原文', formats: ['text', 'markdown'], priority: 0,
  mount: mountSourceDocument,
};
