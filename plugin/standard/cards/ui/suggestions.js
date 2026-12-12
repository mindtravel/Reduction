import { callBridge } from '../../core/bridge.js';
import { decodeCardSuggestions } from '../../core/host-payload.js';

function selectedPassage(doc) {
  const selection = doc.getSelection();
  if (!selection?.rangeCount || selection.isCollapsed) return null;
  const range = selection.getRangeAt(0);
  if (!doc.body.contains(range.commonAncestorContainer)) return null;
  const quote = range.toString();
  if (!quote.trim()) return null;
  const prefix = doc.createRange();
  prefix.selectNodeContents(doc.body);
  prefix.setEnd(range.startContainer, range.startOffset);
  const start = prefix.toString().length;
  const end = start + quote.length;
  const text = doc.body.textContent;
  return { quote, before: text.slice(Math.max(0, start - 64), start), after: text.slice(end, end + 64) };
}

// A unique quotation survives nearby edits. Repeated passages need matching context.
export function passageStart(text, { quote, before, after }) {
  const first = text.indexOf(quote);
  if (!quote || first < 0) return -1;
  if (text.indexOf(quote, first + 1) < 0) return first;
  let found = -1;
  for (let i = first; i >= 0; i = text.indexOf(quote, i + 1)) {
    if (!text.slice(0, i).endsWith(before) || !text.startsWith(after, i + quote.length)) continue;
    if (found >= 0) return -1;
    found = i;
  }
  return found;
}

function passageRanges(doc, items) {
  const text = doc.body.textContent;
  const walker = doc.createTreeWalker(doc.body, NodeFilter.SHOW_TEXT);
  const nodes = [];
  let offset = 0;
  while (walker.nextNode()) {
    const node = walker.currentNode;
    if (node.length) nodes.push({ node, start: offset, end: offset + node.length });
    offset += node.length;
  }
  const ranges = new Map();
  for (const item of items) {
    const start = passageStart(text, item);
    if (start < 0) continue;
    const end = start + item.quote.length;
    const a = nodes.find(part => part.end > start);
    const b = nodes.find(part => part.end >= end);
    if (!a || !b) continue;
    const range = doc.createRange();
    range.setStart(a.node, start - a.start);
    range.setEnd(b.node, end - b.start);
    ranges.set(item.id, range);
  }
  return ranges;
}

export function bindSuggestions(doc, name, button) {
  const win = doc.defaultView;
  const available = () => win.frameElement?.isConnected && win.frameElement.contentDocument === doc;
  const panel = win.frameElement.closest('#cardBody') || win.frameElement.parentElement;
  const margin = document.createElement('aside');
  margin.className = 'card-margin-notes';
  margin.setAttribute('aria-label', '旁注');
  panel.append(margin);
  const style = doc.createElement('style');
  style.textContent = '::highlight(card-suggestions){background-color:#ffcf6699;color:inherit}';
  doc.head.append(style);
  let items, ranges, passage;
  function refresh() {
    items = decodeCardSuggestions(JSON.parse(callBridge('cardSuggestions', name) || '[]'), 'suggestions');
    ranges = passageRanges(doc, items);
    if (win.CSS?.highlights && win.Highlight) {
      win.CSS.highlights.set('card-suggestions', new win.Highlight(...ranges.values()));
    }
    button.textContent = items.length ? '修改建议（' + items.length + '）' : '修改建议';
    margin.replaceChildren();
    margin.hidden = !items.length;
    for (const item of items) {
      const entry = document.createElement('button');
      entry.type = 'button';
      const quote = document.createElement('q');
      quote.textContent = item.quote;
      const note = document.createElement('span');
      note.textContent = item.note;
      entry.append(quote, note);
      entry.onclick = () => {
        const target = ranges.get(item.id);
        if (!target) { button.click(); return; }
        win.focus();
        target.startContainer.parentElement?.scrollIntoView({ block: 'center' });
        const selection = doc.getSelection();
        selection.removeAllRanges();
        selection.addRange(target);
      };
      margin.append(entry);
    }
  }
  refresh();
  doc.addEventListener('card-suggestions-changed', refresh);
  button.onpointerdown = () => { passage = available() ? selectedPassage(doc) : null; };
  button.onclick = () => {
    if (!available()) return;
    const selected = passage || selectedPassage(doc);
    passage = null;
    refresh();
    const dialog = document.createElement('dialog');
    dialog.className = 'card-suggestions-dialog';
    dialog.setAttribute('aria-label', '修改建议');
    const append = (parent, tag, text) => {
      const el = document.createElement(tag);
      el.textContent = text;
      parent.append(el);
      return el;
    };
    const header = append(dialog, 'header', '');
    append(header, 'strong', '修改建议');
    append(header, 'button', '关闭').onclick = () => dialog.close();
    if (selected && selected.quote.length <= 2000) {
      append(dialog, 'blockquote', selected.quote);
      const note = append(dialog, 'textarea', '');
      note.maxLength = 2000;
      note.setAttribute('aria-label', '建议内容');
      note.placeholder = '这段文字可以怎样改？';
      const save = append(dialog, 'button', '保存建议');
      const error = append(dialog, 'div', '');
      error.setAttribute('role', 'status');
      save.disabled = true;
      note.oninput = () => { save.disabled = !note.value.trim(); };
      const id = crypto.randomUUID();
      save.onclick = () => {
        try {
          const result = callBridge('addCardSuggestion', name, JSON.stringify({ ...selected, id, note: note.value.trim() }));
          if (result !== id) throw Error();
          if (available()) refresh();
          dialog.close();
        } catch { error.textContent = '保存失败，建议内容仍在这里。'; }
      };
    } else {
      append(dialog, 'p', selected ? '请选择不超过 2000 字的段落。' : '在卡片上选中文字，再点「修改建议」写下意见。');
    }
    for (const item of items) {
      const row = append(dialog, 'section', '');
      append(row, 'blockquote', item.quote);
      append(row, 'p', item.note);
      const target = ranges.get(item.id);
      if (target) {
        append(row, 'button', '定位原文').onclick = () => {
          dialog.close();
          if (!available()) return;
          const node = target.startContainer;
          node.parentElement?.scrollIntoView({ block: 'center' });
          doc.getSelection().removeAllRanges();
          doc.getSelection().addRange(target);
        };
      } else append(row, 'small', '原文位置已变化');
      append(row, 'button', '标为已处理').onclick = () => {
        if (callBridge('resolveCardSuggestion', name, item.id)) {
          row.remove();
          if (available()) refresh();
        }
      };
    }
    dialog.onclose = () => dialog.remove();
    document.body.append(dialog);
    dialog.showModal();
  };
}
