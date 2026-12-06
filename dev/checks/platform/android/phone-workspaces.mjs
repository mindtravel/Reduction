import assert from 'node:assert/strict';
import {readFile, writeFile} from 'node:fs/promises';
import path from 'node:path';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';
import {verifyTaskAuthorities} from './phone-task-authority.mjs';

const WORKSPACE_PROTOCOL = 'superagent-assistant-v2';
const [location, output, gradleResults] = process.argv.slice(2);
assert(location && output, 'Use <isolated JVM evidence directory> <output.json>');
if (gradleResults) {
  for (const [name, count] of [['PhoneAttachmentDispatchTest',11],['PhoneNotificationReceiptTest',7],['PhoneTaskAuthorityTest',9]]) {
    const xml=await readFile(path.join(gradleResults,'TEST-com.mindtravel.reduction.platform.android.sync.'+name+'.xml'),'utf8');
    const tag=xml.match(/<testsuite\b[^>]*>/)?.[0];
    assert(tag && !/<failure\b|<error\b/.test(xml), 'Failed or missing native tests: '+name);
    assert.equal(Number(tag.match(/\btests="(\d+)"/)?.[1]),count);
    for(const attribute of ['failures','errors','skipped'])assert.equal(Number(tag.match(new RegExp('\\b'+attribute+'="(\\d+)"'))?.[1]??0),0);
  }
} else assert.equal(JSON.parse(await readFile(path.join(location, 'junit.json'), 'utf8')).passed, true);
const document = new URL('../../../../docs/platform/android/assistant-workspaces.md', import.meta.url);
const groups = [
  {section:'目录与调用', names:['send','read','sync-failed-false','sync-failed-true','changed-scope','changed-peer','legacy','host-refused'],
    labels:{FP01:'新协议与身份有效',FP02:'旧协议或错误身份',FP03:'原消息同步并读回',FP04:'同步失败或原消息改变',FP05:'复核绑定后发送',FP06:'只读查询',FP07:'配对或授权改变',FP08:'实际工具回执',FP09:'宿主拒绝'}},
  {section:'通知确认', names:['saved-ack','cleared-ack','receipt-unrecorded','receipt-busy','changed-ack-peer'],
    labels:{FN01:'已保存内容读回',FN02:'已清空截止读回',FN03:'忙碌或缺少回执',FN04:'当前配对确认成功',FN05:'配对改变或确认失败'}},
];
function observe(record) {
  let synced, receipt;
  return record.steps.map(({event,proof:p})=>{
    assert(p && Object.keys(p).length, event+': missing actual observation');
    let state;
    switch(event) {
      case 'FP01':
        assert.equal(p.workspaceProtocol,WORKSPACE_PROTOCOL);
        assert.deepEqual(p.workspaceTools.map(t=>t.name),['send_request','read_result','ask_workspace']);
        assert(p.scope && p.authorizationScope); state='Catalog'; break;
      case 'FP03':
        assert.equal(p.role,'user'); assert(p.messageId && p.libraryId && p.text && p.at>0);
        synced=p; state='Synced'; break;
      case 'FP05':
        assert.equal(p.workspaceProtocol,WORKSPACE_PROTOCOL); assert.equal(p.tool,'send_request');
        assert(p.scope); assert.deepEqual(Object.keys(p.arguments).sort(),['brief','project']);
        assert.equal(p.origin.messageId,synced.messageId);assert.equal(p.origin.libraryId,synced.libraryId);assert.equal(p.origin.at,synced.at);
        state='Executing';break;
      case 'FP06':
        assert.equal(p.call.tool,'read_result');assert.equal(p.syncs,0);assert.equal(p.desktopMessagePresent,false);
        state='Executing';break;
      case 'FP02':case 'FP04':case 'FP07':
        assert(p.error);assert.equal(p.calls,0);assert.equal(p.triggers,0);state='Rejected';break;
      case 'FP08':
        assert.equal(p.status,'SUCCEEDED');assert(p.receipt);
        if(p.receipt.received){assert.equal(p.receipt.received,'stored');assert(p.receipt.triggerId);assert.equal(p.triggers,1);}
        else {assert(p.receipt.result);assert.equal(p.triggers,0);}
        state='Returned';break;
      case 'FP09':
        assert.equal(p.status,'FAILED');assert(p.text);assert.equal(p.triggers,0);state='Rejected';break;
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
for(const group of groups) {
  const {machine}=await readDocumentedMachine(document,{section:group.section,labels:group.labels});
  const records=await Promise.all(group.names.map(async name=>JSON.parse(await readFile(path.join(location,'traces',name+'.json'),'utf8'))));
  const traces=records.map(observe);
  machine.verifyCoverage(traces);
  const altered=structuredClone(records[0]);
  const target=altered.steps.find(step=>step.event==='FP08'||step.event==='FN04');
  if(target.event==='FP08')delete target.proof.receipt;
  else delete target.proof.acks[0].receipt;
  assert.throws(()=>observe(altered),'Missing actual receipt must be rejected');
  const wrong=structuredClone(traces[0]);wrong.at(-1).state='Rejected';
  assert.throws(()=>machine.verifyTrace(wrong),'Wrong observed state must be rejected');
  results.push({section:group.section,scenarios:records.length,edges:Object.keys(group.labels),missingReceiptRejected:true,wrongStateRejected:true});
}
const taskControls=await verifyTaskAuthorities(path.join(location,'traces','task-control'));
await writeFile(output,JSON.stringify({status:'passed',results,taskControls},null,2));
console.log('PASS Phone workspace FP01–FP09, task authority PT01–PT10 and notification FN01–FN05, with actual receipt, storage and authority negatives');
