# GPT 实施交接：工单/执行模型重构

**用途：** 给 GPT 一份可直接执行的完整需求、现状诊断、目标方案、测试先行要求和实施顺序。  
**状态：** 设计冻结，生产实现未开始。已有测试全部为 RED，这是预期的 test-first 状态。  
**不要与发布优化、Windows relay、RP00–RP07 混在一起处理。**

## 1. 用户要求（按原意整理）

用户认为现在 Chief 完成任务的方式与预期差距很大。明确要求：

1. **一件事应该是一张工单，不是一个用户消息一张任务。**
2. 工单名称是稳定的大标题，用于复用；工单里面实际要做的事情可以由 Chief 经常调整。
3. 用户补充、纠正、继续时，更新原工单，保留标题；不要新建语义重复的工单。
4. 用户只说“继续/再改一下/不是这个意思”时，由 Chief 自己判断对应哪张工单，不要让用户操作内部 ticket/ref。
5. 如果确实无法判断，才由 Assistant 问用户一句；不能留下用户可见的 queued 请求。
6. 工单标题由 Chief 创建、命名并复用；用户能看到标题，但不能改名。
7. Assistant 的职责是转述和明确用户意图；不确定时回问用户。
8. Chief 拿到明确意图后，把任务拆成工单，让 Staff 完成，验收并返回详细结果；Assistant 总结回答和语音摘要。
9. 任务列表最终只展示工单，执行状态挂在工单下面；不把每次执行当独立任务。
10. `task_manage/task_list` 保留，但改成工单级接口，不再要求 Chief 猜 ticket 编号。
11. 旧执行怎么停止、回滚或保留，由 Chief 编排决定，harness 不要过度约束；但旧回执和真实副作用必须保留。
12. 最后用 Reduction 自己清理旧的工单、待答和积压任务；保留历史回执，不物理删除。
13. 工作区选择：Assistant 读 Chief 维护的工作区内容摘要；摘要能判断就用，判断不了才问用户。
14. 不允许 Assistant 直接把长执行说明塞进工单 goal；goal、验收、限制要分开。

## 2. 现状与证据

### 2.1 用户截图里的两张工单

数据库 `tickets.sqlite3` 中：

- `d95493f5…`：goal=`目标：清理 HIAS_stuff 的积压任务…`，`status=queued`，`nodes=[]`，无 `orderId`。
- `f786a63d…`：goal=`任务：盘点并精简本工作区…`，`status=queued`，`nodes=[]`，无 `orderId`。

两者：

- origin 不同：`e56f3777…` 和 `d0111eb3…`
- intake request 不同：`27806db5…` 和 `3a1f8b3e…`
- 都是 `diagnosticExternalOrigin=true`
- 都没有 `parentTicket`

结论：它们是两次独立的 Assistant 委派，不是 Chief 的合理拆分，也没有进入 Chief 规划。

### 2.2 日志中的原始用户输入

诊断 trace：

- `e56f3777…` 原始输入：`积压任务几乎可以全部清理的`
- `d0111eb3…` 原始输入：`的确在精简了，你把别的工作区一起精简了`

工单 goal 远长于用户原话，说明 Assistant 模型扩写了 goal；不是 Chief 拼接。

### 2.3 代码根因

- `plugin/standard/chat/src/tools/AssistantTools.kt:34-50`
  - `send_request` 只有 `chief` 参数是回复引用时才设置 `parentTicket`。
  - 普通消息直接进入 `chief.executeWithOutcome(...)`，创建新 ticket。
- `plugin/harness/agent-company/src/engine/DelegateTaskTool.kt:159-177`
  - 去重 identity = `messageId + canonical handoff`。
  - 不同用户消息必然生成不同 request，不会做语义合并。
- `runtime/api/src/workflow/WorkspaceHandoff.kt`
  - 已有 `intentQuote / acceptance / constraints`。
  - 当前模型把长说明都写进 `goal`，没有正确使用这些字段。
- `plugin/harness/agent-company/jvm/src/chief/ChiefTickets.kt`
  - ticket 同时承担用户可见任务和执行尝试。
  - `submit` 生成 queued ticket；`queued` 会显示给用户。
- `plugin/harness/agent-company/jvm/src/management/TaskManagementTools.kt`
  - 管理工具要求 `task_list/task_read` 的宿主引用。
  - 日志反复报：
    `请使用 task_list/task_read 返回的宿主引用，不能使用标题或自行编号`
  - Chief 反复用标题/自编号，说明工具引用模型不匹配。

### 2.4 现有可用基础

不要重写全部系统。已有：

- `plugin/harness/agent-company/src/domain/WorkOrders.kt`
  - `delivery_order`：项目、标题、交付物、验收、topic、stage。
  - 成员、order evidence、byTitle、rows、applyProgress 等。
  - 这是最接近 WorkOrder 的持久化基础。
- `plugin/harness/agent-company/jvm/src/chief/ChiefTickets.kt`
  - ticket、节点、epoch、attempt、工具回执。
  - 这是最接近 Execution 的持久化基础。

目标是把职责补清楚，不是再造一套数据库。

## 3. 目标模型

### 3.1 两个聚合

**WorkOrder（用户可见）**

- 稳定 ID、project、title
- state、revision
- 当前 goal、acceptance、constraints
- execution 列表
- pending questions 计数

**Execution（工单内部）**

- ID、workOrderId、revision
- state
- nodes/epoch/attempt/Staff 工作
- supersededBy、receipts、result

用户只操作/看到 WorkOrder。Execution 只在工单详情内部可见。

### 3.2 建议类型

纯领域类型放在不依赖 UI/平台的模块中；建议 `runtime/api/src/workorder/`，或 `plugin/harness/agent-company/src/domain/workorder/`。不要放 Android/Windows UI。

```kotlin
@JvmInline value class WorkOrderId(val value: String)
@JvmInline value class ExecutionId(val value: String)
data class WorkOrderRevision(val value: Long)

enum class WorkOrderState { PLANNING, RUNNING, NEEDS_USER, REVIEW, DONE, CANCELLED }
enum class ExecutionState { PLANNING, RUNNING, STOPPED, SUPERSEDED, FAILED, RETURNED, ACCEPTED }

data class Intent(
    val workspaceHint: String?,
    val quote: String,
    val acceptance: String,
    val constraints: String,
    val originId: String,
    val originAt: Long
)

data class WorkOrder(
    val id: WorkOrderId,
    val project: String,
    val title: String,
    val state: WorkOrderState,
    val revision: WorkOrderRevision,
    val goal: String,
    val acceptance: String,
    val constraints: String,
    val executions: List<ExecutionId>
)

data class Execution(
    val id: ExecutionId,
    val workOrderId: WorkOrderId,
    val revision: WorkOrderRevision,
    val state: ExecutionState,
    val requirements: String,
    val supersededBy: ExecutionId?,
    val receipt: String?
)
```

`Intent.quote` 必须是用户原话或可核对节选；`acceptance`/`constraints` 单独保存，不合并进 `goal`。

### 3.3 入口结果

```kotlin
sealed interface IntakeOutcome {
    data class Created(val order: WorkOrderId, val execution: ExecutionId) : IntakeOutcome
    data class Updated(val order: WorkOrderId, val execution: ExecutionId) : IntakeOutcome
    data class NeedsUser(val question: String) : IntakeOutcome
    data class Rejected(val reason: String) : IntakeOutcome
    data class Replayed(val order: WorkOrderId, val execution: ExecutionId) : IntakeOutcome
}
```

`NeedsUser` 不创建 WorkOrder，也不创建 Execution。

### 3.4 端口

```kotlin
interface WorkOrderIntake {
    fun submit(intent: Intent): IntakeOutcome
}

interface WorkOrderPort {
    fun resolveWorkspace(hint: String?, summary: String?): String?
    fun findReusable(project: String, intent: Intent): WorkOrder?
    fun createOrder(project: String, intent: Intent, title: String): WorkOrder
    fun revise(order: WorkOrderId, intent: Intent): WorkOrder
    fun startExecution(order: WorkOrderId, revision: WorkOrderRevision): Execution
    fun stopExecution(execution: ExecutionId, reason: String): Execution
    fun list(project: String): List<WorkOrder>
    fun executions(order: WorkOrderId): List<Execution>
}
```

约束：

- Assistant 只依赖 `WorkOrderIntake`，不能直接调用 `ChiefTickets.submit`。
- `findReusable` 由 Chief 工单服务实现；Assistant 不能用标题硬匹配。
- `revise` 不改标题；标题只由 Chief 创建/迁移写入。
- `stopExecution` 必须保留旧回执和实际副作用；`FAILED + COMMITTED` 合法。
- `startExecution` 必须在 revision 更新后调用。

## 4. 入口流程

```text
用户消息
  -> Assistant 读取工作区摘要，形成 Intent
       quote = 用户原话
       acceptance/constraints = 用户明确要求
       不自行扩写成长执行说明
  -> WorkOrderIntake.submit(intent)
       -> 工作区不明确且摘要不足：NeedsUser(question)
       -> 重放同一 origin：Replayed
       -> 找到可复用 WorkOrder：
            revise(order, intent)
            Chief 决定旧执行 stop/supersede
            startExecution(order, new revision)
       -> 找不到且意图明确：
            Chief 命名 title
            createOrder + startExecution
       -> 意图模糊：
            NeedsUser(question)，不创建
  -> Staff 执行
  -> Chief 验收
  -> Assistant 汇总回答/语音摘要
```

硬性规则：

- Intake 完成后，任务列表只能看到 WorkOrder；不能出现无主 queued request。
- 同一 origin 幂等；不能用随机 id 绕过。
- 用户不传工作区时，Assistant 先读摘要；摘要不足才问用户。
- Chief 处理内部工单/ref 判断；用户不感知内部 ticket/attempt。

## 5. 状态与列表

### 5.1 WorkOrder 状态

- `PLANNING`：Chief 已领取，正在决定复用/拆分/节点。
- `RUNNING`：有执行正在运行。
- `NEEDS_USER`：Chief 需要用户事实、选择或授权。
- `REVIEW`：执行结束，等待验收。
- `DONE`：验收完成。
- `CANCELLED`：明确取消；历史执行保留。

Intake 没有用户可见状态。内部 received/claimed 只用于调度，不进入列表。

### 5.2 Execution 状态

- `PLANNING`
- `RUNNING`
- `STOPPED`：Chief 停止
- `SUPERSEDED`：被同一工单新 revision 取代
- `FAILED`
- `RETURNED`
- `ACCEPTED`

`FAILED + COMMITTED` 合法：副作用已发生但结果不交付。执行记录必须区分 effect 事实与结果可见性。

### 5.3 列表形态

```text
HIAS_stuff · 清理积压任务
  待规划 / 执行中 / 待验收 / 已完成
  最近执行摘要，待答数
  展开：旧执行历史（internal）
```

- 只列 WorkOrder。
- execution 不单独成为任务。
- 旧 queued ticket 迁移前可先隐藏；迁移后附着到工单或归档。

## 6. 现有实现如何适配

不要新建第二套 WorkOrder 数据库，也不要新建第二套权限表。

1. `WorkOrders` 扩展为 WorkOrder repository：生命周期状态、revision、当前执行、superseded 关系。
2. `ChiefTickets` 增加 `workOrderId`/`orderId` 必填关联和新 revision 语义；`queued` 仅作为内部 execution 状态。
3. 新增 `WorkOrderService` 适配器组合两者，实现 `WorkOrderPort`。
4. `AssistantTools.send_request` 改为 `WorkOrderIntake.submit(intent)`，不直接建 ticket。
5. `ChiefOffice` intake 负责工单复用、命名、停止旧执行和调度。
6. `TaskManagementTools` 改为 WorkOrder ref/revision，不再用 ticket 编号。
7. 旧数据迁移：先只读归并；没有安全归属的 ticket 归档为历史，不删除回执。

## 7. 迁移与清理

目标：最后用 Reduction 自己清理旧工单、待答和积压任务。

原则：

- 不物理删除历史；旧 ticket、问题、回执保留。
- 先按 project/title/origin/active execution 归并到 WorkOrder。
- 无法安全归并的标为 `legacy/unattached`，从当前任务列表隐藏。
- 旧待答：仍有效的归到 WorkOrder；失效/过期通过管理操作归档，保留原文。
- 每次迁移写 operationId、目标、旧引用、新引用、结果；支持重放。
- 清理完成后任务列表只保留当前 WorkOrder 和其执行状态。

用户截图两张 HIAS_stuff 工单的目标：

- 保留两张旧 ticket 作为历史 execution。
- 合并到一个稳定 WorkOrder 标题下。
- 不删除任何回执。
- 新流程不得再产生同类孤立 queued ticket。

## 8. 测试先行

设计冻结后先写测试，再实现。已有测试（当前 RED）：

- `plugin/harness/agent-company/jvm/test/workorder/WorkOrderLifecycleContractDriver.kt`
- `plugin/harness/agent-company/jvm/test/workorder/WorkOrderLifecycleContractTest.kt`

当前 10 个测试全部失败，原因：

```text
UNIMPLEMENTED_DRIVER
```

这是预期的 test-first 状态，不是产品行为通过。

测试覆盖：

- WO01 首次明确意图创建一个 WorkOrder + Execution，不出现可见 queued。
- WO02 反馈更新同一 WorkOrder，标题/ID 稳定，旧执行停止/superseded，回执保留。
- WO03 明确新目标创建第二张工单。
- WO04 模糊消息返回 NeedsUser，不创建工单。
- WO05 同 origin 重放幂等。
- WO06 列表只返回 WorkOrder，execution 作为子项。
- WO07 用户不能改名。
- WO08 工作区摘要可选，摘要不足才问。
- WO09 管理工具不接受标题冒充引用。
- WO10 旧 ticket/待答/积压清理保留回执，列表只保留有效 WorkOrder。

实现后必须让这些测试全绿，并保留旧 management/cancellation/tool-access 测试。

## 9. 实施顺序（只改抽象优先）

### Checkpoint A：只改抽象

- 新增纯类型、端口、`IntakeOutcome`、WorkOrder/Execution 状态。
- 不接数据库、不改 UI、不改真实入口。
- 把测试 SPI 指向新端口；`ProductionWorkOrderLifecycleDriver` 仍可明确未实现或接临时 adapter。
- 验收：编译通过；抽象合同测试可运行；旧测试不回归。

### Checkpoint B：存储适配

- `WorkOrders` ↔ WorkOrder，`ChiefTickets` ↔ Execution。
- 增加 `workOrderId`、revision、supersededBy。
- 迁移只读校验。
- 验收：领域/迁移测试全绿。

### Checkpoint C：入口切换

- Assistant `send_request` 改走 `WorkOrderIntake`。
- Chief intake 负责复用/命名/停止旧执行。
- 删除顶层 queued 可见路径。
- 验收：WO01–WO09。

### Checkpoint D：列表与清理

- 任务列表按 WorkOrder 聚合。
- task_manage 工单级引用。
- Reduction 执行旧 HIAS_stuff 工单、待答、积压清理。
- 验收：WO10 + 实际清理回执。

## 10. 禁止事项

- 不要新建第二套 WorkOrder 数据库或第二套权限表。
- 不要让 Assistant 直接创建 ticket。
- 不要让 Chief 用标题冒充宿主引用。
- 不要把用户补充当成新工单。
- 不要删除旧 ticket/问题/回执来“清理”。
- 不要把 `queued` 作为用户可见状态保留。
- 不要用长 goal 替代明确意图；不要把验收/限制混进 goal。

## 11. 给 GPT 的执行要求

1. 先阅读本文和配套测试。
2. 只做 Checkpoint A 时，不改生产入口、不改数据库、不改 UI。
3. 抽象稳定后再做 B/C/D。
4. 每步先跑测试，报告真实 exit code、失败项和证据。
5. 不要改旧测试来变绿；只允许新增测试和适配新端口。
6. 最后清理旧数据必须通过 Reduction 的管理操作，保留 operationId 和回执。
7. 不要发布、不要安装、不要触碰真实 promote 或用户库。

