import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import path from 'node:path';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

test('host transport observations follow the documented lifecycle',async()=>{
  const directory=process.env.REDUCTION_MODEL_TRANSPORT_EVIDENCE;
  assert(directory,'Set REDUCTION_MODEL_TRANSPORT_EVIDENCE to the ModelTransportContract output');
  const report=JSON.parse(await fs.readFile(path.join(directory,'observed.json'),'utf8'));
  assert.equal(report.status,'passed');assert(report.releasedConnections>=4);assert.equal(report.shellProcessExited,true);
  assert.equal(report.firstModelContentBeforeEnd,true);assert.equal(report.bufferedContentWaitsForEnd,true);
  const documented=await readDocumentedMachine(new URL('../../../../docs/plugin/model/model-harness-boundary.md',import.meta.url),{
    section:'模型传输状态机',labels:{MT01:'启动传输',MT02:'发送前已取消',MT03:'完整成功响应并关闭',MT04:'完整非成功响应并关闭',MT05:'读取失败并关闭',MT06:'传输中取消并关闭'}
  });
  documented.machine.verifyCoverage(report.traces);
});
