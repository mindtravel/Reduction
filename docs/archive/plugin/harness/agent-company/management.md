# Chief 任务与待答管理设计

用户说“把 personal 的废弃待答清掉，保留这 8 条”时，Chief 应能查看完整列表，准确选中目标，直接调用宿主管理服务，并汇报哪些实际生效。若共有 53 条且保留 8 条，宿主冻结其余 45 条的身份和版本；中途断线或重启，沿原清单续办。归档待答、停止执行、归档任务各有明确含义。

本设计用于补齐 Chief 的管理能力。现有代码已有部分界面操作和持久化能力；统一工具、批量协调器及下述 CM 验收仍待实现。已写并实跑的取消通知回归见末节。

## 本次问题与现有入口

这次清理工单的执行报告记录了清理成功 0 条、缺少任务管理入口；Chief 监督随后选择停止该工单。它并没有完成待答清空。当前源码中，普通待答归档已经由 `ChiefOffice.answerQuestion` 的 `archive` 分支提供，取消与恢复由 `ChiefOffice.change` 提供，但 Chief 的规划、监督和汇报工具没有统一管理入口。

还有一个独立的通知缺陷：`ChiefTickets.executionReturned` 更新停止证据后，工单仍为 `cancelled`；`save` 的通知发布受 `previous != status` 限制，新的停止结果没有进入通知队列。新增回归已复现该问题。实际清理工单还涉及 Shell 工作负载及未知效果，不能用无 Shell 回归推断它的全部工作负载已经停止。

相关实现：ChiefOffice（archive/plugin/harness/legacy/host/src/chief/ChiefOffice.kt）、ChiefTickets（archive/plugin/harness/legacy/host/src/chief/ChiefTickets.kt）、ChiefNotifications（archive/plugin/harness/legacy/host/src/chief/ChiefNotifications.kt）、WorkOrders（archive/plugin/harness/legacy/node/src/tasks/WorkOrders.kt）。

Legacy 的工单、成员、证据和复核记录由 WorkOrders 管理。Legacy 与 SuperAgent 共用 QuestionStore 和 TaskAnswerDelivery。回答与待投递记录同事务保存，按原问题版本重试，收到会话持久化确认后完成投递。两个 Harness 分别使用自己已配置的问题库。 [问题存储](../../../../../plugin/harness/shared/src/QuestionStore.kt) · [回答投递](../../../../../plugin/harness/shared/src/TaskAnswerDelivery.kt)

## 统一管理入口

Chief 决定要操作哪些对象，宿主负责身份、权限、版本、持久化和结果核对。纯管理请求可凭管理回执完成，不必为了清理列表再创建 Staff 执行节点。

```mermaid
flowchart TD
    Chief[Chief 管理工具] ==> Manager[TaskManager 统一管理服务]
    Desktop[电脑任务与待答界面] --> Manager
    Phone[已鉴权的手机请求] --> Manager
    Manager ==> Journal[固定清单与逐项回执]
    Journal ==> Tickets[ChiefTickets 执行任务及其派生问题]
    Journal ==> Orders[WorkOrders 正式工单及直接创建的问题]
    Tickets ==> Result[存储读回的结果与通知]
    Orders ==> Result
    Result --> Chief
    Result --> Desktop
    Result --> Phone
    classDef main fill:#243d35,color:#fff,stroke:#243d35
    class Manager,Result main
```

“所有任务”包括当前授权范围内的正式工单、执行记录、普通待答、验收待办，以及已结束和已归档视图。全局聊天待答需要独立的全局 scope，不能因为项目名为空而从列表消失。各类对象用 `kind` 区分；正式工单和其执行记录通过引用关联，不能把两条记录当成两项同类任务重复计数。

全局 Chief 使用宿主授予的全部目标范围；工作区 Chief 始终限于本次宿主签发的项目绑定。明确授权的跨项目操作由全局 Chief 或重新签发的独立管理上下文承接，不能扩大既有执行或批次的范围。模型传入 `role=chief`、`project=*` 或一个其他项目的 ID 不会获得权限。文件读写、卡片授权和任务管理授权分别表达。用户已经明确授权的清理指令，不额外增加一轮通用确认。

## 操作语义

| 操作 | 应产生的效果 | 必须保留的事实 |
| --- | --- | --- |
| 查看与筛选 | 分页读取 all、pending、archived 等视图，返回稳定引用及支持的动作 | 不改任务和问题；同名对象分别保留身份 |
| 归档待答 `question.archive` | 收起指定版本的普通未答问题 | 保留原文、来源、版本；不写用户答复，不批准验收，不自动结束任务 |
| 恢复待答 `question.restore` | 恢复仍然有效、尚未回答的归档问题 | 已答、被新版替代、已撤销或由后继交付解决的问题拒绝恢复；执行 `done` 本身不使有效未答问题失效 |
| 停止执行 `task.cancel` | 持久化取消请求、撤销旧执行代次，通知实际执行者停止 | 请求提交、执行退出、工作负载停止、已有操作效果是不同事实 |
| 继续任务 `task.resume` | 对有效的暂停任务恢复调度，保留原任务身份和有效成果 | 新执行代次、当前权限、原回执；不得重放已确认副作用 |
| 归档任务 `task.archive` | 收起已结束任务的列表项 | 历史、原件、验收状态、停止证据不删除；活动执行默认拒绝归档 |
| 人工回答与验收 | 沿用既有答复及验收入口 | Chief 不能以清理之名代替用户回答或批准 |

第一版验收包括完整读取、问题归档与恢复、取消与继续、已结束任务归档及批量协调。主动暂停、合并、物理删除属于后续明确设计的动作；入口返回不支持，不以取消重建或改 JSON 状态模拟这些动作。

一次“清掉废弃任务及其待答”可以包含两个明确动作。取消造成问题不再显示，不能计作已经写入一条问题归档回执。正式工单的管理状态也不能由执行任务的 `cancelled` 冒充人类验收。

## 工具与接入位置

| 工具 | 输入和输出 |
| --- | --- |
| `task_list` | 视图、类型、范围、过滤及不透明游标；输出对象引用、分页游标、可用动作。每页重查当前授权。 |
| `task_read` | 宿主签发的对象引用；输出当前版本、关联任务、问题、执行及回执。 |
| `task_manage` | `prepare` 冻结选择、保留项和动作；`apply` 使用固定计划执行；`resume` 按原操作恢复并重新核验授权。 |
| `task_operation` | 用操作 ID 读取逐项结果、存档引用、真实计数及仍待观察的停止情况。 |

管理调用携带宿主提供的主体、角色、目标绑定、动作集合和授权代次。输入清单不接受模型自造权限；读取、提交每一项和返回结果时都检查当前范围。旧结果仍受当前读取权限约束。

`ChiefOffice.chiefReply` 当前使用独立的 `ChiefResponseTools` registry，而节点执行共用 `WorkspaceTools`。管理工具应进入 Chief 专用 registry，并在服务层再次校验真实调用主体。不能无条件塞入 Chief 与 Staff 共用的 catalog。规划、监督和汇报阶段都应收到实际可用的管理声明和工具回执；只改提示词不构成接入。

模型提交的管理结论必须引用操作 ID 和宿主返回的结果。没有管理能力时直接报告缺少入口；不能让 Staff 用 Shell 猜任务子命令。既有电脑和手机按钮也调用同一服务，不能另写一套批量规则。

建议文件归属如下，不新增 Gradle 模块；以下是待实现位置，现有持久化类型仍留在原 owner。

```text
# 提议中的 plugin/harness/agent-company 未创建；实现留在归档的 :plugin:harness:legacy:host 与 :app:desktop-superagent-host
  src/domain/WorkOrders.kt
  jvm/
    src/chief/                        现有 Chief 及票据存储
    src/management/
      TaskManagement.kt               引用、命令、回执及授权类型
      TaskManager.kt                  入口、选择快照及逐项协调
      ManagementJournal.kt            批量进度及恢复
      TaskManagementTools.kt          Chief 专用工具适配
    test/management/                  对应服务行为与存储测试
    test/chief/ChiefCancellationNotificationTest.kt
dev/checks/plugin/harness/agent-company/management.mjs
dev/checks/integration/task-management/
docs/plugin/harness/agent-company/management.md
```

手机和电脑只保留各自平台的鉴权与传输适配。业务规则和回执不下沉到 Windows UI；通用接口不反向依赖平台实现。编辑路径与所属模块对称，生成目录和历史记录不参与迁移。

## 固定清单与逐项事务

每个操作持久化 `operationId`、动作参数、目标快照、保留集合、授权绑定和快照摘要。同一个操作 ID 携带不同动作、参数或目标时拒绝。重试只读取原清单，不重新查询“现在所有待答”。新出现的问题不进入旧批次。

每个目标至少记录 `kind`、`owner`、项目及 scope 绑定、稳定 ID、权威来源版本；任务包含执行 `epoch`，问题另记录展示版本。标题只用于显示，不能当作身份。固定清单包含原始问题和创建时间，明确哪些保留、哪些执行；过滤条件和逐项身份都能复核。

`tickets.sqlite3` 与 `work-orders.sqlite3` 是两个数据库。协调日志可放在票据库中，但每个资源所有者必须在自己的事务里完成“核验当前版本和授权、实施动作、保存幂等回执及通知 outbox”。协调器不宣称跨库原子提交。

尤其是票据派生的待答：不能先从票据库检查版本，再向另一个库裸写归档记录，便声称防住了并发。派生问题的权威版本校验与归档回执应由票据 owner 在同一事务中保存；`WorkOrders` 管理其直接拥有的问题。对旧归档数据的兼容读取和迁移需保留来源，避免同一问题出现两个写入权威。外层 `@Synchronized` 不能替代提交点的版本比较。

逐项回执至少包含目标、动作、输入版本、提交版本、操作 ID、结果和时间。结果区分 `applied`、`already_applied`、`stale`、`denied`、`failed`。取消请求另带 `observation=awaiting|stopped|unknown` 等事实；`applied` 在此只表示请求已提交。回执摘要按动作计数，同时提供去重对象数，不能把“归档问题 1 次”和“取消其任务 1 次”混成清理了 2 个问题。

若第 17 项提交后，协调器还没登记进度就崩溃，恢复时通过资源 owner 的回执认出这 17 项已提交，再继续其余 28 项。每项提交前重新核查版本、授权、设备代次和绑定；冲突项如实保留，不能为凑足 45 项另选新目标。读取过的旧授权不允许在撤权后继续执行。

用户要求先存档时，先完成实际存档并读回内容、目标集合及版本，再执行清理。存档失败则清理 0 项。卡片是给用户查看和恢复依据的导出物，数据库中的原记录和操作回执仍是状态事实来源；丢失存档写入 ACK 时先核对既有版本，不能盲目重建或清理。

## 批量管理状态机

初态为已收到管理请求。纯管理作业由独立的宿主持久协调器执行，不是目标列表中的普通 Staff 节点；默认排除承载本次请求的执行任务。用户显式停止管理作业，只阻止后续项，保留已提交结果，重启不能擅自续做。

```mermaid
stateDiagram-v2
    state "已收到请求" as Requested
    state "清单已固定" as Prepared
    state "逐项执行" as Applying
    state "核对提交结果" as Reconciling
    state "等待继续" as Paused
    state "请求已拒绝" as Rejected
    state "逐项结果已结算" as Settled
    [*] --> Requested
    Requested --> Prepared: MG01 校验范围并持久化固定清单
    Requested --> Rejected: MG02 权限参数或必要存档失败
    Prepared --> Applying: MG03 使用原清单开始执行
    Applying --> Applying: MG04 提交一项并记录回执
    Applying --> Reconciling: MG05 崩溃或提交结果不明
    Reconciling --> Applying: MG06 核对原回执后继续剩余项
    Applying --> Paused: MG07 用户停止或授权需要重新取得
    Paused --> Applying: MG08 明确继续并重新核验授权
    Applying --> Settled: MG09 所有目标均有确定操作结果
    Reconciling --> Settled: MG10 核对确认没有未结算目标
    Prepared --> Paused: MG11 执行前停止或撤权
    Reconciling --> Paused: MG12 核对后保留用户停止或撤权状态
    Rejected --> [*]
    Settled --> [*]
```

| 边 | 需要读取的实际证据 |
| --- | --- |
| MG01 | 重开后仍能读取同一目标集合、保留集合、摘要和版本；需要的存档已读回。 |
| MG02 | 具体拒绝原因及清理 0 项；不得产生未授权存档或目标变更。 |
| MG03 | 执行器使用已保存的操作 ID 和清单；没有重新扩大选择。 |
| MG04 | owner 的同一事务保存状态及回执，协调器回读一致。 |
| MG05 | 故障点前后真实数据库和独立进程退出；不能凭内存布尔值模拟提交。 |
| MG06 | 已提交项复用原回执，未提交项才执行；权限与版本重新核查。 |
| MG07、MG11、MG12 | 停止原因持久化；后续 owner 无新提交，已有回执仍可查。 |
| MG08 | 当前有效的继续授权；原操作和清单不变。 |
| MG09、MG10 | 每个选中目标都有确定结果；成功、重复、冲突、拒绝、失败的分项总数等于目标数。 |

“逐项结果已结算”只表示管理请求的提交结果可说明，允许部分成功。取消请求已提交的目标仍可显示“等待停止证据”，不能汇报为全部执行已停止。批量汇总应同时呈现请求成功数、已观察停止数、效果待核对数。

## 取消事实与通知状态机

分别保存取消请求、owner 返回、整个工作负载停止和外部效果是否明确。`cancelled`、`localExecutionEnded`、`localExecutorStopped` 都不能单独证明 Shell 子进程或远端工作负载停止。没有取消请求证据的旧记录应显示“状态待核对”，不能凭状态名补写“已请求停止”。

下图细化工单生命周期的 W08，描述通知对应的事实。ACK 是投递状态，不能抹掉后续新事实；所以确认和重复观察均保持事实状态。

```mermaid
stateDiagram-v2
    state "尚未提交取消" as Active
    state "已请求停止 等待工作负载证据" as Waiting
    state "已停止 效果待核对" as Unknown
    state "已停止 效果明确" as Known
    [*] --> Active
    Active --> Waiting: CN01 保存请求并发布等待通知
    Waiting --> Unknown: CN02 确认工作负载停止但效果未知
    Waiting --> Known: CN03 确认工作负载停止且效果明确
    Active --> Known: CN04 证实从未开始并直接取消
    Known --> Known: CN05 确认当前通知
    Known --> Known: CN06 重复收到同一执行返回
    Unknown --> Unknown: CN07 确认效果待核对通知
    Unknown --> Known: CN08 新证据明确原有操作效果
    Waiting --> Waiting: CN09 确认等待通知
    Waiting --> Waiting: CN10 重复收到相同取消请求
    Unknown --> Unknown: CN11 重复收到同一执行返回
    Active --> Unknown: CN12 取消时已有停止证据但效果未知
```

CN01、CN04、CN12 必须读回取消请求及相应证据；CN02、CN03、CN08 必须生成反映新事实的不可变报告和通知版本，即使 ticket.status 没变。旧等待通知被新版本取代；旧版本已 ACK 也要投递新版本；迟到的旧 ACK 不得消费新通知。CN05、CN07、CN09 只确认各自版本。CN06、CN10、CN11 复用原观察和回执，不能重复发布。

当前 5 项回归覆盖 CN03 的两种旧 ACK 状态、CN04、CN06 及 CN12 的效果区分；完整子图覆盖仍是后续门禁要求。已持久化的一次执行返回不应为补充效果证据被改写；CN08 应追加关联的核对记录。

## 测试与发布门禁

测试从真实工具声明和模型请求、宿主返回值、数据库、进程退出及 UI 读回观察结果。隔离资料中构造多项目、跨页、同名、旧绑定和全局问题；使用真实临时 SQLite，生产数据不作为写入夹具。

| 组 | 必须通过的验收及反例 |
| --- | --- |
| CM01 范围完整 | 所有当前授权任务及全局待答可查，含已结束和归档视图；跨页不漏、跨权限不泄露，读取不改业务表。 |
| CM02 动作分离 | 归档普通问题不伪造答复、验收或取消；恢复失效旧版本拒绝，`done` 执行的有效未答问题可以恢复；活动任务不能被归档掩盖。 |
| CM03 精确批量 | 53 条中保留 8 条，精确处理原来的 45 个 ID；同名、分页、重复引用和期间新增对象均不能改变集合。 |
| CM04 版本冲突 | 预览后改题、重绑、换 epoch、另一设备已答；旧请求拒绝或复用原回执。同操作 ID 换参数拒绝。 |
| CM05 并发与丢 ACK | 电脑、手机并发重试；事务提交但响应丢失；重开 SQLite 后效果与回执各一份。 |
| CM06 崩溃恢复 | 独立 JVM 在第 17 项提交后、协调登记前被终止；另测两库动作间故障；恢复精确续办 28 项，不虚报全成或全回滚。 |
| CM07 动态撤权 | 列表之后、提交之前和批次中撤权、重绑、换手机代次；后续项拒绝，恢复不能沿用旧授权。 |
| CM08 停止事实 | 从未开始、执行领取竞争、实际阻塞、Shell 子进程和未知外部效果分别验证；请求成功不等于工作负载停止。 |
| CM09 通知更新 | 旧通知未 ACK／已 ACK，两种情况下新停止事实都发布；重启、重复观察、迟到 ACK 不漏送、不误消。 |
| CM10 真实入口 | Chief 的真实阶段 registry、电脑与鉴权手机均到同一服务；纯管理操作 Staff 派单和 Shell 调用为 0；失败保留界面草稿。 |
| CM11 角色与自身 | Staff 伪装 Chief、伪造全局 scope、按 ID 越权均拒绝；批次不误选自身，显式停止后重启不自动续做。 |
| CM12 存档前置 | 存档缺项、拒写、丢 ACK、版本不符时先对账；未取得完整实际存档前清理 0 项，8 条保留信息不丢失。 |

复用现有 `AssistantWorkspaceReadContract`、`WorkspaceQuestionsContract`、`ChiefCancellationDiagnosticContract`、`WorkOrdersTest`、`ConversationHistoryTest`、`PhoneControlGrantContract` 和待答 UI 契约。按照[通用状态机套件](../../../../../dev/checks/support/model/README.md)读取此处 MG、CN 图，由真实执行产出 trace，校验每条可达边及覆盖；不把图自身生成的序列当成实际运行证据。

负对照至少包括：故意只读第一页、按标题选目标、重试重新查询、忽略版本检查、忽略撤权、请求提交即报停止，以及移除真实 owner 回执。校验器必须明确拒绝它们，并定位文档与边号。修改测试数量、skip、fixture 或断言强度需要独立说明，不能靠弱化门禁发版。

新 JUnit 位于既有 `jvm/test` 源码根。按当前构建配置，调用链为 `verifyRelease → :plugin:harness:legacy:host:test → ChiefCancellationNotificationTest`，无需额外注册。此结论来自构建文件检查，尚未运行完整 Gradle 任务图或发布验收。完整管理实现完成后，还应将新增管理契约及真实跨端入口接入 `verifyRelease`；发布验收核对实际结果，不能只跑文档或 synthetic mock。

## 已执行的通知回归

新增 ChiefCancellationNotificationTest.kt（archive/dev/checks/integration/desktop-windows/test/legacy/chief/ChiefCancellationNotificationTest.kt），隔离编译当前 JVM 模块 65 份生产源码及这一份测试，使用 Java 17、52 份依赖和同源运行资源。独立 JUnit 首次业务运行 5 项：3 项通过、2 项失败、0 跳过。

| 用例 | 观察结果 |
| --- | --- |
| 等待通知未 ACK，执行返回确认停止 | 失败：停止事实及新报告已保存，仍返回旧等待通知 ID 和文案。 |
| 等待通知已 ACK，执行返回确认停止 | 失败：停止事实及新报告已保存，待投递通知为空。 |
| 重复执行返回 | 通过：复用观察，不追加重复报告、诊断事件和投递。 |
| 从未开始的排队任务取消 | 通过：有 never-started 证据，直接发布已停止通知。 |
| 真实非 Shell 文件写入结束但缺业务回执 | 通过：显示已停止、效果待核对；不将未知效果说成已回滚。 |

两个失败定位到 CN03／W08。运行输入和依赖哈希前后相同；测试使用临时库及本地工作线程。它证明当前源码的通知缺陷，不代表完整桌面发版、真实 Shell 工作负载停止或尚未实现的批量管理已通过。隔离运行的编译命令、JUnit 结果、数据库观察、哈希和基础设施失败记录封存在 `D:/Reduction-review/chief-management-20261130/cancellation-tests/`。
