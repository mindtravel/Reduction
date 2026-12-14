import {validateHtml} from '../../../plugins/card/privacy.js';
import {capabilitySelector, privacyContainerSelector, privacyWholeUnits} from '../../../plugins/card/component-capabilities.js';

const container = privacyContainerSelector;
const components = capabilitySelector('privacy');
const marker = 'data-card-privacy-control-target';

/** Bind author-owned elements to preview targets without persisting UI handles. */
export function preparePrivacyControls(source, preview) {
  const originals = [...source.body.querySelectorAll(components)];
  preview.querySelectorAll('[' + marker + ']').forEach(el => el.removeAttribute(marker));
  preview.body.querySelectorAll(components).forEach((el, index) => el.setAttribute(marker, String(index)));
  return originals;
}

/** One component or privacy group per action; wrapping never moves content across parents. */
export function bindPrivacyControls(frame, originals, changed) {
  const control = frame.createElement('button');
  control.type = 'button';
  control.className = 'card-privacy-control';
  control.hidden = true;
  control.setAttribute('data-card-copy', '');
  frame.body.append(control);
  let selected;

  function targetAt(node) {
    let target = node?.closest?.('[' + marker + ']');
    if (!target) return null;
    // A complete table/figure is the unit; descendants stay within its authored boundary.
    const block = target.closest(privacyWholeUnits);
    if (block?.hasAttribute(marker) && !target.matches(container) && !target.closest(container)) target = block;
    const privateParent = target.closest(container);
    if (privateParent?.hasAttribute(marker)) target = privateParent;
    return target;
  }
  function select(node) {
    const target = targetAt(node);
    const original = target && originals[Number(target.getAttribute(marker))];
    if (!target || !original || !original.isConnected) { selected = null; control.hidden = true; return; }
    selected = {target, original};
    control.textContent = original.matches(container) ? '解除这组私密' : '设为私密';
    control.setAttribute('aria-label', control.textContent);
    control.title = original.matches(container) ? '只解除选中的这一层；内部私密组继续生效' : '将整个组件设为私密';
    control.hidden = false;
    position();
  }
  function position() {
    if (!selected?.target.isConnected) { control.hidden = true; return; }
    const rect = selected.target.getBoundingClientRect();
    const style = frame.defaultView.getComputedStyle(selected.target);
    const rtl = style.direction === 'rtl';
    const gap = 6;
    const width = control.offsetWidth, height = control.offsetHeight;
    const maxLeft = frame.documentElement.clientWidth - width - 4;
    const maxTop = frame.documentElement.clientHeight - height - 4;
    const outside = rtl ? rect.left - width - gap : rect.right + gap;
    const reserved = parseFloat(rtl ? style.paddingLeft : style.paddingRight) || 0;
    let left = outside, top = rect.top;
    // Prefer the outside margin. If the viewport has no room, use the right edge's
    // reserved padding; never fall back to the left edge over the text.
    if (outside < 4 || outside > maxLeft) {
      if (reserved >= width + 8) left = rtl ? rect.left + (reserved - width) / 2 : rect.right - reserved + (reserved - width) / 2;
      else {
        left = rect.left;
        top = rect.top - height - 4;
        if (top < 4) top = rect.bottom + 4;
      }
    }
    control.style.left = Math.max(4, Math.min(left, maxLeft)) + 'px';
    control.style.top = Math.max(4, Math.min(top, maxTop)) + 'px';
  }
  control.addEventListener('pointerdown', event => { event.preventDefault(); event.stopPropagation(); });
  control.addEventListener('mousedown', event => { event.preventDefault(); event.stopPropagation(); });
  control.addEventListener('click', event => {
    event.preventDefault(); event.stopPropagation();
    if (!selected) return;
    const {target, original} = selected;
    const remove = original.matches(container);
    const sourceDoc = original.ownerDocument;
    // Validate a clone before touching either author state or the mounted preview.
    const candidate = sourceDoc.cloneNode(true);
    const path = [];
    for (let node = original; node !== sourceDoc.body; node = node.parentElement) {
      if (!node?.parentElement) return;
      path.unshift([...node.parentElement.children].indexOf(node));
    }
    let candidateTarget = candidate.body;
    for (const index of path) candidateTarget = candidateTarget.children[index];
    function toggle(element) {
      if (remove) element.replaceWith(...element.childNodes);
      else { const wrapper = element.ownerDocument.createElement('card-private'); element.before(wrapper); wrapper.append(element); }
    }
    toggle(candidateTarget);
    try { validateHtml('<!doctype html>\n' + candidate.documentElement.outerHTML); }
    catch (error) { control.title = error.message || '无法确认隐私边界'; return; }
    if (remove) {
      toggle(original); toggle(target);
    } else {
      toggle(original); toggle(target);
      const index = originals.push(original.parentElement) - 1;
      target.parentElement.setAttribute(marker, String(index));
    }
    selected = null; control.hidden = true;
    changed();
  });
  frame.addEventListener('click', event => { if (event.target !== control) select(event.target); });
  frame.addEventListener('focusin', event => { if (event.target !== control) select(event.target); });
  frame.addEventListener('scroll', position, {passive:true, capture:true});
  frame.defaultView.addEventListener('resize', position);
  frame.addEventListener('keydown', event => { if (event.key === 'Escape') { selected = null; control.hidden = true; } });
  for (const name of ['copy', 'cut']) frame.addEventListener(name, event => {
    const selection = frame.getSelection();
    if (!selection?.rangeCount || selection.isCollapsed) return;
    const range = selection.getRangeAt(0);
    if (![...frame.querySelectorAll(container)].some(element => range.intersectsNode(element))) return;
    event.preventDefault();
    window.alert('选区包含私密内容；请使用公开复制，或先解除对应隐私标注。');
  });
}
