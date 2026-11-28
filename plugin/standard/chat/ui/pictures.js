import { base64Of, shrunk } from '../../core/pictures.js';
import { state } from '../../core/state.js';
import { withPdf } from '../../core/pdf.js';
import * as ui from '../../ui/ui.js';

// Attachments stay in the composer until the host accepts the message.

const MOST = 4;
state.pictures = [];

function draw() {
  const strip = document.getElementById('pictureStrip');
  strip.innerHTML = '';
  strip.classList.toggle('hidden', !state.pictures.length);
  state.pictures.forEach((picture, index) => {
    const item = document.createElement('div');
    item.className = 'picture-thumb';
    if (picture.mediaType === 'text/markdown') {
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

function isPdf(file) {
  return file.type === 'application/pdf' || /\.pdf$/i.test(file.name || '');
}

function choosePages(name, total, slots) {
  const dialog = document.getElementById('pdfPages');
  const field = document.getElementById('pdfNumbers');
  const error = document.getElementById('pdfError');
  document.getElementById('pdfHint').textContent = name + ' 共 ' + total + ' 页，可添加 ' + slots + ' 页';
  field.value = '1';
  error.textContent = '';
  let selected = [];
  function submit(event) {
    if (event.submitter?.value === 'cancel') return;
    const tokens = field.value.trim().split(/[,，\s]+/);
    const pages = [...new Set(tokens.map(Number))];
    if (tokens.some(token => !/^\d+$/.test(token)) || pages.some(n => n < 1 || n > total) || pages.length > slots) {
      event.preventDefault();
      error.textContent = '请输入 1 至 ' + total + ' 的页码，最多选 ' + slots + ' 页';
      return;
    }
    selected = pages;
  }
  dialog.showModal();
  return new Promise(resolve => {
    dialog.addEventListener('submit', submit);
    dialog.addEventListener('close', () => {
      dialog.removeEventListener('submit', submit);
      resolve(selected);
    }, { once: true });
  });
}

async function addBatch(files) {
  for (const file of Array.from(files || [])) {
    const markdown = isMarkdown(file);
    if (!markdown && !isPdf(file) && !file.type.startsWith('image/')) continue;
    if (state.pictures.length >= MOST) {
      ui.toast('每条消息最多添加 4 个附件');
      break;
    }
    try {
      if (markdown) {
        if (file.size > 1024 * 1024) {
          ui.toast('Markdown 附件不能超过 1 MiB');
          continue;
        }
        state.pictures.push({name: file.name, mediaType: 'text/markdown', text: await readText(file)});
        continue;
      }
      if (isPdf(file)) {
        await withPdf(await file.arrayBuffer(), async (total, render) => {
          const pages = await choosePages(file.name, total, MOST - state.pictures.length);
          for (const page of pages) {
            const name = file.name + ' 第 ' + page + ' 页';
            try {
              const base64 = await render(page);
              if (base64.length > 6 * 1024 * 1024) {
                ui.toast(name + ' 超过大小限制，未添加');
                continue;
              }
              state.pictures.push({ name, mediaType: 'image/jpeg', base64, url: 'data:image/jpeg;base64,' + base64 });
            } catch {
              ui.toast(name + ' 渲染失败，未添加');
            }
          }
        });
        continue;
      }
      const kept = await shrunk(file);
      state.pictures.push({
        name: (file.name || '图片').replace(/\.[^.]*$/, ''),
        mediaType: 'image/jpeg',
        base64: base64Of(kept.buffer),
        url: URL.createObjectURL(kept.blob)
      });
    } catch (error) {
      if (markdown) {
        ui.toast('这个 Markdown 文件读不了');
        continue;
      }
      if (isPdf(file)) {
        ui.toast(file.name + ' 无法打开，未添加 PDF 页面');
        continue;
      }
      ui.toast('这张图读不了');
    }
  }
}

export function clear() {
  state.pictures = [];
  draw();
}

function isMarkdown(file) {
  return file.type === 'text/markdown' || /\.(md|markdown|mdown|mkd)$/i.test(file.name || '');
}

async function readText(file) {
  const bytes = await file.arrayBuffer();
  // Retain a leading UTF-8 BOM so downloading the original reproduces the selected bytes.
  return new TextDecoder('utf-8', {fatal: true, ignoreBOM: true}).decode(bytes);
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
