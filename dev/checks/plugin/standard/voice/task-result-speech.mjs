import assert from 'node:assert/strict';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const {machine} = await readDocumentedMachine(
  new URL('../../../../../docs/plugin/harness/agent-company/superagent-conversation-delivery.md', import.meta.url),
  {
    section: '任务结果播报时机',
    labels: {
      CX08: '结果到达时正忙，记为待播',
      CX09: '空闲后补播一次',
      CX10: '待播期间取消任务或清空历史，不播',
      CX11: '后续结果按到达顺序并入待播',
      CX12: '开始播报、录音或空闲结果立即播出',
      CX13: '播报或录音结束，没有待播',
    },
  }
);
const traces = JSON.parse(process.argv[2]);
machine.verifyCoverage(traces);
assert.throws(
  () => machine.verifyCoverage(traces.filter(trace => !trace.some(step => step.event === 'CX10'))),
  /CX10/
);
const wrongState = structuredClone(traces);
const pending = wrongState.flat().find(step => step.event === 'CX08');
pending.state = 'Idle';
assert.throws(() => machine.verifyCoverage(wrongState), /CX08/);
console.log('PASS task result speech CX08-CX13');
