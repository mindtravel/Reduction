import assert from 'node:assert/strict';
import test from 'node:test';
import { pairingQrPayload } from '../../../../../build/generated/webAssets/js/features/settings/pairing-qr.js';

const code = '0123456789abcdef'.repeat(2);
const route = {
  transport: 'ssh', host: 'pc.example.test', port: 2222,
  user: 'owner', hostKey: 'SHA256:' + 'A'.repeat(43) + '='
};

test('a v1 QR carries only the one-time code', () => {
  assert.equal(pairingQrPayload(code), 'reduction:pair:v1:' + code);
});

test('a v2 QR carries the SSH route without credentials', () => {
  const payload = pairingQrPayload(code, route);
  assert.match(payload, /^reduction:pair:v2:[A-Za-z0-9_-]+$/);
  const decoded = JSON.parse(Buffer.from(payload.slice('reduction:pair:v2:'.length), 'base64url'));
  assert.deepEqual(decoded, {code, ...route});
});

test('a partial or unsafe route is refused', () => {
  for (const invalid of [
    { ...route, host: '' },
    { ...route, user: '' },
    { ...route, hostKey: 'not-a-fingerprint' },
    { ...route, port: 0 },
    { ...route, transport: 'account' }
  ]) assert.throws(() => pairingQrPayload(code, invalid), TypeError);
});
