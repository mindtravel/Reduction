import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const root = new URL('../../../../', import.meta.url);
const labels = {MI01:'让出后手动录音', MI02:'旧设备回执到达', MI03:'停止或取消',
  MI04:'释放前第二次申请', MI05:'确认硬件释放', MI06:'启动失败后再次申请'};
const {machine} = await readDocumentedMachine(new URL('docs/platform/android/pet-voice.md', root),
  {section:'手动录音与后台唤醒', labels});
const observed = (await readFile(new URL('platform/android/build/reports/manual-input.txt',root),'utf8')).split(',');
const states = {ACTIVE:'Manual',RELEASING:'Closing',ENDED:'Ready'};
assert.equal(observed.length,Object.keys(labels).length);
console.log(machine.verifyCoverage([Object.keys(labels).map((event,i)=>({event,state:states[observed[i]]}))]));
