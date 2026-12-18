import fs from 'node:fs';
import path from 'node:path';
import {pathToFileURL} from 'node:url';
import {forbiddenImplementation} from './agent-tool-independence.mjs';
import {kotlinCode,moduleRoots,sourceOwnershipProblems} from './module-inventory.mjs';

const modules = {
  ':runtime:api': {directory:'runtime/api', projects:[':logging:diagnostics'], http:false},
  ':plugin:model:support': {directory:'plugin/model/support', projects:[':runtime:api', ':runtime:config', ':runtime:http', ':runtime:model', ':runtime:loading', ':runtime:permissions', ':logging:diagnostics', ':logging:runtime-adapter'], http:true},
  ':runtime:lifecycle': {directory:'runtime/lifecycle', projects:[':runtime:api', ':logging:diagnostics'], http:false},
};
const portable = value => value.replaceAll('\\', '/');
const under = (child, parent) => child === parent || child.startsWith(parent + '/');
const escaped = value => value.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
const fail = (code, message) => { throw new Error(code + ': ' + message); };
const pluginOwners = new Set(['core','device','harness','model','skill','skin','standard','tool']);

// The complete list of vendor request/response field names. Keep additions here rather than in
// several regular expressions: this is the one source of truth the boundary check compares
// against. A field may be named by the vendor adapters under plugin/model/**; runtime/http is the
// one neutral exception because it must redact hidden reasoning before diagnostics are recorded.
export const providerWireProtocolFields = Object.freeze([
  'reasoning_content',
  'dots_tool_lease',
  'dots_release_tool_lease',
  'inputModalities', 'allowProviderModelFallback', 'turn/start', 'thread/start', 'model/list',
]);
// A few vendors describe a mode in prose instead of a stable field name. These stay patterns
// because the surrounding sentence is provider-specific, but they live here with the field list.
export const providerWireProtocolPatterns = Object.freeze([
  ['thinking mode disabled', /thinking[^\n]{0,60}disabled/],
]);
export const providerWireProtocolOwners = Object.freeze([':plugin:model:']);
export const providerWireProtocolNeutralOwners = Object.freeze([
  [':runtime:http', 'redacts hidden provider reasoning before diagnostics are written'],
]);

// Source-level rules that have no structural equivalent. They are kept as named constants so a
// rule change is one edit instead of another copy of a regular expression.
export const reflectiveAccessPattern =
  /Class\s*\.\s*forName\s*\(|\.\s*loadClass\s*\(|getDeclared(?:Method|Constructor|Field)\s*\(|java\.lang\.reflect|kotlin\.reflect/;
export const silentServiceFallbackPattern =
  /\bServiceLoader\.load\([^;{}]{0,500}?\.(?:firstOrNull|singleOrNull)\(\)[^;{}]{0,180}?\?:\s*(?!(?:error|throw|return|TODO)\b)[\w.]+\s*\(/;

// Plugins are discovered through ServiceLoader; the contract lives in runtime:loading.
const pluginRegistryService = 'META-INF/services/com.mindtravel.reduction.runtime.loading.plugin.Plugin';
// A plugin may keep a truly process-wide cache only when it is listed here with a reason. The key
// is the plugin class followed by the singleton field name. Leave empty unless the cache cannot
// live on a host service or an instance.
export const pluginSharedStateAllowlist = new Map([
  // 'com.example.Plugin#cache': 'why a single process-wide cache is required',
]);
// The application roots sit above the plugins. They assemble concrete implementations but
// must compile only their own sources; a plugin may never depend back on one of them.
const compositionDirectories = new Map([
  [':app:desktop-host', 'app/desktop-host'],
  [':app:desktop-superagent-host', 'app/desktop-superagent-host'],
  [':platform:android', 'platform/android'],
  [':platform:windows', 'platform/windows'],
  [':platform:wsl', 'platform/wsl'],
]);
// Android is the current second assembly root: platform/android statically wires these plugins
// until the composition split into app/android and platform/android is complete.
const androidAssemblyPlugins = new Set([
  ':plugin:standard:cards:privacy', ':plugin:standard:cards:format', ':plugin:standard:chat', ':plugin:standard:cards',
  ':plugin:standard:tasks', ':plugin:standard:voice', ':plugin:standard:settings', ':plugin:skill',
  ':plugin:model:deepseek', ':plugin:model:completions', ':plugin:model:messages', ':plugin:device:mika',
]);
// Android unit tests exercise the SuperAgent runtime; they are not production composition.
const androidTestPlugins = new Set([':plugin:harness:superagent:runtime']);
// Standard plugins reach prompts and cards through runtime contracts; no exceptions remain.
const standardPluginExceptions = new Set();
// The SuperAgent assembly is a small host, not a second application: it must not pull
// hardware, voice, task UI, vendor connections, integration tools or the composition root.
const superAgentHostDependencies = new Set([
  ':runtime:api', ':runtime:chat', ':runtime:config', ':runtime:http', ':runtime:lifecycle',
  ':runtime:loading', ':runtime:model', ':runtime:permissions', ':runtime:platform', ':runtime:tool',
  ':runtime:workspace', ':data', ':logging:diagnostics', ':logging:runtime-adapter', ':logging:audit',
  ':app:desktop-common',
  ':platform:desktop-common',
  ':plugin:harness:shared', ':plugin:harness:superagent:core', ':plugin:harness:superagent:runtime',
  ':plugin:model:support',
  ':plugin:skill', ':plugin:standard:cards', ':plugin:standard:cards:format',
  ':plugin:standard:cards:privacy', ':plugin:standard:cards:tools', ':plugin:standard:chat',
  ':plugin:standard:settings', ':plugin:tool:search',
  ':plugin:tool:workspace', ':plugin:tool:support',
]);
// Test-only dependencies the production classpath never sees. These are explicit,
// per-owner exceptions rather than a relaxation of the production rules.
const testOnlyDependencies = new Map([
  // Android unit tests exercise the paired-relay routes in the desktop host without shipping
  // another application root on the production classpath.
  [':platform:android', new Map([
    ['testImplementation', new Set([':app:desktop-host'])],
  ])],
  // The harness host producer tests the worker search path against the real model vendor it
  // ships with, without putting that vendor on the production classpath.
  [':app:desktop-superagent-host', new Map([
    // The beta host test builds the real MemoStore/MemoTool to prove the `todo` tool reaches
    // workers. It is a test input, never a production dependency of the host.
    ['testImplementation', new Set([':plugin:standard:tasks', ':plugin:model:codex'])],
    ['testRuntimeOnly', new Set([':plugin:model:deepseek', ':plugin:model:codex'])],
    ['testRuntimeClasspath', new Set([':plugin:model:deepseek', ':plugin:model:codex', ':plugin:standard:tasks'])],
  ])],
]);
function explicitlyAllowedTestDependency(from, configuration, to) {
  return testOnlyDependencies.get(from)?.get(configuration)?.has(to) === true;
}
function forbiddenProject(from, to, configuration = '') {
  if (forbiddenImplementation(from, to)) return true;
  // A plugin is a leaf below the application roots; it may never depend on an app module.
  if (from.startsWith(':plugin:') && to.startsWith(':app:')) return true;
  if (from === ':app:desktop-superagent-host') return !superAgentHostDependencies.has(to);
  // The neutral desktop host module may use runtime, data, logging and standard plugins,
  // but it may not reach into another app root, a platform adapter or a harness plugin.
  if (from === ':app:desktop-common')
    return to.startsWith(':app:') || to.startsWith(':platform:') || to.startsWith(':plugin:harness:');
  const runtime = to.startsWith(':runtime:');
  if (from === ':platform:windows' || from === ':platform:wsl')
    return to !== ':platform:desktop-common' && to !== ':app:desktop-host' && !runtime;
  if (from === ':platform:desktop-common')
    return !runtime;
  if (from === ':platform:android') {
    if (to.startsWith(':app:')) return true;
    if (!to.startsWith(':plugin:')) return false;
    if (androidAssemblyPlugins.has(to)) return false;
    return !(/test/i.test(configuration) && androidTestPlugins.has(to));
  }
  if (from.startsWith(':platform:')) return to.startsWith(':app:');
  if (to.startsWith(':platform:')) return true;
  // Logging is infrastructure: runtime engines may use it, but it may not reach back into features.
  if (from.startsWith(':runtime:')) return !runtime && !to.startsWith(':logging:');
  // Logging itself is an infrastructure layer: audit records may use the data contracts.
  const fromLogging = from === ':logging' || from.startsWith(':logging:');
  if (fromLogging) return !(to === ':runtime:api' || to === ':data' || to === ':logging' || to.startsWith(':logging:'));
  // Device plugins own hardware integration; they may not depend on another plugin family.
  if (from.startsWith(':plugin:device:')) {
    const family = from.split(':').slice(0, 3).join(':');
    return !runtime && !to.startsWith(':logging:') && to !== ':data' &&
      to !== family && !to.startsWith(family + ':');
  }
  // plugin/tool/support is the library the tool plugins share; it is not itself a plugin.
  if (from.startsWith(':plugin:tool:')) return !runtime && !to.startsWith(from + ':') && to !== ':plugin:tool:support';
  if (from.startsWith(':plugin:harness:')) {
    const family = from.split(':').slice(0, 4).join(':');
    return !runtime && to !== family && !to.startsWith(family + ':') && to !== ':plugin:harness:shared';
  }
  if (from.startsWith(':plugin:standard:')) {
    if (/^:(?:plugin:harness|app):/.test(to)) return true;
    const family = from.split(':').slice(0, 4).join(':');
    const sameStandardFamily = to === family || to.startsWith(family + ':');
    if (sameStandardFamily) return false;
    const crossStandardOrSkill = to.startsWith(':plugin:standard:') || to === ':plugin:skill';
    return crossStandardOrSkill && !standardPluginExceptions.has(from + '->' + to);
  }
  return false;
}
export function forbiddenDependencyEdges(report) {
  const edges = [];
  // A resources-only project can still declare forbidden dependencies.
  const modulesById = new Map((report.sourceOwners ?? []).map(row => [row?.id, row]));
  for (const row of report.modules) modulesById.set(row.id, row);
  for (const module of modulesById.values()) {
    if (!module) continue;
    for (const configuration of module.declaredProjects ?? []) {
      // A packaging configuration ships a separate program through the distribution's
      // copy spec; it is not a code classpath of this module.
      if (configuration.packaging === true) continue;
      for (const target of configuration.projects) {
        if (explicitlyAllowedTestDependency(module.id, configuration.name, target)) continue;
        if (forbiddenProject(module.id, target, configuration.name) || /compileonly$/i.test(configuration.name))
          edges.push({from:module.id, configuration:configuration.name, to:target});
      }
    }
    for (const configuration of module.configurations ?? []) {
      for (const target of configuration.directProjects ?? configuration.projects ?? []) {
        if (explicitlyAllowedTestDependency(module.id, configuration.name, target)) continue;
        if (forbiddenProject(module.id, target, configuration.name))
          edges.push({from:module.id, configuration:configuration.name, to:target});
      }
      if (module.id === ':runtime:api' || module.id === ':runtime:lifecycle' || module.id === ':plugin:model:support') {
        // These low-level modules also constrain their complete resolved classpaths.
        const allowed = modules[module.id].projects;
        for (const target of configuration.projects ?? []) {
          if (!allowed.includes(target) && !edges.some(edge => edge.from === module.id &&
              edge.configuration === configuration.name && edge.to === target))
            edges.push({from:module.id, configuration:configuration.name, to:target});
        }
      }
    }
  }
  return edges;
}

export function hardcodedSettings(report) {
  // Inspect authored inputs. Generated BuildConfig fields contain values from the distribution config.
  const paths = new Set(report.sourceOwners.flatMap(owner => owner.sourceFiles.filter(
    source => !under(portable(source), portable(owner.directory) + '/build'))));
  for (const platform of ['windows', 'wsl']) {
    const directory = path.join(report.repository, 'platform', platform);
    if (fs.existsSync(directory)) {
      for (const entry of fs.readdirSync(directory, {withFileTypes:true})) {
        if (entry.isFile() && /^(?:start|open-panel).*?\.(?:sh|ps1)$/i.test(entry.name))
          paths.add(path.join(directory, entry.name));
      }
    }
    for (const extension of ['.py', '.ps1', '.cs', '.sh']) {
      for (const source of files(path.join(directory,'native'), extension)) paths.add(source);
    }
  }
  const rules = [
    ['port', /\b8780\b|\b(?:[\w]*[Pp]ort)\b["']?\s*(?::\s*(?:Int|Integer|Long)\s*)?(?:=|:|,)\s*["']?[1-9]\d{1,4}\b/],
    ['loopback address', /\b127\.0\.0\.1\b|["'](?:https?:\/\/)?(?:localhost|\[::1\]|::1)(?=[:/"'])/i],
    ['Windows installation path', /\bC:(?:\\|\/)/i],
    ['Unix executable path', /\/usr\/bin\//],
    ['fixed host', /\b(?:host(?:name)?|serverHost|bindHost|serverAddress)["']?\s*(?::\s*String\s*)?(?:=|:|,)\s*["'](?:[a-z\d-]+\.)+[a-z\d-]+["']/i],
    ['Git executable name', /\bgit\.exe\b/i],
    ['user directory', /(?:[A-Z]:[\\/]+Users[\\/]+[^$%"']|["']\/(?:home|Users)\/[\w.-]+\/)/i],
    ['browser executable', /[\\/](?:chrome|msedge|firefox)\.exe\b/i],
    ['fixed API endpoint', /(?:baseUrl|endpoint|endpointUrl|serverUrl|apiUrl)["']?\s*(?:=|:|,)\s*["']https?:\/\//i],
  ];
  const androidSources = path.join(report.repository, 'platform', 'android', 'src');
  const powershell = /\b(?:powershell|pwsh)\.exe\b|["'`](?:powershell|pwsh)(?=["'`]|\s+-)/i;
  const androidRules = [
    ['PowerShell path', powershell],
    ['Windows installation receipt', /[\w.-]+[\\/]+installation\.json\b/i],
  ];
  return [...paths].sort().flatMap(source => {
    const raw = fs.readFileSync(source, 'utf8');
    const code = /\.(kt|java|cs)$/.test(source) ? kotlinCode(raw, true) : raw;
    return code.split(/\r?\n/)
    .flatMap((line, index) => /^\s*(?:\/\/|\*|#)/.test(line) ? [] : rules
      .concat(under(portable(source), portable(androidSources)) ? androidRules : [])
      .filter(([, pattern]) => pattern.test(line))
      .map(([setting]) => ({file:portable(path.relative(report.repository, source)), line:index+1, setting})));
  });
}

export function pluginPlatformReferenceProblems(report) {
  const root = portable(fs.realpathSync(report.repository));
  const sources = new Set();
  for (const row of [...report.sourceOwners, ...(report.checkSourceOwners ?? []), ...(report.testOwners ?? [])])
    for (const source of row.sourceFiles ?? []) sources.add(portable(source));
  const issues = [];
  for (const source of sources) {
    if (!under(source, root + '/plugin')) continue;
    const code = kotlinCode(fs.readFileSync(source, 'utf8'));
    const match = /(?:java\.awt|javax\.imageio|\bandroid\.|\bandroidx\.)/.exec(code);
    if (match) issues.push({file:portable(path.relative(root, source)), reference:match[0].replace(/^\\b/, '')});
  }
  return issues;
}

export function packageOwnershipProblems(report) {
  const owners = new Map(), issues = new Set();
  for (const row of report.sourceOwners) for (const source of row.sourceFiles) {
    const name = /^package\s+([\w.]+)/m.exec(fs.readFileSync(source, 'utf8'))?.[1];
    if (!name) continue;
    const platformContract = row.id === ':runtime:platform' && name === 'com.mindtravel.reduction.runtime.platform';
    // The contract every plugin registers through lives in the runtime; plugin implementations do not.
    const pluginContract = row.id === ':runtime:loading' && name === 'com.mindtravel.reduction.runtime.loading.plugin';
    if (row.id.startsWith(':runtime:') && !platformContract && !pluginContract && /(?:^|\.)(?:feature|plugin|platform)(?:\.|$)/.test(name))
      issues.add(row.id+' declares an implementation package '+name);
    const previous = owners.get(name);
    if (previous && previous !== row.id) issues.add('package '+name+' is compiled by '+previous+' and '+row.id);
    else owners.set(name,row.id);
  }
  return [...issues];
}

// The desktop host must select a task harness through the neutral contract. Importing the
// SuperAgent host or engine packages directly would make a second harness impossible.
const desktopHostForbiddenImport =
  /\bcom\.mindtravel\.reduction\.(?:app\.desktopsuperagent|plugin\.harness\.superagent)\b/;
export function desktopHostHarnessImports(report) {
  const issues = [];
  for (const owner of report.sourceOwners ?? []) {
    if (owner.id !== ':app:desktop-host') continue;
    for (const source of owner.sourceFiles ?? []) {
      const code = kotlinCode(fs.readFileSync(source, 'utf8'));
      const match = desktopHostForbiddenImport.exec(code);
      if (match) issues.push({file: portable(path.relative(report.repository, source)), reference: match[0]});
    }
  }
  return issues;
}

// Subscription vendors report their own identity; generic modules and hosts must stay vendor-neutral.
export const codexPluginOwner = ':plugin:model:codex';
export const vendorIdentifierPattern = /codex/i;
// Orca is matched as a word, so identifiers such as orchestratorCalls do not count.
export const orcaPluginOwner = ':plugin:model:orca';
export const orcaIdentifierPattern = /(?<![a-z])(?:orca|Orca|ORCA)(?![a-z])/;
// Per-file exceptions: each entry names one identifier for an existing external desktop app window.
// A new exception requires a reason here; do not rename the identifier to get around the rule.
export const codexReferenceExceptions = new Map([
  ['app/desktop-host/src/host/SelectedDesktop.kt',
    'Names the external Codex desktop application window selected for desktop-session handoff, not the subscription model plugin.'],
]);
export function codexReferenceProblems(report) {
  const root = portable(fs.realpathSync(report.repository));
  const issues = [];
  for (const owner of report.sourceOwners ?? []) {
    for (const source of owner.sourceFiles ?? []) {
      const file = portable(path.relative(root, source));
      const code = kotlinCode(fs.readFileSync(source, 'utf8'), true);
      if (owner.id !== codexPluginOwner && !codexReferenceExceptions.has(file) && vendorIdentifierPattern.test(code))
        issues.push({owner:owner.id, file, reference:'Codex'});
      else if (owner.id !== orcaPluginOwner && orcaIdentifierPattern.test(code))
        issues.push({owner:owner.id, file, reference:'Orca'});
    }
  }
  return issues;
}

export function verifyTestOwners(report) {
  const root=portable(fs.realpathSync(report.repository));
  const owns=new Map();
  const production=new Map(report.sourceOwners.map(row=>[row.id, portable(row.directory)]));
  const testProjects = new Set();
  for (const row of report.testOwners ?? []) {
    if (testProjects.has(row.id)) fail('BM08', 'duplicate test owner '+row.id);
    testProjects.add(row.id);
    const integration = row.id.startsWith(':dev:checks:integration:');
    const directory=integration ? root + '/' + row.id.slice(1).replaceAll(':','/') : production.get(row.id);
    if (directory !== portable(row.directory)) fail('BM08', row.id+' has no matching production compiler owner');
    const mirrored=root+'/tests/'+portable(path.relative(root,directory));
    for (const file of [...(row.sourceRoots ?? []), ...row.sourceFiles]) {
      const source=portable(file);
      if (!under(source,directory) && !under(source,mirrored))
        fail('BM08', row.id+' compiles tests from another owner: '+source);
      const previous=owns.get(source);
      if (previous && previous !== row.id)
        fail('BM08', source+' is a test input of '+previous+' and '+row.id);
      owns.set(source,row.id);
    }
  }
}

export function verifySourceLayout(report) {
  // Since the flattening, platform/<os>/src and resources are the live roots, not retired ones.
  const retired = ['runtime/chat/src/app'];
  for (const directory of retired) {
    const target=path.join(report.repository,directory);
    const entry=fs.lstatSync(target,{throwIfNoEntry:false});
    if (entry?.isSymbolicLink() || ['.kt','.java','.py','.js','.json'].some(extension=>files(target,extension).length))
      fail('BM09', 'retired source root '+directory);
  }

  const generated = new Set(['build','.gradle','.git','.kotlin','node_modules','dist','__pycache__']);
  const visited = new Set();
  function rejectLinks(directory) {
    if (visited.has(directory) || !fs.existsSync(directory)) return;
    visited.add(directory);
    for (const entry of fs.readdirSync(directory,{withFileTypes:true})) {
      if (generated.has(entry.name)) continue;
      const current=path.join(directory,entry.name);
      if (entry.isSymbolicLink()) fail('BM09','symbolic link in module sources '+portable(path.relative(report.repository,current)));
      if (entry.isDirectory()) rejectLinks(current);
    }
  }
  for (const owner of report.sourceOwners) rejectLinks(owner.directory);
}
function classified(directory) {
  const [first, second] = directory.split('/');
  if (first === 'plugin') return pluginOwners.has(second);
  return moduleRoots.includes(first);
}
function files(directory, extension) {
  if (!fs.existsSync(directory)) return [];
  return fs.readdirSync(directory, {withFileTypes:true}).flatMap(entry => {
    const name=path.join(directory,entry.name);
    if(entry.isDirectory()) return files(name,extension);
    return entry.isFile() && name.endsWith(extension) ? [name] : [];
  });
}

// Read the class-file constant pool, including descriptor-only type references. No application code is loaded.
export function classReferences(bytes) {
  if(bytes.readUInt32BE(0)!==0xcafebabe) throw Error('Not a JVM class file');
  const pool=Array(bytes.readUInt16BE(8));
  let offset=10;
  for(let i=1;i<pool.length;i++) {
    const tag=bytes[offset++];
    if(tag===1) {const length=bytes.readUInt16BE(offset);offset+=2;pool[i]=bytes.toString('utf8',offset,offset+length);offset+=length;}
    else if(tag===7) {pool[i]={class:bytes.readUInt16BE(offset)};offset+=2;}
    else if([3,4,9,10,11,12,17,18].includes(tag)) offset+=4;
    else if([5,6].includes(tag)) {offset+=8;i++;}
    else if([8,16,19,20].includes(tag)) offset+=2;
    else if(tag===15) offset+=3;
    else throw Error('Unknown JVM constant tag '+tag);
  }
  const name=pool[pool[bytes.readUInt16BE(offset+2)].class];
  const references=new Set();
  const strings=pool.filter(row=>typeof row==='string');
  for(const row of pool) if(row?.class) references.add(pool[row.class]);
  for(const text of strings) for(const match of text.matchAll(/L([a-zA-Z_$][\w$/]*);/g)) references.add(match[1]);
  // This also catches a reflected class name retained as a string literal.
  for(const text of strings) if(/^com\.mindtravel\.reduction\.[\w.$]+$/.test(text)) references.add(text.replaceAll('.','/'));
  return {name,references:[...references],strings};
}

function walkFiles(directory, predicate, skipped = new Set(['build', '.gradle', '.git', '.kotlin', 'node_modules', 'dist', '__pycache__'])) {
  if (!fs.existsSync(directory)) return [];
  return fs.readdirSync(directory, {withFileTypes:true}).flatMap(entry => {
    if (skipped.has(entry.name)) return [];
    const current = path.join(directory, entry.name);
    if (entry.isSymbolicLink()) return [];
    if (entry.isDirectory()) return walkFiles(current, predicate, skipped);
    return entry.isFile() && predicate(current) ? [current] : [];
  });
}

// Provider wire fields may only be named by the model adapter plugins. This is still a textual
// rule: a field name is data the vendor chooses, so there is no type or bytecode structure that
// can prove "no other module constructs this key".
export function providerProtocolProblems(report) {
  const root = portable(fs.realpathSync(report.repository));
  const issues = [];
  for (const owner of report.sourceOwners ?? []) {
    const adapter = providerWireProtocolOwners.some(prefix => owner.id.startsWith(prefix));
    const genericLoop = [':runtime:lifecycle',':runtime:model',':plugin:harness:superagent:runtime'].includes(owner.id);
    if (providerWireProtocolNeutralOwners.some(([id]) => owner.id === id)) continue;
    for (const source of owner.sourceFiles ?? []) {
      const code = kotlinCode(fs.readFileSync(source, 'utf8'), true);
      const file = portable(path.relative(root, source));
      if (adapter || genericLoop) {
        for (const field of ['submit_reply','SubmitReplyTool','harness/superagent-beta/master'])
          if (code.includes(field)) issues.push({owner:owner.id, file, field});
      }
      if (adapter) continue;
      for (const field of providerWireProtocolFields)
        if (code.includes(field)) issues.push({owner:owner.id, file, field});
      for (const [name, pattern] of providerWireProtocolPatterns)
        if (pattern.test(code)) issues.push({owner:owner.id, file, field:name});
    }
  }
  return issues;
}

function registryEntries(report) {
  const root = portable(fs.realpathSync(report.repository));
  const entries = new Map();
  // Registry files in test resources describe fixtures, not the production plugin set.
  const skipped = new Set(['build', '.gradle', '.git', '.kotlin', 'node_modules', 'dist', '__pycache__',
    'test', 'tests', 'androidTest', 'instrumentation', 'testFixtures']);
  for (const owner of report.sourceOwners ?? [])
    for (const registry of walkFiles(owner.directory, file => portable(file).endsWith('/' + pluginRegistryService), skipped))
      for (const line of fs.readFileSync(registry, 'utf8').split(/\r?\n/)) {
        const name = line.replace(/#.*$/, '').trim();
        if (name) entries.set(name, {owner:owner.id, registry:portable(path.relative(root, registry))});
      }
  return entries;
}

function declaringSource(owner, className) {
  const simple = className.split('.').at(-1);
  const pkg = className.slice(0, -simple.length - 1);
  const packagePattern = new RegExp('^\\s*package\\s+' + escaped(pkg) + '\\s*$', 'm');
  const declaration = new RegExp('\\b(?:class|object)\\s+' + escaped(simple) + '\\b');
  for (const source of owner.sourceFiles ?? []) {
    const code = kotlinCode(fs.readFileSync(source, 'utf8'));
    if (packagePattern.test(code) && declaration.test(code)) return source;
  }
  return null;
}

function singletonObjectBodies(code) {
  const bodies = [];
  const pattern = /\bcompanion\s+object\s*\{|\bobject\s+[A-Za-z_]\w*\s*(?::[^{}]*)?\{/g;
  let match;
  while ((match = pattern.exec(code))) {
    const open = match.index + match[0].length - 1;
    let depth = 0, end = -1;
    for (let index = open; index < code.length; index++) {
      if (code[index] === '{') depth++;
      else if (code[index] === '}' && --depth === 0) { end = index; break; }
    }
    if (end > open) bodies.push(code.slice(open + 1, end));
  }
  return bodies;
}

function mutableSingletonFields(body) {
  const fields = [];
  for (const match of body.matchAll(/\bvar\s+([A-Za-z_]\w*)/g)) fields.push({name:match[1], kind:'var'});
  for (const match of body.matchAll(/\bval\s+([A-Za-z_]\w*)\s*(?::\s*[^=\n]+)?=\s*([^\n]+)/g))
    if (/\b(?:mutableListOf|mutableMapOf|mutableSetOf|arrayListOf|hashMapOf|hashSetOf|\w*ArrayList|\w*HashMap|\w*HashSet|\w*ArrayDeque)\b/.test(match[2]))
      fields.push({name:match[1], kind:'mutable collection'});
  for (const match of body.matchAll(/\bval\s+([A-Za-z_]\w*)\s*:\s*(?:MutableList|MutableMap|MutableSet|\w*ArrayList|\w*HashMap|\w*HashSet|\w*ArrayDeque)\b/g))
    fields.push({name:match[1], kind:'mutable collection'});
  return fields;
}

// A plugin factory is instantiated per host. That is safe only when the registered class is a
// constructible class (not an object singleton) and no object/companion object keeps mutable
// state. Instance fields are owned by the instance and are allowed.
export function pluginStateProblems(report) {
  const root = portable(fs.realpathSync(report.repository));
  const issues = [];
  for (const [className, registration] of registryEntries(report)) {
    const owner = (report.sourceOwners ?? []).find(row => row.id === registration.owner);
    if (!owner) continue;
    const source = declaringSource(owner, className);
    if (!source) {
      issues.push({plugin:className, file:registration.registry, reason:'registered plugin has no production source'});
      continue;
    }
    const file = portable(path.relative(root, source));
    const code = kotlinCode(fs.readFileSync(source, 'utf8'));
    const simple = className.split('.').at(-1);
    if (!new RegExp('\\bclass\\s+' + escaped(simple) + '\\b').test(code)) {
      issues.push({plugin:className, file, reason:'a registered plugin must be a class so each host can create its own instance'});
      continue;
    }
    const constructor = new RegExp('\\bclass\\s+' + escaped(simple) + '\\s*\\(([^)]*)\\)').exec(code);
    if (constructor && constructor[1].trim()) {
      issues.push({plugin:className, file, reason:'a registered plugin needs a no-argument constructor for ServiceLoader discovery'});
    }
    for (const body of singletonObjectBodies(code))
      for (const field of mutableSingletonFields(body)) {
        const key = className + '#' + field.name;
        if (!pluginSharedStateAllowlist.has(key))
          issues.push({plugin:className, file, reason:'object/companion object keeps mutable ' + field.kind + ' ' + field.name});
      }
    for (const match of code.matchAll(/^(?:private\s+|internal\s+|public\s+)?var\s+([A-Za-z_]\w*)/gm)) {
      const key = className + '#' + match[1];
      if (!pluginSharedStateAllowlist.has(key))
        issues.push({plugin:className, file, reason:'top-level var ' + match[1] + ' is shared mutable state'});
    }
  }
  return issues;
}

// Tool authorization must come from a provider's registered group, not from a hand-written set of
// tool names. A registration point may name the members it hands to ToolGroup.of; anywhere else a
// `val ...Tools/Capabilities/Permits = setOf("tool_a", "tool_b")` is a second authority list.
const toolNameRegistrationSites = new Set([
  'app/desktop-superagent-host/src/superagent/WorkspaceToolBindings.kt',
  'runtime/loading/src/tool/ToolGroup.kt',
  'runtime/permissions/src/TicketGrant.kt',
]);
const authorizationName = /(?:tools?|capabilit|allow|deny|role|permit|grant)/i;
const toolLike = /^[a-z][a-z0-9_]{1,}$/;
export function toolNameAuthorizationProblems(report) {
  const root = portable(fs.realpathSync(report.repository));
  const sources = (report.sourceOwners ?? []).flatMap(owner => (owner.sourceFiles ?? []).map(source =>
    ({owner: owner.id, source, file: portable(path.relative(root, source))})));
  // Tool names are read from the tools' own declarations, so this check keeps no second list.
  const declared = new Set();
  for (const {source} of sources) for (const match of kotlinCode(fs.readFileSync(source, 'utf8'), true)
      .matchAll(/\bToolSpec\s*\(\s*"([a-z][a-z0-9_]*)"/g)) declared.add(match[1]);
  const issues = [];
  for (const {owner, source, file} of sources) {
    if (toolNameRegistrationSites.has(file)) continue;
    const code = kotlinCode(fs.readFileSync(source, 'utf8'), true);
    for (const match of code.matchAll(/\b(?:val|var)\s+([A-Za-z_]\w*)\s*(?::[^=\n]+)?=\s*(?:setOf|listOf|linkedSetOf|mutableSetOf|hashSetOf|arrayOf)\s*\(([^)]*)\)/g)) {
      if (!authorizationName.test(match[1])) continue;
      // A plugin's own manifest lists the tools it provides; that is the registration source.
      if (match[1] === 'tools' && file.startsWith('plugin/')) continue;
      const names = [...match[2].matchAll(/"([a-z][a-z0-9_]*)"|'([a-z][a-z0-9_]*)'/g)]
        .map(row => row[1] ?? row[2]).filter(name => declared.has(name));
      if (names.length < 2) continue;
      issues.push({owner, file, declaration: match[1], tools: names});
    }
  }
  return issues;
}

// Every model-visible tool failure text comes from the shared component. Other production
// code must not assemble the prefix itself or turn a caught ToolProblem into model text.
export const toolFailureTextOwner = 'runtime/api/src/model/ToolFailures.kt';
function catchBodies(code, type) {
  const bodies = [];
  const pattern = new RegExp('catch\\s*\\(\\s*[A-Za-z_]\\w*\\s*:\\s*' + escaped(type) + '\\s*\\)\\s*\\{', 'g');
  let match;
  while ((match = pattern.exec(code))) {
    const open = match.index + match[0].length - 1;
    let depth = 0, end = -1;
    for (let index = open; index < code.length; index++) {
      if (code[index] === '{') depth++;
      else if (code[index] === '}' && --depth === 0) { end = index; break; }
    }
    if (end > open) bodies.push(code.slice(open + 1, end));
  }
  return bodies;
}
export function toolFailureTextProblems(report) {
  const root = portable(fs.realpathSync(report.repository));
  const issues = [];
  for (const owner of report.sourceOwners ?? []) {
    for (const source of owner.sourceFiles ?? []) {
      const file = portable(path.relative(root, source));
      if (file === toolFailureTextOwner) continue;
      const raw = fs.readFileSync(source, 'utf8');
      if (kotlinCode(raw, true).includes('工具执行失败'))
        issues.push({file, reason: 'assembles the tool failure prefix directly'});
      const code = kotlinCode(raw);
      for (const body of catchBodies(code, 'ToolProblem')) {
        if (/\bToolFailures\b/.test(body)) continue;
        if (/\b(?:HarnessToolResult|ToolExecution)\s*\(/.test(body) || /\.message\b/.test(body))
          issues.push({file, reason: 'builds a model-visible failure after catching ToolProblem'});
      }
    }
  }
  return issues;
}

export function verifyReport(report) {
  if(report.schema!==1 || !Array.isArray(report.modules) || !Array.isArray(report.sourceOwners) ||
     !report.sourceOwners.length) fail('BM00','invalid Gradle boundary report or missing compiler source ownership');
  const root=portable(fs.realpathSync(report.repository));
  const records=new Map(report.modules.map(row=>[row.id,row]));
  if(records.size!==report.modules.length) fail('BM00','duplicate module record');
  const forbidden = forbiddenDependencyEdges(report);
  if (forbidden.length) {
    const {from, configuration, to} = forbidden[0];
    fail('BM01',from+' '+configuration+' resolves forbidden project '+to);
  }
  // Application roots may assemble plugins but must not absorb plugin implementation sources.
  const compositionRows=[...compositionDirectories.keys()].map(id=>records.get(id)).filter(Boolean);
  if(!compositionRows.length) fail('BM00','missing application compiler source roots');
  for(const row of compositionRows) {
    const expected=root+'/'+compositionDirectories.get(row.id);
    if(portable(row.directory??'')!==expected)
      fail('BM02',row.id+' does not compile from '+compositionDirectories.get(row.id));
    for(const source of [...(row.sourceRoots??[]),...(row.sourceFiles??[])]) {
      const resolved=portable(source);
      if(!under(resolved,expected+'/src') && !under(resolved,expected+'/build'))
        fail('BM02',row.id+' mixes plugin implementation sources: '+resolved);
    }
    for(const source of row.sourceFiles??[]) {
      const name=/^package\s+([\w.]+)/m.exec(fs.readFileSync(source,'utf8'))?.[1];
      if(name && /(?:^|\.)plugin(?:\.|$)/.test(name))
        fail('BM02',row.id+' declares plugin implementation package '+name);
    }
    if(!row.classDirectories?.length) fail('BM00','application has no independently compiled production classes');
  }
  const applicationClasses=compositionRows.flatMap(row=>(row.classDirectories??[]).flatMap(directory=>files(directory,'.class')));
  if(!applicationClasses.length) fail('BM00','application has no independently compiled production classes');
  const genericRows=[];
  for(const row of report.modules) {
    if(Object.hasOwn(modules,row.id)) continue;
    genericRows.push(row);
    const rowDirectory=portable(row.directory??'');
    const relative=portable(path.relative(root,rowDirectory));
    if(!relative || relative.startsWith('..') || path.isAbsolute(relative))
      fail('BM02',row.id+' compiles outside the repository');
    if(!classified(relative)) fail('BM00','unclassified production module '+row.id);
    if(!row.sourceRoots?.length || !row.configurations?.length) fail('BM00','missing compiler inputs for '+row.id);
    for(const source of [...row.sourceRoots,...(row.sourceFiles??[])]) {
      const resolved=portable(source);
      if(!under(resolved,rowDirectory))
        fail('BM02',row.id+' compiles outside its module '+resolved);
    }
    if(!row.classDirectories?.length) fail('BM00',row.id+' has no independently compiled production classes');
  }
  const owners=new Map(), classFiles=[];
  for(const [id,rule] of Object.entries(modules)) {
    const row=records.get(id);
    if(!row) fail('BM00','missing real module '+id);
    const directory=root+'/'+rule.directory;
    if(portable(row.directory)!==directory) fail('BM02',id+' does not compile from '+rule.directory);
    if(!row.sourceRoots?.length || !row.configurations?.length) fail('BM00','missing compiler inputs for '+id);
    for(const source of row.sourceRoots) {
      const resolved=portable(source);
      if(!under(resolved,directory+'/src') && !under(resolved,directory+'/build/generated'))
        fail('BM02',id+' compiles another module source root '+resolved);
    }
    for(const source of row.sourceFiles??[]) {
      const resolved=portable(source);
      if(!under(resolved,directory+'/src')&&!under(resolved,directory+'/build/generated'))
        fail('BM02',id+' compiles a file owned outside its module '+resolved);
    }
    for(const configuration of row.configurations) {
      for(const target of configuration.projects) if(!rule.projects.includes(target))
        fail('BM01',id+' '+configuration.name+' resolves forbidden project '+target);
      for(const library of configuration.libraries) {
        const neutral=library.startsWith('org.jetbrains.kotlin:') || library==='org.jetbrains:annotations' || library==='org.json:json';
        const transport=rule.http && (library.startsWith('com.squareup.okhttp3:') || library.startsWith('com.squareup.okio:'));
        if(!neutral && !transport) fail('BM01',id+' '+configuration.name+' resolves forbidden library '+library);
      }
    }
    const compiled=row.classDirectories.flatMap(directory=>files(directory,'.class'));
    if(!compiled.length) fail('BM00',id+' has no independently compiled production classes');
    for(const file of compiled) {
      const entry=classReferences(fs.readFileSync(file));
      if(owners.has(entry.name)) fail('BM05','production class compiled by two modules: '+entry.name);
      owners.set(entry.name,id); classFiles.push({id,file,...entry});
    }
    for(const source of row.sourceRoots.flatMap(directory=>[...files(directory,'.kt'),...files(directory,'.java')])) {
      const code=fs.readFileSync(source,'utf8');
      if(reflectiveAccessPattern.test(code))
        fail('BM04',id+' uses reflective dependency access: '+portable(path.relative(root,source)));
    }
  }
  // The compiled classes above are authoritative. Other production types come from
  // Gradle's compiler inputs, including new modules and custom/generated source roots.
  const sourceOwnerIds=new Set(), sourceOwners=new Map();
  for(const row of report.sourceOwners) {
    if(!row || typeof row.id!=='string' || !row.id.startsWith(':') || sourceOwnerIds.has(row.id) || typeof row.directory!=='string' ||
       !Array.isArray(row.sourceFiles)) fail('BM00','invalid or duplicate compiler source owner');
    sourceOwnerIds.add(row.id);
    const directory=portable(row.directory);
    if(!under(directory,root) || directory===root) fail('BM02','source owner is outside the repository: '+row.id);
    const expectedId=':'+portable(path.relative(root,directory)).replaceAll('/',':');
    if(row.id!==expectedId)
      fail('BM02',row.id+' does not match compiler source directory '+directory+' ('+expectedId+')');
    for(const source of row.sourceFiles) {
      if(typeof source!=='string' || !/\.(kt|java)$/.test(source))
        fail('BM00','invalid compiler source file for '+row.id);
      const resolved=portable(source);
      if(!under(resolved,directory)) fail('BM02',row.id+' owns a compiler source outside its module: '+resolved);
      if(!fs.existsSync(source)) fail('BM00','compiler source file is missing: '+resolved);
      const prior=sourceOwners.get(resolved);
      if(prior && prior!==row.id) fail('BM05','compiler source belongs to two modules: '+resolved);
      sourceOwners.set(resolved,row.id);
      const code=fs.readFileSync(source,'utf8');
      if (reflectiveAccessPattern.test(code))
        fail('BM04', row.id+' uses reflective dependency access: '+portable(path.relative(root,source)));
      if (silentServiceFallbackPattern.test(code))
        fail('BM04', row.id+' uses a silent service fallback in '+portable(path.relative(root,source)));
      const pkg=/^package\s+([\w.]+)/m.exec(code)?.[1];
      if(!pkg) continue;
      const prefix=pkg.replaceAll('.','/')+'/';
      const types=[...code.matchAll(/\b(?:class|interface|object|typealias)\s+([A-Za-z_][\w]*)/g)]
        .map(match=>prefix+match[1]);
      if(source.endsWith('.kt')) {
        const facade=/@file:JvmName\("([^"]+)"\)/.exec(code)?.[1] ?? path.basename(source,'.kt')+'Kt';
        types.push(prefix+facade);
      }
      for(const type of types) if(!owners.has(type)) owners.set(type,row.id);
    }
  }
  for(const row of records.values()) if(!sourceOwnerIds.has(row.id))
    fail('BM00','missing compiler source owner for '+row.id);
  verifyTestOwners(report);
  verifySourceLayout(report);
  const genericClasses = [];
  for(const row of genericRows) {
    const compiled=(row.classDirectories??[]).flatMap(directory=>files(directory,'.class'));
    if(!compiled.length) fail('BM00',row.id+' has no independently compiled production bytecode');
    for(const file of compiled) {
      const entry=classReferences(fs.readFileSync(file));
      const prior=owners.get(entry.name);
      if(prior && prior!==row.id) fail('BM05',(compositionDirectories.has(row.id)
        ? 'production class compiled by application and another module: '
        : 'production class compiled by two modules: ')+entry.name);
      owners.set(entry.name,row.id);
      genericClasses.push({...entry, id:row.id});
    }
  }
  for (const entry of genericClasses) {
    for (const target of entry.references) {
      const owner = owners.get(target) ?? owners.get(target.split('$')[0]);
      if (owner && owner !== entry.id && forbiddenProject(entry.id, owner))
        fail('BM03',entry.id+' bytecode '+entry.name+' references '+owner+' '+target);
    }
  }
  const packageIssues = packageOwnershipProblems(report);
  if (packageIssues.length) fail('BM06',packageIssues[0]);
  let references=0;
  for(const entry of classFiles) {
    // The application is the composition root and may use both model and Harness.
    const rule=modules[entry.id];
    if(!rule) continue;
    for(const target of entry.references) {
    references++;
    const owner=owners.get(target) ?? owners.get(target.split('$')[0]);
    if(!owner && target.startsWith('com/mindtravel/reduction/'))
      fail('BM03',entry.id+' bytecode '+entry.name+' references an unowned project type '+target);
    if(owner && owner!==entry.id && !rule.projects.includes(owner))
      fail('BM03',entry.id+' bytecode '+entry.name+' references '+owner+' '+target);
    if(!rule.http && /^(?:okhttp3|okio|retrofit2)\//.test(target))
      fail('BM03',entry.id+' contains HTTP implementation reference '+target);
    }
  }
  const issues = sourceOwnershipProblems(report);
  if (issues.length) fail('BM10', issues[0].reason + ': ' + issues[0].file);
  const platformReferences = pluginPlatformReferenceProblems(report);
  if (platformReferences.length) fail('BM11', platformReferences[0].file + ' references ' + platformReferences[0].reference);
  const harnessImports = desktopHostHarnessImports(report);
  if (harnessImports.length) fail('BM12', harnessImports[0].file + ' references ' + harnessImports[0].reference);
  const protocol = providerProtocolProblems(report);
  if (protocol.length) fail('BM04', protocol[0].owner + ' references a protocol outside its layer: ' + protocol[0].field + ' in ' + protocol[0].file);
  const pluginState = pluginStateProblems(report);
  if (pluginState.length) fail('BM13', pluginState[0].plugin + ' ' + pluginState[0].reason + ' (' + pluginState[0].file + ')');
  const toolNames = toolNameAuthorizationProblems(report);
  if (toolNames.length) fail('BM14', toolNames[0].file + ' declares ' + toolNames[0].declaration + ' as a second tool-name authorization list');
  const vendorReferences = codexReferenceProblems(report);
  if (vendorReferences.length) fail('BM15', vendorReferences[0].owner + ' references a ' + vendorReferences[0].reference + ' identifier in ' + vendorReferences[0].file);
  const toolFailures = toolFailureTextProblems(report);
  if (toolFailures.length) fail('BM16', toolFailures[0].file + ' ' + toolFailures[0].reason);
  return {status:'passed',modules:Object.keys(modules),compiledClasses:classFiles.length+applicationClasses.length,
    pluginClasses:classFiles.length,applicationClasses:applicationClasses.length,checkedReferences:references,
    boundaries:['BM01','BM02','BM03','BM04','BM05','BM06','BM08','BM09','BM10','BM11','BM12','BM13','BM14','BM15','BM16']};
}

export function writeBoundaryDiagnostics(report, directory) {
  const forbidden = forbiddenDependencyEdges(report);
  const settings = hardcodedSettings(report);
  const ownership = sourceOwnershipProblems(report);
  const packages = packageOwnershipProblems(report);
  const harnessImports = desktopHostHarnessImports(report);
  const protocol = providerProtocolProblems(report);
  const pluginState = pluginStateProblems(report);
  const vendorReferences = codexReferenceProblems(report);
  const graphModules = new Map(report.sourceOwners.map(row => [row.id, row]));
  for (const module of report.modules) graphModules.set(module.id, module);
  const graph = [...graphModules.values()].map(({id, declaredProjects = [], configurations = []}) => ({
    project:id, declared:declaredProjects, resolved:configurations.map(({name, directProjects, projects}) =>
      ({configuration:name, directProjects:directProjects ?? [], projects}))
  }));
  for (const [name, value] of Object.entries({'forbidden-dependencies':forbidden, 'hardcoded-settings':settings,
    'source-ownership-problems':ownership, 'package-ownership-problems':packages,
    'desktop-host-harness-imports':harnessImports, 'provider-protocol-problems':protocol,
    'plugin-state-problems':pluginState, 'codex-reference-problems':vendorReferences, 'module-dependency-graph':graph}))
    fs.writeFileSync(path.join(directory, name+'.json'), JSON.stringify(value,null,2)+'\n');
  const markdown = ['# Gradle module dependencies', '', '| Project | Direct project declarations |', '| --- | --- |'];
  for (const row of graph) {
    const dependencies = row.declared.map(c => c.name+' → '+c.projects.join(', '));
    markdown.push('| '+row.project+' | '+dependencies.join('<br>')+' |');
  }
  fs.writeFileSync(path.join(directory, 'module-dependency-graph.md'), markdown.join('\n')+'\n');
  return {forbidden, settings, ownership, packages};
}

if(process.argv[1] && pathToFileURL(path.resolve(process.argv[1])).href===import.meta.url) {
  const declaredOnly = process.argv[2] === '--declarations';
  if ((!declaredOnly && process.argv[2] !== '--report') || !process.argv[3])
    throw Error('Usage: node module-boundaries.mjs (--report|--declarations) <Gradle report.json>');
  const reportPath = path.resolve(process.argv[3]);
  const directory = path.dirname(reportPath);
  const verification = path.join(directory, declaredOnly ? 'declarations-verification.json' : 'verification.json');
  fs.rmSync(verification,{force:true});
  const report=JSON.parse(fs.readFileSync(reportPath,'utf8'));
  const {forbidden,settings,ownership,packages}=writeBoundaryDiagnostics(report,directory);
  if (forbidden.length) { const e=forbidden[0]; fail('BM01',e.from+' '+e.configuration+' resolves forbidden project '+e.to); }
  if (settings.length) { const e=settings[0]; fail('BM07',e.file+':'+e.line+' contains a hardcoded '+e.setting); }
  if (ownership.length) { const e=ownership[0]; fail('BM10',e.reason+': '+e.file); }
  if (packages.length) fail('BM06',packages[0]);
  verifyTestOwners(report);
  const observed=declaredOnly ? {status:'passed', scope:'declarations', projects:report.modules.length} : verifyReport(report);
  fs.writeFileSync(verification,JSON.stringify(observed,null,2)+'\n');
  console.log(JSON.stringify(observed));
}
