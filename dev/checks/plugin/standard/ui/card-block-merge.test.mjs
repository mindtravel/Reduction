// Exhaustive pure cases for the block three-way merge used by the card editor.
import {test} from 'node:test';
import assert from 'node:assert/strict';
import {mergeCardBlocks} from '../../../../../plugin/standard/cards/ui/card-block-merge.js';

const block = (tag, inner) => ({tag, html: '<' + tag + '>' + inner + '</' + tag + '>'});
const p = text => block('p', text);
const table = cell => ({tag: 'table', html: '<table><tbody><tr><td>' + cell + '</td></tr></tbody></table>'});
const empty = {tag: 'p', html: '<p><br></p>'};
const tags = (result) => result.blocks.map(item => item.html);

test('modify: only theirs merges silently; mine wins when only I changed; both changed conflicts', () => {
  const base = [p('A'), p('B'), p('C')];
  const theirs = [p('A'), p('B2'), p('C')];
  let result = mergeCardBlocks(base, base, theirs);
  assert.equal(result.ok, true);
  assert.deepEqual(tags(result), ['<p>A</p>', '<p>B2</p>', '<p>C</p>']);
  assert.deepEqual(result.conflicts, []);
  assert.equal(result.merged.length, 1);
  assert.equal(result.merged[0].kind, 'modify');
  assert.equal(result.merged[0].beforeHtml, '<p>B</p>');
  assert.equal(result.merged[0].afterHtml, '<p>B2</p>');
  assert.equal(result.merged[0].resultIndex, 1);

  const mine = [p('A'), p('B1'), p('C')];
  result = mergeCardBlocks(base, mine, theirs);
  assert.deepEqual(tags(result), ['<p>A</p>', '<p>B1</p>', '<p>C</p>']);
  assert.equal(result.merged.length, 0);
  assert.equal(result.conflicts.length, 1);
  assert.equal(result.conflicts[0].kind, 'both-modified');
  assert.equal(result.conflicts[0].mineHtml, '<p>B1</p>');
  assert.equal(result.conflicts[0].theirsHtml, '<p>B2</p>');

  result = mergeCardBlocks(base, [p('A1'), p('B'), p('C')], theirs);
  assert.deepEqual(tags(result), ['<p>A1</p>', '<p>B2</p>', '<p>C</p>']);
  assert.equal(result.merged.length, 1);
  assert.equal(result.conflicts.length, 0);

  result = mergeCardBlocks(base, base, [p('A'), p('B'), p('C')]);
  assert.equal(result.merged.length, 0);
  assert.equal(result.conflicts.length, 0);
});

test('add: at first, adjacent, last and both at the same position (mine first)', () => {
  const base = [p('A'), p('B')];
  for (const [theirs, expected] of [
    [[p('X'), p('A'), p('B')], ['<p>X</p>', '<p>A</p>', '<p>B</p>']],
    [[p('A'), p('X'), p('B')], ['<p>A</p>', '<p>X</p>', '<p>B</p>']],
    [[p('A'), p('B'), p('X')], ['<p>A</p>', '<p>B</p>', '<p>X</p>']],
  ]) {
    const result = mergeCardBlocks(base, base, theirs);
    assert.deepEqual(tags(result), expected);
    assert.equal(result.merged.length, 1);
    assert.equal(result.merged[0].kind, 'add');
    assert.equal(result.merged[0].beforeHtml, null);
    assert.equal(result.merged[0].afterHtml, theirs.find(item => item.html.includes('X')).html);
  }
  const mine = [p('A'), p('M'), p('B')];
  let result = mergeCardBlocks(base, mine, [p('A'), p('T'), p('B')]);
  assert.deepEqual(tags(result), ['<p>A</p>', '<p>M</p>', '<p>T</p>', '<p>B</p>']);
  assert.equal(result.merged.length, 1);
  assert.equal(result.merged[0].afterHtml, '<p>T</p>');

  const baseThree = [p('A'), p('B'), p('C')];
  result = mergeCardBlocks(baseThree, [p('A'), p('M'), p('B'), p('C')],
    [p('A'), p('T'), p('B'), p('C')]);
  assert.deepEqual(tags(result), ['<p>A</p>', '<p>M</p>', '<p>T</p>', '<p>B</p>', '<p>C</p>']);

  result = mergeCardBlocks(base, [p('X'), p('A'), p('B')], [p('Y'), p('A'), p('B')]);
  assert.deepEqual(tags(result), ['<p>X</p>', '<p>Y</p>', '<p>A</p>', '<p>B</p>']);
});

test('delete: unchanged side deletes; delete against modify is a conflict on that block', () => {
  const base = [p('A'), p('B'), p('C')];
  let result = mergeCardBlocks(base, base, [p('A'), p('C')]);
  assert.deepEqual(tags(result), ['<p>A</p>', '<p>C</p>']);
  assert.equal(result.merged.length, 1);
  assert.equal(result.merged[0].kind, 'delete');
  assert.equal(result.merged[0].baseIndex, 1);
  assert.equal(result.merged[0].beforeHtml, '<p>B</p>');

  result = mergeCardBlocks(base, [p('A'), p('C')], base);
  assert.deepEqual(tags(result), ['<p>A</p>', '<p>C</p>']);
  assert.equal(result.merged.length, 0);
  assert.equal(result.conflicts.length, 0);

  result = mergeCardBlocks(base, [p('A'), p('B1'), p('C')], [p('A'), p('C')]);
  assert.deepEqual(tags(result), ['<p>A</p>', '<p>B1</p>', '<p>C</p>']);
  assert.equal(result.conflicts.length, 1);
  assert.equal(result.conflicts[0].kind, 'deleted-by-theirs');
  assert.equal(result.conflicts[0].mineHtml, '<p>B1</p>');
  assert.equal(result.conflicts[0].theirsHtml, null);

  result = mergeCardBlocks(base, [p('A'), p('C')], [p('A'), p('B2'), p('C')]);
  assert.deepEqual(tags(result), ['<p>A</p>', '<p>C</p>']);
  assert.equal(result.conflicts.length, 1);
  assert.equal(result.conflicts[0].kind, 'deleted-by-mine');
  assert.equal(result.conflicts[0].mineHtml, null);
  assert.equal(result.conflicts[0].theirsHtml, '<p>B2</p>');
  assert.equal(result.conflicts[0].afterBaseId, 0);
  assert.equal(result.conflicts[0].beforeBaseId, 2);

  // First and last block deletion.
  result = mergeCardBlocks(base, base, [p('B'), p('C')]);
  assert.deepEqual(tags(result), ['<p>B</p>', '<p>C</p>']);
  result = mergeCardBlocks(base, base, [p('A'), p('B')]);
  assert.deepEqual(tags(result), ['<p>A</p>', '<p>B</p>']);
});

test('move: theirs moves while I did not; mine moves survive; same block move/modify conflicts', () => {
  const base = [p('A'), p('B'), p('C'), p('D')];
  let result = mergeCardBlocks(base, base, [p('B'), p('C'), p('D'), p('A')]);
  assert.deepEqual(tags(result), ['<p>B</p>', '<p>C</p>', '<p>D</p>', '<p>A</p>']);
  assert.equal(result.merged.length, 1);
  assert.equal(result.merged[0].kind, 'move');
  assert.equal(result.merged[0].baseIndex, 0);
  assert.equal(result.merged[0].resultIndex, 3);

  result = mergeCardBlocks(base, base, [p('D'), p('A'), p('B'), p('C')]);
  assert.deepEqual(tags(result), ['<p>D</p>', '<p>A</p>', '<p>B</p>', '<p>C</p>']);
  assert.equal(result.merged[0].baseIndex, 3);
  assert.equal(result.merged[0].resultIndex, 0);

  // Adjacent swap: one block is moved, the order still matches theirs.
  result = mergeCardBlocks([p('A'), p('B')], [p('A'), p('B')], [p('B'), p('A')]);
  assert.deepEqual(tags(result), ['<p>B</p>', '<p>A</p>']);
  assert.equal(result.merged.length, 1);

  // My move survives while theirs unchanged.
  result = mergeCardBlocks(base, [p('B'), p('C'), p('D'), p('A')], base);
  assert.deepEqual(tags(result), ['<p>B</p>', '<p>C</p>', '<p>D</p>', '<p>A</p>']);
  assert.equal(result.merged.length, 0);

  // Different blocks move on both sides.
  result = mergeCardBlocks(base, [p('B'), p('A'), p('C'), p('D')],
    [p('A'), p('B'), p('D'), p('C')]);
  assert.deepEqual(tags(result), ['<p>B</p>', '<p>A</p>', '<p>D</p>', '<p>C</p>']);

  // Same block moved by me and modified by theirs conflicts.
  const mineMoved = [p('B'), p('C'), p('D'), p('A')];
  const theirsModified = [p('A2'), p('B'), p('C'), p('D')];
  result = mergeCardBlocks(base, mineMoved, theirsModified);
  assert.equal(result.conflicts.length, 1);
  assert.equal(result.conflicts[0].kind, 'both-modified');
  assert.equal(result.conflicts[0].mineHtml, '<p>A</p>');
  assert.equal(result.conflicts[0].theirsHtml, '<p>A2</p>');
  assert.deepEqual(tags(result), ['<p>B</p>', '<p>C</p>', '<p>D</p>', '<p>A</p>']);

  // Same block moved to different places by both sides conflicts.
  result = mergeCardBlocks(base, [p('B'), p('C'), p('D'), p('A')],
    [p('B'), p('C'), p('A'), p('D')]);
  assert.equal(result.conflicts.length, 1);
  assert.equal(result.conflicts[0].kind, 'both-modified');
});

test('tables, empty paragraphs, aside/figure blocks and paragraph split', () => {
  const base = [p('A'), table('old'), empty, block('aside', 'note')];
  const mine = [p('A'), table('old'), empty, block('aside', 'note')];
  const theirs = [p('A'), table('new'), empty, block('aside', 'note')];
  let result = mergeCardBlocks(base, mine, theirs);
  assert.equal(result.blocks[1].html.includes('<td>new</td>'), true);
  assert.equal(result.merged.length, 1);
  assert.equal(result.merged[0].kind, 'modify');

  // Editing an empty paragraph keeps it editable and distinct from adding another.
  result = mergeCardBlocks(base, base, [p('A'), table('old'), block('p', '写'), block('aside', 'note')]);
  assert.equal(result.merged.length, 1);
  assert.equal(result.merged[0].kind, 'modify');
  assert.equal(result.blocks[2].html, '<p>写</p>');

  result = mergeCardBlocks(base, base, [p('A'), table('old'), empty, block('aside', 'note'), p('尾')]);
  assert.equal(result.merged.at(-1).kind, 'add');

  // Enter splits one paragraph into two blocks on my screen while theirs changes another block.
  const splitBase = [p('前半后半'), p('另一段')];
  const splitMine = [p('前半'), p('后半'), p('另一段')];
  const splitTheirs = [p('前半后半'), p('另一段改')];
  result = mergeCardBlocks(splitBase, splitMine, splitTheirs);
  assert.deepEqual(tags(result), ['<p>前半</p>', '<p>后半</p>', '<p>另一段改</p>']);
  assert.equal(result.merged.length, 1);
  assert.equal(result.merged[0].afterHtml, '<p>另一段改</p>');

  // Split while theirs changes the same original paragraph conflicts on that block.
  result = mergeCardBlocks([p('前半后半')], [p('前半'), p('后半')], [p('助手改过')]);
  assert.equal(result.conflicts.length, 1);
  assert.equal(result.conflicts[0].kind, 'both-modified');
});

test('whole-card rewrite falls back instead of guessing', () => {
  const base = [p('A'), p('B'), p('C')];
  const result = mergeCardBlocks(base, base, [p('X'), p('Y'), p('Z')]);
  assert.equal(result.ok, false);
  assert.equal(result.reason, 'whole-rewrite');
  assert.equal(mergeCardBlocks([p('A'), p('B')], [p('A'), p('B')], [p('A'), p('B2')]).ok, true);
  assert.equal(mergeCardBlocks([p('A'), p('B')], [p('A'), p('B')], []).ok, true);
});

test('block references stay attached to the surviving mine blocks for DOM updates', () => {
  const base = [p('A'), p('B'), p('C')];
  const mine = base.map((item, index) => ({...item, ref: 'r' + index}));
  const theirs = [p('A'), p('B2'), p('C')];
  const result = mergeCardBlocks(base, mine, theirs);
  assert.deepEqual(result.blocks.map(item => item.ref), ['r0', 'r1', 'r2']);
  assert.equal(result.merged[0].targetRef ?? result.merged[0].ref, 'r1');
  assert.equal(result.blocks[1].mergedId, result.merged[0].id);
});
