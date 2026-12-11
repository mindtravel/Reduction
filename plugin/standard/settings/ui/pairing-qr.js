import qrcode from '../../../vendor/qrcode-generator/qrcode.mjs';

function directValue(direct) {
  if (direct === null || direct === undefined) return null;
  if (typeof direct !== 'object') throw new TypeError('无效的手机直连路由');
  const host = typeof direct.host === 'string' ? direct.host.trim() : '';
  const user = typeof direct.user === 'string' ? direct.user.trim() : '';
  const hostKey = typeof direct.hostKey === 'string' ? direct.hostKey.trim() : '';
  const port = Number(direct.port);
  if (!host || host.length > 253 || /[\x00-\x1f\x7f-\x9f]/.test(host) ||
      !user || user.length > 128 || /[\x00-\x1f\x7f-\x9f]/.test(user) ||
      !Number.isInteger(port) || port < 1 || port > 65535 ||
      !/^SHA256:[A-Za-z0-9+/]{43}=?$/.test(hostKey)) {
    throw new TypeError('无效的手机直连路由');
  }
  return {host, port, user, hostKey};
}

function base64Url(value) {
  const bytes = new TextEncoder().encode(value);
  let binary = '';
  for (const byte of bytes) binary += String.fromCharCode(byte);
  return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

export function pairingQrPayload(code, {library, relay, direct = null} = {}) {
  if (typeof code !== 'string' || code.length !== 32 || !/^[0-9a-f]{32}$/.test(code)) {
    throw new TypeError('无效的手机配对连接码');
  }
  if (typeof library !== 'string' || !/^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$/.test(library)) {
    throw new TypeError('无效的电脑个人库标识');
  }
  const base = typeof relay === 'string' ? relay.trim().replace(/\/+$/, '') : '';
  if (!base.startsWith('https://') || base.length > 512 || /\s/.test(base)) {
    throw new TypeError('无效的转接地址');
  }
  const route = directValue(direct);
  const value = {version: 3, code, library, relay: base};
  if (route) value.direct = route;
  return 'reduction:pair:v3:' + base64Url(JSON.stringify(value));
}

export function paintPairingQr(canvas, code, offer = {}) {
  const qr = qrcode(0, 'M');
  qr.addData(pairingQrPayload(code, offer), 'Byte');
  qr.make();
  const modulePixels = 6;
  const borderModules = 4;
  const count = qr.getModuleCount();
  const size = (count + 2 * borderModules) * modulePixels;
  canvas.width = canvas.height = size;
  const ctx = canvas.getContext('2d', {alpha: false});
  if (!ctx) return false;
  ctx.fillStyle = '#fff';
  ctx.fillRect(0, 0, size, size);
  ctx.fillStyle = '#000';
  for (let row = 0; row < count; row++) {
    for (let column = 0; column < count; column++) {
      if (!qr.isDark(row, column)) continue;
      ctx.fillRect((column + borderModules) * modulePixels, (row + borderModules) * modulePixels,
        modulePixels, modulePixels);
    }
  }
  return true;
}
