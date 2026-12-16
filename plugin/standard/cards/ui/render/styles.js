export const cardStyles = `
  .slide-reader { font: 14px/1.5 var(--font-ui,system-ui); }
  .slide-reader .slide-bar { display:flex; align-items:center; flex-wrap:wrap; gap:4px; margin-block:8px; }
  .slide-reader .slide-bar span { margin-inline-end:5px; opacity:.7; }
  .slide-reader .slide-bar button:last-child { margin-inline-start:auto; }
  .slide-reader button { font:inherit; color:inherit; background:transparent; border:0; padding:6px; border-radius:6px; cursor:pointer; }
  .slide-reader button:disabled { opacity:.4; cursor:default; }
  .slide-reader button:enabled:hover,.slide-reader button:focus-visible { background:color-mix(in srgb,currentColor 9%,transparent); }
  .slide-reader svg text[data-slot]:is(:hover,:focus-visible) { text-decoration:underline; text-underline-offset:4px; }
  .slide-reader input::-webkit-inner-spin-button { appearance:none; }
  .slide-reader [role=status]:not(:empty) { padding-block:6px; }
  .card-text-format:not([hidden]) { display:flex; position:fixed; z-index:5; padding:2px; border:0; border-radius:4px; background:#111; color:#fff; }
  .card-text-format button { background:transparent; color:inherit; border:0; width:26px; height:25px; padding:0; cursor:pointer; }
  .card-text-format button:first-child { font-weight:700; }
  .card-text-format button:last-child { font:italic 16px Georgia,serif; }
  .card-text-format button[aria-pressed="true"] { background:#494949; }

  .card-picture-selected, .card-pointer-target, .card-edit-just-changed { outline: 2px solid #548bc9; outline-offset: 2px; }
  .card-caption-add { display:block; border:0; background:transparent; color:inherit; opacity:.7; cursor:pointer; font:inherit; font-size:.85em; }
  figcaption { font-size: .875em; text-align: center; }
  figcaption[contenteditable]:focus { outline:none; min-height:1.5em; }
  :is([data-card-privacy], card-private) { border-bottom: 1px dashed currentColor; background: #333; }
  card-private:has(> :is(p,h1,h2,h3,h4,h5,h6,table,figure,section,aside,blockquote,pre,ul,ol,details,card-private)) { display:block; padding:.4rem; margin-block:.5rem; outline:1px dashed currentColor; }
  .card-privacy-control { position:fixed; z-index:6; padding:5px 8px; border:1px solid #888; border-radius:4px; background:#222; color:#fff; font:12px/1.5 var(--font-ui); cursor:pointer; }
  .card-change-overlay { position:absolute; top:0; left:0; width:0; height:0; z-index:7; pointer-events:none; font:12px/1.4 var(--font-ui); }
  .card-change-overlay > * { pointer-events:auto; }
  .card-change-mark { position:absolute; width:14px; padding:0; border:0; background:transparent; cursor:pointer; }
  .card-change-mark::before { content:""; position:absolute; inset-inline-start:5px; top:0; bottom:0; width:3px; border-radius:2px; background:var(--card-accent,var(--accent,#548bc9)); opacity:.85; }
  .card-change-mark::after { content:""; position:absolute; inset-inline-start:3px; top:2px; width:7px; height:7px; border-radius:50%; background:var(--card-accent,var(--accent,#548bc9)); box-shadow:0 0 0 2px var(--card-paper,var(--card-panel,#111)); }
  .card-change-mark:focus-visible { outline:2px solid var(--card-accent,var(--accent,#548bc9)); outline-offset:2px; }
  .card-change-tip, .card-change-menu { position:absolute; min-width:7rem; padding:4px 6px; border:1px solid var(--card-border,var(--border,#8886)); border-radius:4px; background:var(--card-panel,var(--panel,#222)); color:var(--card-ink,var(--text,#fff)); box-shadow:0 4px 14px #0006; white-space:nowrap; }
  .card-change-menu { display:flex; flex-direction:column; gap:2px; }
  .card-change-menu-label { padding:1px 2px 3px; color:var(--card-muted,var(--muted,#aaa)); font-size:11px; }
  .card-change-menu button, .card-block-conflict button { padding:3px 6px; border:1px solid var(--card-border,var(--border,#8886)); border-radius:3px; background:var(--card-panel,var(--panel,#222)); color:var(--card-ink,var(--text,#fff)); font:inherit; cursor:pointer; }
  .card-change-menu button:hover, .card-block-conflict button:hover { background:var(--card-wash,var(--panel-2,#333)); }
  .card-block-conflict { position:absolute; display:flex; align-items:center; gap:3px; padding:3px 5px; border:1px solid var(--card-border,var(--border,#8886)); border-radius:4px; background:var(--card-panel,var(--panel,#222)); color:var(--card-ink,var(--text,#fff)); box-shadow:0 3px 12px #0005; white-space:nowrap; }
  .card-block-conflict-label { padding-inline:2px; color:var(--card-muted,var(--muted,#aaa)); font-size:11px; }
  .card-privacy-control[hidden] { display:none; }
  [data-reduction-field] { white-space: pre-wrap; }
  [data-reduction-field][contenteditable]:focus { outline: none; }
  /* Keep table intrinsic column widths when Chromium activates plaintext editing. */
  /* Keep the editable table on the same paint layer when Chromium focuses a cell. */
  :where(table:has([data-reduction-field])) { transform: translateZ(0); }
  table [data-reduction-field] { overflow-wrap: inherit; line-break: inherit; white-space: inherit; }
  a { color: inherit; }
  @media(min-width:820px){ html[data-reader-width="wide"]:not([data-card-template]) body {max-width:80rem} }
  body { margin: 0 auto; max-width: 48rem; padding: 1rem; }
  html[data-reader-width]:not([data-card-template]) body:has(.card-inline-pdf) {
    max-width: none;
    padding-inline: clamp(8px, 1vw, 16px);
  }
  figure.card-paper img, figure.card-paper svg { background: white; }
  img.card-monochrome-logo { background: white; filter: invert(1); }
  html { scrollbar-gutter:stable; overflow-anchor:none; scroll-behavior:auto; color-scheme: dark; background: #000; color: #fff; print-color-adjust: exact; }
  html {
    --font-ui: system-ui,sans-serif;
    --font-body: var(--font-ui);
    --font-heading: var(--font-body);
    --font-mono: ui-monospace, monospace;
    font-size: var(--desktop-text-size, 15px);
  }
  body { font: 1rem/1.65 var(--font-body); overflow-wrap: anywhere }
  html[data-card-template="wechat"] { color-scheme: light; background: #fff; color: #222; }
  html[data-card-template="wechat"] :is([data-card-privacy], card-private) { background: #eee; }
  html[data-card-template="wechat"] img.card-monochrome-logo { filter: none; }
  html[data-card-template="wechat"] body { box-sizing: border-box; max-width: 540px; padding: 44px 32px 40px; font-size: 1.1333rem; line-height: 1.8; }
  html[data-card-template="wechat"] h1 { font-size: 1.8rem; line-height: 1.4; margin: 0 0 24px; }
  html[data-card-template="wechat"] body > h1:first-of-type::after { content: ""; display: block; width: 36px; height: 2px; margin-top: 14px; background: #222; }
  html[data-card-template="wechat"] p { margin: 0 0 20px; white-space: pre-line; }
  html[data-card-template="wechat"] figure { margin: 24px 0; }
  html[data-card-template="wechat"] figure svg { width: 100%; height: auto; display: block; }
  aside[data-card-routine] { box-sizing: border-box; margin: 0 0 24px; padding: 12px 16px; background: #f4f4f3; color: #555; border-radius: 4px; font-size: 14px; line-height: 1.65; white-space: pre-line; overflow-wrap: anywhere; }
  :where(table) { border-collapse: collapse; font-variant-numeric: tabular-nums }
  :where(table:not([width])) { width: 100% }
  :where(caption) { text-align: start; font-weight: 650; margin-bottom: .4em }
  :where(td, th) { text-align: start; vertical-align: top; padding: .25em; border-bottom: 1px solid #8886 }
  :where(td, th) > :first-child { margin-block-start: 0 }
  :where(td, th) > :last-child { margin-block-end: 0 }
  @media screen {
    .text-table-scroll { overflow-x: auto; }
    .text-table-scroll > table { min-width: var(--table-reading-width, 0); }
  }
  blockquote[cite] { margin: 1em 0; padding-inline-start: 1em; border-inline-start: 2px solid #888; }
  blockquote[cite] p { white-space: pre-wrap; }
  blockquote[cite] footer { font-size: .85em; }
  ol[data-timeline] { list-style: none; padding-inline-start: .75em; }
  ol[data-timeline] > li { position: relative; padding: 0 0 .8em 1.1em; border-inline-start: 1px solid currentColor; break-inside: avoid; }
  ol[data-timeline] > li:last-child { border-color: transparent; padding-bottom: 0; }
  ol[data-timeline] > li::before { content: ""; position: absolute; inset-inline-start: -.24em; top: .6em; width: .42em; height: .42em; border-radius: 50%; background: currentColor; }
  img, svg, audio, video { max-width: 100% }
  audio, video { display: block; width: 100% }
  /* Reserve the right edge for the block copy control so it never sits on the text. */
  .card-copy-host { position: relative; padding-right: 3.6em; }
  .card-copy-wrap { padding-right: 0; }
  .card-copy { position: absolute; top: .15rem; right: .15rem; z-index: 2; padding: 1px 6px; border: 1px solid #8886; border-radius: 4px; background: #1b1b1bcc; color: #fff; font: 11px/1.6 var(--font-ui); cursor: pointer; opacity: 0; transition: opacity .15s; }
  .card-copy-host:hover > .card-copy, .card-copy-host:focus-within > .card-copy, .card-copy:focus-visible { opacity: 1; }
  .card-source-head { box-sizing: border-box; display: flex; align-items: center; justify-content: space-between; gap: 8px; padding: 4px 8px; border: 1px solid #444; border-bottom: 0; border-radius: 4px 4px 0 0; background: #171717; color: #bbb; font: 12px/1.5 var(--font-mono); overflow-wrap: anywhere; }
  .card-source-head .card-copy { position: static; opacity: 1; flex: none; }
  pre[data-card-source] { box-sizing: border-box; margin: 0; padding: 10px 12px; border: 1px solid #444; border-radius: 4px; background: #111; color: #eee; white-space: pre; overflow: auto; tab-size: 4; }
  .card-source-head + pre[data-card-source] { border-radius: 0 0 4px 4px; }
  html[data-card-template="wechat"] .card-source-head { border-color: #ddd; background: #f0f0f0; color: #555; }
  html[data-card-template="wechat"] pre[data-card-source] { border-color: #ddd; background: #f7f7f7; color: #222; }
  @media (hover: none) { .card-copy { opacity: .55; } }
  /* The worker record: the plan above, the runs below, and the result a reader can scan. */
  html[data-card-kind="ledger"] h2 {
    margin: 1.5em 0 .2em;
    padding-top: .7em;
    border-top: 1px solid #8884;
    font-size: 1.08em;
    line-height: 1.4;
  }
  html[data-card-kind="ledger"] h2:first-of-type { margin-top: 1em; }
  html[data-card-kind="ledger"] h3 {
    margin: .9em 0 .15em;
    font-size: 1em;
    font-weight: 650;
    line-height: 1.45;
  }
  html[data-card-kind="ledger"] h4 {
    margin: .6em 0 .1em;
    font-size: .92em;
    font-weight: 600;
    opacity: .82;
  }
  html[data-card-kind="ledger"] ul { margin: .15em 0 .7em; padding-inline-start: 1.1em; }
  html[data-card-kind="ledger"] li { margin: .1em 0; }
  html[data-card-kind="ledger"] blockquote {
    margin: .25em 0 .7em;
    padding: .45em .8em;
    border-inline-start: 2px solid #8886;
    background: #ffffff08;
    border-radius: 0 4px 4px 0;
  }
  html[data-card-kind="ledger"] blockquote p { margin: 0; white-space: normal; }
  html[data-card-kind="ledger"] hr { border: 0; border-top: 1px solid #8884; margin: 1.4em 0; }
  /* The block copy button sits at the top right; leave the text room so it is never covered. */
  html[data-card-kind="ledger"] .card-copy-host { padding-right: 3.6em; }
  html[data-card-kind="ledger"] .card-copy {
    background: #222222;
    border-color: #666666;
    color: #DDDDDD;
    opacity: .7;
  }
  html[data-card-kind="ledger"] .card-copy-host:hover > .card-copy,
  pre[data-workflow-prompt] { white-space: pre-wrap; overflow-wrap: anywhere; font-family: inherit; line-height: 1.6; }
  html[data-card-kind="ledger"] .card-copy:focus-visible { opacity: 1; }
  html[data-card-live-theme] {
    color-scheme: var(--card-scheme);
    color: var(--card-ink);
    background-color: var(--card-paper);
    background-image: var(--card-paper-image, none);
    background-size: var(--card-paper-size, auto);
  }
  html[data-card-live-theme] { font-size: var(--desktop-text-size, var(--type-size-body, 15px)); }
  html[data-card-live-theme] body {
    color: inherit;
    font-family: var(--font-body);
    line-height: var(--type-leading-prose, 1.65);
  }
  html[data-card-live-theme="handwritten_letter"] body { line-height: 1.75; }
  html[data-card-live-theme] :where(h1,h2,h3,h4,h5,h6) {
    font-family: var(--font-heading);
  }
  html[data-card-live-theme="handwritten_letter"] :where(h1,h2,h3,h4,h5,h6) { font-weight: 400; }
  html[data-card-live-theme] h2 { font-size: calc(var(--type-size-heading, 1.125rem) * 4 / 3); }
  html[data-card-live-theme] h3 { font-size: var(--type-size-heading, 1.125rem); }
  html[data-card-live-theme] :where(blockquote, details) {
    margin-inline: 0;
    padding: .55em .85em;
    background-color: var(--card-panel);
    border: 1px solid var(--card-border);
    border-radius: .3rem;
  }
  html[data-card-live-theme] :where(blockquote) { border-inline-start: 3px solid var(--card-accent); }
  html[data-card-live-theme] :where(blockquote :is(p,footer), details p) { margin-block: .45em; }
  html[data-card-live-theme] :where(summary) { color: var(--card-ink); cursor: pointer; font-weight: 650; }
  html[data-card-live-theme] :where(td,th) { border-bottom-color: var(--card-border); }
  html[data-card-live-theme] :where(th) { background-color: var(--card-wash); }
  html[data-card-live-theme] :where(button,input,progress) { accent-color: var(--card-accent); }
  html[data-card-live-theme] :where(button) {
    color: var(--card-ink);
    background-color: var(--card-panel);
    border-color: var(--card-border);
  }
  html[data-card-live-theme] :where(:focus-visible:not(input):not(select):not(textarea)) { outline: 2px solid var(--card-accent); outline-offset: 2px; }
  html[data-card-live-theme] :where(pre,code,kbd,samp) { font-family: var(--font-mono); }
  html[data-card-live-theme] :where(:not(pre) > code,kbd,samp) { font-size: var(--type-size-code, .9em); }
  html[data-card-live-theme] .card-source-head {
    font-size: var(--type-size-note, 12px);
    line-height: var(--type-leading-control, 1.5);
  }
  html[data-card-live-theme] :where(pre,code,kbd,samp) { background-color: var(--card-wash); }
  html[data-card-live-theme] pre:not([data-card-source]) {
    box-sizing: border-box;
    padding: .7em .85em;
    border: 1px solid var(--card-border);
    border-radius: .3rem;
    overflow-x: auto;
  }
  html[data-card-live-theme] pre code { background-color: transparent; }
  html[data-card-live-theme] pre[data-card-source],
  html[data-card-live-theme] :where(.card-source-head, .card-copy, .card-text-format) {
    color: var(--card-ink);
    border-color: var(--card-border);
    background-color: var(--card-panel);
  }
  html[data-card-live-theme] :where(.card-source-head, blockquote footer) { color: var(--card-muted); }
  html[data-card-live-theme] :where([data-card-privacy], card-private) { background-color: var(--card-wash); }
  html[data-card-live-theme] {
    --card-chart-0: var(--card-accent);
    --card-chart-1: color-mix(in srgb, var(--card-ink) 74%, var(--card-paper));
    --card-chart-2: color-mix(in srgb, var(--card-accent) 60%, var(--card-paper));
    --card-chart-3: color-mix(in srgb, var(--card-ink) 47%, var(--card-paper));
  }
  html[data-card-live-theme] ol[data-timeline] > li { border-inline-start-color: var(--card-border); }
  html[data-card-live-theme] ol[data-timeline] > li:last-child { border-inline-start-color: transparent; }
  html[data-card-live-theme] ol[data-timeline] > li::before { background-color: var(--card-accent); }
  html[data-card-live-theme] aside[data-card-routine],
  html[data-card-live-theme][data-card-kind="ledger"] blockquote {
    background-color: var(--card-panel);
    color: var(--card-ink);
    border-color: var(--card-border);
  }
  html[data-card-live-theme] aside[data-card-routine] {
    border: 1px solid var(--card-border);
    border-inline-start: 3px solid var(--card-accent);
  }
  html[data-card-live-theme] blockquote[cite] { border-inline-start-color: var(--card-accent); }
  html[data-card-live-theme][data-card-color-scheme="light"] img.card-monochrome-logo {
    background-color: var(--card-panel);
    filter: none;
  }
  html[data-card-live-theme][data-card-kind="ledger"] .card-copy,
  html[data-card-live-theme] .card-text-format:not([hidden]) {
    background-color: var(--card-panel);
    border-color: var(--card-border);
    color: var(--card-ink);
  }
  html[data-card-live-theme] .card-text-format:not([hidden]) { border: 1px solid var(--card-border); }
  html[data-card-live-theme] .card-text-format button { background-color: transparent; color: inherit; }
  html[data-card-live-theme] .card-text-format button[aria-pressed="true"] { background-color: var(--card-wash); }
  html[data-card-live-theme] pre[data-workflow-prompt] { font-family: inherit; }

`;
