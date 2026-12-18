# SuperAgent 工作区运行层

用户的需求已被接收后，即使电脑在模型调用或消息发送之间退出，下一次启动也应从已提交的记录接着办。工作区运行层按固定 SuperAgent 原型装配 Engine、Store、Effects、Outbox、会话和模型工具，不调用旧任务调度器。

## 持久化副作用

`Effects` 使用原型的 `effect` 表。一个 `kind/key` 只有一条记录；再次入队更新 payload 和 generation，保留原 seq。处理器只消费提交后的记录。完成时同时核对 kind、key、seq、generation，旧结果不能抹掉后来入队的内容。

下图描述可观察的队列项和执行尝试，不新增 Ticket/Assignment 状态。撤销队列行不强行终止已运行的处理器；其完成也不能删除后来用同一键入队的新行。

```mermaid
%%{init: {"state": {"nodeSpacing": 100, "rankSpacing": 140}}}%%
stateDiagram-v2
  direction TB
  state "已提交，待调度" as Waiting
  state "处理器正在尝试" as Running
  state "队列行已移除" as Removed
  [*] --> Waiting
  Waiting --> Running: EF01 调度
  Running --> Removed: EF02 同代成功
  Running --> Waiting: EF03 退避<br/>EF04 新代待处理
  Waiting --> Removed: EF05 撤销
  Running --> Removed: EF06 撤销
```

普通失败按原型指数退避并增加 attempts；`Later` 只推迟，不增加失败数。ordered 类型保留先后顺序，前项退避时后项不能越过；quiet 类型的重复失败仍保留记录，但不把该类型的健康状态改为 error。调度器本身失败独立报告。

`start` 之前不执行。`drain` 停止新执行并等待所有实际 Future；退出中失败的操作保留原行，下次启动重试。`idle(kind)` 等待当前可运行工作，不表示所有将来重试的记录都已送达。Kotlin 用串行调度线程对应 JavaScript 的事件循环，处理器返回异步结果，耗时工作在模型、工具或 Source 的执行器中进行。

## 出站消息

`Outbox` 在同一事务中写 receipt 和 reply effect，Source 通过原始 message.id 幂等发送。暂停或 Source 暂不可用时保留 pending；来源不再监听或目标永久消失时记录 dropped；成功才记录 sent。一个工单同一会话的后续消息先等待前项，前项连续失败三次后允许后项继续。

```mermaid
%%{init: {"state": {"nodeSpacing": 100, "rankSpacing": 140}}}%%
stateDiagram-v2
  direction TB
  state "等待送达" as Pending
  state "已送达" as Sent
  state "目标不可用" as Dropped
  state "已撤销待发消息" as Withdrawn
  [*] --> Pending
  Pending --> Pending: OB01 等待<br/>OB02 重复消息
  Pending --> Sent: OB03 送达
  Pending --> Dropped: OB04 目标不可用
  Pending --> Withdrawn: OB05 撤销
  Withdrawn --> Sent: OB06 迟到确认
```

发送途中撤销不能抹掉已经发生的送达事实。迟到确认恢复永久 receipt；再次提交该 ID 不会重新排队。Source 的幂等处理、文字回原对话和语音摘要属于 Assistant 适配。

## 会话收件箱与已读

用户补充一句话时，工作区先把消息保存到 worker 会话的收件箱；当前轮可读取的补充进入 nextStep，下一轮消息进入 nextTurn。模型开始某一步前，宿主把这一步实际采用的消息原子地移入历史，再报告 inputsRead。模型尚未返回时发生网络失败，这些消息仍在历史中，恢复时沿用同一份内容。

这是对原型 AgentDelivery 和 DSH session persistence 的原生适配。SessionInbox 使用独立的 SQLite 数据库保存会话元数据、收件箱和历史，不改变 Engine 的 Ticket 或 Assignment 状态。原型的消息 ID、来源和幂等规则保持不变：普通投递为 dsh-superagent:hash(requestId)，notice 按名称和内容摘要去重；relay/notice 的来源均为程序，不能当成人类新授权。

```mermaid
%%{init: {"state": {"nodeSpacing": 100, "rankSpacing": 140}}}%%
stateDiagram-v2
  direction TB
  state "尚未保存" as Missing
  state "已保存到收件箱" as Queued
  state "已进入会话历史" as Read
  [*] --> Missing
  Missing --> Queued: SD01 排队并提交
  Missing --> Read: SD02 静默注入
  Missing --> Missing: SD03 保存失败
  Queued --> Queued: SD04 重复投递
  Queued --> Read: SD05 步骤采用
  Read --> Read: SD06 重复投递<br/>SD07 重开历史
```

投递确认以 SQLite 提交为准。下一步骤只取 nextStep，新的轮次按保存顺序取两种收件箱；notice 只追加历史，不唤醒模型。投递前重新核对活动会话实例和授权；已销毁或替换的实例不能收消息。取消后保留收件箱，旧 Assignment 的回调由执行器在核心写入前拦截。

消息保存成功与调度成功是两件事。调度抛错后，同 ID 重试必须为仍在收件箱中的消息重新安排处理，再确认投递；已安排的处理不重复唤醒。去重识别本来源或上游兼容的旧来源，别的插件即使使用相同消息 ID，也不能屏蔽新的真实请求。会话重新载入时，执行器仍须按当前授权恢复待处理收件箱。

`session_message` 的 `(session, history_order)` 索引在打开新库或旧库时自动补齐，历史内容与原有顺序不变；空步骤不查询 `MAX(history_order)`。原生会话在新轮次无中断时只复用本轮已读取的已提交历史，修复过程实际写入后再重新读取；活动会话按存储内容与来源复用已解码消息和消息摘要，同一 ID 来源不同或内容变化时分别计算。

验收从另一条数据库连接读取每次提交，关闭后重开核对 ID、来源、顺序与正文；回滚不能留下半条消息；模型故障后的恢复不能重复采用历史输入。会话存储通过不代表 Assistant 或模型已完成接入，接入还需核对实际模型请求、工具结果及回原对话的回执。

## 交付回复义务（D10）

工单的报告已经就绪并作为 relay 送进主会话后，主管仍可能只读了消息就结束回合，没有调用 `orchestrator_reply`。这时用户看到的是工单已完成，对话里却没有交付。D10 为这段空白增加一条有界义务：只催办主管把已有结果发回原对话，不重新运行工单，也不替模型编造回答。

```mermaid
%%{init: {"state": {"nodeSpacing": 100, "rankSpacing": 140}}}%%
stateDiagram-v2
  direction TB
  state "无需回复" as Settled
  state "等待主管回复" as Owed
  state "有界重试中" as Retrying
  state "已通知用户" as Notified
  [*] --> Settled
  Settled --> Owed: D10a ready 结果 relay 已投递
  Owed --> Settled: D10b 调用 orchestrator_reply(result)
  Owed --> Retrying: D10c 回合结束仍未回复，第1次催办
  Retrying --> Retrying: D10e 回合结束仍未回复，第2次催办
  Retrying --> Settled: D10d 调用 orchestrator_reply(result)
  Retrying --> Notified: D10f 重试耗尽，发送可见失败通知
  Notified --> Settled: D10g 之后调用 orchestrator_reply(result)
```

| 边 | 成功去向 | 失败去向 | 可观察证据 |
| --- | --- | --- | --- |
| D10a | Owed | 没有可投递的主会话时保持 Settled | 宿主记录 `delivery.owed`，携带工单 ID 和 relay ID。 |
| D10b | Settled | 回复校验失败仍留在 Owed | 宿主记录 `delivery.replied`，之后不再出现该工单的催办。 |
| D10c | Retrying | 主会话无法接收时保留义务 | 主会话收到 `delivery_reminder`，`attempt=1`，正文明确要求 `orchestrator_reply` 并给出工单 ID。 |
| D10d | Settled | 回复校验失败仍留在 Retrying | 与 D10b 相同的完成事实，且没有第二条催办。 |
| D10e | Retrying | 主会话无法接收时保留义务 | 同一工单收到第二条 `delivery_reminder`，`attempt=2`。 |
| D10f | Notified | 没有可用的原对话通道时只记录失败事实 | Outbox 向原对话写入一条 `delivery-failed` 可见通知；工单终态保持已提交值，不伪造模型正文。 |
| D10g | Settled | 无 | 迟到但有效的 `orchestrator_reply` 清理义务，不再重复通知。 |

义务只从状态为 `ready` 的工单结果 relay 产生，普通 follow-up、等待或失败 relay 不建立义务。每次回合结束最多推进一条边；最多两次催办，第三次仍没有回复就转入可见失败通知。`SuperAgentReplyObligationTest` 用脚本化模型分别复现“首次忽略、催办后回复”和“始终忽略、耗尽后通知”，并从真实收件箱、宿主观察记录和原对话 Outbox 读取证据。

## 运行层组件

配置沿用上游 settings-version:n、settings-revision 和 settings-block-revision:block 三类 KV 记录。一次保存将新快照、当前指针和受影响块的修订一起提交；失败全部回滚，事务边沿用 [SQLite DB01–DB08](../../../data/storage/sqlite-interface.md#事务状态)。测试必须重开存储读取快照和指针，并用失败注入证明没有半次修订。Kotlin 读取配置原始 JSON 时保留对象字段顺序；policyVersion 对应上游 JSON.stringify 的结果，不能经过会重排字段的 JSONObject 再保存。

### Source 注册与运行时装配

每个工作区的 SourceRegistry 使用该工作区的配置和 HealthBoard。配置中已存在但插件未安装的 Source 不再监听；从未配置的未知来源按原型返回默认范围。配置解析失败的已安装来源保留默认字段但禁用；发送目标不在当前范围时，Outbox 按原型留下丢弃回执。

```mermaid
stateDiagram-v2
  direction LR
  state "尚未安装" as Absent
  state "来源已注册" as Registered
  [*] --> Absent
  Absent --> Registered: SR01 注册
  Absent --> Absent: SR02 注册失败
  Registered --> Registered: SR03 拒绝重复注册
  Registered --> Absent: SR04 释放来源
```

SR01 读取注册后的实例与实际健康项；SR02/SR03 核对已有写入者和配置仍未改变；SR04 核对实例消失、旧健康写入被忽略。注册只装配来源能力，监听范围、授权强度和回复结果仍分别由 Source、Policy 和 Outbox 决定。工作区 Runtime 持有串行控制线程和状态目录锁，必须在关闭会话及副作用后才释放数据库和目录锁。

### 工作区关闭屏障

`WorkspaceRuntime` 每个状态目录装配一套 Store、SourceRegistry、Effects、Outbox、MasterAssessor、NativeSessions、WorkspaceExecutor 和 Passes。宿主只提供已绑定的模型/工具、原生目录与后台进程服务、来源读取、日志和当前工作区授权；核心命令均进入工作区同一控制线程。模型和命令的耗时工作在独立线程执行，控制线程不能等待其结束。

```mermaid
stateDiagram-v2
  direction LR
  state "正在打开" as Opening
  state "等待配置" as Paused
  state "运行中" as Ready
  state "等待实际停止" as Stopping
  state "已关闭并释放锁" as Closed
  [*] --> Opening
  Opening --> Ready: RT01 启动就绪
  Opening --> Paused: RT02 配置未就绪
  Opening --> Closed: RT03 初始化失败
  Ready --> Stopping: RT04 停止
  Paused --> Stopping: RT05 停止
  Stopping --> Closed: RT06 资源退出
  Stopping --> Stopping: RT07 退出未确认
  Closed --> [*]
```

RT01 从真实模型会话创建与后台队列启动确认；RT02 不启动模型和派工；RT03 重新获得同一路径的锁证明初始化释放；RT04/RT05 取消实际会话和后台工作；RT06 等待副作用、模型、子进程退出后关闭数据库，再通过另一实例获得锁验证。关闭失败必须返回错误，不能把仍在运行的资源标成已停止。人工只暂停处理时保留数据；与本图的关闭是不同动作。

RT07 同样覆盖最终 disposer 关闭失败：保留尚未确认的资源、数据库、状态目录锁和控制线程。再次停止只重试仍未完成的清理，已经成功关闭的 disposer 不重复调用；全部资源及数据库确认关闭后才能经过 RT06。

状态目录锁同时记录本进程持有者。同进程重复打开须在创建文件句柄前拒绝；POSIX 上关闭同一锁文件的另一个句柄会释放当前进程的锁，不能用“获取失败后关闭新句柄”实现重入检查。RT07 的回归先让持有者执行多次本地重入检查，再从另一 JVM 竞争，确认仍被拒绝；持有进程实际退出后，另一 JVM 才能取得该锁。

### 入站策略和候选评估

`SettingsPolicy` 区分真人/机器分支，处理允许名单、来源监听、admission cell、off/observe/auto 模式和规则匹配。已有明确请求与推断出的主动工作分别保留各自的授权强度；再次执行前用当前来源范围和授权规则检查原 Mandate。仅模型设置或并发数量改变时，不制造新的策略授权版本。已保存的 Mandate 带着策略版本摘要，改动摘要算法或字段顺序会让它们失效。

`MasterAssessor` 将候选按 evalId 写入 assessment effect。暂停时不发，Eval 已替换时旧队列项不再投递；只有候选进入主会话并确认后，核心才记录 candidateDelivered 并开始评估截止时间。上下文读取按当前 Eval 缓存，分页、图片引用和只读仓库资源通过 Source/工具适配端口获取。Eval 已结束、调用取消和读取超时保持不同结果；迟到读取不能恢复已释放的评估缓存。

源上下文的图片引用解析失败按原型记为上下文不可用，已取得的上下文仍可保留；取消仍优先传播。模型工具不能把缺少上下文当成肯定事实，也不能把明确请求塞入只处理推断准入的评估工具。当前测试使用真实 Engine、Effects 和 SQLite，只控制外部 Source I/O 与会话确认；实际主会话模型和工具注册仍需接入。

- `HealthBoard`：每个名称只有一个写入者，旧写入者释放后不能覆盖新状态。
- `Effects`：`handle/enqueue/pending/cancel/start/kick/idle/drain`，队列记录和 Future 各自承担对应事实。
- `Outbox`：`send/status/withdraw/sent`，通过 Source 的 `enabled/channelAllowed/send` 端口工作。
- `Passes` 负责定时和即时处理，同一轮并发请求合并成一次后续处理；与 Effects 共用工作区控制线程。
- `StoreRead` 从当前存储查询摘要、消息、统计和回执；`WorkerSlots` 按原型计算运行中与启动中的占用，并为人类补充保留一个额外位置。
- Runtime 的工作区独占、会话和模型/工具依赖装配继续在此基础上实现。

测试读取真实 SQLite 的 generation、seq、attempts、due 和 receipt，并用 Future 栅栏控制“旧执行尚未结束时来了新内容”。必须覆盖提交/回滚、重开存储、并发上限、顺序阻塞、退避、取消后重入、退出等待、Source 暂缺、永久丢弃和迟到确认。只有外部处理器受控，队列与核心都使用生产实现。
