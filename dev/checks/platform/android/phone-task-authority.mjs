import assert from 'node:assert/strict';
import {readFile,writeFile} from 'node:fs/promises';
import path from 'node:path';
import {pathToFileURL} from 'node:url';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const labels={PT01:'查询进入宿主',PT02:'控制进入宿主',PT03:'操作或绑定无效',PT04:'查询回执仍属当前授权',
  PT05:'当前授权内提交实际变更',PT06:'提交前授权改变',PT07:'控制回执仍属当前授权',
  PT08:'查询期间授权改变',PT09:'提交后回执授权改变',PT10:'Engine 拒绝控制'};
const controls=['cancel','retry','resume'];
const changes=['revoke','regrant','library','scope','access'];
const cases=[
  ...controls.map(a=>'control-'+a),
  ...controls.flatMap(a=>changes.map(c=>'queued-'+a+'-'+c)),
  ...[false,true].flatMap(t=>changes.map(c=>'read-'+t+'-'+c)),
  ...controls.flatMap(a=>['revoke','library','scope'].map(c=>'late-'+a+'-'+c)),
  'read-current','missing-control','engine-refused','generation-tasks','generation-retry',
];
export function observeTask(record) {
  const last=record.packets.at(-1);
  assert(last && last.protocol==='workspace-control-v1' && last.operation==='task');
  assert(record.before.selected.id && record.before.replacement.id, 'Missing independent SQLite readback');
  assert.deepEqual(record.after.replacement,record.before.replacement,'Another workspace was modified');
  function rejected() {
    assert(record.failure && record.value===null, 'Failure was converted to a result');
    if(!record.scenario.startsWith('generation-')) {
      assert(record.reply.error && !Object.hasOwn(record.reply,'value'), 'Old result escaped the desktop authority');
      assert(!JSON.stringify(record.reply).includes('PRIVATE'), 'Old read result escaped the authority');
    }
  }
  function committed() {
    if(last.action==='cancel') {
      assert(!record.before.selected.ended);
      assert.equal(record.after.selected.ended.by,'human');assert.equal(record.after.selected.ended.outcome,'stopped');
    } else {
      assert(['retry','resume'].includes(last.action));assert(!record.after.selected.ended);
      assert.equal(record.after.selected.assignments.length,record.before.selected.assignments.length+1);
      assert.equal(record.after.selected.assignments.at(-2).endedReason,'retried');
    }
    assert.equal(record.mutations,1);
  }
  return record.events.map(event=>{
    let state;
    switch(event) {
      case 'PT01':assert.equal(last.action,'tasks');state='Waiting';break;
      case 'PT02':assert(controls.includes(last.action));state='Waiting';break;
      case 'PT03':rejected();assert.equal(record.views,0);assert.equal(record.mutations,0);assert.deepEqual(record.after,record.before);state='Rejected';break;
      case 'PT04':assert.equal(record.failure,null);assert.deepEqual(record.value.ticket,record.before.selected);assert.deepEqual(record.after,record.before);state='Returned';break;
      case 'PT05':committed();state='Committed';break;
      case 'PT06':rejected();assert.equal(record.peerUnlocked,true);assert.equal(record.mutations,0);assert.deepEqual(record.after,record.before);state='Rejected';break;
      case 'PT07':assert.equal(record.failure,null);assert.equal(record.value.ok,true);assert.equal(record.value.ticket,record.after.selected.id);state='Returned';break;
      case 'PT08':rejected();if(!record.scenario.startsWith('generation-'))assert.equal(record.peerUnlocked,true);assert.deepEqual(record.after,record.before);state='Rejected';break;
      case 'PT09':rejected();if(!record.scenario.startsWith('generation-'))assert.equal(record.peerUnlocked,true);committed();state='Rejected';break;
      case 'PT10':rejected();assert.deepEqual(record.after,record.before);assert.equal(record.after.selected.ended.by,'human');state='Rejected';break;
      default:assert.fail('Unknown event '+event);
    }
    return {event,state};
  });
}
export async function verifyTaskAuthorities(directory) {
  const {machine}=await readDocumentedMachine(new URL('../../../../docs/platform/android/assistant-workspaces.md',import.meta.url),{section:'工作区查询与控制',labels});
  const records=await Promise.all(cases.map(async name=>{
    const value=JSON.parse(await readFile(path.join(directory,name+'.json'),'utf8'));
    assert.equal(value.scenario,name);return value;
  }));
  const traces=records.map(observeTask);machine.verifyCoverage(traces);
  const noExit=structuredClone(records.find(r=>r.scenario==='queued-cancel-revoke'));noExit.peerUnlocked=false;
  assert.throws(()=>observeTask(noExit),'A claimed refusal without timely peer unlock must fail');
  const mutated=structuredClone(records.find(r=>r.scenario==='queued-cancel-scope'));mutated.after.selected.ended={by:'human',outcome:'stopped'};
  assert.throws(()=>observeTask(mutated),'A refused operation that changed SQLite must fail');
  const leaked=structuredClone(records.find(r=>r.scenario==='read-true-library'));leaked.reply={value:{ticket:leaked.before.selected}};
  assert.throws(()=>observeTask(leaked),'A late old-library result must fail');
  assert.throws(()=>machine.verifyCoverage(traces.filter(t=>!t.some(s=>s.event==='PT09'))),'Missing post-commit authority observations must fail');
  return {status:'passed',scenarios:records.length,edges:Object.keys(labels),negativeControls:['peer-lock-held','refused-but-mutated','old-library-result-leak','missing-post-commit-recheck']};
}
if(process.argv[1] && import.meta.url===pathToFileURL(path.resolve(process.argv[1])).href) {
  const [directory,output]=process.argv.slice(2);assert(directory&&output,'Use <actual task trace directory> <output.json>');
  const result=await verifyTaskAuthorities(directory);await writeFile(output,JSON.stringify(result,null,2));console.log(JSON.stringify(result));
}
