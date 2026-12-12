# SuperAgent Kotlin 核心移植

用户要求分析论文，Assistant 送入真实用户 Trigger，工作区 Engine 接收并评估。接受后建立 Ticket，由 Executor 运行；补充消息沿原型的 Subscription 进入工作。最终结果由 Channel 回到原对话。每工作区单独装配 Engine 和仓储，领域核心不读取设备桥或界面状态。

本文记录对公开原型的语言移植，不增加业务规则。固定来源为 [DeepSeek SuperAgent 8c32a9d](https://github.com/deepseek-ai/dsh-superagent-prototype/tree/8c32a9dc5d72c033816c6a8110b37f40cf94fba4)。生产实现位于独立的 `plugin/harness/superagent/core/src`，包名仍为 `com.mindtravel.reduction.plugin.harness.superagent.core`，保留上游 MIT 许可。测试基准和重放格式见[独立 Core 对照](../../../../../tests/plugin/harness/superagent/core/README.md)。

## 编译边界与公开接口

Core 的生产依赖只有 Kotlin 标准库、JDK 17 和 JSON 编码接口。SuperAgent runtime 通过项目依赖调用 Core。独立编译检查会发现生产项目依赖、friend 路径和重复的 Core 源码。

| 固定上游 exports | 当前 Kotlin 边界 |
| --- | --- |
| core/index.ts 导出的 model、ports、Engine 与 EngineFor* | 保持原包名、模型与领域命令；拆模块不扩展业务权限或新增业务状态 |
| MemoryRepositories、ticketStage、canRetry、key | 保留原有公开实现；stage/ids 仍在 Model.kt，内存仓储只用于内存消费与测试 |
| UserError、reasonText、said、Reason | 保持当前行为接口；上游元数据字典在 Kotlin 中仍是内部实现，本次不为编译打开它们 |
| 非 barrel 的领域实现细节 | Intake、Evals、Tickets、Assignments、Replies、EnginePart 仍为 internal |
| JavaScript 原生 JSON.stringify 的语言边界 | jsonText 与 wellFormedJson 明确为 native codec API；保留 CoreRecord 编码与孤立 UTF-16 单元，不是额外领域端口 |

nullable JSON 读取留在使用它的应用记录解码处；页面预览的 JS 空白折叠留在应用 RuntimeMessages。它们不因拆分而变成 Core 的新业务 API。

纯 Core 测试和重放夹具位于模块 `plugin/harness/superagent/core/test` 和 `testFixtures`，SQLite 集成测试由 runtime 执行并使用同一份 test-fixtures。正式检查为 `:plugin:harness:superagent:core:check`，实际生产 classpath 和 sourceSet 记录在 `build/reports/core-boundary.json`。

## Ticket 生命周期

图中的两个已结束节点用于区分结束者这一已有事实，不是新增状态字段。Ticket 的真实记录仍使用上游 `ended` 对象；重新接受同一 Trigger 返回原 Decision，不增建 Ticket。

```mermaid
%%{init: {"state": {"nodeSpacing": 100, "rankSpacing": 140}}}%%
stateDiagram-v2
  direction TB
  state "开放工单" as Open
  state "执行方结束" as Ended
  state "人工停止" as Stopped
  [*] --> Open
  Open --> Ended: TK01 结束
  Open --> Open: TK02 保持
  Open --> Stopped: TK03 人工停止
  Ended --> Open: TK04 补充后恢复
  Ended --> Ended: TK05 输入不触发恢复<br/>TK06 授权失效
  Stopped --> Stopped: TK07 保持停止
```

TK01 包括符合结束条件的 ready/dropped 报告及 Source 关闭事实，TK02 保持工单开放；按上游 `followsDone` 的自有线程优先规则判断。TK03 回读结束者和 stop 调用。TK04 仅由自有线程的人类消息在授权有效时恢复，回读同一 Mandate、同一 Decision 和新增 Assignment。TK05 的非人类或仅上下文输入不恢复；TK06 释放授权失效工单的待处理消息；TK07 不恢复人工停止的工单。

## Assignment 生命周期

```mermaid
%%{init: {"state": {"nodeSpacing": 100, "rankSpacing": 140}}}%%
stateDiagram-v2
  direction TB
  state "等待执行器启动" as Pending
  state "执行器已报告启动" as Running
  state "本次派工已结束" as Ended
  [*] --> Pending
  Pending --> Running: AS01 确认启动
  Pending --> Ended: AS02 结束本次派工
  Running --> Ended: AS03 结束本次派工
  Running --> Running: AS04 记录执行进展
  Ended --> Ended: AS05 忽略旧回调
```

重试创建另一条 Assignment，旧记录不恢复为 pending。AS01–AS03 读取真实派工身份和时间，AS04 区分已送达与被会话读取，AS05 对比完整仓储快照。宿主物理停止和并发槽另由 Executor 集成测试验证；核心 running 记录本身不能证明进程仍活着。

## 类和模块

`Model.kt` 对应上游 model/stage/ids，`Ports.kt` 对应外部端口，`MemoryRepositories` 提供副本隔离和事务回滚。Engine 的 Intake、Evals、Tickets、Assignments、Replies 按上游职责移植；Engine 是业务修改的事务入口，外部效果经端口入队后再由宿主执行。

`app/Store.kt` 保存真实 SQLite 领域记录和出站回执，通过共享的[类型化数据库接口](../../../data/storage/sqlite-interface.md)访问 JDBC 或 Android SQLite。当前只接入新建或 schema 11 的 SuperAgent 存储，旧 Reduction 任务库不进入此入口。

适配模块包括 Assistant（含语音）、模型、工具和日志。日志收集对话、模型/工具调用、领域事件和统计；必须能区分调用尝试、提交结果和失败，不改变核心决定。保留卡片、个人库、设置、聊天、配对等现有数据。

## 验证范围

先用实际 Kotlin 核心逐步重放上游样本，再接真实工作区。当前阶段完成情况以测试回执为准，尚未连接的入口不得标为通过。

- 核心：固定时间、完整仓储记录、返回/错误、端口调用均逐步对照；补足暂停、超时、撤权和回复目的的反例。
- 仓储：保存重开、回滚、重复请求和重启恢复，核对真实持久化结果。
- 工作区：两个隔离资料集同时执行、跨区拒绝、途中补充和取消，核对真实工具结果和副作用次数。
- Assistant/语音：真实消息身份和回原对话；录音或播报中断不得重复派发。
- 日志：对照实际对话和工具回执核验事件关联、成功/失败计数及敏感字段处理。

优先使用可独立验算的实际任务，例如读取两组本地研究资料、生成带来源的比较表、修改中途条件后只更新受影响结果。模型文字、假执行器或静态样例通过，都不能替代这些集成证据。
