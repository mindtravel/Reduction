import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';
const {machine}=await readDocumentedMachine(new URL('../../../../docs/dev/release-migration.md',import.meta.url), {
  section:'迁移状态机', labels:{
    MIG01:'核对原批准与历史字节', MIG02:'缺少可信历史证据', MIG03:'完整清单只读预检',
    MIG04:'未知文件或历史字节漂移', MIG05:'同批准退休旧规则并重载', MIG06:'重载失败并确认回滚',
    MIG07:'原事务只读重试', MIG08:'旧配置摘要漂移', MIG09:'缺少本次原生批准',
  }
});
const rows=JSON.parse(await readFile(process.argv[2],'utf8'));
const traces=rows.map(row=>row.transitions);
const coverage=machine.verifyCoverage(traces);
const normal=traces.find(trace=>trace.some(row=>row.event==='MIG06'));
const forged=structuredClone(normal);forged.find(row=>row.event==='MIG06').state='Exact';
assert.throws(()=>machine.verifyTrace(forged));
assert.throws(()=>machine.verifyCoverage(traces.filter(trace=>!trace.some(row=>row.event==='MIG02'))));
console.log(JSON.stringify({passed:true,coverage,rejectedFalseRollback:true,rejectedMissingEvidence:true}));
