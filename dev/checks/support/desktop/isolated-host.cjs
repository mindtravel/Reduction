// Start a real Reduction desktop host with a disposable home and a loopback-only port.
const {spawn} = require('node:child_process');
const {once} = require('node:events');
const fs = require('node:fs/promises');
const net = require('node:net');
const path = require('node:path');
const {setTimeout: delay} = require('node:timers/promises');
const interop = require('./windows-interop.cjs');

const repo = path.resolve(__dirname, '../../../..');

function resolveJava(env) {
  const configured = env.REDUCTION_TEST_JAVA;
  if (configured) {
    return process.platform !== 'win32' && /^[A-Za-z]:[\\/]/.test(configured)
      ? interop.toPosixPath(configured) : configured;
  }
  if (process.platform !== 'win32' && env.REDUCTION_WINDOWS_JAVA_HOME) {
    const home = env.REDUCTION_WINDOWS_JAVA_HOME;
    const candidate = path.join(home, 'bin', 'java.exe');
    return /^[A-Za-z]:[\\/]/.test(home) ? interop.toPosixPath(candidate) : candidate;
  }
  return env.JAVA_HOME
    ? path.join(env.JAVA_HOME, 'bin', process.platform === 'win32' ? 'java.exe' : 'java') : 'java';
}

const java = resolveJava(process.env);
const windowsDistribution = interop.windowsJava(java);

async function openWindows(profile, library, env) {
  const config = path.join(profile, 'config');
  const data = path.join(profile, 'data');
  await fs.mkdir(config, {recursive:true});
  await fs.mkdir(data, {recursive:true});
  const relayDirectory = path.join(profile, '.interop');
  const relay = interop.prepareRelay(java, relayDirectory);
  const winProfile = interop.toWindowsPath(profile);
  if (winProfile.startsWith('\\\\')) {
    throw Error('The Windows host profile must live on the Windows filesystem: ' + profile);
  }
  const winRepo = interop.toWindowsPath(repo);
  let winLibrary = interop.toWindowsPath(library);
  let copiedLibrary = null;
  if (winLibrary.startsWith('\\\\')) {
    // A JAR loaded from a \\wsl.localhost path makes codeSource.toURI() carry an
    // authority, which WindowsPackage rejects. Run from a local Windows copy.
    const copy = path.join(profile, '.library');
    await fs.cp(library, copy, {recursive:true});
    winLibrary = interop.toWindowsPath(copy);
    copiedLibrary = copy;
  }
  const classes = env.REDUCTION_TEST_CLASSES
    ? env.REDUCTION_TEST_CLASSES.split(path.delimiter).map(value => interop.toWindowsPath(value)).join(';')
    : null;
  const classpath = [classes, path.win32.join(winLibrary, '*')].filter(Boolean).join(';');
  async function read(file) { try { return await fs.readFile(file, 'utf8'); } catch { return ''; } }
  async function cleanup() {
    await fs.rm(relayDirectory, {recursive:true, force:true});
    if (copiedLibrary) await fs.rm(copiedLibrary, {recursive:true, force:true});
  }
  let lastError;
  for (let attempt = 0; attempt < 4; attempt++) {
    const port = interop.freeWindowsPort();
    const stdoutFile = path.join(profile, 'host-' + attempt + '.stdout.log');
    const stderrFile = path.join(profile, 'host-' + attempt + '.stderr.log');
    let pid;
    try {
      pid = interop.launchWindows({
        file: interop.toWindowsPath(java),
        args: ['-Duser.home=' + winProfile, '-cp', classpath,
          'com.mindtravel.reduction.app.desktophost.DesktopEntryKt', String(port)],
        cwd: winRepo,
        env: {
          REDUCTION_ROOT: winRepo,
          REDUCTION_CONFIG_DIR: path.win32.join(winProfile, 'config'),
          REDUCTION_DATA_DIR: path.win32.join(winProfile, 'data'),
          USERPROFILE: winProfile,
          APPDATA: winProfile,
          LOCALAPPDATA: winProfile,
          HOME: winProfile
        },
        stdout: interop.toWindowsPath(stdoutFile),
        stderr: interop.toWindowsPath(stderrFile)
      });
    } catch (error) {
      lastError = error;
      continue;
    }
    let log = '', stderr = '', bridge;
    const base = 'http://127.0.0.1:' + port;
    try {
      // Wait for the Windows host to bind its own port before bridging it. If the
      // WSL listener came first, WSL's localhost forwarder would take the Windows
      // port and the host could not bind it.
      const until = Date.now() + 90000;
      let checked = Date.now();
      let ready = false;
      while (Date.now() < until) {
        log = await read(stdoutFile);
        stderr = await read(stderrFile);
        if (log.includes('http://localhost:' + port)) { ready = true; break; }
        if (/Exception in thread|BindException|已停止启动|已被占用/.test(log + stderr)) {
          throw Error('Host exited before startup: ' + log + stderr);
        }
        if (Date.now() - checked > 2000) {
          checked = Date.now();
          if (interop.processState(pid, winProfile) !== 'ours') {
            throw Error('Host exited before startup: ' + log + stderr);
          }
        }
        await delay(100);
      }
      if (!ready) throw Error('Host startup timeout: ' + log + stderr);
      bridge = await interop.bridgePort(java, relay, port);
      if (!(await fetch(base, {signal: AbortSignal.timeout(4000)})).ok) {
        throw Error('Host did not answer: ' + log + stderr);
      }
      let launchError, shutdown, closing;
      function close() {
        return closing ??= (async () => {
          shutdown = await interop.stopOwned(pid, winProfile);
          await bridge.close();
          await cleanup();
        })();
      }
      return {base, pid, port, windows:true,
        close, diagnostics() {
          return {pid, exitCode:null, signalCode:null, ready, port, windows:true,
            launchError:launchError?.message, stderr, lastLog:log, shutdown};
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
    } catch (error) {
      lastError = error;
      if (bridge) await bridge.close().catch(() => {});
      await interop.stopOwned(pid, winProfile);
      continue;
    }
  }
  await cleanup();
  throw lastError || Error('Could not start the Windows host');
}

async function open(profile, library = process.env.REDUCTION_TEST_LIBRARY || path.join(repo, 'platform/windows/build/install/reduction/lib'), env = process.env) {
  if (windowsDistribution) return openWindows(profile, library, env);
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

module.exports = {open, java, windowsDistribution};
