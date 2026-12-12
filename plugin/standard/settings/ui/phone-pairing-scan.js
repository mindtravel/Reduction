/** Use the same form for scanning and typing; the native scanner returns the common pairing offer. */
export function mountPhonePairingScan(form, input, submit, status, onOffer) {
  const scanner = /** @type {any} */ (window).ReductionPairScanner;
  const button = /** @type {HTMLButtonElement | null} */ (document.getElementById('scanDesktopPairingCode'));
  if (typeof scanner?.postMessage !== 'function' || !button) return;

  let pending;
  button.hidden = false;
  scanner.onmessage = async event => {
    let reply;
    try { reply = JSON.parse(event.data); } catch { return; }
    if (!pending || reply?.id !== pending) return;
    pending = undefined;
    button.disabled = false;
    if (reply.result === 'ok' && typeof reply.code === 'string' &&
        reply.code.length === 32 && /^[0-9a-f]{32}$/.test(reply.code)) {
      if (submit.disabled) return;
      const offer = reply.transport === 'tailscale' && reply.route?.transport === 'tailscale' ?
        {code: reply.code, transport: 'tailscale', route: reply.route} :
        {code: reply.code, transport: 'cloud'};
      try {
        await onOffer?.(offer);
      } catch (error) {
        status.textContent = error.message || '二维码路由无效。';
        return;
      }
      input.value = reply.code;
      form.requestSubmit(submit);
    } else if (reply.result !== 'cancelled') {
      status.textContent = reply.result === 'unavailable' ?
        '相机暂不可用，可以手动输入连接码。' : '二维码不是有效的电脑配对码。';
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
