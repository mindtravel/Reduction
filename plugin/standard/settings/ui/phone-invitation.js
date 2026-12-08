import { callBridge } from '../../core/bridge.js';
import { readReductionAccount } from './account.js';
import { mountPhonePairingScan } from './phone-pairing-scan.js';

function canAttemptSshPairing() {
  try {
    const detail = JSON.parse(callBridge('pcConnectionStatus'));
    return detail.transport === 'ssh' && detail.sshConnected === true && detail.state !== 'stopped';
  } catch (_) {
    return callBridge('pcConnected') === true;
  }
}

export function androidInvitation(api) {
  const form = document.getElementById('phoneInvitationForm');
  const input = document.getElementById('libraryInvitationCode');
  const submit = document.getElementById('joinDesktopLibrary');
  const status = document.getElementById('joinDesktopStatus');
  const connection = document.getElementById('pcConnectionSettings');
  const help = document.getElementById('phoneInvitationHelp');
  const login = /** @type {HTMLButtonElement} */ (document.getElementById('pcAccountSignIn'));
  const ssh = /** @type {HTMLButtonElement} */ (document.getElementById('pcUseSsh'));
  let busy = false;
  let explicitSsh = false;
  mountPhonePairingScan(form, input, submit, status, async route => {
    document.getElementById('pcHostInput').value = route.host;
    document.getElementById('pcPortInput').value = String(route.port || 22);
    document.getElementById('pcUserInput').value = route.user;
    document.getElementById('pcHostFingerprint').value = route.hostKey;
    explicitSsh = true;
    connection.open = true;
    await api('select-ssh-computer',{});
    await refresh();
    status.textContent = '已从二维码填入 SSH 路由，请核对主机指纹并完成配对。';
  });
  login.onclick = () => {
    document.getElementById('settingsBtn')?.click();
    document.getElementById('accountSettings')?.scrollIntoView({block:'nearest'});
  };
  ssh.onclick = async () => {
    try {
      await api('select-ssh-computer',{});
      explicitSsh = true;
      await refresh();
      callBridge('pcConnect');
    } catch (error) { status.textContent = error.message || '无法切换电脑连接方式。'; }
  };
  async function refresh() {
    const account = await readReductionAccount();
    const signedIn = account?.status === 'signed-in';
    login.hidden = explicitSsh || !account || signedIn;
    ssh.hidden = explicitSsh || !account;
    help.textContent = account && !explicitSsh ?
      '登录后填写电脑上五分钟内生成的连接码。' :
      '首次连接请完成 SSH 连接设置，再填写电脑上五分钟内生成的连接码。';
    return {account, explicitSsh};
  }
  document.getElementById('pcSheet').addEventListener('reduction-pc-open', () => { refresh(); });
  form.addEventListener('submit', async event => {
    event.preventDefault();
    if (busy) return;
    const code = input.value.replace(/[\s-]/g,'').toLowerCase();
    if (!/^[0-9a-f]{32}$/.test(code)) { status.textContent = '请粘贴电脑显示的完整连接码'; input.focus(); return; }
    busy = true;
    submit.disabled = true;
    input.readOnly = true;
    form.setAttribute('aria-busy', 'true');
    submit.textContent = '正在连接…';
    status.textContent = '正在核对连接码，请稍候…';
    try {
      const {account} = await refresh();
      const viaAccount = !explicitSsh && account?.status === 'signed-in';
      const sshAvailable = canAttemptSshPairing();
      const routeUnknown = account?.status === 'unavailable' && account.computerSelected !== false;
      if (!explicitSsh && !viaAccount && account &&
          (account.computerSelected || routeUnknown || !sshAvailable)) {
        status.textContent = '请先登录 Reduction 账户，再用连接码连接电脑。';
        return;
      }
      if (!viaAccount && !sshAvailable) {
        status.textContent = '请先完成下方的连接设置，核对主机指纹并连接成功，再使用连接码。';
        input.blur();
        connection.open = true;
        connection.querySelector('summary').focus();
        connection.scrollIntoView({block:'nearest'});
        return;
      }
      input.blur();
      status.scrollIntoView({block:'nearest'});
      await api(viaAccount ? 'join-account-library' : 'join-library',{code});
      input.value = '';
      status.textContent = '配对完成，个人库同步进度见下方。';
      window.dispatchEvent(new Event('reduction-phone-workspace-access-changed'));
    } catch (e) { status.textContent = e.message || '连接未完成，请重试。'; }
    finally {
      busy = false;
      submit.disabled = false;
      input.readOnly = false;
      submit.textContent = '连接电脑';
      form.removeAttribute('aria-busy');
    }
  });
}
