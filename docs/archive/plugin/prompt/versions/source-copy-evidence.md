# CARD 只读源码与逐块复制证据

中文 · [English](source-copy-evidence.en.md)

## 实际入口

- 手机卡片页：`app/src/main/assets/js/features/cards/cards.js:352` 调用
  `mountHtml(target, text, …, state.cardName)`。
- 分页渲染：`app/src/main/assets/card-render.html:10` 调用
  `mountHtml(document.querySelector('main'), source, …)`。
- 共享实现：`app/src/main/assets/js/components/html/index.js`。
- 源码组件：`app/src/main/assets/js/components/html/source.js`。
- 桌面「原件」目录：`cards.js:206` 的文件行改为调用 `openSourceFile`（`cards.js:582`），
  经 `readCardSource` 在页面内打开只读源码；`cards.js:287` 的「定位」按钮仍调用原来的
  `showCardSource`，所以定位功能保留。
- 桌面读取边界：`CardSources.read`（`CardSources.kt:51`）复用 `CardSources.resolve` 的
  授权目录检查，`Main.kt:647` 把它接到桥接 `readCardSource`。

## 组件契约

```html
<pre data-card-source="src/demo.js" data-language="js" contenteditable="false">逐字源码</pre>
```

- 渲染时强制 `contenteditable="false"`，并加文件头「路径 · 语言」。
- `card-render.html` 只显示文件头，不加复制按钮；导出 PNG/PDF/HTML 前移除
  `[data-card-copy]`，画面不含控件。
- 普通块也加复制按钮；复制走 `callBridge('copyText', …)`，不调用保存、锁定或冲突审阅。
- 复制前删除 `card-private` / `data-card-privacy`；公开视图仍先走
  `ArticleBuilder.publicSource`（`app/src/main/java/com/mindtravel/reduction/checks/application/feature/article/ArticleBuilder.kt:59`）。
- 桌面原件页：页面只接收 `CardSources.read` 返回的文本，生成
  `pre[data-card-source]`，再由共享组件加头、复制和只读属性。

## 可复跑脚本与记录

目录：`docs/plugin/prompt/versions/verify/`

```bash
PORT=8799 bash docs/plugin/prompt/versions/verify/run_verify.sh
```

脚本会：

1. 用临时 home、一个已授权挂载目录启动真实 desktop 服务（`desktop/build/install/reduction`）。
2. 在无头 Chrome 中打开真实 `index.html`，进入「原件」目录，点开文件，点复制和定位。
3. 用同一套临时文件调用真实 `desktop/card/files.py` + `desktop/card/render/export.mjs`，
   导出 PNG、PDF、ZIP 并检查。
4. 把结果写入 `records/`，样品留在 `samples/`。

### 1. 桌面原件页：只读、逐字、逐块复制、定位

记录：`docs/plugin/prompt/versions/verify/records/ui-check.json`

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

依据：

- `frame.text` 与写入文件的文本一致，制表符、换行、`<>&`、引号、反引号都在。
- `frame.editable` 为 `false`，说明源码块只读。
- 源码查看时 `cardLock`、`cardDelete`、`cardCopy`、导出控件均隐藏；`cardLocate` 显示。
- `calls.source` 只有 `copyText` 和 `showCardSource`，没有 `autosaveCard`、`saveCard`、
  `reviewCardConflict`、`lockCard`、`renameCard`、`deleteCard`。
- 正文块复制得到 `第一段  公开  尾巴`，`私密备注` 没有进入剪贴板；同样没有编辑/审阅调用。

### 2. 读取边界

同一记录中的 `boundary`：

```json
{
  "parent": { "error": "需要挂载目录内的相对路径" },
  "hidden": { "error": "需要挂载目录内的相对路径" },
  "symlink": { "error": "路径越界" },
  "binary": { "error": "不是文本文件，未在页内打开" }
}
```

覆盖：`../outside.txt` 越出挂载目录、`.secret` 隐藏文件、指向目录外的符号链接、
含 NUL 的二进制文件。文本上限为 1 MiB（`CardSources.MAX_SOURCE_BYTES`）。

### 3. 实际导出 PNG、PDF、ZIP

记录：`docs/plugin/prompt/versions/verify/records/export-check.json`

样品：

- `docs/plugin/prompt/versions/verify/samples/source-viewer.png`（页面内原件查看）
- `docs/plugin/prompt/versions/verify/samples/source-copy-png.png`
- `docs/plugin/prompt/versions/verify/samples/source-copy-pdf.pdf`
- `docs/plugin/prompt/versions/verify/samples/source-copy-pdf-page.png`（在 Chrome 中打开该 PDF 的截图）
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

- PNG 已人工查看样品：源码头、制表符缩进、中文和 emoji 在，复制按钮不在，私密备注不在。
- ZIP 的 `card.html` 保留逐字源码与 `data-card-source="src/demo.js"`，公开投影后不含
  `私密备注`，附件和 manifest 都在。
- PDF 检查了文件签名与页数，并在 Chrome 中打开导出文件截图核对：1 页，源码缩进、特殊字符和 emoji 在，私密备注与复制控件不在；没有做 OCR。

### 4. 导出器的关联修改

原来 `export.mjs` 只放行 `index.js` / `chart-table.js`。`index.js` 现在静态导入
`source.js`，`source.js` 又导入 `core/bridge.js`，所以真实导出曾报：

```text
Failed to fetch dynamically imported module: http://card.invalid/js/components/html/index.js
```

本次在 `desktop/card/render/export.mjs:11` 放行这两个模块，并在 `export.mjs:46`
移除 `[data-card-copy]`。这是让现有源码组件能导出的最小修复；不改变导出格式和卡片内容。

## 验证边界

- 浏览器：Linux 无头 Chromium（`/mnt/d/tools/chrome/chrome-linux64/chrome`）。
- 宿主：真实 desktop 服务在临时 home 上运行，桥接、`CardSources.read`、`files.py`、
  `export.mjs` 都是真代码；不是 Android APK，不是真机，不是 Windows WebView2。
- 浏览器检查里 `showCardSource` 被替身返回 `true`，避免启动本机文件管理器；真实
  `revealCardPath` 代码未改，也没有在本轮用资源管理器打开文件。
- 当前容器没有 `bs4`；导出检查给未使用的 Markdown 导入放了一个空 `bs4` 占位模块。
  PNG/PDF/ZIP 不使用 Markdown 转换。
- 当前容器的 `/usr/bin/google-chrome` 指向不存在的路径，且没有可用的 SUID sandbox。
  `run_verify.sh` 用 `CHROME_PATH=/mnt/d/tools/chrome/chrome-linux64/chrome` 和
  `CHROME_NO_SANDBOX=1` 启动同一个 Chrome。`export.mjs` 默认仍用 `/usr/bin/google-chrome`、
  不加 `--no-sandbox`；环境变量只在本次复核中设置。
- 未覆盖：Android WebView 真机剪贴板权限、触屏长按选择、系统输入法；Windows
  WebView2 宿主；真实资源管理器定位。

## 并行修改与锁定原稿

- 本轮没有触碰 `app/src/main/java/com/mindtravel/reduction/feature/chat/model/SystemPrompt.kt`；
  它在工作区里已有的并行修改原样保留。
- 本轮没有触碰 `app/src/test/resources/system-prompt-all.txt`、`system-prompt-bare.txt`、
  `system-prompt-readonly.txt`，也没有触碰 `baseline-system-prompt.txt` /
  `improved-system-prompt.txt`。
- 工作区里其它未提交的并行修改原样保留；本轮只改
  `Main.kt`、`CardSources.kt`、`cards.js`、`export.mjs` 和本目录。
- 未提交、未发布，未重启正在运行的服务。

## 现有交互回归

```bash
cd /home/mindtravel/Reduction/dev/checks/shared/web
CHROME_PATH=/mnt/d/tools/chrome/chrome-linux64/chrome node refactor-check.mjs
```

记录：`docs/plugin/prompt/versions/verify/records/refactor-check.log`，退出码 0，首行：

```text
PASS {"speaking":true,"cardsPage":true,"openCard":true,"backToList":true,"backToSpeech":true,"shown":true,"ticking":true,"hiddenWhenDone":true,"phoneStream":true,"phoneCards":true,"split":true,"splitCard":true,"cardsOnly":true,"cardsCard":true,"cardsEditing":true,"splitAgain":true,"splitEditing":true,"keyboard":true,"keyboardRestored":true,"sent":true,"keyboardMeta":true}
```
