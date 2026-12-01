# 对 GPT 工单设计稿的反馈：回到 SuperAgent 的 Ticket / Assignment 本质

**状态：评审反馈，供 GPT 修正设计。** 读取对象：

- `docs/plugin/harness/agent-company/work-order-design-review.md`（GPT 当前稿）
- `deepseek-ai/dsh-superagent-prototype` 的 `docs/001-domain.md`
- 用户补充：Chief/Staff 本质上就是 SuperAgent 架构；工单是否拆分，首要判断是**能否并行处理**

结论：GPT 当前稿不是“错在细节”，而是**把工单重新包装成需求文档/修订系统，离开了工单的本质**。需要收缩。

## 1. dsh-superagent 的核心模型

官方 `001-domain.md` 的最小模型是：

- **Trigger**：一个不可变事件，单位审计和幂等。
- **Thread**：按时间组织的 Trigger 流，上下文和订阅载体。
- **Eval**：对 Trigger 批次做 gate + assessment，输出 Decision。
- **Mandate**：一次 accept 授予的授权范围、强度、策略版本。
- **Ticket（工单）**：**授权工作的单位**。只有 Eval 创建；有 open/ended，可被人在原 Thread 上恢复；它拥有自己的 Assignment、Inputs、Channels。
- **Assignment（派工）**：把 Ticket 绑定到一个 Executor 实例；有 pending/running/ended，和 Ticket 状态独立。
- **Subscription**：Ticket 与 Thread 的订阅关系；后续消息可以进入 Ticket 作为上下文，不需要重新 Eval。
- **Executor**：执行 Assignment 的外部会话；不属于领域对象。

一句话：

```text
Trigger -> Thread -> Eval -> Ticket -> Assignment -> Executor
```

**Ticket 是“要做的授权工作”，Assignment 是“谁在做、做到哪”。**
不是“需求文档 + 需求修订 + 执行 + 交付文档”四层文档系统。

## 2. GPT 当前稿偏离在哪

### 2.1 需求文档层过重

GPT 稿引入了：

- `UserMessageSource`
- `RequirementDocument`
- `RequirementItem`
- `RequirementsRevision`
- `RequirementsSnapshot`
- `DeliveryDocument`
- 多层 origin/source/version

但这些不是 dsh Ticket 的必要组成。官方 Ticket 只需要：

- 来源 Trigger/Thread
- Mandate/授权
- 当前目标/范围
- Assignment 与报告
- Channel/回复地址

用户补充就是 Ticket 的 Input/Thread 消息；不需要为每条消息生成一份“需求文档修订”。GPT 稿把“可追溯”做成了独立文档账本，导致概念爆炸。

### 2.2 工单拆分标准错了

GPT 稿写“一个请求包含多个独立交付目标时，Chief 可以拆成多张工单”，但没有把**并行性**放在第一位。

正确判断顺序应是：

1. 两个工作是否**互相独立、可以并行**？
   - 是：拆成两个工单，各自 Assignment，可并行执行。
   - 否：进入同一工单，作为有依赖的步骤/节点。
2. 是否存在**汇合/综合**工作？
   - 有：在依赖完成后创建综合工单，或作为同一工单的后续阶段，由 Chief 决定。
3. 只是同一件事的补充/纠正？
   - 更新原工单，不新建。

例子：分析论文 A 和论文 B。

- A、B 分析互相独立，可并行 → **两个工单**，分别派给 Staff。
- “对比 A/B 并写组会提纲”依赖两份分析 → 一个依赖型综合工单，等 A/B 完成。
- 不能把 A、B、对比、提纲全塞进一个工单再声称“一个工单更简单”，也不能因为来自同一条用户消息就只建一个工单。

**工单的第一拆分维度是并行边界，不是用户消息边界，也不是标题相似度。**

### 2.3 把 Ticket 和 Assignment 混在一起

GPT 稿的 `Execution` 仍然承担太多：

- `sourceRequirements`
- `planRevision`
- `ExecutionResult`
- `EffectReceiptRef`
- “被新要求取代”的适用性关系

官方模型更清楚：

- Ticket：授权工作，open/ended。
- Assignment：一次执行绑定，pending/running/ended。
- Report：Assignment 对 Ticket 的结构化报告。

一个 Ticket 可以先后有多个 Assignment。旧 Assignment 结束不等于 Ticket 结束；新 Assignment 不等于新 Ticket。

### 2.4 `queued` 仍然被当成状态

官方模型没有“用户可见 queued 工单”。未领取的 Trigger 属于 Eval/Source 层；Ticket 只有 open/ended。

我们的系统应：

- Intake 未被 Chief 领取：要么立即变 NeedsUser，要么被领取为 WorkOrder；
- 不把 queued ticket 放进工单列表；
- Assignment 的 pending/running 不直接投影成用户工单状态。

### 2.5 UI 状态应来自 Ticket + Assignment 的投影，不是原始 ticket.status

- Ticket state：工单是否仍有未完成工作。
- Assignment state：当前执行是否活跃。
- UI 工单状态：
  - 规划中：已接单，未派工
  - 执行中：有 active Assignment
  - 待用户：Chief/Assignment 需要用户输入
  - 待验收：Assignment returned，等待验收
  - 已完成/已取消：Ticket ended
- 旧 Assignment、旧 AgentRuns、历史报告不进入当前工单计数。

## 3. 建议的最小领域模型

### 3.1 Ticket / WorkOrder

用户称“工单”，代码可继续叫 WorkOrder，映射到 dsh 的 Ticket。

```kotlin
@JvmInline value class WorkOrderId(val value: String)
@JvmInline value class AssignmentId(val value: String)

enum class WorkOrderState { PLANNING, RUNNING, NEEDS_USER, REVIEW, DONE, CANCELLED }

data class WorkOrder(
    val id: WorkOrderId,
    val project: String,
    val title: String,
    val state: WorkOrderState,
    val goal: String,
    val acceptance: String,
    val constraints: String,
    val sourceThreadId: String,
    val sourceMessageIds: List<String>
)
```

- 标题稳定，Chief 命名/复用；用户只读。
- goal/acceptance/constraints 是字段，不是文档系统。
- 后续用户消息作为 Ticket Input 追加，不自动生成 RequirementsRevision。
- 只有实际改变交付目标时才更新这些字段；重复消息不改。

### 3.2 Assignment

```kotlin
enum class AssignmentState { PENDING, RUNNING, STOPPED, RETURNED, FAILED }

data class Assignment(
    val id: AssignmentId,
    val workOrderId: WorkOrderId,
    val executor: String,
    val state: AssignmentState,
    val startedAt: Long,
    val lastProgressAt: Long,
    val deadlineAt: Long,
    val report: String?
)
```

- 一次 Assignment 只执行一个 Ticket。
- 一个 Ticket 可有多个 Assignment（重试、换 Executor、后续阶段）。
- Assignment 是 running 活性判定的对象。
- 旧 Assignment 保留历史；不能把旧的 running 当当前工单状态。

### 3.3 Trigger / Input

用户消息、反馈、补充不需要变成文档实体；它们作为：

- `sourceMessageId`
- `threadId`
- `text/attachments`
- 关联到 WorkOrder 或 Thread

由 Chief 决定是：

- 更新 WorkOrder 字段
- 追加 Input
- 新建 WorkOrder（仅当新的并行工作）
- 向用户澄清

### 3.4 Eval / Chief

Chief 的职责和官方 Eval/Main Session 对齐：

- 读取 Thread/WorkOrder 摘要
- 判断是否接受
- 决定复用/新建 WorkOrder
- 决定并行拆分
- 创建 Assignment
- 验收 Assignment 报告

不要引入 `RequirementDocument`/`RequirementItem` 作为独立领域对象。需要版本校验时用 WorkOrder 自身的 `updated`/operationId/CAS，不要为每个字段建立文档修订树。

## 4. 并行拆分规则

```text
用户目标
  -> 找出可独立交付、无共享前置的工作单元
  -> 独立且可并行：每个单元一个 WorkOrder
  -> 有依赖/必须共享上下文/需要综合：放入同一 WorkOrder 的依赖节点
  -> 综合结果：在依赖完成后创建综合 WorkOrder（或由 Chief 在依赖链末端生成）
```

示例：两篇论文。

```text
WorkOrder A: 分析论文 A
WorkOrder B: 分析论文 B
   两者可并行，分别 Assignment

WorkOrder C: 对比 A/B 并写组会提纲
   dependsOn A, B
   等 A/B 完成后派发
```

如果用户只要求“分别读一下”，A/B 两个工单即可；如果用户要求“对比”，C 是明确依赖工单，不要硬塞进 A 或 B。

**不要按消息数量、标题相似、工作区相同来拆工单。按并行边界拆。**

## 5. 状态与 UI

### 5.1 工单状态

- `PLANNING`：Chief 已领取，未派工
- `RUNNING`：至少一个 Assignment active
- `NEEDS_USER`：需要用户输入
- `REVIEW`：Assignment returned，待验收
- `DONE`：验收完成
- `CANCELLED`：明确取消，历史保留

### 5.2 Assignment 活性

- `lastProgressAt` / heartbeat 缺失且超过 lease → `STALE`/`PAUSED`，不能继续投影成 running。
- 总 deadline 到期 → failed/paused。
- 同一工具连续失败 N 次 → fail fast。
- 旧 Assignment 的 superseded 关系只表示“不再适用”，不等于进程已退出；退出要单独确认。

### 5.3 UI 计数

- WorkOrder 列表只统计 WorkOrder。
- 一个 WorkOrder 多个 Assignment 只算一个当前工单；历史 Assignment 不抬高计数。
- 旧 AgentRuns/历史 Task 单独归档，不进入当前工作区计数。
- 不能直接把 raw ticket.status 当 UI 状态。

## 6. 与现有代码的映射

- `WorkOrders`（`delivery_order`）→ WorkOrder/Ticket。
- `ChiefTickets`（`ticket`）→ Assignment/Execution，必须关联 `orderId`。
- `ChiefOffice` → Main Session/Eval/Chief。
- Staff/Executor → Assignment 执行者。
- `AssistantTools.send_request` → 向 Chief 提交 Trigger/Intent，不直接建 Assignment。
- `TaskManagementTools` → WorkOrder/Assignment 级只读与操作，不暴露内部 ticket 编号。

不新建：
- `RequirementDocument` 表
- `RequirementRevision` 表
- `DeliveryDocument` 表
- 第二套 WorkOrder 数据库

需要时用现有数据库加：
- WorkOrder 状态/updated
- `orderId` 关联
- Assignment heartbeat/deadline
- operationId 幂等

## 7. 测试调整

GPT 当前测试若围绕 `RequirementDocument`/`RequirementsRevision`，应收缩为 Ticket/Assignment 合同：

1. 两个独立论文分析创建两个 WorkOrder，可并行 Assignment。
2. 对比汇报创建依赖 WorkOrder，等 A/B 完成。
3. 同一 Thread 的反馈更新原 WorkOrder，不新建。
4. 同一 Trigger 重放幂等，不新增 WorkOrder/Assignment。
5. 未领取请求不成为用户可见 queued WorkOrder。
6. 一个 WorkOrder 多个 Assignment 只显示一个当前工单。
7. Assignment 无 heartbeat 变 stale，不从 running 继续闪。
8. Assignment deadline/tool-loop 熔断。
9. 旧 AgentRuns/历史 Assignment 不进入当前计数。
10. 用户不能改标题，Chief 命名复用。
11. task_manage 用 WorkOrder ref，不用标题/内部 ticket。
12. 旧数据归并时保留历史 Assignment 回执。

已有 `work-order-lifecycle` 测试可以保留作为产品级验收，但不要把它扩展成需求文档系统。

## 8. 实施顺序

1. **只改抽象**：WorkOrder/Ticket + Assignment + Input/Thread，删除 RequirementDocument 体系。
2. **并行拆分**：Chief 决定独立工作单元 → 多 WorkOrder；依赖 → 同 WorkOrder 节点或后续综合 WorkOrder。
3. **入口**：Assistant 提交 Intent/Trigger，不直接建 Assignment。
4. **状态/UI**：WorkOrder 投影 + Assignment heartbeat/stale。
5. **迁移**：旧 ticket/AgentRuns/待答归并到 WorkOrder，历史不计数。
6. **清理**：Reduction 通过 WorkOrder/Assignment 管理操作清理旧积压。

## 9. 一句话

GPT 稿把工单做成了“需求文档版本管理系统”。正确的 SuperAgent 本质是：

**Ticket 是授权工作的单位，Assignment 是执行绑定；能并行的工作拆成多个 Ticket，依赖工作放在同一 Ticket 的依赖链或后续综合 Ticket。**

先按这个收缩抽象，再谈实现。
