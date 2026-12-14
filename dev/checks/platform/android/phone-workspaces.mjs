import assert from 'node:assert/strict';
import {readFile, writeFile} from 'node:fs/promises';
import path from 'node:path';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';
import {verifyTaskAuthorities} from './phone-task-authority.mjs';

const [location, output, gradleResults] = process.argv.slice(2);
assert(location && output, 'Use <isolated JVM evidence directory> <output.json>');
if (gradleResults) {
  for (const [name, count] of [['PhoneNotificationReceiptTest',7],['PhoneTaskAuthorityTest',9]]) {
    const xml=await readFile(path.join(gradleResults,'TEST-com.mindtravel.reduction.platform.android.sync.'+name+'.xml'),'utf8');
    const tag=xml.match(/<testsuite\b[^>]*>/)?.[0];
    assert(tag && !/<failure\b|<error\b/.test(xml), 'Failed or missing native tests: '+name);
    assert.equal(Number(tag.match(/\btests="(\d+)"/)?.[1]),count);
    for(const attribute of ['failures','errors','skipped'])assert.equal(Number(tag.match(new RegExp('\\b'+attribute+'="(\\d+)"'))?.[1]??0),0);
  }
} else assert.equal(JSON.parse(await readFile(path.join(location, 'junit.json'), 'utf8')).passed, true);
const document = new URL('../../../../docs/platform/android/assistant-workspaces.md', import.meta.url);
const groups = [
  {section:'通知确认', names:['saved-ack','cleared-ack','receipt-unrecorded','receipt-busy','changed-ack-peer'],
    labels:{FN01:'已保存内容读回',FN02:'已清空截止读回',FN03:'忙碌或缺少回执',FN04:'当前配对确认成功',FN05:'配对改变或确认失败'}},
];
function observe(record) {
  let receipt;
  return record.steps.map(({event,proof:p})=>{
    assert(p && Object.keys(p).length, event+': missing actual observation');
    let state;
    switch(event) {
      case 'FN01':
        assert.equal(p.outcome,'saved');assert(p.displayed);receipt=p;state='Receipt';break;
      case 'FN02':
        assert.equal(p.outcome,'cleared');assert(Number.isInteger(p.clearedAt)&&p.clearedAt>0);receipt=p;state='Receipt';break;
      case 'FN03':
        assert.equal(p.persisted,null);assert.deepEqual(p.acks,[]);state='Kept';break;
      case 'FN04':
        assert.equal(p.acks.length,1);assert.deepEqual(p.acks[0].receipt,receipt);assert.deepEqual(p.persisted,receipt);
        state='Acknowledged';break;
      case 'FN05':
        assert.deepEqual(p.acks,[]);assert.deepEqual(p.persisted,receipt);state='Kept';break;
      default:assert.fail('Unknown event '+event);
    }
    return {event,state};
  });
}
const results=[];
if(gradleResults) {
  const section='手机查看电脑任务模型';
  const labels={PM01:'授权目录返回电脑角色', PM02:'通知回执更新角色', PM03:'连接代次变化', PM04:'电脑撤销授权', PM05:'更换配对身份'};
  const {machine}=await readDocumentedMachine(document,{section,labels});
  const receipts=JSON.parse(await readFile(path.join(location,'traces/paired-models.json'),'utf8'));
  const trace=receipts.map(({event,role})=>{
    if(role)assert.equal(role.model,event==='PM02'?'test-b':'test-a');
    return {event,state:role?'Known':'Empty'};
  });
  machine.verifyCoverage([trace]);
  const stale=structuredClone(trace);stale.at(-1).state='Known';
  assert.throws(()=>machine.verifyTrace(stale),/PM05/);
  results.push({section,edges:Object.keys(labels),staleRejected:true});
}
for(const group of groups) {
  const {machine}=await readDocumentedMachine(document,{section:group.section,labels:group.labels});
  const records=await Promise.all(group.names.map(async name=>JSON.parse(await readFile(path.join(location,'traces',name+'.json'),'utf8'))));
  const traces=records.map(observe);
  machine.verifyCoverage(traces);
  const altered=structuredClone(records[0]);
  const target=altered.steps.find(step=>step.event==='FN04');
  delete target.proof.acks[0].receipt;
  assert.throws(()=>observe(altered),'Missing actual receipt must be rejected');
  const wrong=structuredClone(traces[0]);wrong.at(-1).state='Rejected';
  assert.throws(()=>machine.verifyTrace(wrong),'Wrong observed state must be rejected');
  results.push({section:group.section,scenarios:records.length,edges:Object.keys(group.labels),missingReceiptRejected:true,wrongStateRejected:true});
}
const taskControls=await verifyTaskAuthorities(path.join(location,'traces','task-control'));
await writeFile(output,JSON.stringify({status:'passed',results,taskControls},null,2));
console.log('PASS Phone task authority PT01–PT10 and notification FN01–FN05, with actual receipt, storage and authority negatives');
