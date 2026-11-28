import { readFileSync } from 'node:fs';
import assert from 'node:assert/strict';
import { test, beforeEach, afterEach } from 'node:test';
import { decodeSettings, decodeHistory, decodePcInfo, decodeDesktopSignal } from '../../../../../../build/generated/webAssets/js/core/host-payload.js';
import { bindNativeEvents, events } from '../../../../../../build/generated/webAssets/js/core/native-events.js';
import { DEFAULT_SETTINGS, assistantConfigured, pairedApiRoute } from '../../../../../../build/generated/webAssets/js/core/settings-defaults.js';

import {modelResolutionCases, installModelResolutionFixture} from '../../settings/model-resolution-fixture.mjs';

function setPairedApiAvailability(value) { window.modelResolutionFixture.paired = value; }
beforeEach(() => {
  globalThis.document = {documentElement:{classList:{contains:()=>false}}};
  globalThis.window = {Android:{}};
  installModelResolutionFixture(modelResolutionCases);
});
afterEach(() => { delete globalThis.window; delete globalThis.document; });

test('desktop gaze signals carry the selected provider and its local execution epoch', () => {
  const stopped = {signal:'gazeSelection', id:'', epoch:''};
  assert.deepEqual(decodeDesktopSignal(stopped),stopped);
  const bound = {signal:'gazeSelection', id:'ext-gaze', epoch:'e8be4b72-c4de-4d7c-a4e0-10d002f4d47b'};
  assert.deepEqual(decodeDesktopSignal(bound),bound);
  assert.throws(() => decodeDesktopSignal({signal:'gazeSelection',id:'eyetrax'}), TypeError);
  assert.throws(() => decodeDesktopSignal({...bound,epoch:42}),TypeError);
  assert.throws(() => decodeDesktopSignal({...stopped,id:['eyetrax']}),TypeError);
  assert.throws(() => decodeDesktopSignal({...stopped,frame:'private-data'}),TypeError);
});

test('connection probe returns only personal service reachability',()=>{
  const identity={hostname:'fixture',os:'fixture',user:'paired',ips:[],time:'now',hostKey:''};
  assert.equal(decodePcInfo(identity,'info').relay,undefined);
  assert.deepEqual(decodePcInfo({...identity,relay:{checkedAt:100}},'info').relay,{checkedAt:100});
  assert.throws(()=>decodePcInfo({...identity,relay:{checkedAt:100,directory:[]}},'info'),TypeError);
});

test('each host callback has the same argument types in Kotlin and TypeScript', () => {
  const src = readFileSync(new URL('../../../../../../runtime/api/src/events/EventSink.kt', import.meta.url), 'utf8');
  const primitives = {String:'string', Boolean:'boolean', Int:'int', Long:'long'};
  const actual = Object.fromEntries([...src.matchAll(/fun (on\w+)\(([^)]*)\) = emit/g)].map(([,name,fields]) =>
    [name, fields ? fields.split(', ').map(arg => primitives[arg.split(': ')[1]]) : []]));
  assert.deepEqual(events, actual);
});
test('callbacks validate arity and primitive identity before delivery', () => {
  const received = [];
  const handlers = Object.fromEntries(Object.keys(events).map(name => [name,(...args) => received.push([name,args])]));
  const bound = bindNativeEvents(handlers);
  bound.onAsrResult('speech',true,'完成');
  assert.throws(() => bound.onAsrResult('speech','true','完成'), TypeError);
  assert.throws(() => bound.onChatAborted(), TypeError);
  assert.throws(() => bound.onUpdateState('ready','1', 2 ** 31), TypeError);
  assert.equal(received.length, 1);
});
test('settings reject coercions, missing grants and invalid version selections', () => {
  const settings = { ...DEFAULT_SETTINGS, promptLibrary: {versions:[], assistantId:''} };
  assert.equal(decodeSettings(settings).pcPort, 22);
  for (const change of [{pcPort:'22'}, {pcPort:65536}, {opencodeWriteEnabled:1},
    {agentDirectories:[{path:'/project'}]}, {roleModels:{...settings.roleModels, chief:{...settings.roleModels.chief,plugin:'../bad'}}},
    {roleModels:{...settings.roleModels, staff:{...settings.roleModels.staff,plugin:'constructor'}}},
    {promptLibrary:{versions:[],assistantId:'missing'}}]) {
    assert.throws(() => decodeSettings({...settings,...change}), TypeError);
  }
});
test('uninstalled model settings stay dormant and new configurable providers start empty', () => {
  const settings = structuredClone(DEFAULT_SETTINGS);
  const role = settings.roleModels.chief;
  role.plugin = 'offline-provider';
  role[role.plugin] = {baseUrl:'https://example.invalid/v1',model:'saved',key:'fixture-only'};
  delete role.dsh;
  const decoded = decodeSettings(settings).roleModels.chief;
  assert.equal(decoded.plugin, role.plugin);
  assert.deepEqual(decoded[role.plugin], role[role.plugin]);
  assert.deepEqual(decoded.dsh, {baseUrl:'',model:'',key:''});
});
test('three roles retain separate model configurations for the same provider and address', () => {
  const settings = structuredClone(DEFAULT_SETTINGS);
  for (const [name, role] of Object.entries(settings.roleModels)) {
    role.plugin = 'dsh';
    role.dsh = {baseUrl:'https://shared.example/v1', model:name + '-model', key:name + '-fixture-key'};
  }
  assert.deepEqual(decodeSettings(settings), settings);
  delete settings.roleModels.chief.dsh.key;
  assert.throws(() => decodeSettings(settings), /settings.roleModels.chief.dsh.key/);
});
test('history preserves user content verbatim and rejects invalid roles or timestamps', () => {
  const row = {id:'one',role:'assistant',at:0,content:'nullnull文本'};
  assert.deepEqual(decodeHistory([row]),[row]);
  for (const change of [{role:'tool'},{at:'0'},{content:false}]) assert.throws(() => decodeHistory([{...row,...change}]),TypeError);
});

test('history retains only typed host diagnostic identities for persisted render receipts', () => {
  const row = {id:'saved',at:1,role:'assistant',content:'persisted',diagnostic:{
    conversationId:'conversation',originMessageId:'origin',contentDigest:'a'.repeat(64)}};
  assert.deepEqual(decodeHistory([row]),[row]);
  for (const diagnostic of [{...row.diagnostic,contentDigest:'bad'}, {...row.diagnostic,originMessageId:42},
      {...row.diagnostic,approved:true}]) assert.throws(()=>decodeHistory([{...row,diagnostic}]),TypeError);
});
test('role API options round trip inside their selected provider slot', () => {
  const settings = structuredClone(DEFAULT_SETTINGS);
  const profile = settings.roleModels.chief;
  profile.plugin = 'dsh';
  profile.dsh.pluginOptions = {thinking:{type:'enabled'},reasoning_effort:'low',stop:['done']};
  const result = decodeSettings(settings);
  assert.deepEqual(result.roleModels.chief.dsh.pluginOptions,profile.dsh.pluginOptions);
  assert.equal(result.roleModels.chief.deepseek.pluginOptions,undefined);
  profile.dsh.pluginOptions = [];
  assert.throws(()=>decodeSettings(settings),TypeError);
});

test('direct GPT API settings survive independent opt-ins to either Dot model', () => {
  const settings = structuredClone(DEFAULT_SETTINGS);
  const {assistant, chief, staff} = settings.roleModels;
  assistant.plugin = 'dot-sol';
  assistant.chatgpt = {baseUrl: 'https://api.openai.com/v1', model: 'gpt-6.2-sol-dot', key: 'fixture-key'};
  chief.plugin = 'dot-astra';
  staff.plugin = 'chatgpt';
  assert.deepEqual(decodeSettings(settings), settings);
  assert.equal(assistantConfigured(settings), true);
  assistant.plugin = 'chatgpt';
  assert.equal(assistantConfigured(settings), true);
  assistant.chatgpt.key = '';
  assert.equal(assistantConfigured(settings), false);
});

test('paired phone model readiness displays the host snapshot without network probes', () => {
  const settings = structuredClone(DEFAULT_SETTINGS);
  const assistant = settings.roleModels.assistant;
  assistant.plugin = 'dsh';
  assistant.dsh = { baseUrl:'', key:'', model:'paired-fixture' };
  try {
    assert.equal(assistantConfigured(settings), false);
    setPairedApiAvailability({});
    assert.equal(assistantConfigured(settings), true);
    assert.equal(pairedApiRoute('assistant',assistant), 'check');
    setPairedApiAvailability({roles:{assistant:{profile:'dsh',model:'paired-fixture'}}});
    assert.equal(pairedApiRoute('assistant',assistant), 'desktop');
    assert.equal(pairedApiRoute('chief',assistant), '');
    assert.equal(pairedApiRoute('staff',assistant), '');
    settings.roleModels.chief = structuredClone(assistant);
    setPairedApiAvailability({roles:{chief:{profile:'dsh',model:'paired-fixture'}}});
    assert.equal(assistantConfigured(settings), false);
    assert.equal(pairedApiRoute('chief', settings.roleModels.chief), 'desktop');
    assistant.dsh.model = 'other';
    assert.equal(assistantConfigured(settings), false);
    assistant.dsh.baseUrl = 'http://local.fixture/v1';
    assert.equal(assistantConfigured(settings), true);
    assert.equal(pairedApiRoute('assistant',assistant), '');
  } finally {
    setPairedApiAvailability(undefined);
  }
});
