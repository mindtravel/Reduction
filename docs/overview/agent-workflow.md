# Reduction 任务状态与信息交接

用户在对话里说「帮我调研交易所和链上数据源，交一份可筛选的工作簿」。Assistant 把需求和资料交给工作区的 Chief。Chief 写明要交付的文件和工作表，把两类数据源拆给不同的 Staff。读图时，从上往下看任务怎么分，从下往上看成果怎么回到用户手里。

![Assistant 在对话层接单，Chief 在工作区制定计划，Staff 在节点执行层分别调研交易所和链上数据源。成果和依据沿原路返回。](agent-company-roles.png)

**计划漏列工作簿，由 Chief 修正一次。** 只有 Chief 能调整计划。如果 Staff 提交的工作簿缺少指定的表，harness 会指出表名，可修复的缺项交回原节点补交一次。仍有缺项时工单暂停，恢复后沿用原要求。交付前，宿主会重新核验当前版本。[文件交付规则](engineering-contracts.md#两端模块与插件)

图中画的是多节点计划。普通计划只有一个节点时，Chief 可以直接执行。同一条消息也可以发往多个工作区，各自保留独立的工单。Assistant 交办后可继续对话，手机重连后可补收结果。[可缩放的中英角色图](interaction-states-simple.html#role-architecture)

每次交接要携带的资料、失败去向和可重复测试见[三层交接验收规范](../plugin/harness/harness-loop-contract.md#三层交接验收规范)。

### 工作区工单状态图

交办后，宿主先把工单存入队列。执行中关闭应用，下次启动会把同一工单标为暂停。继续时，已经交付的节点保留，未完成的节点获得新一次尝试。排队、执行和暂停时都能停止工单。

```mermaid
stateDiagram-v2
    state "尚未接单" as newRequest
    state "排队 queued" as queued
    state "执行 running" as running
    state "暂停 paused" as paused
    state "交付 done" as done
    state "停止 cancelled" as cancelled
    [*] --> newRequest
    newRequest --> queued: W01 接单入账
    queued --> running: W02 领取工单
    running --> running: W03 推进执行
    running --> done: W04 复核交付
    running --> paused: W05 缺项、中断或待决定
    paused --> queued: W06 恢复同一工单
    queued --> cancelled: W07 停止排队工单
    running --> cancelled: W08 停止执行中的工单
    paused --> cancelled: W09 停止暂停工单
    done --> [*]
    cancelled --> [*]
```

可单独打开[状态图](agent-company-states.svg)或[交接时序图](agent-company-handoff.svg)。

运行 `node dev/checks/platform/windows/chief-dag.cjs --resume-queue-phase` 可按边号复现。测试使用本地模型夹具和已构建的桌面宿主，在隔离工作区交办、重启、恢复和停止工单。它从 SQLite 按提交顺序读取每个事件的状态，并核对重新领取的执行代数、节点尝试次数和最终交付。[工单测试](../../dev/checks/platform/windows/chief-dag.cjs) · [账本与图的对照](../../dev/checks/platform/windows/ticket-lifecycle.mjs)

### 工单状态 × 事件

表中单元格是下一状态。空格表示该事件不适用于这一状态。每个项目一次领取一张工单，不同项目可同时运行。epoch 是领取任务时生成的执行代数，用来识别过期写入。

| 当前状态 | 领取 | 节点推进 | 复核通过 | 缺项、问题或中断 | 恢复 | 停止 |
| --- | --- | --- | --- | --- | --- | --- |
| queued | running | | | | | cancelled |
| running | | running | done | paused | | cancelled |
| paused | | | | | queued | cancelled |
| done | | | | | | |
| cancelled | | | | | | |

每个 Staff 节点另有状态。依赖齐备后从 `pending` 进入 `running`，核对产物后进入 `done` 或 `partial`。恢复时，宿主先重新核验保存的回执，再决定执行哪些节点。进入新尝试时，工作区、前序成果、缺项和尝试编号都由宿主装入上下文。工单进入 `done` 后收到反馈，可新建关联原单的执行记录。

### 角色在每次转移中的职责

| 事件 | Human | Assistant | Chief | Staff | 宿主的持久化动作 |
| --- | --- | --- | --- | --- | --- |
| 提需求 | 给出目标、约束和读者 | 直接答复或选工作区交办 | 等待领取 | 空闲 | 以请求标识去重，记录工单和通知订阅 |
| 形成计划 | 可继续对话 | 等候结果 | 选择分工、依赖的前序步骤和成果形式 | 等待可运行节点 | 校验依赖，保存节点和交付清单 |
| 执行节点 | 可查看进度 | 可处理别的消息 | 等节点产物 | 读资料，调用已绑定的工具，写结果 | 注入工作区、任务、直接上游、缺项和已有回执，记录每次调用 |
| 核对交付 | 可打开卡片 | 等结果通知 | 核对原需求，有漏项时指出 | 提交成果和依据 | 校验卡片快照、PDF 或预览回执，写入各节点的完成或部分完成状态 |
| 等人决定 | 回答明确问题 | 转达问题和背景 | 提出确实影响结果的选择 | 保留已有产物 | 暂停并保存问题。恢复时重新校验工作区绑定和已交付版本 |
| 执行中断 | 可查看原因或恢复 | 展示原因和已交成果 | 根据保存的阶段续办 | 重新核对未完成项 | 启动恢复把运行中的工单置为暂停；新一轮领取使用新的 epoch |
| 完成交付 | 阅读、反馈 | 总结，保留原链接 | 返回汇报及必要的验收事项 | 结束 | 再验交付版本，在持久化通知中关联原消息，同一交付可去重投递 |

“工单已交付”只描述执行记录。正式工作单的人类验收有独立状态。文本节点的非空输出能证明文本已经返回，研究是否完整、讲解是否适合读者仍需检查正文。卡片快照的哈希证明交付的是哪个版本。新计划以卡片全名绑定回执；研究时查阅的其他卡片不能抵扣目标卡片。

新工单记录执行协议 `workspace/1`。宿主写入节点的 `actor`，向 Chief 和 Staff 提供相同的工作区工具。每次调用重新核对当前绑定、执行编号、动作和目标资源。权限配置、节点编号、操作编号及回执均由宿主管理。旧执行记录保留查阅，继续工作需要重新交办。

同一次逻辑写操作的 `operationId` 跨重试稳定，每次尝试有独立的 `callId`。宿主核对执行者和当前尝试，在产生副作用前登记操作。确认成功的操作可复用回执，结果不明的操作需先核对。卡片和 PDF 按保存版本核验，预览按提案内容核验。

### Chief 查询卡片与提交计划

Chief 在同一阶段取得查卡回执后提交计划，材料翻页保留已取得的卡片结果。

```mermaid
%%{init: {"layout": "elk"}}%%
stateDiagram-v2
    direction LR
    state "准备计划" as Planning
    state "查询中" as Querying
    state "已有卡片依据" as Located
    state "计划已提交" as Submitted
    [*] --> Planning
    Planning --> Querying: CQ01 请求查询或读取卡片
    Querying --> Located: CQ02 返回带调用ID的实际结果
    Located --> Located: CQ03 翻页或格式纠正保留卡片依据<br/>CQ05 超过旧查询额度继续请求
    Located --> Submitted: CQ04 校验具体目标后提交计划<br/>CQ06 使用已取得结果提交计划
    Submitted --> [*]
```

| 边 | 可观察证据 |
| --- | --- |
| CQ01 | 规划模型收到 `search_cards` 和 `read_card` 的声明。 |
| CQ02 | 下一次请求含实际工具调用 ID 和对应候选、正文或错误结果。 |
| CQ03 | 读取工单材料或一次计划纠正后，同一阶段仍能读到此前的查卡结果。 |
| CQ04 | 计划提交经过目标和权限核对，已确认卡片使用固定 ID 绑定。 |
| CQ05 | 超过原 24 轮后仍提供获准查询入口，模型实际收到新增查询的调用 ID 和结果；是否继续由 Chief 决定。 |
| CQ06 | 最后一次查询结果仍在请求中，可据此交回有效计划。 |

### 信息交接协议

规划和终审阶段可以使用与 Assistant、Staff 相同的 `search_cards` 和 `read_card`。例如用户说“整理短期需求”，Chief 先查询卡片目录，收到候选 ID、名称和用途后读取内容，再用确认的卡片 ID 提交计划。同名候选分别保留身份。查询结果作为实际工具回执进入下一轮模型请求，在材料翻页和一次格式纠正之间保留。阶段内不设累计查询或材料读取额度；Chief 根据实际回执继续查询或提交表单，翻页不会创建隐藏上限。

计划中的卡片来源可以使用已确认 ID，宿主在执行前核对目标和动作权限。写入回执沿用该身份。查询与提交同轮出现时，先返回查询结果，再由 Chief 根据结果提交。查询工具返回未找到、多个候选或具体失败原因，模型据此继续查找或修正引用。

```mermaid
sequenceDiagram
    participant U as Human
    participant A as Assistant
    participant H as 宿主
    participant C as Chief
    participant S as Staff
    U->>A: 需求与约束
    A->>H: send_request，选择 Chief 并说明需求
    H->>C: 当前工作区与冻结输入
    C->>H: submit_plan，分工、依赖和交付项
    loop 处理可执行节点
        H->>S: 职责、工具、直接上游、当前缺项
        S->>H: 工具调用或节点答复
        H->>H: 保存调用记录、版本与回执
    end
    H->>C: 节点输出、交付核对、待解决事项
    C->>H: submit_report，结论与依据
    H-->>A: 与原消息关联的交付或待答问题
    A-->>U: 总结、卡片链接或具体问题
```

| 交接 | 由模型决定 | 由程序提供 | 代码入口 |
| --- | --- | --- | --- |
| Assistant → Chief | 目标工作区、任务内容、实质性限制 | 交办编号、原消息定位、绑定目录、通知订阅 | [AssistantTools](../../plugin/standard/chat/src/tools/AssistantTools.kt)、[DelegateTaskTool](../../plugin/harness/agent-company/src/engine/DelegateTaskTool.kt) |
| Chief → 调度器 | 节点职责、依赖、交付形式和对象 | 节点与交付项的编号、图校验、执行队列和尝试次数 | [ChiefResponseTools](../../plugin/harness/agent-company/jvm/src/chief/ChiefResponseTools.kt)、[ChiefOffice](../../plugin/harness/agent-company/jvm/src/chief/ChiefOffice.kt) |
| 宿主 → Staff | 选择相关资料与执行方法 | 项目标识、受限的引用目录、直接依赖输出、工具声明、待交付项 | [ChiefContext](../../plugin/harness/agent-company/jvm/src/chief/ChiefContext.kt)、[TicketContext](../../plugin/harness/agent-company/jvm/src/workspace/TicketContext.kt) |
| Staff → Chief | 成果正文、证据、尚缺什么 | 调用编号、节点归属、可推导的交付目标、快照及摘要哈希 | [StaffCallAudit](../../plugin/harness/agent-company/jvm/src/staff/StaffCallAudit.kt)、[StaffDeliveries](../../plugin/harness/agent-company/jvm/src/staff/StaffDeliveries.kt) |
| Chief → Assistant → Human | 对原需求的结论、需要人决定的问题 | 最终交付版本、卡片链接、通知目标、去重标识 | [ChiefReports](../../plugin/harness/agent-company/jvm/src/chief/ChiefReports.kt)、[ChiefNotifications](../../plugin/harness/agent-company/jvm/src/chief/ChiefNotifications.kt) |

同一轮向两个 Chief 交办，会得到两份独立回执。接续原回执时，宿主从中提取父任务编号，向新节点提供原需求、汇报和卡片。Assistant 无需复述原任务。要在另一个工作区引用结论，接收方必须拿到有来源、绑定和版本的汇报。通知订阅只说明结果应送回哪条对话。跨项目制卡时，Assistant 在 send_request 的 use_reply 中选择一份汇报。宿主解析引用、校验源工作区和目标工作区权限，冻结汇报版本和正文，再写入接收任务的 sources。

### 哪些事件可以重试

- 网络暂时失败时，宿主按 15、30、60 秒间隔最多重试三次。Staff 模型流要完整返回，随后才执行其中的工具调用。
- 写卡回执丢失时，先回读并核对版本，再交付已有卡。相同节点的已发起写入有调用指纹，宿主会阻止原样重放。
- 已领取任务使用 epoch 校验写入。取消或新一轮领取后，旧执行不能覆盖当前状态。
- 普通 DAG 工单的恢复从 `paused` 重新排队。段落整理的人工修订可从已交预览另开一次修订，保留此前确认的修改。两种事件在用户界面有各自的操作。

### 双工作区调研的运行观察

同一条用户消息产生两条订阅。Reduction 工作区核对项目设计，个人工作区负责调研并制卡。第一次交付后，助手选择了 Reduction 的专项回复，把它交给个人工作区继续修订。两张工单分别保留自己的状态；接收方的资料记录含源工作区、源工单和汇报 SHA-256，哈希前八位为 `7a34c233`。上一份报告里使用的 Super 和 Worker 是当时的称呼，当前界面与协议分别称为 Assistant 和 Staff。

实际出现过一次错配。第 04 张卡讲状态图恢复，首次入账的回执却指向研究时用过的一张旧卡。修正后重新核对已保存的快照，首轮六项的目标卡名与回执卡名全部相符。Windows 隔离测试另覆盖两项交付中的零项、一项、重启续做和两项完成，并核对了交付后用户再次修改卡片时的历史版本。[回执回归测试](../../platform/windows/test/integration/workflow/StaffDeliveryContract.kt) · [桌面对话测试](../../dev/checks/platform/windows/desktop-assistant-smoke.mjs)

下载论文与阅读内页有不同的证据。下载记录保存 arXiv 版次与 PDF 哈希；读取非空正文还会保存带 `#page=` 的来源。原文核读及接续反馈两轮合计向 Staff 返回九篇固定版本论文的 50 个不同页面。例如，MetaGPT 的实验设置与 SoftwareDev 结果分别见固定版的第 7、8 页。页码回执说明该页文本送到了模型，作者的实验是否支持卡片结论仍要逐项核对原文。[原页读取](../../plugin/harness/agent-company/jvm/src/staff/StaffResearchTools.kt)
