import assert from 'node:assert/strict';
import test from 'node:test';
import { pairingQrPayload } from '../../../../../build/generated/webAssets/js/features/settings/pairing-qr.js';

const code = '0123456789abcdef'.repeat(2);
const library = '2bc35c29-e3c1-4356-816f-f350c9cf6729';
const relay = 'https://ai.example.test/Reduction/account/api';
const direct = {
  host: 'pc.example.test', port: 2222,
  user: 'owner', hostKey: 'SHA256:' + 'A'.repeat(43) + '='
};

test('a relay QR carries the code, library and server base without an account', () => {
  const payload = pairingQrPayload(code, {library, relay});
  assert.match(payload, /^reduction:pair:v3:[A-Za-z0-9_-]+$/);
  const decoded = JSON.parse(Buffer.from(payload.slice('reduction:pair:v3:'.length), 'base64url'));
  assert.deepEqual(decoded, {version: 3, code, library, relay});
});

test('an optional direct route is carried alongside the relay', () => {
  const payload = pairingQrPayload(code, {library, relay, direct});
  const decoded = JSON.parse(Buffer.from(payload.slice('reduction:pair:v3:'.length), 'base64url'));
  assert.deepEqual(decoded, {version: 3, code, library, relay, direct});
});

test('a partial, unsafe or legacy route is refused', () => {
  for (const invalid of [
    {...direct, host: ''},
    {...direct, user: ''},
    {...direct, hostKey: 'not-a-fingerprint'},
    {...direct, port: 0},
    {library, relay: 'http://relay.example.test'},
    {library: '', relay}
  ]) assert.throws(() => pairingQrPayload(code, invalid), TypeError);
  assert.throws(() => pairingQrPayload(code, {}), TypeError);
});
