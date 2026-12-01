# SuperAgent 原生持久会话

工作区收到论文分析请求后，执行器向固定 worker 会话投递消息。会话先提交收件箱，再在模型步骤开始前把实际采用的消息移入历史；用户在工具执行期间补充要求时，下一步骤会看到该补充。工具结果和模型回复保留在历史中，恢复不重新执行没有确认结果的旧工具调用。

此处适配固定 SuperAgent 原型的 Sessions/AgentDelivery 与 DSH 会话服务，使用 Reduction 已有的 ModelSession、ModelLoop、HarnessTools。Ticket、Assignment、授权及完成规则仍属于 Engine，原生会话不创建第二套工单状态。模型绑定由宿主通过 `ChatGateway.openModelSession` 或同等 ModelSession 工厂提供，工具声明和执行由既有工具模块提供。

## 会话执行状态

```mermaid
%%{init: {"state": {"nodeSpacing": 180, "rankSpacing": 140}}}%%
stateDiagram-v2
  state "空闲" as Idle
  state "模型或工具处理中" as Running
  state "等待恢复" as Failed
  state "取消处理中" as Cancelling
  state "清理未确认" as CleanupPending
  [*] --> Idle
  Idle --> Running: NS01 唤醒
  Running --> Running: NS02 读取
  Running --> Idle: NS03 轮次结束
  Running --> Failed: NS04 请求失败
  Failed --> Running: NS05 恢复历史
  Running --> Cancelling: NS06 请求取消
  Cancelling --> Idle: NS07 已退出
  Running --> CleanupPending: NS08 关闭失败
  Cancelling --> CleanupPending: NS09 取消后关闭失败
  CleanupPending --> CleanupPending: NS10 再次关闭失败
  CleanupPending --> Idle: NS11 确认清理
```

状态只描述原生会话运行事实。NS02 在 SQLite 提交历史后发出 read 事件，不能等第一段模型回复才确认读取。NS07 等待模型流、正在执行的工具和资源清理实际返回，不能把取消信号当作已停止。后台作业仍由工具宿主维护，执行器等待它们结束后再报告 turnEnded。

模型关闭抛错后，NS08/NS09 保留模型实例及未完成的 `whenIdle` 屏障，错误记录不能把资源标为已退出。`shutdown` 报告本次清理失败，Runtime 保留数据库、控制线程和状态目录锁。调用方再次关闭时只重试清理，不重新发模型请求或工具调用；NS10 仍不释放屏障，只有实际关闭返回且资源退出后才经过 NS11。角色切换中新建但未投入使用的模型也必须保留到清理确认，不能因第一次清理抛错而丢失引用。

`queue` 等下一轮，`steer` 可进入当前轮下一步骤；`inject` 只入历史，不唤醒。每轮重新绑定当前角色模型和工具，不复用旧 Chief 计划/审批执行链。历史保存完整 assistant/tool 消息与图片，模型调用只接收到实际持久化的消息。

若 Worker 自己的 `orchestrator_report` 使 Engine 完成本次工单，已提交的工具回执直接结束当前轮次。NS03 按模型实际释放和会话的 `completed` 记录确认。需要继续等待或交接的报告仍使用原会话流程。真实模型验收曾观察到报告成功后继续展开下一次工具声明，对已经结束的派工误记成模型失败。

## 中断与工具回执

ModelLoop 仅增加默认保持原行为的“步骤消息快照”和“追加消息”钩子。新会话在工具调用前保存完整模型调用，以及 executionId/requestId 的执行意图；外部工具返回后，先提交工具结果和返回状态，再把结果交回循环。若在副作用发生后、确认结果前退出，宿主可用该执行身份读取独立提交的真实回执，并恢复原结果。找不到回执时只补一条明确的未确认工具结果供模型核查现状，不自动重新执行该旧调用。它不能保证外部工具本身幂等；工具模块仍需通过稳定执行身份和自己的回执处理重试。

读事件、模型请求、工具意图、工具完成/未确认和轮次退出分别通知日志观察端口，统计不能把排队当成执行成功。宿主负责模型凭据及诊断脱敏。

当工作区使用 GPT-Dot 时，模型工厂为当前工具循环请求可续接的租约。NS02 的传输证据包括同一个租约标识、工具调用 ID，以及下一请求中对应的工具结果。NS08 和 NS10 用释放请求返回 HTTP 503 复现清理未确认，检查运行时仍持有状态库和目录锁。服务确认释放后经 NS11 完成关闭，重试期间没有再次发起模型请求。

ModelLoop 通知即将重试时，原生会话保存实际提供方、下一次尝试序号、最大尝试数和等待开始时间，并发出 `model.retry` 观察。下一次请求开始或轮次退出时清除该记录，重开不把旧等待记录显示成正在重试。这些是本地模型传输重试事实，不把网络故障显示成已经证实的远端模型额度耗尽；重试策略本身仍由现有 ModelLoop/ModelPlan 决定。

模型模块的 opaque continuation 与完整 assistant 响应在同一事务保存；原始 payload 不重编码。重开时只有 ModelBinding 完全一致才导入续接数据。宿主更换角色模型时使用新绑定，不把旧 provider 的内部状态传给新模型。图片随已确认的工具结果保存，即使取消发生在循环组装图片之前，恢复仍可读取真实图片回执。

`ensure` 只创建或重新绑定会话，不会自动执行旧历史；`resume` 由执行器在核对当前 Assignment 和授权后显式发起。同一未完成的 `shutdown` 共享异步屏障；清理失败后再次调用仅重试清理，完成前不能关闭 SessionInbox 或控制线程。`whenIdle` 包含当前轮和已经安排的后续轮次，不能在两轮切换之间误报空闲。

清理失败事件发出前，先向本次关闭请求确认失败。监听者收到失败后可以立即请求重试。该请求等待同一资源真正释放，旧失败事件不能结束它。

主会话没有 worker 的 Assignment 恢复记录，因此原生适配单独保存实际 turn-status：开始前提交 running，模型及工具清理返回后记录 completed、failed 或 interrupted。`needsResume(sessionId)` 仅在未完成轮次或仍有收件箱输入时返回 true。已完成历史和静默 notice 不触发自动恢复；Runtime 必须等来源和授权就绪后按此事实显式恢复主会话。

工具执行期间的 notice 保留原始历史顺序。构建 ModelInput 时，仅把与未闭合工具批次并发到达的用户形式程序消息排在该批工具结果之后，以满足 provider 的工具消息连续性；每条消息仍出现一次，来源不转成人类授权。诊断来源数组与投影一起重建，索引和 assembled-message 摘要逐项对应实际请求。

## 验证

主会话完成一批路由后可静默收尾。NS03 要求上一批的路由决策都已确认，本步骤没有采用新输入，Responses 服务明确以 `response.completed` 结束，且工具租约已确认清理。保留真实工具回执，直接保存 `completed`。第一步空响应、新输入、被拒的路由、拒答、未完整结束和清理失败仍走原来的错误或等待路径。NS03 依据实际传输终态、历史与最终会话状态核对。

测试使用真实 NativeSessions、ModelLoop 和 SQLite：确定时序场景控制模型端口的流式返回，HTTP 场景则实际经过 DeepSeekModelSession 和 DeepSeekHttp，与本地 SSE 服务交换消息，并执行真实隔离文件写入。观察完整请求中的补充、重开后的工具结果、取消时尚未退出的实际任务、不同会话的同时执行及缺失回执不会自动重放。模型/工具生产工厂与桌面手机 Runtime 接线由总集成验证；此模块自身通过不代表整个产品已经接通。

2026-12-01：首次正式 Gradle 运行通过本模块 14 项和既有 ModelLoop 17 项；最终冻结源另编译并在 WSL JDK 17.0.2 实跑本模块 18 项及既有 ModelLoop 17 项，全部通过，已核验新会话、循环和仓储加载类来源。新增验证覆盖独立回执恢复、并发 notice 的模型消息投影、主会话未完成/已完成的重开区别。notice 投影问题先真实复现为红，再修复。Windows JDK 的本地 HTTP 测试受回环连接环境错误影响，同一组字节在 WSL 实跑通过；不将该环境错误计作已验证 Windows HTTP 行为。NS01–NS07 从实际请求/历史/关闭/取消回执核对，篡改取消后过早空闲的轨迹会被拒绝。

证据：`D:/Reduction-review/superagent-native-sessions-20261201/check-5`；测试入口为 `:plugin:harness:superagent:runtime:test --tests '*SuperAgentNativeSessionsTest'`，邻接检查为 `:runtime:lifecycle:test --tests '*ModelLoopTest'`。通过 JVM 系统属性 `nativeSessionEvidence` 可输出 normal/resume/cancel 三份实际轨迹。
