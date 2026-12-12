import assert from 'node:assert/strict';
import test from 'node:test';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';
import {
  CARD_PAGE_EVENTS,
  CARD_PAGE_TRANSITIONS,
  createCardPageMode,
} from '../../../../../plugin/standard/cards/ui/card-page-mode.js';

const labels = {
  PM01: '点开目录里的卡片',
  PM02: '在卡片里再打开一张卡片',
  PM03: '在编辑中用路径打开另一张卡片',
  PM04: '从原件或路径回到卡片',
  PM05: '点开目录里的原件',
  PM06: '阅读时打开任务里的原作',
  PM07: '编辑时打开任务里的原作',
  PM08: '换一个原件',
  PM09: '从目录新建卡片或恢复新草稿',
  PM10: '恢复卡片后又恢复新草稿',
  PM11: '点卡片正文进入编辑',
  PM12: '新卡片第一次保存',
  PM13: '返回目录或删除卡片',
  PM14: '编辑后返回目录或删除卡片',
  PM15: '新建后返回目录',
  PM16: '从原件返回目录',
};

const ALIAS = {closed: 'Closed', read: 'Reading', edit: 'Editing', new: 'Fresh', source: 'Source'};
const eventById = new Map(CARD_PAGE_TRANSITIONS.map(edge => [edge.id, edge.event]));

const diagram = await readDocumentedMachine(
  new URL('../../../../../docs/plugin/standard/cards/card-page-mode.md', import.meta.url),
  {section: '卡片页模式状态', labels},
);

const byId = edges => edges.map(({id, from, to}) => ({id, from, to})).sort((a, b) => a.id.localeCompare(b.id));

function drive(events) {
  const mode = createCardPageMode();
  return events.map(id => ({event: id, state: ALIAS[mode.transition(eventById.get(id))]}));
}

test('the pure module has exactly the documented edges', () => {
  const documented = diagram.machine.coverage().witnesses;
  assert.deepEqual(
    byId(CARD_PAGE_TRANSITIONS.map(edge => ({...edge, from: ALIAS[edge.from], to: ALIAS[edge.to]}))),
    byId(documented),
  );
});

test('every documented edge is walked from the initial state', () => {
  const plan = diagram.machine.coverage();
  const traces = plan.witnesses.map(witness => {
    const trace = drive(witness.events);
    diagram.machine.verifyTrace(trace);
    return trace;
  });
  const covered = diagram.machine.verifyCoverage(traces).sort();
  assert.deepEqual(covered, CARD_PAGE_TRANSITIONS.map(edge => edge.id).sort());
});

test('the module rejects an event it has no edge for', () => {
  const mode = createCardPageMode();
  assert.throws(() => mode.transition(CARD_PAGE_EVENTS.startEdit), /No card page mode transition/);
  diagram.machine.verifyTrace([{event: 'PM12', state: 'Closed', rejected: true}]);
  assert.equal(mode.state, 'closed');
});

test('a wrong observation is located at the documented edge', () => {
  const witness = diagram.machine.coverage().witnesses.find(edge => edge.id === 'PM11');
  const trace = drive(witness.events);
  trace.at(-1).state = 'Closed';
  assert.throws(() => diagram.machine.verifyTrace(trace), /card-page-mode\.md:\d+ \[PM11\]/);
});
