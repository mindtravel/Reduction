import {execFile} from 'node:child_process';
import fs from 'node:fs/promises';
import path from 'node:path';
import {randomUUID} from 'node:crypto';
import {setTimeout as delay} from 'node:timers/promises';
import {fileURLToPath} from 'node:url';
import {parseArgs, promisify} from 'node:util';

const run = promisify(execFile);
const voiceServices = new Map([
  ['WakeWordService', 'com.mindtravel.reduction.platform.android.voice.wake.WakeWordService'],
  ['PetMicrophoneService', 'com.mindtravel.reduction.platform.android.ui.overlay.PetMicrophoneService']
]);
const readInterval = 350;

export function audioRunning(output) {
  const record = output.split(/\r?\n/).filter(line => /^\s*(?:Uid mode: )?RECORD_AUDIO:\s+\w/.test(line));
  if (record.length === 0 && !/^\s*No operations\.\s*$/mi.test(output)) {
    throw new Error('Android did not report the requested RECORD_AUDIO app-op');
  }
  return record.some(line => /\(running\)/i.test(line));
}

export function activeVoiceServices(output, target, user) {
  if (!/^\s*ACTIVITY MANAGER SERVICES\b/m.test(output) || /Permission Denial|DUMP TIMEOUT/i.test(output)) {
    throw new Error('Android activity service state is unavailable');
  }
  const found = new Set();
  for (const [, owner, pkg, service] of output.matchAll(/ServiceRecord\{[^}\r\n]*?\bu(\d+)\s+([^/\s}]+)\/([^\s}]+)/g)) {
    if (Number(owner) !== user || pkg !== target) continue;
    for (const [name, component] of voiceServices) {
      if (service === component || service === component.slice('com.mindtravel.reduction'.length)) found.add(name);
    }
  }
  return [...found].sort();
}

function uidFor(output, target) {
  const rows = output.trim() ? output.trim().split(/\r?\n/) : [];
  const uids = [];
  for (const line of rows) {
    const row = line.match(/^package:([a-z0-9_.]+)\s+uid:(\d+)\s*$/i);
    if (!row) throw new Error('Android did not report exact package installation state');
    if (row[1] === target) uids.push(Number(row[2]));
  }
  if (uids.length > 1) throw new Error('Android returned more than one UID for the target');
  return uids[0] ?? null;
}

function forDevice({adb, port, serial}, deadline) {
  return async (arguments_, action = false) => {
    const timeout = Math.min(7000, deadline - Date.now());
    if (timeout < 1) throw new Error('Voice guard timed out');
    try {
      const {stdout, stderr} = await run(adb, ['-P', String(port), '-s', serial, ...arguments_], {
        encoding: 'utf8', windowsHide: true, timeout, maxBuffer: 1024 * 1024
      });
      if (!action) {
        if (stderr.trim()) throw new Error('ADB observation returned a diagnostic');
        return stdout;
      }
      return /\b(error|exception|denial|not exported|requires permission)\b/i.test(stdout + '\n' + stderr)
        ? 'rejected' : 'sent';
    } catch (error) {
      if (action) return error.killed ? 'timed-out' : 'rejected';
      const operation = arguments_.slice(0, 3).join(' ');
      throw new Error(error.killed ? 'Voice observation timed out at ' + operation :
        'Could not observe Android voice state at ' + operation);
    }
  };
}

async function targetUser(adb, target) {
  if ((await adb(['get-serialno'])).trim() !== target.serial) throw new Error('ADB serial changed');
  const user = (await adb(['shell', 'am', 'get-current-user'])).trim();
  if (!/^\d+$/.test(user)) throw new Error('The active Android user is unavailable');
  return Number(user);
}

async function observe(adb, target, baseline) {
  const user = await targetUser(adb, target);
  if (baseline && user !== baseline.user) throw new Error('The active Android user changed');
  const uid = uidFor(await adb(['shell', 'pm', 'list', 'packages', '-U', '--user', String(user), target.package]), target.package);
  if (baseline?.uid != null && uid !== null && uid !== baseline.uid) throw new Error('The target package UID changed');
  const services = activeVoiceServices(await adb(['shell', 'dumpsys', 'activity', 'services', target.package]), target.package, user);
  const mic = uid !== null && audioRunning(await adb([
    'shell', 'cmd', 'appops', 'get', '--user', String(user), target.package, 'RECORD_AUDIO'
  ]));
  return {at: new Date().toISOString(), user, uid, installed: uid !== null, audioRunning: mic, services,
    idle: !mic && services.length === 0};
}

async function writeState(file, state, create) {
  const data = JSON.stringify(state, null, 2) + '\n';
  if (create) {
    await fs.writeFile(file, data, {flag:'wx'});
    return;
  }
  const temporary = file + '.' + randomUUID() + '.next';
  await fs.writeFile(temporary, data, {flag:'wx'});
  try { await fs.rename(temporary, file); }
  finally { await fs.rm(temporary, {force:true}); }
}

export async function before(config, readAdb) {
  const state = {schema:1, target:config.target, before:{status:'checking', samples:[]}, cleanupAttempts:[]};
  await writeState(config.file, state, true);
  const report = state.before;
  try {
    const first = await observe(readAdb, state.target);
    report.samples.push(first);
    if (first.idle) {
      await delay(readInterval);
      const second = await observe(readAdb, state.target, first);
      report.samples.push(second);
      if (first.uid !== second.uid) throw new Error('Package installation changed during the voice baseline');
    }
    report.status = report.samples.every(sample => sample.idle) ? 'idle' : 'busy';
  } catch (error) {
    report.status = 'failed';
    report.error = error.message;
  }
  await writeState(config.file, state);
  return report;
}

export async function after(config, readAdb, deadline) {
  const state = JSON.parse(await fs.readFile(config.file, 'utf8'));
  const fields = ['adb', 'port', 'serial', 'package'];
  if (state.schema !== 1 || !fields.every(field => state.target?.[field] === config.target[field])) {
    throw new Error('Voice guard state belongs to a different target');
  }
  const {status, samples} = state.before ?? {};
  if (status !== 'idle' || samples?.length !== 2 || !samples.every(sample => sample.idle)) {
    throw new Error('Voice cleanup requires a verified idle baseline from this run');
  }
  const baseline = samples.at(-1);
  const complete = state.cleanupAttempts.find(attempt => attempt.status === 'idle');
  if (complete) return complete;
  const report = {status:'checking', owned:config.owned, samples:[], actions:[]};
  state.cleanupAttempts.push(report);
  await writeState(config.file, state);
  const save = () => writeState(config.file, state);
  let targetUid = baseline.uid;
  const sample = async () => {
    const current = await observe(readAdb, state.target, {user:baseline.user, uid:targetUid});
    targetUid ??= current.uid;
    report.samples.push(current);
    return current;
  };
  const latest = () => report.samples.at(-1);
  async function settle(until) {
    let quiet = latest()?.idle ? 1 : 0;
    while (Date.now() + readInterval < until) {
      await delay(readInterval);
      quiet = (await sample()).idle ? quiet + 1 : 0;
      if (quiet === 2) return true;
    }
    return false;
  }
  async function act(kind, args) {
    const observation = await sample();
    if (observation.idle) return;
    if (!observation.installed) throw new Error('The voice service has no matching installed target');
    const action = {kind, status:'started'};
    report.actions.push(action);
    await save();
    action.status = await readAdb(['shell', 'am', ...args], true);
    await save();
  }

  try {
    let idle = (await sample()).idle && await settle(Math.min(deadline, Date.now() + 600));
    if (!idle && latest().idle) idle = await settle(Math.min(deadline, Date.now() + 800));
    if (!idle && !config.owned) throw new Error('Voice activity is present or unconfirmed outside the owned test run');
    if (!idle) {
      for (const service of latest().services) {
        await act('stopservice:' + service, ['stopservice', '--user', String(baseline.user),
          '-n', state.target.package + '/' + voiceServices.get(service)]);
      }
      idle = await settle(Math.min(deadline, Date.now() + 1800));
    }
    if (!idle) {
      await act('force-stop-fallback', ['force-stop', '--user', String(baseline.user), state.target.package]);
      idle = await settle(deadline);
    }
    if (!idle) throw new Error('Could not verify two idle Android voice samples');
    report.status = 'idle';
  } catch (error) {
    report.status = 'failed';
    report.error = error.message;
  }
  await save();
  return report;
}

async function main() {
  const schema = {adb:{type:'string'}, port:{type:'string'}, serial:{type:'string'}, package:{type:'string'},
    state:{type:'string'}, 'cleanup-owned':{type:'boolean'}, 'timeout-ms':{type:'string'}};
  const {values, positionals} = parseArgs({options:schema, allowPositionals:true});
  const [mode] = positionals;
  const port = Number(values.port), timeoutMs = Number(values['timeout-ms'] ?? 20000);
  if (positionals.length !== 1 || !['before', 'after'].includes(mode) || !values.adb || !values.state ||
      !values.serial || !/^[\w.:[\]-]+$/.test(values.serial) || !/^[a-z][\w]*(?:\.[a-z][\w]*)+$/i.test(values.package ?? '') ||
      !Number.isInteger(port) || port < 1 || port > 65535 || !Number.isInteger(timeoutMs) || timeoutMs < 2000 || timeoutMs > 60000 ||
      (mode === 'before' && values['cleanup-owned'])) {
    throw new Error('Usage: node android-voice-guard.mjs before|after --adb <path> --port <port> --serial <serial> --package <id> --state <json> [--timeout-ms <ms>] [--cleanup-owned]');
  }
  const target = {adb:values.adb, port, serial:values.serial, package:values.package};
  const config = {target, file:path.resolve(values.state), owned:values['cleanup-owned'] === true};
  const deadline = Date.now() + timeoutMs;
  const adb = forDevice(target, deadline);
  const outcome = mode === 'before' ? await before(config, adb) : await after(config, adb, deadline);
  console.log(JSON.stringify({mode, status:outcome.status, error:outcome.error, state:config.file}));
  if (outcome.status !== 'idle') process.exitCode = 1;
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main().catch(error => { console.error(error.message); process.exitCode = 1; });
}

