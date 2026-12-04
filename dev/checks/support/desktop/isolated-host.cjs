// Start a real Reduction desktop host with a disposable home and a loopback-only port.
const {spawn} = require('node:child_process');
const {once} = require('node:events');
const fs = require('node:fs/promises');
const net = require('node:net');
const path = require('node:path');
const {setTimeout: delay} = require('node:timers/promises');

const repo = path.resolve(__dirname, '../../../..');
const java = process.env.REDUCTION_TEST_JAVA || (process.env.JAVA_HOME
  ? path.join(process.env.JAVA_HOME, 'bin', process.platform === 'win32' ? 'java.exe' : 'java') : 'java');

async function open(profile, library = process.env.REDUCTION_TEST_LIBRARY || path.join(repo, 'platform/windows/build/install/reduction/lib'), env = process.env) {
  const probe = net.createServer().listen(0, '127.0.0.1');
  await once(probe, 'listening');
  const port = probe.address().port;
  await new Promise(resolve => probe.close(resolve));
  const base = 'http://127.0.0.1:' + port;
  const config = path.join(profile, 'config');
  const classpath = [env.REDUCTION_TEST_CLASSES, path.join(library, '*')].filter(Boolean).join(path.delimiter);
  const child = spawn(java, ['-Duser.home=' + profile, '-cp', classpath,
    'com.mindtravel.reduction.app.desktophost.DesktopEntryKt', String(port)], {
    cwd: repo, windowsHide: true, stdio: ['ignore', 'pipe', 'pipe'],
    env: {...env, DEEPSEEK_API_KEY: '', REDUCTION_ROOT: repo, REDUCTION_CONFIG_DIR: config,
      REDUCTION_DATA_DIR: path.join(profile, 'data')}
  });
  let log = '', stderr = '', ready = false, launchError;
  child.stdout.on('data', chunk => {
    log = (log + chunk).slice(-8000);
    if (log.includes('http://localhost:' + port)) ready = true;
  });
  child.stderr.on('data', chunk => { log = (log + chunk).slice(-8000); stderr = (stderr + chunk).slice(-65536); });
  child.once('error', error => { launchError = error; });
  const exited = new Promise(resolve => child.once('close', resolve));
  async function close() {
    if (child.pid && child.exitCode === null && child.signalCode === null) {
      child.kill();
      const force = setTimeout(() => child.kill('SIGKILL'), 5000);
      try { await exited; } finally { clearTimeout(force); }
    } else {
      await exited;
    }
  }
  try {
    const until = Date.now() + 25000;
    while (Date.now() < until) {
      if (launchError) throw launchError;
      if (child.exitCode !== null || child.signalCode !== null) throw Error('Host exited before startup: ' + log);
      // Only issue requests after this child confirmed it bound this port.
      if (ready && (await fetch(base, {signal: AbortSignal.timeout(4000)})).ok) {
        return {base, close, diagnostics() {
          return {pid:child.pid,exitCode:child.exitCode,signalCode:child.signalCode,ready,
            launchError:launchError?.message,stderr,lastLog:log};
        }, async post(route, payload) {
          const headers = {'X-Reduction': '1', 'Content-Type': 'application/json'};
          if (route.startsWith('/assistant/')) {
            const credential = await fs.readFile(path.join(config, 'assistant-' + port + '.header'), 'utf8');
            headers.Authorization = credential.trim().slice('Authorization: '.length);
          }
          const response = await fetch(base + route, {method: 'POST', headers, body: JSON.stringify(payload)});
          const value = await response.json();
          if (response.status !== 200) throw Error(route + ' HTTP ' + response.status + ': ' + JSON.stringify(value));
          return value;
        }, async call(method, args) { return (await this.post('/bridge/' + method, args)).result; }};
      }
      await delay(100);
    }
    throw Error('Host startup timeout: ' + log);
  } catch (error) {
    await close();
    throw error;
  }
}

module.exports = {open, java};
