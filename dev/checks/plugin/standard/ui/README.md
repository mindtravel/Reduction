# Web 界面测试

中文 · [English](README.en.md)

这里保存 `plugin/standard/ui` 的界面回归、预览和视觉基准。依赖由 `dev/checks` 统一安装；跨模块流水线位于 `integration`，浏览器夹具位于 `support/browser`。目录随生产模块一起调整，参见[测试目录约定](../../../../../docs/dev/checks/test-layout.md)。

修改皮肤、下拉框或底部输入框前，先核对用户在 2026-11-30 确认的[表单控件视觉约定](../../../../../docs/plugin/skin/form-controls.md)和仓库内视觉基准：纯色、1px 实线、贴边键盘焦点，保留 composer 的既有圆角特例。定向检查使用 `skin-catalog.test.mjs` 与 `control-contract.mjs`；下文的 `test:ui -- --quick` 聚合入口也包含它们。

## 真实宿主交互回归

日常改 UI 时，在仓库根目录运行 `npm ci --prefix dev/checks`，然后运行 `npm run test:ui --prefix dev/checks -- --quick`。完整模式使用 `npm run test:ui --prefix dev/checks`，还需要当前的 `:platform:windows:installDist`。快速和完整入口都包含独立的 preview 阶段，执行同一份主预览脚本，并输出每项检查的结果、日志和浏览器证据。[功能、设计与可访问性测试指南](../../../../../docs/dev/checks/ui-interaction-contracts.md)

在仓库根目录构建 `:platform:windows:installDist`，然后运行 `npm ci --prefix dev/checks` 和 `npm run test:frontend --prefix dev/checks`。测试从独立个人库打开卡片，用鼠标和窄屏触摸操作移动、回收、恢复和刷新，再核对原卡 ID、原链接和正文。命令输出本次 JSON 报告和截图的目录。CI 和本机内部版共用这个入口。[操作与故障复现](../../../../../docs/dev/checks/ui-interaction-contracts.md)

## 运行

```bash
npm ci --prefix dev/checks --ignore-scripts --no-audit --no-fund
npm run preview --prefix dev/checks
```

以上命令从仓库根目录执行。共享浏览器夹具在 Windows 默认使用 Edge，在 Linux 默认使用 `/usr/bin/google-chrome`；可用 `CHROME_PATH` 或 `REDUCTION_TEST_BROWSER` 指定其他可执行文件。默认截图输出到 `build/reports/ui-preview`，可用 `REDUCTION_UI_EVIDENCE` 覆盖。聚合流水线将截图写入本次 preview 阶段的独立 evidence 目录，不覆盖已跟踪的视觉基准。

## 截图

- `01-empty.png`
- `02-markdown-math.png`
- `03-settings.png`
- `04-pc.png`
- `05-wake-listening.png`

脚本同时检查前端 JS 运行时错误与各场景断言。它不是 Android 真机测试，只用于快速看 UI、Markdown/数学渲染和交互状态。

