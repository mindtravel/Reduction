const failure = {
  'read-only': '文件已不可写，草稿仍在编辑框中。',
  limit: '内容超过 1 MB，草稿仍在编辑框中。',
  failed: '保存失败，草稿仍在编辑框中。',
};

const editorText = source => source.text.replace(/^\uFEFF/, '').replace(/\r\n/g, '\n');

function editMarkdown(source, { read, save: persist, onSaved }) {
  const dialog = document.createElement('dialog');
  dialog.className = 'source-editor';
  dialog.setAttribute('aria-label', '编辑 ' + source.name);
  const title = document.createElement('h2');
  title.textContent = source.name;
  const draft = document.createElement('textarea');
  draft.setAttribute('aria-label', 'Markdown 正文');
  draft.value = editorText(source);
  const status = document.createElement('p');
  status.setAttribute('role', 'status');
  const detail = document.createElement('div');
  const actions = document.createElement('div');
  actions.className = 'source-actions';
  const save = document.createElement('button');
  save.type = 'button';
  save.textContent = '保存文件';
  save.onclick = () => {
    const result = persist(source, draft.value);
    if (result === 'saved') {
      dialog.close();
      onSaved();
      return;
    }
    detail.replaceChildren();
    status.textContent = failure[result] || '文件已有新版本。草稿仍在编辑框中，请比较后再保存。';
    if (result !== 'conflict') return;
    const latest = read(source.folder, source.relative);
    if (!latest.revision || latest.revision === source.revision) return;
    const compare = document.createElement('details');
    const summary = document.createElement('summary');
    summary.textContent = '查看已保存版本';
    const text = document.createElement('pre');
    text.textContent = latest.text;
    const rebase = document.createElement('button');
    rebase.type = 'button';
    rebase.textContent = '以此版本为基准继续编辑';
    rebase.onclick = () => {
      source = latest;
      detail.replaceChildren();
      status.textContent = '已更新保存基准。请把需要保留的内容并入草稿，再保存。';
    };
    compare.append(summary, text, rebase);
    detail.append(compare);
  };
  const cancel = document.createElement('button');
  cancel.type = 'button';
  cancel.textContent = '放弃修改';
  cancel.onclick = () => dialog.close();
  dialog.addEventListener('cancel', event => {
    if (draft.value !== editorText(source)) event.preventDefault();
  });
  dialog.addEventListener('close', () => dialog.remove(), { once: true });
  actions.append(save, cancel);
  dialog.append(title, draft, status, detail, actions);
  document.body.append(dialog);
  dialog.showModal();
  draft.focus();
}

export default {
  id: 'source-markdown-editor', formats: ['markdown'], needsWrite: true,
  edit: editMarkdown,
};
