import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';
import {readFile} from 'node:fs/promises';
import assert from 'node:assert/strict';

const root = new URL('../../../../', import.meta.url);
const {machine} = await readDocumentedMachine(new URL('docs/platform/android/update.md',root),{
  section:'更新与电脑连接共用入口',
  labels:{UC01:'核实直连电脑',UC02:'沿用验证过的入口读清单',UC03:'换连接或换库后拒绝旧回执',
    UC04:'受限连接读取清单',UC05:'手动检查中继不可用'}
});
const row = JSON.parse(await readFile(new URL('platform/android/build/reports/update-connection.json',root),'utf8'));
assert.deepEqual(row.direct,['curl','curl.exe','curl.exe']);
assert.equal(row.version,249);
assert.equal(row.rejected,true);
assert.equal(row.relay,249);
assert.match(row.manual,/中继/);
machine.verifyCoverage([
  [{event:'UC01',state:'Verified'},{event:'UC02',state:'Known'},{event:'UC03',state:'Changed'}],
  [{event:'UC04',state:'Known'}],[{event:'UC05',state:'Failed'}]
]);
console.log('PASS update connection UC01–UC05');
