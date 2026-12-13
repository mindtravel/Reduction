import assert from 'node:assert/strict';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const {machine} = await readDocumentedMachine(new URL('../../../../docs/platform/android/pet-voice.md', import.meta.url), {
  section: '长按录音',
  labels: {
    PV01: '长按',
    PV02: '过早松手或启动失败',
    PV03: '收到录音开始',
    PV04: '上滑松手或触摸中断',
    PV05: '松开发送',
    PV06: '发送纯语音或识别失败',
    PV07: '已选择附图且识别成功',
    PV08: '单独截屏',
    PV09: '收到首帧后提交一次',
    PV10: '授权取消、服务启动失败或无有效画面',
    PV11: '忽略其他会话的通知',
    PV12: '忽略迟到的录音开始或旧转写',
    PV13: '忽略旧截屏回调',
    PV14: '录音中断或达到内存上限',
  },
});
const observed = JSON.parse(process.argv[2]);
machine.verifyCoverage([observed]);
assert.throws(() => machine.verifyCoverage([observed.filter(row => row.event !== 'PV13')]), /PV13/);
