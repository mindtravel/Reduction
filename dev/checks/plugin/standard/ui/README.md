# Web 界面测试

中文 · [English](README.en.md)

这里保存 `plugin/standard/ui` 的界面回归、预览和视觉基准。依赖由 `dev/checks` 统一安装；跨模块流水线位于 `integration`，浏览器夹具位于 `support/browser`。目录随生产模块一起调整，参见[测试目录约定](../../../../docs/dev/checks/test-layout.md)。

## 真实宿主交互回归

日常改 UI 时，在仓库根目录运行 `npm ci --prefix dev/checks`，然后运行 `npm run test:ui --prefix dev/checks -- --quick`。完整模式使用 `npm run test:ui --prefix dev/checks`，还需要当前的 `:platform:windows:installDist`。两个入口均输出每项检查的结果和浏览器证据。[功能、设计与可访问性测试指南](../../../../.agents/skills/reduction-ui-test/SKILL.md)

在仓库根目录构建 `:platform:windows:installDist`，然后运行 `npm ci --prefix dev/checks` 和 `npm run test:frontend --prefix dev/checks`。测试从独立个人库打开卡片，用鼠标和窄屏触摸操作移动、回收、恢复和刷新，再核对原卡 ID、原链接和正文。命令输出本次 JSON 报告和截图的目录。CI 和本机内部版共用这个入口。[操作与故障复现](../../../../.agents/skills/reduction-ui-test/SKILL.md)

## 运行

```bash
cd dev/checks
npm ci --ignore-scripts --no-audit --no-fund
npm run preview
```

需要本机有 Chrome，默认路径 `/usr/bin/google-chrome`。可用 `CHROME_PATH` 覆盖。

## 截图

- `01-empty.png`
- `02-markdown-math.png`
- `03-settings.png`
- `04-pc.png`
- `05-wake-listening.png`

脚本同时会检查前端 JS 运行时错误，并打印传给 TTS 的纯文本片段。它不是 Android 真机测试，只用于快速看 UI、Markdown/数学渲染和交互状态。

## 390 CSS 像素下验收子任务顺序

同一任务只显示一行。任一次执行成功，整项任务就显示完成；展开可查历次执行和复核。先展示用户此刻需要了解或处理的信息，再展示供回顾的记录。在子任务面板，先看正在运行的任务，再看失败任务，最后看已完成的历史。

1. 从项目根目录运行 `python -m http.server 8000 --bind 127.0.0.1 --directory platform/android/src/main`，保持终端开启。在 Edge 或 Chrome 打开 `http://127.0.0.1:8000/assets/index.html`。
2. 按 F12，再按 Ctrl+Shift+M，选择 Responsive，将宽高设为 390 × 844 CSS 像素。刷新并等待加载完毕，点击“卡片”（`#tabCards`）。在 Console 的顶层页面执行以下整段代码。

```js
const t = Date.now();
const payload = {
  total: 1, kinds: [{ kind: "QA", count: 1 }], workflows: [],
  runs: [
    { number: 31, kind: "QA", title: "Archive notes", status: "完成", finished: true, startedAt: t - 90000 },
    { number: 32, kind: "QA", title: "Check export", status: "失败", finished: true, startedAt: t - 60000 },
    { number: 33, kind: "QA", title: "Build preview", status: "进行中", finished: false, startedAt: t - 120000 }
  ]
};
window.Native.onAgentActivity(payload);
```

3. 在卡片页的进度面板中点击“子任务”（`.run-open-card`），打开“staff 任务”。保持面板位于顶部、任务详情收起。滚动前记录首个可见任务名并截取首屏。然后向下逐行记录实际任务名和状态，和预期的 Build preview（运行中）→ Check export（失败）→ Archive notes（已完成）对照。若首屏看不到任务名，照实记录。
4. 将失败任务的开始时间改成早于完成任务，再发送同一份样例。两次都应先看到运行中的 Build preview，其次是失败的 Check export，最后才是已完成的 Archive notes。
