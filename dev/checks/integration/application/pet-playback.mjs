import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const {machine} = await readDocumentedMachine(new URL('../../../../docs/platform/windows/pet-reply.md', import.meta.url), {
  section: '主题来源与消息',
  labels: {
    PA01:'播放器实际开始', PA02:'播放器完成', PA03:'停止或重置',
    PA04:'播放失败', PA05:'忽略旧播放回调'
  }
});
machine.verifyCoverage([JSON.parse(process.argv[2])]);
