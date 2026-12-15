import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const document = new URL('../../../../docs/platform/windows/pet-reply.md', import.meta.url);
const labels = {
  DS01: '普通或摘要回复开始', DS02: '开始或定稿语音', DS03: '收到当前版本有效高度',
  DS04: '网页失败、超时或编辑原文', DS05: '新回复重开', DS06: '下一段语音',
  DS07: '关闭或定时收起', DS08: '保底后用户按键收起', DS09: '新回复重开',
  DS10: '下一段语音', DS11: '关闭或定时收起', DS12: '保底后用户按键收起',
  DS13: '新回复重开', DS14: '下一段语音', DS15: '关闭或定时收起',
  DS16: '保底后用户按键收起', DS17: '新回复开始', DS18: '下一段语音定稿',
  DS19: '关闭或定时收起',
};
const {machine} = await readDocumentedMachine(document, {section: '实现与验收', labels});
const log = await readFile(process.argv[2], 'utf8');
const trace = Array.from(log.matchAll(/^DISPLAY (DS\d+) (\w+)$/gm), ([, event, state]) => ({event, state}));
if (!trace.length) throw new Error('No DISPLAY transition records in ' + process.argv[2]);
machine.verifyTrace(trace);
machine.verifyCoverage([trace]);
console.log('PASS Windows reply display DS01–DS19');
