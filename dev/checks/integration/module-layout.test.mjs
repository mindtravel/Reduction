import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import {repositoryRoot} from '../support/repository.cjs';
import {writeLayoutControl} from '../support/module-layout-fixture.mjs';

const chatRoot = 'plugin/standard/chat/src/';
const requiredMoves = [
  ['conversation/Conversation.kt', 'Conversation.kt', 'Conversation'],
  ['conversation/ChatController.kt', 'ChatController.kt', 'ChatController'],
  ['conversation/ChiefNotification.kt', 'ChiefNotification.kt', 'acceptChiefNotification'],
  ['conversation/ChiefConfirmation.kt', 'ChiefConfirmation.kt', 'confirmationInReply'],
  ['reply/SpeechResponseSplitter.kt', 'model/SpeechResponseSplitter.kt', 'SpeechResponseSplitter'],
  ['reply/ReplyContent.kt', 'model/ReplyContent.kt', 'ReplyContent'],
  ['reply/ReplySpeechPolicy.kt', 'model/ReplySpeechPolicy.kt', 'ReplySpeechPolicy'],
  ['context/ContextBudget.kt', 'model/ContextBudget.kt', 'ContextBudget'],
  ['context/ContextCheckpoint.kt', 'history/ContextCheckpoint.kt', 'ContextCheckpoint'],
  ['prompt/SystemPrompt.kt', 'model/SystemPrompt.kt', 'SystemPrompt'],
  ['diagnostics/ConversationDiagnostics.kt', 'ConversationDiagnostics.kt', 'ConversationDiagnostics'],
];
// Each runtime declaration and the one module that owns it.
const runtimeOwners = {ChatSession: 'runtime/chat/src/', ChatEngine: 'runtime/chat/src/', ChatCallbacks: 'runtime/chat/src/',
  ToolRegistry: 'runtime/tool/src/', LongResults: 'runtime/tool/src/', ChatGateway: 'runtime/model/src/', ChatRequest: 'runtime/model/src/'};
const portable = value => value.replaceAll('\\', '/');
const escaped = value => value.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
const ignored = new Set(['build', '.gradle', '.git', 'node_modules', 'test', 'tests', 'androidTest', 'resources']);

import {kotlinCode} from './module-inventory.mjs';
export {kotlinCode};

function walk(root, relative = '') {
  const directory = path.join(root, relative);
  if (!fs.existsSync(directory)) return [];
  return fs.readdirSync(directory, {withFileTypes: true}).flatMap(entry => {
    const name = portable(path.join(relative, entry.name));
    if (entry.isDirectory() && !ignored.has(entry.name) && !entry.name.startsWith('.')) return walk(root, name);
    return entry.isFile() && /\.(kt|kts|gradle)$/.test(name) ? [name] : [];
  });
}
function declarations(code) {
  const result = [];
  let position = 0, depth = 0;
  for (const match of code.matchAll(/\b(?:class|interface|object|typealias)\s+([A-Za-z_]\w*)|\bfun\s+(?:<[^>\n]+>\s*)?(?:[\w.<>?]+\.)?([A-Za-z_]\w*)\s*\(/g)) {
    while (position < match.index) { if (code[position] === '{') depth++; if (code[position] === '}') depth--; position++; }
    if (depth === 0) result.push(match[1] || match[2]);
  }
  return result;
}
function describe(root, relative) {
  const raw = fs.readFileSync(path.join(root, relative), 'utf8'), code = kotlinCode(raw);
  const imports = [...code.matchAll(/^\s*import\s+([\w.]+(?:\*)?)(?:\s+as\s+(\w+))?/gm)]
    .map(match => ({name: match[1], alias: match[2]}));
  return {relative, raw, code, imports, package: /^\s*package\s+([\w.]+)/m.exec(code)?.[1], names: declarations(code)};
}
function uses(row, qualified) {
  const leaf = qualified.split('.').at(-1), pkg = qualified.slice(0, -leaf.length - 1);
  if (new RegExp('\\b' + escaped(qualified).replaceAll('\\.', '\\s*\\.\\s*') + '\\b').test(row.code)) return true;
  for (const item of row.imports) {
    if (item.name === qualified || item.name.startsWith(qualified + '.')) return true;
    if (item.name === pkg + '.*' && new RegExp('\\b' + escaped(leaf) + '\\b').test(row.code)) return true;
  }
  return row.package === pkg && new RegExp('\\b' + escaped(leaf) + '\\b').test(row.code);
}
function hasImplementation(row, name) {
  if (!row || !row.names.includes(name)) return false;
  // A marker class or typealias does not establish the extracted implementation.
  return /\bfun\b[\s\S]*(?:=|\{)/.test(row.code) ||
    /\bclass\s+\w+\s*\([^{}]*\b(?:val|var)\s+\w+\s*:/.test(row.code) ||
    /\b(?:class|object)\b[\s\S]*\b(?:val|var)\s+\w+\s*(?::[^=\n{]+)?\s*=/.test(row.code);
}

export function inspectModuleLayout(root) {
  const rows = ['app', 'plugin', 'runtime', 'platform', 'data'].flatMap(name => walk(root, name))
    .filter(name => name.endsWith('.kt')).map(name => describe(root, name));
  const byPath = new Map(rows.map(row => [row.relative, row]));
  const errors = [];
  const fail = (edge, message) => errors.push(edge + ': ' + message);
  for (const [next, old, symbol] of requiredMoves) {
    const target = chatRoot + next, row = byPath.get(target);
    if (!hasImplementation(row, symbol)) fail('ML01', target + ' must own executable ' + symbol + ' (empty directories, comments and marker declarations do not count)');
    if (byPath.get(chatRoot + old)?.names.length) fail('ML01', 'old production implementation remains: ' + chatRoot + old);
    for (const other of rows.filter(value => value.relative.startsWith(chatRoot) && value.relative !== target))
      if (other.names.includes(symbol)) fail('ML01', symbol + ' is still declared outside its agreed owner: ' + other.relative);
  }

  const deliveryPath = 'plugin/harness/shared/src/TaskAnswerDelivery.kt';
  const service = byPath.get(deliveryPath);
  const desktop = byPath.get('app/desktop-host/src/host/Desktop.kt');
  if (!hasImplementation(service, 'TaskAnswerDelivery')) fail('ML02', deliveryPath + ' must implement task-answer delivery');
  if (!desktop) fail('ML02', 'Desktop source is missing');
  if (desktop) {
    if (/\.\s*(?:pendingDeliveries|finishDelivery)\s*\(/.test(desktop.code) ||
        /\bfun\s+answerAuthorized\s*\(/.test(desktop.code) ||
        /\.\s*nameUUIDFromBytes\s*\([^;]*\bdeliveryId\b/.test(desktop.code))
      fail('ML02', 'Desktop still implements the delivery queue, acknowledgement, authorization or delivery identity');
    if (service) {
      const qualified = service.package + '.TaskAnswerDelivery';
      function invokesDelivery(host) {
        const aliases = ['TaskAnswerDelivery', qualified, ...host.imports.filter(item => item.name === qualified && item.alias).map(item => item.alias)];
        const typePattern = aliases.map(escaped).join('|');
        const binding = new RegExp('\\b(?:val|var)\\s+(\\w+)\\s*(?::\\s*(?:' + typePattern + ')\\b|(?:=|by\\s+lazy\\s*\\{)\\s*(?:' + typePattern + ')\\s*\\()', 'g');
        const names = [...host.code.matchAll(binding)].map(match => match[1]);
        if (/\bobject\s+TaskAnswerDelivery\b/.test(service.code)) names.push(...aliases);
        const methods = [...service.code.matchAll(/\bfun\s+(\w+)\s*\(/g)].map(match => match[1]);
        const called = names.some(name => methods.some(method => new RegExp('\\b' + escaped(name) + '\\s*(?:\\.\\s*' + escaped(method) + '\\s*\\(|::\\s*' + escaped(method) + '\\b)').test(host.code)));
        return uses(host, qualified) && called;
      }
      const legacy = byPath.get('plugin/harness/legacy/host/src/LegacyHarness.kt');
      const native = byPath.get('plugin/harness/superagent/host/src/SuperAgentHarness.kt');
      const provider = byPath.get('app/desktop-host/src/host/DesktopSuperAgentProvider.kt');
      const storeFactory = byPath.get('app/desktop-host/src/host/WorkspaceDatabases.kt');
      const bindsQuestionStore = storeFactory && provider?.package === storeFactory.package &&
        storeFactory.names.includes('SuperAgentHarness') &&
        /\bcom\.mindtravel\.reduction\.plugin\.harness\.superagent\.host\.SuperAgentHarness\s*\(\s*com\.mindtravel\.reduction\.plugin\.harness\.shared\.QuestionStore\s*\(\s*JdbcLedger\s*\(\s*questionFile\s*\)\s*\)/.test(storeFactory.code) &&
        /\bSuperAgentHarness\s*\(\s*questionFile\s*,/.test(provider.code) &&
        native && /\bval\s+assistantQuestions\s*:\s*QuestionStore\b/.test(native.code) &&
        /\bTaskAnswerDelivery\s*\(\s*assistantQuestions\s*,/.test(native.code);
      const viaHarness = /\bharness\s*\.\s*deliverQueuedAnswers\s*\(/.test(desktop.code)
        && desktop.code.includes('LegacyHarness(') && desktop.code.includes('desktopSuperAgentHarness(')
        && provider?.code.includes('SuperAgentHarness(') && /TaskHarness\s+by\s+harness\b/.test(provider.code)
        && legacy && invokesDelivery(legacy) && /\boverride\s+fun\s+deliverQueuedAnswers\s*\(\s*\)\s*\{[^}]*\.\s*deliverAll\s*\(/.test(legacy.code)
        && native && invokesDelivery(native)
        && /\boverride\s+fun\s+deliverQueuedAnswers\s*\(\s*\)\s*=\s*\w+\.deliverAll\(\)/.test(native.code)
        && bindsQuestionStore && !/\bWorkOrders\b/.test(native.code);
      if (!invokesDelivery(desktop) && !viaHarness) fail('ML02','Desktop must delegate queued answers to the delivery service through each selected harness');
      for (const operation of ['pendingDeliveries', 'finishDelivery'])
        if (!new RegExp('\\.\\s*' + operation + '\\s*\\(').test(service.code)) fail('ML02', 'TaskAnswerDelivery must own ' + operation + ' rather than leave it in Desktop');
    }
  }

  for (const [file, symbol] of [['PdfTranslation.kt', 'PdfTranslation'], ['CardConflictReview.kt', 'reviewCardConflict']]) {
    const owner = 'plugin/standard/cards/src/model/' + file, row = byPath.get(owner);
    if (!hasImplementation(row, symbol)) { fail('ML03', owner + ' must retain its card implementation'); continue; }
    for (const forbidden of rows.filter(value => value.relative.startsWith('runtime/chat/src/') || value.relative.startsWith('runtime/model/src/') || value.relative.startsWith('app/assembly/src/')))
      for (const name of forbidden.names.filter(name => ['ChatGateway', 'ChatRequest'].includes(name)))
        if (uses(row, forbidden.package + '.' + name)) fail('ML03', owner + ' references assembly-owned ' + forbidden.package + '.' + name);
  }

  const pure = rows.filter(row => row.relative.startsWith(chatRoot + 'reply/'));
  const forbiddenExternal = /\b(?:java\s*\.\s*(?:sql|net|awt)|javax\s*\.\s*(?:sql|swing|sound)|javafx|android|androidx|okhttp3|retrofit2|io\s*\.\s*ktor\s*\.\s*client|org\s*\.\s*(?:sqlite|h2)|com\s*\.\s*(?:squareup\s*\.\s*sqldelight|mindtravel\s*\.\s*reduction\s*\.\s*(?:feature\s*\.\s*voice|personal|storage)))\s*\./;
  const impureOwners = rows.filter(row => /^data\//.test(row.relative) || /^platform\//.test(row.relative) ||
    /^plugin\/standard\/(?:voice|ui)\//.test(row.relative) ||
    /^plugin\/standard\/chat\/src\/(?:conversation|history|diagnostics)\//.test(row.relative) ||
    /\/(?:http|transport)\//.test(row.relative) || forbiddenExternal.test(row.code));
  for (const row of pure) {
    if (forbiddenExternal.test(row.code)) fail('ML04', row.relative + ' imports or calls database, HTTP, voice or UI implementation');
    for (const owner of impureOwners) for (const name of owner.names)
      if (owner.package && uses(row, owner.package + '.' + name)) fail('ML04', row.relative + ' depends on impure owner ' + owner.relative + ' through ' + owner.package + '.' + name);
  }

  // Compiler coverage belongs to module-report-coverage.test.mjs. Equivalent
  // Gradle DSL spellings must not change this source-ownership result.
  if (!['data/build.gradle.kts', 'data/build.gradle'].some(file => fs.existsSync(path.join(root, file))))
    fail('ML05', 'data must remain a single existing Gradle module');
  for (const file of walk(root, 'data')) if (/\/build\.gradle(?:\.kts)?$/.test(file) && !['data/build.gradle.kts', 'data/build.gradle'].includes(file))
    fail('ML05', 'this migration must not introduce a data child Gradle module: ' + file);
  for (const rootName of ['storage', 'files', 'sync']) if (!rows.some(row => row.relative.startsWith('data/src/' + rootName + '/')))
    fail('ML05', 'data/src/' + rootName + ' must retain real production source');

  const accumulators = rows.filter(row => row.names.includes('ToolCallAccumulator'));
  if (accumulators.length !== 1 || !accumulators[0].relative.startsWith('runtime/lifecycle/src/'))
    fail('ML06', 'ToolCallAccumulator must have one owner in runtime/lifecycle/src');
  for (const [symbol, owner] of Object.entries(runtimeOwners)) {
    if (!rows.some(row => row.relative.startsWith(owner) && row.names.includes(symbol)))
      fail('ML06', symbol + ' must be owned by ' + owner.slice(0, -1));
    for (const other of rows.filter(row => row.relative.startsWith(chatRoot) || row.relative.startsWith('app/assembly/src/')))
      if (other.names.includes(symbol)) fail('ML06', symbol + ' has a second owner: ' + other.relative);
  }
  const forbidden = [
    ['runtime/chat/build.gradle.kts', /project\s*\(\s*":(?:plugin|app):/],
    ['app/assembly/build.gradle.kts', /project\s*\(\s*":plugin:standard:chat"/],
    ['plugin/harness/legacy/host/build.gradle.kts', /project\s*\(\s*":plugin:standard:(?:chat|workspace-tools)"/],
  ];
  for (const [file, pattern] of forbidden) {
    const target = path.join(root, file);
    if (!fs.existsSync(target)) {
      fail('ML06', file + ' is missing');
    } else if (pattern.test(kotlinCode(fs.readFileSync(target, 'utf8'), true))) {
      fail('ML06', file + ' depends on a higher-layer module');
    }
  }
  const chatSymbols = rows.filter(row => row.relative.startsWith(chatRoot));
  for (const row of rows.filter(value => value.relative.startsWith('app/assembly/src/')))
    for (const owner of chatSymbols) for (const name of owner.names)
      if (owner.package && uses(row, owner.package + '.' + name)) fail('ML06', row.relative + ' references chat-owned declaration ' + name);
  return {root: path.resolve(root), sourceFiles: rows.length, errors};
}

const observed = inspectModuleLayout(process.env.REDUCTION_MODULE_LAYOUT_ROOT || repositoryRoot(import.meta.url));
for (const [edge, description] of [
  ['ML01', 'chat responsibilities have real implementations at the agreed paths without duplicate old owners'],
  ['ML02', 'Windows delegates task-answer delivery to the selected Harness'],
  ['ML03', 'card model features remain in cards without assembly model calls'],
  ['ML04', 'reply policies remain independent of database, HTTP, voice and UI implementations'],
  ['ML05', 'data keeps its three production roots in one Gradle module'],
  ['ML06', 'runtime owns chat orchestration and the host dependency directions are enforced'],
]) test('MODULE-LAYOUT ' + edge + ': ' + description, () => {
  assert.deepEqual(observed.errors.filter(message => message.startsWith(edge + ':')), [],
    'MODULE-LAYOUT ' + edge + '\n' + observed.errors.filter(message => message.startsWith(edge + ':')).join('\n'));
});

function control(t, mutation) {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'reduction-module-layout-control-'));
  t.after(() => fs.rmSync(root, {recursive: true, force: true}));
  writeLayoutControl(root);
  const put = (name, content) => { fs.mkdirSync(path.dirname(path.join(root, name)), {recursive: true}); fs.writeFileSync(path.join(root, name), content); };
  mutation?.(root, put);
  return inspectModuleLayout(root);
}
function fails(t, edge, mutation) {
  const report = control(t, mutation);
  assert(report.errors.some(message => message.startsWith(edge + ':')), 'negative control must reject ' + edge);
}
test('MODULE-LAYOUT controls: a synthetic conforming tree passes (not production behavior evidence)', t => {
  assert.deepEqual(control(t).errors, []);
});
test('MODULE-LAYOUT controls: empty destination, marker declaration, package-only move and hidden duplicate fail', t => {
  for (const body of ['', '// class Conversation { fun send() = Unit }', 'package fixture.chat\nclass Conversation', 'package fixture.chat\nclass Conversation {}'])
    fails(t, 'ML01', (_root, put) => put(chatRoot + 'conversation/Conversation.kt', body));
  fails(t, 'ML01', (root, put) => { fs.unlinkSync(path.join(root, chatRoot + 'conversation/Conversation.kt')); put(chatRoot + 'Conversation.kt', 'package fixture.chat.conversation\nclass Conversation { fun send() = Unit }'); });
  fails(t, 'ML01', (_root, put) => put(chatRoot + 'renamed/Other.kt', 'package changed\nclass Conversation { fun send() = Unit }'));
});
test('MODULE-LAYOUT controls: unused delivery marker and retained Desktop queue logic fail', t => {
  fails(t, 'ML02', (_root, put) => put('app/desktop-host/src/host/Desktop.kt', 'package fixture.host\nimport fixture.company.TaskAnswerDelivery\nclass Desktop { val answers = TaskAnswerDelivery() }'));
  fails(t, 'ML02', (root) => fs.appendFileSync(path.join(root, 'app/desktop-host/src/host/Desktop.kt'), '\nfun hidden(orders: Orders) = orders . finishDelivery(1)'));
});
test('MODULE-LAYOUT controls: card imports, wildcard imports, old same-package symbols and qualified calls are rejected', t => {
  for (const source of [
    'import com.mindtravel.reduction.runtime.model.ChatGateway as Model\nclass PdfTranslation(val model: Model) { fun run() = Unit }',
    'import com.mindtravel.reduction.runtime.model.*\nclass PdfTranslation { fun run() = ChatRequest("x") }',
    'class PdfTranslation { fun run() = com.mindtravel.reduction.runtime.model.ChatRequest("x") }',
  ]) fails(t, 'ML03', (_root, put) => put('plugin/standard/cards/src/model/PdfTranslation.kt', 'package com.mindtravel.reduction.plugin.standard.cards.model\n' + source));
  fails(t, 'ML03', (_root, put) => put('plugin/standard/cards/src/model/PdfTranslation.kt', 'package com.mindtravel.reduction.runtime.model\nclass PdfTranslation { fun run() = ChatRequest("x") }'));
});
test('MODULE-LAYOUT controls: reply import aliases, star imports, qualified calls and interpolation cannot hide effects', t => {
  for (const body of [
    'import java.sql.DriverManager as DB\nfun forbidden() = DB.getConnection("x")',
    'import fixture.storage.*\nfun forbidden() = Entry()',
    'fun forbidden() = com.mindtravel.reduction.plugin.standard.voice.SpeechController().speak("x")',
    'fun forbidden() = "${java.sql.DriverManager.getConnection("x")}"',
    'import fixture.ui.View as Widget\nfun forbidden() = Widget().show()',
    'fun forbidden() = okhttp3.OkHttpClient()',
  ]) fails(t, 'ML04', (_root, put) => put(chatRoot + 'reply/Extra.kt', 'package fixture.reply\n' + body));
});
test('MODULE-LAYOUT controls: documentation, strings, nested comments and string URLs do not create dependencies', t => {
  const report = control(t, (_root, put) => put(chatRoot + 'reply/Documentation.kt',
    'package fixture.reply\n/* outer /* import java.sql.DriverManager */ still comment */\n' +
    '// import fixture.ui.View\nval example = "http://example.invalid/java.sql.DriverManager"\n' +
    'val documentation = """com.mindtravel.reduction.plugin.standard.voice.SpeechController()"""\n' +
    'val quoted = "escaped \\" words"\n'));
  assert.deepEqual(report.errors, []);
});
test('MODULE-LAYOUT controls: child data module and lost production root fail', t => {
  fails(t, 'ML05', (_root, put) => put('data/storage/build.gradle.kts', 'plugins { kotlin("jvm") }'));
  fails(t, 'ML05', root => fs.unlinkSync(path.join(root, 'data/src/sync/Entry.kt')));
});
test('MODULE-LAYOUT controls: equivalent Gradle source-root spellings preserve data ownership', t => {
  for (const body of [
    'plugins { kotlin("jvm") }\nval productionRoots = listOf("sync/src", "files/src", "storage/src")\nkotlin { sourceSets.named("main") { kotlin.setSrcDirs(productionRoots) } }',
    'plugins { kotlin("jvm") }\nkotlin.sourceSets.getByName("main").kotlin.setSrcDirs(listOf("storage/src", "files/src", "sync/src"))',
  ]) assert.deepEqual(control(t, (_root, put) => put('data/build.gradle.kts', body)).errors, []);
});
test('MODULE-LAYOUT controls: runtime chat files may move or be renamed within their module', t => {
  const report = control(t, root => {
    const source = path.join(root, 'runtime/chat/src');
    const destination = path.join(source, 'reorganized');
    const files = walk(root, 'runtime/chat/src');
    fs.mkdirSync(destination, {recursive: true});
    for (const [index, file] of files.entries()) fs.renameSync(path.join(root, file), path.join(destination, 'Unit' + index + '.kt'));
  });
  assert.deepEqual(report.errors, []);
});
test('MODULE-LAYOUT controls: assembly copy, missing implementation and reverse dependencies fail', t => {
  fails(t, 'ML06', (_root, put) => put(chatRoot + 'hidden/Engine.kt', 'package fixture.hidden\nclass ChatSession { fun run() = Unit }'));
  fails(t, 'ML06', (root) => fs.unlinkSync(path.join(root, 'runtime/chat/src/ChatSession.kt')));
  fails(t, 'ML06', (root, put) => {
    const source = path.join(root, 'runtime/chat/src/ChatSession.kt');
    put(chatRoot + 'hidden/Engine.kt', fs.readFileSync(source, 'utf8'));
    fs.unlinkSync(source);
  });
  fails(t, 'ML06', (root) => fs.appendFileSync(path.join(root, 'app/assembly/build.gradle.kts'), '\ndependencies { api(project(":plugin:standard:chat")) }'));
  fails(t, 'ML06', (_root, put) => put('app/assembly/src/chat/Hidden.kt', 'package fixture.assembly\nimport fixture.chat.Conversation as Chat\nfun hidden() = Chat()'));
});
