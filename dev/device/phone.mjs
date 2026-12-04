// The one way this project reaches a phone over adb.
// Behaviour and edge numbers: docs/platform/android/phone-link.md.
import {spawnSync} from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import {fileURLToPath, pathToFileURL} from 'node:url';

const repository = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..');
const POWERSHELL = '/mnt/c/Windows/System32/WindowsPowerShell/v1.0/powershell.exe';

export function readConfig(root = repository, environment = process.env) {
  const shared = JSON.parse(fs.readFileSync(path.join(root, 'dev/device/phone.json'), 'utf8'));
  const localFile = path.join(root, 'dev/local/phone.json');
  const local = fs.existsSync(localFile) ? JSON.parse(fs.readFileSync(localFile, 'utf8')) : {};
  const sdk = environment.ANDROID_SDK_ROOT || environment.ANDROID_HOME;
  const candidates = [local.adb, ...(sdk ? [path.join(sdk, 'platform-tools/adb.exe'), path.join(sdk, 'platform-tools/adb')] : [])];
  return {...shared, serial: local.serial || '', adb: candidates.find(file => file && fs.existsSync(file)) ?? null};
}

/** The environment adb must run in; from WSL the backend choice has to be forwarded to Windows explicitly. */
export function adbEnvironment(config, environment = process.env) {
  const forwarded = new Set((environment.WSLENV ?? '').split(':').filter(Boolean));
  forwarded.add('ADB_LIBUSB');
  return {...environment, ADB_LIBUSB: config.usbBackend === 'libusb' ? '1' : '0', WSLENV: [...forwarded].join(':')};
}

export function parseDevices(text) {
  return text.split(/\r?\n/).slice(1).map(line => /^(\S+)\s+(device|unauthorized|offline|no permissions)\b/.exec(line.trim()))
    .filter(Boolean).map(match => ({serial: match[1], status: match[2]}));
}

/** The real machine: runs adb and asks the operating system whether it sees a debugging interface. */
export function systemHost(config, environment = process.env) {
  const run = args => {
    const result = spawnSync(config.adb, ['-P', String(config.port), ...args],
      {env: adbEnvironment(config, environment), encoding: 'utf8', timeout: 60000, windowsHide: true});
    return {status: result.status, text: (result.stdout ?? '') + (result.stderr ?? '')};
  };
  return {
    hasAdb: () => Boolean(config.adb),
    devices: () => parseDevices(run(['devices', '-l']).text),
    restart: () => { run(['kill-server']); run(['start-server']); },
    adb: run,
    /** true or false when the system can tell; null when it cannot be asked. */
    usbInterface() {
      const shell = process.platform === 'win32' ? 'powershell.exe' : fs.existsSync(POWERSHELL) ? POWERSHELL : null;
      if (!shell) return null;
      const ids = config.usbVendorIds.map(id => 'VID_' + id).join('|');
      const query = "Get-PnpDevice -PresentOnly -ErrorAction SilentlyContinue | Where-Object { $_.InstanceId -match '" + ids +
        "' -and $_.FriendlyName -match 'ADB' } | ForEach-Object { $_.Status + ' ' + $_.FriendlyName }";
      const result = spawnSync(shell, ['-NoProfile', '-Command', query], {encoding: 'utf8', timeout: 60000, windowsHide: true});
      if (result.status !== 0) return null;
      const seen = result.stdout.split(/\r?\n/).map(line => line.trim()).filter(Boolean);
      return seen.length ? seen : false;
    },
  };
}

/** Walks the documented states once. Returns the final state, the edges taken and what to tell the user. */
export function diagnose(host, config) {
  const trace = [], step = (event, state) => { trace.push({event, state}); return state; };
  const pick = devices => {
    const wanted = config.serial ? devices.filter(device => device.serial === config.serial) : devices;
    return {ready: wanted.find(device => device.status === 'device'), waiting: wanted.find(device => device.status === 'unauthorized')};
  };
  const done = (state, extra = {}) => ({state, trace, ...extra});
  if (!host.hasAdb()) return done(step('PL05', 'NoTool'), {advice: 'adb was not found. Put its path in dev/local/phone.json or set ANDROID_SDK_ROOT.'});
  let seen = pick(host.devices());
  if (seen.ready) return done(step('PL01', 'Ready'), {serial: seen.ready.serial});
  if (seen.waiting) return done(step('PL02', 'Unauthorized'), {serial: seen.waiting.serial, advice: 'Unlock the phone and allow USB debugging, then run this again.'});
  const usb = host.usbInterface();
  if (usb === false) return done(step('PL04', 'NoUsb'), {advice: 'The system does not see the phone\'s debugging interface. Check the cable and the USB mode.'});
  step('PL03', 'Restarted');
  host.restart();
  seen = pick(host.devices());
  if (seen.ready) return done(step('PL06', 'Ready'), {serial: seen.ready.serial, restarted: true});
  if (seen.waiting) return done(step('PL07', 'Unauthorized'), {serial: seen.waiting.serial, restarted: true, advice: 'Unlock the phone and allow USB debugging, then run this again.'});
  return done(step('PL08', 'Undetected'), {restarted: true, usb,
    advice: 'adb still lists no device after restarting its server on port ' + config.port + ' with the ' + config.usbBackend + ' backend. Check the driver bound to the interface the system reports.'});
}

if (process.argv[1] && pathToFileURL(process.argv[1]).href === import.meta.url) {
  const [command, ...rest] = process.argv.slice(2);
  const config = readConfig(), host = systemHost(config);
  if (!['doctor', 'adb', 'install'].includes(command)) {
    console.error('Usage: node dev/device/phone.mjs doctor | adb <arguments> | install <apk>'); process.exit(2);
  }
  const result = diagnose(host, config);
  const summary = result.trace.map(row => row.event).join(' ') + ' -> ' + result.state;
  if (command === 'doctor' || result.state !== 'Ready') {
    console.log((result.state === 'Ready' ? 'READY ' + result.serial : 'NOT READY') + ' (' + summary + ')' + (result.restarted ? ' after restarting the adb server' : ''));
    if (Array.isArray(result.usb)) console.log('system sees: ' + result.usb.join('; '));
    if (result.advice) console.log(result.advice);
    process.exit(result.state === 'Ready' ? 0 : 1);
  }
  const args = command === 'install' ? ['install', '-r', ...rest] : rest;
  const outcome = host.adb(['-s', result.serial, ...args]);
  process.stdout.write(outcome.text);
  process.exit(outcome.status ?? 1);
}
