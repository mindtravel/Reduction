# 周期待办

待办可以按周期回来：每天、工作日（周一到周五）、每周、每月。用户说「每周一交周报」，这条待办就留在计划卡里；今天勾掉，它不在今天消失，而是带着原来的编号排到下周一。计划卡照常显示它，并在日期后标出周期，例如 `交周报 · 11-17 · 每周`。

周期只有这四种，没有间隔、结束日期、自定义规则或例外。周期待办一定带日期，那个日期就是下一次发生的日子：

- 新加周期但没给日期时，从今天开始；`工作日` 遇到周末就顺延到下一个工作日。
- 勾掉一次只表示这一次做完了，日期推进到今天之后的下一次。过期没做的，也从今天算起，不会把错过的几次堆起来。
- `每月` 遇到没有这一天的短月，用那个月最后一天。例如 1 月 31 日的下一次是 2 月 28 日（闰年 29 日）。
- 去掉周期（`repeat = none`）就变回普通待办，保留当前日期。
- 删除删除整条周期，不保留历史。
- 周期待办刚勾掉时不提供「重新打开」：它已经排到下一次了，需要改日期或去掉周期时用修改。普通待办的重新打开仍然是改回未完成。
- 提醒和普通带日期待办一样：当天早上提醒当前这一次，过期后每天提醒，直到勾掉或改期。没有额外的提醒机制。

## 周期待办状态

这张图区分普通待办和周期待办。开始状态表示还没有这条待办；删除会回到这里。边编号用于回归测试定位。

```mermaid
stateDiagram-v2
    direction LR
    state "没有这条待办" as Absent
    state "普通待办，未完成" as OrdinaryOpen
    state "普通待办，已完成" as OrdinaryDone
    state "周期待办，等待下一次" as RepeatingOpen

    [*] --> Absent
    Absent --> OrdinaryOpen: TR01 记一条普通待办
    Absent --> RepeatingOpen: TR02 记一条周期待办，没有日期时从今天或下个工作日开始
    OrdinaryOpen --> OrdinaryDone: TR03 勾掉普通待办
    OrdinaryDone --> OrdinaryOpen: TR04 重新打开普通待办
    RepeatingOpen --> RepeatingOpen: TR05 勾掉周期待办，日期推进到下一次
    RepeatingOpen --> OrdinaryOpen: TR06 去掉周期，保留当前日期
    RepeatingOpen --> Absent: TR07 删除整条周期
    OrdinaryOpen --> Absent: TR08 删除普通待办
    OrdinaryDone --> Absent: TR09 删除已完成的普通待办
    RepeatingOpen --> RepeatingOpen: TR10 重新打开周期待办被拒绝，日期保持不变
    RepeatingOpen --> RepeatingOpen: TR11 过期后勾掉，从今天推进，不堆积
```

### 下一次日期

下一次日期由一个纯函数算出来，输入是周期、当前日期和今天，输出严格晚于今天的一天：

| 周期 | 下一次 |
| --- | --- |
| 每天 | 今天 + 1 天 |
| 工作日 | 今天之后最近的周一至周五 |
| 每周 | 今天之后最近的、与当前日期同一星期几的那天（今天是同一天就顺延 7 天） |
| 每月 | 今天所在月份里、与当前日期同一天号且晚于今天的那天；本月已过或就是今天则看下个月，短月用最后一天 |

- 勾得早（日期还在未来）也从今天之后算下一次；勾得晚（日期已过）也从今天之后算，不追赶错过的日子。
- 「工作日」在周末开始时，起始日就是下一个工作日。
- 同一行待办保留原来的编号；卡片上的周期文字来自同一条记录，不另存一份计划。

## 从图定位和验证变更

Kotlin 回归测试按边编号命名，从真实存储和工具调用读取结果：

| 图上的路径 | 用户能核对的结果 | 验证入口 |
| --- | --- | --- |
| TR01、TR03、TR04、TR08、TR09 | 普通待办勾掉、重开、删除和记录持久化 | [MemoStoreTest](../../../../dev/checks/integration/application/test/kotlin/feature/memo/MemoStoreTest.kt) |
| TR02、TR05、TR06、TR07、TR10、TR11 | 周期待办的起始日、推进、去掉周期、删除、重新打开被拒绝和过期处理 | [MemoStoreTest](../../../../dev/checks/integration/application/test/kotlin/feature/memo/MemoStoreTest.kt) |
| 下一次日期表 | 各周期在月末、年末、闰日、周末、提前和过期勾掉时的纯函数结果 | [MemoStoreTest](../../../../dev/checks/integration/application/test/kotlin/feature/memo/MemoStoreTest.kt) |
| 记录字段 | 旧记录没有周期字段时读成普通待办，新字段随个人库同步 | [PersonalStoreTest](../../../../data/test/personal/PersonalStoreTest.kt) |

实现从 [DueParser](../../../../plugin/standard/tasks/src/storage/DueParser.kt) 的周期枚举和下一个日期函数开始，[MemoStore](../../../../plugin/standard/tasks/src/storage/MemoStore.kt) 负责勾掉时推进，[MemoTool](../../../../plugin/standard/tasks/src/tools/MemoTool.kt) 提供 `repeat` 参数，[MemoView](../../../../plugin/standard/tasks/src/MemoView.kt) 和计划卡显示周期文字。
