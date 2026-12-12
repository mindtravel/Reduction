import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import {activeVoiceServices, after, audioRunning, before} from './android-voice-guard.mjs';

const target = {adb:'fake-adb', port:25037, serial:'fixture-android', package:'com.mindtravel.deepseekassistant.debug'};
const classes = {
  wake:'com.mindtravel.reduction.platform.android.voice.wake.WakeWordService',
  pet:'com.mindtravel.reduction.platform.android.ui.overlay.PetMicrophoneService'
};
const serviceDump = 'ACTIVITY MANAGER SERVICES (dumpsys activity services)\n';

async function fixture(test) {
  const folder = await fs.mkdtemp(path.join(os.tmpdir(), 'reduction-voice-guard-'));
  test.after(() => fs.rm(folder, {recursive:true, force:true}));
  const config = {target, file:path.join(folder,'voice-guard.json'), owned:true};
  const device = {user:0, uid:10157, mic:false, services:[], stop:'normal', failRead:false, calls:[], actions:[]};
  const adb = async (args, action = false) => {
    device.calls.push(args);
    if (args[0] === 'get-serialno') return target.serial;
    if (args[1] === 'am' && args[2] === 'get-current-user') return String(device.user);
    if (args[1] === 'pm') {
      assert.deepEqual(args.slice(2), ['list','packages','-U','--user',String(device.user),target.package]);
      return device.uid == null ? '' : `package:${target.package} uid:${device.uid}\r\n`;
    }
    if (args[1] === 'dumpsys') {
      assert.deepEqual(args.slice(2), ['activity','services',target.package]);
      return serviceDump + device.services.map((component, n) =>
        `  * ServiceRecord{${n} u${device.user} ${target.package}/${component}}\n`).join('') +
        `  * ServiceRecord{ff u0 com.other.application/${classes.wake}}\n`;
    }
    if (args[1] === 'cmd') {
      assert.deepEqual(args.slice(2), ['appops','get','--user',String(device.user),target.package,'RECORD_AUDIO']);
      if (device.failRead) throw new Error('Unobservable app-op');
      return 'Uid mode: RECORD_AUDIO: foreground\nRECORD_AUDIO: allow; time=+1s ago' + (device.mic ? ' (running)' : '; duration=+1s');
    }
    if (action && args[1] === 'am') {
      device.actions.push(args.slice(2));
      if (args[2] === 'stopservice' && device.stop !== 'normal') return 'rejected';
      if (device.stop !== 'stuck') {
        device.mic = false;
        device.services = [];
      }
      return 'sent';
    }
    assert.fail('Unexpected fake ADB command: ' + args.join(' '));
  };
  return {config, device, adb, read:async () => JSON.parse(await fs.readFile(config.file,'utf8')),
    cleanup:(owned = true, timeoutMs = 5000) => after({...config,owned},adb,Date.now() + timeoutMs)};
}

function verifiedIdle(outcome) {
  assert.equal(outcome.status,'idle');
  assert(outcome.samples.length >= 2);
  assert.deepEqual(outcome.samples.slice(-2).map(s => [s.audioRunning, s.services]), [[false,[]],[false,[]]]);
}

test('Android AppOps uses the running marker, not the grant mode or recording history', () => {
  assert.equal(audioRunning('No operations.\r\nDefault mode: default'), false);
  assert.equal(audioRunning('Uid mode: RECORD_AUDIO: foreground'), false);
  assert.equal(audioRunning('RECORD_AUDIO: allow; time=+2s ago; duration=+1s'), false);
  assert.equal(audioRunning('Uid mode: RECORD_AUDIO: foreground\r\nRECORD_AUDIO: allow; time=+1s ago (running)'), true);
  assert.throws(() => audioRunning('Error: No UID for target'), /did not report/);
  const lines = [
    `  * ServiceRecord{aa u0 ${target.package}/${classes.pet}}`,
    `  * ServiceRecord{bb u0 ${target.package}/.feature.voice.wake.WakeWordService}`,
    `  * ServiceRecord{cc u10 ${target.package}/${classes.pet}}`,
    `  * ServiceRecord{dd u0 ${target.package}.other/${classes.wake}}`
  ];
  assert.deepEqual(activeVoiceServices(serviceDump + lines.join('\n'), target.package, 0), ['PetMicrophoneService','WakeWordService']);
  assert.deepEqual(activeVoiceServices(serviceDump + lines.slice(2).join('\n'), target.package, 0), []);
  assert.throws(() => activeVoiceServices('Permission Denial', target.package, 0), /unavailable/);
});

test('normal stop targets only the test package recording service and verifies two idle reads', async t => {
  const f = await fixture(t);
  verifiedIdle(await before(f.config,f.adb));
  f.device.services = [classes.pet];
  f.device.mic = true;
  verifiedIdle(await f.cleanup());
  assert.deepEqual(f.device.actions, [['stopservice','--user','0','-n',target.package + '/' + classes.pet]]);
  f.device.mic = true;
  const priorCalls = f.device.calls.length;
  verifiedIdle(await f.cleanup());
  assert.equal(f.device.calls.length, priorCalls, 'a new unrelated recording cannot be affected by retrying a closed run');
});

test('fresh install can recover via exact-package force-stop after Android rejects nonexported service stop', async t => {
  const f = await fixture(t);
  f.device.uid = null;
  const baseline = await before(f.config,f.adb);
  verifiedIdle(baseline);
  assert.deepEqual(baseline.samples.map(s => [s.user,s.installed,s.uid]), [[0,false,null],[0,false,null]]);
  assert.equal(f.device.calls.some(args => args[1] === 'cmd'), false);
  f.device.uid = 10183;
  f.device.services = [classes.wake];
  f.device.mic = true;
  f.device.stop = 'requires-permission';
  const outcome = await f.cleanup();
  verifiedIdle(outcome);
  assert.deepEqual(outcome.actions, [
    {kind:'stopservice:WakeWordService',status:'rejected'},
    {kind:'force-stop-fallback',status:'sent'}
  ]);
  assert.deepEqual(f.device.actions.at(-1), ['force-stop','--user','0',target.package]);
});

test('pre-existing voice activity refuses baseline and performs no cleanup', async t => {
  const f = await fixture(t);
  f.device.services = [classes.wake];
  assert.equal((await before(f.config,f.adb)).status, 'busy');
  const count = f.device.calls.length;
  await assert.rejects(f.cleanup(), /verified idle baseline/);
  assert.equal(f.device.calls.length, count);
  assert.deepEqual(f.device.actions, []);
  assert.equal((await f.read()).before.status, 'busy');
});

test('new activity without ownership and Android identity changes both prevent cleanup', async t => {
  const f = await fixture(t);
  verifiedIdle(await before(f.config,f.adb));
  f.device.mic = true;
  assert.match((await f.cleanup(false)).error, /outside the owned/);
  assert.deepEqual(f.device.actions, []);
  f.device.user = 10;
  assert.match((await f.cleanup()).error, /user changed/);
  assert.deepEqual(f.device.actions, []);
  f.device.user = 0;
  f.device.uid = 10156;
  assert.match((await f.cleanup()).error, /UID changed/);
  assert.deepEqual(f.device.actions, []);
  await assert.rejects(after({...f.config,target:{...target,serial:'other'}},f.adb,Date.now()+3000), /different target/);
});

test('a removed target can be verified idle without sending Android a cleanup command', async t => {
  const f = await fixture(t);
  verifiedIdle(await before(f.config,f.adb));
  f.device.uid = null;
  const outcome = await f.cleanup();
  verifiedIdle(outcome);
  assert(outcome.samples.every(sample => !sample.installed));
  assert.deepEqual(f.device.actions, []);
});

test('an observation failure is recoverable and a still-recording force-stop times out', async t => {
  const f = await fixture(t);
  verifiedIdle(await before(f.config,f.adb));
  f.device.failRead = true;
  const failed = await f.cleanup();
  assert.equal(failed.status, 'failed');
  assert.match(failed.error, /Unobservable app-op/);
  assert.deepEqual(f.device.actions, []);
  f.device.failRead = false;
  f.device.mic = true;
  f.device.stop = 'stuck';
  const timedOut = await f.cleanup(true,2500);
  assert.equal(timedOut.status, 'failed');
  assert.match(timedOut.error, /two idle/);
  assert.deepEqual(f.device.actions, [['force-stop','--user','0',target.package]]);
  f.device.stop = 'normal';
  verifiedIdle(await f.cleanup());
  assert.deepEqual((await f.read()).cleanupAttempts.map(a => a.status), ['failed','failed','idle']);
});

