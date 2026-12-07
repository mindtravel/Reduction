import { formatCardLinks } from './js/features/cards/card-link-text.js';

export function reportReference(hash) {
  const prefix = typeof hash === 'string' && hash.startsWith('#workspace-report=') ? '#workspace-report=' :
    typeof hash === 'string' && hash.startsWith('#chief-report=') ? '#chief-report=' : undefined;
  if (!prefix) return;
  const params = new URLSearchParams(hash.slice(1));
  const ticket = params.get(prefix.slice(1)), project = params.get('project'), revision = params.get('revision');
  if (params.size !== 3 || !project || project.length > 256 ||
      !/^[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}$/i.test(ticket || '') ||
      !/^[a-f0-9]{64}$/.test(revision || '')) throw Error('完整结果链接无效。');
  return {project,ticket,revision};
}

export async function openWorkspaceReport(reference, readPage) {
  document.querySelector('dialog.chief-report-dialog')?.close();
  const dialog = document.createElement('dialog');
  dialog.className = 'chief-review chief-report-dialog';
  dialog.dataset.revision = reference.revision;
  const heading = document.createElement('h2');
  heading.id = 'chief-report-heading';
  heading.textContent = '完整结果';
  dialog.setAttribute('aria-labelledby',heading.id);
  const content = document.createElement('div');
  content.className = 'chief-report-content';
  content.style.maxHeight = '65vh';
  content.style.overflow = 'auto';
  content.style.overflowWrap = 'anywhere';
  const status = document.createElement('p');
  status.setAttribute('role','status');
  status.textContent = '正在读取完整结果…';
  const close = document.createElement('button');
  close.type = 'button';
  close.className = 'secondary-btn';
  close.textContent = '关闭';
  close.onclick = () => dialog.close();
  const accessChanged = () => dialog.close();
  dialog.addEventListener('close',() => {
    window.removeEventListener('reduction-phone-workspace-access-changed',accessChanged);
    dialog.remove();
  },{once:true});
  window.addEventListener('reduction-phone-workspace-access-changed',accessChanged);
  content.addEventListener('click',event => {
    const href = event.target.closest('a')?.getAttribute('href');
    if (!href?.startsWith('#task-original=')) return;
    event.preventDefault();
    if (!event.isTrusted) return;
    dialog.close();
    window.dispatchEvent(new CustomEvent('open-task-original',{detail:href}));
  });
  dialog.append(heading,content,status,close);
  document.body.append(dialog);
  dialog.showModal();
  dialog.setAttribute('aria-busy','true');
  let page = 0, expectedChars, markdown = '';
  try {
    do {
      const result = await readPage({...reference,reportPage:page});
      if (!dialog.isConnected) return;
      expectedChars ??= result.chars;
      if (result.revision !== reference.revision || typeof result.markdown !== 'string' ||
          !Number.isSafeInteger(expectedChars) || expectedChars <= 0 || result.chars !== expectedChars ||
          result.nextPage != null && result.nextPage !== page + 1) throw Error('报告分页与所选版本不一致。');
      markdown += result.markdown;
      if (markdown.length > expectedChars) throw Error('报告正文长度与所选版本不一致。');
      if (window.ReductionMarkdown) content.innerHTML = window.ReductionMarkdown.render(markdown);
      else { content.textContent = markdown; content.style.whiteSpace = 'pre-wrap'; }
      formatCardLinks(content);
      page = result.nextPage;
    } while (page != null);
    if (markdown.length !== expectedChars) throw Error('报告尚未完整返回，请重新打开。');
    status.textContent = '';
    dialog.dataset.complete = 'true';
  } catch (error) {
    if (!dialog.isConnected) return;
    content.replaceChildren();
    status.setAttribute('role','alert');
    status.textContent = error.message || '无法读取这份完整结果。';
  } finally {
    dialog.removeAttribute('aria-busy');
  }
}
