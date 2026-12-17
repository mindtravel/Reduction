import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const {machine} = await readDocumentedMachine(new URL('../../../../docs/platform/ios.md', import.meta.url), {
  section: 'Siri 语音入口',
  labels: {
    SIR1: '读取本机计划', SIR2: '拒绝空消息', SIR3: '按接收日期保存问题',
    SIR4: '保存完整答复并返回语音摘要', SIR5: '取消正在进行的请求', SIR6: '拒绝并发请求',
    SIR7: '从系统口令进入后台追问', SIR8: '接收下一句话并返回答复', SIR9: '按打开口令进入应用'
  }
});
const traces = [];
for (const file of process.argv.slice(2)) {
  const log = await readFile(file, 'utf8');
  for (const [, path] of log.matchAll(/REDUCTION_SIRI_TRACE ((?:SIR\d+ \w+)(?: SIR\d+ \w+)*)/g)) {
    traces.push(Array.from(path.matchAll(/(SIR\d+) (\w+)/g), ([, event, state]) => ({event, state})));
  }
}
console.log(machine.verifyCoverage(traces));
