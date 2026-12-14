// Drive Windows-only services from a WSL Node process.
//
// WSL2 in NAT mode cannot open a connection to a Windows loopback listener, but
// Windows can reach a WSL loopback listener. Each bridge below therefore listens
// on the same numeric loopback port in both namespaces: the Windows service binds
// it on Windows, and a tiny Windows-side relay (launched through interop stdio)
// connects to it. Windows-side callers use the Windows port directly, so the
// host still sees its own listener port in Host/Origin; WSL callers use the WSL
// port of the same number.
const {spawn, execFileSync} = require('node:child_process');
const fs = require('node:fs');
const net = require('node:net');
const path = require('node:path');
const {setTimeout: delay} = require('node:timers/promises');

// One relay process carries one TCP connection; each direction has its own pump.
const RELAY_SOURCE = `import java.io.*;
import java.net.*;
public class Relay {
  public static void main(String[] args) throws Exception {
    System.err.println("RELAY_PID " + ProcessHandle.current().pid());
    System.err.flush();
    try (Socket socket = new Socket(InetAddress.getByName("127.0.0.1"), Integer.parseInt(args[0]))) {
      Thread up = new Thread(() -> {
        try {
          new FileInputStream(FileDescriptor.in).transferTo(socket.getOutputStream());
          socket.shutdownOutput();
        } catch (IOException error) {
          // Surfaced by spawnRelay; a swallowed error here is an invisible lost connection.
          System.err.println("RELAY_UP_ERROR " + error.getClass().getSimpleName() + ": " + error.getMessage());
        }
      });
      up.setDaemon(true);
      up.start();
      OutputStream out = new FileOutputStream(FileDescriptor.out);
      socket.getInputStream().transferTo(out);
      out.flush();
    }
  }
}
`;

const isWindows = process.platform === 'win32';
const quote = value => "'" + String(value).replaceAll("'", "''") + "'";

function windowsJava(java) {
  return !isWindows && typeof java === 'string' && /\.exe$/i.test(java);
}

function toWindowsPath(value) {
  return execFileSync('wslpath', ['-w', path.resolve(value)], {encoding: 'utf8'}).trim();
}

function toPosixPath(value) {
  return execFileSync('wslpath', ['-u', value], {encoding: 'utf8'}).trim();
}

let scratch;

// The Windows Java selector binds an AF_UNIX socket under USERPROFILE. Keep the
// disposable profile short and outside the virtualized AppData temp directory.
function windowsScratch() {
  if (scratch) return scratch;
  const win = powershell(`$p=Join-Path ([Environment]::GetFolderPath('UserProfile')) '.cache';`
    + `[IO.Directory]::CreateDirectory($p) | Out-Null;[Console]::Out.Write($p)`).trim().replace(/\\+$/, '');
  scratch = {win, posix: toPosixPath(win)};
  return scratch;
}

function powershell(script, timeout = 30000) {
  return execFileSync('powershell.exe', ['-NoProfile', '-NonInteractive', '-EncodedCommand',
    Buffer.from("$ProgressPreference='SilentlyContinue'\n" + script, 'utf16le').toString('base64')],
    {encoding: 'utf8', timeout});
}

function freeWindowsPort() {
  const output = powershell(`$l=[Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback,0);$l.Start();`
    + `$p=$l.LocalEndpoint.Port;$l.Stop();[Console]::Out.Write($p)`);
  const port = Number(output.trim());
  if (!Number.isInteger(port) || port <= 0) throw Error('Windows did not report a free loopback port');
  return port;
}

function prepareRelay(java, directory) {
  const source = path.join(directory, 'src', 'Relay.java');
  const classes = path.join(directory, 'classes');
  fs.mkdirSync(path.dirname(source), {recursive: true});
  fs.mkdirSync(classes, {recursive: true});
  fs.writeFileSync(source, RELAY_SOURCE);
  const marker = toWindowsPath(directory);
  try {
    const javac = path.join(path.dirname(java), 'javac.exe');
    if (!fs.existsSync(javac)) throw Error('javac is unavailable');
    execFileSync(javac, ['-d', toWindowsPath(classes), toWindowsPath(source)],
      {timeout: 60000, stdio: 'ignore'});
    return {classes: toWindowsPath(classes), source: null, marker};
  } catch {
    // Running a source file needs no compiler and keeps the bridge usable on a JRE.
    return {classes: null, source: toWindowsPath(source), marker};
  }
}

function spawnRelay(java, relay, port) {
  const args = relay.classes
    ? ['-cp', relay.classes, 'Relay', String(port)] : [relay.source, String(port)];
  const child = spawn(java, args, {stdio: ['pipe', 'pipe', 'pipe'], windowsHide: true});
  const state = {child, winPid: null, exited: false, marker: relay.marker, stderr: '', spawnError: null};
  child.stderr.setEncoding('utf8');
  child.stderr.on('data', chunk => {
    state.stderr = (state.stderr + chunk).slice(-4096);
    const match = /RELAY_PID (\d+)/.exec(state.stderr);
    if (match && state.winPid === null) state.winPid = Number(match[1]);
    for (const line of chunk.split(/\r?\n/)) {
      // Keep a relay failure visible instead of swallowing it with the stream.
      if (line.startsWith('RELAY_UP_ERROR')) process.stderr.write('windows-interop: ' + line + '\n');
    }
  });
  child.on('error', error => { state.spawnError = error; });
  child.on('close', () => { state.exited = true; });
  return state;
}

function processState(pid, marker) {
  if (!Number.isInteger(pid)) return 'gone';
  try {
    return powershell(`$p=Get-CimInstance Win32_Process -Filter "ProcessId=${pid}";`
      + `if(-not $p){[Console]::Out.Write('gone')}`
      + `elseif($p.CommandLine -and $p.CommandLine.Contains(${quote(marker)})){[Console]::Out.Write('ours')}`
      + `else{[Console]::Out.Write('other')}`).trim();
  } catch {
    return 'gone';
  }
}

// End only the exact process we recorded, after confirming it is still ours.
// A PID that already exited (or was reused) is left alone.
async function stopOwned(pid, marker) {
  if (!Number.isInteger(pid)) return {pid, state: 'none'};
  for (let attempt = 0; attempt < 10; attempt++) {
    const state = processState(pid, marker);
    if (state !== 'ours') return {pid, state: 'gone'};
    try { execFileSync('taskkill.exe', ['/PID', String(pid), '/T', '/F'], {stdio: 'ignore'}); } catch {}
    await delay(200);
  }
  return {pid, state: processState(pid, marker) === 'ours' ? 'alive' : 'gone'};
}

// Bind a WSL listener on the same port the Windows service already owns. WSL's
// localhost forwarder skips a port Windows is using, so the two listeners stay
// separate: Windows callers reach the service, WSL callers reach this relay.
async function bridgePort(java, relay, port) {
  const sockets = new Set();
  const relays = [];
  // allowHalfOpen keeps the writable side alive after the caller sends FIN: an HTTP
  // client that half-closes once its request is complete must still receive the
  // response. With Node's default, the response side ended immediately and the
  // served bytes were lost (windows-interop.test.cjs pins this down).
  const server = net.createServer({allowHalfOpen: true}, socket => {
    let state;
    try { state = spawnRelay(java, relay, port); }
    catch { socket.destroy(); return; }
    relays.push(state);
    sockets.add(socket);
    let finished = false;
    // End the writable side only once the relay has flushed its last bytes; a bare
    // destroy here truncates the tail of a half-closed response.
    const finish = () => {
      if (finished) return;
      finished = true;
      try { socket.end(); } catch {}
    };
    const close = () => {
      sockets.delete(socket);
      try { state.child.stdin.end(); } catch {}
      setTimeout(() => { if (!state.exited) { try { state.child.kill(); } catch {} } }, 250).unref();
    };
    // A failed write in either direction is a real connection failure. Once the
    // relay has exited, its stdout is finished and the drain path owns the socket.
    socket.on('error', () => socket.destroy());
    state.child.stdin.on('error', () => { if (!state.exited) socket.destroy(); });
    state.child.stdout.on('error', () => { if (!state.exited) socket.destroy(); });
    socket.on('close', close);
    state.child.on('close', finish);
    // Client → relay: end the relay's stdin on the caller's FIN so the target sees
    // the half-close, but keep the socket writable so the response can still return.
    socket.pipe(state.child.stdin);
    state.child.stdout.pipe(socket, {end: false});
    state.child.stdout.on('end', finish);
  });
  const error = await new Promise(resolve => {
    server.once('error', resolve);
    server.listen(port, '127.0.0.1', () => resolve(null));
  });
  if (error) throw error;
  return {
    port,
    async close() {
      for (const socket of sockets) socket.destroy();
      if (server.listening) await new Promise(resolve => server.close(resolve));
      for (const state of relays) {
        try { state.child.stdin.end(); } catch {}
        if (state.winPid !== null) await stopOwned(state.winPid, relay.marker);
        if (!state.exited) { try { state.child.kill(); } catch {} }
      }
    }
  };
}

// Start a detached Windows process and return its own Windows PID. The launcher
// writes the PID to a file and its stdio is ignored, so a child that briefly
// inherits a handle cannot hold Node's pipe open.
function launchWindows({file, args, cwd, env = {}, stdout, stderr, timeout = 30000}) {
  const command = args.map(value => '"' + String(value).replaceAll('"', '\\"') + '"').join(' ');
  const pidFile = stdout + '.pid';
  const script = `$ErrorActionPreference='Stop'\n$ProgressPreference='SilentlyContinue'\n$env:DEEPSEEK_API_KEY=''\n`
    + `$p=Start-Process -FilePath ${quote(file)} -ArgumentList ${quote(command)} `
    + `-WorkingDirectory ${quote(cwd)} -WindowStyle Hidden -PassThru `
    + `-RedirectStandardOutput ${quote(stdout)} -RedirectStandardError ${quote(stderr)}\n`
    + `[IO.File]::WriteAllText(${quote(pidFile)}, "$($p.Id)")`;
  const forwarded = Object.keys(env);
  const fork = {...process.env, ...env, WSLENV: forwarded.join(':')};
  const readPid = () => {
    try {
      const pid = Number(fs.readFileSync(toPosixPath(pidFile), 'utf8').trim());
      return Number.isInteger(pid) && pid > 0 ? pid : null;
    } catch { return null; }
  };
  try {
    execFileSync('powershell.exe', ['-NoProfile', '-NonInteractive', '-EncodedCommand',
      Buffer.from(script, 'utf16le').toString('base64')], {stdio: 'ignore', timeout, env: fork});
  } catch (error) {
    // A detached child can outlive the launcher's own stdio; trust a written PID.
    const pid = readPid();
    if (pid) return pid;
    throw error;
  }
  const pid = readPid();
  if (!pid) throw Error('Windows launcher did not report a PID');
  return pid;
}

module.exports = {windowsJava, toWindowsPath, toPosixPath, windowsScratch,
  freeWindowsPort, prepareRelay, bridgePort, launchWindows, stopOwned, processState};
