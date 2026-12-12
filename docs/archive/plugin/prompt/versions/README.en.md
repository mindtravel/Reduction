# Prompt versions and CARD source components

[中文](README.md) · English

This directory only holds copies, diffs, same-example comparisons, and rollback notes. The locked originals are unchanged:

- `app/src/main/java/com/mindtravel/reduction/feature/chat/model/SystemPrompt.kt`
- `app/src/test/resources/system-prompt-all.txt`
- The card "sub agent task" and the user-locked prompt cards

## Files

| File | Content |
| --- | --- |
| `baseline-system-prompt.txt` | Full baseline copy from 2026-11-21, taken verbatim from `app/src/test/resources/system-prompt-all.txt` (91 lines, fixed date 2026-01-02) |
| `improved-system-prompt.txt` | Adds version, environment, input matrix, and dispatch-state discipline on the same copy; no original sentences removed |
| `prompt-diff.md` | Model, unified diff, same-example comparison, rollback method, and unverified scope |

## Model

- Model that performed this organization: `deepseek/deepseek-flash` (opencode session `ses_e00eb6411ffeFXHCWJGFNqvuEg`).
- The baseline copy comes from the App's current test baseline; the running model is determined by `settings.model` in settings; this directory does not call another model for A/B.
- Same-example comparison is a clause-coverage cross-check, not model scoring; no inference is written as measurement.

## Enablement and rollback

This directory does not take effect automatically. To use the improved version, a person must confirm and merge the corresponding paragraphs into `SystemPrompt.kt`, then rerun
`SystemPromptTest`. Rollback only requires deleting this directory:

```bash
rm -rf docs/plugin/prompt/versions
```

For rollback of source components, see the "Rollback" section of `prompt-diff.en.md`.

## CARD read-only source components

The actual entry is the shared renderer `app/src/main/assets/js/components/html/index.js`'s `mountHtml`:
the phone card page, the desktop card page, and `card-render.html` all go through it. New implementation:

- `components/html/source.js`: read-only source, source header, per-block copy.
- Source syntax:

```html
<pre data-card-source="src/demo.js" data-language="js" contenteditable="false">逐字源码</pre>
```

- The renderer adds `contenteditable="false"`, a file header (path · language), and a copy button to source blocks; `card-render.html`
  adds no copy control, so the exported frame stays clean.
- Every body block has a copy button; copying goes through the existing `copyText` host channel and does not call save, lock, or conflict review.
- Before copying, `card-private` and `data-card-privacy` are removed; the public view still goes through `ArticleBuilder.publicSource` first.
- Source copy uses `textContent`, preserving tabs, newlines, spaces, `<>&`, quotes, backticks, and Unicode.
- The desktop "Originals" directory's file rows call `openSourceFile` (`cards.js`), which opens the source read-only in the page via `readCardSource`;
  the viewer keeps "Locate", still calling the original `showCardSource`. The read boundary reuses `CardSources.resolve`.
- Re-runnable scripts, records, and PNG/PDF/ZIP samples are in `docs/plugin/prompt/versions/verify/`; boundaries are in
  `source-copy-evidence.en.md`.

### Source component rollback

Remove the wiring in order, then delete the files:

1. Delete `app/src/main/assets/js/components/html/source.js`.
2. In `components/html/index.js`, delete `import { mountSource, mountBlockCopies } from './source.js';`.
3. Delete the 10 lines between the style block `.card-copy-host` and `@media (hover: none)`.
4. Delete `mountSource(root);` at the end of `renderContents`.
5. Delete `mountBlockCopies(doc);` in the `mountHtml`'s `renderHtml` load callback.

Steps 2, 4, and 5 are the three lines unique to this round; the same file `index.js` also has parallel-added
`html[data-card-kind="ledger"]` styles and `LEDGER_CARD` branches, so do not roll those back during rollback.

### Desktop originals page rollback

1. Change the `cards.js` file row back to `callBridge('showCardSource', folder, path)`.
2. Delete `openSourceFile`, `renderSourceView`, `escapeMarkup`/`escapeAttribute`, `sourceView`,
   and the UI branch for `show('source')`, as well as the dynamic "Locate" button.
3. Delete `Main.kt`'s `readCardSource` bridge and `CardSources.read`/`decodeText`.
4. Remove `source.js` and `core/bridge.js` from `export.mjs`'s module allowlist; if you want to keep exports control-free,
   keep the removal of `[data-card-copy]`.
