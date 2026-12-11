// Size plain text columns from typical cells. A single long paragraph should not
// squeeze every other column, and short identifiers should occupy less space.
function balanceColumns(table, scrollable) {
  const first = table.rows[0]?.cells;
  if (!first || first.length < 2 || table.hasAttribute('width') || table.style.width ||
      table.querySelector('colgroup, [width], [rowspan], [colspan], table, pre, svg, math, img, audio, video, input, select, textarea, button')) return;
  const totals = Array(first.length).fill(0);
  for (const row of table.rows) {
    if (row.cells.length !== first.length) return;
    for (const cell of row.cells) {
      if (cell.style.width) return;
      totals[cell.cellIndex] += Math.min(12, Math.sqrt(cell.textContent.trim().length));
    }
  }
  const weights = totals.map(sum => Math.max(2, sum / table.rows.length));
  const total = weights.reduce((sum, weight) => sum + weight, 0);
  table.style.tableLayout = 'fixed';
  if (scrollable) table.style.setProperty('--table-reading-width', (total * 1.3).toFixed(1) + 'em');
  for (const cell of first) cell.style.width = (100 * weights[cell.cellIndex] / total).toFixed(2) + '%';
}

export function layoutTextTables(root, scrollable = true) {
  for (const table of root.querySelectorAll('table:not([data-chart])')) {
    balanceColumns(table, scrollable);
    if (!scrollable || table.parentElement.closest('table')) continue;
    let viewport = table.parentElement;
    if (!viewport.matches('.card-copy-wrap, .text-table-scroll')) {
      viewport = table.ownerDocument.createElement('div');
      table.before(viewport);
      viewport.append(table);
    }
    viewport.classList.add('text-table-scroll');
  }
}
