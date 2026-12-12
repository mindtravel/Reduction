import assert from 'node:assert/strict';
import test from 'node:test';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';
import {adbEnvironment, diagnose, parseDevices} from '../../../device/phone.mjs';

const diagram = await readDocumentedMachine(new URL('../../../../docs/platform/android/phone-link.md', import.meta.url),
  {section: '连接状态', labels: {PL01: '列出已授权的设备', PL02: '设备未授权', PL03: '没有可用设备而系统看到调试接口',
    PL04: '没有设备且系统没看到调试接口', PL05: '找不到 adb', PL06: '重启后列出已授权的设备', PL07: '重启后设备未授权', PL08: '重启后仍没有设备'}});
const config = {port: 5038, usbBackend: 'libusb', usbVendorIds: ['339B'], serial: ''};

/** A stand-in machine: what adb lists before and after a restart, and what the system reports. */
function host({adb = true, before = [], after = before, usb = ['OK ADB Interface']} = {}) {
  const calls = {restarts: 0};
  return {calls, hasAdb: () => adb, usbInterface: () => usb, restart: () => { calls.restarts += 1; },
    devices: () => (calls.restarts ? after : before)};
}
const phone = status => [{serial: 'AN5UUT5C17003075', status}];

test('every documented edge is reached, and a restart happens only when it can help', () => {
  const cases = [
    [host({before: phone('device')}), 'Ready', 0],
    [host({before: phone('unauthorized')}), 'Unauthorized', 0],
    [host({usb: false}), 'NoUsb', 0],
    [host({adb: false}), 'NoTool', 0],
    [host({after: phone('device')}), 'Ready', 1],
    [host({after: phone('unauthorized')}), 'Unauthorized', 1],
    [host({}), 'Undetected', 1],
  ];
  const traces = cases.map(([machine, state, restarts]) => {
    const result = diagnose(machine, config);
    assert.equal(result.state, state, diagram.location(result.trace.at(-1).event));
    assert.equal(machine.calls.restarts, restarts, 'restarts for ' + state);
    return result.trace;
  });
  assert.deepEqual(diagram.machine.verifyCoverage(traces).sort(), ['PL01', 'PL02', 'PL03', 'PL04', 'PL05', 'PL06', 'PL07', 'PL08']);
});
test('a stale server is restarted once even when the system cannot be asked', () => {
  const machine = host({usb: null, after: phone('device')});
  assert.equal(diagnose(machine, config).state, 'Ready');
  assert.equal(machine.calls.restarts, 1);
});
test('a pinned serial ignores other devices', () => {
  const machine = host({before: [{serial: 'emulator-5554', status: 'device'}], usb: false});
  assert.equal(diagnose(machine, {...config, serial: 'AN5UUT5C17003075'}).state, 'NoUsb');
});
test('the backend choice is forwarded from WSL to the Windows adb', () => {
  const environment = adbEnvironment(config, {WSLENV: 'FOO/p', PATH: '/bin'});
  assert.equal(environment.ADB_LIBUSB, '1');
  assert.deepEqual(environment.WSLENV.split(':').sort(), ['ADB_LIBUSB', 'FOO/p']);
  assert.equal(adbEnvironment({...config, usbBackend: 'native'}, {}).ADB_LIBUSB, '0');
});
test('device lists are read with their status', () => {
  assert.deepEqual(parseDevices('List of devices attached\r\nAN5UUT5C17003075 device product:x\r\nABC unauthorized usb:1\r\n\r\n'),
    [{serial: 'AN5UUT5C17003075', status: 'device'}, {serial: 'ABC', status: 'unauthorized'}]);
  assert.deepEqual(parseDevices('List of devices attached\n\n'), []);
});
