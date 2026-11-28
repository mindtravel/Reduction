import assert from 'node:assert/strict';
import {test} from 'node:test';
import {bindGazeTarget, gazeSelection} from '../../../../platform/windows/resources/gaze/panel.js';

const nextTurn = () => new Promise(resolve => setImmediate(resolve));
function gate() {
  let release;
  const promise = new Promise(resolve => { release = resolve; });
  return {promise, release};
}

test('switches wait for release and superseded plugins never open the camera', async () => {
  const calls = [];
  const released = gate();
  const select = gazeSelection(async (id, signal) => {
    calls.push('start '+id);
    await new Promise(resolve => signal.addEventListener('abort', resolve, {once:true}));
    if (id === 'eyetrax') await released.promise;
    calls.push('stop '+id);
  }, () => assert.fail('provider failed'));
  select('eyetrax');
  await nextTurn();
  select('eyegestures');
  select('webgazer');
  await nextTurn();
  assert.deepEqual(calls, ['start eyetrax']);
  released.release();
  await nextTurn();
  select('webgazer'); // reading the same saved setting must not restart the camera
  await select(null);
  assert.deepEqual(calls, ['start eyetrax','stop eyetrax','start webgazer','stop webgazer']);
});

test('a failed startup reports the selected provider, and can be retried', async () => {
  const attempts = [];
  const errors = [];
  const select = gazeSelection(async id => { attempts.push(id); throw Error('camera unavailable'); },
    (id, error) => errors.push([id,error]));
  await select('webgazer');
  await select('webgazer');
  await select('webgazer', true);
  assert.deepEqual(attempts,['webgazer','webgazer']);
  assert.deepEqual(errors,[['webgazer','camera unavailable'],['webgazer','camera unavailable']]);
});

test('gaze highlights only a stable card and Enter explicitly opens it', async () => {
  const doc = new EventTarget();
  let selected = false, clicks = 0;
  const row = {
    isConnected:true, closest:() => row,
    setAttribute:() => { selected = true; }, removeAttribute:() => { selected = false; },
    click:() => { clicks++; }
  };
  doc.elementFromPoint = () => row;
  doc.activeElement = doc.body = {};
  function enter() { const e = new Event('keydown',{cancelable:true}); e.key='Enter'; doc.dispatchEvent(e); }
  const target = bindGazeTarget(doc);
  try {
    target.point(40,30);
    assert.equal(selected,false);
    await new Promise(resolve=>setTimeout(resolve,200));
    target.point(40,30);
    assert.equal(selected,true);
    assert.equal(clicks,0);
    enter();
    assert.equal(clicks,1);
    assert.equal(selected,false);
    target.point(40,30);
    doc.dispatchEvent(new Event('scroll'));
    enter();
    assert.equal(clicks,1);
  } finally { target.dispose(); }
});
