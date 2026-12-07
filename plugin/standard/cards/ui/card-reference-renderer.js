import { state } from '../../core/state.js';
import { appendCardLinkText, formatCardLinks } from './card-link-text.js';

/** The single card-reference owner. UI text rendering calls this through registerReferenceRenderer. */
export function createCardReferenceRenderer() {
  const titleFor = (id) => state.cards.find(card => card.id === id || card.name === id)?.name || '卡片';
  return {
    renderPlainText(element, text, { formatText } = {}) {
      appendCardLinkText(element, text, typeof formatText === 'function' ? formatText : value => value);
    },
    decorate(element) {
      formatCardLinks(element, titleFor);
    }
  };
}
