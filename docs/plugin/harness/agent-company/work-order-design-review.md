# Agent Company 工单协作设计

**状态：待用户评审。更新日期：2026-11-30。**

本文是正式设计稿，参照 `deepseek-ai/dsh-superagent-prototype` 的 `Ticket / Assignment` 模型收缩而来。Chief/Staff 就是 SuperAgent 架构：Chief 做 Eval/编排，Staff 是 Executor，WorkOrder 是授权工作单位，Assignment 是一次派工。当前不实现、不迁移旧数据、不发布。

## 1 一条主流程

```text
用户消息 -> Assistant 澄清/转述 -> Chief 领取并判断
        -> WorkOrder（工单） -> Assignment（派工） -> Staff 执行
        -> Chief 验收 -> Assistant 汇总
```

核心对象只有四个：

| 对象 | 回答的问题 | 规则 |
| --- | --- | --- |
| WorkOrder / 工单 | 这件授权工作是什么 | 稳定标题；Chief 创建和复用；用户只读 |
| Assignment / 派工 | 谁在做、做到哪 | 一次执行绑定；状态独立于工单 |
| Input / Thread | 用户后来又说了什么 | 追加到原工单或 Thread，不自动变成新工单 |
| Report | Staff 交回了什么 | 结构化结果和证据；不能自报完成整个工单 |

**工单不是需求文档，不需要 `RequirementDocument`、`RequirementsRevision`、`DeliveryDocument` 这一整套文档版本系统。**

## 2 已确认的产品规则

1. 工单标题稳定，Chief 创建、命名并复用；用户能看到标题，但不能改名。
2. 用户补充、纠正、继续时，更新原工单，保留标题。
3. 新消息是否复用、拆分或提问，由 Chief 判断；用户不操作内部 ID。
4. 不能存在用户可见的 queued 请求：请求要么被 Chief 领取为工单，要么立即向用户澄清。
5. Assistant 只负责理解、转述、必要澄清；不直接派单，不扩写执行说明书。
6. Chief 决定旧 Assignment 停止、保留或替换；已发生副作用和旧回执必须保留。
7. 任务列表只展示 WorkOrder；Assignment、attempt、旧执行放在详情/历史里。
8. 旧 AgentRuns、历史 ticket、历史 Assignment 不进入当前工单计数。
9. 旧工单、待答和积压最后由 Reduction 通过管理操作清理，保留历史回执。

## 3 工单怎么拆

**第一原则：按是否能并行处理拆，不按消息数量、标题相似或工作区相同拆。**

1. 两个工作互相独立、可以并行 → 两个 WorkOrder，各自 Assignment。
2. 工作有依赖、需要共享上下文或最终综合 → 放在同一 WorkOrder 的依赖节点里。
3. 只是补充、纠正、继续 → 更新原 WorkOrder。
4. 新消息是一个独立的新目标 → 新 WorkOrder。
5. 关系不明确 → Chief 先判断；确实缺业务信息时 Assistant 问用户。

示例：两篇论文。

```text
WorkOrder A：分析论文 A
WorkOrder B：分析论文 B
  A、B 独立，可并行派给两个 Staff

WorkOrder C：对比 A/B 并写组会提纲
  依赖 A、B，等两者完成后再派
```

不能把 A、B、对比、提纲全部塞进一张工单，也不能因为来自同一条用户消息就拒绝并行。**并行边界就是工单边界。**

## 4 最小领域模型

~~~kotlin
@JvmInline value class WorkOrderId(val value: String)
@JvmInline value class AssignmentId(val value: String)

enum class WorkOrderState { PLANNING, RUNNING, NEEDS_USER, REVIEW, DONE, CANCELLED }
enum class AssignmentState { PENDING, RUNNING, STOPPED, STALE, RETURNED, FAILED }

data class WorkOrder(
    val id: WorkOrderId,
    val project: String,
    val title: String,
    val state: WorkOrderState,
    val goal: String,
    val acceptance: String,
    val constraints: String,
    val sourceThreadId: String
)

data class Assignment(
    val id: AssignmentId,
    val workOrderId: WorkOrderId,
    val executor: String,
    val state: AssignmentState,
    val startedAt: Long,
    val lastProgressAt: Long?,
    val deadlineAt: Long,
    val report: String?
)
~~~

约束：

- 标题只由 Chief 创建/迁移写入；普通需求更新不改标题。
- `goal / acceptance / constraints` 分开保存，不拼成长 `goal`。
- Assignment 保存自己的执行输入和回执；旧 Assignment 不因新要求改成新事实。
- WorkOrder 状态来自当前 Assignment 和验收事实，不直接等于 ticket.status。
- 一个 WorkOrder 可有多个 Assignment；一个 Assignment 只属于一个 WorkOrder。

## 5 角色职责

### Assistant

- 读取 Chief 维护的工作区摘要，选择工作区。
- 把用户原话、明确验收、限制转给 Chief。
- 不确定时问用户一句；不把长执行说明塞进 `goal`。
- 不直接创建 WorkOrder/Assignment，不派 Staff，不操作内部引用。
- 汇总 Chief 的验收结果和语音摘要。

### Chief

- 领取请求；决定复用原工单、创建新工单或向用户澄清。
- 按并行边界拆工单和派 Assignment。
- 决定旧执行停止、保留或替换。
- 验收 Staff 结果，决定 WorkOrder 状态。
- 维护工作区摘要。
- 负责工单标题和工单级管理。

### Staff / Executor

- 执行一个 Assignment，返回结果、证据和真实副作用。
- 不自行结束整个 WorkOrder，不把失败说成“没发生”。
- 旧 Assignment 的迟到结果只进历史，不覆盖新要求。

## 6 状态、活性和 UI

### 6.1 工单状态

- `PLANNING`：已领取，尚未派工。
- `RUNNING`：至少一个有效 Assignment 活跃。
- `NEEDS_USER`：需要用户事实、选择或授权。
- `REVIEW`：Assignment 返回，等待 Chief 验收。
- `DONE`：当前要求验收通过。
- `CANCELLED`：明确取消，历史保留。

### 6.2 Assignment 活性

`RUNNING` 必须同时满足：

- Assignment 仍是当前所有者；
- 租约未过期；
- 最近有有效心跳或进展；
- 没有触发重复失败/总 deadline。

否则转为 `STALE`/`STOPPED`/`FAILED`，不能继续显示棕色“执行中”。

需要记录：

- `lastProgressAt` / heartbeat
- `deadlineAt`
- 总执行 deadline
- 同一工具连续失败熔断
- 旧代次心跳和结果拒绝

### 6.3 UI 投影

- 只列 WorkOrder；Assignment 在详情。
- 工单计数只按当前 WorkOrder 统计，一个工单多个 Assignment 只算一个。
- 旧 AgentRuns、历史 ticket、旧 Assignment 不进入当前计数。
- 不直接渲染 raw ticket.status；由同一个投影服务生成状态和计数。
- `RUNNING` 但租约过期的工单显示“待恢复”，不闪棕色。

## 7 现有代码怎么改

不新建第二套数据库，不新建第二套权限表。

| 现有入口 | 目标 |
| --- | --- |
| `WorkOrders` | 作为 WorkOrder 持久化基础 |
| `ChiefTickets` | 作为 Assignment/Execution 持久化基础，必须关联 `orderId` |
| `ChiefOffice` | 作为 Chief/Eval/编排入口 |
| `AssistantTools.send_request` | 提交意图给 Chief，不直接建 ticket |
| `DelegateTaskTool` | 不再作为 Assistant 直接派单入口 |
| `TaskManagementTools` | 改工单级接口，不接受标题冒充引用 |
| `StaffDirectory` | 按 WorkOrder 投影计数，legacy 只进历史视图 |

旧数据迁移：

- 保留原 ticket、origin、intake request、问题、回执。
- 有 `orderId`/成员/验收证据的优先强关联。
- 截图中的两张 HIAS_stuff：保留为历史 Assignment，归并到同一稳定 WorkOrder。
- 无法安全归并的进入待核对清单，不删除、不伪装成已清理。
- 最后通过 Reduction 的管理操作逐项执行并保留 OperationId 和回执。

## 8 测试

已有测试文件当前为 RED，因为生产 Driver 未实现：

- `plugin/harness/agent-company/jvm/test/workorder/WorkOrderLifecycleContractDriver.kt`
- `plugin/harness/agent-company/jvm/test/workorder/WorkOrderLifecycleContractTest.kt`

正式验收至少覆盖：

- **WO01** 明确意图创建一个 WorkOrder 和一个 Assignment，不出现可见 queued。
- **WO02** 反馈更新原 WorkOrder，标题/ID 稳定；旧 Assignment 停止/superseded，回执保留。
- **WO03** 两个独立论文分析创建两个 WorkOrder，可并行 Assignment。
- **WO04** 对比 A/B 创建依赖 WorkOrder，等 A/B 完成。
- **WO05** 同一 Trigger/origin 重放不重复创建 WorkOrder/Assignment。
- **WO06** 列表只显示 WorkOrder，Assignment 作为子项。
- **WO07** 用户不能改名；Chief 命名并复用。
- **WO08** 工作区摘要足够时自动选择；不足才问用户。
- **WO09** task_manage 使用 WorkOrder ref/revision，不接受标题。
- **WO10** 旧 AgentRuns/历史 Assignment 不进入当前计数；旧数据清理保留回执。
- **WO11** Assignment 无 heartbeat 变 stale，不再显示 running。
- **WO12** 总 deadline/重复工具失败熔断，不无限重试。
- **WO13** 一个 WorkOrder 多个 Assignment 只贡献一个当前工单计数。

测试 Driver 只映射真实生产入口，不能在测试里实现一套“正确编排算法”让测试变绿。

## 9 实施顺序

| 阶段 | 工作 | 通过条件 |
| --- | --- | --- |
| A 抽象 | WorkOrder/Assignment/Input 最小类型与端口 | 编译通过；旧测试不回归；不接生产入口 |
| B 适配 | `WorkOrders`/`ChiefTickets` 关联、并行拆分、Assignment 历史 | 领域测试和迁移测试全绿 |
| C 入口 | Assistant 改为提交意图；Chief 领取/复用/拆分/验收 | WO01–WO09 |
| D 状态与 UI | heartbeat/stale/deadline；WorkOrder 投影计数 | WO10–WO13 |
| E 清理 | Reduction 归并旧 HIAS_stuff、待答和积压 | 实际回执；历史保留；当前列表只余有效 WorkOrder |

编译通过不等于完成；状态名变化、UI 变绿、测试 fake 都不能替代真实 Assignment 和回执证据。
