import {importSource} from '../../../../support/browser/source-modules.mjs';
import { readFileSync } from 'node:fs';
import assert from 'node:assert/strict';
import { test, beforeEach, afterEach } from 'node:test';
const { decodeSettings, decodeSettingsSaveReceipt, decodeModelSettingsConflict, decodeHistory, decodePcInfo, decodeDesktopSignal, decodeDesktopNative, decodeChatSnapshot, decodeCardChange, decodeCardSnapshot, decodeCardChangeSource } = await importSource('js/core/host-payload.js');
const { bindNativeEvents, events } = await importSource('js/core/native-events.js');
const { DEFAULT_SETTINGS, assistantConfigured, pairedApiRoute } = await importSource('js/core/settings-defaults.js');

import {modelResolutionCases, installModelResolutionFixture} from '../../settings/model-resolution-fixture.mjs';
import {openPreview} from '../../../../support/browser/browser-fixture.mjs';
import {previewSettings,sharedSettingsFixture} from '../../../../support/browser/settings-fixture.mjs';

function setPairedApiAvailability(value) { window.modelResolutionFixture.paired = value; }
beforeEach(() => {
  globalThis.document = {documentElement:{classList:{contains:()=>false}}};
  globalThis.window = {Android:{}};
  installModelResolutionFixture(modelResolutionCases);
});
afterEach(() => { delete globalThis.window; delete globalThis.document; });

test('chat snapshots preserve raw reply whitespace and require identifiable history and complete tool receipts', () => {
  const snapshot = {signal:'chatSnapshot', epoch:'host-a', sequence:4,
    history:[{id:'origin',at:1,role:'user',content:'问题'}], playingId:null,
    active:{id:'reply',originMessageId:'origin',content:'    code\n\n## 标题\n',phase:'text',status:'回复中…',
      tools:[{name:'read_card',summary:'读取',argumentsJson:'{}',state:'done',durationMs:4,result:'  原始回执\n'}]}};
  assert.deepEqual(decodeChatSnapshot(snapshot), snapshot);
  assert.deepEqual(decodeDesktopSignal(snapshot), snapshot);
  assert.equal(decodeChatSnapshot({...snapshot,active:null}).active,null);
  assert.equal(decodeChatSnapshot({...snapshot,active:{...snapshot.active,originMessageId:''}}).active.originMessageId,'');
  for (const change of [{epoch:''},{sequence:-1},{sequence:Number.MAX_SAFE_INTEGER + 1},{playingId:1},{speaking:false},
    {history:[]},{active:{...snapshot.active,phase:'unknown'}},
    {active:{...snapshot.active,tools:[{name:'read',summary:'',argumentsJson:'{}',state:'done'}]}},
    {active:{...snapshot.active,tools:[{name:'read',summary:'',argumentsJson:'{}',state:'running',durationMs:0,result:''}]}}]) {
    assert.throws(() => decodeChatSnapshot({...snapshot,...change}),TypeError);
  }
  const event = {fn:'onReplyBegin',args:['reply','问题'],epoch:'host-a',sequence:5,originMessageId:'origin',playingId:null};
  assert.deepEqual(decodeDesktopNative(event,'native'),event);
  assert.equal(decodeDesktopNative({fn:'onChatToken',args:['reply','\n'],epoch:'host-a',sequence:6,playingId:null},'native').args[1],'\n');
  for (const change of [{sequence:0},{sequence:'5'},{args:{}},{epoch:''}])
    assert.throws(() => decodeDesktopNative({...event,...change},'native'),TypeError);
});


test('card change and snapshot sources accept only known kinds, short labels and whitelisted fields', () => {
  const source = {kind:'assistant', label:'整理卡片任务'};
  assert.deepEqual(decodeCardChange({revision:'a'.repeat(64), source}, 'change'), {revision:'a'.repeat(64), source});
  assert.deepEqual(decodeCardChange('a'.repeat(64), 'change'), {revision:'a'.repeat(64)});
  assert.deepEqual(decodeCardSnapshot({cardId:'c', path:'卡', revision:'a'.repeat(64), scope:'b'.repeat(64),
    content:'<p>正文</p>', source, display:'<p>展示</p>'}, 'snapshot').source, source);
  for (const kind of ['self','assistant','device','import']) assert.deepEqual(decodeCardChangeSource({kind}, 'source'), {kind});
  assert.equal([...decodeCardChangeSource({kind:'device', label:'一二三四五六七八九十一二三四五六七八九十'}, 'source').label].length, 20);
  assert.throws(() => decodeCardChangeSource({kind:'device', label:'一二三四五六七八九十一二三四五六七八九十一'}, 'source'), TypeError);
  for (const bad of [{kind:'other'}, {kind:'assistant', label:' 前后空白 '}, {kind:'assistant', label:'两行\n标签'},
    {kind:'assistant', label:'长'.repeat(21)}, {kind:'assistant', body:'正文'}, {kind:'assistant', path:'/tmp/x'}])
    assert.throws(() => decodeCardChangeSource(bad, 'source'), TypeError);
  assert.throws(() => decodeCardChange({revision:'a'.repeat(64), source:{kind:'assistant', label:'ok'}, body:'正文'}, 'change'), TypeError);
  assert.throws(() => decodeCardChange({source:{kind:'device'}}, 'change'), TypeError);
});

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
  // Constructor metadata may be absent from the wire; inspect the actual NativeEvent arguments.
  const declarations = [...src.matchAll(/(?:class|object)\s+\w+(?:\s+@JvmOverloads\s+constructor)?(?:\(([^)]*)\))?\s*:\s*NativeEvent\("(on\w+)"([^)]*)\)/g)];
  const actual = Object.fromEntries(declarations.map(([,fields,name,args]) => {
    const types = Object.fromEntries([...(fields || '').matchAll(/(?:val\s+)?(\w+):\s*(String|Boolean|Int|Long)\??/g)]
      .map(([,field,type]) => [field,primitives[type]]));
    const forwarded = args.trim() ? args.replace(/^\s*,/,'').split(',').map(field => {
      assert.ok(types[field.trim()],name + ' forwards an unknown argument ' + field);
      return types[field.trim()];
    }) : [];
    return [name,forwarded];
  }));
  assert.equal(declarations.length,Object.keys(events).length,'every Kotlin wire event must be inspected');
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
  for (const change of [{pcPort:'22'}, {pcPort:65536}, {wakeWordEnabled:1},
    {agentDirectories:[{path:'/project'}]}, {roleModels:{...settings.roleModels, orchestrator:{...settings.roleModels.orchestrator,plugin:'../bad'}}},
    {roleModels:{...settings.roleModels, worker:{...settings.roleModels.worker,plugin:'constructor'}}},
    {promptLibrary:{versions:[],assistantId:'missing'}}]) {
    assert.throws(() => decodeSettings({...settings,...change}), TypeError);
  }
});

test('settings no longer expose or accept a user-selected default project', () => {
  const settings = structuredClone(DEFAULT_SETTINGS);
  assert.equal(Object.hasOwn(settings, 'pcProject'), false);
  assert.equal(Object.hasOwn(decodeSettings(settings), 'pcProject'), false);
  assert.throws(() => decodeSettings({...settings, pcProject:'/retired-project'}), /settings.pcProject/);
});

test('saving settings at phone and desktop widths never requests or publishes the internal project directory', async () => {
  const preview = await openPreview();
  try {
    for (const width of [390, 1120]) {
      const page = await preview.newPage();
      await page.setViewport({width, height:900});
      await page.evaluateOnNewDocument(initial => {
        let saved = initial;
        window.settingsEdits = [];
        const nativeFetch = window.fetch.bind(window);
        window.fetch = async (input, init) => {
          const url = new URL(typeof input === 'string' ? input : input.url, location.href);
          if (url.pathname === '/chief/tool-plugins') return Response.json({plugins: []});
          if (url.pathname === '/task-harness' && init?.method === 'POST') return Response.json({kind: 'selected', active: null, providers: []});
          return nativeFetch(input, init);
        };
        window.Android = {
          loadSettings:() => JSON.stringify(saved),
          loadHistory:() => '[]',
          saveSettings(raw) {
            const edit = JSON.parse(raw);
            window.settingsEdits.push(edit);
            saved = {...edit.settings,settingsContext:saved.settingsContext,modelSettings:saved.modelSettings};
            return JSON.stringify({version:1,ok:true,settings:saved});
          }
        };
      }, sharedSettingsFixture());
      await page.goto(preview.origin + '/?capture=1', {waitUntil:'load'});
      const result = await page.evaluate(async width => {
        const settings = await import('/js/features/settings/settings.js');
        document.documentElement.classList.toggle('desktop-client', width >= 900);
        settings.openSettings();
        const projectField = document.getElementById('pcProjectInput');
        const projectLabel = document.getElementById('settingsSheet').textContent.includes('默认项目目录');
        document.getElementById('assistantName').value = 'Managed workspace fixture';
        settings.saveSettingsForm();
        settings.openSettings();
        return {projectField:!!projectField, projectLabel, edits:window.settingsEdits,
          reopened:document.getElementById('assistantName').value};
      }, width);
      assert.equal(result.projectField, false);
      assert.equal(result.projectLabel, false);
      assert.equal(result.edits.length, 1);
      assert.equal(result.reopened, 'Managed workspace fixture');
      for (const snapshot of [result.edits[0].original, result.edits[0].settings]) {
        assert.equal(Object.hasOwn(snapshot, 'pcProject'), false);
        assert.deepEqual(snapshot.agentDirectories, []);
      }
      assert.deepEqual(page.previewErrors, []);
      await page.close();
    }
  } finally { await preview.close(); }
});
test('uninstalled model settings stay dormant and new configurable providers start empty', () => {
  const settings = structuredClone(DEFAULT_SETTINGS);
  const role = settings.roleModels.orchestrator;
  role.plugin = 'offline-provider';
  role[role.plugin] = {baseUrl:'https://example.invalid/v1',model:'saved',key:'fixture-only'};
  delete role.deepseek;
  const decoded = decodeSettings(settings).roleModels.orchestrator;
  assert.equal(decoded.plugin, role.plugin);
  assert.deepEqual(decoded[role.plugin], role[role.plugin]);
  assert.deepEqual(decoded.deepseek, {baseUrl:'',model:'',key:''});
});
test('a custom entry keeps its detected interface and headers, and an entry without them is unchanged', () => {
  const settings = structuredClone(DEFAULT_SETTINGS);
  const role = settings.roleModels.assistant;
  role.plugin = 'offline-provider';
  role[role.plugin] = {baseUrl:'https://example.invalid/v1',model:'saved',key:'fixture-only',
    protocol:'messages',headers:{'x-fixture':'1'},sessionHeader:'x-fixture-session'};
  assert.deepEqual(decodeSettings(settings).roleModels.assistant[role.plugin], role[role.plugin]);
  role[role.plugin] = {baseUrl:'https://example.invalid/v1',model:'saved',key:'fixture-only'};
  assert.deepEqual(Object.keys(decodeSettings(settings).roleModels.assistant[role.plugin]), ['baseUrl','model','key']);
  role[role.plugin].protocol = 1;
  assert.throws(() => decodeSettings(settings));
});
test('model settings from a newer release decode and keep fields this release does not know', () => {
  const settings = structuredClone(DEFAULT_SETTINGS);
  const role = settings.roleModels.assistant;
  role.plugin = 'offline-provider';
  role[role.plugin] = {baseUrl:'https://example.invalid/v1',model:'saved',key:'fixture-only',
    protocol:'messages',retryPolicy:{attempts:3},region:'eu'};
  role.fallback = 'deepseek';
  role.Limits = {tokens:4096};
  settings.roleModels.reviewer = structuredClone(settings.roleModels.worker);
  const decoded = decodeSettings(structuredClone(settings));
  assert.deepEqual(decoded.roleModels.assistant[role.plugin], role[role.plugin]);
  assert.equal(decoded.roleModels.assistant.fallback, 'deepseek');
  assert.deepEqual(decoded.roleModels.assistant.Limits, {tokens:4096});
  // The host keeps a role this form does not know when it saves.
  assert.equal(Object.hasOwn(decoded.roleModels, 'reviewer'), false);
  const hostile = structuredClone(settings);
  hostile.roleModels.assistant[role.plugin] = JSON.parse('{"baseUrl":"","model":"","key":"","__proto__":{"polluted":true}}');
  assert.throws(() => decodeSettings(hostile), TypeError);
  assert.throws(() => decodeSettings({...settings, roleModels:{...settings.roleModels,
    worker:{...settings.roleModels.worker, constructor:{}}}}), TypeError);
  role[role.plugin].model = 3;
  assert.throws(() => decodeSettings(settings), /settings.roleModels.assistant.offline-provider.model/);
});
test('three roles retain separate model configurations for the same provider and address', () => {
  const settings = structuredClone(DEFAULT_SETTINGS);
  for (const [name, role] of Object.entries(settings.roleModels)) {
    role.plugin = 'deepseek';
    role.deepseek = {baseUrl:'https://shared.example/v1', model:name + '-model', key:name + '-fixture-key'};
  }
  assert.deepEqual(decodeSettings(settings), settings);
  delete settings.roleModels.orchestrator.deepseek.key;
  assert.throws(() => decodeSettings(settings), /settings.roleModels.orchestrator.deepseek.key/);
});
test('history preserves user content verbatim and rejects invalid roles or timestamps', () => {
  const row = {id:'one',role:'assistant',at:0,content:'nullnull文本'};
  assert.deepEqual(decodeHistory([row]),[row]);
  for (const change of [{role:'tool'},{at:'0'},{content:false}]) assert.throws(() => decodeHistory([{...row,...change}]),TypeError);
});

test('history keeps summary and spoken separately while old rows with only speech still decode', () => {
  const current = {id:'current',role:'assistant',at:2,content:'正文',speech:'摘要',spoken:'口播'};
  assert.deepEqual(decodeHistory([current]),[current]);
  const legacy = {id:'legacy',role:'assistant',at:1,content:'正文',speech:'摘要'};
  assert.deepEqual(decodeHistory([legacy]),[legacy]);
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
  const profile = settings.roleModels.orchestrator;
  profile.plugin = 'deepseek';
  profile.deepseek.pluginOptions = {thinking:{type:'enabled'},reasoning_effort:'low',stop:['done']};
  profile['offline-provider'] = {baseUrl:'',model:'',key:''};
  const result = decodeSettings(settings);
  assert.deepEqual(result.roleModels.orchestrator.deepseek.pluginOptions,profile.deepseek.pluginOptions);
  assert.equal(result.roleModels.orchestrator['offline-provider'].pluginOptions,undefined);
  profile.deepseek.pluginOptions = [];
  assert.throws(()=>decodeSettings(settings),TypeError);
});

test('paired phone model readiness displays the host snapshot without network probes', () => {
  const settings = structuredClone(DEFAULT_SETTINGS);
  const assistant = settings.roleModels.assistant;
  assistant.plugin = 'deepseek';
  assistant.deepseek = { baseUrl:'', key:'', model:'paired-fixture' };
  try {
    assert.equal(assistantConfigured(settings), false);
    setPairedApiAvailability({});
    assert.equal(assistantConfigured(settings), true);
    assert.equal(pairedApiRoute('assistant',assistant), 'check');
    setPairedApiAvailability({roles:{assistant:{profile:'deepseek',model:'paired-fixture'}}});
    assert.equal(pairedApiRoute('assistant',assistant), 'desktop');
    assert.equal(pairedApiRoute('orchestrator',assistant), '');
    assert.equal(pairedApiRoute('worker',assistant), '');
    settings.roleModels.orchestrator = structuredClone(assistant);
    setPairedApiAvailability({roles:{orchestrator:{profile:'deepseek',model:'paired-fixture'}}});
    assert.equal(assistantConfigured(settings), false);
    assert.equal(pairedApiRoute('orchestrator', settings.roleModels.orchestrator), 'desktop');
    assistant.deepseek.model = 'other';
    assert.equal(assistantConfigured(settings), false);
    assistant.deepseek.baseUrl = 'http://local.fixture/v1';
    assert.equal(assistantConfigured(settings), false);
    assistant.deepseek.key = 'fixture-key';
    assert.equal(assistantConfigured(settings), true);
    assert.equal(pairedApiRoute('assistant',assistant), '');
  } finally {
    setPairedApiAvailability(undefined);
  }
});


test('shared model metadata preserves scope and per-role status without accepting forged synced facts',()=>{
  const settings=sharedSettingsFixture();
  assert.deepEqual(decodeSettings(settings).settingsContext,settings.settingsContext);
  const synced=structuredClone(settings);
  Object.assign(synced.modelSettings.roles.orchestrator,{syncState:'synced',confirmationState:'synced',confirmedPeers:['peer-a']});
  assert.equal(decodeSettings(synced).modelSettings.roles.orchestrator.syncState,'synced');
  for(const mutate of [
    x=>{x.settingsContext.libraryId='';},
    x=>{x.settingsContext.roleRevisions.worker=7;},
    x=>{x.modelSettings.roles.orchestrator.role='worker';},
    x=>{x.modelSettings.roles.orchestrator.revision='another-revision';},
    x=>{x.modelSettings.roles.orchestrator.syncState='synced';},
    x=>{x.modelSettings.roles.orchestrator.key='must-not-be-in-status';},
    x=>{x.modelSettings.roles.worker.syncState='connected';},
    x=>{delete x.settingsContext;}
  ]){const broken=structuredClone(settings);mutate(broken);assert.throws(()=>decodeSettings(broken),TypeError);}
});

test('settings receipts require versioned actual snapshots and reject Boolean or credential-bearing failures',()=>{
  const settings=sharedSettingsFixture();
  assert.deepEqual(decodeSettingsSaveReceipt({version:1,ok:true,settings}).settings,decodeSettings(settings));
  const error={version:1,ok:false,code:'revision_conflict',message:'safe'};
  assert.deepEqual(decodeSettingsSaveReceipt(error),error);
  for(const input of [true,false,'true',{version:1,ok:'true',settings},{version:2,ok:true,settings},
    {version:1,ok:true,settings:structuredClone(DEFAULT_SETTINGS)},{...error,settings},{...error,key:'private'}])
    assert.throws(()=>decodeSettingsSaveReceipt(input),TypeError);
});

test('explicit conflict reads carry complete atomic configurations and strictly typed role identities',()=>{
  const settings=sharedSettingsFixture(),configuration={plugin:'ext-other-device',
    'ext-other-device':{baseUrl:'https://fixture.invalid/v1',model:'remote-model',key:'synthetic-candidate-key',pluginOptions:{thinking:{type:'enabled'}}}};
  const input={version:1,ok:true,role:'worker',current:{id:null,configuration:settings.roleModels.worker},
    candidates:[{id:'candidate-1',configuration}],settingsContext:settings.settingsContext};
  assert.deepEqual(decodeModelSettingsConflict(input).candidates[0].configuration,configuration);
  for(const mutate of [
    x=>{x.role='unknown';},x=>{x.current.id='current';},x=>{x.candidates.push(x.candidates[0]);},
    x=>{x.candidates[0].configuration['ext-other-device'].key=3;},x=>{delete x.settingsContext;}
  ]){const broken=structuredClone(input);mutate(broken);assert.throws(()=>decodeModelSettingsConflict(broken),TypeError);}
});
