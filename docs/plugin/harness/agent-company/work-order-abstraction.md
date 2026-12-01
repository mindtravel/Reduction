# WorkOrder / Execution 抽象与实施交接

**状态：设计冻结，尚未实现。** 本文给实现方（GPT/DeepSeek）一份可直接执行的抽象方案。先改抽象，再改存储适配和入口，最后用 Reduction 自己清理旧工单、待答和积压任务。

## 1. 背景与已确认问题

当前任务系统把两件事混在同一个 `ChiefTickets` ticket 里：

- 用户看到的“工单/任务”
- Chief 的一次具体执行

实际日志和代码证据：

- 用户原话 `积压任务几乎可以全部清理的` 和 `的确在精简了，你把别的工作区一起精简了` 被创建成两张独立顶层 ticket。
- 两张 ticket 都是 `status=queued`、`epoch=0`、`nodes=[]`，没有 `orderId`、没有 `parentTicket`。
- `AssistantTools.send_request` 只有 `chief` 参数是回复引用时才设置 `parentTicket`；普通反馈直接新建 ticket。
- `DelegateTaskTool` 的去重键是 `messageId + 完整 handoff`，不同用户消息不会语义合并。
- 工单里的长目标不是 Chief 拼的，是 Assistant 模型扩写后写入 `goal`；`WorkspaceHandoff` 的 `intentQuote/acceptance/constraints` 没有被正确使用。
- `task_manage` 日志反复报：`请使用 task_list/task_read 返回的宿主引用，不能使用标题或自行编号`。说明管理工具引用模型与 Chief 的使用方式不匹配。

## 2. 产品决定（用户已确认）

1. **工单标题稳定**。用户只看到工单标题，不能改名。
2. **Chief 创建并复用标题**。标题是 Chief 内部命名和复用依据，不是执行授权。
3. **用户补充、纠正、继续**：更新原工单，保留标题。
4. **旧执行怎么处理由 Chief 决定**。Harness 不要过度约束；但旧回执和已发生副作用必须如实保留。
5. **模糊消息由 Chief 自己判断**，不要让用户感知内部 ticket/ref。只有真正无法判断时才由 Assistant 问用户一句。
6. **不能存在用户可见的 queued 请求**。请求要么被某个 Chief 领取并转成工单/执行，要么立即转成向用户的澄清问题。
7. **任务列表只展示工单**，执行状态挂在工单下；不把每次 execution 当独立任务。
8. Assistant 选择工作区时读取 **Chief 维护的工作区内容摘要**；摘要不足或冲突时才问用户。
9. `task_manage/task_list` 保留，但改成 **工单级接口**，不要求模型猜内部 ticket 编号。
10. 最后用 Reduction 自己清理旧工单、待答和积压任务；历史回执不能丢。

## 3. 目标领域模型

### 3.1 两个聚合

```text
WorkOrder（工单，用户可见）
  id / project / title / state / revision
  current requirements: goal, acceptance, constraints
  executions: [ExecutionId]
  pendingQuestions: count

Execution（执行，工单内部）
  id / workOrderId / revision / state
  nodes / epoch / attempt / staff work
  supersededBy / receipts / result
```

**WorkOrder 是产品对象；Execution 是运行对象。** 用户不直接操作 Execution。

### 3.2 建议类型

纯领域类型放在不依赖 UI/平台的模块中（优先 `runtime/api/src/workorder/`，或 `plugin/harness/agent-company/src/domain/workorder/`；不要放 Android/Windows UI）：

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

`NeedsUser` 不创建工单，也不创建执行。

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

- `findReusable` 由 Chief 的工单服务实现；不能在 Assistant 层用标题硬匹配。
- `stopExecution` 必须保存旧回执和实际副作用，不能把已提交的 effect 改成 `NOT_STARTED`。
- `startExecution` 只在工单 revision 更新后调用。
- 标题只由 `createOrder`/Chief 迁移逻辑写入；`revise` 不改标题。

## 4. 入口流程

```text
用户消息
  -> Assistant 读取工作区摘要，形成 Intent
       quote = 用户原话
       acceptance/constraints = 用户明确要求；不自行扩写成长执行说明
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
  -> Assistant 汇总回答/语音
```

硬性规则：

- Assistant **不能**直接调用 `ChiefTickets.submit` 创建顶层 ticket。
- Intake 完成后，任务列表只能看到 WorkOrder；不能出现无主的 queued request。
- 同一 origin 必须幂等；不能用 `runId` 或随机 id 绕过。
- 用户不传工作区时，Assistant 先读摘要；摘要无法决定才问用户。

## 5. 状态与列表

### 5.1 工单状态

- `PLANNING`：Chief 已领取，正在决定复用/拆分/节点。
- `RUNNING`：有执行在运行。
- `NEEDS_USER`：Chief 需要用户事实/选择/授权。
- `REVIEW`：执行结束，等待验收。
- `DONE`：验收完成。
- `CANCELLED`：明确取消；历史执行保留。

Intake 没有用户可见状态。内部 `received/claimed` 仅用于调度，不进入列表。

### 5.2 执行状态

执行内部至少有：

- `PLANNING`
- `RUNNING`
- `STOPPED`：被 Chief 停止，资源按实际情况处理
- `SUPERSEDED`：被同一工单的新 revision 取代
- `FAILED`
- `RETURNED`
- `ACCEPTED`

`FAILED + COMMITTED` 合法：副作用已发生但结果不交付。执行记录必须区分“effect 事实”和“结果是否可见”，不能只靠 state 推断。

### 5.3 列表

```text
HIAS_stuff · 清理积压任务
  待规划 / 执行中 / 待验收 / 已完成
  最近执行摘要，待答数
  展开：旧执行历史（internal）
```

- 只列 WorkOrder。
- execution 不单独成为任务。
- 旧 `queued` ticket 迁移前可以先隐藏；迁移后附着到工单或归档。

## 6. 现有实现如何适配

**不要重写存储，不要新建第二套 WorkOrder 数据库。**

已存在：

- `plugin/harness/agent-company/src/domain/WorkOrders.kt`：已有 `delivery_order`、标题、交付物、验收、成员、回执，最接近 WorkOrder。
- `plugin/harness/agent-company/jvm/src/chief/ChiefTickets.kt`：已有 ticket、节点、epoch、执行回执，适合作为 Execution。

建议：

1. `WorkOrders` 扩展为 WorkOrder repository：增加生命周期状态、revision、当前执行、superseded 关系。
2. `ChiefTickets` 增加 `workOrderId`/`orderId` 必填关联和新 revision 语义；`queued` 仅作为内部 execution 状态。
3. 新 `WorkOrderService` 适配器组合两者，实现 `WorkOrderPort`。
4. `AssistantTools.send_request` 改为 `WorkOrderIntake.submit(intent)`，不直接建 ticket。
5. `ChiefOffice` intake 负责工单复用、命名、停止旧执行和调度。
6. `TaskManagementTools` 用 WorkOrder ref/revision，不再用 ticket 编号。
7. 旧数据迁移：先只读归并；没有安全归属的 ticket 归档为历史，不删除回执。

## 7. 迁移与清理

目标：最后让 Reduction 自己清理旧工单、待答和积压任务。

原则：

- 不物理删除历史；旧 ticket、问题、回执保留。
- 先按 project/title/origin/active execution 归并到 WorkOrder。
- 无法安全归并的标为 `legacy/unattached`，从当前任务列表隐藏。
- 旧待答：仍有效的归到 WorkOrder；失效/过期通过管理操作归档，保留原文。
- 每次迁移写 operationId、目标、旧引用、新引用、结果；支持重放。
- 清理完成后任务列表只保留当前 WorkOrder 和其执行状态。

用户给出的两张 HIAS_stuff 工单处理目标：

- 保留两张旧 ticket 作为历史 execution。
- 合并到一个稳定 WorkOrder 标题下。
- 不删除任何回执。
- 新流程不得再产生同类孤立 queued ticket。

## 8. 测试先行

设计冻结后先写测试，再实现。已有测试：

- `plugin/harness/agent-company/jvm/test/workorder/WorkOrderLifecycleContractDriver.kt`
- `plugin/harness/agent-company/jvm/test/workorder/WorkOrderLifecycleContractTest.kt`
- 当前 10 个测试全部 RED，原因是 `ProductionWorkOrderLifecycleDriver` 返回 `UNIMPLEMENTED_DRIVER`。

测试覆盖：

- WO01：首次明确意图创建一个 WorkOrder + Execution，不出现可见 queued。
- WO02：反馈更新同一 WorkOrder，标题/ID 稳定，旧执行停止/ superseded，回执保留。
- WO03：明确新目标创建第二张工单。
- WO04：模糊消息返回 NeedsUser，不创建工单。
- WO05：同 origin 重放幂等。
- WO06：列表只返回 WorkOrder，execution 作为子项。
- WO07：用户不能改名。
- WO08：工作区摘要可选，摘要不足才问。
- WO09：管理工具不接受标题冒充引用。
- WO10：旧 ticket/待答/积压清理保留回执，列表只保留有效 WorkOrder。

实现后必须让这些测试全绿，并保留旧 management/cancellation/tool-access 测试。

## 9. 实施顺序（只改抽象优先）

### Checkpoint A：只改抽象

- 新增纯类型、端口、`IntakeOutcome`、WorkOrder/Execution 状态。
- 不接数据库、不改 UI、不改真实入口。
- 把测试 SPI 指向新端口；`ProductionWorkOrderLifecycleDriver` 仍然清晰标记未实现或接临时 adapter。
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

## 11. 交接摘要

实现方先只做 Checkpoint A。抽象稳定后，再改 `WorkOrders`/`ChiefTickets` 适配，再切 Assistant/Chief 入口，最后执行旧数据清理。任何一步都必须以测试和真实回执为准，不能用“状态名变了”代替行为通过。
