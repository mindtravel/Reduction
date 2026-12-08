import qrcode from '../../../vendor/qrcode-generator/qrcode.mjs';

function routeValue(route) {
  if (route === null || route === undefined) return null;
  if (typeof route !== 'object' || route.transport !== 'ssh') throw new TypeError('无效的手机配对路由');
  const host = typeof route.host === 'string' ? route.host.trim() : '';
  const user = typeof route.user === 'string' ? route.user.trim() : '';
  const hostKey = typeof route.hostKey === 'string' ? route.hostKey.trim() : '';
  const port = Number(route.port);
  if (!host || host.length > 253 || /[\x00-\x1f\x7f-\x9f]/.test(host) ||
      !user || user.length > 128 || /[\x00-\x1f\x7f-\x9f]/.test(user) ||
      !Number.isInteger(port) || port < 1 || port > 65535 ||
      !/^SHA256:[A-Za-z0-9+/]{43}=?$/.test(hostKey)) {
    throw new TypeError('无效的手机配对路由');
  }
  return {transport: 'ssh', host, port, user, hostKey};
}

function base64Url(value) {
  const bytes = new TextEncoder().encode(value);
  let binary = '';
  for (const byte of bytes) binary += String.fromCharCode(byte);
  return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

export function pairingQrPayload(code, route = null) {
  if (typeof code !== 'string' || code.length !== 32 || !/^[0-9a-f]{32}$/.test(code)) {
    throw new TypeError('无效的手机配对连接码');
  }
  const target = routeValue(route);
  if (!target) return 'reduction:pair:v1:' + code;
  return 'reduction:pair:v2:' + base64Url(JSON.stringify({code, ...target}));
}

export function paintPairingQr(canvas, code, route = null) {
  const qr = qrcode(0, 'M');
  qr.addData(pairingQrPayload(code, route), 'Byte');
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
