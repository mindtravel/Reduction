import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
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
const catalog = JSON.parse(await readFile(
  new URL('../../../../plugin/standard/ui/resources/plugins/tool-catalog.json', import.meta.url), 'utf8'));
const cua = catalog.find(item => item.id === 'mcp-cua');
assert.ok(cua, 'catalog carries the computer-use plugin');
assert.equal(cua.exclusiveGroup, 'computer-use');
assert.equal(Object.hasOwn(cua, 'default'), false, 'installed computer use is not selected by default');
assert.equal(cua.mcpServer.consentScope, 'pid');
assert.ok(cua.usage && cua.usage.trim(), 'plugin carries model-facing usage notes');
for (const word of ['z_index', 'list_windows', 'get_window_state', 'verify_state', '弹窗', '同名窗口', '结构化结果', '真实鼠标', '不直接改文件']) {
  assert.ok(cua.usage.includes(word), 'usage mentions ' + word);
}
assert.deepEqual(cua.mcpServer.launch, {
  type: 'stdio', file: '../Reduction-tools/cua-driver/bin/cua-driver.exe', arguments: ['mcp']
});
const expected = {
  list_windows: ['read', true], get_window_state: ['read', false], zoom: ['read', false],
  verify_state: ['read', false], set_window_frame: ['mutate', true], click: ['mutate', false],
  double_click: ['mutate', false], right_click: ['mutate', false], drag: ['mutate', false],
  type_text: ['mutate', false], press_key: ['mutate', false], hotkey: ['mutate', false],
  set_value: ['mutate', true], scroll: ['mutate', false], move_cursor: ['mutate', true]
};
assert.deepEqual(cua.tools, Object.keys(expected));
assert.deepEqual(cua.mcpServer.methods, Object.keys(expected));
assert.deepEqual(Object.keys(cua.mcp), Object.keys(expected));
const commitTools = new Set(['click', 'double_click', 'right_click', 'drag', 'type_text', 'press_key', 'hotkey', 'set_value']);
for (const [name, [risk, idempotent]] of Object.entries(expected)) {
  const item = cua.mcp[name];
  assert.equal(item.risk, risk, name + ' risk');
  assert.equal(item.idempotent, idempotent, name + ' idempotent');
  assert.equal(item.method, name, name + ' method');
  assert.ok(item.description.trim(), name + ' description');
  assert.equal(item.description.includes('Cua'), false, name + ' description stays short and plugin-neutral');
  const usageWord = name === 'list_windows' ? 'z_index'
    : name === 'zoom' ? '只读'
    : name === 'move_cursor' ? '鼠标指针'
    : name === 'verify_state' ? '动作后'
    : name === 'get_window_state' ? '读回'
    : 'get_window_state';
  assert.ok(item.description.includes(usageWord), name + ' description carries its tool usage');
  for (const phrase of ['pid', 'commits', '成功', '完成']) assert.equal(item.description.includes(phrase), false, name + ' description leaves generic parameters and behavior rules out');
  assert.equal(item.mayCommit === true, commitTools.has(name), name + ' mayCommit');
}
const excluded = ['list_apps','launch_app','kill_app','bring_to_front','invoke_menu','debug_window_info',
  'clipboard_read','clipboard_write','get_screen_size','get_desktop_state','get_cursor_position',
  'set_agent_cursor_enabled','set_agent_cursor_motion','get_agent_cursor_state','set_agent_cursor_theme',
  'set_agent_cursor_badge','check_permissions','health_report','get_config','set_config',
  'get_accessibility_tree','page','get_browser_state','browser_prepare','browser_navigate',
  'browser_motion_policy','browser_click','browser_type','browser_select','browser_dialog',
  'browser_set_input_files','browser_download','browser_pointer','start_recording','stop_recording',
  'get_recording_state','replay_trajectory','install_ffmpeg','start_session','get_session',
  'list_sessions','end_session','get_guide','run_steps','run_script','check_for_update',
  'install_extension','parse_visual_regions'];
assert.equal(excluded.length, 48);
for (const name of excluded) {
  assert.equal(cua.tools.includes(name), false, name + ' must not be offered');
  assert.equal(Object.hasOwn(cua.mcp, name), false, name + ' must not be declared');
  assert.equal(cua.mcpServer.methods.includes(name), false, name + ' must not be reachable');
}
console.log('PASS CU01–CU18 computer-use design covers consent, action loop, confirmations, verification and stop paths; catalog exposes 15 of 63 tools and excludes 48');
