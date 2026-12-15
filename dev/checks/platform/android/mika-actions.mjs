import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

// Use the JUnit report produced after checking actual loopback requests and responses.
const {machine} = await readDocumentedMachine(new URL('../../../../docs/plugin/device/mika.md',import.meta.url),
  {section:'手机任务',labels:{MK01:'播放网易云',MK02:'暂停网易云',MK03:'美团查找',MK04:'拒绝越界参数',
    MK05:'读取完成回执',MK06:'需要本人处理',MK07:'任务失败',MK08:'取消被拒',MK09:'补充指令被拒'}});
const xml = await readFile(process.argv[2], 'utf8');
assert.match(xml,/<testsuite name="com\.mindtravel\.reduction\.platform\.android\.mika\.MikaActionsTest"/);
assert.doesNotMatch(xml,/<(?:failure|error|skipped)\b/);
const traces = [...xml.matchAll(/<testcase name="(MK\d+_\w+)"/g)].map(([,name])=>{
  const fields=name.split('_');
  const trace=[];
  while(fields.length) trace.push({event:fields.shift(),state:fields.shift()});
  return trace;
});
console.log(machine.verifyCoverage(traces));
