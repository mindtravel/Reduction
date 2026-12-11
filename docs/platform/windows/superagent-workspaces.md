# 桌面的 SuperAgent 工作区入口

新用户打开桌面即可看到 `personal` 工作区。直接在对话里请 Assistant 修改一张个人卡片，无需先绑定项目目录。Assistant 将已保存的消息和附件交给 `personal` 的 SuperAgent，编辑经个人卡库授权后提交，结果回到原对话。明确指定其他工作区时，消息送到对应的 Engine。配对手机沿用相同的目标选择，额外核对设备授权。

## Personal 默认路由

~~~mermaid
stateDiagram-v2
    [*] --> Empty
    state "无手动工作区" as Empty
    state "Personal 已可用" as Available
    state "Personal 已登记原消息" as Personal
    state "指定工作区已登记原消息" as Explicit
    state "个人卡片已提交" as Saved
    Empty --> Available: PW01 列出内置 Personal
    Available --> Personal: PW02 默认提交原消息
    Available --> Explicit: PW03 提交到明确指定的工作区
    Available --> Available: PW04 拒绝不可用的目标
    Personal --> Saved: PW05 核对个人卡片提交
    Saved --> [*]
    Explicit --> [*]
~~~

用真实工作区目录回执核对 PW01，用各 Engine 的原消息登记记录区分 PW02、PW03 和 PW04。PW05 从个人 SQLite 卡库读取新正文，再在原对话核对交付结果。默认工作区使用应用管理的目录，卡片权限沿用 `WorkflowPolicy`。用户已有的 `personal` 目录绑定和显式卡片权限继续生效。桌面提交省略 `project` 时由宿主选择 `personal`。配对协议仍要求该参数，模型在用户未指定项目时填写 `personal`。选用 Legacy 时，原有 Legacy 路由照常工作。

## 任务 Harness 的宿主边界

桌面设置中的任务 Harness 对当前电脑全局生效，配对手机使用同一个 Harness。这一个 Harness 拥有一套任务数据库、待答、工具回执和活动记录。替换实例时先停止当前实例，确认关闭后再创建并刷新同一 Harness 的新实例。关闭未确认时保留原实例的所有权。关闭、保存、创建或刷新失败时，入口返回该阶段的错误。用户可以明确重试同一次替换。

~~~mermaid
stateDiagram-v2
    state "未启动" as Off
    state "当前 Harness 已就绪" as Ready
    state "等待当前 Harness 停止" as Stopping
    state "停止有实际回执" as Stopped
    [*] --> Off
    Off --> Ready: TH01 只创建首个 Harness
    Ready --> Stopping: TH02 封闭入口并停止当前 Harness
    Stopping --> Stopped: TH03 会话与资源已释放
    Stopping --> Stopping: TH04 关闭未确认并保留原所有权
    Stopped --> Ready: TH05 创建并刷新新 Harness
    Ready --> Ready: TH06 拒绝旧 Harness 的请求和回答
    Stopped --> Stopped: TH07 保存或启动失败并返回错误
~~~

替换的证据包括首个实例与替代实例的创建、关闭和刷新顺序、实际工作区回执、任务与待答统计，以及旧实例的请求未在新实例执行。实例替换前后分别保留原有持久数据。SuperAgent 的 Attention 从当前 Ticket 读取，回答作为已保存的人类输入进入原 Source。Assistant 自己提出的问题单独保存，通过同一个宿主问题入口送回原对话。

## 从原消息到结果

```mermaid
%%{init: {"state": {"nodeSpacing": 100, "rankSpacing": 120}}}%%
stateDiagram-v2
    direction TB
    state "工作区已绑定" as Open
    state "原消息已登记" as Recorded
    state "实际执行中" as Working
    state "结果已保存到对话" as Delivered
    [*] --> Open
    Open --> Recorded: DE01 Assistant 提交原消息
    Open --> Open: DE05 拒绝错误原消息身份
    Recorded --> Recorded: DE02 等待模型配置
    Recorded --> Working: DE03 配置后恢复执行
    Working --> Delivered: DE04 文件和原对话结果读回
    Delivered --> Delivered: DE06 重开不重复执行
```

模型尚未配置时，消息已登记不代表已经派工。任务页分别显示实际主会话状态、候选评估和工单状态；它不从“运行时已启动”推断模型正在工作。结果先由接收设备保存，再通过强回执确认。用户清空对话后不重新显示旧结果。

## 绑定代次

### 与固定上游的职责对应

基准为固定提交 `8c32a9dc5d72c033816c6a8110b37f40cf94fba4`。这里移植的是上游 Runtime 的装配边界，不另建任务规则。

| 上游职责 | 原生装配应保持的行为 |
| --- | --- |
| `deployment.ts` 的 Machine.stateDir；`runtime.ts:91–105` 先锁目录、打开同一 Store 并读取 masterId | 每个个人库/工作区登记一个持久 Machine 位置。目标目录、文件身份和访问权限属于宿主授权快照，不进入持久位置的计算。 |
| `index.ts:20–24` 重启同一 fiber；`runtime.ts:204–218` 恢复原 Session 和 Executor | 替换宿主实例要先等原实例退出，再打开同一目录；不新建空 Store，不改 Ticket 的结束原因。 |
| `settings.ts:175–195` 保存完整块、通知、真实 policyChanged 和延后 restart | 外部宿主权限变化不冒充 policyChanged；SuperAgent 策略变化仍由原 Settings 服务执行。 |
| `runtime.ts:235–260` 停止入口、取消 Session、等待空闲、关闭 Store 后释放锁 | Native Model/工具必须提供真实退出确认。原生资源清理失败时保留所有权是平台适配，不能由“已请求关闭”推断写入者已退出。 |
| `app/http.ts:190–201` 人类 stop/retry 与 settings.save | UI 操作调用同一 Engine/Settings 端口；本机/Phone 授权由宿主门检查，不能复用旧 orchestrator 工单状态。 |

对照源：[Machine](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/deployment.ts#L14)、[Runtime](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/app/runtime.ts#L91)、[Settings](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/app/settings.ts#L175)、[保留同一 Ticket 的回归](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/tests/runtime.spec.ts#L408)。

以下绑定图描述对外授权代次，持久 Machine 与下方状态保持图独立。既有临时实现将二者混为一体，这是要纠正的移植偏差。

工作区的持久身份与授权代次是两件事。同库、同项目、同根目录只修改读写或卡片权限时，Core、Session、Delivery、原件和工具回执仍使用原来的工作区身份与目录。对外授权 scope 换代，旧调用被拒绝；已经保存的任务、决策、来源与交付记录不清空。权限适配本身不伪造 Engine.policyChanged；真正修改 SuperAgent policy 时才调用上游同一服务。

授权登记以同一顺序读取配置和写入登记库。旧配置的读取不能覆盖已经写入的新授权代次。读取配置先进入个人库事务，再进入登记锁，供卡片和交付回调复核授权。DBI03 核对慢速旧配置读取、并发的新权限读取、个人库事务中的授权复核和提交后读回的实际 scope。

```mermaid
stateDiagram-v2
    direction LR
    state "未绑定" as Absent
    state "绑定有效" as Bound
    [*] --> Absent
    Absent --> Bound: DBI01 建立绑定
    Bound --> Bound: DBI02 同绑定重开<br/>DBI03 根目录或权限变化
    Bound --> Absent: DBI04 解除绑定
    Absent --> Bound: DBI05 重新绑定
```

`native-runtime/workspace-bindings.sqlite3` 保存工作区绑定代次，比较当前库、目录真实身份、读写权限与卡片权限。进程重开沿用同一代次；解除后重新绑定，即使路径相同也换代。新运行时的数据库放在独立的 `superagent-workspaces` 子目录。现有卡片库继续使用原库，旧任务、工单和执行数据库保留原样，桌面入口不再构造旧 orchestrator 执行器。

## 权限变化后的持久状态

```mermaid
stateDiagram-v2
    direction LR
    state "原工作区有任务和回执" as Saved
    state "原状态在新授权下可读" as Retained
    [*] --> Saved
    Saved --> Retained: WI01 权限变化并重开
    Retained --> Retained: WI02 拒绝旧授权<br/>WI03 重发原消息<br/>WI04 再次重开
```

WI01 读回相同 masterId、Ticket、Trigger 和状态目录；WI02 实际旧 Assistant 工具与旧 UI scope 均失败；WI03 返回 duplicate，原文件只写一次；WI04 再次打开后历史与任务仍在。这组检查纠正了先前“新授权必须产生空任务库”的错误断言。

## 退出与停止

关闭桌面后端时，先停止接受 HTTP 请求，再取消各工作区并等待实际模型和工具退出。没有退出的模型仍算在途，关闭不能先返回成功。强制杀进程可能跳过 JVM 关闭钩子，下一次启动仍按已有 Runtime 的中断恢复规则读回。

```mermaid
stateDiagram-v2
    direction LR
    state "执行中" as Running
    state "等待实际退出" as Draining
    state "已关闭" as Closed
    [*] --> Running
    Running --> Draining: DS01 后端收到退出信号
    Draining --> Draining: DS02 模型尚未退出
    Draining --> Closed: DS03 释放模型并确认关闭
    Closed --> [*]
```

宿主集成用例在独立 JVM 中启动真实工作区，让受控模型停在工具调用前，再给 JVM 发退出信号。测试先核对关闭钩子已进入、进程仍活着且尚无关闭回执；释放模型后，再核对进程结束、关闭回执和工作目录没有迟到写入。

## 平台装配细节

### 关闭失败后重试

清理失败的工作区保留原 Runtime 和未释放资源。再次明确关闭时，管理器重试同一资源；不能仅返回上次失败，也不能丢掉实例并开一个替代工作区。关闭确认后才释放会话数据库、绑定锁和交付桥。

```mermaid
stateDiagram-v2
    direction LR
    state "持有运行时" as Owned
    state "清理失败且仍持有" as Failed
    state "关闭已确认" as Closed
    [*] --> Owned
    Owned --> Failed: DO01 首次关闭失败
    Failed --> Failed: DO02 重试仍未释放<br/>DO04 阻止替换绕过
    Failed --> Closed: DO03 实际释放后重开
    Closed --> [*]
```

集成用例在实际桌面所有者的 worker 模型上注入释放失败。分别读取关闭尝试次数与是否已释放，随后允许释放，再重开同一库，检查原文件只写一次、已完成的模型请求没有重放。

`DesktopSuperAgent` 组合已有 `DesktopWorkspaces`、`DesktopSuperAgentWorkspaceHost`、`RuntimeServices` 和 `SuperAgentConversationDelivery`。手机读操作等待 Runtime 时不持有设备授权锁，返回前再次核对授权；停止和重试把授权门放到 Runtime 控制线程内的实际操作处。Hub 的短授权门按设备锁、设置锁的顺序进入；没有在这些门中等待 Runtime future。

工作区 Shell 和 prepare 都从已提交的禁止命令列表生成只读 PATH 包装程序。它沿用上游命令名查找方式，保留既有工具隔离与取消机制，不改核心 Settings schema。界面上的停止和重试直接调用 Engine 的人类控制入口。

Assistant 把对话澄清和交付回执保存在应用会话库 `native-runtime/session-log.sqlite3`，答复与待投递消息在同一笔 SQLite 事务提交。这个文件里的 `session_event` 是只追加的事实日志，回执和问题表是它的投影；固定版本引擎的 `orchestrator.sqlite`、`sessions.sqlite` 仍是可重建缓存。原对话保存成功后确认投递，重开时按当前工作区和设备授权重试。工单的待回答事项继续由 SuperAgent Engine 管理。

### Assistant 对话澄清

```mermaid
stateDiagram-v2
    [*] --> Open
    Open --> Queued: AQ01 保存答复和待投递消息
    Open --> Archived: AQ02 收起问题
    Open --> Open: AQ03 拒绝过期工作区或问题
    Queued --> Queued: AQ04 收件失败或授权已变化
    Queued --> Delivered: AQ05 原对话已保存并确认
    Delivered --> Delivered: AQ06 重送相同答复
    Archived --> [*]
    Delivered --> [*]
```

重开测试从真实数据库回读等待投递的消息，记录稳定投递 ID，并验证接收失败后仍能重试。重复答复不产生第二条已确认消息。归档和无权提交不写对话。

## 验证范围

集成测试使用隔离个人库、实际 Conversation、Assistant 工具、Engine、原生 Shell、设备回执和 SQLite，核对真实文件及原对话持久化。受控模型只决定工具调用；文件操作、存储和投递均使用生产实现。真实服务模型、物理语音、完整发布门禁和旧数据封存仍需另行验收，编译通过不能替代这些证据。

真实 DeepSeek 并发验收是可选的联网观察，不在发版阻塞路径。Assistant、主管、Worker 和子 Agent 都使用 `deepseek-flash`。两个子 Agent 各自使用工作区工具，成功的 HTTP 流必须在时间上重叠。测试还读回所选工作区生成的文件、原对话结果和另一工作区的工单数。需要观察时，把 `REDUCTION_TEST_DEEPSEEK_AUTH_FILE` 设为已授权 OpenCode 文件在当前系统上的绝对路径。Linux/WSL 运行 `bash gradlew :dev:checks:integration:desktop-windows:runSuperAgentDeepSeekConcurrency`；Windows 运行 `.\gradlew.bat :dev:checks:integration:desktop-windows:runSuperAgentDeepSeekConcurrency`。JavaExec 根据当前 JVM 加载对应桌面发行版。回执为 `dev/checks/integration/desktop-windows/build/reports/superagent-deepseek-concurrency/live-result.json`；`prepare` 发现通过的回执时记录为证据，缺少回执时记录 `liveAcceptance: "not-run"`，仍可封存。


连续改授权再解绑时，DBI03 与 DBI04 的刷新可以遇到已经被替换的绑定。刷新只回收匹配的所有者，同时等待匹配的在途关闭。显式停止仍校验请求的绑定。测试用不同代次分别执行过期停止和刷新停止，再读回仍在使用的新 Runtime。
