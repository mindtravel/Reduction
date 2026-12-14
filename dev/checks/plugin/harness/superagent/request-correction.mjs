import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const evidence = new URL('../../../../../app/desktop-superagent-host/build/request-correction.json', import.meta.url);
const {machine}=await readDocumentedMachine(new URL('../../../../../docs/plugin/harness/request-correction.md',import.meta.url),
  {section:'第二句怎么碰到模型',labels:{
    MJ01:'第一句开始主会话这一轮',
    MJ02:'第一轮未结束时收到第二句',
    MJ03:'下一工具边界模型看到两句',
    MJ04:'模型停止排队未启动的任务',
    MJ05:'模型不理会第二句，原任务照常'
  }});
const rows=JSON.parse(await readFile(evidence,'utf8'));
assert.ok(Array.isArray(rows)&&rows.length===3,'expected stop, rewording and ignore scenarios');
const [stop,rewording,ignore]=rows;
assert.equal(stop.scenario,'stop');
assert.equal(rewording.scenario,'rewording');
assert.equal(ignore.scenario,'ignore');
for(const row of [stop,rewording]){
  assert.equal(row.bothSentences,true,row.scenario+' must show both sentences in one model request');
  assert.equal(row.sourceMessage,'帮我整理卡片',row.scenario+' open_tickets source');
  assert.equal(row.pendingState,'working/queued',row.scenario+' pending state');
  assert.equal(row.ticketStopped,true,row.scenario+' stopped before launch');
  assert.equal(row.workerLaunched,false,row.scenario+' launched no worker');
}
assert.equal(ignore.bothSentences,true,'ignore must show both sentences in one model request');
assert.equal(ignore.sourceMessage,'帮我整理卡片','ignore open_tickets source');
assert.equal(ignore.ticketEnded,false,'ignore keeps the original ticket');
assert.equal(ignore.workerStarted,true,'ignore lets the original worker start');
assert.deepEqual(stop.trace,rewording.trace,'different wording must take the same path');
const traces=rows.map(row=>row.trace);
console.log(machine.verifyCoverage(traces));
