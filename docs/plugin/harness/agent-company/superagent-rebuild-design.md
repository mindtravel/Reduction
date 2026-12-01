# SuperAgent Kotlin 整体重构设计（评审稿）

**状态：用户已同意按本文开始整体重构；实现与验收仍未完成。** 按固定上游的模块、数据结构和调用链推进。能照搬的就照搬；不能直接复用的部分，列出依赖差异、现有接口和缺口，不自行添加另一套业务机制。当前工作树已有实现和候选改动都要接受这份对照，不能按已有代码反过来定义完成。

## 1 用户最终应该看到什么

用户通过 Assistant 向某个工作区交代工作。该工作区的 SuperAgent 接收已保存的原消息，决定接单、关联已有工作或忽略；执行器调用获准的模型和工具，结果回到原对话。用户补充、停止或重试时，仍操作同一套 SuperAgent 记录。

例如，A、B 两个工作区正在工作。用户收窄 A 的写权限后，A 的旧调用不能越过新的宿主权限；A 原来的任务、决策、会话和回执仍应存在。B 是否受影响，要按实际访问范围判断，不能因为全局目录列表变了一项就停掉 B。这里必须区分 SuperAgent 的业务策略、本机工具权限和运行实例生命周期。

目标仍是 **Kotlin 等价移植，每工作区一个 Engine**。仅适配 Assistant、模型、工具/卡片/权限/原生能力、日志。保留个人库、卡片、设置、聊天和配对数据。旧 Reduction 任务语义不约束新设计，也不需要把旧工单转换成新 Ticket。

本文不授权安装、发布、清空资料、自动合并任务库或改写用户正式提示词。

### 用户确认的模块归属

用户进一步明确按以下结构实现。这是本次重构的目标；当前旧路径中的候选仍须迁移，不能只改目录名称。

- `runtime/api` 定义工作区、已保存原消息与附件、执行引用和结果回执等公共契约。执行引用必须绑定创建它的 harness，工作区后来切换内核不改变旧执行的归属。
- `plugin/standard/agent-company` 负责对话派工、跟进与结果回原对话，只依赖公共契约。它不认识 SuperAgent 的 Ticket、Eval、Assignment 或 PolicyJson。
- `plugin/harness/superagent/core` 保留独立 Gradle 领域模块；`runtime` 保存上游 Store、Policy、Session、Executor 与编排工具；`adapter` 实现公共交接契约并构造上游 Trigger；`panel` 保存 SuperAgent 专属页面和固定上游资源。
- OpenCode 与未来作为执行内核接入的 Codex、Hermes 平级位于 `plugin/harness`。此次不创建没有实现的 Codex/Hermes 假能力。
- 平台负责注册可用 harness、选择当前工作区实例及设备授权。模型选择复用现有模型模块；实际工具执行归工具模块；日志与会话采集复用现有模块。
- 按用户指定的 `tests/plugin/standard/agent-company`、`tests/plugin/harness/superagent/{core,runtime,adapter,panel}`、`tests/platform`、`tests/integration` 和 `tests/support` 组织本次迁移的测试。对应 Gradle 模块仍执行其测试，测试归属检查、入口和归档规则一同调整。此明确目标优先于此前就近测试目录约定。

文字与语音共用派工链：voice 听写 → chat 保存原消息 → agent-company 核验并交给选定 harness → harness 执行 → 携带原消息和原 harness 身份返回 → agent-company 投递原对话 → voice 按需播报。结果通知与查询不得按工作区当前选择重新解释旧执行引用。

先拆 AssistantIngress 的信任边界：原消息、附件和授权核验由 standard/agent-company 调用宿主完成；核验有效期间的同步提交边界必须保留，不能先取快照、释放授权，再异步写入。Trigger、ThreadRef、Engine.receive 结果的 SuperAgent 解释归 adapter。迁移时同时验证跨 harness 切换后查询旧执行，以及撤权或附件变化后的拒绝。

## 2 对照基准与“照搬”的含义

固定上游：[deepseek-ai/dsh-superagent-prototype，8c32a9dc5d72c033816c6a8110b37f40cf94fba4](https://github.com/deepseek-ai/dsh-superagent-prototype/tree/8c32a9dc5d72c033816c6a8110b37f40cf94fba4)。

后端不能把 TypeScript 文件直接放进 Kotlin 编译器；这里的直接移植是保持类型含义、算法、事务边界、调用顺序、错误和重试语义，并建立逐文件及逐用例对应。前端本来运行 JavaScript，应优先调查原源码构建复用，而不是先重写一套交互。

| 分类 | 执行规则 |
| --- | --- |
| 可直接移植 | 按上游实现和测试移植；不另起同义领域模型，不加默认审批、协调任务或隐藏合并。 |
| 有现成宿主接口可适配 | 用最薄的接口连接现有能力；写清差异来自哪里，观察真实调用和结果。 |
| 依赖缺失或行为无法对应 | 报告具体接口、影响和未决点；不填假成功，不把新增机制称作等价移植。 |
| 现有代码偏离上游 | 替换偏离的结构和测试；不得只补一个分支让旧断言继续通过。 |

已有 [上游参考合同](../../../../dev/checks/plugin/harness/superagent/README.md)仍用于定位固定源码和原始测试。早期 [Kotlin 计划](superagent-kotlin-plan.md)中的 DAG、协调 Ticket、强制 Chief 验收等条款已作废，不能混回本设计。

## 3 上游的完整结构

上游 Runtime 是装配与生命周期所有者，Engine 是领域规则所有者。Store 保存事实，Settings、Prompts 等服务使用同一个 Store 和 Engine。界面通过 HTTP 投影和操作入口访问这些服务。

```mermaid
%%{init: {"flowchart": {"useMaxWidth": false, "nodeSpacing": 24, "rankSpacing": 38}}}%%
flowchart TB
    Input["已保存的原消息<br/>Assistant Source"] ==> Runtime["每工作区的 Runtime<br/>Engine / Store / Policy<br/>Settings / Prompts<br/>Effects / Outbox / Passes"]
    Runtime ==> Executor["Sessions / Executor 接口"]
    Executor -.-> Native["Reduction 原有接口<br/>模型 / 工具 / 卡片<br/>权限 / 日志"]
    Runtime ==> Output["Source 交付<br/>原对话与语音结果"]
    classDef result fill:#174c4c,color:#fff,stroke:#123f3f,stroke-width:3px;
    class Runtime,Output result;
```

图中的模块名称和职责来自上游；虚线是需要核实的原生接口连接，不表示已全部接通。

| 上游模块 | 应保持的职责 | 当前本地对应与处置 |
| --- | --- | --- |
| `src/core/*` | Trigger、Thread、Ticket、Assignment、Mandate、Decision、TicketInput、Follow 及领域规则 | `src/superagent/core/*` 已有移植和参考重放；保留正确部分，继续逐规则对照。 |
| `src/policy.ts` | 策略解析、请求者和规则判定、策略版本影响 | `src/superagent/policy/*`；不得塞入桌面目录权限或设备认证。 |
| `src/app/store.ts`、`store-*` | 领域事实、Receipt、版本与效果的事务提交 | [Store.kt](../../../../plugin/harness/superagent/runtime/src/superagent/app/Store.kt)及拆分文件；核对 schema、原子性和读回，不另建任务真值。 |
| `src/app/runtime.ts` | 装配、setup、初始化、恢复、停止、Store 与锁的所有权 | [WorkspaceRuntime.kt](../../../../plugin/harness/superagent/runtime/src/superagent/app/WorkspaceRuntime.kt)；原生资源确认属于接口差异，不能改变 Ticket 业务状态。 |
| `src/app/settings.ts` | 完整块保存、版本冲突、策略通知、暂停、生效步骤 | [RuntimeSettings.kt](../../../../plugin/harness/superagent/runtime/src/superagent/app/RuntimeSettings.kt)；HTTP 入口直接调用它。 |
| `src/app/prompts.ts` | 提示词版本、历史、预览、默认值基线 | [RuntimePrompts.kt](../../../../plugin/harness/superagent/runtime/src/superagent/app/RuntimePrompts.kt)；保存与实际采用版本分开。 |
| `src/app/effects.ts`、`outbox.ts`、`passes.ts` | 持久效果、投递和调度推进 | 同名 Kotlin 文件；保持排序、重试和暂停语义，不增加第二个 scheduler。 |
| `src/app/sessions.ts`、`executor/dsh.ts` | 使用 DSH Agent/Session、投递输入、派工与资源回收 | [NativeSessions.kt](../../../../plugin/harness/superagent/runtime/src/superagent/session/NativeSessions.kt)、[WorkspaceExecutor.kt](../../../../plugin/harness/superagent/runtime/src/superagent/executor/WorkspaceExecutor.kt)已有原生实现；这是重点待核接口，不能仅凭类名相似认定等价。 |
| `src/sources/registry.ts`、SourceHost | Source 的身份、上下文、策略和通道 | [SourceRegistry.kt](../../../../plugin/harness/superagent/runtime/src/superagent/sources/SourceRegistry.kt)及 Assistant Source；未安装 Source 不假装可用。 |
| `src/app/http.ts`、`app/views/*` | 纯查询投影，以及转交已有服务的操作 | 当前 Kotlin 查询投影不完整，候选管理入口只有部分操作；应列完整路由覆盖后按原结构移植。 |
| `src/client/*` | 展示、草稿、冲突合并、预览和操作反馈 | 优先复用原源码；现有手写管理 UI 是候选稿，不是目标架构或等价证明。 |

详细依据：[Runtime](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/app/runtime.ts)、[HTTP](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/app/http.ts)、[Settings](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/app/settings.ts)、[Sessions](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/app/sessions.ts)。

主要难点是 DSH 服务依赖、宿主权限、持久身份和原界面 API 合同的对应。单项测试通过不足以说明完整装配已经成立。

### 不能改成另一套任务系统

- 一个 Trigger 的重复接受仍对应原 Ticket；独立 Trigger 可形成并行 Ticket。
- 保留上游多对多订阅、反馈和 handback；不添加父任务、协调 Ticket 或任务 DAG。
- `ready` 不统一进入人工/Chief 验收。有无 follows、是否结束，由上游规则决定。
- 人工停止与执行方结束不同；恢复和新输入必须按上游处理，不能统一成“消息来了就重启”。
- 运行时停止、模型重试、工具资源退出和 Ticket 结束是不同事实，不能互相代替。
- 不使用旧 ChiefOffice、WorkOrder、AgentWorkflow 的状态来解释新 Engine。

## 4 模块边界怎样收敛

模块化的目的，是让一个职责只有一个所有者。不是为每个校验函数再造一个 service。

1. **核心领域**：保持上游 `core` 的类型和端口，不依赖 Desktop、Phone、UI、模型提供方或旧任务类。
2. **应用服务**：按上游 `app / policy / executor / sources / infra` 组织，组合同一个 Engine、Store 和服务。Settings/Prompts 的保存逻辑不复制到 HTTP 或 UI。
3. **四类原生适配**：只承接原消息/原对话、模型、工具与授权、日志。优先使用已有接口，明确谁创建资源、谁取消、谁确认退出。
4. **宿主装配**：Desktop/Android 负责选择个人库和工作区、认证调用方、连接平台资源；不解释 Ticket 规则。
5. **管理客户端**：消费上游兼容的接口和状态，不从本地缓存、按钮点击或工具开始事件推断任务成功。

当前 `agent-company` 同时包含旧实现和新移植，且 Desktop 仍引用部分旧 activity/执行器代码。重构时应逐条断开旧任务生产链；纯工具执行记录若仍有合法用途，应归回工具模块，不能继续作为 SuperAgent 任务列表或恢复依据。是否删除某个类，要以生产调用图为依据，不能按名称批量删文件。

具体 Gradle 模块拆分随依赖检查确定。验收要求是核心能独立验证、依赖方向明确、旧任务实现不能被新入口调用；不能以“新增了几个模块”代替这些证据。

本次静态依赖核对表明，当前 `superagent/core` 的显式 import 只有 JDK 与 `org.json`，未发现平台、模型或旧任务包 import；但它仍编译进 `agent-company`，该模块同时导出 `runtime/assembly`、权限、技能等广泛依赖。因此“源码包已分开”和“编译边界已隔离”是两项不同结论，后者尚未由当前结构证明。

应用层的 `app / sources / policy` 之间已有类型引用，应先按上游职责核对这些引用，再决定编译单元；不要求每个目录都变成独立 Gradle 模块。第一项边界验收应是 Core 仅靠其实际依赖独立编译和重放，而不是先批量移动所有文件。

当前代码按以下方式处理：

| 处置 | 内容 |
| --- | --- |
| 保留并复核 | 已有 Core/Policy/Store 移植、参考测试，以及模型、卡片、个人库、配对、日志的现有接口。已经正确的代码不为“重构”重写一次。 |
| 替换偏差 | 授权决定状态目录、旧任务真值混入新入口、后台 Policy 隐式合并、额外冲突确认等无上游依据的行为和相应断言。 |
| 继续作为候选 | 当前登记表/升级逻辑、七动作管理封装、手写管理 UI、DSH 服务的原生替代实现。分别核必要性和完整合同，不能因已经写出就保留。 |
| 明确未接通 | 缺失的原 API 投影、Session 导航、部分插件能力和完整真实模型/语音旅程；不填空数据冒充支持。 |

## 5 数据结构、身份和所有权

### 5.1 业务数据照上游

领域记录、键、索引和状态含义以固定上游 schema 与 core 类型为准。Kotlin 类型可以表达得更严格，但不能新增同义的需求单、执行单或验收状态来包住 Ticket。

原消息和原对话是 Assistant 适配层的事实。它们必须来自真实个人库，不能由模型填写身份、伪造正文或把“已排队”改写成“已送达”。模型与工具的本地资源记录可以存在，但不能成为第二套 Ticket 状态。

| 上游数据结构 | 表达的事实和关系 | 重构约束 |
| --- | --- | --- |
| ActorRef / ThreadRef / ChannelRef | Source 自己的用户、线程和出站地址 | 由 Source 适配，Core 不解释 native 地址字段。 |
| Trigger / TriggerDisposition | 不可变事件，以及它经过评估、投递、handback 的记录 | 正文和 meta 是不可信输入；投递去向不是新的授权。 |
| Thread / Evaluation / Decision | 线程订阅、当前评估及其决定 | 保留主线程、批次和同线程评估规则，不能按每条消息机械建任务。 |
| Ticket / Mandate | 获准工作的范围、来源和授权依据 | 工作的持续身份；不再套一层 WorkOrder。 |
| Assignment / Execution | 一次派工，以及执行位置等描述 | 与 Ticket 的业务结束分开；真实进程状态由执行端口报告。 |
| TicketInput / Assignment.report | 工作输入和执行方汇报；ReportState 定义汇报状态 | 保留 trigger、resumed、policy-changed 等来源语义及已送达/已读区别。 |
| Thread.subscriptions / Follow | 任务与线程之间的关联 | 多对多关系按上游处理，不能自动转成依赖图。 |
| OutboundMessage / app.Store 的 Receipt | 待发消息及投递事实 | 不把模型写的总结或传输已排队当作接收端确认；应用层投递记录不反过来成为 Core 业务规则。 |

完整字段和端口以 [core/model.ts](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/core/model.ts) 和 [core/ports.ts](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/core/ports.ts) 为准。这里说明关系，不重新设计 schema。Assessor/Executor 在 Core 命令中接到的调用负责排队；实际 I/O 完成后，通过上游规定的 Engine 回调报告，不能在 Core 事务里同步等待模型或进程。

### 5.2 必须分开的三种身份

| 概念 | 所有者及用途 | 变化规则 |
| --- | --- | --- |
| 持久工作区 / Machine 位置 | 宿主提供固定 stateDir，Runtime 在其中打开 Store 与 Session 数据 | 同工作区仅改权限不能换空库；新实例继续读原 masterId 和记录。 |
| 当前宿主授权 | 现有目录、卡片、设备、库身份和调用权限 | 在真实操作处检查。其 scope/版本不能拿来计算 Core 数据库位置。具体版本来源需核现有接口，不预设再加一套账本。 |
| 当前运行实例与资源生命周期 | Runtime、Session、模型和工具的实际 owner | 重开可以换实例；旧实例的取消和退出确认不能靠字符串相同或数据库状态推断。 |

现有 `WorkspaceRuntimeConfig`、`AgentDirectory / WorkspaceGrant`、`AssistantWorkspaceAccess`、配对 generation 和 Runtime/CancelSignal 是应先核查的载体。优先明确这些已有结构的职责和字段含义，不先增设一组同义注册器、协调器或镜像库。授权信息留在宿主选择 Runtime 的边界，不塞进上游 Settings/Policy/Prompts 的业务请求体。

```mermaid
%%{init: {"flowchart": {"useMaxWidth": false, "nodeSpacing": 24, "rankSpacing": 38}}}%%
flowchart TB
    Machine["持久工作区 / Machine"] ==> Dir["固定 stateDir"]
    Instance["当前 Runtime 实例<br/>采用当前宿主授权"] -.-> Dir
    Dir ==> Core["Store：任务、决策、回执<br/>Session：历史与待处理输入"]
    classDef result fill:#174c4c,color:#fff,stroke:#123f3f,stroke-width:3px;
    class Core result;
```

上游 `runtime.ts:91–105` 始终打开 Machine.stateDir 下的同一 SQLite 并读取持久 masterId；`index.ts` 的 restart 重启原 fiber。`tests/runtime.spec.ts:408` 还验证策略改变后保留原 Ticket，而非创建新库。[固定用例](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/tests/runtime.spec.ts#L408)

当前原型曾把授权 binding 纳入状态路径，权限变化后旧任务不可见。此偏差已有真实失败测试，初步修正有一条定向绿灯；但 `DesktopWorkspaceRegistry` 的登记表和升级逻辑仍是候选，不代表整个登记设计已经通过审阅。最终方案要复用或对应 Machine 配置，不能在运行时继续叠加隐式旧库转换。

不同根目录重绑、工作区移动/改名、跨个人库的身份规则仍需明确。不能从“同根权限变化必须保留”推导出所有场景都可以自动合库。

### 5.3 三类权限不混用

| 权限 | 正确入口 | 不应发生的替代 |
| --- | --- | --- |
| SuperAgent Policy / Mandate | 原 Settings 服务和 Engine.policyChanged | 不用桌面目录 grant 伪造业务策略变化。 |
| 原生工具访问范围 | 已有工具、卡片和本机授权接口 | 不因授权变化人工结束 Ticket，不靠停全部工作区掩盖范围判断。 |
| UI / Phone 调用权限 | 现有本机同源检查、配对、peer/generation、库和 scope | 不信模型传入的身份，不在实际 mutation 时丢弃已验证的 scope。 |

权限保存的已知约束是：不能在 `settingsEditLock`、peer 门或个人库 SQLite 事务中等待原生停止。已有调用存在 `peer → settingsLock` 顺序，而 `LibrarySettings.beforeCommit` 在事务内。如何用现有宿主生命周期承接保存与停机，属于待完成的原生接口设计，不把一个新“配置协调器”名称当作答案。

### 5.4 三种控制也不能混用

| 操作 | 上游含义 | 不应改写的事实 |
| --- | --- | --- |
| Settings.pause | 暂停评估、派工、工作输入投递和出站推进；记录 pausedAt，恢复后顺延 Eval deadline，未送达候选不超时；Source 继续记录输入 | 不取消已经运行的会话，不把它实现为“结束所有 Ticket”或关闭所有 OS 进程。 |
| Engine.stopTicket | 标记人工停止并结束活动派工，保留 Mandate 快照与历史；后续消息按停止后的规则处理 | 不能用它代替应用重启或宿主权限更新。 |
| Runtime.stop / 显式 restart | stop 只回收当前运行实例并保留恢复数据；另行发起的 restart 才按同一 Machine 重开 | 不创建空 Store，不把原任务记成人工停止。 |

当前本地候选的“清理失败后保留 DB/锁并允许显式重试”涉及原生资源合同，不能称为上游 stop 的原始行为。固定上游缓存同一个 stop promise，并在 finally 中关闭 Store、释放目录锁。需对照 DSH 的 whenIdle/dispose/flush 保证，确认原生差异应落在哪个宿主端口；无论采用哪种连接方式，都不能将未知资源退出伪装为已完成。

## 6 四类适配：可复用与缺口

### Assistant、原消息与回原对话

复用 PersonalStore、HistoryRepository、现有聊天/语音入口和配对加密通道。Assistant Source 将真实已保存的事件交给 Engine；出站完成条件由实际接收端确认。

需要核验：同一原消息重发、跨设备/跨库、清空聊天、晚回执、重启和语音返回。现有 ConversationDelivery 记录的是接收端事实，应对应上游 Source 的 send 结果，不能在其中新造任务完成状态。

### 模型

复用 `ChatGateway / ModelSession / ModelLoop`，把上游 Sessions 需要的模型能力接到现有提供方。角色选择、提示词采用、工具循环、取消、继续状态和资源关闭都必须有明确 owner。

原生模型工厂现按工具循环使用 `ToolLifetime.Run`。宿主集成测试经真实 GPT-Dot 适配器记录请求字节。首轮和工具结果续接使用同一租约，释放返回 HTTP 503 时保留会话关闭屏障和目录锁，确认释放后退出且没有重发推理请求。测试控制传输回包，远程服务验收另行记录。[会话执行状态](superagent-sessions.md#会话执行状态)

同样要区分网络重试与 DSH 的模型预算等待。原生提供方没有相应事件时，应明确能力缺口，不能用网络重试次数推算一个“预算等待”状态。

### 工具、卡片与原生权限

复用现有 Shell、文件、卡片、原件和权限原语。上游 Executor 仍决定工作生命周期；适配层只提供实际启动、输入、结果、取消和退出事实。

已知缺口包括：实际权限保存入口未证明等待 native owner；部分调用只比较全局目录列表；全局插件注册回调尚未完整接到 native factory。接口存在不代表已经接通。prepare、Shell、子任务和插件能力应逐项列支持情况。

### 日志

复用统一诊断、模型请求/工具结果和业务提交证据。保留原事件身份与因果关联，区分模型输出、工具尝试、数据库提交和设备确认。不能用日志里的“成功”反推业务已提交，也不另写一套统计状态来覆盖 Store。

## 7 无法直接搬来的依赖

上游 package.json 声明其运行于 DSH，并依赖 Cordis、dsh-agent、session-controller、session-persistence、workspace、permission-presets、tools、skills、subprocess、webserver 和客户端 UI 服务。把包名换成 Kotlin 类名，不等于实现了这些合同。[固定依赖与入口](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/package.json)

| 依赖差异 | 当前可以使用的基础 | 必须报告/核实的接口 |
| --- | --- | --- |
| Cordis 服务与 fiber 生命周期 | 现有 Runtime、取消信号、执行队列和资源 owner | 装配/重启/清理顺序能否对应；不能自己创造新的业务生命周期。 |
| DSH Agent / Session | NativeSessions、SessionInbox、现有模型循环 | resolve/create、queue/steer/inject、幂等投递、keepInbox、whenIdle、持久化 flush 的完整语义。 |
| DSH workspace / tools / subprocess | 现有工作目录、原生工具、进程监督与权限检查 | 真并发、取消、退出、后台工作和子任务能力是否实际接通；缺失项明确列出。 |
| DSH setup 与账号 | Reduction 现有模型和本机环境配置 | GitHub/Feishu CLI setup 不能假装成 native 已配置；当前未安装的 Source 不做伪成功。 |
| DSH Web/客户端插件壳 | Reduction 的 HTTP、WebView 和前端资源装配 | 同源路由、scope、Phone transport、Session 导航、配置表单服务的实际映射。 |

不能直接运行 TypeScript 的 DSH 服务库，是 Kotlin 移植的真实边界。若需要依赖整个 DSH/Node 运行时，那会改变当前后端目标，不能默认加 sidecar 来绕过。反过来，也不能未经比较就重写一个“精简 DSH”。

当前还应明确报告：

- 上游 Store 包含 schema 10 到 11 的迁移；当前 Kotlin Store 只接受空库或 schema 11。是否需要导入上游旧版本数据尚未确定，不能把这部分记为已经照搬。
- 本机角色配置就绪不等于完整的 Setup.run/check/problem/restore；启动和动态 Source 策略同步、Machine 参数热更新及配置页面尚未同等接通。
- 当前 Desktop 装配传入 jobs=null、children=null，这是本次移植未完成的能力，不能作为最终实现。用户已明确后台工作和子 Agent 很重要；上游允许某个 profile 没有服务，不等于本任务允许省略它们。
- 模型资源卡片投影不是 panel ViewHost；底层查询存在不等于原过滤、统计窗口、分页、历史和链接已经移植。

后台工作的职责按上游拆分：SuperAgent 的 Executor 负责工单归属、并发名额、轮次结束后的等待、结果回传和派工停止时的清理；DSH 的 jobs/subagents 服务负责实际进程与子会话的创建、登记、事件、等待和释放。子 Agent 还须继承父工单的工作工具限制，工单结束后不能继续取得执行权限。Kotlin 应保留这些规则并接到真实的原生运行服务；仅有 WorkerJobs/WorkerChildren 接口和空实现不构成功能完成。依据：[后台工作](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/executor/background.ts)、[执行器与并发名额](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/executor/dsh.ts)、[子会话工具限制](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/app/sessions.ts)。

## 8 管理 API 与客户端复用

### API 以原接口为准

优先移植上游 `app/http.ts` 与 `app/views/*` 的完整路由和投影：状态/概览、来源、线程、Trigger、Decision、Ticket、执行控制、设置与历史、模型、提示词、Session 相关读取。每条路由标注已移植、已接宿主、已验证或缺失。

当前固定版本有 25 条 API 路由；候选管理封装的 7 个 action 只覆盖其中一部分，并不构成原客户端所需的完整服务面。

保留路由合同不等于强制安装所有 Source。已经保存但未安装的 Source 应仍展示其配置与 installed:false；没有 labels 或 policySync 能力时，按上游返回 noLabels / nothingToSync，并按已声明能力显示按钮。不能为凑齐路由新增能力，也不能隐藏已存的不可用实例。

设置保存保留完整 block/value/revision；冲突和 UserError 保留原语义。暂停、生效通知、restarting、context_delivery、提示词 next-request 都来自已有服务。传输适配不得增加第二套版本、后台隐式合并或“假已保存”状态。

现有候选 `SuperAgentWorkspaceManagement` 只有部分 action，不能据此缩小上游 API 范围。Phone 可以通过既有加密通道传请求，但应映射原操作和结果，不要求后台围绕手写 UI 另造领域协议。

详见 [25 路 API 的覆盖与缺口](superagent-api-coverage.md)及 [管理入口逐项对照](superagent-management-upstream-review.md)。

### 优先直接复用 client 源码

上游 `src/client/index.tsx` 是 DSH 插件壳：注册 sidebar/slots，使用 locale、Session 导航及可选 configForms。其构建产物依赖 `window.__ModuleLoader__` 和外部 React，不能直接把 `lib/client.js` 当普通脚本塞进现有页面。

应先核查能否保留 `App`、设置/提示词组件、draft/merge3、样式和本地化源码，仅替换宿主壳、API transport 与明确的能力入口。没有 Session 导航时报告不可用；不要跳到普通聊天冒充同一 Session。configForms 缺失时，上游已有只读机器配置行为，应优先沿用。

目前的静态 AST 核查显示：App 依赖闭包为 33 个源文件，SettingsPage 为 24 个，PromptsPage 为 14 个；这些闭包的外部运行时 import 只有 React/ReactDOM（以及 JSX 编译入口），DSH 导入是类型引用。上游测试本身直接用 createRoot 挂载 App。这支持优先尝试“新宿主入口挂载原组件”，不支持把“缺少 DSH 插件壳”作为必须重写全部业务 UI 的理由。

仍需处理的具体差异是：原 API 基址固定为 `/orchestrator/api`，冲突依赖真实 HTTP 409；index.apply 需要 slots/locale/sessions/uiWorkspace；模型目录的全局默认值与 Reduction 的角色独立默认值并不相同。前者属于 transport/宿主壳连接，后者需最小的模型显示适配，均应保持原保存契约。

原提示词历史页已经显示 Session 最近使用的版本，无须再造绑定版本面板。样式也需单独报告：原控件的边框、圆角和焦点样式与 Reduction 已确认的表单规范不同；即便复用原组件，也不能宣称原 CSS 已满足本机规范。这应作为显示适配或待决外观项，不应成为重写业务组件的理由。

目前可复用路线尚未完成构建与产品接线验证。手写管理页的内部测试不能替代原组件复用或差分一致性。历史草案曾出现额外的 Conflict 确认阶段、预览/确认行为差异和历史投影缺口。[客户端对应表](../../standard/tasks/superagent-management-upstream-map.md) · [原源码复用只读核查](../../standard/tasks/superagent-client-reuse-review.md)

## 9 当前证据：能证明什么

| 证据 | 已观察到的事实 | 不能据此推出 |
| --- | --- | --- |
| 固定 Core 参考与 Kotlin 重放 | 20 场景、160 步骤有上游对照 | 整个应用、所有 DSH 依赖和所有平台已经等价。 |
| check-9 定向集成 | 109 项测试、相关状态机校验及 10 个浏览器场景通过 | 后续所有改动都已验证；真实远端模型、语音、安装切换已完成。 |
| 原件/关闭/锁回归 | 材料清空后恢复、身份/摘要反例、清理失败、真实跨进程锁问题有证据 | 任意原生插件和所有异常路径都已接通。 |
| 权限身份 red-1 / red-2 | 旧实现权限变化后 Ticket 变 null；初步分离身份后，同任务/会话/历史保持且重发 duplicate | 当前登记表、升级策略和所有重绑场景已定稿。 |
| 真实 HTTP http-red-3 | 冻结旧候选中 UI 停止路径 404；私有入口忽略旧 scope 并停止真实 Ticket；收窄 A 后 B 也退出 | 后续源码修正已通过真实 HTTP；Windows 宿主或真实模型已验收。 |
| 同轮 A 保存观察 | 一次运行中 A 退出早于回执约 237.9ms，没有回执后写入 | 所有调度都正确，或已经运行复现了“提前保存”。 |
| 管理权限 race | 修正 observer 后，真实 SQL 写入前已可发生撤权 | 候选管理实现已绿色。当前新实现/11 项测试仍待统一回归。 |

本机主要证据索引：`D:/Reduction-review/superagent-desktop-entry-20261201/check-9/handoff.json`、`superagent-permissions-20261201/red-1`、`red-2`、`http-red-3/handoff.json`、`permission-save-audit-20261201/identity-fidelity.json`、`superagent-management-20261201/prepared-1/handoff.json`。这些是候选级证据，不是发布/安装回执。

## 10 数据保护与切换

三类数据必须分别识别：

1. **用户业务资料**：个人库、卡片与原件/历史、设置、聊天、配对和正式提示词，必须保留。
2. **旧 Reduction 任务资料**：可以退出当前生产路径，但先停止旧生产者、取得一致备份并核验；不要求迁移旧任务语义。
3. **本次原型产生的新 Core 数据**：可能已因错误身份出现分叉目录。不能悄悄选择空库，也不能把多个库的 Ticket/回执自动拼在一起。先列目录、库身份和业务身份，给出可核验映射与冲突报告。

个人库 schema 与 SuperAgent Store schema 是两套版本体系，不能因为都使用 SQLite 就互相载入或套用迁移。

重构不同时执行生产迁移。迁移/安装使用既有标准流程，并分别验证原件、业务记录、当前配置和进程退出；代码测试通过不授予切换权限。

## 11 后续实施顺序

| 阶段 | 必须交付的结果 | 进入下一阶段的依据 |
| --- | --- | --- |
| 对照与结构审阅 | 逐模块/逐路由清单、依赖差异、未决项，区分现状与目标 | 不能照搬的接口已明确报告，没有用自创机制隐藏缺口。 |
| 收敛可移植部分 | Core/Store/应用服务按上游职责组织，移除重复真值和旧调度调用 | 上游对应测试与实际调用图，而非只有编译或新增类数量。 |
| 接四类宿主端口 | 使用现有接口，所有权、输入身份、真实结果清晰 | 每个端口都有真实集成与失败反例；缺失能力明确不可用。 |
| 接原管理 API/client | 原请求/响应、草稿和展示语义；最小宿主壳 | 参考差分、实际后端回放、Desktop/Phone 宽度与交互验证。 |
| 全链与切换准备 | 同一候选的完整旅程、数据清单、标准门禁和可回退方案 | 每项要求有当前候选的直接证据，未验证项不能记为完成。 |

用户已在审阅阶段明确选择“按文档开始整体重构”。后续按上述顺序实施；未决依赖仍须报告，不将这个选择解释成可以自行发明替代业务。

### 验收不能缩小到容易通过的部分

至少覆盖：两个工作区独立执行；新需求与反馈/handback；ready/follows 结束规则；人工停止与重试；事务失败与进程重开；稳定身份和原消息幂等；设置/提示词版本与真实采用；真实工具、卡片和权限变化；UI/Phone scope；原对话交付和语音；完整日志与统计。

后台工作和子 Agent 是必须通过的真实集成旅程：由模型工具启动实际后台进程和子会话；父执行者轮次结束后仍占用该工单名额；完成结果按原规则通知执行者；人工停止和权限撤回时停止所属进程及子会话，核对实际退出与迟到工具拒绝；子 Agent 不获得超出父工单的能力。测试不能只向接口注入固定 running/ended 返回值，也不能把多个独立工单的 worker 当成同一 worker 派生的子 Agent。

受控 provider 可用于确定性测试，但还需真实模型旅程。浏览器回放不能冒充真机安装，JDBC 不能冒充 Android 原生 SQLite，单个存储断言不能代替真实进程退出。

## 12 尚需决定或核实的事项

| 项目 | 当前边界 | 后续需要的证据或决定 |
| --- | --- | --- |
| DSH Session/Agent 服务替代 | Kotlin 中没有可直接载入的同一服务 | 明确哪些合同现有 Reduction 能承接，缺失接口逐项报告。 |
| 原 client 复用范围 | 插件壳依赖 DSH；内部组件需完整依赖核查 | 原源码构建、API 列表、宿主壳和 Session 导航限制；不先把手写 UI 定为最终方案。 |
| 工作区持久身份 | 同工作区权限变化必须保持已确认 | 根目录变更、移动/改名和跨库规则，以及现有配置是否足以提供稳定 Machine 注册。 |
| 授权与保存 | 现有门、scope、事务存在，但 native 保存停机接线未完成 | 复用现有生命周期的边界方案；不得在锁或事务内等待，不预设新授权账本。 |
| 模型资源生命周期 | Run/Response 在现有模型接口中有实际区别 | 真 factory 的 wire 与释放观测，不能用手工构造 provider 对象代替生产接线。 |
| 原型数据处置 | 旧任务资料和新 Core 分叉资料不同 | 先给清单与冲突报告，再决定显式迁移；当前没有生产转换授权。 |

这些事项不能用一组新的包装类、状态标记或默认行为代答。文档审阅后，按确认的边界继续，而不是为了让现有测试通过保留偏离。
