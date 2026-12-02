import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {runInNewContext} from 'node:vm';
import {test} from 'node:test';
import {gazeModule as fixture, section} from '../../../fixtures/gaze-module.mjs';

const source = readFileSync(new URL('../../../../app/desktop-host/resources/gaze/wasm-gaze-worker.js',import.meta.url),'utf8');
function worker() {
  const self = {};
  let output;
  runInNewContext(source,{self,WebAssembly,Uint8Array,postMessage:value => {output=JSON.parse(JSON.stringify(value));}});
  return async data => { output=undefined; await self.onmessage({data}); return output; };
}
test('a gaze package calibrates and tracks exclusively through the bounded pixel buffer',async () => {
  const invoke=worker();
  assert.deepEqual(await invoke({module:fixture()}),{ready:true});
  const frame=new Uint8Array(64*48);
  assert.deepEqual(await invoke({frame:frame.buffer,target:{step:1,x:.5,y:.5}}),{calibrated:1});
  assert.deepEqual(await invoke({frame:frame.buffer}),{lost:true});
  frame[0]=1;
  assert.deepEqual(await invoke({frame:frame.buffer}),{x:.25,y:.5});
});
test('a gaze package cannot request another host import or define extra memory',async () => {
  const badImport=await worker()({module:fixture('other')});
  assert.match(badImport.error,/host.pixels/);
  const extra = Uint8Array.from([...new Uint8Array(fixture()),...section(5,[1,0,1])]);
  assert.match((await worker()({module:extra.buffer})).error,/超出眼动接口/);
});
