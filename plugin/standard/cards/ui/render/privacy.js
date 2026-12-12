import {Parser} from './privacy-parser.js';
import {attachmentId as resourceId, attachmentIdExpression} from './resource-address.js';

const HTML = 'http://www.w3.org/1999/xhtml';
const legacyValues = new Set(['note', 'person', 'relation', 'chat', 'uncertain']);
const restrictedParents = new Set(['table', 'thead', 'tbody', 'tfoot', 'tr', 'colgroup', 'select', 'optgroup', 'option', 'ul', 'ol', 'dl']);
const inertResources = new Set(['template', 'script', 'style', 'title', 'textarea', 'noscript', 'iframe', 'noembed', 'noframes', 'plaintext', 'xmp', 'select']);
const resourceTags = new Set(['img', 'audio', 'video', 'source', 'a']);
const attachment = value => attachmentIdExpression.test(value) ? value : null;
const fail = (source, offset, reason) => {
  const line = source.slice(0, Math.max(0, offset)).split('\n').length;
  throw new Error('隐私容器无效（第 ' + line + ' 行）：' + reason);
};

// Token attributes are already entity-decoded by parse5. Read only their original
// names here because the HTML parser intentionally discards duplicate attributes.
function attributeNames(raw) {
  let at = /^<\/?[^\s/>]+/.exec(raw)?.[0].length || raw.length;
  const names = [];
  while (at < raw.length) {
    while (/\s/.test(raw[at] || '') && at < raw.length) at++;
    if (raw[at] === '>' || raw[at] === '/' || at === raw.length) break;
    const beginning = at;
    while (at < raw.length && !/[\s=/>]/.test(raw[at])) at++;
    if (at === beginning) { at++; continue; }
    names.push(raw.slice(beginning, at).toLowerCase());
    while (/\s/.test(raw[at] || '') && at < raw.length) at++;
    if (raw[at] !== '=') continue;
    at++;
    while (/\s/.test(raw[at] || '') && at < raw.length) at++;
    const quote = raw[at];
    if (quote === '"' || quote === "'") {
      at++;
      while (at < raw.length && raw[at] !== quote) at++;
      if (at < raw.length) at++;
    } else while (at < raw.length && !/[\s>]/.test(raw[at])) at++;
  }
  return names;
}

/** Analyze authored HTML without serializing it or activating markup in text. */
export function inspectHtml(source) {
  if (typeof source !== 'string') throw new TypeError('CARD privacy expects HTML text');
  const tokens = [], errors = [];
  let parser;
  parser = new Parser({sourceCodeLocationInfo: true, scriptingEnabled: true, onParseError: error => {
    const pending = parser?.tokenizer?.currentToken;
    errors.push({...error, pending: pending && {tagName: pending.tagName, attrs: pending.attrs?.map(a => ({...a}))}});
  }});
  for (const method of ['onStartTag', 'onEndTag']) {
    const original = parser[method];
    parser[method] = function(token) {
      tokens.push({name: token.tagName, endTag: method === 'onEndTag', selfClosing: token.selfClosing,
        attrs: token.attrs.map(a => ({...a})), location: {...token.location},
        parent: this.openElements.current?.tagName});
      return original.call(this, token);
    };
  }
  parser.tokenizer.write(source, true);
  const nodes = [];
  function visit(node, parents = []) {
    nodes.push({node, parents});
    for (const child of node.childNodes || []) visit(child, [...parents, node]);
    if (node.content) visit(node.content, [...parents, node]);
  }
  visit(parser.document);
  const byStart = new Map();
  for (const entry of nodes) if (entry.node.tagName && entry.node.sourceCodeLocation?.startTag) {
    const offset = entry.node.sourceCodeLocation.startTag.startOffset;
    const matches = byStart.get(offset) || []; matches.push(entry); byStart.set(offset, matches);
  }
  const marked = tokens.filter(token => !token.endTag &&
    (token.name === 'card-private' || token.attrs.some(a => a.name === 'data-card-privacy')));
  for (const token of tokens) if (token.endTag && token.attrs.some(a => a.name === 'data-card-privacy'))
    fail(source, token.location.startOffset, '闭合标签不能声明隐私属性');
  for (const error of errors) {
    if (error.code === 'eof-in-tag' && (error.pending?.tagName === 'card-private' ||
        error.pending?.attrs?.some(a => a.name === 'data-card-privacy')))
      fail(source, error.startOffset, '标签或属性没有完整结束');
  }
  const ranges = [], privateNodes = new Set();
  for (const token of marked) {
    const start = token.location.startOffset, opening = token.location.endOffset;
    const attrs = token.attrs.filter(a => a.name === 'data-card-privacy');
    const legacy = token.name !== 'card-private';
    if (attributeNames(source.slice(start, opening)).filter(n => n === 'data-card-privacy').length > 1)
      fail(source, start, '隐私属性重复');
    if (legacy ? token.name !== 'span' || attrs.length !== 1 || !legacyValues.has(attrs[0].value) : attrs.length !== 0)
      fail(source, start, '隐私属性的元素或类型无效');
    if (token.selfClosing) fail(source, start, '隐私容器不能自闭合');
    const matches = byStart.get(start) || [];
    if (matches.length !== 1) fail(source, start, '隐私标签被解析器忽略或复制');
    const {node, parents} = matches[0], loc = node.sourceCodeLocation;
    if (node.namespaceURI !== HTML || parents.some(p => p.tagName && p.namespaceURI !== HTML))
      fail(source, start, '隐私容器必须位于 HTML 组件边界');
    if (restrictedParents.has(token.parent) || restrictedParents.has(node.parentNode?.tagName))
      fail(source, start, '此位置不能包裹隐私容器');
    if (!loc.endTag || loc.startTag.endOffset > loc.endTag.startOffset) fail(source, start, '隐私容器缺少原始闭合标签');
    const closing = loc.endTag.startOffset, end = loc.endTag.endOffset;
    for (const error of errors) {
      const at = error.startOffset;
      if ((at >= start && at <= opening || at >= closing && at <= end) &&
          !['duplicate-attribute', 'missing-doctype'].includes(error.code))
        fail(source, at, '隐私标签语法损坏：' + error.code);
    }
    const close = tokens.find(t => t.endTag && t.location.startOffset === closing);
    if (!close || close.name !== token.name || close.attrs.length || close.selfClosing) fail(source, closing, '隐私闭合标签无效');
    for (const entry of nodes) {
      if (entry.node === node) continue;
      const location = entry.node.sourceCodeLocation;
      if (!location) continue;
      const descendant = entry.parents.includes(node);
      const authoredInside = location.startOffset >= opening && location.startOffset < closing;
      if (authoredInside !== descendant || descendant && location.endOffset > closing)
        fail(source, location.startOffset, '解析改变了隐私容器的边界');
    }
    ranges.push({start, opening, closing, end, legacy});
    privateNodes.add(node);
  }
  const closes = new Set(ranges.filter(r => !r.legacy).map(r => r.closing));
  for (const token of tokens) if (token.endTag && token.name === 'card-private' && !closes.has(token.location.startOffset))
    fail(source, token.location.startOffset, '存在孤立或交叉闭合的隐私标签');
  ranges.sort((a, b) => a.start - b.start);
  for (let i = 0; i < ranges.length; i++) for (let j = i + 1; j < ranges.length; j++) {
    if (ranges[j].start >= ranges[i].end) break;
    if (ranges[j].end > ranges[i].closing) fail(source, ranges[j].start, '隐私容器交叉闭合');
  }
  const referencedIds = new Set(), privateReferencedIds = new Set(), privateDerivedOriginalIds = new Set();
  for (const {node, parents} of nodes) {
    if (!node.tagName || parents.some(parent => inertResources.has(parent.tagName))) continue;
    const attrs = Object.fromEntries((node.attrs || []).map(attribute => [attribute.name, attribute.value]));
    const hidden = privateNodes.has(node) || parents.some(parent => privateNodes.has(parent));
    if (resourceTags.has(node.tagName)) {
      const asset = attrs['data-asset'] || '';
      const id = /^a_[A-Za-z0-9._-]{1,200}$/.test(asset) ? asset.slice(2) : resourceId(asset);
      if (id) { referencedIds.add(id); if (hidden) privateReferencedIds.add(id); }
    }
    if (node.tagName === 'figure' && attachment(attrs['data-card-derived-from'] || '') &&
        (hidden || nodes.some(entry => privateNodes.has(entry.node) && entry.parents.includes(node))))
      privateDerivedOriginalIds.add(attrs['data-card-derived-from']);
  }
  return {ranges, hasPrivate: ranges.length > 0, referencedIds: [...referencedIds],
    privateReferencedIds: [...privateReferencedIds], privateDerivedOriginalIds: [...privateDerivedOriginalIds]};
}

export const validateHtml = inspectHtml;
export const hasPrivateHtml = source => inspectHtml(source).hasPrivate;

/** Remove outer private ranges; every other authored byte is retained. */
export function projectHtml(source, rejectMarked = false) {
  const {ranges} = inspectHtml(source);
  if (rejectMarked && ranges.length) throw new Error('卡片含私密内容，当前隐私规则禁止公开导出');
  let result = '', at = 0;
  for (const range of ranges) {
    if (range.start < at) continue;
    result += source.slice(at, range.start); at = range.end;
  }
  return result + source.slice(at);
}

// Keep only real HTML tokens in an equal-length source view. Markdown code,
// escapes and link destinations stay inert; offsets still name the original file.
function markdownView(source, marked) {
  if (typeof marked?.lexer !== 'function') throw new TypeError('Markdown privacy requires the bundled marked parser');
  const original = [];
  let normalized = '';
  for (let at = 0; at < source.length; at++) {
    original.push(at);
    if (source[at] === '\r') { normalized += '\n'; if (source[at + 1] === '\n') at++; }
    else normalized += source[at];
  }
  const mask = source.split('').map(c => /[\r\n]/.test(c) ? c : ' ');
  const sub = (view, from, to) => ({text: view.text.slice(from, to), offsets: view.offsets.slice(from, to)});
  function unprefix(view, text) {
    const lines = text.split('\n'), offsets = [];
    let from = 0;
    for (let index = 0; index < lines.length; index++) {
      const end = view.text.indexOf('\n', from);
      const stop = end < 0 ? view.text.length : end;
      const column = view.text.slice(from, stop).indexOf(lines[index]);
      if (column < 0) throw new Error('无法定位 Markdown HTML 的原始边界');
      offsets.push(...view.offsets.slice(from + column, from + column + lines[index].length));
      if (index < lines.length - 1) offsets.push(view.offsets[stop]);
      from = stop + 1;
    }
    return {text, offsets};
  }
  function walk(tokens, view) {
    let at = 0;
    for (const token of tokens) {
      let raw = token.raw || '';
      let start = view.text.indexOf(raw, at);
      // Marked joins adjacent block-text tokens in list items with an extra
      // synthetic newline in raw; their text still matches the authored view.
      if (start < 0 && token.type === 'text' && token.tokens && typeof token.text === 'string') {
        raw = token.text; start = view.text.indexOf(raw, at);
      }
      if (start < 0) throw new Error('无法定位 Markdown 组件的原始边界');
      const part = sub(view, start, start + raw.length);
      at = start + raw.length;
      if (token.type === 'html') {
        for (let i = 0; i < part.text.length; i++) mask[part.offsets[i]] = source[part.offsets[i]];
      } else if (['code', 'codespan', 'escape', 'image'].includes(token.type)) continue;
      else if (token.type === 'table') walk(marked.Lexer.lexInline(part.text), part);
      else if (token.type === 'blockquote') walk(token.tokens, unprefix(part, token.text));
      else if (token.type === 'list') {
        let itemAt = 0;
        for (const item of token.items) {
          const begin = part.text.indexOf(item.raw, itemAt);
          if (begin < 0) throw new Error('无法定位 Markdown 列表的原始边界');
          itemAt = begin + item.raw.length;
          walk(item.tokens, unprefix(sub(part, begin, itemAt), item.text));
        }
      } else if (token.tokens) walk(token.tokens, part);
      else if (token.type === 'text') {
        for (let i = 0; i < part.text.length; i++) mask[part.offsets[i]] = source[part.offsets[i]];
      }
    }
  }
  walk(marked.lexer(normalized, {gfm: true}), {text: normalized, offsets: original});
  return mask.join('');
}

export function inspectMarkdown(source, marked) { return inspectHtml(markdownView(source, marked)); }
export function projectMarkdown(source, marked, rejectMarked = false) {
  const {ranges} = inspectMarkdown(source, marked);
  if (rejectMarked && ranges.length) throw new Error('卡片含私密内容，当前隐私规则禁止公开导出');
  let output = '', at = 0;
  for (const range of ranges) { if (range.start >= at) { output += source.slice(at, range.start); at = range.end; } }
  return output + source.slice(at);
}

/** A file-only caller cannot authorize another reference to a privately used original. */
export function projectStandalone(source, {format = 'html', marked, rejectMarked = false} = {}) {
  if (!['html', 'markdown'].includes(format)) throw new Error('Unknown CARD source format');
  const markdown = format === 'markdown';
  const output = markdown ? projectMarkdown(source, marked, rejectMarked) : projectHtml(source, rejectMarked);
  const original = inspectHtml(markdown ? marked.parse(source, {gfm:true}) : source);
  const result = inspectHtml(markdown ? marked.parse(output, {gfm:true}) : output);
  // Different attachment IDs can still name the same bytes. A file-only caller
  // has no complete library manifest with which to rule out those aliases.
  if (original.privateDerivedOriginalIds.length || original.privateReferencedIds.length && result.referencedIds.length)
    throw new Error('私密内容关联的原件仍需按文件摘要核验，请在应用内按公开隐私规则导出');
  return output;
}
