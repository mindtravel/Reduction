import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const {machine} = await readDocumentedMachine(
  new URL('../../../../docs/plugin/harness/agent-company/superagent-tools.md', import.meta.url),
  {section: '工具批次准备', labels: {
    TP01: '过滤 submit_reply 后为空，不生成下游工具清单',
    TP02: '剩余调用按原序一次交给下游',
    TP03: '本层授权有效并提交答复',
    TP04: '取消、会话失效或授权变化',
    TP05: '逐项执行并保留工具生命周期'
  }});
const {traces} = JSON.parse(await readFile('app/desktop-superagent-host/build/tool-preparation.json', 'utf8'));
for (const trace of traces) machine.verifyTrace(trace);
machine.verifyCoverage(traces);
const bad = structuredClone(traces);
bad[0][0].state = 'Downstream';
assert.throws(() => machine.verifyTrace(bad[0]));
assert.throws(() => machine.verifyCoverage(traces.filter((_, index) => index !== 2)));
console.log('PASS tool preparation TP01–TP05');
