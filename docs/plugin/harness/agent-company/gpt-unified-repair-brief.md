# GPT 统一修复交接：SuperAgent 整包移植、CARD、Android 启动

**用途：** 本文汇总用户已确认的原则、当前实现事实和 Android 启动待诊断现象，交给 GPT 统一修改。  
**状态：** SuperAgent 已经按上游整包移植，不再是“只采用模型、内核另设计”的阶段；剩余工作是补齐原生缺口、把旧任务系统隔离成可配置的并列 `legacy` harness、验证端到端和诊断 Android 启动。不要按旧 WorkOrder 文档继续扩写。

## 1 已确认的原则

### 1.1 SuperAgent 内核直接整包移植

固定上游：`deepseek-ai/dsh-superagent-prototype` commit `8c32a9dc5d72c033816c6a8110b37f40cf94fba4`。

- 采用完整上游模型和语义：`Trigger`、`Thread` / `Subscription`、`Eval` / `Decision`、`Ticket`、`Mandate`、`Assignment`、`Report`、`Stage`。
- 不换 TypeScript 运行时，不引入 Node sidecar；Kotlin 按文件、调用顺序、事务边界和错误语义移植。
- 不再由我们另定 Ticket 拆分规则、协调 Ticket、DAG、强制 Chief 验收或额外任务状态。
- 一个工作区一个 Engine；Assistant 只是 Source/Channel 和原消息适配器，不直接解释或改写 Core 规则。
- 旧 WorkOrder / RequirementDocument / AgentWorkflow 不参与新任务事实。
- **手机只是连接电脑的客户端**：不在 Android 本地运行 SuperAgent Engine、不建本地 Ticket store、不执行本地 Agent；手机只负责原消息、任务/面板读取和操作代理，实际执行始终在电脑工作区。
- **旧 harness 与 SuperAgent 并列，不融合**：Assistant 的提问/派发链只依赖一个 harness 边界，由**全局配置**选择 `legacy` 或 `superagent`。旧实现保留为独立的可用框架，SuperAgent 验证通过后再删除旧套。全局切换前必须停止或等待当前 harness 的活动任务，不能让新 harness 接管旧任务。

### 1.2 我们保留的实现

- Assistant：原消息核验、转述、回原对话。
- Model：现有模型提供方、角色配置、请求和会话能力。
- Tool：现有 Shell、文件、卡片、权限、原生能力。
- 用户会话：个人库、聊天、历史、手机配对。
- 日志：现有诊断、模型/工具回执和事件关联。
- 卡片：正文、版本、历史、附件和权限。

### 1.3 保留与丢弃

保留：

- 卡片正文、版本、历史、附件、权限
- 个人库、设置、聊天、手机配对、Windows/Android 原生能力

丢弃/隔离：

- 旧任务、工单、待答、执行历史不迁移到 SuperAgent；只备份归档。
- 旧 WorkOrder/RequirementDocument 设计不进入 SuperAgent。
- 旧 StaffDirectory 混合 legacy AgentRuns + ticket 的当前计数停用，不能作为新任务事实。
- 旧实现暂时保留为独立的 `legacy` harness，与 SuperAgent 并列、通过全局配置切换；不得与 SuperAgent 共享 Ticket/Assignment/Store，也不得把旧 WorkOrder 语义塞进新内核。

新 SuperAgent store 从空库开始，卡片和个人数据不随任务库一起清理。旧 harness 可用自己的旧数据，但切换 harness 不能把旧任务重新解释成新 Ticket；SuperAgent 通过验证后，再删除旧 harness、旧测试和旧任务数据。

### 1.4 CARD 表格协议

已落地：

- `table.cell.replace`
- `table.cells.replace`
- `table.reconcile`
- `tableRef` / `cellRef`
- revision / old / text 校验
- 批量原子写入

**现在要求扩展：支持单元格/区域选择、合并单元格/取消合并、行列结构操作。**  
不能再把 `rowspan` / `colspan` 整体拒绝。

完整工作需求见：

- [CARD 表格选择、合并单元格与完整编辑操作需求](../../standard/cards/format/table-selection-merge-requirements.md)

嵌套表格、任意 HTML/CSS、公式和单元格内嵌媒体仍不在本次范围；`table_structure_unsupported` 只保留给真正无法安全处理的结构。

### 1.5 任务页

任务页展示 Core Ticket 和真实 Session 状态，不展示旧 WorkOrder 投影。旧黄色/绿色计数来自 legacy AgentRuns + ticket 混合，必须停用/隐藏，不能作为当前任务事实。

## 2 当前实现状态

**证据来源：** 本轮只做源码核查，未重跑测试；测试数字来自现有 `build/test-results` XML。GPT 修改前应自行重跑。

### 2.1 已落地的分层

- `plugin/harness/superagent/core`：11 个 Kotlin 文件，对应上游 model/ports/engine/intake/evals/tickets/assignments/replies；固定上游许可和重放夹具。
- `plugin/harness/superagent/runtime`：58 个文件，已有 Store、Effects、Outbox、Passes、Settings、Prompts、SourceRegistry、Executor、NativeSessions、Tools、ManagementApi。
- `plugin/harness/superagent/adapter`：Assistant ingress/tools。
- `plugin/harness/superagent/panel`：上游 React 客户端源码、宿主入口、MessageChannel transport 和构建工具链。
- Windows `DesktopSuperAgent`：工作区打开、授权、原消息提交、结果回原对话、`/chief/panel`。
- Android `PhoneWorkspaceControl`：只作为连接电脑的客户端，接收 `superagent-conversation-v1`，任务/面板通过 PC 代理；没有本地 Engine、Ticket store 或 Agent 执行，也不应新增。

现有测试 XML：

- Core：36 项通过。
- Runtime：322 项通过。
- Adapter：28 项通过。
- 新 SuperAgent Desktop/宿主相关：约 105 项通过。
- 旧 `WorkOrderLifecycleContractTest`：10 项失败；这是已废弃模型的测试，不是新 SuperAgent 失败。

### 2.2 已经接通的部分

- `ManagementApi.kt` 已实现上游 25 路 API 路由。
- Panel 已通过 `/chief/panel` 和 iframe/MessageChannel 挂载上游 App，不是另写管理 UI。
- 工作区任务页已读取 SuperAgent workspace 协议；旧任务页不再作为新事实来源。
- Desktop 已有真实 SQLite、模型请求、卡片结果、跨工作区、撤权、取消打开等宿主测试。
- 后台 shell jobs 和子 Agent 已有真实实现：
  - `plugin/harness/agent-company/jvm/src/superagent/SuperAgentShellJobs.kt`
  - `plugin/harness/agent-company/jvm/src/superagent/SuperAgentChildren.kt`
  - `DesktopSuperAgent.kt:152` 已设置 `enableShellJobs = true, enableSubagents = true`
  - `WorkspaceRuntimeHost.stopNativeWork` 已纳入 Runtime 停止屏障

### 2.3 仍不完整，GPT 不要误判为已完成

1. `DesktopSuperAgent.kt:149` 仍保留 `jobs = null, children = null` 作为构造函数参数，但同一构造调用已通过 `enableShellJobs=true` / `enableSubagents=true` 创建真实实现，不能再把这行单独解释为“功能未接通”。仍需补足真实 Desktop 子 Agent、进程树退出和停止确认的端到端证据。
2. `Store` 只接受空库或 schema 11，没有移植上游 schema 10→11 迁移；新库可用，旧 SuperAgent 库兼容性未完成。
3. 当前只安装 Assistant Source；GitHub/Feishu Source 没有真实接通。
4. 旧 WorkOrder/legacy task 生产链仍与新系统并存，尚未完全通过配置隔离；旧测试红灯和旧计数逻辑仍存在。目标是形成 `legacy` / `superagent` 两个并列 harness，由全局配置选择，而不是继续混在同一条生产链里。
5. Android 是纯客户端：不运行本地 SuperAgent runtime，不保存独立 Ticket 事实，只接收结果和代理任务/面板。不要为了“整包”把 Engine、Store 或执行器搬进 Android。
6. `superagent-api-coverage.md` 等早期文档仍写“只有部分 API/管理入口”，已落后于 `ManagementApi.kt` 的 25 路实现；修改时以代码和实际测试为准。
7. 原 panel 已在浏览器中加载并验证部分 API 回放，但还没有完成真实 Desktop/Phone 整条请求链、真实模型/工具副作用和真机安装的最终验收。
8. 现有 Desktop 宿主测试明确启用了 shell jobs，但子 Agent 的 Desktop 端到端用例仍需补齐；真实进程终止、子会话工具限制和父工单结束后撤权是重点验证项。

## 3 Android 启动现象与待诊断事实

本节只记录可核查事实和候选原因，不判断哪一项是根因；由 GPT 通过计时和程序化观测决定。

### 3.1 Application.onCreate 同步构造核心

事实：`platform/android/src/app/ReductionApp.kt:12-17` 在 `Application.onCreate` 中执行 `AppCore.get(this)`，没有显式切换线程。

这表示进程启动路径上存在同步构造；是否构成主要耗时需要实际阶段计时验证。

### 3.2 AppCore 构造链很长

事实：`platform/android/src/app/AppCore.kt:95-157` 和 `:511-563` 顺序构造了大量对象，包括：

- WorkflowPolicy / PromptSources 读配置
- CapabilityPackages / ModelPlugins
- 打开个人库 SQLite
- SettingsRepository / AndroidKeyStore / 加密设置
- CardRepository / HistoryRepository
- DiagnosticLog.configure
- PersonalLog
- ModelGraph、TTS、语音、音频、PushToTalk、WakeWord
- PhoneSync 启动
- writeMemoCard
- spokenCues.prepare
- mediaButtons.start
- launcher skin / appearance

这些调用链中哪些真正阻塞、阻塞多久，需要逐项计时。

### 3.3 DiagnosticLog 初始化包含扫描/恢复路径

事实：`AppCore.kt:154` 构造时调用 `DiagnosticLog.configure`。

`logging/diagnostics/src/DiagnosticLog.kt` 初始化路径包含：

- `recoverInterruptedRecorders()`
- `recoverDamagedSegments()`
- `refreshReferenceIndex()`

代码位置：

- `DiagnosticLog.kt:65-85` 初始化阶段
- `DiagnosticLog.kt:437-478` recovery
- `DiagnosticLog.kt:370-389` refresh index
- `DiagnosticLog.kt:508` scan

当前诊断目录只读观测值：

- `diagnostics/v2`：约 175 MiB
- traces：78 个目录
- `.jsonl` 文件：390 个
- evidence 文件：7988 个

这些事实说明启动路径存在大量潜在诊断文件扫描，但没有实测各阶段耗时，不能据此单独判定根因。

### 3.4 MainActivity 还包含 WebView 和 bridge 构造

事实：`MainActivity.kt:156-195` 顺序执行：

1. 创建 WebView 和 WebSettings
2. 构造 `AppGraph`
3. 安装 JavaScript interfaces
4. `graph.onStartup()` -> `core.connectSavedComputer()`

`AppGraph.kt:32` 再次调用 `AppCore.get`。这些步骤都位于启动路径上，需分别计时。

### 3.5 其他候选耗时来源

以下只作为候选检查项：

- AndroidKeyStore / 设置解密
- personal.sqlite3 打开和迁移
- 模型/插件包扫描
- TTS 资源准备
- PhoneSync / PC 连接初始化
- WebView 初始化与 JS bridge 安装
- 诊断数据目录大小和文件数量

## 4 GPT 诊断与优化候选项（不作结论）

### 4.1 启动阶段计时

建议先增加不影响行为的阶段计时，使用 `SystemClock.elapsedRealtime()` 记录：

```text
Application.onCreate
AppCore构造
DiagnosticLog.configure
SettingsRepository
PersonalLibrary
WebView创建
AppGraph
bridge安装
onStartup
PhoneSync
spokenCues.prepare
writeMemoCard
```

输出到现有 Logs/Diagnostic，并由真实冷启动数据决定后续优化位置。

### 4.2 候选优化点

以下每一项都应由阶段计时或 profile 决定是否采用：

- DiagnosticLog 是否可以在启动时只读取索引、把恢复/损坏扫描放后台
- DiagnosticLog 是否可以有增量索引、扫描预算或 deferred 状态
- AppCore 是否可拆分 Essential / UI / Background 初始化
- 设置解密、个人库打开、插件扫描是否可延迟或复用
- MainActivity 是否可以先显示首屏，再异步 attach bridge
- `connectSavedComputer`、PhoneSync、TTS、Memo 是否能延后到首屏后
- 诊断数据是否需要滚动/归档策略

### 4.3 不预设结论

- 不先假定 DiagnosticLog 是唯一根因。
- 不先删除诊断恢复逻辑或降低数据完整性。
- 不以“看起来慢”替代 Android 冷启动计时。
- 不用全局延迟初始化掩盖必须存在的正确性工作。

### 4.4 SuperAgent 收口任务

- 保持整包移植，不回退到自定义 WorkOrder 或另造任务语义。
- 维持 `enableShellJobs=true` / `enableSubagents=true`，补齐真实 Desktop 子 Agent、进程树终止、父工单结束撤权和停止确认的端到端证据；不要因为构造参数仍写 `null` 就误删已经接好的实现。
- 明确 schema 10 的处理方式：移植迁移，或明确只支持新库/schema 11。
- 只展示真实可用的 Source；Assistant 之外的 GitHub/Feishu 未接通时不得伪成功。
- 用真实 Desktop/Phone 请求链验证 25 路 API、panel 保存/冲突和结果回原对话。
- 手机保持纯客户端：不新增 Android Engine、Ticket store、Assignment 执行或本地 Agent；只保留原消息、代理读取/操作和结果展示。

### 4.5 旧实现暂时保留为并列 legacy harness

不要求现在删除旧任务系统。目标是先把旧实现变成独立、可配置、仍可短期使用的 `legacy` harness，与 SuperAgent 并列，而不是让两套逻辑继续纠缠。

边界：

- Assistant 的提问/派发链只依赖 harness 边界；由全局配置选择 `legacy` 或 `superagent`，生产入口不再直接构造 `AgentRuns` / `AgentWorkflow` / `ChiefOffice` / `StaffDirectory`。
- `legacy` 继续使用自己的 WorkOrder / AgentRuns / AgentWorkflow 和旧数据；`superagent` 使用自己的 Ticket/Assignment/Store。切换 harness 不得把旧任务转换成新 Ticket。
- 两边只共享宿主契约和原始用户消息；`superagent` 不 import 旧任务类，`legacy` 不 import SuperAgent Core。
- 旧任务页只在 `legacy` 下显示旧数据；SuperAgent 任务页只显示 Ticket/Session，不混合旧黄色/绿色计数。
- 旧测试只验证 `legacy` harness，不充当 SuperAgent 门禁；SuperAgent 用新的 Ticket/Assignment 合同测试。
- 旧 harness 可以暂时保留自己的 `plugin/harness/agent-company/src/legacy/`、旧 Chief/Staff/Management 代码和旧 UI；但必须从新路径中隔离，不能再形成“新任务写旧账本”或“旧任务读新 Store”的交叉。

清理时机：

- 只有 SuperAgent 通过真实 Desktop/Phone、模型/工具、卡片、撤权、停止和重启验收后，才删除 `legacy` harness、旧测试、旧任务 UI 和旧任务数据。
- 删除时必须连同生产引用、构建入口和测试注册一起删除，不能只停用或留死代码。
- 在 SuperAgent 验证通过前，不要为了“干净”先删掉仍在使用的 `legacy`；也不要把 `legacy` 作为 SuperAgent 失败的隐式 fallback 混在同一次执行里。

## 5 待验证的验收目标

- Android 冷启动有真实阶段耗时记录，优化前后可比较。
- 启动慢的具体阻塞点由 GPT 用实测数据确认，而不是沿用本文的候选判断。
- 诊断数据完整性和恢复事实不因启动优化被删除或伪造。
- SuperAgent shell jobs / subagents 有真实 Desktop 端到端验证，覆盖进程树退出、子会话工具限制、父工单结束撤权和停止失败。
- schema 10/11 行为有明确测试或明确拒绝路径。
- `legacy` / `superagent` 通过全局配置选择，任一时刻只有一个 harness 拥有当前任务事实；不出现双写、混合计数或隐式 fallback。
- SuperAgent 新测试全绿；`legacy` 旧测试只测试旧 harness，不作为 SuperAgent 门禁。
- 25 路 API 和 panel 经真实 Desktop/Phone 请求链回放，包含 409、撤权、迟到回复和无 Source 能力。
- Android 侧不新增本地 Engine/Ticket store/Agent 执行；手机只保留原消息、代理和展示。
- CARD 表格协议覆盖单格/批量/reconcile，并新增选择、合并/取消合并、行列结构操作；现有合并/跨列拒绝断言必须替换，嵌套表仍明确拒绝。
- 不删除卡片、个人库、聊天、设置。
- 旧任务/工单/待答只备份归档，不进入新系统。
- SuperAgent 验收通过后，再删除 `legacy` harness、旧测试、旧任务 UI 和旧数据；在此之前保持隔离可用。
