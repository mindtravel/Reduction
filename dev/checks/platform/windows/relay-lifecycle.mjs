import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const labels={RL01:'显式启用',RL02:'监督进程异常退出后恢复',RL03:'子进程异常退出后恢复',RL04:'重复启动保持单实例',
  RL05:'主动停用并确认进程退出',RL06:'安装事务暂停',RL07:'同事务恢复且运行意图仍有效',RL08:'暂停期间停用后完成事务',RL09:'停用状态经过调度仍不启动'};
const {machine,location}=await readDocumentedMachine(new URL('../../../../platform/windows/public-sync/README.md',import.meta.url),
  {section:'Windows 转发服务生命周期',labels});
const report=JSON.parse((await readFile(process.argv[2],'utf8')).replace(/^\uFEFF/,''));
assert.equal(report.status,'passed');
for(const row of report.trace){
  assert.equal(row.supervisors.length,row.state==='Running'?1:0,location(row.event));
  assert.equal(row.listeners.length,row.state==='Running'?1:0,location(row.event));
}
machine.verifyTrace(report.trace);
machine.verifyCoverage([report.trace]);
assert.throws(()=>machine.verifyTrace(report.trace.map(row=>row.event==='RL02'?{...row,state:'Stopped'}:row)),/RL02/);
assert.throws(()=>machine.verifyCoverage([report.trace.filter(row=>row.event!=='RL03')]),/RL03/);
console.log('PASS RL01–RL09 actual process observations and two negative controls');
