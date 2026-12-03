# Reduction 开发者文档

Reduction 是一个随身助手：手机收集需求，电脑上的 SuperAgent 工作区接单、派工执行，再把结果交回对话或卡片。当前核心目标是桌面端稳定完成交付任务；与之无关的插件不在迭代范围内。

## SuperAgent 工作区

用户从手机或桌面提出目标，助手保存原始消息和附件，把它交给选定的工作区。工作区里的 orchestrator 决定接单、挂到已有工作还是忽略；worker 使用获准的模型、工具和目录完成一轮工作；结果带着原消息身份回到原对话，必要时由语音播报摘要。

- **一张 CARD 是一个交付单元。** 导出 PDF 和超链接附件；ZIP 交付包只含成品与原件，不含卡片源。
- 每个工作区有独立的任务记录、设置、提示词、会话和回执。收窄一个工作区的权限不会改写它的历史，也不会擅自停止另一个工作区。
- 任务、决策和执行绑定稳定身份。重试沿用原操作身份，撤权后的新调用被拒绝，旧结果仍可核对。
- 工作区状态和交付流程见 [SuperAgent 工作区](plugin/harness/superagent.md) 与 [交付与交接](plugin/harness/superagent-delivery.md)。

## 系统架构

Reduction 是模块化单体。`runtime/` 放通用契约和运行机制，`data/` 放个人库与存储，`logging/` 放诊断，`plugin/` 放可装配能力，`platform/` 与 `app/` 负责设备端和宿主装配。

```mermaid
flowchart TB
  Phone["手机采集需求"] ==> Assistant["Assistant 保存原消息"]
  Assistant ==> Workspace["SuperAgent 工作区<br/>orchestrator / worker"]
  Workspace ==> Tools["模型、工具、技能、目录权限"]
  Workspace ==> Result["结果回原对话或卡片"]
  Result ==> Phone
```

- **插件**按 harness、model、tool、device、skill、skin、standard 分类，只依赖契约，不直接依赖其他插件或具体端。[插件与组装层](overview/plugin-architecture.md)
- **运行机制**提供模型会话、工具声明、配置、加载和生命周期。[运行机制](runtime/loading.md) · [生命周期](runtime/lifecycle.md)
- **标准组件**提供对话、卡片、设置、任务和语音。[对话](plugin/standard/chat.md) · [卡片](plugin/standard/cards.md) · [设置](plugin/standard/settings.md) · [任务](plugin/standard/tasks.md)
- **数据**保存卡片、会话、待办、建议、原件和可同步设置，为事务、版本与同步提供唯一事实。[存储与同步](data/storage.md)
- **服务**连接账户、电脑和手机配对。[账户与连接](services/account.md)

## CARD 与文件交付

CARD 用统一正文和附件引用组织文字、表格、PDF、图片与音视频。正文是唯一来源，附件按 ID 和摘要保存；阅读、编辑、标注、公开导出和 ZIP 交付都从同一份快照生成。

交付一张 CARD 时，用户收到 PDF 和指向原件的超链接附件。ZIP 交付包包含成品与挂载原件，不包含卡片源。改名、移动和恢复沿用稳定卡片身份，历史链接仍指向同一张卡。[卡片协议](plugin/standard/cards.md)

## 运行平台

- **Android** 提供随身语音、卡片阅读与编辑、设备连接和更新。
- **Windows** 提供原生桌面界面、桌宠、手写板、麦克风、工作区和本机编程会话。
- **Linux / WSL** 运行桌面后端和执行环境，页面可在浏览器中打开。

## 开发指南

从 [开发说明](dev/DEVELOPMENT.md) 找到构建和运行入口；按 [测试约定](dev/testing.md) 为自己的模块补回归；按 [文档约定](dev/documentation.md) 维护链接和翻译；发版遵循 [标准测试与发版流程](dev/release-workflow.md)。

| 你要改什么 | 从这里开始 |
| --- | --- |
| 理解整体职责、依赖和模块边界 | [架构规范](overview/architecture.md) |
| 判断哪些行为容易回退 | [工程行为约定](overview/engineering-contracts.md) |
| 改变工作区、派工、交付 | [SuperAgent 工作区](plugin/harness/superagent.md) · [交付与交接](plugin/harness/superagent-delivery.md) |
| 改变模型、工具、技能或皮肤 | [模型](plugin/model.md) · [工具](plugin/tool.md) · [技能](plugin/skill.md) · [皮肤](plugin/skin.md) |
| 改变桌面、手机或数据层 | [桌面宿主](app/desktop.md) · [Android](platform/android.md) · [Windows](platform/windows.md) · [存储](data/storage.md) |
| 查历史设计与验收记录 | 归档目录仅供追溯，入口不链接 |

## 行为规范（状态机）

下面这些页面是**可执行规范**。`dev/checks` 通过 `readDocumentedMachine` 直接读取其中的 Mermaid 状态图，用稳定的边编号核对真实界面、模型请求、宿主回执或存储证据。修改行为时先改图和示例，保留已有边编号，再改实现与测试。

- 对话与卡片：[聊天附件](plugin/standard/chat/attachments.md) · [聊天输入框](plugin/standard/chat/chat-composer.md) · [输入响应](plugin/standard/chat/chat-input-performance.md) · [流式恢复](plugin/standard/chat/chat-stream-recovery.md) · [设备回执](plugin/standard/chat/workspace-delivery-receipts.md) · [卡片目录](plugin/standard/cards/card-directory.md) · [卡片查询](plugin/standard/cards/card-lookup.md) · [卡片页模式](plugin/standard/cards/card-page-mode.md) · [复制选择](plugin/standard/cards/format/copy-selection.md)
- 任务与工单：[待答面板](plugin/standard/tasks/question-inbox.md) · [工作区界面](plugin/standard/tasks/superagent-workspace-ui.md) · [工作区管理](plugin/standard/tasks/superagent-management.md) · [执行循环契约](plugin/harness/harness-loop-contract.md) · [模型与 Harness 协议](plugin/harness/model-harness-protocol.md) · [OpenCode Harness](plugin/harness/opencode.md)
- Agent 工作区：[管理与待答](plugin/harness/agent-company/management.md) · [Assistant](plugin/harness/agent-company/superagent-assistant.md) · [Assistant 工具](plugin/harness/agent-company/superagent-assistant-tools.md) · [交付回填](plugin/harness/agent-company/superagent-conversation-delivery.md) · [桌面宿主](plugin/harness/agent-company/superagent-desktop-host.md) · [运行时](plugin/harness/agent-company/superagent-runtime.md) · [会话](plugin/harness/agent-company/superagent-sessions.md) · [工具](plugin/harness/agent-company/superagent-tools.md) · [提示词版本](plugin/harness/agent-company/superagent-prompts.md) · [管理操作](plugin/harness/agent-company/superagent-management.md) · [管理 API](plugin/harness/agent-company/superagent-management-api.md)
- 模型与设置：[模型边界](plugin/model/model-harness-boundary.md) · [模型选择](plugin/model/model-selection.md) · [模型解析](plugin/standard/settings/model-resolution.md) · [设置草稿](plugin/standard/settings/shared-model-settings.md) · [服务编辑](plugin/standard/settings/plugin-pages.md) · [实时语音](plugin/standard/voice/gpt-realtime.md)
- 平台与设备：[工作区文件夹](platform/windows/chief/workspace-chief.md) · [Windows 麦克风](platform/windows/microphone.md) · [手写板批注](platform/windows/pen-annotation.md) · [桌宠回复](platform/windows/pet-reply.md) · [权限保存](platform/windows/superagent-permission-save.md) · [工作区入口](platform/windows/superagent-workspaces.md) · [Android 工作区](platform/android/assistant-workspaces.md) · [电脑连接](platform/android/computer-connection.md) · [手机控制重试](platform/android/phone-control-retry.md) · [手机连接](platform/android/phone-link.md) · [SSH 传输](platform/android/ssh-transport.md) · [应用更新](platform/android/update.md)
- 数据、诊断与发布：[卡片管理](data/storage/card-management.md) · [SQLite 接口](data/storage/sqlite-interface.md) · [模型设置同步](data/sync/model-settings.md) · [诊断完整性](logging/diagnostics/README.md) · [工单流程](overview/agent-workflow.md) · [任务结果交付](overview/task-result-delivery.md) · [发布路由](dev/release-boundary.md) · [发布下载](dev/release-downloads.md) · [发布迁移](dev/release-migration.md) · [任务分支](dev/task-branches.md)

中文是准稿；英文入口只保留已同步内容，未翻译篇目由文档检查标出。
