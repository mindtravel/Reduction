import { callBridge } from '../../core/bridge.js';
import { originalCopySelection } from './copy-targets.js';
import { capabilitySelector, privacyContainerSelector } from '../../../plugins/card/component-capabilities.js';

// Read-only source and per-block copy for every page the HTML renderer mounts.
// Authoring stays in the card itself: a source block is a <pre data-card-source="…">
// whose text is the exact file or excerpt. The renderer only decorates it; it never
// writes back, so a copy cannot turn into an edit, a lock review, or an autosave.

const COPY = 'data-card-copy';
const PRIVATE = privacyContainerSelector + ',[data-card-private]';
const IGNORE = `[${COPY}],.card-source-head,script,style,template,[hidden],[aria-hidden="true"]`;
export const SOURCE = 'pre[data-card-source]';
const BLOCKS = capabilitySelector('copy');

function cloneForCopy(node) {
  if (node.closest?.(PRIVATE)) return null;
  const clone = node.cloneNode(true);
  clone.querySelectorAll(IGNORE).forEach(el => el.remove());
  clone.querySelectorAll('[data-reduction-field]').forEach(el => el.replaceWith(...el.childNodes));
  return clone;
}

/** A block's public text: private annotations, generated controls and scripts are removed first. */
export function copyableText(node) {
  const clone = cloneForCopy(node);
  if (!clone) return '';
  clone.querySelectorAll(PRIVATE).forEach((el) => el.remove());
  const source = clone.matches?.(SOURCE) ? clone : clone.querySelector?.(SOURCE);
  if (source) return source.textContent;
  const code = clone.matches?.('pre') ? clone : clone.querySelector?.('pre');
  if (code) return code.textContent;
  const text = clone.innerText;
  return typeof text === 'string' ? text : (clone.textContent || '');
}

export async function copyPublicCard({card = '', source, kind = 'whole', node, current}) {
  let text;
  if (window.Android) {
    const frame = node?.ownerDocument.defaultView?.frameElement;
    if (node?.closest?.(PRIVATE)) return false;
    const selection = node && kind !== 'file' ? await originalCopySelection(node, source) : null;
    if (frame && !frame.isConnected) throw Error('阅读内容已切换，请重新选择');
    if (['block','source'].includes(kind) && !selection) throw Error('未能定位原始组件，请刷新后重试');
    if (current && current().source !== source) throw Error('原文已变化，请重新选择');
    const response = callBridge('publicCardCopy', JSON.stringify({card, kind, source, ...(selection ? {selection} : {})}));
    const result = response ? JSON.parse(response) : {};
    if (typeof result.text !== 'string') throw Error(result.error || '无法确认复制内容的隐私规则');
    text = result.text;
  } else if (kind === 'file') {
    text = source;
  } else if (node) {
    text = copyableText(node);
  } else {
    text = copyableText(new DOMParser().parseFromString(source, 'text/html').body).trim();
  }
  if (!text) return false;
  if (!document.documentElement.classList.contains('desktop-client') && typeof window.Android?.copyText === 'function') {
    callBridge('copyText', text);
  } else {
    await navigator.clipboard.writeText(text);
  }
  return true;
}

function copyButton(doc, label, context, kind, node) {
  const button = doc.createElement('button');
  button.type = 'button';
  button.className = 'card-copy';
  button.setAttribute(COPY, '');
  button.setAttribute('aria-label', label);
  button.textContent = '复制';
  let reset;
  const stop = (event) => { event.preventDefault(); event.stopPropagation(); };
  button.addEventListener('pointerdown', stop);
  button.addEventListener('mousedown', stop);
  button.addEventListener('click', async (event) => {
    stop(event);
    try {
      button.textContent = await copyPublicCard({kind, node, ...context(), current:context}) ? '已复制' : '无可复制内容';
      button.removeAttribute('title');
    } catch (failure) {
      button.textContent = '复制失败';
      button.title = failure.message || '无法复制';
    }
    clearTimeout(reset);
    reset = setTimeout(() => { button.textContent = '复制'; }, 1400);
  });
  return button;
}

export function sourceCopyButton(pre, path, context) {
  return copyButton(pre.ownerDocument, '复制源码 ' + path, context, 'source', pre);
}

/** Adds one copy control to each block. The paged renderer keeps the picture clean. */
export function mountBlockCopies(root, context) {
  const doc = root.ownerDocument || root;
  const blocks = [];
  const visit = (parent) => {
    for (const el of parent.children) {
      if (el.matches(IGNORE) || el.hasAttribute('data-pdf-group')) continue;
      if (el.matches('ul,ol')) {
        for (const li of el.querySelectorAll('li')) blocks.push(li);
        continue;
      }
      if (el.matches('div,section,article,main,header,footer,nav')) {
        visit(el);
        continue;
      }
      if (el.matches(BLOCKS)) blocks.push(el);
    }
  };
  if (root.body) visit(root.body); else visit(root);
  for (const block of blocks) {
    if (block.matches(SOURCE) || block.querySelector(`[${COPY}]`)) continue;
    const button = copyButton(doc, '复制这一块', context, 'block', block);
    if (block.matches('table') && block.parentElement.matches('.text-table-scroll')) {
      block.parentElement.classList.add('card-copy-host');
      block.after(button);
    } else if (block.matches('table,img,video,audio,svg,math,ul,ol')) {
      const host = doc.createElement('div');
      host.className = 'card-copy-host card-copy-wrap';
      block.before(host);
      host.append(block, button);
    } else {
      block.classList.add('card-copy-host');
      block.append(button);
    }
  }
}
