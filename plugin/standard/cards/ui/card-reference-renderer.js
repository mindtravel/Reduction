import { appendCardLinkText, formatCardLinks } from './card-link-text.js';

/** The single card-reference owner. UI text rendering calls this through registerReferenceRenderer. */
export function createCardReferenceRenderer() {
  return {
    renderPlainText(element, text, { formatText } = {}) {
      appendCardLinkText(element, text, typeof formatText === 'function' ? formatText : value => value);
    },
    decorate(element) {
      formatCardLinks(element);
    }
  };
}
