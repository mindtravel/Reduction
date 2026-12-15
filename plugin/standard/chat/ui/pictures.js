import { base64Of } from '../../core/pictures.js';
import { state } from '../../core/state.js';
import * as ui from '../../ui/ui.js';

// Attachments belong to the message sent or to the next selection in the composer.

const MOST = 4;
const MAX_BYTES = 100 * 1024 * 1024;
const PREVIEW_BYTES = 4 * 1024 * 1024;
const PREVIEW_TYPES = new Set(['image/jpeg', 'image/png', 'image/webp', 'image/gif']);
state.pictures = [];

function draw() {
  const strip = document.getElementById('pictureStrip');
  strip.innerHTML = '';
  strip.classList.toggle('hidden', !state.pictures.length);
  state.pictures.forEach((picture, index) => {
    const item = document.createElement('div');
    item.className = 'picture-thumb';
    if (!picture.url) {
      const name = document.createElement('span');
      name.className = 'attachment-name';
      name.textContent = picture.name;
      item.appendChild(name);
    } else {
      const image = document.createElement('img');
      image.src = picture.url;
      image.alt = picture.name;
      item.appendChild(image);
    }
    item.title = picture.name;
    const off = document.createElement('button');
    off.textContent = '×';
    off.setAttribute('aria-label', '移除附件');
    off.title = picture.name;
    off.addEventListener('click', () => {
      state.pictures.splice(index, 1);
      if (picture.url?.startsWith('blob:')) URL.revokeObjectURL(picture.url);
      draw();
    });
    item.appendChild(off);
    strip.appendChild(item);
  });
  ui.updateControls();
}

/** Queue file reads in drop order so separate drops share one attachment limit. */
let pending = Promise.resolve();
let loading = 0;
export function add(files) {
  const batch = Array.from(files || []);
  loading++;
  state.loadingAttachments = true;
  ui.updateControls();
  const result = pending.then(() => addBatch(batch)).finally(() => {
    state.loadingAttachments = --loading > 0;
    draw();
  });
  pending = result.catch(() => {});
  return result;
}

async function addBatch(files) {
  for (const file of Array.from(files || [])) {
    if (state.pictures.length >= MOST) {
      ui.toast('每条消息最多添加 4 个附件，其余文件未添加');
      break;
    }
    try {
      const available = () => MAX_BYTES - state.pictures.reduce((total, item) => total + originalBytes(item), 0);
      if (file.size > available()) {
        ui.toast(file.name + ' 未添加：附件原始大小合计不能超过 100 MiB');
        continue;
      }
      const buffer = await file.arrayBuffer();
      if (buffer.byteLength > available()) {
        ui.toast(file.name + ' 未添加：附件原始大小合计不能超过 100 MiB');
        continue;
      }
      const mediaType = isMarkdown(file) ? 'text/markdown' : file.type || 'application/octet-stream';
      const attachment = {name: file.name || '附件', mediaType, base64: base64Of(buffer), byteLength: buffer.byteLength};
      if (PREVIEW_TYPES.has(mediaType) && buffer.byteLength <= PREVIEW_BYTES) {
        attachment.url = URL.createObjectURL(new Blob([buffer], {type: mediaType}));
      }
      state.pictures.push(attachment);
    } catch (error) {
      ui.toast((file.name || '附件') + ' 读取失败，未添加，请重试');
    }
  }
}

export function take() {
  const taken = state.pictures;
  state.pictures = [];
  draw();
  return taken;
}

export function restore(items) {
  if (!Array.isArray(items) || !items.length || state.pictures.length) return false;
  state.pictures = [...items];
  draw();
  return true;
}

function isMarkdown(file) {
  return file.type === 'text/markdown' || /\.(md|markdown|mdown|mkd)$/i.test(file.name || '');
}

function originalBytes(attachment) {
  if (Number.isSafeInteger(attachment.byteLength)) return attachment.byteLength;
  if (typeof attachment.base64 === 'string') return attachment.base64.length * 3 / 4 - (attachment.base64.match(/=+$/)?.[0].length || 0);
  return new TextEncoder().encode(attachment.text || '').byteLength;
}

function bindFileDrop() {
  const composer = document.querySelector('.composer');
  composer.addEventListener('dragover', (event) => {
    if (!event.dataTransfer || !Array.from(event.dataTransfer.types || []).includes('Files')) return;
    event.preventDefault();
    event.dataTransfer.dropEffect = 'copy';
  });
  composer.addEventListener('drop', (event) => {
    const files = Array.from((event.dataTransfer && event.dataTransfer.files) || []);
    if (!files.length) return;
    event.preventDefault();
    if (files.some(isMarkdown) && !state.textMode) ui.showTextMode();
    add(files);
  });
}

export function bind() {
  const input = document.getElementById('pictureInput');
  document.getElementById('pictureBtn').addEventListener('click', () => input.click());
  input.addEventListener('change', (event) => {
    const files = Array.from(event.target.files || []);
    event.target.value = '';
    add(files);
  });
  // A picture on the clipboard — a screenshot, a copied image — is pasted like text.
  ui.els.textInput.addEventListener('paste', (event) => {
    const files = Array.from((event.clipboardData && event.clipboardData.files) || []).filter((file) => file.type.startsWith('image/'));
    if (!files.length) return;
    event.preventDefault();
    add(files);
  });
  bindFileDrop();
}
