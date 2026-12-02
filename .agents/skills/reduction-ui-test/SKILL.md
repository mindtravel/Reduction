---
name: reduction-ui-test
description: 运行并扩展 Reduction 的 UI 功能、视觉和可访问性回归，定位 PR 与内部候选中的布局、交互和持久化缺陷。
---

# Reduction 前端交互回归

## 改动时运行

从仓库根目录安装锁定的浏览器测试依赖。快速检查需要 Node 22 或更高版本和本机 Chrome 或 Edge。Windows 默认使用 Edge，Linux 默认使用 `/usr/bin/google-chrome`，也可设置 `CHROME_PATH`。

```sh
npm ci --prefix dev/checks --ignore-scripts --no-audit --no-fund
npm run test:ui --prefix dev/checks -- --quick
```

| 阶段 | 判定依据 |
| --- | --- |
| Web 契约 | 皮肤目录和外观缓存行为、宿主协议的输入输出 |
| 聊天输入框 | 读取[项目接口状态图](../../../docs/plugin/standard/chat/chat-composer.md)，按边编号操作真实输入框，核对各条编辑、提交结果和刷新恢复 |
| 主题与排版 | 实际绘制的信纸边线与正文间距、控件的颜色和焦点、窄屏容器内的尺寸 |
| 手机连接 | 三套正式皮肤上的输入及按钮、键盘提交、忙碌状态、失败重试 |
| Mika 设置 | 从设置进入插件，用合成 Android 接口核对保存、连接失败和重试、开关读回、撤销，以及旧宿主的安装指南 |
| 视觉回归 | 三套正式皮肤分别测试宽屏与窄屏。保留聊天与设置整页截图，对设置按钮、发送按钮和整个输入栏做像素比对，另查相邻控件有无遮挡、重叠或越界 |
| 可访问性 | 用键盘从聊天打开设置，验证可访问名称、正反向 Tab、菜单切换、退出与焦点归还。两个状态均运行 axe 的 WCAG 2.0 至 2.2 A/AA 标签规则；报告中的 incomplete 留给人工判断 |

完整模式另需 Java、Python 3 和当前分发目录。用临时个人库和真实桌面宿主执行鼠标、窄屏触摸旅程，并核对证据与同一份 JAR 的摘要。

```sh
bash gradlew :platform:windows:installDist
npm run test:ui --prefix dev/checks
```

运行器打印证据路径。可在命令末尾加 `-- --output <空目录>`，与 `--quick` 合用时写为 `-- --quick --output <空目录>`。先看顶层 `summary.md` 或 `report.json`，再打开失败阶段的 `run.log` 和 `evidence/`。各阶段独立执行，同一轮会保留多处故障。浏览器和桥接夹具只使用合成资料。需要指定完整模式的 Python 时设置 `REDUCTION_TEST_PYTHON`。

主分支推送和面向主分支的 PR 触发快速检查，与 Gradle 构建同时运行。CI 上传各阶段证据，最终的 `verified` 检查逐项要求 UI、Linux、Android WebView 和 Windows 两项检查成功。新内部候选从冻结源码执行快速检查与真实宿主旅程，复用时根据候选收据复核报告摘要。

## Android WebView

CI 将本轮编译的 debug APK 和测试 APK 安装到一次性的 Android 15 模拟器，在打包后的页面打开设置和 Mika 插件配置入口，向屏幕注入双指手势并读回 WebView 缩放比例。JSON 记录两个 APK 的摘要、WebView 版本和手势前后的比例。

本地复现时启动名为 `ReductionUiCheck` 的专用 API 35 AVD，指定它的序列号和空证据目录。例如，序列号为 `emulator-5554` 时运行以下命令。

```sh
bash gradlew -PupdateManifestUrl= :platform:android:assembleDebug :platform:android:assembleDebugAndroidTest
python3 dev/checks/platform/android/ui-webview.py --serial emulator-5554 \
  --apk platform/android/build/outputs/apk/debug/android-debug.apk \
  --test-apk platform/android/build/outputs/apk/androidTest/debug/android-debug-androidTest.apk \
  --output /tmp/reduction-android-ui-run
```

## 把遗漏的缺陷变成回归

对话草稿或历史切换出错时，先在[接口状态图](../../../docs/plugin/standard/chat/chat-composer.md)中找到首个不符合预期的转换，再运行 `npm run test:chat-composer --prefix dev/checks`。已有边上遗漏的场景补入该边的测试；接口行为改变时同步修订图、样例、测试和生产入口。

1. 记录出错的入口、宿主、视口、皮肤、用户动作和预期结果。先让同一断言在旧实现上失败，再修复并复跑。涉及保存或发送时，同时核对界面反馈和宿主读回。
2. 在覆盖该行为的现有用例补一个最小反例。使用实际点击、触摸或键盘输入，并等待用户能观察到的结果。失败截图保留出错状态。对跨平台布局优先比较位置、可点击区域和语义。稳定图形可用局部像素基准。
3. 遇到视觉差异，打开该场景的整页截图、实际裁图、预期裁图和差图。确认产品确实要改外观后，选择性替换 `dev/checks/plugin/standard/ui/design-baselines/` 中对应的 PNG，把基准与设计改动一起审查。普通运行只写证据目录。
4. 改动检测器后，执行 `npm run test:ui:detection --prefix dev/checks`。它会模拟宿主拒绝保存开关、隐藏发送图标、移除设置按钮的可访问名称，并验证具体报错及现场。复跑正式用例时使用新的证据目录，保留首次失败的结果。持续观察测试漏到人工验收或发版后的缺陷数，以及同一缺陷是否再次出现。

本项目沿用了公开技能里通过真实页面探索流程、收集浏览器证据并把复现步骤固化为测试的做法。[Anthropic Web App Testing](https://github.com/anthropics/skills/blob/main/skills/webapp-testing/SKILL.md) · [Microsoft Playwright CLI 测试生成](https://github.com/microsoft/playwright-cli/blob/main/skills/playwright-cli/references/test-generation.md)

视觉比较采用稳定区域和独立审阅基准。包含系统文字和焦点描边的输入栏按 Windows、Linux 分别保存基准。可访问性在打开的页面状态上检查，对话框遵循 W3C 的键盘操作模式。工程复用现有 Puppeteer 工具链。[Playwright 视觉比较](https://playwright.dev/docs/test-snapshots) · [Playwright 可访问性测试](https://playwright.dev/docs/accessibility-testing) · [W3C 模态对话框](https://www.w3.org/WAI/ARIA/apg/patterns/dialog-modal/)

## 单独复现桌面宿主旅程

在仓库根目录运行。使用 Node 22 或更新版本、Java 17 和本机 Chrome 或 Edge。缺少桌面分发目录，或报告提示前端脚本与构建不同步时，先运行 `bash gradlew :platform:windows:installDist`。使用现有候选时，`REDUCTION_TEST_LIBRARY` 指向该候选的 `lib`，`REDUCTION_TEST_JAVA` 可指定 Java 可执行文件。

```sh
npm ci --prefix dev/checks --ignore-scripts --no-audit --no-fund
npm run test:frontend --prefix dev/checks
```

锁文件对应的依赖已安装时可直接运行第二条命令。运行器依次为鼠标和窄屏触摸启动临时桌面宿主、独立个人库和浏览器上下文。两个场景分别记录失败。设置 `REDUCTION_UI_EVIDENCE` 可以选择新的空目录，`CHROME_PATH` 可以选择浏览器。触摸场景在桌面宿主的窄视口中执行。

卡片旅程打开合成卡片，先取消一次移动，再完成移动、回收、恢复和刷新。核对界面可见的正文、后端的卡片 ID 和原路径链接。`*-restored.png` 保存恢复状态，`card.visibleText` 记录卡片 iframe 和正文的实际命中位置。

普通聊天旅程用键盘或触摸发送消息，模型固定为本机回环的流式测试服务。测试确认只提交一次、只产生一次模型请求；刷新后用户消息和助手回复的内容、顺序和标识仍与宿主历史相同。查看 `chat` 字段及 `*-chat.png`。报告校验还会对照本轮桌面 JAR 的 SHA-256。

修改这条回归时，可另选空目录执行 `npm run test:frontend --prefix dev/checks -- --reject-move`。这个负向用例应返回非零，并留下 `rejectedMoves` 大于零的失败报告和现场截图。

扩展场景时，在 [卡片交互用例](../../../dev/checks/platform/desktop-common/card-lifecycle-ui.mjs) 或同目录的相关用例里写用户动作与断言。借助宿主接口准备合成数据和读回结果，点击、触摸、输入及导航在页面上执行。复用 [运行器](../../../dev/checks/integration/frontend-journey.mjs) 记录步骤、隔离数据并关闭宿主。CI 和内部构建调用同一 npm 命令。
