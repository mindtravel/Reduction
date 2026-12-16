// Three-way merge of card body blocks. Pure: it takes block tables and never touches a DOM.
// A block table is an array of {tag, html}; callers may attach an opaque ref to their own blocks.
const blockKey = block => (block?.tag ?? '') + '\u0000' + (block?.html ?? '');
const sameBlock = (a, b) => Boolean(a && b && a.tag === b.tag && a.html === b.html);

function similarity(a, b) {
  const text = value => String(value ?? '').replace(/<[^>]*>/g, ' ').replace(/\s+/g, ' ').trim().toLowerCase();
  const left = text(a), right = text(b);
  if (!left || !right) return 0;
  if (left === right) return 1;
  const grams = value => {
    const set = new Map();
    for (let i = 0; i < value.length - 1; i++) {
      const key = value.slice(i, i + 2);
      set.set(key, (set.get(key) ?? 0) + 1);
    }
    return set;
  };
  const aGrams = grams(left), bGrams = grams(right);
  let common = 0, total = 0;
  for (const [key, count] of aGrams) { total += count; common += Math.min(count, bGrams.get(key) ?? 0); }
  for (const count of bGrams.values()) total += count;
  return total ? (2 * common) / total : 0;
}

function lcsPairs(base, side) {
  const n = base.length, m = side.length;
  const dp = Array.from({length: n + 1}, () => new Uint16Array(m + 1));
  for (let i = n - 1; i >= 0; i--) {
    for (let j = m - 1; j >= 0; j--) {
      dp[i][j] = sameBlock(base[i], side[j])
        ? dp[i + 1][j + 1] + 1
        : Math.max(dp[i + 1][j], dp[i][j + 1]);
    }
  }
  const pairs = [];
  let i = 0, j = 0;
  while (i < n && j < m) {
    if (sameBlock(base[i], side[j])) { pairs.push([i, j]); i++; j++; }
    else if (dp[i][j + 1] >= dp[i + 1][j]) j++;
    else i++;
  }
  return pairs;
}

function pairGap(baseGap, sideGap, baseIndex, sideIndex) {
  const n = baseGap.length, m = sideGap.length;
  if (!n || !m) return [];
  if (n === m) return baseGap.map((_, k) => [baseIndex[k], sideIndex[k]]);
  const score = (a, b) => {
    const sim = similarity(a.html, b.html);
    if (a.tag === b.tag) return 2 + sim;
    return sim >= 0.5 ? 1 + sim : 0;
  };
  const dp = Array.from({length: n + 1}, () => new Float64Array(m + 1));
  for (let i = n - 1; i >= 0; i--) {
    for (let j = m - 1; j >= 0; j--) {
      const pair = score(baseGap[i], sideGap[j]);
      const take = pair ? dp[i + 1][j + 1] + pair : -1;
      const skipBase = dp[i + 1][j], skipSide = dp[i][j + 1];
      dp[i][j] = Math.max(take, skipBase, skipSide);
    }
  }
  const pairs = [];
  let i = 0, j = 0;
  while (i < n && j < m) {
    const pair = score(baseGap[i], sideGap[j]);
    const take = pair ? dp[i + 1][j + 1] + pair : -1;
    if (pair && take >= dp[i + 1][j] && take >= dp[i][j + 1]) {
      pairs.push([baseIndex[i], sideIndex[j]]); i++; j++;
    } else if (dp[i + 1][j] >= dp[i][j + 1]) i++;
    else j++;
  }
  return pairs;
}

function align(base, side) {
  const sideToBase = Array(side.length).fill(null);
  const baseToSide = Array(base.length).fill(null);
  const moved = new Set();
  const lcs = lcsPairs(base, side);
  const matchedBase = new Set(), matchedSide = new Set();
  for (const [b, s] of lcs) {
    sideToBase[s] = b; baseToSide[b] = s; matchedBase.add(b); matchedSide.add(s);
  }
  // Unique exact blocks that left their old place are moves.
  const rightCount = new Map(), leftCount = new Map();
  for (let s = 0; s < side.length; s++) if (!matchedSide.has(s)) {
    const key = blockKey(side[s]); rightCount.set(key, (rightCount.get(key) ?? 0) + 1);
  }
  for (let b = 0; b < base.length; b++) if (!matchedBase.has(b)) {
    const key = blockKey(base[b]); leftCount.set(key, (leftCount.get(key) ?? 0) + 1);
  }
  const movedPairs = [];
  for (let s = 0; s < side.length; s++) if (!matchedSide.has(s)) {
    const key = blockKey(side[s]);
    if (rightCount.get(key) !== 1 || leftCount.get(key) !== 1) continue;
    const b = base.findIndex((block, index) => !matchedBase.has(index) && blockKey(block) === key);
    if (b < 0) continue;
    sideToBase[s] = b; baseToSide[b] = s; matchedBase.add(b); matchedSide.add(s); moved.add(b);
    movedPairs.push([b, s]);
  }
  // Pair edits between the in-order anchors; anything left is an addition or deletion.
  const anchors = [[-1, -1], ...lcs, [base.length, side.length]];
  for (let a = 0; a < anchors.length - 1; a++) {
    const [b0, s0] = anchors[a], [b1, s1] = anchors[a + 1];
    const baseGap = [], sideGap = [], baseIndex = [], sideIndex = [];
    for (let b = b0 + 1; b < b1; b++) if (!matchedBase.has(b)) { baseGap.push(base[b]); baseIndex.push(b); }
    for (let s = s0 + 1; s < s1; s++) if (!matchedSide.has(s)) { sideGap.push(side[s]); sideIndex.push(s); }
    for (const [b, s] of pairGap(baseGap, sideGap, baseIndex, sideIndex)) {
      sideToBase[s] = b; baseToSide[b] = s; matchedBase.add(b); matchedSide.add(s);
    }
  }
  return {sideToBase, baseToSide, moved, lcs};
}

function sideInfo(base, side) {
  const alignment = align(base, side);
  const tokens = side.map((block, index) => {
    const baseId = alignment.sideToBase[index];
    const matched = baseId != null;
    const moved = matched && alignment.moved.has(baseId);
    const changed = !matched || !sameBlock(base[baseId], block) || moved;
    return {baseId, idx: index, block, matched, moved, changed};
  });
  const byBase = new Map();
  for (const token of tokens) if (token.matched) byBase.set(token.baseId, token);
  return {alignment, tokens, byBase};
}

/**
 * baseBlocks, mineBlocks, theirsBlocks: ordered block tables.
 * Returns {ok, reason?, blocks, merged, conflicts}. ok=false means block identity is unusable
 * and the caller must fall back to the whole-card conflict path.
 */
export function mergeCardBlocks(baseBlocks, mineBlocks, theirsBlocks) {
  const base = [...baseBlocks], mine = [...mineBlocks], theirs = [...theirsBlocks];
  const m = sideInfo(base, mine), t = sideInfo(base, theirs);
  const theirsKeys = new Set(theirs.map(blockKey));
  const exactTheirs = base.some(block => theirsKeys.has(blockKey(block)));
  if (base.length > 1 && theirs.length > 0 && !exactTheirs) {
    return {ok: false, reason: 'whole-rewrite', blocks: [], merged: [], conflicts: []};
  }
  const items = new Map(); // key -> item {key, baseId, block, ref, merged, conflictId}
  const merged = [], conflicts = [];
  const itemsByBase = new Map();
  let nextId = 0;
  const addMerged = entry => { entry.id = 'm' + (nextId++); merged.push(entry); return entry; };

  for (let b = 0; b < base.length; b++) {
    const baseBlock = base[b];
    const mineTok = m.byBase.get(b), theirsTok = t.byBase.get(b);
    const mPresent = Boolean(mineTok), tPresent = Boolean(theirsTok);
    const mChanged = Boolean(mineTok?.changed), tChanged = Boolean(theirsTok?.changed);
    const key = 'b:' + b;
    if (mPresent && tPresent) {
      const identicalChange = sameBlock(mineTok.block, theirsTok.block) &&
        mineTok.moved === theirsTok.moved &&
        (!mineTok.moved || mineTok.idx === theirsTok.idx);
      if (mChanged && tChanged && !identicalChange) {
        const conflict = {
          id: 'c' + (nextId++), kind: 'both-modified', baseIndex: b,
          baseHtml: baseBlock.html, mineHtml: mineTok.block.html, theirsHtml: theirsTok.block.html,
          mineTag: mineTok.block.tag, theirsTag: theirsTok.block.tag,
          minePresent: true, theirsPresent: true,
          baseBlock, mineBlock: mineTok.block, theirsBlock: theirsTok.block,
        };
        conflicts.push(conflict);
        const item = {key, baseId: b, block: {...mineTok.block, ref: mineTok.block.ref},
          ref: mineTok.block.ref, conflictId: conflict.id};
        items.set(key, item); itemsByBase.set(b, item);
      } else if (mChanged) {
        const item = {key, baseId: b, block: {...mineTok.block, ref: mineTok.block.ref},
          ref: mineTok.block.ref};
        items.set(key, item); itemsByBase.set(b, item);
      } else if (tChanged) {
        const kind = theirsTok.moved && !sameBlock(baseBlock, theirsTok.block) ? 'modify-move'
          : theirsTok.moved ? 'move' : 'modify';
        const entry = addMerged({kind, baseIndex: b, beforeHtml: mineTok.block.html,
          afterHtml: theirsTok.block.html, beforeTag: mineTok.block.tag, afterTag: theirsTok.block.tag,
          baseBlock, mineBlock: mineTok.block, theirsBlock: theirsTok.block});
        const item = {key, baseId: b, block: {...theirsTok.block, ref: undefined},
          ref: mineTok.block.ref, source: 'theirs', mergedId: entry.id, orderByTheirs: theirsTok.moved};
        items.set(key, item); itemsByBase.set(b, item);
        entry.item = item;
      } else {
        const item = {key, baseId: b, block: {...mineTok.block, ref: mineTok.block.ref},
          ref: mineTok.block.ref};
        items.set(key, item); itemsByBase.set(b, item);
      }
    } else if (mPresent && !tPresent) {
      if (mChanged) {
        const conflict = {
          id: 'c' + (nextId++), kind: 'deleted-by-theirs', baseIndex: b,
          baseHtml: baseBlock.html, mineHtml: mineTok.block.html, theirsHtml: null,
          mineTag: mineTok.block.tag, theirsTag: null,
          minePresent: true, theirsPresent: false,
          baseBlock, mineBlock: mineTok.block, theirsBlock: null,
        };
        conflicts.push(conflict);
        const item = {key, baseId: b, block: {...mineTok.block, ref: mineTok.block.ref},
          ref: mineTok.block.ref, conflictId: conflict.id};
        items.set(key, item); itemsByBase.set(b, item);
      } else {
        const entry = addMerged({kind: 'delete', baseIndex: b, beforeHtml: mineTok.block.html,
          afterHtml: null, beforeTag: mineTok.block.tag, afterTag: null,
          baseBlock, mineBlock: mineTok.block, theirsBlock: null});
        entry.side = 'mine-present';
        entry.removedBlock = mineTok.block;
        entry.ref = mineTok.block.ref ?? null;
      }
    } else if (!mPresent && tPresent) {
      if (tChanged) {
        const conflict = {
          id: 'c' + (nextId++), kind: 'deleted-by-mine', baseIndex: b,
          baseHtml: baseBlock.html, mineHtml: null, theirsHtml: theirsTok.block.html,
          mineTag: null, theirsTag: theirsTok.block.tag,
          minePresent: false, theirsPresent: true,
          baseBlock, mineBlock: null, theirsBlock: theirsTok.block,
        };
        conflicts.push(conflict);
      }
    }
  }

  // New blocks are kept in their own side's order; mine and theirs both kept when both add.
  for (const token of m.tokens) if (!token.matched) {
    const key = 'm:' + token.idx;
    const item = {key, baseId: null, block: {...token.block, ref: token.block.ref},
      ref: token.block.ref, mineNew: true};
    items.set(key, item);
  }
  for (const token of t.tokens) if (!token.matched) {
    const key = 't:' + token.idx;
    const entry = addMerged({kind: 'add', baseIndex: null, beforeHtml: null,
      afterHtml: token.block.html, beforeTag: null, afterTag: token.block.tag,
      baseBlock: null, mineBlock: null, theirsBlock: token.block});
    const item = {key, baseId: null, block: {...token.block, ref: undefined},
      ref: null, source: 'theirs', mergedId: entry.id, orderByTheirs: true, theirsNew: true};
    items.set(key, item); entry.item = item;
  }

  const mineOrder = m.tokens.map(token => token.baseId != null ? 'b:' + token.baseId : 'm:' + token.idx);
  let order = mineOrder.filter(key => items.has(key));
  const orderSet = () => new Set(order);

  // Entries that theirs moved are removed and reinserted in theirs order below.
  for (const item of items.values()) {
    if (item.orderByTheirs && !item.theirsNew) {
      const idx = order.indexOf(item.key);
      if (idx >= 0) order.splice(idx, 1);
    }
  }
  for (const token of t.tokens) {
    const key = token.baseId != null ? 'b:' + token.baseId : 't:' + token.idx;
    const item = items.get(key);
    if (!item || !item.orderByTheirs) continue;
    if (!item.theirsNew) {
      const at = order.indexOf(key);
      if (at >= 0) order.splice(at, 1);
    }
    // Find the nearest previous/next key in theirs order that exists in the result.
    let prevKey = null, nextKey = null;
    for (let i = token.idx - 1; i >= 0; i--) {
      const candidate = t.tokens[i];
      const candidateKey = candidate.baseId != null ? 'b:' + candidate.baseId : 't:' + candidate.idx;
      if (items.has(candidateKey) && order.includes(candidateKey)) { prevKey = candidateKey; break; }
    }
    for (let i = token.idx + 1; i < t.tokens.length; i++) {
      const candidate = t.tokens[i];
      const candidateKey = candidate.baseId != null ? 'b:' + candidate.baseId : 't:' + candidate.idx;
      if (items.has(candidateKey) && order.includes(candidateKey)) { nextKey = candidateKey; break; }
    }
    let at;
    if (prevKey && nextKey && order.indexOf(prevKey) < order.indexOf(nextKey)) {
      at = order.indexOf(nextKey);
    } else if (prevKey) {
      at = order.indexOf(prevKey) + 1;
      // Blocks the user just added at the same gap stay first.
      while (at < order.length && order[at].startsWith('m:')) at++;
    } else if (nextKey) at = order.indexOf(nextKey);
    else at = order.length;
    order.splice(at, 0, key);
  }

  const orderedItems = order.map(key => items.get(key));
  for (const entry of merged) {
    if (entry.item) {
      entry.resultIndex = orderedItems.indexOf(entry.item);
      entry.ref = entry.item.ref ?? null;
    } else entry.resultIndex = -1;
  }
  const baseItemIndex = new Map();
  orderedItems.forEach((item, index) => { if (item.baseId != null) baseItemIndex.set(item.baseId, index); });
  const resolveAnchor = (baseId) => {
    let after = null, before = null;
    for (const [b, index] of baseItemIndex) {
      if (b < baseId && (after == null || b > after.baseId)) after = {baseId: b, index};
      if (b > baseId && (before == null || b < before.baseId)) before = {baseId: b, index};
    }
    return {afterBaseId: after?.baseId ?? null, afterResultIndex: after?.index ?? -1,
      beforeBaseId: before?.baseId ?? null, beforeResultIndex: before?.index ?? -1};
  };
  for (const entry of merged) {
    if (!entry.item) Object.assign(entry, resolveAnchor(entry.baseIndex));
  }
  for (const conflict of conflicts) {
    if (conflict.minePresent) {
      const item = [...items.values()].find(candidate => candidate.conflictId === conflict.id);
      conflict.resultIndex = item ? orderedItems.indexOf(item) : -1;
      conflict.ref = item?.ref ?? null;
    } else {
      Object.assign(conflict, resolveAnchor(conflict.baseIndex));
      conflict.resultIndex = -1;
      conflict.ref = null;
    }
  }
  const blocks = orderedItems.map(item => {
    const block = {...item.block, ref: item.ref ?? null};
    if (item.baseId != null) block.baseIndex = item.baseId;
    if (item.mergedId) block.mergedId = item.mergedId;
    if (item.conflictId) block.conflictId = item.conflictId;
    return block;
  });
  return {ok: true, blocks, merged, conflicts};
}
