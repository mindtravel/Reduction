import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const evidence = process.argv[2];
if (!evidence) throw new Error('Usage: node data-cleanup.mjs <evidence.json>');
const labels = {
  DC01: '第一次清理完成，只移入待删除项，不删除任何内容',
  DC02: '第一次清理没有可移入项，也写初始化状态和回执',
  DC03: '第一次清理中途被杀死，重启后仍未初始化并继续未完成项',
  DC04: '后续清理移入新到期项并删除超过 30 天的待删除批次',
  DC05: '后续清理没有到期项，仍写一条回执并更新上次清理时间',
  DC06: '后续清理中途被杀死，重启后跳过已完成项并继续剩余项',
  DC07: '根外路径、符号链接、使用中文件或未登记文件被跳过，原样保留',
  DC08: '点「现在清理」与启动后后台清理走同一条清理通路',
  DC09: '个人库不健康（缺失、0 字节或正在恢复）时不执行任何清理，也不写状态或回执',
  DC10: '系统时钟前跳时，待删除批次按自己的移入回执和后续成功清理天数判断，不整批删除',
};
const {machine} = await readDocumentedMachine(new URL('../../../../docs/data/storage/data-directory.md', import.meta.url), {
  section: '清理状态机', labels,
});
const traces = JSON.parse(await readFile(evidence, 'utf8'));
assert(Array.isArray(traces) && traces.length >= 10, 'Missing cleanup state traces');
for (const trace of traces) machine.verifyTrace(trace);
const covered = machine.verifyCoverage(traces);
assert.deepEqual([...covered].sort(), Object.keys(labels).sort(), 'Covered cleanup transitions');
assert.throws(() => machine.verifyTrace([{event: 'DC01', state: 'Fresh'}]), /expected Ready.*observed "Fresh"/);
console.log(`PASS data cleanup: ${traces.length} traces cover ${covered.length} documented transitions; wrong-state control refused`);
