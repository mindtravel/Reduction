import qrcode from '../../../vendor/qrcode-generator/qrcode.mjs';

export function pairingQrPayload(code) {
  if (typeof code !== 'string' || code.length !== 32 || !/^[0-9a-f]{32}$/.test(code)) {
    throw new TypeError('无效的手机配对连接码');
  }
  return 'reduction:pair:v1:' + code;
}

export function paintPairingQr(canvas, code) {
  const qr = qrcode(0, 'M');
  qr.addData(pairingQrPayload(code), 'Byte');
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
