import {importSource} from '../../../../support/browser/source-modules.mjs';
import assert from 'node:assert/strict';
import { describe, it } from 'node:test';
import * as source from '../../../../../../plugin/standard/tasks/ui/activity/activity-entries.ts';
const shipped = await importSource('js/features/agents/activity-entries.js');

for (const [name, { activityEntries, detailKey, statusClass }] of [['source', source], ['shipped asset', shipped]]) {
  describe(name, () => {
    it('uses the ledger binding even when two rows share a run number', () => {
      const node = { runNumber: 17, status: '待验收' };
      const plan = { nodes: [node] };
      const standalone = { number: 17, bound: false, finished: true, status: '完成' };
      const entries = activityEntries([plan], [{ ...standalone, bound: true }, standalone]);
      assert.deepEqual(entries.map(entry => entry.kind), ['node', 'run']);
      assert.equal(entries[0].node, node);
      assert.equal(entries[1].run, standalone);
    });

    it('addresses the original, attempt and workflow node independently', () => {
      assert.deepEqual(detailKey({ kind: 'task', number: 17 }), {kind:'task', number:17});
      assert.deepEqual(detailKey({ kind: 'attempt', number: 17 }), {kind:'attempt', number:17});
      assert.deepEqual(detailKey({ kind: 'node', planId: 'main', nodeId: '17' }), {kind:'node',planId:'main',nodeId:'17'});
      for (const bad of [{ kind: 'task', number: '17' }, { kind: 'task', number: 'attempt/17' }, { kind: 'node', planId: '', nodeId: '17' },
        { kind: 'attempt', number: -1 }, { kind: 'other' }]) {
        assert.throws(() => detailKey(bad), TypeError);
      }
    });
    it('sorts by status first and newest timestamp within a status', () => {
      const rows = [
        { number: 1, bound: false, finished: true, status: '完成', updatedAt: 100 },
        { number: 2, bound: false, finished: true, status: '失败', endedAt: 20 },
        { number: 3, bound: false, finished: false, startedAt: 1 },
        { number: 4, bound: false, finished: true, status: '失败', updatedAt: 30 },
      ];
      assert.deepEqual(activityEntries([], rows).map(entry => entry.run.number), [3, 4, 2, 1]);
      assert.deepEqual(rows.map(row => row.number), [1, 2, 3, 4]);
    });

    it('rejects missing or non-boolean ledger flags', () => {
      for (const row of [{ finished: true }, { bound: false }, { bound: 'false', finished: true }]) {
        assert.throws(() => activityEntries([], [{ number: 1, ...row }]), TypeError);
      }
    });

    it('rejects unfamiliar states and recognizes incomplete handoffs', () => {
      assert.throws(() => statusClass('constructor'), TypeError);
      assert.equal(statusClass('待补交接'), 'environment');
    });
  });
}
