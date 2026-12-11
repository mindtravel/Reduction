/** Use the native scanner; it returns the version 3 pairing offer that the phone then redeems. */
export function mountPhonePairingScan(form, button, status, onOffer) {
  const scanner = /** @type {any} */ (window).ReductionPairScanner;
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
        reply.code.length === 32 && /^[0-9a-f]{32}$/.test(reply.code) &&
        typeof reply.library === 'string' && typeof reply.relay === 'string') {
      if (button.disabled) return;
      const offer = {code: reply.code, library: reply.library, relay: reply.relay, direct: reply.direct ?? null};
      try {
        await onOffer?.(offer);
      } catch (error) {
        status.textContent = error.message || '二维码路由无效。';
        return;
      }
      form.requestSubmit();
    } else if (reply.result === 'outdated') {
      status.textContent = '请更新电脑端后重新出码';
    } else if (reply.result !== 'cancelled') {
      status.textContent = reply.result === 'unavailable' ?
        '相机暂不可用，请稍后重试。' : '二维码不是有效的电脑配对码。';
    }
  };
  button.addEventListener('click', () => {
    if (pending || button.disabled) return;
    pending = crypto.randomUUID();
    button.disabled = true;
    try { scanner.postMessage(pending); }
    catch {
      pending = undefined;
      button.disabled = false;
      status.textContent = '相机暂不可用，请稍后重试。';
    }
  });
}
