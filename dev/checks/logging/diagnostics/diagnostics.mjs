import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {pathToFileURL} from 'node:url';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const labels = {
  DL01:'建立上下文并记录首事件',
  DL02:'记录关联的阶段与结果',
  DL03:'发现字段、关联、写入或证据缺口',
  DL04:'继续记录并保留缺口',
  DL05:'按固定覆盖范围核验通过',
  DL06:'生成具体缺口报告',
};

// Inputs come from DiagnosticVerifier reading real persisted event and evidence files.
export async function verifyDiagnosticReports(reports, {requireCoverage = true} = {}) {
  const {machine} = await readDocumentedMachine(new URL('../../../../docs/logging/diagnostics/README.md', import.meta.url), {section:'完整性状态机', labels});
  assert(Array.isArray(reports) && reports.length > 0, 'Expected production verification reports');
  const traces = reports.map(report => {
    assert.equal(report.rulesVersion, 2);
    assert.equal(report.observationScope, 'persisted_prefix_verification');
    assert(Number.isInteger(report.eventCount) && report.eventCount > 0);
    assert(Number.isInteger(report.evidenceCount) && report.evidenceCount > 0);
    assert.equal(report.complete, report.status === 'complete');
    assert.equal(report.complete, report.gaps.length === 0);
    const records = report.stateMachineRecords;
    assert(Array.isArray(records) && records.length > 1);
    assert.equal(records.at(-1).event, report.complete ? 'DL05' : 'DL06');
    assert.deepEqual([...new Set(records.map(row => row.event))], report.observedDiagnosticEdges);
    machine.verifyTrace(records);
    return records;
  });
  if (requireCoverage) machine.verifyCoverage(traces);
  // The same verifier must reject a forged successful seal with observed gaps.
  const partial = reports.find(report => !report.complete);
  if (partial) {
    const forged = structuredClone(partial.stateMachineRecords);
    forged[forged.length - 1] = {event:'DL05', state:'Complete'};
    assert.throws(() => machine.verifyTrace(forged), /DL05|event DL05/);
  }
  return {passed:true, reports:reports.length, observedEdges:[...new Set(traces.flat().map(row => row.event))].sort()};
}

export async function verifyPhoneClaims(evidence) {
  assert(Array.isArray(evidence.traces) && evidence.traces.length > 0, 'Expected persisted phone claim observations');
  const {machine} = await readDocumentedMachine(new URL('../../../../docs/logging/diagnostics/README.md', import.meta.url), {
    section:'跨设备', labels:{PX01:'独占写入执行身份后开始',PX02:'本地执行退出后追加回执',
      PX03:'重启后缺回执拒绝同身份重放',PX04:'已有回执拒绝同身份重放'},
  });
  for (const trace of evidence.traces) machine.verifyTrace(trace);
  machine.verifyCoverage(evidence.traces);
  assert.throws(() => machine.verifyTrace([{event:'PX02',state:'ReturnedRequest'}]), /PX02/);
  return {passed:true, observedEdges:[...new Set(evidence.traces.flat().map(row => row.event))].sort()};
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const recovery=process.argv.indexOf('--history-recovery');
  if(recovery>=0){
    const evidence=JSON.parse(await readFile(process.argv[recovery+1],'utf8'));
    assert.equal(evidence.pending.historyRecovery,'pending');assert.equal(evidence.pending.complete,false);
    assert.equal(evidence.newEvents,1);assert.equal(evidence.checked.historyRecovery,'complete');assert.equal(evidence.checked.complete,false);
    assert.deepEqual(evidence.reasons.sort(),['recorder_interrupted','segment_damaged']);
    assert.equal(evidence.originalIntact,true);assert.equal(evidence.closed.initialized,false);assert.equal(evidence.noLateWrites,true);
    const {machine}=await readDocumentedMachine(new URL('../../../../docs/logging/diagnostics/README.md',import.meta.url),{
      section:'组件与保留边界',labels:{DR01:'新事件已落盘',DR02:'异常退出和损坏分段已核对',DR03:'待核查时关闭'}
    });
    machine.verifyCoverage([[{event:'DR01',state:'Pending'},{event:'DR02',state:'Checked'}],[{event:'DR03',state:'Closed'}]]);
    console.log('PASS Android diagnostic recovery DR01–DR03');
  } else {
  const phone = process.argv.indexOf('--phone-claims');
  if (phone >= 0) {
    assert(process.argv[phone + 1], 'Expected the production phone-claims evidence path');
    console.log(JSON.stringify(await verifyPhoneClaims(JSON.parse(await readFile(process.argv[phone + 1], 'utf8')))));
  } else {
  const at = process.argv.indexOf('--reports');
  assert(at >= 0 && process.argv[at + 1], 'Usage: node diagnostics.mjs --reports <production-reports.json>');
  const reports = JSON.parse(await readFile(process.argv[at + 1], 'utf8'));
  console.log(JSON.stringify(await verifyDiagnosticReports(reports)));
  }
  }
}
