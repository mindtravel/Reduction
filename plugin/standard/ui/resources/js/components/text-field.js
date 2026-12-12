/** Static fields in index.html and these native controls share css/text-field.css. */
/** @param {{ multiline?: boolean, label?: string } & Record<string, any>} [options] */
export function createTextField({ multiline = false, label, ...properties } = {}) {
  const field = document.createElement(multiline ? 'textarea' : 'input');
  Object.assign(field, properties);
  if (label) field.setAttribute('aria-label', label);
  return field;
}

/** Resize an expanding field after typing, restoring a draft, or changing pane width. */
export function fitTextArea(field, limit) {
  if (!field.clientWidth) return;
  field.style.height = 'auto';
  const height = field.scrollHeight + field.offsetHeight - field.clientHeight;
  field.style.height = Math.min(height, limit) + 'px';
  field.style.overflowY = height > limit ? 'auto' : 'hidden';
}
