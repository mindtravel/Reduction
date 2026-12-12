# SuperAgent Kotlin 移植计划：只保留卡片，重建任务系统

当前整体重构讨论以 [SuperAgent Kotlin 整体重构设计（评审稿）](superagent-rebuild-design.md) 为入口。用户已要求先写文档、尽量直接沿用上游，不能照搬的依赖明确报告；下文继续作为历史方案，不是实施授权。

**状态：原方案留档；2026-11-30 用户已明确以公开 SuperAgent 为准，不在架构上创新。**  
**结论：采用 C 方案——Kotlin 移植 SuperAgent 核心，不换 TypeScript，不引入 Node sidecar。**

**实施前先读[评估和测试交接](../../../../../dev/checks/plugin/harness/superagent/README.md)。** 下文仍保留早期方案，其中 accept-many、协调 Ticket、依赖图、强制 Chief 验收、核心 STALE 和复用旧 ChiefTickets 状态存储等条款已被最新决定取代，不作为实施和验收要求。仅适配 Assistant（含语音）、模型、工具、日志；固定上游提交和行为测试见交接说明。

本文替代此前 `WorkOrder / RequirementsRevision / DeliveryDocument` 的复杂设计。任务和旧工单不再保留；卡片是唯一需要保留的业务资产。旧任务数据只备份，不迁移语义，不进入新系统。

## 1 目标与非目标

### 目标

1. 用 SuperAgent 的 `Ticket / Assignment / Report` 重建任务系统。
2. Assistant 作为用户和每个工作区 Chief 之间的通信层。
3. 每个工作区一个 SuperAgent Engine；Chief 是该工作区的 Eval/编排者，Staff 是 Executor。
4. 保留现有卡片、个人库、设置、聊天、Windows/Android 原生工具链。
5. 支持一个用户请求拆成多个可并行 Ticket；有依赖的综合工作作为后续 Ticket。
6. Assignment `running` 必须有 lease/heartbeat/deadline；没有活性就变 stale，不能继续闪棕色点。
7. 旧任务/工单/待答只备份归档，不迁移，不进入当前列表。

### 非目标

- 不整体迁移到 TypeScript。
- 不引入常驻 Node 服务。
- 不移植官方 GitHub/Feishu Source、DSH Harness、官方 Panel。
- 不保留旧 `WorkOrder / RequirementsRevision / DeliveryDocument` 模型。
- 不在本次改造中重做卡片数据、个人库或聊天历史。
- 不恢复发布流程；发布优化另行处理。

## 2 保留与丢弃

### 保留

- 卡片正文、卡片版本、卡片历史、卡片附件、卡片权限。
- 个人库、设置、聊天记录、手机配对、音频/桌面原生能力。
- 现有工具注册、Shell、文件、诊断、回执和安全边界。
- Windows/Android 的 Kotlin 宿主。

### 丢弃

- 旧工作区任务列表及计数。
- 旧 ticket、work order、待答问题、执行历史。
- 旧 `WorkOrder`/`RequirementDocument` 设计。
- 旧 `StaffDirectory` 混合 legacy AgentRuns 和 ticket 的目录统计。

### 数据处置

- 备份 `workspace-chiefs/tickets.sqlite3`、`work-orders.sqlite3`、`management/management.sqlite3` 及相关 reports。
- 备份后从当前运行路径移走，不加载、不迁移。
- 卡片库、卡片历史、个人库不进入备份弃用范围。
- 旧待答问题随任务数据归档；仍有效的用户决定如需保留，只能人工整理成卡片或新工单，不能自动迁移。
- 新 Ticket store 使用新的 schema/namespace，从空库开始。

## 3 领域模型

采用官方 SuperAgent 的核心对象，不新增 WorkOrder 领域。

### Trigger

- 用户消息、补充、纠正、继续、手机转发都成为 Trigger。
- Trigger 不可变，带 source、thread、actor、human、text、origin message id、time。
- 同一 Trigger 重放幂等。

### Thread

- 对话或工作线程。
- 后续消息通过 Thread/Subscription 进入原 Ticket，不重新决定是否建单。
- 并行 Ticket 的 follow-up 必须路由到协调 Ticket，不能广播后重复处理。

### Ticket（用户可见的“工单”）

- 授权工作的单位。
- 标题由 Chief/Eval 创建，稳定，用户只读。
- 有 `open / ended`，可被后续消息恢复。
- 拥有 Assignment、Inputs、Report、Channel/Thread 订阅。
- Ticket 不保留需求文档版本系统；后续消息作为 Input 追加。

### Assignment（派工/执行）

- Ticket 和一个 Executor 的绑定。
- `pending / running / ended`，与 Ticket 状态独立。
- 一个 Ticket 可有多次 Assignment（重试、换 Executor、后续阶段）。
- Assignment 是 running 活性判断的对象。

### Report

- `progress / waiting / ready / blocked / failed / dropped`。
- Staff 只报告 Assignment 结果和证据，不自行结束 Ticket。
- Chief 验收 `ready`；`blocked/failed` 进入待处理，不伪装成 running。

### Stage

- Ticket stage 由等待对象决定：人等、工作、idle、ended。
- `queued` 只能是内部调度状态，不能作为用户可见任务。

## 4 工作区、Assistant、Chief、Staff

### 每个工作区一个 Engine

```text
Workspace (Chief)
  -> SuperAgent Engine
     -> Ticket store
     -> Eval / Decision
     -> Assignments
     -> Staff Executor
```

不把多个工作区塞进一个 Engine。互不影响的 Ticket、Assignment、并发槽和恢复都在工作区内部完成。

### Assistant

Assistant 是额外的通信层，不是第二个 Chief。

职责：

- 读取各工作区的摘要，选择 Chief。
- 把用户消息作为显式 Trigger 提交给 Chief 的 Assistant Source。
- 不确定时问用户；不猜内部 Ticket/Assignment。
- 接收 Chief 的 Report/通知，汇总回答和语音摘要。
- 不直接创建 Ticket、不派 Assignment、不执行 Staff 工具。

### Assistant Source/Channel

新增一个正式 Source，而不是直接调用 Chief 内部 API：

- 入站：用户消息 -> Trigger，带 conversation/thread/message identity。
- 出站：Chief 的问答、进度、交付 -> 回到原对话。
- Assistant Source 的 actor 是真实用户；Chief 不能伪造。
- 消息的 Thread 用于后续订阅和续接。

### Chief

- 读取 Trigger 和当前工作区 Ticket。
- 决定 accept / ignore / stop / 需要澄清。
- 命名 Ticket，决定并行拆分，创建 Assignment。
- 验收 Report，结束/重开 Ticket。
- 维护工作区摘要供 Assistant 路由。

### Staff / Executor

- 复用现有 Staff 执行链、工具注册、卡片、文件、Shell、权限。
- 实现 SuperAgent 的 Executor 端口：start / deliver / stop / report。
- 不重写卡片和权限系统。
- Assignment 终止前必须确认资源退出；真实副作用回执保留。

## 5 并行拆分

**工单拆分按并行边界，不按消息数量或标题相似。**

一个用户请求可以由 Chief 生成：

```text
Ticket A：分析论文 A
Ticket B：分析论文 B
Ticket C：对比 A/B 并写提纲，依赖 A、B
```

- A、B 独立 -> 两个 Ticket，可并行 Assignment。
- C 依赖 A、B -> C 等 A、B 完成后派发。
- 同一 Thread 的后续反馈：
  - 只有一个 Ticket 时直接进入该 Ticket；
  - 有多个并行 Ticket 时进入协调 Ticket，由 Chief 决定更新/停止哪些子 Ticket，不能广播给所有 Ticket 重复执行。

实现上需要：

- accept 可一次创建多个 Ticket（accept many），或 Chief 通过多个显式 Trigger 创建；
- 每个 Ticket 有 parent/coordinator 关系（若来自同一并行批次）；
- Thread 只订阅协调 Ticket；子 Ticket 不重复订阅 follow-up；
- 子 Ticket 结果回到协调 Ticket。

## 6 状态、活性和 UI

### Ticket 状态

```text
open: planning / working / needs_user / review
ended: completed / cancelled / stopped
```

用户可见状态：

- 规划中
- 执行中
- 待用户
- 待验收
- 已完成
- 已取消/已停止

不存在用户可见 queued Ticket。

### Assignment 活性

Assignment 保存：

- createdAt / startedAt / endedAt
- lastHeartbeatAt / lastProgressAt
- deadlineAt / totalDeadlineAt
- report state
- executor identity / generation

规则：

- running + 租约过期 → STALE，不继续棕色动画。
- 无有效进展 → stalled；重复同一工具失败 → 熔断。
- 总 deadline → 停止并报告失败/待处理。
- 旧代心跳/结果不能续租或覆盖新 Assignment。
- 停止/取消必须等待真实退出；未确认退出不能标 CLOSED。

### UI

本次不保留旧任务列表计数，也不做复杂工单投影。

- 隐藏/停用旧工作区任务计数。
- 不在 UI 直接读 raw ticket.status。
- 新 UI 只显示 Ticket 列表；Assignment/历史放详情。
- 卡片、聊天、设置继续现有 UI。
- 计数必须来自当前 Ticket 快照；旧 AgentRuns/历史不得混入。

## 7 Staff/Executor 适配

新增最小 Executor 端口：

```kotlin
interface SuperAgentExecutor {
    fun start(ticket: Ticket, assignment: Assignment)
    fun deliver(ticket: Ticket, assignment: Assignment, inputs: List<TicketInput>)
    fun stop(ticket: Ticket, assignment: Assignment, reason: String)
    fun report(ticketId: String, assignmentId: String, report: WorkerReport)
}
```

实现调用现有 Staff/ChiefOffice 执行链：

- 现有节点/工具/卡片/文件/Shell 继续使用。
- Assignment 绑定 ticketId + assignmentId + generation。
- 工具权限仍由现有宿主校验，不能由 SuperAgent 模型自报。
- 卡片操作仍走现有卡片工具和回执。
- 旧 `ChiefTickets` 只作为执行适配/历史，不再作为用户任务真值。

## 8 代码改造范围

### 新增（Kotlin）

- `runtime/api` 或 agent-company 领域包：
  - `Trigger`
  - `ThreadRef`
  - `Ticket`
  - `Assignment`
  - `TicketInput`
  - `Report`
  - `TicketStage`
  - `TicketStore`
  - `SuperAgentEngine`
  - `SuperAgentExecutor`
- Assistant Source/Channel：
  - 用户消息 -> Trigger
  - Chief 报告 -> 原对话
- 每个工作区 Engine 装配。
- Assignment lease/heartbeat/deadline。

### 修改

- `ChiefOffice`：从“直接创建 ChiefTickets”改为 SuperAgent Engine 的 Chief/Executor 适配。
- `ChiefTickets`：作为 Assignment/Ticket 存储适配，或逐步替换为新的 TicketStore。
- `AssistantTools.send_request`：不再直接提交 ticket，改为提交 Assistant Trigger。
- `TaskManagementTools`：改为 Ticket 级操作，不暴露内部 ticket/attempt 编号。
- `StaffDirectory`：旧任务指标停用；卡片/聊天/设置保留。

### 删除/停用

- `WorkOrder / RequirementsRevision / DeliveryDocument` 设计文档和未实现类型。
- 旧任务列表计数。
- 旧待答/工单数据加载路径。
- `send_request -> submit ticket` 旧链路。

## 9 测试计划

### 领域/合同测试

1. 一个显式 Trigger 创建一个或多个 Ticket；没有可见 queued。
2. 两个独立论文分析创建两个 Ticket，可并行 Assignment。
3. 依赖综合 Ticket 等 A/B 完成。
4. 同一 Thread 的后续消息进入协调 Ticket，不创建重复 Ticket。
5. 同一 Trigger 重放幂等。
6. Assignment pending/running/ended 与 Ticket 状态独立。
7. Report `ready` 进入 review/验收，`blocked/failed` 进入待用户/待处理。
8. 无 heartbeat 的 Assignment 变 stale；UI 不再 running。
9. 总 deadline/重复工具失败熔断。
10. 停止后必须确认执行退出；旧结果不覆盖新 Ticket。
11. Staff 只通过现有工具执行，权限不能由模型自报。
12. 卡片操作在 Assignment 中仍使用现有卡片工具/回执。
13. 旧任务 DB 不加载；卡片/个人库不受影响。
14. 旧数据备份存在，新 Ticket store 从空开始。

### 对照测试

- 用官方 `dsh-superagent` 的 `model.ts / tickets.ts / assignments.ts / stage.ts` 行为作为 oracle。
- 不把官方 Node 运行时放进生产；只在开发机做行为对照。
- 现有 `WorkOrderLifecycleContractTest` 需要收缩/替换为 SuperAgent Ticket 合同，不能把需求文档模型当正式验收。

## 10 实施阶段

### 阶段 0：冻结与备份

- 冻结“只保留卡片”的范围。
- 备份旧任务/工单/待答 DB 和 reports。
- 记录备份路径、大小、SHA-256。
- 不删除原始数据，先移出当前运行路径。

### 阶段 1：Kotlin 领域核心

- 实现 Trigger/Thread/Ticket/Assignment/Report/Stage。
- 实现 TicketStore 和内存合同测试。
- 不接生产入口。

### 阶段 2：Engine

- 实现 accept/ignore/stop、创建 Ticket、Assignment、Report、验收。
- 实现多 Ticket accept 和 parent/coordinator。
- 实现 lease/heartbeat/deadline/stale。

### 阶段 3：Assistant Source

- 用户消息 -> Trigger。
- Chief 报告 -> 原对话。
- Assistant 读工作区摘要，不直接建 Ticket。

### 阶段 4：Staff Executor

- 接现有 Staff 执行链和工具。
- 卡片操作回归。
- 停止/恢复/重启路径。

### 阶段 5：旧数据清理

- 确认旧任务不再被加载。
- 使用 Reduction 管理操作归档/清理旧 ticket、待答、积压。
- 只保留卡片、个人库、聊天、设置。
- 汇报实际清理数量和备份位置。

## 11 验收标准

- `Ticket / Assignment / Report / Stage` 合同测试全绿。
- 并行论文分析能生成多个 Ticket 并同时执行。
- 依赖综合 Ticket 正确等待。
- 后续反馈不新建重复 Ticket。
- running 无心跳会变 stale，UI 不再闪棕色。
- Staff 工具和卡片权限测试不回归。
- 旧任务数据不被加载；卡片库完整。
- 旧数据清理有备份和实际回执。
- 不修改旧测试来掩盖失败；新增测试要能精确复现错误。

## 12 不做什么

- 不移植 TS 主运行时。
- 不引入 Node sidecar。
- 不保留旧 WorkOrder/需求文档模型。
- 不迁移旧任务语义。
- 不把卡片数据绑定到 Ticket 生命周期；卡片是独立资产。
- 不把 UI 计数继续建在 legacy AgentRuns + ticket status 上。
- 不发布，不安装，不触碰真实 promote。

