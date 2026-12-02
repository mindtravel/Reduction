import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import path from 'node:path';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const directory = process.argv[2];
assert.ok(directory, 'Expected real ModelSettingsSyncTest evidence directory');
const ids = {
  SM01: '发送已配对的加密配置', SM02: '接收并原子提交', SM03: '断线或回执丢失',
  SM04: '沿用已提交基线重试', SM05: '合并不同角色', SM06: '同角色冲突保留完整候选',
  SM07: '撤销配对或密文失败', SM08: '重复交换不重复写入', SM09: '本机保存新角色配置',
  SM10: '同密钥重新绑定', SM11: '拒绝不同密钥绑定', SM12: '用户解决完整角色冲突', SM13: '拒绝过期冲突选择',
};
const {machine} = await readDocumentedMachine(new URL('../../../../../docs/data/sync/model-settings.md', import.meta.url),
  {section: '同步状态', labels: ids});
const names = (await fs.readdir(directory)).filter(n => n.endsWith('.json')).sort();
const traces = await Promise.all(names.map(async name => JSON.parse(await fs.readFile(path.join(directory, name), 'utf8'))));
assert.ok(traces.length >= 6, 'Missing real storage/sync traces');
machine.verifyCoverage(traces);
const corrupt = structuredClone(traces[0]);
corrupt[0].state = 'Synced';
assert.throws(() => machine.verifyTrace(corrupt));
console.log('PASS SM01–SM13 real encrypted dual-library traces and wrong-state negative control');
