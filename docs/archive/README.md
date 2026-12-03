# Reduction 开发者文档

Reduction 是一个随身语音助手，帮助人更轻松地控制更多 AI。你用语音表达目标，助手协调不同模型与执行任务的 AI，整理工作结果，把需要你判断的事情交回来。

## 插件化架构

从[插件协议审阅目录](plugin/README.md)查看现行接口、设计提案与对应测试。文档语言菜单按文章切换，[翻译状态](dev/documentation-languages.md)说明已同步、待核对和缺译内容。

我们把硬件、模型、Harness、工具和 Skill 都做成了插件。各类能力通过各自的接口接入，由宿主按设备能力、用户配置和授权装配。开发者可以围绕一种能力扩展实现，再把它接入助手和工作区。

- **硬件**接入麦克风、摄像头、手写板等输入与设备能力。[设备扩展接口](runtime/loading/capability-packages.md)
- **模型**为 Assistant、Chief 和 Staff 提供推理能力，统一请求、工具声明和响应格式。[模型协议](plugin/harness/model-harness-protocol.md)
- **Harness**组织模型与工具的调用，管理任务交接、执行和恢复。[任务执行与验收](plugin/harness/harness.md) · [阶段输入与权限](plugin/harness/harness-loop-contract.md)
- **工具**向 AI 声明可以执行的操作，由宿主核对参数和授权并执行。[角色工具清单](plugin/tool/agent-tools.md)
- **Skill**为特定工作提供可复用的操作指南，与工具和任务上下文配合使用。[技能与资源装配](plugin/harness/harness.md#阶段一资源和状态) · [技能源码](../../plugin/skill)

插件声明、安装、启用和更新使用各自的接入规则。跨模块的职责与约束可在架构文档中继续查看。[能力包接口](runtime/loading/capability-packages.md) · [架构规范](overview/architecture.md)

## 系统架构

### 多agent架构—Agent Company

Agent Company 定义多个 agent 的分工与协作方式。Assistant 理解人的目标并协调工作区，Chief 制定计划、调度和核验交付，Staff 执行具体任务并交回成果与依据。每次交接都带上完成工作需要的上下文、权限和验收条件。[角色分工](plugin/skill/agent-principles.md) · [工单与交接](overview/agent-workflow.md) · [工作区](platform/windows/chief/workspace-chief.md)

### 文件管理——CARD协议

文件管理以 CARD 协议统一组织内容和原件。文字、表格、PDF、图片和音视频通过统一的正文与附件引用组织在卡片中，支持阅读、编辑、标注和公开交付。比如把论文放进卡片，圈出一段内容交给助手，再把整理结果导出为文件。[正文与组件](plugin/standard/cards/format/html-components.md) · [附件与导出](../../plugin/standard/cards/format/routes.md) · [阅读与渲染](../../plugin/standard/cards/format/renderer.md)

卡片的保存、移动和回收使用个人库提供的稳定身份与提交回执。具体使用流程从卡片管理文档进入。[卡片管理](data/storage/card-management.md)

### 数据与同步

个人库统一保存卡片、会话、待办、建议、原件和可同步设置，为这些功能提供事务、版本与同步能力。CARD 通过这一层保存内容和附件，设备配对后交换个人资料。本机密钥、硬件选择和实际执行授权由对应设备管理。[个人库同步与卡片保存](overview/architecture.md#个人库同步与卡片保存) · [身份、版本和回执](data/storage/card-management.md#身份版本和回执) · [个人库数据模型](../../data/src/storage/library/PersonalTypes.kt)

## 支持平台与设备

### 运行平台

- **Android**提供随身语音交互、卡片阅读与编辑，以及手机系统能力的接入。[手机端开发](dev/DEVELOPMENT.md) · [应用更新](platform/android/update.md)
- **Windows**提供原生桌面界面、桌宠交互和工作区任务执行。[桌面构建与运行](plugin/harness/harness.md#从原生-windows-构建桌面版) · [编程会话](platform/windows/programming-sessions.md)
- **Linux / WSL**运行桌面后端和 Linux 执行环境，页面可在浏览器中打开。[运行方式](plugin/harness/harness.md) · [启动脚本](../../dev/maintenance/start-wsl.sh)

### 外接硬件与交互

- **麦克风与领夹麦，语音输入（Android、Windows）**。通过设备麦克风、有线领夹麦或 USB 接收器说出需求。可以选择录音输入设备，录音结束后将语音交给助手。[Android 麦克风](platform/android/microphone-routing.md) · [Windows 麦克风](platform/windows/microphone.md)
- **耳机按键与手势，随身语音对话（Android）**。通过耳机的播放/暂停键或语音助手手势开始录音，再按一次结束，也可以在回答播放时打断并开始新一轮。[耳机交互](dev/DEVELOPMENT.md#功能) · [语音交互](dev/DEVELOPMENT.md#交互)
- **摄像头，眼动输入（Windows）**。选择摄像头、预览画面并完成校准后，通过眼动插件跟踪视线位置。[摄像头与眼动接口](runtime/loading/capability-packages.md)
- **手写板，圈画与语音批注（Windows）**。在屏幕内容上圈画并同时提问，确认后将带笔迹的截图和语音交给助手。支持板键快捷启动，M6 可选落笔自动启动。[手写板圈画批注](platform/windows/pen-annotation.md)
- **键盘快捷键，按键说话与口述（Windows）**。通过快捷键开始语音对话、将口述整理成文字，或打开面板和停止朗读。[桌面交互与快捷键](dev/DEVELOPMENT.md#电脑端)

### 设备连接

手机和电脑通过配对建立连接，交换个人资料，并在授权范围内协作执行任务。连接文档说明账户、主机身份、连接码和权限如何建立与撤销。[账户与电脑连接](services/account/account-computer.md) · [手机扫码配对](overview/device-pairing.md)

## 开发指南

从开发说明找到构建和运行入口，再按要修改的模块查看设计、源码与回归用例。[开发说明](dev/DEVELOPMENT.md) · [标准测试与发版流程](dev/release-workflow.md) · [技术选型与改进建议](overview/technology-review.md) · [历史交接 · 2026-11-18](dev/maintenance/HANDOFF.md)

### 流程审阅

进入具体功能后，可以沿状态图核对一次操作的成功、失败与重试，再查看对应的实现和实测记录。[全部流程图](overview/README.md) · [CARD 的 14 张子图](overview/card-lifecycle.md) · [CARD 复验记录](dev/verification/card-state-review.md)

### 在网页里读

用 Node.js 20 或更新版本，在仓库根目录运行下面的命令。打开终端给出的地址，左边选文档，右边跳到这一页的章节。

```sh
npm --prefix dev/docs-site ci
npm --prefix dev/docs-site run start
```

改文档时，直接编辑仓库里的 Markdown 和 Mermaid 原图。重新启动预览即可读到最新版。要检查整站能否构建，运行 `npm --prefix dev/docs-site run build`。

### 检查文档

安装浏览器测试依赖后，运行 `npm --prefix dev/docs-site test`。检查使用已安装的 Chrome 或 Edge；`npm ci` 安装驱动，不安装浏览器。非默认位置用 `CHROME_PATH` 或 `REDUCTION_TEST_BROWSER` 指定，例如 Linux 上运行 `CHROME_PATH=/usr/bin/chromium npm --prefix dev/docs-site test`。它会检查文档链接和章节锚点，再用 Chromium 核对 CARD 流程图能否显示、桌面和手机能否跳到目标章节。手机上的宽图还要能在图内横移。

```sh
npm --prefix dev/checks ci
npm --prefix dev/docs-site test
```

核对程序是否按图运行时，从仓库根目录运行 `node dev/checks/integration/chat-and-harness.mjs`。这组用例需要先构建桌面分发包。[状态机测试说明](../../dev/checks/support/model/README.md)

大卡打开、桌面导出、工单读写和本机音频有可复跑的响应时间基线。[性能基线](dev/verification/performance-baseline.md)

### 按代码目录找文档

| 你正在看哪个目录 | 可以从这里开始 |
| --- | --- |
| `plugin/skill` | [助手和员工各管什么](plugin/skill/agent-principles.md) · [怎样安装一个能力包](runtime/loading/capability-packages.md) · [历史提示词样例 · 2026-11-21](plugin/prompt/versions/README.md) |
| `plugin/tool`、`plugin/harness` | [每个角色能用哪些工具](plugin/tool/agent-tools.md) · [模型怎样调用工具](plugin/harness/model-harness-protocol.md) · [一项任务怎样执行](plugin/harness/harness.md) · [每一步应当发生什么](plugin/harness/harness-loop-contract.md) · [已有用例和待解决的问题](plugin/harness/harness-loop-cases.md) |
| `plugin/standard/cards/format` | [一张卡的正文和附件怎么写](plugin/standard/cards/format/html-components.md) · [怎样运行渲染和导出测试](../../plugin/standard/cards/format/renderer.md) |
| `data` | [卡片怎么保存、移动和找回](data/storage/card-management.md) |
| `runtime/api`、`app/assembly`、`runtime/lifecycle` | [模型、会话与模块边界](plugin/model/model-harness-boundary.md) · [助手读完卡，下一轮怎样拿到正文](plugin/harness/harness-loop-contract.md#assistant-工具轮次状态机) · 读卡代码](../app/assembly/src/chat/ChatSession.kt) · [对话测试](../../dev/checks/integration/application/test/kotlin/feature/chat/ui/ConversationHistoryTest.kt) · [检查模型实际收到的内容](../../dev/checks/integration/application/assistant-card-round.mjs) · [什么时候该问用户](overview/user-questions.md) |
| `plugin/standard/ui` | [输入框怎么找回草稿、编辑历史消息](plugin/standard/chat/chat-composer.md) |
| `logging/diagnostics` | [事件目录、必填字段与完整性判定](logging/diagnostics/README.md) · [查看、保留与恢复](logging/diagnostics/maintenance.md) |
| `platform/windows` | [电脑上的工作区怎样执行任务](platform/windows/chief/workspace-chief.md) · [怎样逐张确认卡片整理建议](platform/windows/chief/card-organizer-staff.md) · [怎样启动和恢复编程会话](platform/windows/programming-sessions.md) |
| `services/account` | [怎样登录账户、连接电脑](services/account/account-computer.md) · [怎样扫码或更换手机](overview/device-pairing.md) |

### 开发与维护

- **准备改一个流程**，先看[以前改坏过哪些行为](overview/engineering-contracts.md)。涉及助手派活和交付时，看[任务怎样交接](overview/agent-workflow.md)。
- **给改动补测试**，先按[测试目录约定](dev/checks/test-layout.md)找到所属模块，再查[怎样测试界面操作](dev/checks/ui-interaction-contracts.md)、[怎样从记录查到一次操作](dev/checks/operation-coverage.md)和[怎样用状态图写测试](../../dev/checks/support/model/README.md)。
- **追查一个老问题**，可以看[失败原因怎么查](dev/maintenance/failure-attribution.md)、[已知问题清单](dev/maintenance/failure-ledger.md)、[重构改了什么](dev/maintenance/runtime-contract-redesign.md)和[当时的测试记录](dev/verification/refactor-evidence.md)。有一份具体例子讲的是[为什么交付了三张卡，对话里却缺了链接](dev/verification/card-delivery-links.md)。
- **维护公开页面**，入口有产品网站](site/index.html)、[仓库如何被搜索到](dev/maintenance/DISCOVERABILITY.md)和[第三方组件与许可证](overview/THIRD_PARTY.md)。

### 提示词样本与界面参考

| 资料 | 中文 | English |
| --- | --- | --- |
| 比较 2026-11-21 的历史提示词样例 | [版本对照](plugin/prompt/versions/prompt-diff.md) | [Prompt comparison](plugin/prompt/versions/prompt-diff.en.md) |
| 看卡片里的源码能否逐块复制 | [实测记录](plugin/prompt/versions/source-copy-evidence.md) | [Test results](plugin/prompt/versions/source-copy-evidence.en.md) |
| 在桌面重跑阅读和导出测试 | [运行步骤](plugin/prompt/versions/verify/README.md) | [Run the checks](plugin/prompt/versions/verify/README.en.md) |
| 查手机、桌面和网站的界面样式 | 视觉规范](site/skills/reduction-visual-style/SKILL.md) | Visual style](site/skills/reduction-visual-style/SKILL.en.md) |
