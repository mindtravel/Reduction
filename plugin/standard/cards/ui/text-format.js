// Edit the authored text nodes; the floating controls exist only in the editing frame.
export function bindTextFormat(frame, changed) {
  const bar = frame.createElement('div');
  bar.className = 'card-text-format';
  bar.setAttribute('role','toolbar');
  bar.setAttribute('aria-label','文字格式');
  bar.setAttribute('contenteditable','false');
  bar.hidden = true;
  const formats = [
    ['strong','bold','加粗'],
    ['em','italic','斜体'],
  ];
  function selection() {
    const value = frame.getSelection();
    return value?.rangeCount && !value.isCollapsed ? value : null;
  }
  function state(command) {
    return frame.queryCommandState(command);
  }
  const BLOCK = 'p,h1,h2,h3,h4,h5,h6,li,td,th,figcaption,blockquote,aside,dd,dt';
  function canonicalize(tag) {
    const source = tag === 'strong' ? 'b' : 'i';
    for (const old of [...frame.querySelectorAll(source)]) {
      const replacement = frame.createElement(tag);
      for (const attribute of old.attributes) replacement.setAttribute(attribute.name, attribute.value);
      replacement.append(...old.childNodes);
      old.replaceWith(replacement);
    }
  }
  function selectedTextNodes(range) {
    const walker = frame.createTreeWalker(frame.body, NodeFilter.SHOW_TEXT);
    const nodes = [];
    while (walker.nextNode()) {
      const node = walker.currentNode;
      if (!range.intersectsNode(node) || !node.parentElement ||
          node.parentElement.closest('pre,a,svg,math,iframe,object,form,button,select,textarea')) continue;
      nodes.push(node);
    }
    return nodes;
  }
  function allInside(range, selector) {
    const nodes = selectedTextNodes(range);
    return nodes.length > 0 && nodes.every(node => node.parentElement.closest(selector));
  }
  function blocksIn(range) {
    const blocks = [...frame.body.querySelectorAll(BLOCK)]
      .filter(block => !block.closest('pre,a,svg,math,iframe,object,form,button,select,textarea') && range.intersectsNode(block));
    return blocks.filter(block => !blocks.some(other => other !== block && block.contains(other)));
  }
  function wrap(tag, range) {
    const wrappers = [];
    for (const block of blocksIn(range)) {
      const part = frame.createRange();
      part.selectNodeContents(block);
      if (block.contains(range.startContainer)) part.setStart(range.startContainer, range.startOffset);
      if (block.contains(range.endContainer)) part.setEnd(range.endContainer, range.endOffset);
      if (part.collapsed) continue;
      const wrapper = frame.createElement(tag);
      wrapper.append(part.extractContents());
      part.insertNode(wrapper);
      wrappers.push(wrapper);
    }
    if (!wrappers.length) return;
    const selected = frame.getSelection();
    const next = frame.createRange();
    next.setStart(wrappers[0], 0);
    next.setEnd(wrappers.at(-1), wrappers.at(-1).childNodes.length);
    selected.removeAllRanges();
    selected.addRange(next);
  }
  function apply(tag, command) {
    const selected = selection();
    if (!selected) return;
    const predicate = tag === 'strong' ? 'strong,b' : 'em,i';
    const remove = allInside(selected.getRangeAt(0), predicate);
    if (remove) {
      frame.execCommand('styleWithCSS', false, false);
      frame.execCommand(command, false);
    } else {
      wrap(tag, selected.getRangeAt(0));
    }
    canonicalize(tag);
    changed();
    position();
  }
  for (const [tag, command, label] of formats) {
    const button = frame.createElement('button');
    button.type = 'button';
    button.textContent = tag === 'strong' ? 'B' : 'I';
    button.setAttribute('aria-label', label);
    button.title = label;
    button.contentEditable = 'false';
    button.onmousedown = event => event.preventDefault();
    button.onclick = () => apply(tag, command);
    bar.append(button);
  }
  frame.body.append(bar);
  function position() {
    const value = selection();
    bar.hidden = !value;
    if (!value) return;
    formats.forEach(([,command], index) =>
      bar.children[index].setAttribute('aria-pressed', String(state(command))));
    const rect = value.getRangeAt(0).getBoundingClientRect();
    bar.style.left = Math.max(4, Math.min(rect.left, frame.documentElement.clientWidth - bar.offsetWidth - 4)) + 'px';
    bar.style.top = (rect.top > bar.offsetHeight + 8 ? rect.top - bar.offsetHeight - 4 : Math.max(4, rect.bottom + 4)) + 'px';
  }
  frame.addEventListener('selectionchange', position);
  frame.addEventListener('scroll', position, {passive:true});
  frame.addEventListener('keydown', event => {
    if (!(event.ctrlKey || event.metaKey) || event.altKey || event.isComposing) return;
    const key = event.key.toLowerCase();
    if ((key === 'b' || key === 'i') && selection()) {
      event.preventDefault();
      const [, command] = formats[key === 'b' ? 0 : 1];
      apply(key === 'b' ? 'strong' : 'em', command);
    }
  });
}
