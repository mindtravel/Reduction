export const parallelStyle = `
[data-pdf-group] [data-pdf-parallel] { container-type:inline-size; margin:0; }
[data-pdf-group] [data-pdf-pair] { display:grid; grid-template-columns:minmax(0,1fr) minmax(0,1fr); gap:1.5em; margin:.85em 0; align-items:start; }
[data-pdf-group] [data-pdf-pair] > * { margin:0; min-width:0; line-height:1.6; overflow-wrap:anywhere; }
[data-pdf-group] [data-pdf-pair] [lang=en] { color:inherit; opacity:.82; }
[data-pdf-group] [data-pdf-parallel] :is(figure,table) { margin:1em 0; max-width:100%; }
[data-pdf-group] [data-pdf-parallel] img { max-width:100%; height:auto; }
[data-pdf-group] [data-pdf-parallel] aside { font-size:.9em; margin:.35em 0 1em; color:inherit; opacity:.8; }
[data-pdf-group] [data-pdf-parallel] .pdf-note-source { margin-inline-end:.6em; text-decoration:underline; text-underline-offset:.18em; }
[data-pdf-group] .pdf-parallel-menu { display:flex; align-items:baseline; gap:.65em; flex-wrap:wrap; margin:.2em 0 .6em; }
[data-pdf-group] .pdf-parallel-menu strong { margin-inline-end:auto; }
[data-pdf-group] .pdf-parallel-menu button { background:transparent; border:0; padding:2px; color:inherit; font:inherit; cursor:pointer; }
[data-pdf-group] .pdf-parallel-menu button[aria-pressed=true] { text-decoration:underline; text-underline-offset:.2em; }
[data-pdf-parallel] .pdf-table-wide { max-width:100%; overflow-x:auto; }
@container(max-width:440px){ [data-pdf-group] [data-pdf-pair] {grid-template-columns:1fr;gap:.15em;margin:1em 0} }
`;
