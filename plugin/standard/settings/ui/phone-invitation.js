import { mountPhonePairingScan } from './phone-pairing-scan.js';

export function androidInvitation(api) {
  const form = document.getElementById('phoneInvitationForm');
  const input = document.getElementById('libraryInvitationCode');
  const submit = document.getElementById('joinDesktopLibrary');
  const status = document.getElementById('joinDesktopStatus');
  const help = document.getElementById('phoneInvitationHelp');
  if (!form || !input || !submit || !status || !help) return;
  help.textContent = '扫描电脑上的二维码，或输入五分钟内生成的一次性连接码。';
  let busy = false;
  let tailscaleRoute = null;
  mountPhonePairingScan(form, input, submit, status, async offer => {
    tailscaleRoute = offer.transport === 'tailscale' ? offer.route : null;
  });
  form.addEventListener('submit', async event => {
    event.preventDefault();
    if (busy) return;
    const code = input.value.replace(/[\s-]/g, '').toLowerCase();
    if (!/^[0-9a-f]{32}$/.test(code)) {
      status.textContent = '请扫描二维码或输入完整的连接码';
      input.focus();
      return;
    }
    busy = true;
    submit.disabled = true;
    input.readOnly = true;
    form.setAttribute('aria-busy', 'true');
    submit.textContent = '正在连接…';
    status.textContent = tailscaleRoute ? '正在通过 Tailscale 连接…' : '正在兑换连接码…';
    try {
      if (tailscaleRoute) {
        await api('join-tailscale', {code, ...tailscaleRoute});
      } else {
        await api('join-cloud-pairing', {code});
      }
      input.value = '';
      tailscaleRoute = null;
      status.textContent = '配对完成，个人库同步进度见下方。';
      window.dispatchEvent(new Event('reduction-phone-workspace-access-changed'));
    } catch (error) {
      status.textContent = error.message || '连接未完成，请重试。';
    } finally {
      busy = false;
      submit.disabled = false;
      input.readOnly = false;
      submit.textContent = '连接电脑';
      form.removeAttribute('aria-busy');
    }
  });
}
