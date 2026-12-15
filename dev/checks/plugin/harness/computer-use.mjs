import assert from 'node:assert/strict';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const labels = {
  CU01: '说明要操作的程序和目的',
  CU02: '用户同意这个程序本次操作',
  CU03: '用户不同意、叫停或目标程序不唯一',
  CU04: '只读查看或已获同意的点击、输入、移动窗口',
  CU05: '动作后读回应用状态',
  CU06: '发送、保存、删除或关闭未保存的窗口',
  CU07: '用户同意本次具体内容',
  CU08: '用户拒绝、叫停或内容已变化',
  CU09: '应用状态还没达到完成条件',
  CU10: '读回内容、位置和未保存状态都符合',
  CU11: '无法核对或应用状态与预期不符',
  CU12: '用户叫停或没有可操作的目标',
  CU13: '用户叫停，不再发动作并松开按键鼠标',
  CU14: '焦点被抢',
  CU15: '同名窗口或目标不唯一',
  CU16: '出现弹窗或锁屏',
  CU17: '用户自己动了鼠标或键盘',
  CU18: '目标换到另一个程序，重新说明并征得同意'
};
const {machine, location} = await readDocumentedMachine(
  new URL('../../../../docs/plugin/harness/desktop-session.md', import.meta.url),
  {section: '操作电脑', labels});
const step = (event, state) => ({event, state});
const afterConsent = [step('CU01', 'Consent'), step('CU02', 'Observe')];
const traces = [
  [...afterConsent, step('CU04', 'Observe'), step('CU05', 'Verify'), step('CU10', 'Done')],
  [...afterConsent, step('CU06', 'Confirm'), step('CU07', 'Observe'),
    step('CU05', 'Verify'), step('CU09', 'Observe'), step('CU04', 'Observe'),
    step('CU05', 'Verify'), step('CU10', 'Done')],
  [step('CU01', 'Consent'), step('CU03', 'Stopped')],
  [step('CU12', 'Stopped')],
  [...afterConsent, step('CU13', 'Stopped')],
  [...afterConsent, step('CU14', 'Stopped')],
  [...afterConsent, step('CU15', 'Stopped')],
  [...afterConsent, step('CU16', 'Stopped')],
  [...afterConsent, step('CU17', 'Stopped')],
  [...afterConsent, step('CU06', 'Confirm'), step('CU08', 'Stopped')],
  [...afterConsent, step('CU05', 'Verify'), step('CU11', 'Stopped')],
  [...afterConsent, step('CU18', 'Request'), step('CU01', 'Consent'), step('CU02', 'Observe')]
];
const covered = machine.verifyCoverage(traces);
assert.deepEqual([...covered].sort(), Object.keys(labels).sort());
assert.match(location('CU13'), /desktop-session\.md:\d+ \[CU13\]/);
assert.throws(() => machine.verifyTrace([...afterConsent, step('CU13', 'Done')]),
  error => /CU13/.test(error.message) && /expected Stopped, observed "Done"/.test(error.message));
console.log('PASS CU01–CU18 computer-use design covers consent, action loop, confirmations, verification and stop paths');
