import handlers from './document-catalog.js';
import { readWorkspacePaper, readSourceFile, readSourcePdf, saveSourceFile } from './source-storage.js';

function documentView(info, readBytes, unavailable) {
  const matching = handlers.filter(handler => handler.formats.includes(info.format));
  const readers = matching.filter(handler => handler.mount)
    .sort((left, right) => (left.priority ?? 0) - (right.priority ?? 0));
  const editor = matching.find(handler => handler.edit && (!handler.needsWrite || info.revision) &&
    handler.available?.() !== false);
  return {
    info,
    open(target, preferred) {
      const available = readers.filter(reader => reader.available?.() !== false);
      const reader = available.find(reader => reader.id === preferred) ?? available[0];
      const mounted = reader?.mount(target, info, { readBytes, unavailable });
      // Only a cleanup function is kept: the Markdown reader returns its frame, and calling that
      // on the next switch threw and left the next card or file unopened.
      const dispose = typeof mounted === 'function' ? mounted : undefined;
      if (!reader) target.textContent = unavailable || '此设备没有可用的阅读器。';
      return {
        options: available.map(({ id, label }) => ({ id, label })),
        selected: reader?.id ?? '',
        fallbackLabel: preferred && preferred !== reader?.id ? reader?.label : undefined,
        dispose,
      };
    },
    edit: editor ? onSaved => editor.edit(info, { read: readSourceFile, save: saveSourceFile, onSaved }) : null,
  };
}

export function sourceDocument(info) {
  return documentView(info, signal => readSourcePdf(info, signal));
}

/** @param {import('./document-reference.js').PaperReference} reference */
export function workspacePaperDocument(reference) {
  return documentView({ name: reference.title, relative: reference.title, folder: null, format: 'pdf' },
    signal => readWorkspacePaper(reference, signal), '无法预览交付的 PDF，请核对任务授权和校验值。');
}
