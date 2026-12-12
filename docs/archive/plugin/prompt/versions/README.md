# 提示词版本与 CARD 源码组件

中文 · [English](README.en.md)

本目录只放副本、差异、同例比较和回退说明。锁定原稿没有改动：

- `app/src/main/java/com/mindtravel/reduction/feature/chat/model/SystemPrompt.kt`
- `app/src/test/resources/system-prompt-all.txt`
- 卡片「sub agent 任务」及用户锁定的 prompt 卡片

## 文件

| 文件 | 内容 |
| --- | --- |
| `baseline-system-prompt.txt` | 2026-11-21 的全量基准副本，逐字取自 `app/src/test/resources/system-prompt-all.txt`（91 行，固定日期 2026-01-02） |
| `improved-system-prompt.txt` | 在同一副本上加入版本、环境、输入矩阵和派发状态纪律，原句未删 |
| `prompt-diff.md` | 模型、统一差异、同例比较、回退方式和未验证范围 |

## 模型

- 执行本次整理的模型：`deepseek/deepseek-flash`（opencode 会话 `ses_e00eb6411ffeFXHCWJGFNqvuEg`）。
- 基准副本来自 App 当前测试基准，运行模型由设置里的 `settings.model` 决定；本目录没有另调模型做 A/B。
- 同例比较是条款覆盖对照，不是模型评分；没有把推断写成实测。

## 启用与回退

本目录不自动生效。要用改进版，需由人确认后把对应段落合入 `SystemPrompt.kt`，再重跑
`SystemPromptTest`。回退只需删除本目录：

```bash
rm -rf docs/plugin/prompt/versions
```

源码组件的回退见 `prompt-diff.md` 的「回退」一节。

## CARD 只读源码组件

实际入口是共享渲染器 `app/src/main/assets/js/components/html/index.js` 的 `mountHtml`：
手机卡片页、桌面卡片页和 `card-render.html` 都经过它。新增实现：

- `components/html/source.js`：只读源码、源码头、逐块复制。
- 源码写法：

```html
<pre data-card-source="src/demo.js" data-language="js" contenteditable="false">逐字源码</pre>
```

- 渲染器给源码块加 `contenteditable="false"`、文件头（路径 · 语言）和复制按钮；`card-render.html`
  不加任何复制控件，导出画面保持干净。
- 每个正文块都有一个复制按钮；复制走已有 `copyText` 主机通道，不调用保存、锁定或冲突审阅。
- 复制前移除 `card-private` 和 `data-card-privacy`；公开视图仍先经过 `ArticleBuilder.publicSource`。
- 源码复制用 `textContent`，保留制表符、换行、空格、`<>&`、引号、反引号和 Unicode。
- 桌面「原件」目录的文件行调用 `openSourceFile`（`cards.js`），经 `readCardSource` 在页内只读打开；
  查看页保留「定位」，仍调用原来的 `showCardSource`。读取边界复用 `CardSources.resolve`。
- 可复跑脚本、记录和 PNG/PDF/ZIP 样品在 `docs/plugin/prompt/versions/verify/`，边界见
  `source-copy-evidence.md`。

### 源码组件回退

按顺序撤掉接线，再删文件：

1. 删 `app/src/main/assets/js/components/html/source.js`。
2. 在 `components/html/index.js` 删 `import { mountSource, mountBlockCopies } from './source.js';`。
3. 删样式段 `.card-copy-host` 到 `@media (hover: none)` 之间的 10 行。
4. 删 `renderContents` 末尾的 `mountSource(root);`。
5. 删 `mountHtml` 的 `renderHtml` 加载回调里的 `mountBlockCopies(doc);`。

第 2、4、5 步是本轮独有的三行；`index.js` 里同一文件还有并行加入的
`html[data-card-kind="ledger"]` 样式和 `LEDGER_CARD` 分支，回退时不要回滚它们。

### 桌面原件页回退

1. `cards.js` 的文件行改回 `callBridge('showCardSource', folder, path)`。
2. 删 `openSourceFile`、`renderSourceView`、`escapeMarkup`/`escapeAttribute`、`sourceView`
   和 `show('source')` 的界面分支，以及动态「定位」按钮。
3. 删 `Main.kt` 的 `readCardSource` 桥接和 `CardSources.read`/`decodeText`。
4. `export.mjs` 的模块放行集合去掉 `source.js` 与 `core/bridge.js`；如要保留导出无控件，
   保留 `[data-card-copy]` 的移除。
