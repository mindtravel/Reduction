# 状态/UI 反馈：running 不等于真实执行，目录计数混入历史任务

**结论：是 bug，而且是两个叠在一起的状态机/投影 bug。**

1. UI 的棕色点直接来自 ticket 的 `status=running`，但这个状态没有活性证明；长时间重试、卡住或失活的执行仍会一直显示为“执行中”。
2. 工作区目录的黄色/绿色计数不是当前工单数量，而是把旧 `AgentRuns` 任务、历史 ticket、当前 ticket 混在一起统计；所以会出现 135/202 这种与真实数据库不一致的数字。

本文给 GPT 作为修复反馈和测试补充依据。不要只改 UI 颜色；必须修状态来源和计数来源。

## 1. 现场证据

截图棕色点数量：

```text
reduction 2 + Knowledge 2 + personal 3 + InSunday 2 + 实验室 1 + HIAS_stuff 1 = 11
```

数据库 `workspace-chiefs/tickets.sqlite3` 的 `status=running` 正好是 11 个，全部是“清理积压”任务，启动约 1 小时前。

这些 running 任务：

- `updated` 基本停在启动时间
- 最后 `ticket_event` 仍是 `主管编排` / `已交办`
- 没有后续进展事件
- 诊断中反复出现：
  `请使用 task_list/task_read 返回的宿主引用，不能使用标题或自行编号`

所以棕色点不是“正在持续计算”，而是**状态卡在 running，UI 却把 running 当成活跃执行**。

数据库当前统计：

| 工作区 | running | paused | done | cancelled |
|---|---:|---:|---:|---:|
| reduction | 2 | 35 | 84 | 1 |
| personal | 3 | 52 | 101 | 7 |
| Knowledge | 2 | 0 | 0 | 1 |
| InSunday | 2 | 0 | 3 | 6 |
| 实验室 | 1 | 9 | 5 | 0 |
| HIAS_stuff | 1 | 0 | 1 | 0 |

但截图 reduction 显示 `2 + 135 + 202`，与 ticket 表的 2/35/84/1 不一致。说明目录计数不是单纯 ticket 计数。

## 2. 代码根因 A：目录计数混入历史 AgentRuns 与所有 ticket

入口：

- `plugin/harness/agent-company/jvm/src/staff/StaffDirectory.kt:21-57`
  - `legacy(bound)` 从 `runs.all()` / `workflow.json()` 读取旧 AgentRuns 和旧 plan nodes。
  - `directory()` 在 `StaffDirectory.kt:215-226` 使用：
    `rows(bound,null) = legacy(bound) + chiefRows(project)`
  - 然后按 project group，`counts = items.groupingBy { category(displayStatus(it)) }`。
- `StaffDirectory.kt:76-78`
  - `chiefRows` 把 `chief.summaries()` 的**所有 ticket**直接变成目录行。
- `StaffDirectory.kt:58-63`
  - `category()` 直接按 status 字符串分类：
    - `running` -> running
    - `queued` -> queued
    - `done/cancelled` -> done
    - 其余 -> attention

后果：

- 历史 AgentRuns、旧 plan node、所有历史 ticket 都进入当前目录计数。
- 同一个逻辑任务可能有 legacy task + chief ticket 多次出现。
- 不同 version/attempt 没有按 WorkOrder 聚合。
- 棕色/黄色/绿色数字不是当前工单状态，而是“历史条目 + 执行条目”的混合投影。

## 3. 代码根因 B：`status=running` 没有 lease/heartbeat/deadline

入口：

- `ChiefOffice.kt:901-940` `schedule()`
  - 捕获 `Exception` 后才把 status 改 `paused`。
  - 没有整体 wall-clock deadline。
  - 没有 heartbeat / lastProgress / lease expiry。
- `ChiefTickets.kt:1240-1247` `recover()`
  - 只在进程启动时把遗留 running 改成 paused。
  - 运行中失活不会触发。
- `ModelLoop` + `DeepSeekHttp`
  - 工具轮次上限约 24 轮。
  - `DeepSeekHttp.readTimeout = 180s`。
  - 组合起来，任务可以合法地 running 超过一小时。
- `task_manage` 的标题/自编号错误没有熔断：
  - 模型反复调用，工具反复拒绝，模型继续重试。
  - 直到轮次或时间耗尽，状态仍是 running。

因此：

```text
数据库 status=running
!=
执行线程仍存活
!=
最近有进展
!=
用户应看到“执行中”
```

现在 UI 把第一个直接当成第四个。

## 4. 状态机应补的抽象

### 4.1 Execution 活性

Execution 至少增加：

- `leaseOwner`
- `leaseExpiresAt`
- `lastProgressAt`
- `progressSequence`
- `deadlineAt`
- `failureKind = stalled | tool_loop | deadline_exceeded | ...`

只有租约仍有效且最近有进展的执行，才可以投影成用户可见的“执行中”。

### 4.2 状态转换

```text
RUNNING --heartbeat 在租约内--> RUNNING
RUNNING --超过 lease 无进展--> STALE / PAUSED
RUNNING --总 deadline 到期--> FAILED / PAUSED
RUNNING --同一工具连续失败 N 次--> FAILED / PAUSED
STALE --用户/Chief 恢复--> 新 attempt
```

`STALE` 不是 `RUNNING`。它应停止闪烁棕色点，显示“已失活/待恢复”。

### 4.3 UI 投影

UI 不应直接显示 ticket status。应使用 WorkOrder/Execution 的投影：

```text
WorkOrder 状态：
  待规划 / 执行中 / 待用户 / 待验收 / 已完成 / 已取消

执行中：
  只有 lease 有效、最近有 heartbeat 的 Execution 才算执行中。

历史：
  旧 ticket、旧 AgentRuns、superseded execution 不进入当前计数。
```

### 4.4 计数来源

目录计数只能来自当前 WorkOrder：

- 一个 WorkOrder 只贡献一个当前状态。
- 多个 execution 不重复计数。
- 历史/归档单独统计，不混入当前工作区数字。
- legacy AgentRuns 只作为历史，不再进入当前工单计数。

## 5. 需要补的测试

建议新增：

1. `directoryCountsUseCurrentWorkOrdersNotLegacyRuns`
   - 构造 legacy run + 当前 WorkOrder，目录只计当前 WorkOrder。
2. `oneWorkOrderWithMultipleExecutionsCountsOnce`
   - 一个工单两次执行，计数不变成 2 个任务。
3. `runningWithoutHeartbeatBecomesStaleAndLeavesBrownDot`
   - 无 heartbeat 超过 lease，UI 投影不再是 `running`。
4. `runningWithFreshHeartbeatStaysRunning`
   - 避免 watchdog 误杀正常长任务。
5. `executionDeadlineStopsRetryLoop`
   - 24 轮工具失败或 180s 超时组合不能无限 running。
6. `repeatedSameToolFailureTripsCircuitBreaker`
   - `task_manage` 同错连续 N 次，执行失败/暂停，不继续重试。
7. `staleExecutionIsHiddenFromActiveDirectory`
   - stale 不进入棕色点/当前执行计数，进入“待恢复/历史”。
8. `legacyArchivedTasksDoNotInflateDirectoryCounts`
   - 旧 done/running/paused 不能改变当前目录颜色计数。
9. `directoryCountsMatchWorkOrderProjectionExactly`
   - 对测试数据逐项核对 running/attention/queued/done 数与 WorkOrder 投影一致。
10. `duplicateCleanupIntentsCollapseToOneOperation`
    - 清理积压不能为每个工作区各建一个 running 任务；应是一个幂等管理操作。
11. `restartRecoveryMarksRunningStaleAndDoesNotKeepBrownDot`
    - 重启后遗留 running 不再显示为活跃。
12. `uiStateCannotBeDerivedFromRawTicketStatus`
    - 直接使用 ticket status 的旧投影必须被拒绝/替换，测试确保 UI 使用 WorkOrder 状态。

## 6. 修复顺序

1. 先修状态来源：WorkOrder/Execution 投影，UI 不再直接用 ticket status。
2. 加 Execution lease/heartbeat/deadline/circuit breaker。
3. 修目录计数：只从当前 WorkOrder 投影计数，legacy 归档不进当前。
4. 清理/迁移旧 running/paused、legacy AgentRuns。
5. 最后再做旧工单/待答/积压清理。

## 7. 关键代码位置

- `plugin/harness/agent-company/jvm/src/staff/StaffDirectory.kt:21-57` legacy 行构建
- `plugin/harness/agent-company/jvm/src/staff/StaffDirectory.kt:71-78` rows = legacy + chiefRows
- `plugin/harness/agent-company/jvm/src/staff/StaffDirectory.kt:58-63` category 直接按 status
- `plugin/harness/agent-company/jvm/src/staff/StaffDirectory.kt:215-226` directory 计数
- `plugin/harness/agent-company/jvm/src/chief/ChiefOffice.kt:901-940` schedule 异常才暂停
- `plugin/harness/agent-company/jvm/src/chief/ChiefTickets.kt:1240-1247` recover 只处理重启
- `plugin/model/adapters/src/DeepSeekHttp.kt:41-44` 180s read timeout
- `runtime/lifecycle/src/loop/ModelLoop.kt:23-...` 轮次/修正循环

## 8. 交接要求

- 这是状态机和投影 bug，不是单纯 CSS/颜色 bug。
- 不要只改 `category()` 或 UI 文案。
- 必须同时修：状态来源、活性判定、目录计数、旧数据迁移。
- 先补上述测试，再实现。
- 测试失败必须是真实断言失败，不能用 skip/放宽计数掩盖。
