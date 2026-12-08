/** Use the same form for scanning and typing, including its login and connection checks. */
export function mountPhonePairingScan(form, input, submit, status, onRoute = () => {}) {
  const scanner = /** @type {any} */ (window).ReductionPairScanner;
  const button = /** @type {HTMLButtonElement | null} */ (document.getElementById('scanDesktopPairingCode'));
  if (typeof scanner?.postMessage !== 'function' || !button) return;

  let pending;
  button.hidden = false;
  scanner.onmessage = event => {
    let reply;
    try { reply = JSON.parse(event.data); } catch { return; }
    if (!pending || reply?.id !== pending) return;
    pending = undefined;
    button.disabled = false;
    if (reply.result === 'ok' && typeof reply.code === 'string' &&
        reply.code.length === 32 && /^[0-9a-f]{32}$/.test(reply.code)) {
      if (submit.disabled) return;
      const route = reply.route;
      const accept = () => {
        if (submit.disabled) return;
        input.value = reply.code;
        form.requestSubmit(submit);
      };
      if (route && route.transport === 'ssh' && typeof route.host === 'string' &&
          typeof route.user === 'string' && typeof route.hostKey === 'string') {
        Promise.resolve(onRoute(route)).then(accept, error => {
          status.textContent = error?.message || '无法使用二维码中的 SSH 路由';
        });
      } else accept();
    } else if (reply.result !== 'cancelled') {
      status.textContent = reply.result === 'unavailable' ?
        '相机暂不可用，可以手动输入连接码。' : '二维码不是有效的电脑连接码。';
    }
  };
  button.addEventListener('click', () => {
    if (pending || submit.disabled) return;
    pending = crypto.randomUUID();
    button.disabled = true;
    try { scanner.postMessage(pending); }
    catch {
      pending = undefined;
      button.disabled = false;
      status.textContent = '相机暂不可用，可以手动输入连接码。';
    }
  });
}
