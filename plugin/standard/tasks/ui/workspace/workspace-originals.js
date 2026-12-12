import { createTextField } from './js/components/text-field.js';
import pdfReader from './js/features/cards/source-pdf-reader.js';

function element(tag, text, className) {
  const node = document.createElement(tag);
  if (text !== undefined) node.textContent = text;
  if (className) node.className = className;
  return node;
}

function button(label, action) {
  const node = element('button', label, 'secondary-btn');
  node.type = 'button';
  node.addEventListener('click', action);
  return node;
}

export function composeOriginalTask(project, workspaceName, api, openTask) {
  const dialog = element('dialog', undefined, 'chief-review chief-original-dialog');
  const heading = element('h2', '用原件发起任务');
  heading.id = 'chief-original-task-heading';
  dialog.setAttribute('aria-labelledby', heading.id);
  const form = element('form');
  const goalLabel = element('label', '任务目标');
  const goal = createTextField({multiline:true, required:true, maxLength:8000, rows:3});
  goalLabel.append(goal);
  const picker = workspaceFilePicker(project, workspaceName, api);
  const error = element('p');
  error.setAttribute('role', 'alert');
  const actions = element('div', undefined, 'chief-original-actions');
  const cancel = button('取消', () => dialog.close());
  const submit = element('button', '交给工作区', 'primary-btn');
  submit.type = 'submit';
  actions.append(cancel, submit);
  form.append(goalLabel, picker.field, error, actions);
  dialog.append(heading, form);
  let request, previous;
  form.addEventListener('submit', async event => {
    event.preventDefault();
    if (submit.disabled) return;
    const taskGoal = goal.value.trim();
    const selected = picker.files();
    if (!taskGoal || !selected.length) {
      error.textContent = '请填写任务目标，并选择至少一份原件。';
      return;
    }
    if (selected.some(path => path.startsWith('/') || path.includes(':') || path.split('/').some(part => !part || part === '.' || part === '..'))) {
      error.textContent = '请填写当前工作区内的相对文件路径。';
      return;
    }
    const payload = JSON.stringify([taskGoal, selected]);
    if (payload !== previous) {
      request = crypto.randomUUID();
      previous = payload;
    }
    submit.disabled = true;
    error.textContent = '';
    try {
      const ticket = await api('task-submit', {project, goal:taskGoal, files:selected, request});
      if (dialog.isConnected) {
        dialog.close();
        openTask(ticket.id, taskGoal);
      }
    } catch (problem) {
      error.textContent = problem.message || '提交未完成，请重试。';
    } finally {
      submit.disabled = false;
    }
  });
  dialog.addEventListener('close', () => dialog.remove(), {once:true});
  document.body.append(dialog);
  dialog.showModal();
  goal.focus();
  picker.open();
}

function workspaceFilePicker(project, workspaceName, api) {
  const field = element('fieldset', undefined, 'chief-file-picker');
  field.append(element('legend', '选择工作区原件'));
  const current = element('p'), entries = element('div', undefined, 'chief-file-options');
  const navigation = element('div', undefined, 'chief-original-actions');
  const status = element('p');
  status.setAttribute('role','status');
  const chosen = new Set();
  const picked = element('details'), count = element('summary','已选 0 份'), selectedList = element('ul');
  picked.append(count,selectedList);
  function updateSelection() {
    count.textContent = '已选 ' + chosen.size + ' 份';
    selectedList.replaceChildren();
    for (const path of chosen) {
      const row = element('li', path);
      const remove = button('移除', () => {
        chosen.delete(path);
        for (const check of entries.querySelectorAll('input')) if (check.value === path) check.checked = false;
        updateSelection();
      });
      remove.setAttribute('aria-label','移除 ' + path);
      row.append(remove);
      selectedList.append(row);
    }
  }
  const manual = element('details');
  const label = element('label','工作区内的相对路径');
  const paths = createTextField({multiline:true,rows:2,placeholder:'每行一份，例如 报销/发票.pdf'});
  label.append(paths);
  manual.append(element('summary','粘贴文件路径'),label);
  field.append(current,entries,navigation,status,picked,manual);
  let generation = 0;
  async function browse(ref = '', offset = 0, history = [], ancestors = []) {
    const request = ++generation;
    entries.replaceChildren();
    navigation.replaceChildren();
    if (ancestors.length) navigation.append(button('上一级', () => browse(ancestors.at(-1),0,[],ancestors.slice(0,-1))));
    status.textContent = '正在读取文件列表…';
    try {
      const page = await api('task-original-options',{project,ref,offset});
      if (!field.isConnected || request !== generation) return;
      current.textContent = page.path ? workspaceName + ' / ' + page.path : workspaceName;
      for (const item of page.items) {
        if (item.directory) {
          const folder = button(item.name, () => browse(item.ref,0,[],[...ancestors,ref]));
          folder.title = '打开文件夹 ' + item.name;
          folder.className = 'text-btn chief-original-folder';
          entries.append(folder);
        } else {
          const row = element('label');
          const check = element('input');
          check.type = 'checkbox';
          check.value = item.ref;
          check.checked = chosen.has(item.ref);
          check.onchange = () => {
            if (check.checked) chosen.add(item.ref);
            else chosen.delete(item.ref);
            updateSelection();
          };
          row.append(check,document.createTextNode(item.name));
          entries.append(row);
        }
      }
      if (history.length) navigation.append(button('上一页', () => browse(page.ref,history.at(-1),history.slice(0,-1),ancestors)));
      if (page.nextOffset != null) navigation.append(button('下一页', () => browse(page.ref,page.nextOffset,[...history,offset],ancestors)));
      status.textContent = page.items.length ? '' : '此目录没有可选文件。';
    } catch (error) {
      if (!field.isConnected || request !== generation) return;
      status.textContent = error.message || '无法读取工作区目录。';
      navigation.append(button('重试读取', () => browse(ref,offset,history,ancestors)));
      if (offset) navigation.append(button('返回工作区根目录', () => browse()));
    }
  }
  return {
    field,
    open:browse,
    files:() => [...new Set([...chosen,...paths.value.split(/\r?\n/).map(path => path.trim().replaceAll('\\','/')).filter(Boolean)])]
  };
}

const previews = new Map([
  ['pdf','application/pdf'], ['jpg','image/jpeg'], ['jpeg','image/jpeg'], ['png','image/png'],
  ['webp','image/webp'], ['txt','text/plain'], ['md','text/plain'], ['csv','text/plain']
]);

async function originalBytes(ticket, item, readPage) {
  const parts = [];
  let offset = 0;
  do {
    const page = await readPage({ticket, id:item.id, sha256:item.sha256, offset});
    if (typeof page.base64 !== 'string' || page.size !== item.size || (page.sha256 && page.sha256 !== item.sha256)) {
      throw Error('读回的原件与任务记录的版本不同。');
    }
    const part = Uint8Array.from(atob(page.base64), char => char.charCodeAt(0));
    const end = offset + part.length;
    if (end > page.size || (page.nextOffset == null ? end !== page.size : !part.length || end !== page.nextOffset || end >= page.size)) {
      throw Error('原件未完整读取，请重试。');
    }
    parts.push(part);
    offset = page.nextOffset;
  } while (offset != null);
  const bytes = await new Blob(parts).arrayBuffer();
  const digest = await crypto.subtle.digest('SHA-256', bytes);
  const sha256 = Array.from(new Uint8Array(digest), n => n.toString(16).padStart(2,'0')).join('');
  if (bytes.byteLength !== item.size || sha256 !== item.sha256) throw Error('读回的原件与任务记录的版本不同。');
  return bytes;
}

function previewOriginal(name, bytes, mime) {
  const dialog = element('dialog', undefined, 'chief-review chief-original-dialog chief-original-preview');
  const close = button('关闭', () => dialog.close());
  const title = element('h2', name);
  dialog.setAttribute('aria-label', name);
  dialog.append(title, close);
  let url;
  let releasePdf;
  if (mime === 'text/plain') {
    dialog.append(element('pre', new TextDecoder().decode(bytes)));
  } else if (mime === 'application/pdf') {
    const pages = element('div');
    dialog.append(pages);
    releasePdf = pdfReader.mount(pages, {name}, {
      readBytes: () => bytes,
      unavailable: '无法预览这份 PDF，可下载原件审阅。'
    });
  } else {
    url = URL.createObjectURL(new Blob([bytes], {type:mime}));
    const view = element('img');
    view.alt = name;
    view.src = url;
    dialog.append(view);
  }
  dialog.addEventListener('close', () => {
    releasePdf?.();
    if (url) URL.revokeObjectURL(url);
    dialog.remove();
  }, {once:true});
  document.body.append(dialog);
  dialog.showModal();
}

export function taskOriginalReference(hash) {
  if (typeof hash !== 'string' || !hash.startsWith('#task-original=')) return;
  const params = new URLSearchParams(hash.slice(1));
  const id = params.get('task-original'), project = params.get('project'), ticket = params.get('ticket'), sha256 = params.get('sha256');
  if (params.size !== 4 || !id || !project || id.length > 512 || project.length > 256 ||
      !/^[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}$/i.test(ticket || '') || !/^[a-f0-9]{64}$/.test(sha256 || '')) {
    throw Error('任务原件链接无效。');
  }
  return {project,ticket,id,sha256};
}

export function showTaskOriginals(parent, desktop, project, ticket, originals, readPage, showError) {
  if (!ticket || !Array.isArray(originals)) return;
  for (const [kind, label] of [['input','任务收到的原件'],['output','交付的原件']]) {
    const items = originals.filter(item => item.kind === kind);
    if (!items.length) continue;
    const section = element('section', undefined, 'chief-original-list');
    section.setAttribute('aria-label', label);
    section.append(element('h3', label));
    const list = element('ul');
    for (const item of items) {
      const row = element('li');
      row.dataset.originalId = item.id;
      row.dataset.originalSha = item.sha256;
      row.tabIndex = -1;
      const name = element('a',item.name);
      name.href = '#' + new URLSearchParams({'task-original':item.id,project,ticket,sha256:item.sha256});
      name.addEventListener('click', event => {
        if (event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) return;
        event.preventDefault();
        window.dispatchEvent(new CustomEvent('open-task-original',{detail:name.hash}));
      });
      row.append(name);
      if (desktop) {
        const error = element('small');
        error.setAttribute('role', 'alert');
        const filename = item.name.split(/[\\/]/).at(-1);
        const mime = previews.get(filename.split('.').at(-1).toLowerCase());
        const read = async (event, preview) => {
          const control = event.currentTarget;
          control.disabled = true;
          error.textContent = '';
          try {
            const bytes = await originalBytes(ticket, item, readPage);
            if (preview) {
              previewOriginal(filename, bytes, mime);
            } else {
              const url = URL.createObjectURL(new Blob([bytes], {type:'application/octet-stream'}));
              const link = element('a');
              link.href = url;
              link.download = filename;
              document.body.append(link);
              link.click();
              link.remove();
              setTimeout(() => URL.revokeObjectURL(url), 30000);
            }
          } catch (problem) {
            error.textContent = problem.message || '无法读取原件。';
            if (!row.isConnected) showError(problem);
          } finally {
            control.disabled = false;
          }
        };
        if (mime) {
          const preview = button('预览', event => read(event, true));
          preview.dataset.originalPreview = '';
          row.append(preview);
        }
        row.append(button('下载原件', event => read(event, false)), error);
      }
      list.append(row);
    }
    section.append(list);
    parent.append(section);
  }
}
