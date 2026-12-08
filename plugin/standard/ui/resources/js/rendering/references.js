/**
 * The UI owns generic text and Markdown. A reference owner (CARD) contributes only
 * reference-specific rendering through this small, statically assembled interface.
 *
 * No manifest, URL or dynamic import participates: the application entry point registers
 * the concrete renderer once, and every renderText caller gets the same behavior.
 */
const renderers = [];

export function registerReferenceRenderer(renderer) {
  if (!renderer || typeof renderer !== 'object') throw TypeError('reference renderer must be an object');
  if (!renderers.includes(renderer)) renderers.push(renderer);
}

/** Render plain text through the first reference owner that can preserve it verbatim. */
export function renderPlainText(element, text, options) {
  for (const renderer of renderers) {
    if (typeof renderer.renderPlainText !== 'function') continue;
    renderer.renderPlainText(element, text, options);
    return;
  }
  element.textContent = text;
}

/** Let every reference owner decorate references in already-rendered text or Markdown. */
export function decorateReferences(element, options) {
  for (const renderer of renderers) {
    if (typeof renderer.decorate === 'function') renderer.decorate(element, options);
  }
}
