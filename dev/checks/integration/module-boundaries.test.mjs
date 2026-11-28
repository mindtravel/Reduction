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
  return {schema:1,repository:root,modules};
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
