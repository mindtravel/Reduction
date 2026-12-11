import { mountPhonePairingScan } from './phone-pairing-scan.js';

export function androidInvitation(api) {
  const form = document.getElementById('phoneInvitationForm');
  const submit = document.getElementById('joinDesktopLibrary');
  const status = document.getElementById('joinDesktopStatus');
  const help = document.getElementById('phoneInvitationHelp');
  if (!form || !submit || !status || !help) return;
  help.textContent = '扫描电脑上的二维码，一次配对后即可直接或经服务器转接。';
  let busy = false;
  let offer = null;
  mountPhonePairingScan(form, submit, status, value => { offer = value; });
  form.addEventListener('submit', async event => {
    event.preventDefault();
    if (busy || !offer) return;
    const pairing = offer;
    offer = null;
    busy = true;
    submit.disabled = true;
    form.setAttribute('aria-busy', 'true');
    submit.textContent = '正在连接…';
    status.textContent = '正在兑换连接码…';
    try {
      await api('join-pairing', pairing);
      status.textContent = '配对完成，个人库同步进度见下方。';
      window.dispatchEvent(new Event('reduction-phone-workspace-access-changed'));
    } catch (error) {
      status.textContent = error.message || '连接未完成，请重新扫码。';
    } finally {
      busy = false;
      submit.disabled = false;
      submit.textContent = '扫描电脑二维码';
      form.removeAttribute('aria-busy');
    }
  });
}
