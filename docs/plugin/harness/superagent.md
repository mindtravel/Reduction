# SuperAgent 工作区

SuperAgent 为每个工作区运行一套独立引擎。用户通过助手交代工作，工作区接收已保存的原消息，决定接单、关联已有工作或忽略；执行器调用获准的模型和工具，结果回到原对话。补充、停止和重试仍操作同一套记录。

core 和 runtime 最初移植自公开的 SuperAgent 原型，现在是 Reduction 自己维护的代码，不再与上游对齐。修改时保持类型含义、事务边界、错误和重试语义的一致，并同步改测试和本文；不另造第二套任务机制。

## 领域模型

| 结构 | 表达的事实 | 约束 |
| --- | --- | --- |
| ActorRef / ThreadRef / ChannelRef | 来源自己的用户、线程和出站地址 | 由 Source 适配，核心不解释原生地址字段 |
| Trigger | 不可变事件，以及评估、投递、回交记录 | 正文和 metadata 是不可信输入；投递去向不是新授权 |
| Thread / Evaluation / Decision | 线程订阅、当前评估及其决定 | 保留主线程、批次和同线程评估规则 |
| Ticket / Mandate | 获准工作的范围、来源和授权依据 | 工作的持续身份，不再套一层工单 |
| Assignment / Execution | 一次派工及执行位置 | 与 Ticket 的业务结束分开，进程状态由执行端口报告 |
| TicketInput / Report | 工作输入和执行方汇报 | 保留输入来源语义及已送达、已读区别 |
| Thread.subscriptions / Follow | 任务与线程的关联 | 保留多对多关系，不自动转成任务 DAG |
| OutboundMessage / Receipt | 待发消息及投递事实 | 模型总结或传输已排队不等于接收端确认 |

一个 Trigger 的重复接受仍对应原 Ticket；独立 Trigger 可形成并行 Ticket。保留多对多订阅、反馈和回交；不添加父任务、协调 Ticket 或隐藏合并。`ready` 不统一进入人工验收，是否结束由 core 的完成规则决定。

## 三种身份与三类控制

必须分开：

1. **持久工作区位置**：宿主提供固定状态目录，运行时在同一目录打开存储和会话数据。同一工作区只改权限不能换空库。
2. **当前宿主授权**：目录、卡片、设备和调用权限。在真实操作处检查，不能用它计算核心数据库位置。
3. **当前运行实例与资源生命周期**：运行时、会话、模型和工具的实际 owner。重开可以换实例，旧实例的取消和退出确认不能靠字符串相同或数据库状态推断。

| 操作 | 含义 | 不能改写成 |
| --- | --- | --- |
| Settings.pause | 暂停评估、派工、工作输入投递和出站推进，记录暂停时间 | 取消已运行会话或结束所有 Ticket |
| Engine.stopTicket | 标记人工停止并结束活动派工，保留 Mandate 快照与历史 | 应用重启或宿主权限更新 |
| Runtime.stop / restart | stop 只回收当前实例并保留恢复数据；另行 restart 才重开 | 创建空 Store 或把原任务记成人工停止 |

## 运行层

```mermaid
flowchart TB
  Input["已保存的原消息<br/>Assistant Source"] ==> Runtime["每工作区 Runtime<br/>Engine / Store / Policy<br/>Settings / Prompts / Effects / Outbox / Passes"]
  Runtime ==> Executor["Sessions / Executor 接口"]
  Executor -.-> Native["模型 / 工具 / 卡片 / 权限 / 日志"]
  Runtime ==> Output["Source 交付<br/>原对话与语音结果"]
  classDef result fill:#174c4c,color:#fff,stroke:#123f3f,stroke-width:3px;
  class Runtime,Output result;
```

`WorkspaceRuntime` 每个状态目录装配一套 Store、SourceRegistry、Effects、Outbox、MasterAssessor、NativeSessions、WorkspaceExecutor 和 Passes。宿主只提供已绑定的模型、工具、原生目录、后台进程服务、来源读取、日志和当前工作区授权。核心命令进入工作区同一控制线程；模型和命令的耗时工作在独立线程执行，控制线程不等待其结束。

### 持久化副作用

`Effects` 使用固定上游的 `effect` 表。一个 `kind/key` 只有一条记录；再次入队更新 payload 和 generation，保留原序号。处理器只消费提交后的记录。完成时同时核对 kind、key、seq、generation，旧结果不能抹掉后来入队的内容。

普通失败按指数退避并增加尝试次数；只推迟不增加失败数。ordered 类型保留先后顺序，前项退避时后项不能越过；quiet 类型的重复失败仍保留记录，但不把该类型健康状态改为 error。`start` 之前不执行；`drain` 停止新执行并等待实际任务结束；退出中失败的操作保留原行，下次启动重试。

### 出站消息

`Outbox` 在同一事务中写 receipt 和 reply effect，Source 通过原始消息 ID 幂等发送。暂停或 Source 暂不可用时保留 pending；来源不再监听或目标永久消失时记录 dropped；成功才记录 sent。一个工单同一会话的后续消息先等待前项；前项连续失败三次后允许后项继续。发送途中撤销不能抹掉已经发生的送达事实。

### 会话收件箱

用户补充一句话时，工作区先把消息保存到 worker 会话收件箱；当前轮可读取的补充进入下一步，下一轮消息进入下一轮。模型开始某一步前，宿主把这一步实际采用的消息原子地移入历史，再报告已读。

会话收件箱使用独立 SQLite 保存元数据、收件箱和历史，不改变 Engine 的 Ticket 或 Assignment 状态。普通投递按请求 ID 去重；notice 按名称和内容摘要去重。投递确认以 SQLite 提交为准；调度抛错后同 ID 重试必须为仍在收件箱中的消息重新安排处理。

## Source、策略与评估

每个工作区的 SourceRegistry 使用该工作区配置和健康状态。配置中已存在但插件未安装的 Source 不监听；从未配置的未知来源按原型返回默认范围。配置解析失败的已安装来源保留默认字段但禁用；发送目标不在当前范围时，Outbox 留下丢弃回执。

`SettingsPolicy` 沿用真人、机器分支、允许名单、来源监听、准入单元、off/observe/auto 模式和规则匹配。已有明确请求与推断出的主动工作分别保留授权强度；再次执行前用当前来源范围和授权规则检查原 Mandate。仅模型设置或并发数量改变时，不制造新的策略授权版本。

`MasterAssessor` 将候选按评估 ID 写入 assessment effect。暂停时不发；评估已替换时旧队列项不再投递。只有候选进入主会话并确认后，核心才记录候选已交付并开始评估截止时间。上下文读取按当前评估缓存，分页、图片引用和只读仓库资源通过 Source 或工具适配端口获取。

## 设置、提示词与管理

配置沿用 `settings-version:n`、`settings-revision` 和 `settings-block-revision:block` 三类 KV 记录。一次保存将新快照、当前指针和受影响块修订一起提交；失败全部回滚，重开存储能读回同一快照和指针。

提示词保存完整版本、历史、预览和默认值基线；保存与实际采用版本分开。模型请求采用哪个版本要能从真实请求核对，不能只凭设置页显示。

管理接口以上游 `app/http.ts` 与 `app/views/*` 的完整路由为准：状态概览、来源、线程、Trigger、Decision、Ticket、执行控制、设置与历史、模型、提示词和会话读取。每条路由标注已移植、已接宿主、已验证或缺失。保留路由合同不等于强制安装所有 Source；已保存但未安装的 Source 仍展示配置和未安装状态。

## 执行器、工具与资源

复用现有 Shell、文件、卡片、原件和权限原语。上游执行器仍决定工作生命周期；适配层只提供实际启动、输入、结果、取消和退出事实。

- 工具调用按 `ToolSpec → ChatTool → ToolRegistry` 装配；同一注册实例产生声明并承担执行。
- worker 工具目录按工作区授权绑定；界面保存的调用和旧任务恢复的调用共用同一实现，宿主在调用时重新检查授权。
- 实际权限保存入口必须等待原生 owner 停止；全局插件注册回调要完整接到原生工厂，接口存在不代表已接通。
- 后台工作和子 Agent 由执行器负责工单归属、并发名额、轮次结束后的等待、结果回传和停止清理；实际进程与会话由原生运行服务创建、登记、等待和释放。子 Agent 继承父工单的工具限制，工单结束后不能继续取得执行权限。

## 数据保护与切换

三类数据分别识别：

1. **用户业务资料**：个人库、卡片与原件、设置、聊天、配对和正式提示词，必须保留。
2. **旧任务资料**：可以退出当前生产路径，但先停止旧生产者、取得一致备份并核验；不要求迁移旧任务语义。
3. **本次原型产生的新核心数据**：先列目录、库身份和业务身份，给出可核验映射与冲突报告，不能悄悄选择空库或自动拼接多个库。

个人库 schema 与 SuperAgent Store schema 是两套版本体系，不能因为都使用 SQLite 就互相载入或套用迁移。重构不同时执行生产迁移；迁移和安装使用标准流程，并分别验证原件、业务记录、当前配置和进程退出。

## 尚需核实的边界

- DSH Session、Agent、workspace、tools、subprocess 等依赖在 Kotlin 中没有可直接载入的同一服务；需逐项报告现有 Reduction 能承接的合同和缺失接口。
- 原客户端组件优先尝试复用源码，仅替换宿主壳、API transport 和能力入口；没有 Session 导航时明确不可用，不能跳到普通聊天冒充同一会话。
- 工作区根目录变更、移动或改名、跨个人库的身份规则仍需明确，不能从“同根权限变化必须保留”推导出所有场景都能自动合库。
- 模型资源卡片投影不是原 panel ViewHost；底层查询存在不等于过滤、统计、分页、历史和链接已经移植。
