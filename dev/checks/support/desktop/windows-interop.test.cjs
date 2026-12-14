// The WSL→Windows relay must not drop a response when the caller half-closes.
//
// The DevTools bridge carries one long-lived interactive connection per browser,
// and other WSL callers may send a request and then half-close. Node's server
// default (allowHalfOpen:false) used to end the writable side the moment the
// caller's FIN arrived, so the served bytes were lost and the peer hung waiting
// for a response that could never come. This pins the relay's contract down
// against a real Windows host. It skips where no Windows host is configured.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const net = require('node:net');
const os = require('node:os');
const path = require('node:path');
const fixture = require('./isolated-host.cjs');
const interop = require('./windows-interop.cjs');

const repo = path.resolve(__dirname, '../../../..');
const hostEnvironment = profile => {
  const keys = ['PATH','Path','SystemRoot','WINDIR','SystemDrive','ComSpec','PATHEXT','LANG','LC_ALL','JAVA_HOME','TMP','TEMP','TMPDIR'];
  const env = Object.fromEntries(keys.filter(key => process.env[key]).map(key => [key, process.env[key]]));
  return {...env, HOME:profile, USERPROFILE:profile, APPDATA:profile, LOCALAPPDATA:profile,
    XDG_CONFIG_HOME:path.join(profile,'config'), XDG_DATA_HOME:path.join(profile,'data')};
};

// Read until the peer ends; a half-closed HTTP/1.0-style request must still get
// the complete body before the relay ends the connection.
function request(port, {halfClose}) {
  return new Promise((resolve, reject) => {
    const socket = net.connect(port, '127.0.0.1', () => {
      socket.write('GET / HTTP/1.1\r\nHost: 127.0.0.1:' + port + '\r\nConnection: close\r\n\r\n');
      if (halfClose) socket.end();
    });
    let data = '';
    socket.setEncoding('utf8');
    socket.on('data', chunk => { data += chunk; });
    socket.on('end', () => resolve(data));
    socket.on('error', reject);
  });
}

function bodyOf(text) {
  const end = text.indexOf('\r\n\r\n');
  assert.ok(end > 0, 'response has no header terminator: ' + JSON.stringify(text.slice(0, 60)));
  const header = text.slice(0, end);
  const status = /HTTP\/1\.1 (\d+)/.exec(header);
  const length = /Content-Length: (\d+)/i.exec(header);
  assert.ok(status && status[1] === '200', 'expected 200, got ' + (status && status[1]));
  assert.ok(length, 'response has no Content-Length');
  const body = text.slice(end + 4);
  assert.equal(Buffer.byteLength(body), Number(length[1]), 'response body is truncated');
  return body;
}

test('the Windows relay returns the full response when the caller half-closes', {
  skip: fixture.windowsDistribution ? false : 'needs the Windows desktop host (set REDUCTION_WINDOWS_JAVA_HOME)',
  timeout: 180000,
}, async () => {
  const scratch = interop.windowsScratch().posix;
  await fs.mkdir(scratch, {recursive:true});
  const home = await fs.mkdtemp(path.join(scratch, 'interop-test-'));
  const profile = path.join(home, 'host');
  let host;
  try {
    host = await fixture.open(profile, path.join(repo, 'platform/windows/build/install/reduction/lib'), hostEnvironment(profile));
    const normal = bodyOf(await request(host.port, {halfClose:false}));
    assert.match(normal, /<html/i, 'expected the desktop page');
    // Three new connections in a row: each one must get its own relay.
    for (let attempt = 0; attempt < 3; attempt++) {
      const body = bodyOf(await request(host.port, {halfClose:true}));
      assert.equal(body, normal, 'half-closed connection ' + attempt + ' differs from the direct response');
    }
  } finally {
    if (host) await host.close();
    await fs.rm(home, {recursive:true, force:true});
  }
});
