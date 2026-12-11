import { pairingQrPayload, paintPairingQr } from './pairing-qr.js';

const invitationLifetime = 300_000;

function button(label, handler) {
  const el = document.createElement('button');
  el.type = 'button';
  el.className = 'secondary-btn';
  el.textContent = label;
  el.addEventListener('click', handler);
  return el;
}

export function desktopInvitation(dialog, currentPeer) {
  const box = document.createElement('div');
  box.className = 'desktop-phone-invitation';
  const qr = document.createElement('canvas');
  qr.className = 'desktop-pairing-qr';
  qr.setAttribute('role', 'img');
  qr.setAttribute('aria-label', '手机配对二维码');
  const field = document.createElement('input');
  field.readOnly = true;
  field.setAttribute('aria-label', '一次性连接码');
  const info = document.createElement('p');
  info.setAttribute('role', 'status');
  const routeBox = document.createElement('details');
  routeBox.className = 'desktop-pairing-route';
  const routeSummary = document.createElement('summary');
  routeSummary.textContent = '直连路由（可选）';
  const routeHelp = document.createElement('p');
  routeHelp.textContent = '连接码经服务器转接。要优先直连，填写电脑在局域网或 tailnet 中的 SSH 路由和主机指纹。';
  const routeHost = document.createElement('input');
  routeHost.setAttribute('aria-label', '配对用 SSH 主机');
  routeHost.placeholder = '电脑的 SSH 主机或 IP';
  const routePort = document.createElement('input');
  routePort.type = 'number';
  routePort.min = '1';
  routePort.max = '65535';
  routePort.value = '22';
  routePort.setAttribute('aria-label', '配对用 SSH 端口');
  const routeUser = document.createElement('input');
  routeUser.setAttribute('aria-label', '配对用 SSH 用户');
  routeUser.placeholder = 'SSH 用户名';
  const routeHostKey = document.createElement('input');
  routeHostKey.setAttribute('aria-label', '配对用 SSH 主机指纹');
  routeHostKey.placeholder = 'SHA256:…';
  const loadRoute = button('读取直连路由', async () => {
    try {
      const response = await fetch('/chief/pairing-route', {
        method: 'POST', cache: 'no-store',
        headers: {'X-Reduction': '1', 'Content-Type': 'application/json'},
        body: '{}'
      });
      const data = await response.json();
      if (!response.ok || !data || !data.host) throw new Error('未配置直连路由');
      routeHost.value = data.host;
      routePort.value = String(data.port);
      routeUser.value = data.user;
      routeHostKey.value = data.hostKey || '';
      info.textContent = '已读取直连路由。';
    } catch (error) {
      info.textContent = error.message || '未能读取直连路由';
    }
  });
  routeBox.append(routeSummary, routeHelp, routeHost, routePort, routeUser, routeHostKey, loadRoute);
  let timer;
  let issuedAt;
  let view = 0;
  let pending = false;

  function clear() {
    clearTimeout(timer);
    issuedAt = null;
    field.value = '';
    field.hidden = copy.hidden = cancel.hidden = qr.hidden = true;
    qr.width = qr.height = 0;
  }
  function remaining(start) {
    return invitationLifetime - Math.max(Date.now() - start.wall, performance.now() - start.monotonic);
  }
  function checkExpiry() {
    if (!issuedAt) return;
    clearTimeout(timer);
    const left = remaining(issuedAt);
    if (left > 0) {
      timer = setTimeout(checkExpiry, left);
      return;
    }
    clear();
    info.textContent = '连接码已过期';
  }
  function routeFromFields() {
    const host = routeHost.value.trim();
    const user = routeUser.value.trim();
    const hostKey = routeHostKey.value.trim();
    if (!host && !user && !hostKey) return null;
    if (!host || !user || !hostKey) throw new Error('直连路由需要同时填写主机、用户和主机指纹');
    return {host, user, port: Number(routePort.value), hostKey};
  }
  function busy(value) {
    pending = value;
    create.disabled = replace.disabled = copy.disabled = cancel.disabled = value;
    box.setAttribute('aria-busy', String(value));
  }
  function isCurrent(requestView) {
    return dialog.open && view === requestView;
  }
  async function request(action, peer) {
    const response = await fetch('/chief/phone-invitation', {
      method: 'POST', cache: 'no-store',
      headers: {'X-Reduction': '1', 'Content-Type': 'application/json'},
      body: JSON.stringify({action, peer})
    });
    const data = await response.json();
    if (!response.ok) throw new Error(data.error || '连接码暂不可用');
    return data;
  }
  async function issue(action, peer) {
    if (pending || !dialog.open) return;
    const requestView = ++view;
    const started = {wall: Date.now(), monotonic: performance.now()};
    clear();
    busy(true);
    info.textContent = '正在生成连接码…';
    try {
      const data = await request(action, peer);
      if (!isCurrent(requestView)) return;
      if (remaining(started) <= 0) {
        info.textContent = '连接码已过期，请重新生成。';
        return;
      }
      const direct = routeFromFields();
      const offer = {library: data.library, relay: data.relay, direct};
      if (!offer.library || !offer.relay) throw new Error('请更新电脑端后重新出码');
      pairingQrPayload(data.code, offer);
      field.value = data.code;
      field.hidden = copy.hidden = cancel.hidden = false;
      // Keep the original typed-code path available on a host without Canvas.
      try { qr.hidden = !paintPairingQr(qr, data.code, offer); } catch { qr.width = qr.height = 0; }
      field.focus();
      field.select();
      const instruction = qr.hidden ? '将连接码粘贴到手机的「电脑连接」。' :
        '在手机的「电脑连接」中扫描二维码，或手动输入连接码。';
      const replacement = action === 'replace' ?
        '新手机兑换后，旧手机的资料库和 Assistant 授权失效。' : '';
      info.textContent = instruction + replacement + '五分钟内有效。';
      issuedAt = started;
      checkExpiry();
    } catch (error) {
      if (isCurrent(requestView)) info.textContent = error.message || '连接码暂不可用';
    } finally {
      busy(false);
    }
  }

  const create = button('连接手机并共享 Assistant 权限', () => issue('create'));
  const replace = button('替换已配对手机', () => {
    const peer = currentPeer();
    if (peer && window.confirm('新手机兑换后将接收这台电脑的卡片和已授权文件夹。旧手机将失去资料库和 Assistant 访问权限。生成替换码？')) {
      return issue('replace', peer);
    }
  });
  const copy = button('复制连接码', async () => {
    checkExpiry();
    const code = field.value;
    const requestView = view;
    if (!code || !isCurrent(requestView)) return;
    field.focus();
    field.select();
    try {
      await navigator.clipboard.writeText(code);
      if (isCurrent(requestView) && field.value === code) info.textContent = '已复制，请粘贴到手机的「电脑连接」。';
    } catch {
      if (isCurrent(requestView) && field.value === code) info.textContent = '已选中连接码，可以复制。';
    }
  });
  const cancel = button('作废连接码', async () => {
    if (pending || !dialog.open) return;
    const requestView = ++view;
    clear();
    busy(true);
    info.textContent = '正在作废连接码…';
    try {
      await request('cancel');
      if (isCurrent(requestView)) info.textContent = '连接码已作废';
    } catch (error) {
      if (isCurrent(requestView)) {
        cancel.hidden = false;
        info.textContent = (error.message || '连接码作废失败') + '，请重试。';
      }
    } finally {
      busy(false);
    }
  });
  const issueActions = document.createElement('div');
  issueActions.className = 'chief-actions';
  issueActions.append(create, replace);
  const codeActions = document.createElement('div');
  codeActions.className = 'chief-actions';
  codeActions.append(copy, cancel);
  clear();
  replace.hidden = true;
  box.append(routeBox, issueActions, qr, field, codeActions, info);
  dialog.append(box);
  document.addEventListener('visibilitychange', checkExpiry);
  window.addEventListener('pageshow', checkExpiry);
  dialog.addEventListener('close', () => {
    view++;
    clear();
    replace.hidden = true;
    info.textContent = '';
  });
  return () => {
    const requestView = view;
    return invitationPending => {
      if (!dialog.open) return;
      replace.hidden = !currentPeer();
      if (pending || !isCurrent(requestView)) return;
      if (invitationPending === true && cancel.hidden) {
        cancel.hidden = false;
        info.textContent = '有一个有效的连接码，可在这里作废。';
      } else if (invitationPending === false && !cancel.hidden) {
        clear();
        info.textContent = '连接码已失效';
      }
    };
  };
}
