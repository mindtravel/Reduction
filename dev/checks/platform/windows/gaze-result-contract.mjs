// Standalone contract audit: node --test dev/checks/platform/windows/gaze-result-contract.mjs
import assert from 'node:assert/strict';
import {test} from 'node:test';
import {bindGazeResults} from '../../../../platform/windows/resources/gaze/results.js';
import {compareTraces} from '../../support/model/ui-contract-traces.mjs';

const preferenceKey = 'reduction.gaze.resultOverlay.v1';
const provider = 'eyetrax';

// The phase is reported by the tracker. Showing a window never advances that phase.
// An explicit stop dismisses the window. A later explicit show can display the paused phase.
function initial(enabled = false) {
  return {enabled, wantsWindow: enabled, fullScreen: false, phase: 'idle'};
}

function transition(state, action) {
  switch (action) {
    case 'show':
      if (!state.enabled) return {...state, enabled: true, wantsWindow: true};
      break;
    case 'hide':
      if (state.enabled) return {...state, enabled: false, wantsWindow: false};
      break;
    case 'start':
      if (state.phase === 'idle' || state.phase === 'paused') {
        return {...state, phase: 'calibrating', wantsWindow: state.enabled};
      }
      break;
    case 'sample':
      if (state.phase === 'calibrating') return {...state, phase: 'tracking'};
      break;
    case 'stop':
      if (state.phase === 'calibrating' || state.phase === 'tracking') {
        return {...state, phase: 'paused', wantsWindow: false};
      }
      break;
    case 'enterTest':
      if (!state.fullScreen) return {...state, fullScreen: true};
      break;
    case 'leaveTest':
      if (state.fullScreen) return {...state, fullScreen: false};
      break;
  }
}

function expected(state) {
  const window = state.wantsWindow && !state.fullScreen ? {
    phase: state.phase,
    provider: state.phase === 'idle' ? '' : provider,
    x: state.phase === 'tracking' ? 0.25 : null,
    y: state.phase === 'tracking' ? 0.75 : null,
  } : null;
  return {checked: state.enabled, saved: state.enabled, window, cameraRequests: 0};
}

// Only the browser storage, camera and desktop receiver are replaced. The production
// controller decides which bridge messages to send and which preference to persist.
function browser(t) {
  const storage = new Map();
  let cameraRequests = 0;
  const globals = {
    localStorage: {
      getItem: key => storage.get(key) ?? null,
      setItem: (key, value) => storage.set(key, String(value)),
    },
    navigator: {mediaDevices: {getUserMedia() {
      cameraRequests++;
      throw Error('Displaying gaze results requested camera access');
    }}},
  };
  for (const [name, value] of Object.entries(globals)) {
    const original = Object.getOwnPropertyDescriptor(globalThis, name);
    Object.defineProperty(globalThis, name, {value, configurable: true});
    t.after(() => {
      if (original) Object.defineProperty(globalThis, name, original);
      else delete globalThis[name];
    });
  }

  return function replay(path, saved = false) {
    storage.clear();
    cameraRequests = 0;
    if (saved) storage.set(preferenceKey, '1');
    let window = null;
    const results = bindGazeResults({postMessage(message) {
      if (message === 'gaze:results:hide') { window = null; return; }
      const prefix = 'gaze:results:show:';
      assert.ok(message.startsWith(prefix), 'Unexpected desktop command: ' + message);
      const fields = message.slice(prefix.length).split('|');
      assert.equal(fields.length, 4, 'Malformed result payload: ' + message);
      const [provider, phase, x, y] = fields;
      window = {phase, provider, x: x === '' ? null : Number(x), y: y === '' ? null : Number(y)};
    }});
    try {
      for (const action of path) {
        switch (action) {
          case 'show': results.setVisible(true); break;
          case 'hide': results.setVisible(false); break;
          case 'start': results.setState(provider, 'calibrating'); break;
          case 'sample': results.showPoint(provider, 0.25, 0.75); break;
          case 'stop': results.setState(provider, 'paused'); break;
          case 'enterTest': results.suspend(true); break;
          case 'leaveTest': results.suspend(false); break;
          default: assert.fail('Unknown action ' + action);
        }
      }
      return {checked: results.visible, saved: storage.get(preferenceKey) === '1', window, cameraRequests};
    } finally {
      results.dispose();
    }
  };
}

function verifyPath(t, path, saved = false) {
  const replay = browser(t);
  let model = initial(saved);
  assert.deepEqual(replay([], saved), expected(model), 'open settings');
  for (const [index, action] of path.entries()) {
    model = transition(model, action);
    assert.ok(model, 'Invalid contract scenario at ' + action);
    const prefix = path.slice(0, index + 1);
    assert.deepEqual(replay(prefix, saved), expected(model), prefix.join(' → '));
  }
}

test('opening or reopening a waiting overlay does not request camera access', t => {
  verifyPath(t, ['show', 'hide', 'show']);
});

test('restoring the saved display preference shows a waiting window without capture', t => {
  verifyPath(t, [], true);
});

test('hiding the tracking overlay preserves its sample for reopening', t => {
  verifyPath(t, ['show', 'start', 'sample', 'hide', 'show']);
});

test('full-screen suppression hides the window then restores the current preference', t => {
  verifyPath(t, ['show', 'start', 'sample', 'enterTest', 'leaveTest',
    'enterTest', 'hide', 'leaveTest']);
});

test('explicitly reopening after stop shows the paused window without restarting capture', t => {
  verifyPath(t, ['show', 'start', 'sample', 'stop', 'hide', 'show']);
});

test('all valid display and tracker event sequences up to length four match the model', async t => {
  const replay = browser(t);
  const actions = ['show', 'hide', 'start', 'sample', 'stop', 'enterTest', 'leaveTest'];
  const differences = new Map();
  const model = {initial: initial(), maxDepth: 4, step: transition,
    actions: state => actions.filter(action => transition(state, action))};
  const {checked, failures} = await compareTraces(model, {replay, observe: expected});
  for (const {trace, expected, actual} of failures) {
    const difference = JSON.stringify({expected, actual});
    if (!differences.has(difference)) differences.set(difference, trace.join(' → '));
  }
  t.diagnostic('Compared ' + checked + ' valid sequences against production bridge output');
  for (const [difference, shortest] of differences) t.diagnostic(shortest + ' ' + difference);
  assert.equal(differences.size, 0, 'Distinct contract differences (shortest traces above)');
});
