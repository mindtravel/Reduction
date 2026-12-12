# CARD read-only source and per-block copy evidence

[中文](source-copy-evidence.md) · English

## Actual entry

- Phone card page: `app/src/main/assets/js/features/cards/cards.js:352` calls
  `mountHtml(target, text, …, state.cardName)`.
- Paged rendering: `app/src/main/assets/card-render.html:10` calls
  `mountHtml(document.querySelector('main'), source, …)`.
- Shared implementation: `app/src/main/assets/js/components/html/index.js`.
- Source component: `app/src/main/assets/js/components/html/source.js`.
- Desktop "Originals" directory: the file row at `cards.js:206` is changed to call `openSourceFile` (`cards.js:582`),
  opening read-only source in-page via `readCardSource`; the "Locate" button at `cards.js:287` still calls the original
  `showCardSource`, so locate remains.
- Desktop read boundary: `CardSources.read` (`CardSources.kt:51`) reuses the
  authorized-directory check of `CardSources.resolve`; `Main.kt:647` wires it to the bridge `readCardSource`.

## Component contract

```html
<pre data-card-source="src/demo.js" data-language="js" contenteditable="false">逐字源码</pre>
```

- On render, force `contenteditable="false"` and add the file header "path · language".
- `card-render.html` only shows the file header, adding no copy button; before exporting PNG/PDF/HTML, remove
  `[data-card-copy]`, so the frame contains no controls.
- Normal blocks also get a copy button; copying goes through `callBridge('copyText', …)` and does not call save, lock, or conflict review.
- Before copying, delete `card-private` / `data-card-privacy`; the public view still goes through
  `ArticleBuilder.publicSource` (`app/src/main/java/com/mindtravel/reduction/checks/application/feature/article/ArticleBuilder.kt:59`).
- Desktop originals page: the page only receives the text returned by `CardSources.read`, generates
  `pre[data-card-source]`, and then the shared component adds the header, copy, and read-only attributes.

## Re-runnable scripts and records

Directory: `docs/plugin/prompt/versions/verify/`

```bash
PORT=8799 bash docs/plugin/prompt/versions/verify/run_verify.sh
```

The script will:

1. Start the real desktop service with a temporary home and one authorized mount directory (`desktop/build/install/reduction`).
2. Open the real `index.html` in headless Chrome, enter the "Originals" directory, open a file, and click copy and locate.
3. Call the real `desktop/card/files.py` + `desktop/card/render/export.mjs` with the same set of temporary files,
   export PNG, PDF, ZIP, and check.
4. Write results into `records/`, leaving samples in `samples/`.

### 1. Desktop originals page: read-only, verbatim, per-block copy, locate

Record: `docs/plugin/prompt/versions/verify/records/ui-check.json`

```json
{
  "errors": [],
  "source": {
    "openedOriginals": true,
    "frame": {
      "text": "const a = 1;\n\tif (a < 2 && a > 0) {\n\t\tconsole.log(\"<&>\", `x`);\n\t}\n",
      "editable": "false",
      "head": "hello.js · js复制",
      "copy": true
    },
    "viewer": {
      "locate": true,
      "lockHidden": true,
      "deleteHidden": true,
      "copyHidden": true,
      "exportHidden": true
    }
  },
  "card": {
    "block": {
      "hasButton": true,
      "text": "第一段  公开 私密备注 尾巴复制"
    },
    "copied": "第一段  公开  尾巴"
  },
  "calls": {
    "source": [
      ["copyText", "const a = 1;\n\tif (a < 2 && a > 0) {\n\t\tconsole.log(\"<&>\", `x`);\n\t}\n"],
      ["showCardSource", "demo", "hello.js"]
    ],
    "card": [
      ["copyText", "第一段  公开  尾巴"]
    ]
  },
  "ok": true
}
```

Basis:

- `frame.text` matches the text written to the file; tabs, newlines, `<>&`, quotes, and backticks are all present.
- `frame.editable` is `false`, indicating the source block is read-only.
- When viewing source, `cardLock`, `cardDelete`, `cardCopy`, and the export controls are all hidden; `cardLocate` is shown.
- `calls.source` only has `copyText` and `showCardSource`, without `autosaveCard`, `saveCard`,
  `reviewCardConflict`, `lockCard`, `renameCard`, `deleteCard`.
- Body block copy yields `第一段  公开  尾巴`, `私密备注` does not enter the clipboard; likewise there are no edit/review calls.

### 2. Read boundary

`boundary` in the same record:

```json
{
  "parent": { "error": "需要挂载目录内的相对路径" },
  "hidden": { "error": "需要挂载目录内的相对路径" },
  "symlink": { "error": "路径越界" },
  "binary": { "error": "不是文本文件，未在页内打开" }
}
```

Coverage: `../outside.txt` escaping the mount directory, `.secret` hidden file, symlink pointing outside the directory,
binary file containing NUL. Text limit is 1 MiB (`CardSources.MAX_SOURCE_BYTES`).

### 3. Actually export PNG, PDF, ZIP

Record: `docs/plugin/prompt/versions/verify/records/export-check.json`

Samples:

- `docs/plugin/prompt/versions/verify/samples/source-viewer.png` (in-page originals viewer)
- `docs/plugin/prompt/versions/verify/samples/source-copy-png.png`
- `docs/plugin/prompt/versions/verify/samples/source-copy-pdf.pdf`
- `docs/plugin/prompt/versions/verify/samples/source-copy-pdf-page.png` (screenshot of opening that PDF in Chrome)
- `docs/plugin/prompt/versions/verify/samples/source-copy-zip.zip`

```json
{
  "png": {
    "check": { "bytes": 21047, "width": 1000, "height": 800, "signature": "PNG" }
  },
  "pdf": {
    "check": { "bytes": 48216, "pages": 1, "signature": "%PDF-1.4" }
  },
  "zip": {
    "check": {
      "bytes": 860,
      "entries": [
        "card.html",
        "attachments/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa/note.txt",
        "manifest.json"
      ],
      "hasSource": true,
      "hasPrivate": false,
      "hasSourceHeader": true
    }
  }
}
```

- The PNG sample was manually inspected: source header, tab indentation, Chinese and emoji are present, the copy button is absent, and the private note is absent.
- ZIP's `card.html` preserves the verbatim source and `data-card-source="src/demo.js"`; after public projection it does not contain
  `私密备注`, and attachments and manifest are all present.
- The PDF's file signature and page count were checked, and the exported file was opened in Chrome for a screenshot cross-check: 1 page, source indentation, special characters, and emoji are present, the private note and copy controls are absent; no OCR was done.

### 4. Related changes to the exporter

Originally `export.mjs` only allowed `index.js` / `chart-table.js`. `index.js` now statically imports
`source.js`, and `source.js` imports `core/bridge.js`, so the real export once reported:

```text
Failed to fetch dynamically imported module: http://card.invalid/js/components/html/index.js
```

This time, these two modules are allowed at `desktop/card/render/export.mjs:11`, and `[data-card-copy]` is removed at
`export.mjs:46`. This is the minimal fix to let the existing source component export; it does not change the export format or card content.

## Verification boundary

- Browser: Linux headless Chromium (`/mnt/d/tools/chrome/chrome-linux64/chrome`).
- Host: the real desktop service runs on a temporary home; the bridge, `CardSources.read`, `files.py`,
  `export.mjs` are all real code; not an Android APK, not a real device, not Windows WebView2.
- In the browser check, `showCardSource` is stubbed to return `true`, to avoid launching the local file manager; the real
  `revealCardPath` code is unchanged, and no file was opened with the file explorer this round.
- The current container has no `bs4`; the export check included an empty `bs4` placeholder module for the unused Markdown import.
  PNG/PDF/ZIP do not use Markdown conversion.
- The current container's `/usr/bin/google-chrome` points to a nonexistent path, and there is no usable SUID sandbox.
  `run_verify.sh` starts the same Chrome with `CHROME_PATH=/mnt/d/tools/chrome/chrome-linux64/chrome` and
  `CHROME_NO_SANDBOX=1`. `export.mjs` still defaults to `/usr/bin/google-chrome` and does not add `--no-sandbox`;
  the environment variables are set only in this recheck.
- Uncovered: Android WebView real-device clipboard permission, touch long-press selection, system input methods; Windows
  WebView2 host; real file-explorer locate.

## Parallel changes and locked originals

- This round did not touch `app/src/main/java/com/mindtravel/reduction/feature/chat/model/SystemPrompt.kt`;
  its existing parallel changes in the working tree are preserved as-is.
- This round did not touch `app/src/test/resources/system-prompt-all.txt`, `system-prompt-bare.txt`,
  `system-prompt-readonly.txt`, nor `baseline-system-prompt.txt` /
  `improved-system-prompt.txt`.
- Other uncommitted parallel changes in the working tree are preserved as-is; this round only changed
  `Main.kt`, `CardSources.kt`, `cards.js`, `export.mjs`, and this directory.
- Not committed, not published, and the running service was not restarted.

## Existing interaction regression

```bash
cd /home/mindtravel/Reduction/dev/checks/shared/web
CHROME_PATH=/mnt/d/tools/chrome/chrome-linux64/chrome node refactor-check.mjs
```

Record: `docs/plugin/prompt/versions/verify/records/refactor-check.log`, exit code 0, first line:

```text
PASS {"speaking":true,"cardsPage":true,"openCard":true,"backToList":true,"backToSpeech":true,"shown":true,"ticking":true,"hiddenWhenDone":true,"phoneStream":true,"phoneCards":true,"split":true,"splitCard":true,"cardsOnly":true,"cardsCard":true,"cardsEditing":true,"splitAgain":true,"splitEditing":true,"keyboard":true,"keyboardRestored":true,"sent":true,"keyboardMeta":true}
```
