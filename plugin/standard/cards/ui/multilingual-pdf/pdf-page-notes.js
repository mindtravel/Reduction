import { appendPageNote, pageNotes, findPageNote } from './pdf-card-protocol.js';

export function bindPdfPageNotes(dialog, reader, getGroup, update, report) {
  const get = selector => dialog.querySelector(selector);
  const viewport = get('.card-pdf-viewport'), addNote = get('[data-note]'), picker = get('nav select');
  const save = Boolean(update);
  addNote.hidden = !save;
  function listNotes(activeRef = reader.reference, page = reader.page) {
    const box = get('[data-notes]');
    box.replaceChildren();
    for (const note of pageNotes(getGroup(), activeRef, page)) {
      const row = document.createElement('div');
      const excerpt = note.querySelector('q')?.textContent;
      if (excerpt) {
        const quote = document.createElement('blockquote');
        quote.textContent = excerpt;
        row.append(quote);
      }
      const field = document.createElement('textarea');
      field.setAttribute('aria-label', '本页批注');
      field.placeholder = '写译文或批注…';
      field.value = note.querySelector('p')?.textContent || '';
      field.readOnly = !save || !!note.querySelector('p > *');
      field.oninput = () => {
        try {
          update(copy => {
            const item = findPageNote(copy, note.dataset.pdfNote);
            item.querySelector('p').textContent = field.value;
          });
        } catch (error) { report(error.message); }
      };
      row.append(field);
      if (save) {
        const remove = document.createElement('button');
        remove.type = 'button';
        remove.textContent = '删除此条';
        remove.onclick = () => {
          try {
            update(copy => findPageNote(copy, note.dataset.pdfNote).remove());
            listNotes();
          } catch (error) { report(error.message); }
        };
        row.append(remove);
      }
      box.append(row);
    }
  }
  let selected = '';
  const rememberSelection = () => {
    const selection = document.getSelection();
    if (selection?.rangeCount && viewport.contains(selection.anchorNode) && viewport.contains(selection.focusNode))
      selected = selection.toString().trim();
    else selected = '';
  };
  addNote.onpointerdown = event => { rememberSelection(); event.preventDefault(); };
  addNote.onclick = () => {
    if (!save || !reader.ready) return;
    const page = reader.page, activeRef = reader.reference;
    const excerpt = selected;
    selected = '';
    const label = picker.selectedOptions[0].textContent + ' · PDF 第 ' + page + ' 页';
    try {
      update(copy => appendPageNote(copy, activeRef, page, label, excerpt));
      listNotes();
      get('[data-notes]').lastElementChild.querySelector('textarea').focus();
    } catch (error) { report(error.message); }
  };
  return listNotes;
}
