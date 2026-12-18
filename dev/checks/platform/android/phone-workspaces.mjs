import assert from 'node:assert/strict';
import {readFile, writeFile} from 'node:fs/promises';
import path from 'node:path';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';
import {verifyTaskAuthorities} from './phone-task-authority.mjs';

const [location, output, gradleResults] = process.argv.slice(2);
assert(location && output, 'Use <isolated JVM evidence directory> <output.json>');
if (gradleResults) {
  for (const [name, count] of [['PhoneTaskModelsTest',1],['PhoneTaskAuthorityTest',9]]) {
    const xml=await readFile(path.join(gradleResults,'TEST-com.mindtravel.reduction.platform.android.sync.'+name+'.xml'),'utf8');
    const tag=xml.match(/<testsuite\b[^>]*>/)?.[0];
    assert(tag && !/<failure\b|<error\b/.test(xml), 'Failed or missing native tests: '+name);
    assert.equal(Number(tag.match(/\btests="(\d+)"/)?.[1]),count);
    for(const attribute of ['failures','errors','skipped'])assert.equal(Number(tag.match(new RegExp('\\b'+attribute+'="(\\d+)"'))?.[1]??0),0);
  }
} else assert.equal(JSON.parse(await readFile(path.join(location, 'junit.json'), 'utf8')).passed, true);
const document = new URL('../../../../docs/platform/android/assistant-workspaces.md', import.meta.url);
const results=[];
if(gradleResults) {
  const section='手机查看电脑任务模型';
  const labels={PM01:'授权目录返回电脑角色', PM02:'下一次连接检查更新角色', PM03:'连接代次变化', PM04:'电脑撤销授权', PM05:'更换配对身份'};
  const {machine}=await readDocumentedMachine(document,{section,labels});
  const receipts=JSON.parse(await readFile(path.join(location,'traces/paired-models.json'),'utf8'));
  let afterPm02=false;
  const trace=receipts.map(({event,role})=>{
    if(role)assert.equal(role.model,event==='PM02'||afterPm02?'test-b':'test-a');
    if(event==='PM02')afterPm02=true;
    return {event,state:role?'Known':'Empty'};
  });
  machine.verifyCoverage([trace]);
  const stale=structuredClone(trace);stale.at(-1).state='Known';
  assert.throws(()=>machine.verifyTrace(stale),/PM05/);
  results.push({section,edges:Object.keys(labels),staleRejected:true});
}
const taskControls=await verifyTaskAuthorities(path.join(location,'traces','task-control'));
await writeFile(output,JSON.stringify({status:'passed',results,taskControls},null,2));
console.log('PASS Phone task models PM01–PM05 and task authority PT01–PT10, with actual storage and authority negatives');
