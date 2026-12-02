import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import os from 'node:os';
import test from 'node:test';
import {repositoryRoot} from '../support/repository.cjs';
import {isTestSourcePath} from './module-inventory.mjs';

const excluded = new Set(['build','dist','node_modules','.git','.gradle','.kotlin','test','tests','androidTest','instrumentation','fixtures']);
const moduleRoots = ['app','platform','runtime','data','logging','plugin','services'];
function filesBelow(directory, predicate) {
  if (!fs.existsSync(directory)) return [];
  return fs.readdirSync(directory, {withFileTypes:true}).flatMap(entry => {
    if (entry.isSymbolicLink()) return [];
    const next = path.join(directory, entry.name);
    if (entry.isDirectory()) return excluded.has(entry.name) ? [] : filesBelow(next, predicate);
    return predicate(next) ? [next] : [];
  });
}
const canonical = file => fs.realpathSync(file).replaceAll('\\','/');
const below = (file, parent) => file === parent || file.startsWith(parent + '/');

// This inventory comes from the checkout, not from the report whose completeness
// is under test. Android and KMP source modules must not disappear from coverage.
function productionInventory(root) {
  const builds = moduleRoots.flatMap(name => filesBelow(path.join(root,name),
    file => ['build.gradle.kts','build.gradle'].includes(path.basename(file))));
  const modules = [...new Set(builds.map(path.dirname))].map(directory => ({directory:canonical(directory),
    id:':' + path.relative(root,directory).split(path.sep).join(':'), sources:[]}));
  const sources = moduleRoots.flatMap(name => filesBelow(path.join(root,name), file => {
    const relative = path.relative(root, file).split(path.sep).join('/');
    return /\.(kt|java)$/.test(file) && !isTestSourcePath(relative) &&
      relative.split('/').some(part => part === 'src' || part === 'platform-src');
  }));
  for (const file of sources) {
    const actual = canonical(file);
    const owner = modules.filter(row => below(actual,row.directory)).sort((a,b) => b.directory.length-a.directory.length)[0];
    assert(owner, 'MC01: production source has no build owner: ' + file);
    owner.sources.push(actual);
  }
  return modules.filter(row => row.sources.length > 0);
}

function hasClass(directory) {
  if (!fs.existsSync(directory)) return false;
  return fs.readdirSync(directory,{withFileTypes:true}).some(entry => {
    const file = path.join(directory,entry.name);
    return entry.isDirectory() ? hasClass(file) : entry.isFile() && file.endsWith('.class');
  });
}

function verifyCoverage(root, report) {
  assert.equal(canonical(report.repository), canonical(root), 'MC01: report belongs to another checkout');
  assert(Array.isArray(report.modules) && Array.isArray(report.sourceOwners), 'MC01: missing report inventories');
  const records = new Map(report.modules.map(row => [row.id,row]));
  const owners = new Map(report.sourceOwners.map(row => [row.id,row]));
  assert.equal(records.size,report.modules.length,'MC01: duplicate module entry');
  assert.equal(owners.size,report.sourceOwners.length,'MC01: duplicate source owner entry');
  const expected = new Map(productionInventory(root).map(row => [row.id,row]));
  // Custom/generated compiler roots are also mandatory even when their path
  // has no conventional src segment. They supplement the independent inventory.
  for (const owner of report.sourceOwners) if (owner.sourceFiles?.some(file => /\.(kt|java)$/.test(file)) && !expected.has(owner.id)) {
    const directory=canonical(owner.directory);
    assert(below(directory,canonical(root)), 'MC02: compiler owner escapes checkout');
    expected.set(owner.id,{id:owner.id,directory,sources:owner.sourceFiles.map(canonical)});
  }
  const required = [...expected.values()];
  assert(required.length > 0, 'MC01: empty independent source inventory');
  const missing = required.filter(row => !records.has(row.id) || !owners.has(row.id)).map(row => row.id);
  assert.deepEqual(missing, [], 'MC01: compiled production modules omitted from dependency coverage');
  for (const expected of required) {
    const row = records.get(expected.id), owner = owners.get(expected.id);
    assert.equal(canonical(row.directory), expected.directory, 'MC02: module identity and directory differ');
    const recordedSources = new Set((owner.sourceFiles ?? []).map(canonical));
    const omittedSources = expected.sources.filter(file => !recordedSources.has(file));
    assert.deepEqual(omittedSources, [], 'MC02: compiler ownership omitted production source for ' + expected.id);
    assert(row.configurations?.some(config => Array.isArray(config.projects) && Array.isArray(config.libraries)),
      'MC03: no resolved dependency configuration for ' + expected.id);
    assert(row.classDirectories?.length > 0 && row.classDirectories.some(hasClass),
      'MC04: no actual compiled output for ' + expected.id);
  }
  return {required:required.map(row => row.id).sort(),covered:required.length};
}

function fixture(t) {
  const root = fs.mkdtempSync(path.join(os.tmpdir(),'reduction-report-coverage-'));
  t.after(() => {
    assert(path.resolve(root).startsWith(path.resolve(os.tmpdir()) + path.sep));
    fs.rmSync(root,{recursive:true,force:true});
  });
  const report={schema:1,repository:root,modules:[],sourceOwners:[]};
  function module(directory, sourceNames, built=true) {
    const absolute=path.join(root,directory), id=':' + directory.replaceAll('/',':');
    fs.mkdirSync(absolute,{recursive:true});fs.writeFileSync(path.join(absolute,'build.gradle.kts'),'// isolated fixture\n');
    const sources=sourceNames.map(name => {const file=path.join(absolute,name);fs.mkdirSync(path.dirname(file),{recursive:true});fs.writeFileSync(file,'package fixture\nclass Value\n');return file;});
    const classes=path.join(absolute,'build/classes');fs.mkdirSync(classes,{recursive:true});
    if(built && sources.length)fs.writeFileSync(path.join(classes,'Value.class'),Buffer.from('cafebabe','hex'));
    report.sourceOwners.push({id,directory:absolute,sourceFiles:sources});
    report.modules.push({id,directory:absolute,classDirectories:[classes],configurations:[{name:'compileClasspath',projects:[],libraries:[]}]});
    return id;
  }
  module('data',['storage/src/Library.kt','files/src/File.kt','sync/src/Exchange.kt']);
  module('platform/android',['src/Android.kt']);
  module('plugin/skill',['src/common/Prompt.kt','src/jvm/Digest.kt']);
  module('plugin/harness/agent-company',['src/domain/Order.kt']);
  module('plugin/tool/workspace',['src/delivery/Delivery.kt']);
  return {root,report,module};
}

test('report coverage: real-style data roots, Android, KMP and nested modules are all accepted',t=>{
  const f=fixture(t);assert.equal(verifyCoverage(f.root,f.report).covered,5);
});
test('report coverage: resource-only build owners do not require fake JVM output',t=>{
  const f=fixture(t);const id=f.module('plugin/standard/ui',[],false);
  f.report.modules=f.report.modules.filter(row=>row.id!==id);
  assert.equal(verifyCoverage(f.root,f.report).covered,5);
});
test('report coverage: JVM fixtures stay out of production and native platform sources require a compiler owner',t=>{
  const f=fixture(t);
  const fixtures=path.join(f.root,'data/src/testFixtures/kotlin');
  fs.mkdirSync(fixtures,{recursive:true});
  fs.writeFileSync(path.join(fixtures,'SqlCases.kt'),'package fixture.tests\nobject SqlCases\n');
  const id=f.module('platform/windows',['platform-src/Platform.kt']);
  assert.equal(verifyCoverage(f.root,f.report).covered,6);
  f.report.modules=f.report.modules.filter(row=>row.id!==id);
  f.report.sourceOwners=f.report.sourceOwners.filter(row=>row.id!==id);
  assert.throws(()=>verifyCoverage(f.root,f.report),/MC01.*omitted/);
});
test('report coverage: an Android or KMP owner cannot be silently omitted from resolved modules',t=>{
  for(const id of [':platform:android',':plugin:skill']){
    const f=fixture(t);f.report.modules=f.report.modules.filter(row=>row.id!==id);
    assert.throws(()=>verifyCoverage(f.root,f.report),/MC01.*omitted/);
  }
});
test('report coverage: deleting both report entries cannot hide a production module',t=>{
  const f=fixture(t);f.report.modules=f.report.modules.filter(row=>row.id!==':data');
  f.report.sourceOwners=f.report.sourceOwners.filter(row=>row.id!==':data');
  assert.throws(()=>verifyCoverage(f.root,f.report),/MC01.*omitted/);
});
test('report coverage: existing empty output folders do not prove compilation',t=>{
  const f=fixture(t);const row=f.report.modules.find(row=>row.id===':plugin:skill');
  fs.unlinkSync(path.join(row.classDirectories[0],'Value.class'));
  assert.throws(()=>verifyCoverage(f.root,f.report),/MC04.*actual compiled output/);
});
test('report coverage: dependency data and full source ownership are mandatory',t=>{
  const f=fixture(t);f.report.modules[0].configurations=[];
  assert.throws(()=>verifyCoverage(f.root,f.report),/MC03/);
  const g=fixture(t);g.report.sourceOwners[0].sourceFiles.pop();
  assert.throws(()=>verifyCoverage(g.root,g.report),/MC02.*omitted production source/);
});
test('report coverage: new source modules are discovered without a hand-maintained allowlist',t=>{
  const f=fixture(t);const id=f.module('plugin/standard/new-feature',['src/Feature.kt']);
  assert.equal(verifyCoverage(f.root,f.report).covered,6);
  f.report.modules=f.report.modules.filter(row=>row.id!==id);
  assert.throws(()=>verifyCoverage(f.root,f.report),/MC01.*omitted/);
});

test('report coverage: custom compiler source roots must not disappear from dependency coverage',t=>{
  const f=fixture(t);const id=f.module('plugin/standard/custom-source',['contracts-generated/Contract.kt']);
  assert.equal(verifyCoverage(f.root,f.report).covered,6);
  f.report.modules=f.report.modules.filter(row=>row.id!==id);
  assert.throws(()=>verifyCoverage(f.root,f.report),/MC01.*omitted/);
});

test('report coverage: the actual Gradle report covers this checkout and actual compiled outputs',()=>{
  const root=repositoryRoot(import.meta.url);
  const reportFile=process.env.REDUCTION_BOUNDARY_REPORT || path.join(root,'build/reports/plugin-boundaries/gradle.json');
  assert(fs.existsSync(reportFile),'MC01: run writePluginBoundaryReport after compilation, then run this integration check');
  const report=JSON.parse(fs.readFileSync(reportFile,'utf8'));
  const result=verifyCoverage(root,report);
  console.log('Real Gradle report coverage: ' + JSON.stringify(result));
});
