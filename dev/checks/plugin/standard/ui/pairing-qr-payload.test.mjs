import {importSource} from '../../../support/browser/source-modules.mjs';
import assert from 'node:assert/strict';
import test from 'node:test';
const { pairingQrPayload } = await importSource('js/features/settings/pairing-qr.js');

const code = '0123456789abcdef'.repeat(2);
const route = {
  transport: 'tailscale', host: 'pc.example.test', port: 2222,
  user: 'owner', hostKey: 'SHA256:' + 'A'.repeat(43) + '='
};

test('a relay QR carries the one-time code without an account or SSH route', () => {
  const payload = pairingQrPayload(code);
  assert.match(payload, /^reduction:pair:v2:[A-Za-z0-9_-]+$/);
  const decoded = JSON.parse(Buffer.from(payload.slice('reduction:pair:v2:'.length), 'base64url'));
  assert.deepEqual(decoded, {version: 2, code, transport: 'relay'});
});

test('a Tailscale QR carries the route without credentials', () => {
  const payload = pairingQrPayload(code, route);
  const decoded = JSON.parse(Buffer.from(payload.slice('reduction:pair:v2:'.length), 'base64url'));
  assert.deepEqual(decoded, {version: 2, code, ...route});
});

test('a partial or unsafe route is refused', () => {
  for (const invalid of [
    { ...route, host: '' },
    { ...route, user: '' },
    { ...route, hostKey: 'not-a-fingerprint' },
    { ...route, port: 0 },
    { ...route, transport: 'ssh' },
    { ...route, transport: 'account' }
  ]) assert.throws(() => pairingQrPayload(code, invalid), TypeError);
});
