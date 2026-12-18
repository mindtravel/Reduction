import { formatChatLinks } from './external-links.js';
import { layoutTextTables } from '../../plugins/card/text-tables.js';
import { decorateReferences, renderPlainText } from './references.js';

/**
 * The one generic text renderer shared by chat, workspace, report dialogs and settings.
 * Markdown and external links live here; card references arrive through the registered
 * reference renderer and never through a UI import of CARD internals.
 */
export function renderText(element, text, options = {}) {
  if (!element) return;
  const value = String(text ?? '');
  if (options.markdown) {
    const markdown = window.ReductionMarkdown;
    if (markdown) {
      element.innerHTML = markdown.render(value, options.markdownOptions ?? { breaks: options.breaks === true });
    } else {
      element.textContent = value;
    }
    formatChatLinks(element);
    layoutTextTables(element);
  } else {
    element.replaceChildren();
    renderPlainText(element, value, options);
  }
  decorateReferences(element, options);
}
