import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import {classReferences,verifyReport} from './module-boundaries.mjs';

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
  const declarations=[[':runtime:api','runtime/api','core/Contract'],[':plugin:model:adapters','plugin/model/adapters','model/Adapter'],[':runtime:lifecycle','runtime/lifecycle','harness/Loop']];
  const modules=declarations.map(([id,directory,type])=>{
    const source=path.join(root,directory,'src/main/kotlin'),classes=path.join(root,directory,'build/classes/main');
    fs.mkdirSync(source,{recursive:true});fs.mkdirSync(classes,{recursive:true});
    fs.writeFileSync(path.join(source,'Entry.kt'),'package fixture\nclass Entry\n');
    fs.writeFileSync(path.join(classes,'Entry.class'),bytecode(type));
    return {id,directory:path.join(root,directory),sourceRoots:[source],classDirectories:[classes],
      configurations:[{name:'compileClasspath',projects:id===':runtime:api'?[':logging:diagnostics']:[':runtime:api',':logging:diagnostics'],libraries:['org.jetbrains.kotlin:kotlin-stdlib','org.json:json']}]};
  });
  const applicationClasses=path.join(root,'runtime/assembly/build/classes/main');
  fs.mkdirSync(applicationClasses,{recursive:true});
  fs.writeFileSync(path.join(applicationClasses,'Composition.class'),bytecode('app/Composition',['core/Contract','model/Adapter','harness/Loop']));
  modules.push({id:':runtime:assembly',directory:path.join(root,'runtime/assembly'),sourceRoots:[path.join(root,'runtime/assembly/src/main/kotlin'),path.join(root,'runtime/assembly/src/main/kotlin')],classDirectories:[applicationClasses],configurations:[]});
  const sourceOwners=modules.map(row=>({id:row.id,directory:row.directory,
    sourceFiles:row.id===':runtime:assembly'?[]:[path.join(row.sourceRoots[0],'Entry.kt')]}));
  return {schema:1,repository:root,modules,sourceOwners};
}

function sourceOwner(report,id,directory,name='Contract',pkg='com.mindtravel.reduction.boundaryfixture',relative='src/Contract.kt') {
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
  for(const owner of [':plugin:model:adapters',':runtime:lifecycle',':runtime:api']) {
    const report=fixture(t);report.modules.find(row=>row.id===owner).configurations[0].projects.push(':runtime:assembly');
    assert.throws(()=>verifyReport(report),/BM01.*forbidden project/);
  }
  const report=fixture(t);report.modules[2].configurations[0].libraries.push('com.squareup.okhttp3:okhttp');
  assert.throws(()=>verifyReport(report),/BM01.*forbidden library/);
});
test('model and harness cannot depend on one another through a transitive configuration',t=>{
  for(const [from,to] of [[1,':runtime:lifecycle'],[2,':plugin:model:adapters']]) {
    const report=fixture(t);report.modules[from].configurations.push({name:'runtimeClasspath',projects:[to],libraries:[]});
    assert.throws(()=>verifyReport(report),/BM01/);
  }
});
test('compiler source injection cannot disguise module ownership',t=>{
  const report=fixture(t);report.modules[1].sourceRoots.push(path.join(report.repository,'runtime/assembly/src/main/kotlin'));
  assert.throws(()=>verifyReport(report),/BM02.*source root/);
  const mixed=fixture(t);mixed.modules[3].sourceRoots.push(path.join(mixed.repository,'runtime/lifecycle/src/main/kotlin'));
  assert.throws(()=>verifyReport(mixed),/BM02.*mixes plugin/);
  const linked=fixture(t);linked.modules[1].sourceFiles=[path.join(linked.repository,'runtime/assembly/src/main/kotlin/Host.kt')];
  assert.throws(()=>verifyReport(linked),/BM02.*file owned outside/);
});
test('Java source roots and task source files obey the same ownership boundary',t=>{
  const model=fixture(t);model.modules[1].sourceRoots.push(path.join(model.repository,'runtime/assembly/src/main/java'));
  assert.throws(()=>verifyReport(model),/BM02.*source root/);
  const sourceFile=fixture(t);sourceFile.modules[2].sourceFiles=[path.join(sourceFile.repository,'plugin/model/adapters/src/main/java/Adapter.java')];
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
  const type=sourceOwner(report,id,directory,'OwnedBoundaryType'+report.modules.length,
    'com.mindtravel.reduction.boundaryfixture');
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

test('refactor-boundary: generic bytecode cannot hide a platform dependency from the declared classpath',async t=>{
  for(const [id,directory,platformId,platformDirectory] of [
    [':data','data',':platform:windows','platform/windows'],
    [':plugin:standard:cards','plugin/standard/cards',':platform:android','platform/android'],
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

// The agreed physical owners and pure reply boundary are part of module verification.
import './module-layout.test.mjs';
