# 模型与 Harness 的边界

把主管从一个模型切到 DeepSeek 后，主管仍然要提交可验证的计划。DeepSeek 的默认思考模式不接受强制工具参数，因此模型层要选择合法的调用方式，Harness 继续检查实际返回的计划。模型返回普通文字时，原来的结果要求仍然有效；纠正预算用完就明确失败。

本约定覆盖普通对话、主管查询与提交、worker 同一尝试中的材料分页，以及本机和配对模型接口。模型选择和思考配置来自用户设置，兼容处理不擅自切换模型或关闭思考。真实工具由宿主授权和执行，模型插件只能返回请求执行的工具调用。

```mermaid
flowchart TD
    B["业务角色与已选模型配置"] ==> H["Harness · 编排与结果校验"]
    H ==> M["通用模型契约"]
    M ==> P["模型插件 · 能力决策与私有状态"]
    P ==> W["传输 · 请求、流与取消"]
    H --> T["工具端口 · 授权、执行、回执"]
    T --> H
    H ==> R["已验证的结果"]
    classDef done fill:#174c4c,color:#fff,stroke:#123f3f,stroke-width:3px;
    class R done;
```

## 代码归属

| 位置 | 职责与依赖 |
| --- | --- |
| `runtime/api` | 消息、工具声明、语义要求、模型会话、能力决策、错误和观察端口。不得依赖应用、设备、HTTP 客户端或具体模型实现。 |
| `runtime/tool` | 把各来源的工具包装成统一能力，校验参数、授权、确认、超时、失败分类和长结果只在这里实现一次；现有 `ToolRegistry` 是对外适配层。 |
| `plugin/model/support` | 各提供方的参数组合检查、请求编解码、流解析、私有续接状态和远端资源释放。依赖通用契约及明确的底层基础库；不依赖应用或 Harness 实现。 |
| `runtime/lifecycle` | 工具循环、完整响应检查、结果校验和有限语义纠正。通过模型会话与工具端口工作，不读取角色配置或厂商字段。 |
| 桌面宿主与平台组装层 | 将角色设置绑定到具体模型，通过模块接口连接真实工具、存储和诊断观察器，并确定一次任务或节点尝试的生命周期；具体由 `app/desktop-host`、`app/desktop-superagent-host` 与 `platform/android`、`platform/windows` 承担。 |

`:plugin:model:support` 和 `:runtime:lifecycle` 是独立编译模块，互不依赖；公共契约归 `:runtime:api`。宿主配置、权限和存储胶水归桌面宿主或平台组装层。不得通过额外 `srcDirs`、重复实现、反射或宿主类加载器绕过这些边界。现有对外入口可以保留薄适配，但真正的模型参数处理和循环只有一份实现。

## 调用要求与能力决策

业务声明消息、可用工具和结果要求。连接凭据与厂商选项由组装层绑定到模型会话；通用循环不解释它们。模型层在发送前返回本次调用策略，并保持原始语义要求供 Harness 校验。

| 组合 | 发送方式 | 返回后的要求 |
| --- | --- | --- |
| DeepSeek 默认或开启思考，必须工具调用 | 保留模式，发送 `tool_choice=auto` | 必须实际返回已声明的合法调用；普通文字不能满足要求。 |
| DeepSeek 显式关闭思考，必须工具调用 | 发送原生 `tool_choice=required` | 仍须检查调用名、参数、关联及完整结束，不能只信任提供方强制参数。 |
| 工具可选 | 使用提供方支持的普通工具方式 | 文字与工具调用都按本轮契约检查。 |
| 无工具收尾 | 不再声明工具 | 使用已有回执完成答复，不接受新工具调用。 |
| 能力、参数或绑定无法满足要求 | 在发送前返回明确错误 | HTTP 次数和工具副作用均为零。 |

能力必须描述组合限制和默认模式，不能只列“支持思考”“支持工具”两个互不关联的布尔值。公共 Chat Completions 编码可复用；提供方规则仍由相应模型插件负责。决定使用 `auto` 不等于把“必须调用工具”改成“可选”。模型插件不隐式增加推理轮次或执行工具。

### 模型调用状态机

```mermaid
stateDiagram-v2
    state "收到语义请求" as Input
    state "绑定与调用策略已确认" as Ready
    state "等待模型完整响应" as Awaiting
    state "合法工具调用待处理" as Tools
    state "输出需要纠正" as Correction
    state "结果已验证" as Accepted
    state "明确拒绝或失败" as Rejected
    state "本地请求已取消" as Cancelled
    [*] --> Input
    Input --> Ready: MA01 确认绑定与语义要求
    Input --> Rejected: MA02 发送前拒绝不支持的请求
    Ready --> Awaiting: MA03 发送原生约束请求<br/>MA04 发送宿主校验请求
    Awaiting --> Tools: MA05 收到完整合法工具调用
    Awaiting --> Correction: MA06 返回未满足约束的输出
    Correction --> Ready: MA07 在剩余预算内纠正
    Correction --> Rejected: MA08 纠正预算耗尽
    Awaiting --> Rejected: MA09 流未完整结束
    Awaiting --> Cancelled: MA10 取消并结束本地请求
    Tools --> Ready: MA11 回传实际工具回执
    Awaiting --> Accepted: MA12 接受允许的最终答复
    Tools --> Accepted: MA13 接受已验证的终态表单
    Awaiting --> Tools: MA14 收到参数不可用的已声明调用
    Tools --> Ready: MA15 回传非法参数的失败回执
    Tools --> Correction: MA16 非法参数回执达到每轮上限
    Accepted --> [*]
    Rejected --> [*]
    Cancelled --> [*]
```

MA01–MA04 从已选模型、有效模式和实际传出字节核对；不支持的组合在 HTTP 前拒绝。MA05、MA09 必须观察终止事件，完整外观的 JSON 不能证明传输完整。未声明调用、重复调用 ID、超过本轮数量上限和截断输出属于整轮协议错误，不能产生工具副作用，也不提交候选状态。参数不可用的已声明调用按每条调用处理：MA14 接收该调用，助手消息连同失败工具回执写入历史，MA15 把失败作为该工具的失败回执答复，工具不执行，会话继续；这类完整响应的续接状态按 MS10 提交，不按整轮错误丢弃。每轮最多为三条参数不可用的调用回传失败回执；第四条不再获得回执，按 MA16 转入纠正或拒绝（有剩余预算按 MA07 纠正，否则按 MA08 结束）。MA11 回读工具的实际结果并保持调用 ID；宿主执行前重新核对权限。

主管查询、材料分页和表单纠正都由公共 `ModelLoop` 推进；角色只提供声明、权限检查、真实读取和业务校验回调。MA11 为每个合法调用追加原 ID 对应的实际结果；业务拒绝返回真实错误回执，混合批次中暂不处理的表单或读取返回明确的延期回执。非法协议没有执行回执。新材料和纠正指令只追加到历史末尾，不能改写已有用户消息。

主管整个阶段共用一次表单纠正预算，跨页不重置；查询和材料读取没有累计额度；超过原 24 轮后工具声明仍保留，由 orchestrator 按真实回执决定继续或提交。公共模型 HTTP 入口仍然只执行一次推理，缺少必需调用时明确拒绝，由调用方决定是否纠正。Assistant 和 worker 不再以累计轮数结束或触发额外的无工具收尾；明确的无工具请求仍按原权限契约处理。语义错误、能力不支持与网络中断使用不同的错误类别，不能把协议错误当成网络故障无限重试。

## 工具能力的统一调度

用户让执行者做一件事时，模型只看到一份工具清单。无论工具来自插件、harness、卡片、工作区还是以后的外部 MCP，名字和声明都原样保留，执行都经过同一个调度器：先认参数，再问授权和不可撤销确认，最后执行并分类失败。来源只是能力上的一个标签，不再是另一条处理路径。长结果仍交给 `LongResults`，取消仍结束整轮。

`Capability` 描述一个能力；`CapabilityRegistry` 按注册顺序保存唯一名字；`CapabilityDispatcher` 负责调用到结果的最后一步；`CapabilityAuthorizer` 与 `ConfirmationGate` 默认放行，留给工单授权和“先问用户”接入；`CapabilitySource` 为外部提供方预留入口。现有 `ToolRegistry` 只是这层适配，调用点签名不变。

```mermaid
stateDiagram-v2
    state "已声明的能力" as Declared
    state "已授权" as Authorized
    state "等待用户确认" as Confirming
    state "执行中" as Running
    state "已交回结果" as Returned
    state "工具失败回执" as Failed
    state "已拒绝" as Rejected
    state "本轮已取消" as Cancelled
    [*] --> Declared
    Declared --> Rejected: TC01 未知工具
    Declared --> Failed: TC02 参数不可用（本轮最多三次回执）
    Declared --> Authorized: TC03 参数有效
    Authorized --> Rejected: TC04 授权拒绝
    Authorized --> Confirming: TC05 不可撤销动作
    Confirming --> Running: TC06 用户同意
    Confirming --> Rejected: TC07 用户拒绝
    Authorized --> Running: TC08 只读或可撤销动作
    Running --> Returned: TC09 返回结果（必要时切成长结果）
    Running --> Failed: TC10 超时或异常分类
    Running --> Cancelled: TC11 取消结束本轮
    Returned --> [*]
    Failed --> [*]
    Rejected --> [*]
    Cancelled --> [*]
```

TC01、TC02、TC04、TC07、TC10、TC11 都在 `CapabilityDispatcherTest` 中读取实际返回的状态和错误码；TC09 另由 `LongResultsTest` 核对分片与原文完整性。参数问题按调用返回 `invalid_arguments`，整轮最多回传三次由现有模型循环计数（`ModelLoopTest` 覆盖），调度器不重置预算。授权、确认和超时都不执行工具本身；取消保持原来的 `CancellationException` 语义。

## 会话与续接

普通对话的一次运行、主管的整个查询与纠正阶段、worker 的一次节点尝试分别拥有模型会话。材料分页、工具查询、纠正和最后的无工具答复借用同一会话；借用方不关闭它。所有者在结束、失败或取消时统一关闭。

提供方的推理内容、远端租约等保存在模型插件私有状态中。Harness 不识别 `reasoning_content` 或供应商租约字段。HTTP 和配对接口原样转交不透明续接对象，由相应模型插件验证提供方、模型和调用关联。更换模型或使用不属于当前调用的状态，必须在 HTTP 前拒绝。

### 会话状态机

```mermaid
%%{init: {"layout":"elk","state":{"useMaxWidth":false,"rankSpacing":80,"nodeSpacing":80}}}%%
stateDiagram-v2
    direction LR
    state "尚未建立会话" as Fresh
    state "会话可用" as Active
    state "本地会话已关闭" as Closed
    [*] --> Fresh
    Fresh --> Active: MS01 建立并绑定会话
    Active --> Active: MS02 提交完整响应的私有状态<br/>MS03 导入匹配的续接信息<br/>MS04 跨查询分页与纠正复用<br/>MS05 丢弃失败或截断的候选状态<br/>MS06 拒绝不匹配的续接信息
    Active --> Active: MS10 提交答复非法参数调用的续接状态
    Active --> Closed: MS07 结束失败或取消后关闭
    Closed --> Closed: MS08 重复关闭不重复释放<br/>MS09 拒绝关闭后调用
```

完整响应提交新的续接状态。整轮协议失败或截断按 MS05 丢弃候选状态，不污染最后一份可用状态；已声明调用只有参数不可用时响应本身仍完整，历史保留该助手消息和失败工具回执，续接状态按 MS10 提交并在后续请求中沿用。无工具收尾可以释放提供方不再需要的远端工具租约，但不能提前销毁最终答复仍需使用的上下文。

关闭是幂等的，后续调用显式失败。释放失败必须可观察，不能宣称远端已停止；有主要错误时保留原错误并关联清理错误。私有推理不进入面向用户的正文、工具结果或普通诊断正文。

### 模型资源关闭

工作区退出或切换模型时，关闭请求先禁止新推理，再等待正在执行的调用和资源释放。远端拒绝释放时，保留原租约与失败状态；下一次明确调用关闭仍需释放同一租约。并发关闭者都等待实际释放，不能因为另一个调用已开始关闭便提前成功返回。

```mermaid
stateDiagram-v2
    direction LR
    state "持有模型资源" as Open
    state "等待释放回执" as Closing
    state "释放未确认" as Failed
    state "已关闭" as Closed
    [*] --> Open
    Open --> Closing: MC01 请求关闭
    Closing --> Closing: MC06 并发关闭等待
    Closing --> Failed: MC02 释放失败
    Failed --> Failed: MC03 再次释放失败
    Failed --> Closed: MC04 重试获得释放回执
    Closing --> Closed: MC07 首次释放成功
    Closed --> Closed: MC05 重复关闭
```

测试通过本机 HTTP 服务持有测试租约。失败用例独立读取服务端租约集合和释放请求中的身份；并发用例在服务端持住释放响应，核对两个关闭 future 都未完成，再放行并读回空租约集合。这里只验证模型适配层的资源协议，不能替代远端服务本身或工作区整体退出的验收。

## 组合验收

1. 用本机 HTTP/SSE 提供方夹具独立拒绝非法组合，检查 DeepSeek 默认、开启、关闭思考与必需工具、可选工具、无工具的九个组合。核对实际发送字段及模式未被暗改。
2. 同一通用 Harness 接 DeepSeek、DSH 和 Responses 系列适配器，执行同一个合成查询流程；回读工具调用次数、关联 ID、结果及最终答复。
3. 从主管生产入口经同一公共驱动运行查询、读卡、结构化计划以及一次纠正。记录驱动实际收到的消息、调用 ID 和要求，并与每次模型 HTTP 请求核对。材料读取必须回传原调用 ID 对应的实际页；合法调用被业务校验拒绝时，下一次请求须保留原调用和真实拒绝回执。混合查询、读取和提交批次只执行查询，未执行项明确返回延期回执。一次纠正预算覆盖整个阶段，翻页不能重置；实际执行超过 24 个查询后仍提供查询与提交工具，下一请求保留全部实际回执。
4. 从 worker 节点入口跨页运行超过原额度，保留实际工具回执及相应续接信息；由 orchestrator 的结构化监督决定继续、调整或结束，用户取消和撤权仍及时生效。
5. 注入截断、重复或未知调用、非法参数、取消、换模型和清理失败。独立观察 HTTP 次数、实际工具副作用与资源释放，不从“成功”日志反推结果。
6. 模块检查同时验证 Gradle 依赖、源码编译归属和跨层引用，并用非法依赖、混编目录或厂商字段泄漏作负对照。根 `verifyRelease` 包含这些检查。

主管 HTTP 夹具覆盖 DeepSeek 三种思考模式和 Dot 的分页、业务纠正及非法参数纠正。Responses 的普通消息显式带 `type: message`，工具结果必须对应实际等待的调用；追加用户文字不能替代工具回执。Dot 拒绝非法候选后，统一 HTTP 时间线须证明旧租约先释放、新租约后创建，且旧非法调用不会重发或获得伪造回执。验收器复解析实际响应，与调用清单和驱动观察交叉核对，并通过删除或篡改回执、调用 ID、材料内容、延期结果、纠正预算和释放顺序的负对照证明拒绝能力。

组合测试只使用隔离资料和合成标记。原始 400 的回执用于定位 MA03/MA04 策略缺失，不重放个人报销资料。配置上的临时关闭思考保留为用户设置；新实现必须在开启和默认思考模式下独立通过上述验收。

### 编译边界检查

运行 `:verifyPluginBoundaries`。Gradle 从实际生产编译和运行配置导出已解析依赖、编译源码根与独立模块的 class 目录；检查器读取字节码类型引用，不加载业务类。`plugin/tool` 下有构建声明的工具实现由各自模块独立编译，通过公开能力参与组装，不保留混编回应用的例外。本表 core、model、harness 分别指 `:runtime:api`、`:plugin:model:support`、`:runtime:lifecycle`。

报告中的 `sourceOwners` 为实际注册的生产模块列出 `id`、`directory`、`sourceRoots` 和 `sourceFiles`，由 Gradle 从生产 Kotlin、Java 源集及 `JavaCompile` 输入导出。已编译 class 优先确定类型归属，源码归属补齐其余类型；`com/mindtravel/reduction/` 自有命名空间中无法确定归属的引用按 BM03 拒绝，不能当作外部依赖跳过。owner 条目缺失、重复或无效时，先拒绝该报告。

| 编号 | 可观察的拒绝条件 |
| --- | --- |
| BM01 | core 依赖 HTTP 或业务模块，model 与 harness 相互依赖，或生产配置间接引入未允许模块。 |
| BM02 | 编译源码根属于另一模块，或应用通过 srcDirs 再次编译 core、model、harness 的实现。 |
| BM03 | 已编译的类型引用越过模块边界；即使依赖报告被删改，字节码引用也必须报错。 |
| BM04 | 通用模块出现厂商请求字段，或通过反射、动态类加载绕开编译依赖。 |
| BM05 | 同一生产类由两个模块输出。没有独立编译输出时检查直接失败。 |

dev/checks/integration/module-boundaries.test.mjs 注入以上非法配置和字节码负对照，证明校验器会拒绝。根门禁同时运行检查器及其负对照，完整报告写入 build/reports/plugin-boundaries/。


## 类型化模型传输

Windows 和 Linux 桌面通过本机 HTTP 调用 Dot，默认地址为 `http://127.0.0.1:8788/v1/responses`。在桌面设置「高级设置 → 本机 API 连接 → GPT-Dot 转发地址」保存中继地址，角色模型和配对转发使用这一台宿主保存的值。桌面与配对转发返回明确的状态码、响应头与完整响应正文。宿主拥有连接及取消，模型适配器解释提供方 JSON/SSE。流式回调转交原始正文片段，模型验证终止事件后才接受结果。

返回的响应已经读完并关闭底层资源。取消或读取失败时，传输先释放本次资源再抛错；未取得有效 HTTP 结果不能用成功状态补齐。非成功 HTTP 响应也保留真实状态、响应头和正文，由模型适配器按提供方语义分类。配对模型结果使用版本化的类型化信封，不接受旧的正文尾标格式；两端格式不匹配时在推理前明确拒绝。

宿主读取 HTTP 正文时同步调用流回调。片段可能跨越 SSE 帧或 JSON 边界。模型解码完整供应商事件后即可发出可见内容。回调结束前，宿主持有响应和取消注册。成功、读取失败或取消都必须先关闭资源。供应商终态与工具调用合法性由模型校验。

仅提供 ModelTransport 的既有非流适配器继续在完整响应返回后交付内容。原生 Codex 的 thread/sample 路径仍为非流采样，结束后封装 SSE 正文；这里没有宣称它具备新增的令牌流。真实 HTTP 适配器测试分别锁住响应尾部，证明流路径提前交付模型内容、缓冲路径等待尾部，并检查取消/截断后的连接释放。

### 模型传输状态机

```mermaid
%%{init: {"layout":"elk","state":{"useMaxWidth":false,"nodeSpacing":80,"rankSpacing":80}}}%%
stateDiagram-v2
    state "准备请求" as Idle
    state "读取响应" as Reading
    state "资源已关闭，交回完整响应" as Returned
    state "资源已关闭，返回错误" as Failed
    state "取消已结束本次资源" as Cancelled
    [*] --> Idle
    Idle --> Reading: MT01 启动传输
    Idle --> Cancelled: MT02 发送前已取消
    Reading --> Returned: MT03 完整成功响应并关闭<br/>MT04 完整非成功响应并关闭
    Reading --> Failed: MT05 读取失败并关闭
    Reading --> Cancelled: MT06 传输中取消并关闭
    Returned --> [*]
    Failed --> [*]
    Cancelled --> [*]
```

MT01–MT04 回读实际状态码、重复响应头与正文。正文内类似旧状态尾标的普通文本须原样保留。MT05–MT06 核对实际 HTTP 连接已释放。SSE 采用分块输入，检查正文增量、终止事件及完整正文一致。模型、Harness、配对和 Native Codex 回归沿用同一类型契约。
