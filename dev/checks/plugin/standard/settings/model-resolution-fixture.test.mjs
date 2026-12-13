import {importSource} from '../../../support/browser/source-modules.mjs';
import assert from 'node:assert/strict';
import {beforeEach, afterEach, test} from 'node:test';
import {modelResolutionCases, installModelResolutionFixture} from './model-resolution-fixture.mjs';
const {modelResolution} = await importSource('js/core/settings-defaults.js');

beforeEach(() => { globalThis.document = {documentElement:{classList:{contains:()=>false}}}; });
afterEach(() => { delete globalThis.window; delete globalThis.document; });
const draft = row => ({plugin:row.plugin, ...(row.api ? {[row.plugin]:row.api} : {})});

test('every browser fixture returns the complete native-verified reply without network or PC probes', () => {
  let probes = 0;
  globalThis.window = {Android:{pcInfo:() => probes++, installedModelProviders:() => probes++}};
  installModelResolutionFixture(modelResolutionCases);
  for (const row of modelResolutionCases) {
    window.modelResolutionFixture.paired = row.paired;
    assert.deepEqual(modelResolution(row.role, draft(row)), row.response);
    assert.equal(Object.hasOwn(row.response, 'key'), false);
  }
  assert.equal(probes, 0);
  assert.equal(window.modelResolutionFixture.calls.length, modelResolutionCases.length);
});

test('unlisted requests or changed pairing facts cannot reuse a prior fixture response', () => {
  globalThis.window = {Android:{}};
  installModelResolutionFixture(modelResolutionCases);
  const row = modelResolutionCases.find(row => row.expected.route === 'desktop');
  window.modelResolutionFixture.paired = row.paired;
  assert.equal(modelResolution(row.role, draft(row)).route, 'desktop');
  const changed = draft(row);
  changed[row.plugin] = {...changed[row.plugin], model:'unlisted-model'};
  assert.throws(() => modelResolution(row.role, changed), /Missing or ambiguous native model fixture/);
  window.modelResolutionFixture.paired = {roles:{}};
  assert.throws(() => modelResolution(row.role, draft(row)), /Missing or ambiguous native model fixture/);
});

test('a missing or malformed host reply never presents a configured model', () => {
  const row = modelResolutionCases.find(row => row.expected.route === 'local');
  globalThis.window = {Android:{}};
  assert.equal(modelResolution(row.role, draft(row)).reason, 'host_unavailable');
  for (const replacement of [
    {version:2}, {plugin:'different'}, {localReady:'true'}, {known:'true'},
    {model:null}, {route:'unexpected'}, {route:'desktop'}
  ]) {
    window.Android.resolveModelProfile = () => JSON.stringify({...row.response,...replacement});
    assert.throws(() => modelResolution(row.role, draft(row)), TypeError);
  }
});
