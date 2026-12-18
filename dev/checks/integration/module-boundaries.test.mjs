import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import {classReferences,codexReferenceExceptions,hardcodedSettings,pluginSharedStateAllowlist,pluginStateProblems,
  providerProtocolProblems,toolFailureTextProblems,toolNameAuthorizationProblems,verifyReport,verifySourceLayout} from './module-boundaries.mjs';

function bytecode(name,references=[]) {
  const pool=[], entries=[];
  function utf(value) {const data=Buffer.from(value);const entry=Buffer.alloc(3+data.length);entry[0]=1;entry.writeUInt16BE(data.length,1);data.copy(entry,3);pool.push(entry);return pool.length;}
  function cls(value) {const index=utf(value),entry=Buffer.alloc(3);entry[0]=7;entry.writeUInt16BE(index,1);pool.push(entry);return pool.length;}
  const self=cls(name);cls('java/lang/Object');
  for(const value of references) cls(value);
  const header=Buffer.alloc(10);header.writeUInt32BE(0xcafebabe);header.writeUInt16BE(61,6);header.writeUInt16BE(pool.length+1,8);
  const footer=Buffer.alloc(14);footer.writeUInt16BE(0x21);footer.writeUInt16BE(self,2);footer.writeUInt16BE(4,4);
  entries.push(header,...pool,footer);return Buffer.concat(entries);
}
function fixture(t) {
  const root=fs.mkdtempSync(path.join(os.tmpdir(),'module-boundary-'));t.after(()=>fs.rmSync(root,{recursive:true,force:true}));
  const declarations=[[':runtime:api','runtime/api','core/Contract'],[':plugin:model:support','plugin/model/support','model/Adapter'],[':runtime:lifecycle','runtime/lifecycle','harness/Loop']];
  const modules=declarations.map(([id,directory,type])=>{
    const source=path.join(root,directory,'src/main/kotlin'),classes=path.join(root,directory,'build/classes/main');
    fs.mkdirSync(source,{recursive:true});fs.mkdirSync(classes,{recursive:true});
    fs.writeFileSync(path.join(source,'Entry.kt'),'package '+type.split('/')[0]+'\nclass Entry\n');
    fs.writeFileSync(path.join(classes,'Entry.class'),bytecode(type));
    return {id,directory:path.join(root,directory),sourceRoots:[source],classDirectories:[classes],
      configurations:[{name:'compileClasspath',projects:id===':runtime:api'?[':logging:diagnostics']:[':runtime:api',':logging:diagnostics'],libraries:['org.jetbrains.kotlin:kotlin-stdlib','org.json:json']}]};
  });
  const applicationClasses=path.join(root,'app/desktop-host/build/classes/main');
  fs.mkdirSync(applicationClasses,{recursive:true});
  fs.writeFileSync(path.join(applicationClasses,'Composition.class'),bytecode('app/Composition',['core/Contract','model/Adapter','harness/Loop']));
  modules.push({id:':app:desktop-host',directory:path.join(root,'app/desktop-host'),sourceRoots:[path.join(root,'app/desktop-host/src/main/kotlin')],classDirectories:[applicationClasses],
    configurations:[{name:'compileClasspath',projects:[],libraries:['org.jetbrains.kotlin:kotlin-stdlib','org.json:json']}]});
  const sourceOwners=modules.map(row=>({id:row.id,directory:row.directory,
    sourceFiles:row.id===':app:desktop-host'?[]:[path.join(row.sourceRoots[0],'Entry.kt')]}));
  return {schema:1,repository:root,modules,sourceOwners};
}

function sourceOwner(report,id,directory,name='Contract',
    pkg='com.mindtravel.reduction.boundaryfixture.'+id.slice(1).replaceAll(':','.').replaceAll('-','_'),
    relative=[':platform:windows',':platform:wsl'].includes(id) ? 'platform-src/Contract.kt' : 'src/Contract.kt') {
  const ownerDirectory=path.join(report.repository,directory),source=path.join(ownerDirectory,relative);
  fs.mkdirSync(path.dirname(source),{recursive:true});
  fs.writeFileSync(source,'package '+pkg+'\nclass '+name+'\n');
  report.sourceOwners.push({id,directory:ownerDirectory,sourceFiles:[source]});
  return pkg.replaceAll('.','/')+'/'+name;
}

function harnessReference(report,target) {
  fs.writeFileSync(path.join(report.modules[2].classDirectories[0],'Entry.class'),bytecode('harness/Loop',[target]));
}

test('independent core, model and harness outputs satisfy the declared production boundary',t=>{
  const report=fixture(t),observed=verifyReport(report);assert.equal(observed.status,'passed');assert.equal(observed.compiledClasses,4);
  assert.equal(observed.pluginClasses,3);assert.equal(observed.applicationClasses,1);
});
test('resolved reverse project and HTTP library dependencies fail before class inspection',t=>{
  for(const owner of [':plugin:model:support',':runtime:lifecycle',':runtime:api']) {
    const report=fixture(t);report.modules.find(row=>row.id===owner).configurations[0].projects.push(':app:desktop-host');
    assert.throws(()=>verifyReport(report),/BM01.*forbidden project/);
  }
  const report=fixture(t);report.modules[2].configurations[0].libraries.push('com.squareup.okhttp3:okhttp');
  assert.throws(()=>verifyReport(report),/BM01.*forbidden library/);
});
test('model and harness cannot depend on one another through a transitive configuration',t=>{
  for(const [from,to] of [[1,':runtime:lifecycle'],[2,':plugin:model:support']]) {
    const report=fixture(t);report.modules[from].configurations.push({name:'runtimeClasspath',projects:[to],libraries:[]});
    assert.throws(()=>verifyReport(report),/BM01/);
  }
});
test('plugins cannot depend on an application root',t=>{
  for(const owner of [':plugin:standard:cards',':plugin:tool:workspace',':plugin:device:desktop-capture',':plugin:model:deepseek']) {
    for(const application of [':app:desktop-host',':app:desktop-superagent-host']) {
      const report=fixture(t);
      additionalProductionModule(report,owner,owner.slice(1).replaceAll(':','/'),[application]);
      assert.throws(()=>verifyReport(report),error=>/BM01/.test(error.message)&&error.message.includes(application),
        'A plugin must not depend back on '+application);
    }
  }
});
test('application roots compile only their own sources and output',t=>{
  const injected=fixture(t);
  injected.modules[3].sourceRoots.push(path.join(injected.repository,'plugin/standard/chat/src'));
  assert.throws(()=>verifyReport(injected),/BM02.*mixes plugin/,
    'An application root must not compile a plugin implementation source root');
  const moved=fixture(t);
  moved.modules[3].directory=path.join(moved.repository,'app/desktop-superagent-host');
  assert.throws(()=>verifyReport(moved),/BM02.*does not compile from app\/desktop-host/);
});
test('compiler source injection cannot disguise module ownership',t=>{
  const report=fixture(t);report.modules[1].sourceRoots.push(path.join(report.repository,'app/desktop-host/src/main/kotlin'));
  assert.throws(()=>verifyReport(report),/BM02.*source root/);
  const mixed=fixture(t);mixed.modules[3].sourceRoots.push(path.join(mixed.repository,'runtime/lifecycle/src/main/kotlin'));
  assert.throws(()=>verifyReport(mixed),/BM02.*mixes plugin/);
  const linked=fixture(t);linked.modules[1].sourceFiles=[path.join(linked.repository,'app/desktop-host/src/main/kotlin/Host.kt')];
  assert.throws(()=>verifyReport(linked),/BM02.*file owned outside/);
});
test('Java source roots and task source files obey the same ownership boundary',t=>{
  const model=fixture(t);model.modules[1].sourceRoots.push(path.join(model.repository,'app/desktop-host/src/main/java'));
  assert.throws(()=>verifyReport(model),/BM02.*source root/);
  const sourceFile=fixture(t);sourceFile.modules[2].sourceFiles=[path.join(sourceFile.repository,'plugin/model/support/src/main/java/Adapter.java')];
  assert.throws(()=>verifyReport(sourceFile),/BM02.*file owned outside/);
  const application=fixture(t);application.modules[3].sourceRoots.push(path.join(application.repository,'runtime/api/src/jvmMain/java'));
  assert.throws(()=>verifyReport(application),/BM02.*mixes plugin/);
  const linked=fixture(t);linked.modules[3].sourceFiles=[path.join(linked.repository,'runtime/lifecycle/src/main/java/Loop.java')];
  assert.throws(()=>verifyReport(linked),/BM02.*mixes plugin/);
});
test('compiled cross-module types and HTTP references fail even with a falsified dependency list',t=>{
  const report=fixture(t);fs.writeFileSync(path.join(report.modules[2].classDirectories[0],'Entry.class'),bytecode('harness/Loop',['model/Adapter']));
  assert.throws(()=>verifyReport(report),/BM03.*:model/);
  const http=fixture(t);fs.writeFileSync(path.join(http.modules[0].classDirectories[0],'Entry.class'),bytecode('core/Contract',['okhttp3/OkHttpClient']));
  assert.throws(()=>verifyReport(http),/BM03.*HTTP/);
});
test('duplicate production outputs and absent independently compiled output fail closed',t=>{
  const duplicate=fixture(t);fs.writeFileSync(path.join(duplicate.modules[1].classDirectories[0],'Entry.class'),bytecode('core/Contract'));
  assert.throws(()=>verifyReport(duplicate),/BM05/);
  const empty=fixture(t);empty.modules[2].classDirectories=[];assert.throws(()=>verifyReport(empty),/BM00.*no independently/);
});
test('application cannot shadow a plugin class while legitimate composition references remain allowed',t=>{
  const report=fixture(t);
  fs.writeFileSync(path.join(report.modules[3].classDirectories[0],'Shadow.class'),bytecode('model/Adapter'));
  assert.throws(()=>verifyReport(report),/BM05.*application and another module/);
  const missing=fixture(t);missing.modules[3].classDirectories=[];
  assert.throws(()=>verifyReport(missing),/BM00.*application has no independently/);
});
test('plugin sources stay free of desktop and Android framework references',t=>{
  for(const reference of ['java.awt.Rectangle','javax.imageio.ImageIO','android.graphics.Bitmap','androidx.core.content.ContextCompat']){
    const report=fixture(t);
    fs.writeFileSync(path.join(report.repository,'plugin/model/support/src/main/kotlin/Entry.kt'),'package model\nimport '+reference+'\nclass Entry\n');
    assert.throws(()=>verifyReport(report),error=>new RegExp('BM11.*'+reference.split('.')[0].replaceAll('.','\\.')).test(error.message),
      'A planted plugin import must fail the platform-neutrality rule');
  }
});

test('provider wire data and reflection do not enter provider-neutral modules',t=>{
  for(const code of ['val raw = "reasoning_content"','val type = Class.forName("app.Behavior")']) {
    const report=fixture(t);fs.writeFileSync(path.join(report.modules[2].sourceRoots[0],'Entry.kt'),code);
    assert.throws(()=>verifyReport(report),/BM04/);
  }
  const java=fixture(t);
  fs.writeFileSync(path.join(java.modules[2].sourceRoots[0],'Escape.java'),'class Escape { Class<?> type=Class.forName("app.Behavior"); }');
  assert.throws(()=>verifyReport(java),/BM04/);
});
test('class parsing preserves class identities and descriptor references',()=>{
  const parsed=classReferences(bytecode('model/Adapter',['core/Contract','[Lcore/Value;']));
  assert.equal(parsed.name,'model/Adapter');assert(parsed.references.includes('core/Value'));
  assert.throws(()=>classReferences(Buffer.alloc(20)),/Not a JVM/);
});


test('compiler ownership rejects data, skill and newly registered module references with hidden dependencies',t=>{
  for(const [id,directory,relative] of [
    [':data','data','storage/src/library/Contract.kt'],
    [':plugin:skill','plugin/skill','src/common/Contract.kt'],
    [':plugin:new-provider','plugin/new-provider','generated/contracts/Contract.kt'],
  ]) {
    const report=fixture(t),target=sourceOwner(report,id,directory,'Contract',undefined,relative);
    harnessReference(report,target);
    assert.throws(()=>verifyReport(report),error=>/BM03/.test(error.message)&&error.message.includes(id));
  }
});

test('unknown project types and omitted new-module ownership fail closed',t=>{
  const unknown=fixture(t);
  harnessReference(unknown,'com/mindtravel/reduction/newmodule/Unlisted');
  assert.throws(()=>verifyReport(unknown),/BM03.*unowned project type/);
  const omitted=fixture(t),target=sourceOwner(omitted,':plugin:future','plugin/future');
  omitted.sourceOwners.pop();harnessReference(omitted,target);
  assert.throws(()=>verifyReport(omitted),/BM03.*unowned project type/);
});

test('allowed dependency types, Kotlin facades and nested types retain their real compiler owner',t=>{
  const report=fixture(t),target=sourceOwner(report,':logging:diagnostics','logging/diagnostics');
  harnessReference(report,target+'$Nested');
  assert.equal(verifyReport(report).status,'passed');
  const owner=report.sourceOwners.at(-1),source=owner.sourceFiles[0];
  fs.writeFileSync(source,'@file:JvmName("DiagnosticFunctions")\npackage com.mindtravel.reduction.boundaryfixture\nfun record() = Unit\n');
  harnessReference(report,'com/mindtravel/reduction/boundaryfixture/DiagnosticFunctions');
  assert.equal(verifyReport(report).status,'passed');
  harnessReference(report,'core/Contract');
  assert.equal(verifyReport(report).status,'passed');
});

test('missing, malformed and duplicate compiler ownership inventories are rejected',t=>{
  const missing=fixture(t);delete missing.sourceOwners;
  assert.throws(()=>verifyReport(missing),/BM00.*ownership/);
  const malformed=fixture(t);malformed.sourceOwners.push(null);
  assert.throws(()=>verifyReport(malformed),/BM00.*invalid/);
  const duplicate=fixture(t);duplicate.sourceOwners.push(duplicate.sourceOwners[0]);
  assert.throws(()=>verifyReport(duplicate),/BM00.*duplicate/);
  const absent=fixture(t);absent.sourceOwners.shift();
  assert.throws(()=>verifyReport(absent),/BM00.*missing compiler source owner/);
  const stale=fixture(t);stale.sourceOwners[0].sourceFiles.push(path.join(stale.repository,'runtime/api/src/Missing.kt'));
  assert.throws(()=>verifyReport(stale),/BM00.*source file is missing/);
});

test('compiler source ownership cannot reassign another module file to an allowed dependency',t=>{
  const report=fixture(t);
  sourceOwner(report,':logging:diagnostics','logging/diagnostics');
  const owner=report.sourceOwners.at(-1);
  owner.sourceFiles=[report.sourceOwners[1].sourceFiles[0]];
  assert.throws(()=>verifyReport(report),/BM02.*outside its module/);
});

test('compiler owner identity must match its directory before granting allowed dependency access',t=>{
  const report=fixture(t),target=sourceOwner(report,':logging:diagnostics','data','PersonalStore',
    'com.mindtravel.reduction.personal','storage/src/library/PersonalStore.kt');
  harnessReference(report,target);
  assert.throws(()=>verifyReport(report),/BM02.*:logging:diagnostics.*\(:data\)/);
  report.sourceOwners.at(-1).id=':data';
  assert.throws(()=>verifyReport(report),/BM03.*references :data/);
});

function additionalProductionModule(report, id, directory, projects = []) {
  const type=sourceOwner(report,id,directory,'OwnedBoundaryType'+report.modules.length);
  const classes=path.join(report.repository,directory,'build/classes/main');
  fs.mkdirSync(classes,{recursive:true});
  fs.writeFileSync(path.join(classes,'Owned.class'),bytecode(type));
  const row={id,directory:path.join(report.repository,directory),sourceRoots:[path.join(report.repository,directory,'src')],
    classDirectories:[classes],configurations:[{name:'compileClasspath',projects,libraries:['org.jetbrains.kotlin:kotlin-stdlib','org.json:json']}]};
  report.modules.push(row);
  return row;
}

for (const [id,directory] of [[':data','data'],[':plugin:standard:cards','plugin/standard/cards']]) {
  test('refactor-boundary: '+id+' cannot acquire a Windows implementation dependency',t=>{
    const report=fixture(t);
    additionalProductionModule(report,id,directory,[':platform:windows']);
    sourceOwner(report,':platform:windows','platform/windows','PlatformBoundaryType');
    assert.throws(()=>verifyReport(report),/BM01.*forbidden project/,
      'BM01 must also constrain stable business/data modules, not only the three model core modules');
  });
}

test('refactor-boundary: a standard plugin cannot hide a platform dependency in runtimeClasspath',t=>{
  const report=fixture(t);
  const cards=additionalProductionModule(report,':plugin:standard:cards','plugin/standard/cards');
  sourceOwner(report,':platform:android','platform/android','AndroidBoundaryType');
  cards.configurations.push({name:'runtimeClasspath',projects:[':platform:android'],libraries:[]});
  assert.throws(()=>verifyReport(report),/BM01.*forbidden project/,
    'Resolved transitive platform dependencies require the same direction check');
});

test('refactor-boundary: a device plugin cannot depend on a standard plugin',t=>{
  const report=fixture(t);
  const device=additionalProductionModule(report,':plugin:device:desktop-capture','plugin/device/desktop-capture');
  device.configurations.push({name:'runtimeClasspath',projects:[':plugin:standard:voice'],libraries:[]});
  assert.throws(()=>verifyReport(report), {message:'BM01: :plugin:device:desktop-capture runtimeClasspath resolves forbidden project :plugin:standard:voice'},
    'Device plugins may only use runtime, logging, data and their own subtree');
});

test('refactor-boundary: a device plugin keeps runtime, logging, data and sibling dependencies',t=>{
  const report=fixture(t);
  const device=additionalProductionModule(report,':plugin:device:desktop-capture','plugin/device/desktop-capture',
    [':runtime:api',':logging:diagnostics',':data',':plugin:device:other']);
  assert.equal(device.configurations[0].projects.length,4);
  assert.equal(verifyReport(report).status,'passed');
});

test('refactor-boundary: platform/android is a second assembly root with an explicit plugin allowlist',t=>{
  const report=fixture(t);
  const android=additionalProductionModule(report,':platform:android','platform/android',[
    ':plugin:standard:cards:privacy',':plugin:standard:chat',':plugin:standard:cards',
    ':plugin:standard:tasks',':plugin:standard:voice',':plugin:standard:settings',
    ':plugin:model:deepseek',
  ]);
  assert.equal(verifyReport(report).status,'passed');
  android.configurations.push({name:'runtimeClasspath',projects:[':plugin:standard:ui'],libraries:[]});
  assert.throws(()=>verifyReport(report),/BM01.*:platform:android.*:plugin:standard:ui/,
    'A new plugin must be added to the Android assembly allowlist and documentation');
  const testOnly=fixture(t),testAndroid=additionalProductionModule(testOnly,':platform:android','platform/android');
  testAndroid.declaredProjects=[{name:'testImplementation',projects:[':plugin:harness:superagent:runtime']}];
  assert.equal(verifyReport(testOnly).status,'passed');
  testAndroid.declaredProjects[0].projects.push(':plugin:tool:search');
  assert.throws(()=>verifyReport(testOnly),/BM01.*testImplementation.*:plugin:tool:search/,
    'Only the declared Android test harness may be a test plugin edge');
});

test('refactor-boundary: standard plugins may not depend on other standard plugins or skill',t=>{
  for(const [from,to] of [[':plugin:standard:chat',':plugin:standard:cards'],
    [':plugin:standard:cards',':plugin:skill'],[':plugin:standard:chat',':plugin:skill'],
    [':plugin:standard:settings',':plugin:skill'],[':plugin:standard:cards:tools',':plugin:skill']]){
    const report=fixture(t);
    additionalProductionModule(report,from,from.slice(1).replaceAll(':','/'),[to]);
    assert.throws(()=>verifyReport(report),new RegExp('BM01.*'+from+' .*'+to),
      'The edges removed by the contract split must not return');
  }
  for(const [from,to] of [[':plugin:standard:tasks',':plugin:skill'],
    [':plugin:standard:voice',':plugin:standard:cards'],[':plugin:standard:settings',':plugin:standard:chat']]){
    const report=fixture(t);
    additionalProductionModule(report,from,from.slice(1).replaceAll(':','/'),[to]);
    assert.throws(()=>verifyReport(report),new RegExp('BM01.*'+from+' .*'+to),
      'A new standard-to-standard or standard-to-skill edge must fail');
  }
});

test('refactor-boundary: logging is infrastructure that may use runtime api and data contracts but not features',t=>{
  const report=fixture(t);
  const audit=additionalProductionModule(report,':logging:audit','logging/audit',
    [':runtime:api',':data',':logging:diagnostics']);
  assert.equal(verifyReport(report).status,'passed');
  audit.configurations.push({name:'runtimeClasspath',projects:[':plugin:standard:chat'],libraries:[]});
  assert.throws(()=>verifyReport(report),/BM01.*:logging:audit.*:plugin:standard:chat/,
    'Logging may not reach back into a feature plugin');
});

test('refactor-boundary: runtime engines may use logging infrastructure',t=>{
  const report=fixture(t);
  additionalProductionModule(report,':runtime:chat','runtime/chat',
    [':runtime:api',':runtime:lifecycle',':logging:diagnostics',':logging:runtime-adapter']);
  assert.equal(verifyReport(report).status,'passed');
});

test('refactor-boundary: a new production module must have an explicit rule or composition exemption',t=>{
  const report=fixture(t);
  additionalProductionModule(report,':plugin:unclassified-owner','plugin/unclassified-owner');
  assert.throws(()=>verifyReport(report),/BM00|BM01/,
    'An unclassified production module must not silently disappear from dependency validation');
});

test('refactor-boundary: data accepts its storage, files and sync production source roots',t=>{
  const report=fixture(t),data=additionalProductionModule(report,':data','data');
  const owner=report.sourceOwners.find(row=>row.id===data.id);
  fs.unlinkSync(owner.sourceFiles[0]);
  fs.unlinkSync(path.join(data.classDirectories[0],'Owned.class'));
  owner.sourceFiles=[];
  data.sourceRoots=['storage/src','files/src','sync/src'].map(relative=>path.join(data.directory,relative));
  for(const [index,sourceRoot] of data.sourceRoots.entries()) {
    const name=['StorageEntry','FilesEntry','SyncEntry'][index],source=path.join(sourceRoot,name+'.kt');
    fs.mkdirSync(sourceRoot,{recursive:true});
    fs.writeFileSync(source,'package com.mindtravel.reduction.datafixture\nclass '+name+'\n');
    fs.writeFileSync(path.join(data.classDirectories[0],name+'.class'),bytecode('com/mindtravel/reduction/datafixture/'+name));
    owner.sourceFiles.push(source);
  }
  data.sourceFiles=[...owner.sourceFiles];
  assert.equal(verifyReport(report).status,'passed');
});

test('refactor-boundary: generic data and card compilers reject another module source root',t=>{
  for(const [id,directory] of [[':data','data'],[':plugin:standard:cards','plugin/standard/cards']]) {
    const report=fixture(t),module=additionalProductionModule(report,id,directory);
    assert.equal(verifyReport(report).status,'passed');
    module.sourceRoots.push(report.modules[0].sourceRoots[0]);
    assert.throws(()=>verifyReport(report),error=>/BM02/.test(error.message)&&error.message.includes(id),
      'A valid production module must reject compiling runtime/api sources under its own identity');
  }
});

test('refactor-boundary: generic modules require real class files at their declared output paths',async t=>{
  for(const [id,directory] of [[':data','data'],[':plugin:standard:cards','plugin/standard/cards']]) {
    for(const output of ['empty directory','missing directory']) {
      await t.test(id+' with '+output,child=>{
        const report=fixture(child),module=additionalProductionModule(report,id,directory);
        assert.equal(verifyReport(report).status,'passed');
        if(output==='empty directory') {
          fs.unlinkSync(path.join(module.classDirectories[0],'Owned.class'));
          fs.writeFileSync(path.join(module.classDirectories[0],'build-marker.txt'),'Compilation did not produce bytecode.');
        } else {
          module.classDirectories=[path.join(module.directory,'build/classes/missing')];
        }
        assert.throws(()=>verifyReport(report),error=>/BM00/.test(error.message)&&error.message.includes(id)&&/class|compiled/.test(error.message),
          'Listing an output path cannot substitute for independently compiled production bytecode');
      });
    }
  }
});

test('forbidden implementation references in bytecode fail even with an empty declared classpath',async t=>{
  for(const [id,directory,platformId,platformDirectory] of [
    [':data','data',':platform:windows','platform/windows'],
    [':plugin:standard:cards','plugin/standard/cards',':platform:android','platform/android'],
    [':plugin:harness:superagent:runtime','plugin/harness/superagent/runtime',':plugin:tool:search','plugin/tool/search'],
    [':plugin:standard:cards:tools','plugin/standard/cards/tools',':plugin:harness:superagent:runtime','plugin/harness/superagent/runtime'],
    [':plugin:tool:workspace','plugin/tool/workspace',':plugin:standard:cards:tools','plugin/standard/cards/tools'],
  ]) {
    await t.test(id+' references '+platformId,child=>{
      const report=fixture(child),module=additionalProductionModule(report,id,directory);
      const target=sourceOwner(report,platformId,platformDirectory,'HiddenPlatformType');
      const output=path.join(module.classDirectories[0],'Owned.class'),self=classReferences(fs.readFileSync(output)).name;
      assert.equal(verifyReport(report).status,'passed');
      fs.writeFileSync(output,bytecode(self,[target]));
      assert.deepEqual(module.configurations[0].projects,[]);
      assert.throws(()=>verifyReport(report),error=>/BM03/.test(error.message)&&error.message.includes(id)&&error.message.includes(platformId),
        'The real class reference must expose the forbidden platform dependency even when the project list is empty');
    });
  }
});

test('refactor-boundary: generic output cannot duplicate a core production type',t=>{
  const report=fixture(t),data=additionalProductionModule(report,':data','data');
  assert.equal(verifyReport(report).status,'passed');
  fs.writeFileSync(path.join(data.classDirectories[0],'Duplicate.class'),bytecode('core/Contract'));
  assert.throws(()=>verifyReport(report),/BM05.*core\/Contract/,
    'Duplicate compiled identities must be checked across core and generic production outputs');
});

test('refactor-boundary: two generic production modules cannot compile the same type',t=>{
  const report=fixture(t),data=additionalProductionModule(report,':data','data');
  const cards=additionalProductionModule(report,':plugin:standard:cards','plugin/standard/cards');
  const duplicated=classReferences(fs.readFileSync(path.join(data.classDirectories[0],'Owned.class'))).name;
  assert.equal(verifyReport(report).status,'passed');
  fs.writeFileSync(path.join(cards.classDirectories[0],'Duplicate.class'),bytecode(duplicated));
  assert.throws(()=>verifyReport(report),error=>/BM05/.test(error.message)&&error.message.includes(duplicated),
    'Generic modules must not escape duplicate ownership checks when neither owner is a core module');
});

test('the desktop host cannot import the SuperAgent host or engine packages',t=>{
  function desktopHost(importName) {
    const report=fixture(t),owner=report.sourceOwners.find(row=>row.id===':app:desktop-host');
    const file=path.join(report.repository,'app/desktop-host/src/host/Desktop.kt');
    fs.mkdirSync(path.dirname(file),{recursive:true});
    fs.writeFileSync(file,'package com.mindtravel.reduction.app.desktophost.host\nimport '+importName+'\nclass Desktop\n');
    owner.sourceFiles=[file];
    return report;
  }
  for (const forbidden of ['com.mindtravel.reduction.app.desktopsuperagent.host.DesktopSuperAgent',
    'com.mindtravel.reduction.plugin.harness.superagent.core.Engine'])
    assert.throws(()=>verifyReport(desktopHost(forbidden)),/BM12/,
      'A desktop-host import of '+forbidden+' must fail the neutral harness rule');
  assert.equal(verifyReport(desktopHost('com.mindtravel.reduction.plugin.harness.shared.TaskAnswerDelivery')).status,'passed',
    'The neutral harness support package is not forbidden');
});

// The agreed physical owners and pure reply boundary are part of module verification.
import './module-layout.test.mjs';

for (const [owner, dependency] of [
  [':runtime:permissions', ':plugin:skill'],
  [':runtime:chat', ':app:desktop-host'],
  [':plugin:tool:article', ':plugin:harness:superagent:runtime'],
  [':plugin:tool:workspace', ':plugin:standard:settings'],
  [':plugin:harness:superagent:core', ':plugin:standard:cards:tools'],
  [':plugin:harness:superagent:runtime', ':plugin:model:support'],
  [':platform:desktop-common', ':app:desktop-host'],
  [':platform:desktop-common', ':data'],
  [':platform:windows', ':platform:wsl'],
  [':platform:wsl', ':platform:windows'],
  [':platform:wsl', ':plugin:standard:chat'],
]) {
  test(owner+' rejects '+dependency+' in its resolved runtime dependencies', t => {
    const report = fixture(t);
    const module = additionalProductionModule(report, owner, owner.slice(1).replaceAll(':','/'));
    module.configurations.push({name:'runtimeClasspath', projects:[dependency], libraries:[]});
    assert.throws(() => verifyReport(report), {message:'BM01: '+owner+' runtimeClasspath resolves forbidden project '+dependency});
  });
}

test('distinct compiled types cannot use the same package from two production owners', t => {
  const report=fixture(t);
  const pkg='com.mindtravel.reduction.sharedfixture';
  sourceOwner(report,':data','data','Storage',pkg);
  sourceOwner(report,':platform:windows','platform/windows','Desktop',pkg);
  assert.throws(() => verifyReport(report), /BM06.*compiled by :data and :platform:windows/);
});

test('runtime sources cannot declare a feature implementation package', t => {
  const report=fixture(t);
  sourceOwner(report,':runtime:chat','runtime/chat','Entry','com.mindtravel.reduction.feature.chat');
  assert.throws(() => verifyReport(report), /BM06.*declares an implementation package/);
});

test('runtime platform contracts have one owner and either launcher can load the desktop host', t => {
  for (const platform of ['windows', 'wsl']) {
    const report = fixture(t);
    sourceOwner(report, ':runtime:platform', 'runtime/platform', 'PlatformPaths',
      'com.mindtravel.reduction.runtime.platform');
    const launcher = additionalProductionModule(report, ':platform:' + platform, 'platform/' + platform);
    launcher.configurations.push({name: 'runtimeClasspath', projects: [':app:desktop-host'], libraries: []});
    assert.equal(verifyReport(report).status, 'passed');
  }
  const wrong = fixture(t);
  sourceOwner(wrong, ':runtime:chat', 'runtime/chat', 'PlatformPaths', 'com.mindtravel.reduction.runtime.platform');
  assert.throws(() => verifyReport(wrong), /BM06.*implementation package/);
});

test('a distribution-only packaging configuration ships a separate program without a code edge', t => {
  const report=fixture(t);
  const windows=additionalProductionModule(report,':platform:windows','platform/windows');
  sourceOwner(report,':platform:fixture-program','platform/fixture-program');
  windows.declaredProjects=[{name:'fixtureProgram',projects:[':platform:fixture-program'],packaging:true}];
  assert.equal(verifyReport(report).status,'passed',
    'The copy spec may ship a program the backend does not depend on');
  windows.declaredProjects[0].packaging=false;
  assert.throws(()=>verifyReport(report),/BM01.*fixtureProgram.*fixture-program/,
    'The same configuration is a forbidden dependency when it is not packaging-only');
});

test('testImplementation cannot hide a forbidden production module edge', t => {
  const report=fixture(t);
  const workspace=additionalProductionModule(report,':plugin:tool:workspace','plugin/tool/workspace');
  workspace.declaredProjects=[{name:'testImplementation',projects:[':plugin:standard:settings']}];
  assert.throws(() => verifyReport(report), /BM01.*testImplementation.*standard:settings/);
});

test('the CARD workspace tool catalog is not a production or test dependency', t => {
  const report=fixture(t);
  const cards=additionalProductionModule(report,':plugin:standard:cards:tools','plugin/standard/cards/tools');
  cards.declaredProjects=[{name:'testImplementation',projects:[':plugin:tool:workspace']}];
  assert.throws(() => verifyReport(report), /BM01.*testImplementation.*tool:workspace/);
  cards.declaredProjects=[{name:'implementation',projects:[':plugin:tool:workspace']}];
  assert.throws(() => verifyReport(report), /BM01.*implementation.*tool:workspace/);
});

test('check modules own main sources without becoming production modules', t => {
  const report=fixture(t);
  const directory=path.join(report.repository,'dev/checks/integration/delivery-benchmarks');
  const source=path.join(directory,'runner/BenchmarkCases.kt');
  fs.mkdirSync(path.dirname(source),{recursive:true});
  fs.writeFileSync(source,'package checks.deliverybenchmarks\nclass BenchmarkCases\n');
  report.checkSourceOwners=[{id:':dev:checks:integration:delivery-benchmarks',directory,sourceFiles:[source]}];
  assert.equal(verifyReport(report).status,'passed');
  report.checkSourceOwners=[];
  assert.throws(() => verifyReport(report), /BM10.*no compiler owner/);
});

test('a compiler cannot borrow another module test directory', t => {
  const report=fixture(t);
  const runtime=report.modules[0];
  report.testOwners=[{
    id:runtime.id,
    directory:runtime.directory,
    sourceFiles:[path.join(report.repository,'tests/plugin/model/support/AdapterTest.kt')],
  }];
  assert.throws(() => verifyReport(report), /BM08.*compiles tests from another owner/);
  report.testOwners[0].sourceFiles=[path.join(report.repository,'runtime/api/test/ContractTest.kt')];
  assert.equal(verifyReport(report).status,'passed');
});

test('compiled source and packaged native scripts are scanned for fixed settings', t => {
  const report=fixture(t);
  const source=report.sourceOwners[0].sourceFiles[0];
  fs.writeFileSync(source, 'package core\nval port = 8780\nval endpoint = "http://127.0.0.1"\n');
  const native=path.join(report.repository,'platform/windows/native');
  fs.mkdirSync(native,{recursive:true});
  fs.writeFileSync(path.join(native,'command.py'), 'program = "git.exe"\n');
  assert.deepEqual(hardcodedSettings(report).map(row=>row.setting).sort(),
    ['Git executable name','fixed API endpoint','loopback address','port'].sort());
});

test('Android can neither embed a desktop endpoint nor an installed PowerShell path', t => {
  const report=fixture(t);
  sourceOwner(report,':platform:android','platform/android');
  const source=report.sourceOwners.at(-1).sourceFiles[0];
  fs.writeFileSync(source, String.raw`val endpoint = "http://127.0.0.1:8788"
val executable = "System32\\WindowsPowerShell\\v1.0\\powershell.exe"
`);
  assert(hardcodedSettings(report).some(row=>row.setting==='PowerShell path'));
  assert(hardcodedSettings(report).some(row=>row.setting==='loopback address'));
});

test('retired source roots and compatibility links are rejected', t => {
  const report=fixture(t);
  const retired=path.join(report.repository,'runtime/chat/src/app');
  fs.mkdirSync(retired,{recursive:true});
  fs.writeFileSync(path.join(retired,'OldEntry.kt'),'package retired\nclass OldEntry\n');
  assert.throws(()=>verifySourceLayout(report),/BM09.*retired source root/);
  fs.unlinkSync(path.join(retired,'OldEntry.kt'));

  const sources=report.modules[0].sourceRoots[0];
  fs.symlinkSync(sources,path.join(path.dirname(sources),'compat'), 'junction');
  assert.throws(()=>verifySourceLayout(report),/BM09.*symbolic link/);
});


test('unregistered desktop host sources and omitted files inside registered projects fail the ownership gate', t => {
  for (const name of ['app/desktop-host/src/host/OrchestratorOffice.kt',
    'plugin/model/support/secondary/Excluded.java']) {
    const report = fixture(t);
    const source = path.join(report.repository, name);
    fs.mkdirSync(path.dirname(source), {recursive:true});
    fs.writeFileSync(source, 'package missing;\n');
    assert.throws(() => verifyReport(report), error => error.message.includes('BM10') && error.message.includes(name));
  }
});

test('mirrored test files must be compiled by their own test project', t => {
  const report = fixture(t);
  const file = path.join(report.repository,'tests','runtime','api','RoundTrip.kt');
  fs.mkdirSync(path.dirname(file),{recursive:true});
  fs.writeFileSync(file,'package fixture\n');
  assert.throws(() => verifyReport(report),/BM10.*test source has no compiler owner/);
  report.testOwners = [{id:':runtime:api',directory:report.modules[0].directory,sourceFiles:[file]}];
  assert.equal(verifyReport(report).status,'passed');
});

test('compiled output is excluded while authored source in a package named build is covered', t => {
  const report = fixture(t), module = report.modules[0];
  const generated = path.join(module.directory, 'build', 'generated', 'Bindings.kt');
  fs.mkdirSync(path.dirname(generated), {recursive:true});
  fs.writeFileSync(generated, 'package generated\n');
  assert.equal(verifyReport(report).status,'passed');
  const authored = path.join(module.sourceRoots[0], 'build', 'Missing.kt');
  fs.mkdirSync(path.dirname(authored),{recursive:true});
  fs.writeFileSync(authored, 'package build\n');
  assert.throws(() => verifyReport(report),/BM10.*Missing\.kt/);
});

test('resource-only projects and Android cannot hide forbidden application dependencies', t => {
  for (const id of [':plugin:standard:ui', ':platform:android']) {
    const report = fixture(t), name=id.slice(1).replaceAll(':','/');
    report.sourceOwners.push({id,directory:path.join(report.repository,name),sourceFiles:[],
      declaredProjects:[{name:'implementation',projects:[':app:desktop-host']}]});
    assert.throws(() => verifyReport(report),/BM01.*implementation.*:app:desktop-host/);
  }
});

test('Android command strings cannot bake in an unqualified PowerShell executable or port', t => {
  const report = fixture(t);
  sourceOwner(report,':platform:android','platform/android','Phone');
  const file = report.sourceOwners.at(-1).sourceFiles[0];
  fs.writeFileSync(file, 'val command = "powershell.exe -NoProfile -Command " + escaped\n' +
    'val modern = "pwsh -NoProfile"\nval servicePort: Int = 9443\nval resolved = configured.shellCommand\n');
  assert.deepEqual(hardcodedSettings(report).map(({line,setting})=>[line,setting]),
    [[1,'PowerShell path'],[2,'PowerShell path'],[3,'port']]);
});

test('Android reads the Windows installation receipt path from configuration', t => {
  const report = fixture(t);
  sourceOwner(report, ':platform:android', 'platform/android', 'Receipt');
  const file = report.sourceOwners.at(-1).sourceFiles[0];
  fs.writeFileSync(file, 'val receipt = "Reduction-beta/installation.json"\nval configured = BuildConfig.WINDOWS_INSTALLATION_RECEIPT\n');
  assert.deepEqual(hardcodedSettings(report).map(({line,setting}) => [line,setting]), [[1,'Windows installation receipt']]);
});

test('ordinary modules cannot use reflection or silently replace an absent platform provider', t => {
  const report = fixture(t);
  const module = additionalProductionModule(report,':plugin:tool:workspace','plugin/tool/workspace');
  const source = report.sourceOwners.find(row => row.id === module.id).sourceFiles[0];
  const write = expression => fs.writeFileSync(source,'package fixture\nval value = '+expression+'\n');
  write('Class.forName("fixture.Hidden")');
  assert.throws(() => verifyReport(report), /BM04.*reflective/);
  write('ServiceLoader.load(Host::class.java).singleOrNull() ?: DefaultHost()');
  assert.throws(() => verifyReport(report), /BM04.*silent service fallback/);
  write('ServiceLoader.load(Host::class.java).singleOrNull() ?: error("A host is required")');
  assert.equal(verifyReport(report).status,'passed');
});

function registeredPlugin(report, body, className = 'SamplePlugin') {
  const directory = 'plugin/tool/sample';
  const module = additionalProductionModule(report, ':plugin:tool:sample', directory);
  const owner = report.sourceOwners.find(row => row.id === module.id);
  const source = owner.sourceFiles[0];
  fs.mkdirSync(path.dirname(source), {recursive:true});
  fs.writeFileSync(source, 'package com.mindtravel.reduction.plugin.tool.sample\n' + body);
  const registry = path.join(report.repository, directory,
    'resources/META-INF/services/com.mindtravel.reduction.runtime.loading.plugin.Plugin');
  fs.mkdirSync(path.dirname(registry), {recursive:true});
  fs.writeFileSync(registry, 'com.mindtravel.reduction.plugin.tool.sample.' + className + '\n');
  return {report, source, className};
}

test('provider wire fields stay in model plugins or the diagnostic redactor', t => {
  const neutral = fixture(t);
  fs.writeFileSync(path.join(neutral.modules[0].sourceRoots[0], 'Entry.kt'),
    'package core\nval raw = "reasoning_content"\n');
  assert.throws(() => verifyReport(neutral), /BM04.*:runtime:api.*reasoning_content/) ;
  const model = fixture(t);
  fs.writeFileSync(path.join(model.modules[1].sourceRoots[0], 'Entry.kt'),
    'package model\nval raw = "reasoning_content"\n');
  assert.equal(verifyReport(model).status, 'passed');
  const diagnostic = fixture(t);
  sourceOwner(diagnostic, ':runtime:http', 'runtime/http');
  fs.writeFileSync(diagnostic.sourceOwners.at(-1).sourceFiles[0],
    'package com.mindtravel.reduction.runtime.http\nval excluded = setOf("reasoning_content")\n');
  assert.equal(verifyReport(diagnostic).status, 'passed');
  const phrase = fixture(t);
  fs.writeFileSync(path.join(phrase.modules[0].sourceRoots[0], 'Entry.kt'),
    'package core\nval mode = "thinking is disabled"\n');
  assert.throws(() => verifyReport(phrase), /BM04.*thinking mode disabled/);
});

test('model adapters and generic loops cannot choose the chat delivery tool or its prompt', t => {
  for (const owner of [':runtime:lifecycle',':runtime:model',':plugin:harness:superagent:runtime',':plugin:model:support']) {
    const report=fixture(t);
    sourceOwner(report,owner,owner.slice(1).replaceAll(':','/'));
    const source=report.sourceOwners.at(-1).sourceFiles[0];
    for (const field of ['submit_reply','harness/superagent-beta/master','SubmitReplyTool']) {
      fs.writeFileSync(source, 'package example\nval rule="'+field+'"\n');
      assert.deepEqual(providerProtocolProblems(report).map(row=>row.field),[field]);
    }
    fs.writeFileSync(source, 'package example\nval rule=ToolRequirement.REQUIRED\n');
    assert.deepEqual(providerProtocolProblems(report),[]);
  }
});

test('subscription transport and modality discovery cannot move to the workspace or lifecycle', t => {
  for(const field of ['inputModalities','allowProviderModelFallback','turn/start','thread/start','model/list']){
    for(const owner of [':app:desktop-superagent-host',':plugin:harness:superagent:runtime',':runtime:lifecycle']){
      const report=fixture(t);
      sourceOwner(report,owner,owner.slice(1).replaceAll(':','/'));
      fs.writeFileSync(report.sourceOwners.at(-1).sourceFiles[0], 'package example\nval request="'+field+'"\n');
      assert.deepEqual(providerProtocolProblems(report).map(row=>row.field),[field]);
    }
    const plugin=fixture(t);
    fs.writeFileSync(path.join(plugin.modules[1].sourceRoots[0],'Entry.kt'),'package model\nval wire="'+field+'"\n');
    assert.deepEqual(providerProtocolProblems(plugin),[]);
  }
});

test('provider protocol problems are reported from the single field list', t => {
  const report = fixture(t);
  fs.writeFileSync(path.join(report.modules[0].sourceRoots[0], 'Entry.kt'),
    'package core\nval raw = "dots_tool_lease"\n');
  assert.deepEqual(providerProtocolProblems(report).map(row => [row.owner, row.field]),
    [[':runtime:api', 'dots_tool_lease']]);
});

test('registered plugins are independent classes without shared mutable object state', t => {
  const conforming = registeredPlugin(fixture(t),
    'class SamplePlugin : Plugin { override val id = "sample"; override val kind = PluginKind.TOOL }\n');
  assert.equal(verifyReport(conforming.report).status, 'passed');
  assert.deepEqual(pluginStateProblems(conforming.report), []);
});

test('an object plugin, constructor arguments, companion var or mutable companion collection fail', t => {
  const cases = [
    ['object plugin', 'object SamplePlugin : Plugin { override val id = "sample"; override val kind = PluginKind.TOOL }\n'],
    ['constructor arguments', 'class SamplePlugin(val host: String) : Plugin { override val id = "sample"; override val kind = PluginKind.TOOL }\n'],
    ['companion var', 'class SamplePlugin : Plugin { override val id = "sample"; override val kind = PluginKind.TOOL\n  companion object { var count = 0 }\n}\n'],
    ['mutable companion collection', 'class SamplePlugin : Plugin { override val id = "sample"; override val kind = PluginKind.TOOL\n  companion object { val cache = mutableMapOf<String, String>() }\n}\n'],
    ['top-level var', 'var shared = ""\nclass SamplePlugin : Plugin { override val id = "sample"; override val kind = PluginKind.TOOL }\n'],
  ];
  for (const [name, body] of cases) {
    const {report, className} = registeredPlugin(fixture(t), body);
    assert.throws(() => verifyReport(report), /BM13/, name);
    assert(pluginStateProblems(report).some(row => row.plugin === 'com.mindtravel.reduction.plugin.tool.sample.' + className), name);
  }
});

test('an explicit process-wide cache allowlist records the reason for shared state', t => {
  const {report, className} = registeredPlugin(fixture(t),
    'class SamplePlugin : Plugin { override val id = "sample"; override val kind = PluginKind.TOOL\n  companion object { val cache = mutableMapOf<String, String>() }\n}\n');
  assert.throws(() => verifyReport(report), /BM13/);
  const key = 'com.mindtravel.reduction.plugin.tool.sample.' + className + '#cache';
  pluginSharedStateAllowlist.set(key, 'synthetic allowlist control');
  t.after(() => pluginSharedStateAllowlist.delete(key));
  assert.equal(verifyReport(report).status, 'passed');
  assert.deepEqual(pluginStateProblems(report), []);
});

test('a hand-written tool-name set outside a registration site is a second authorization list',t=>{
  const root=fs.mkdtempSync(path.join(os.tmpdir(),'tool-name-authority-'));t.after(()=>fs.rmSync(root,{recursive:true,force:true}));
  const source=path.join(root,'app/example/src/Host.kt');
  fs.mkdirSync(path.dirname(source),{recursive:true});
  fs.writeFileSync(source,'package example\nprivate val readSpec = ToolSpec("read", "d", emptyList())\nprivate val shellSpec = ToolSpec("shell", "d", emptyList())\nprivate val allowedTools = setOf("read", "shell")\nfun permits(name: String) = name in allowedTools\n');
  const report={repository:root,sourceOwners:[{id:':app:example',directory:path.join(root,'app/example'),sourceFiles:[source]}]};
  const issues=toolNameAuthorizationProblems(report);
  assert.equal(issues.length,1);
  assert.equal(issues[0].declaration,'allowedTools');
});
test('the same literal set with an ordinary name and tool names at a registration site is allowed',t=>{
  const root=fs.mkdtempSync(path.join(os.tmpdir(),'tool-name-authority-'));t.after(()=>fs.rmSync(root,{recursive:true,force:true}));
  const safe=path.join(root,'app/example/src/Model.kt');
  const registration=path.join(root,'app/desktop-superagent-host/src/superagent/WorkspaceToolBindings.kt');
  fs.mkdirSync(path.dirname(safe),{recursive:true});fs.mkdirSync(path.dirname(registration),{recursive:true});
  fs.writeFileSync(safe,'package example\nprivate val complete = setOf("stop", "tool_calls")\n');
  fs.writeFileSync(registration,'package example\nprivate val MAIN_SESSION_TOOLS = setOf("orchestrator_route", "orchestrator_read")\n');
  const report={repository:root,sourceOwners:[{id:':app:example',directory:path.join(root,'app/example'),sourceFiles:[safe]},
    {id:':app:desktop-superagent-host',directory:path.join(root,'app/desktop-superagent-host'),sourceFiles:[registration]}]};
  assert.deepEqual(toolNameAuthorizationProblems(report),[]);
});

test('vendor-specific Codex identifiers stay inside the Codex plugin', t => {
  const report = fixture(t);
  sourceOwner(report, ':runtime:model', 'runtime/model');
  fs.writeFileSync(report.sourceOwners.at(-1).sourceFiles[0], 'package com.mindtravel.reduction.boundaryfixture.runtime.model\nval CodexRole = "x"\n');
  assert.throws(() => verifyReport(report), /BM15.*Codex/);
  const plugin = fixture(t);
  sourceOwner(plugin, ':plugin:model:codex', 'plugin/model/codex');
  fs.writeFileSync(plugin.sourceOwners.at(-1).sourceFiles[0],
    'package com.mindtravel.reduction.plugin.model.codex\nclass CodexPlugin\n');
  assert.equal(verifyReport(plugin).status, 'passed');
});

test('Orca identifiers stay inside the Orca plugin, matched as a word', t => {
  const report = fixture(t);
  sourceOwner(report, ':runtime:model', 'runtime/model');
  fs.writeFileSync(report.sourceOwners.at(-1).sourceFiles[0], 'package com.mindtravel.reduction.boundaryfixture.runtime.model\nval OrcaSession = "x"\n');
  assert.throws(() => verifyReport(report), /BM15.*Orca/);
  const word = fixture(t);
  sourceOwner(word, ':runtime:model', 'runtime/model');
  fs.writeFileSync(word.sourceOwners.at(-1).sourceFiles[0], 'package com.mindtravel.reduction.boundaryfixture.runtime.model\nval orchestratorCalls = 1\n');
  assert.equal(verifyReport(word).status, 'passed');
  const plugin = fixture(t);
  sourceOwner(plugin, ':plugin:model:orca', 'plugin/model/orca');
  fs.writeFileSync(plugin.sourceOwners.at(-1).sourceFiles[0], 'package com.mindtravel.reduction.plugin.model.orca\nclass OrcaPlugin\n');
  assert.equal(verifyReport(plugin).status, 'passed');
});

test('only listed files may name the external Codex desktop app window', t => {
  for (const reason of codexReferenceExceptions.values()) assert.ok(reason.trim().length > 0);
  const allowed = fixture(t);
  const allowedApp = allowed.sourceOwners.find(row => row.id === ':app:desktop-host');
  const allowedFile = path.join(allowedApp.directory, 'src/host/SelectedDesktop.kt');
  fs.mkdirSync(path.dirname(allowedFile), {recursive: true});
  fs.writeFileSync(allowedFile, 'package com.mindtravel.reduction.app.desktophost.host\nenum class App { CODEX, ANTIGRAVITY }\n');
  allowedApp.sourceFiles = [allowedFile];
  assert.equal(verifyReport(allowed).status, 'passed');
  const sibling = fixture(t);
  const siblingApp = sibling.sourceOwners.find(row => row.id === ':app:desktop-host');
  const siblingFile = path.join(siblingApp.directory, 'src/host/Sibling.kt');
  fs.mkdirSync(path.dirname(siblingFile), {recursive: true});
  fs.writeFileSync(siblingFile, 'package com.mindtravel.reduction.app.desktophost.host\nval codex = "x"\n');
  siblingApp.sourceFiles = [siblingFile];
  assert.throws(() => verifyReport(sibling), /BM15.*Codex/);
});

test('model-visible tool failures are assembled only by the shared component',t=>{
  const direct=fixture(t);
  fs.writeFileSync(path.join(direct.modules[2].sourceRoots[0],'Entry.kt'),
    'package harness\nclass Entry {\n fun f(){ val x = "工具执行失败：" }\n}\n');
  assert.throws(()=>verifyReport(direct),/BM16.*prefix/);

  const caught=fixture(t);
  fs.writeFileSync(path.join(caught.modules[2].sourceRoots[0],'Entry.kt'),
    'package harness\nclass Entry {\n fun f() { try { work() } catch (failure: ToolProblem) { HarnessToolResult(failure.message.orEmpty(), false, failure.code) } }\n}\n');
  assert.throws(()=>verifyReport(caught),/BM16.*ToolProblem/);

  const helper=fixture(t);
  fs.writeFileSync(path.join(helper.modules[2].sourceRoots[0],'Entry.kt'),
    'package harness\nclass Entry {\n fun f() { try { work() } catch (problem: ToolProblem) { failure(problem.code, problem.message ?: "x") } }\n}\n');
  assert.throws(()=>verifyReport(helper),/BM16.*ToolProblem/);

  const shared=fixture(t);
  fs.writeFileSync(path.join(shared.modules[2].sourceRoots[0],'Entry.kt'),
    'package harness\nclass Entry {\n fun f() { try { work() } catch (failure: ToolProblem) { HarnessToolResult(ToolFailures.textFor(failure, "x"), false, failure.code) } }\n}\n');
  assert.equal(verifyReport(shared).status,'passed');
});
