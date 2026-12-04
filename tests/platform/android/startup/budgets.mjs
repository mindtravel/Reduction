import assert from 'node:assert/strict';

export const scenarios = ['clean', 'history', 'interrupted'];
export const repetitions = 3;
const budgets = {diagnostics:250, ttidMs:6000, settingsClickMs:12000, addedFirstFrameMs:1500, addedInteractionMs:2000};
const median = values => [...values].sort((a,b)=>a-b)[Math.floor(values.length/2)];

export function evaluate(samples) {
  assert.equal(samples.length,scenarios.length*repetitions,'Incomplete cold-start matrix');
  const result={};
  for(const scenario of scenarios) {
    const rows=samples.filter(row=>row.scenario===scenario);
    assert.equal(rows.length,repetitions,'Missing samples for '+scenario);
    const metrics={};
    for(const key of ['diagnostics','ttidMs','settingsClickMs']) {
      const values=rows.map(row=>key==='diagnostics'?row.phases.diagnostics:row[key]);
      assert(values.every(value=>Number.isFinite(value) && value>=0 && (key==='diagnostics'||value>0)),'Invalid '+key);
      metrics[key]={median:median(values),max:Math.max(...values),limit:budgets[key]};
    }
    result[scenario]=metrics;
  }
  const failures=[];
  for(const [scenario,metrics] of Object.entries(result)){
    for(const [key,row] of Object.entries(metrics)){
      if(row.median>row.limit) failures.push(`${scenario} ${key}: ${row.median} > ${row.limit} ms`);
    }
    if(scenario==='clean') continue;
    for(const [key,limit] of [['ttidMs',budgets.addedFirstFrameMs],['settingsClickMs',budgets.addedInteractionMs]]){
      const delta=metrics[key].median-result.clean[key].median;
      metrics[key].addedMs=delta;
      if(delta>limit)failures.push(`${scenario} added ${key}: ${delta} > ${limit} ms`);
    }
  }
  return {result,failures};
}

export function markdown(report) {
  const lines=['| 场景 | 次数 | 首帧中位 ms | 设置响应中位 ms | 同步诊断中位 ms |','| --- | ---: | ---: | ---: | ---: |'];
  for(const [id,row] of Object.entries(report.result??{}))lines.push(
    `| ${id} | ${repetitions} | ${row.ttidMs.median} | ${row.settingsClickMs.median} | ${row.diagnostics.median} |`);
  return lines.concat('',report.failures?.join('\n')||report.error||report.status).join('\n')+'\n';
}

