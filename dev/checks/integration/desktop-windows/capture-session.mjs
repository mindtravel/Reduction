import assert from 'node:assert/strict';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const {machine} = await readDocumentedMachine(new URL('../../../../docs/app/desktop.md', import.meta.url), {
  section: '录音的所有权与期限',
  labels: {
    CAP01: 'Begin 登记意图并立即回执',
    CAP02: 'OutputStopped 播放进程确认退出',
    CAP03: 'OutputForced 让路超时后强制结束并确认退出',
    CAP04: 'SpeakerBusy 强制结束失败并显示原因',
    CAP05: '5 秒预留到期',
    CAP06: 'InputOpened 麦克风就绪',
    CAP07: '预留到期或打开失败',
    CAP08: '提交或取消并确认释放',
    CAP09: 'owner 租约过期',
    CAP10: '释放失败保留占用与错误',
    CAP11: '打开阶段释放失败保留占用与错误',
    CAP12: '兜底时限后强制收回并确认退出',
    CAP13: '强制收回未确认，明确报错并可再次尝试',
    CAP14: 'PrepareSend 带最终用途在 Chat 与 Dictation 间切换',
  },
});
const traces = JSON.parse(process.argv[2]);
machine.verifyCoverage(traces);
const broken = structuredClone(traces);
broken.flat().find(step => step.event === 'CAP04').state = 'Opening';
assert.throws(() => machine.verifyCoverage(broken), /CAP04/);
console.log('PASS capture yield CAP01-CAP14');
