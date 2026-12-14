import { desktopInvitation } from './desktop-phone-invitation.js';
import { deviceStatus } from '../../ui/device-status.js';

function element(tag, text) {
  const node = document.createElement(tag);
  node.textContent = text;
  return node;
}

async function authorization(action, peer) {
  const response = await fetch('/chief/phone-assistant-settings', {
    method: 'POST',
    headers: { 'X-Reduction': '1', 'Content-Type': 'application/json' },
    cache: 'no-store',
    body: JSON.stringify(action === 'grant' ? {action, peer} : {action})
  });
  const result = await response.json();
  if (!response.ok) throw new Error(result.error || '暂时无法读取手机委派授权');
  return result;
}

export function start() {
  const entry = document.getElementById('desktopPhoneAssistant');
  if (!entry) return;

  const showAuthorization = deviceStatus(entry);
  const sheet = entry.closest('#settingsSheet');
  let revision = 0;

  function describe(result) {
    if (typeof result.paired !== 'boolean') throw Error('授权状态未知');
    if (result.paired) return '已授权一台手机';
    return result.peer ? '已配对，未授权' : '未配对';
  }

  // The host reports a pairing identity and a grant, never presence or sync progress.
  if (sheet) {
    new MutationObserver(async () => {
      const token = ++revision;
      if (sheet.classList.contains('hidden') || dialog.open) return;
      showAuthorization('读取中…');
      try {
        const result = await authorization('status');
        if (token === revision) showAuthorization(describe(result));
      } catch {
        if (token === revision) showAuthorization('状态未知');
      }
    }).observe(sheet, {attributes:true, attributeFilter:['class']});
  }

  const dialog = element('dialog', '');
  dialog.id = 'desktopPhoneAssistantDialog';
  dialog.className = 'chief-review';
  const heading = element('h3', '手机委派授权');
  heading.id = 'desktopPhoneAssistantTitle';
  dialog.setAttribute('aria-labelledby', heading.id);
  const status = element('p', '');
  status.setAttribute('role', 'status');
  const instructions = element('p', '允许配对的手机使用本机 Assistant 已获准访问的文件夹和模型。');
  const device = element('code', '');
  device.setAttribute('aria-label', '配对身份');
  const actions = element('div', '');
  actions.className = 'chief-actions';

  function button(label, action) {
    const node = element('button', label);
    node.type = 'button';
    node.className = 'secondary-btn';
    node.addEventListener('click', action);
    actions.append(node);
    return node;
  }

  const grant = button('授权已配对手机', () => update('grant'));
  const revoke = button('撤销手机授权', () => update('revoke'));
  const remove = button('移除这台手机', () => update('remove'));
  button('关闭', () => dialog.close());
  dialog.append(heading, status, device, instructions, actions);
  document.body.append(dialog);

  let busy = false;
  let refresh;
  let peer = '';
  let paired = false;
  const beginInvitationRefresh = desktopInvitation(dialog, () => peer);
  function render() {
    device.textContent = peer.slice(0, 16);
    device.hidden = !peer;
    revoke.hidden = !paired;
    remove.hidden = !peer;
    grant.hidden = !peer || paired;
    grant.disabled = revoke.disabled = remove.disabled = busy;
  }

  async function update(action) {
    if (busy) return;
    busy = true;
    render();
    const refreshInvitation = beginInvitationRefresh();
    try {
      const result = await authorization(action, peer);
      if (!dialog.open) return;
      const description = describe(result);
      showAuthorization(description);
      peer = result.peer || '';
      paired = result.paired;
      refreshInvitation(result.invitationPending);
      status.textContent = paired ? '已授权一台手机' : peer ? '手机已配对，尚未授权 Assistant' : '请先配对手机的个人库';
    } catch (error) {
      if (dialog.open) {
        showAuthorization('状态未知');
        status.textContent = error.message;
      }
    } finally {
      busy = false;
      render();
    }
  }

  entry.addEventListener('click', () => {
    if (dialog.open) return;
    revision++;
    status.textContent = '正在读取授权状态';
    render();
    dialog.showModal();
    update('status');
    refresh = setInterval(() => update('status'), 3_000);
  });
  dialog.addEventListener('close', () => {
    clearInterval(refresh);
    peer = '';
    paired = false;
  });
}
