import assert from 'node:assert/strict';
import {mkdtemp,mkdir,readFile,rm,writeFile} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import path from 'node:path';
import test from 'node:test';
import {sourceLinkTarget} from './historical-source-links.mjs';

const moves = [
  [
    "docs/dev/verification/card-delivery-links.md",
    "platform/windows/test/CardReadReferenceContract.kt",
    "platform/windows/test/integration/cards/CardReadReferenceContract.kt"
  ],
  [
    "docs/dev/verification/card-delivery-links.md",
    "plugin/harness/agent-company/jvm/src/CardDeliveries.kt",
    "plugin/harness/agent-company/jvm/src/cards/CardDeliveries.kt"
  ],
  [
    "docs/dev/verification/card-delivery-links.md",
    "plugin/harness/agent-company/jvm/src/ChiefOffice.kt",
    "plugin/harness/agent-company/jvm/src/chief/ChiefOffice.kt"
  ],
  [
    "docs/dev/verification/card-delivery-links.md",
    "plugin/harness/agent-company/jvm/src/ChiefTickets.kt",
    "plugin/harness/agent-company/jvm/src/chief/ChiefTickets.kt"
  ],
  [
    "docs/dev/verification/card-state-review.md",
    "plugin/harness/agent-company/jvm/src/CardTool.kt",
    "plugin/harness/agent-company/jvm/src/cards/CardTool.kt"
  ],
  [
    "docs/dev/verification/card-state-review.md",
    "plugin/harness/agent-company/jvm/src/ChiefOffice.kt",
    "plugin/harness/agent-company/jvm/src/chief/ChiefOffice.kt"
  ]
];
async function fixture(t) {
  const root=await mkdtemp(path.join(tmpdir(),'historical-source-links-'));
  t.after(()=>rm(root,{recursive:true,force:true}));
  return {root,async write(name,body='class Fixture') {
    const file=path.join(root,name);await mkdir(path.dirname(file),{recursive:true});
    await writeFile(file,body);return file;
  },url(document,target,suffix='') {
    return path.relative(path.dirname(path.join(root,document)),path.join(root,target)).split(path.sep).join('/')+suffix;
  }};
}
test('all six explicit historical links resolve to existing new files and retain line suffixes',async t=>{
  const f=await fixture(t);
  for(const [document,oldPath,newPath] of moves) {
    await f.write(newPath);
    const original='Historical evidence remains unchanged.\n';
    const file=await f.write(document,original);
    const result=await sourceLinkTarget(f.url(document,oldPath,'#L91-L97'),file,f.root);
    assert.equal(result.relative,newPath);assert.equal(result.target,path.join(f.root,newPath));
    assert.equal(result.suffix,'#L91-L97');assert(result.info.isFile());
    assert.equal(await readFile(file,'utf8'),original);
  }
});
test('the same old path in any other document remains a broken source link',async t=>{
  const f=await fixture(t),[,oldPath,newPath]=moves[0];await f.write(newPath);
  for(const document of ['docs/overview/architecture.md','docs/dev/verification/card-delivery-links.en.md',
    'docs/dev/verification/copy/card-delivery-links.md','docs/dev/verification/card-state-review.md']) {
    const result=await sourceLinkTarget(f.url(document,oldPath),path.join(f.root,document),f.root);
    assert.equal(result.relative,oldPath);assert.equal(result.info,null);
  }
});
test('unknown and near-matching targets in a historical document are not redirected',async t=>{
  const f=await fixture(t),[document,oldPath,newPath]=moves[0];await f.write(newPath);
  for(const target of [oldPath+'.backup','platform/windows/test/Unknown.kt']) {
    const result=await sourceLinkTarget(f.url(document,target,'#L4'),path.join(f.root,document),f.root);
    assert.equal(result.relative,target);assert.equal(result.suffix,'#L4');assert.equal(result.info,null);
  }
});
test('an approved mapping does not bypass a missing destination',async t=>{
  const f=await fixture(t),[document,oldPath,newPath]=moves[0];
  const result=await sourceLinkTarget(f.url(document,oldPath),path.join(f.root,document),f.root);
  assert.equal(result.relative,newPath);assert.equal(result.info,null);
});
test('ordinary files and directories retain normal resolution and suffixes',async t=>{
  const f=await fixture(t),document='docs/overview/architecture.md';
  await f.write('runtime/api/src/Fixture.kt');
  const result=await sourceLinkTarget(f.url(document,'runtime/api/src/Fixture.kt','?raw=1#L7'),path.join(f.root,document),f.root);
  assert.equal(result.relative,'runtime/api/src/Fixture.kt');assert.equal(result.suffix,'?raw=1#L7');assert(result.info.isFile());
  const directory=await sourceLinkTarget(f.url(document,'runtime/api/src'),path.join(f.root,document),f.root);
  assert(directory.info.isDirectory());
});
test('repository escape attempts remain rejected before mapping',async t=>{
  const f=await fixture(t),document='docs/dev/verification/card-delivery-links.md';
  await assert.rejects(sourceLinkTarget('../../../../outside.kt',path.join(f.root,document),f.root),/Link leaves repository/);
});
