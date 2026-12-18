# 诊断事件与完整性规范

评审稿见[从一次空格录音到一份代码交付](./operation-diagnostics.md)，涵盖操作时间线、释放证据、隐私和导出。

状态：组件与接入已实现，自动回归及隔离合成、真实两轮对话验收完成。本文规定采集与验收的共同契约；实际验证范围以文末证据与边界为准。

用户在手机上提交一段话，电脑调用模型与工具，工具失败后重试，最后把结果写回原对话。诊断必须保留各次尝试及可读取的证据，并分别说明业务结果、记录完整性、远端观察范围和页面显示结果。应用重启后仍能核对；不能用最终成功补造中途丢失的输出。

## 组件与保留边界

Android 冷启动先打开当前记录器并锁定它的归属，随后可以立即持久化新事件。后台线程逐段检查历史。恢复期间健康回执的 `historyRecovery` 为 `pending`，完整性为 false；完成后才根据实际缺口给出结果。`findTraces` 在返回前补齐派生索引。首屏、首次设置按钮响应及分段计时从 Android 系统侧采集。

```mermaid
stateDiagram-v2
    state "历史待核查" as Pending
    state "历史核查结束" as Checked
    state "已关闭" as Closed
    [*] --> Pending
    Pending --> Pending: DR01 新事件已落盘
    Pending --> Checked: DR02 异常退出和损坏分段已核对
    Pending --> Closed: DR03 待核查时关闭
    Checked --> [*]
    Closed --> [*]
```

`logging/diagnostics` 是 Android 与桌面共用的 Kotlin/JVM 组件，只依赖 JDK 与宿主提供的 JSON 实现。负责事件契约、显式上下文、脱敏、证据存储、读取和完整性核验。模型适配、业务事务、设备操作与 UI 回执由所属模块接入，诊断组件不批准操作、不改变业务结果。

诊断组件本身完整保留历史日志与证据，不在启动、读取、修复或空间告警时改写、截断、搬走或删除历史原件。现有 v1 目录只读，桌面数据目录清理不碰 v1。桌面版本在启动完成后由[数据目录自动清理](../../data/storage/data-directory.md)按总天数 14 天与总量 500 MB 双上限滚动 v2 trace：从最旧的 trace 开始整项连同同名报告移入数据目录的 `retired/<日期>/`，保留 30 天后删除；正在写的 trace 不碰；`v2/evidence` 仍可能被保留的 trace 引用，不自动清理。新格式使用显式版本与独立存储代次，未知版本报不支持，不猜格式。

文本与 JSON 在持久化前脱敏；图片等二进制保留原字节。摘要对应实际保存的字节。日志不采集模型隐藏推理。完整保留不意味着声称所有外部状态可观察。

实现入口为 [事件目录](../../../logging/diagnostics/src/DiagnosticContract.kt)、[存储](../../../logging/diagnostics/src/DiagnosticLog.kt)、[核验器](../../../logging/diagnostics/src/DiagnosticVerifier.kt)、[脱敏](../../../logging/diagnostics/src/DiagnosticRedactor.kt)和[文本分段采集](../../../logging/diagnostics/src/DiagnosticTextCapture.kt)。代码包为 `com.mindtravel.reduction.logging.diagnostics`，构建路径为 `:logging:diagnostics`。业务账本与个人日志仍在原模块。

[流式脱敏器](../../../logging/diagnostics/src/DiagnosticStreamRedactor.kt)在分段写入前处理完整输出。缓冲上界取决于固定处理块和已注册秘密的最长长度，不随无换行输出的总长度增长；凭据值以状态消费，不先写未脱敏临时文件。输出按最多约 64 Ki 字符聚合为证据段，给模型的显示截断不截断诊断副本。[远端联合核验](../../../logging/diagnostics/src/DiagnosticRemoteEvidence.kt)独立检查已认证的跨设备证据，其可信来源要求见下文。

新格式的 schemaVersion 与 contractVersion 都为 2，写入独立的 `diagnostics/v2/`。事件以 trace 下的有序 JSONL 段保存；每行含段身份、前段关联及记录摘要。正文、附件和长输出分段按 SHA-256 寻址。核验报告保存在独立目录，以报告身份固定截止事件，不回写事实。原 `diagnostics/manifest.json`、`traces/` 与 `evidence/` 仍是 v1 原件。

新 v2 段采用 `16 位段序号-完整 processInstanceId.jsonl`，文件名共 59 字符，避免重复 UUID 把常见 Windows 临时目录推过旧版路径限制。以排他创建保留新段，冲突时重新分配序号，不覆盖已有文件；事件中的完整进程身份、前段关联与摘要规则不变。早期 96 字符的 v2 段继续原名读取，与新段共存；不重命名、迁移或删除历史段。

组件默认完整保留，自身不按天数、条数或容量清理；桌面的 v2 trace 滚动规则见上文和[数据目录自动清理](../../data/storage/data-directory.md)。剩余空间低于 256 MiB 时预警；恢复空间后解除当前低空间状态，历史告警仍保留。写入失败与空间不足分别报告，不自动迁移。

## 事件公共字段

每条事件必须有格式及契约版本、稳定 eventId、eventType、traceId、spanId、可空 parentSpanId、links、记录来源与进程实例、序号、UTC 与单调时钟、构建身份、component、businessRefs、outcome、dataRef。类型、允许的缺省和生命周期角色由组件内事件目录校验。

| 字段 | 类型与约束 |
| --- | --- |
| schemaVersion / contractVersion | 整数，当前均为 2；未知版本明确拒绝 |
| eventId / eventType / traceId / spanId | 非空字符串；同 eventId 的事实只能有一个版本 |
| parentSpanId / links | 父项是本地原执行的 span 或 null；links 是显式关联数组 |
| deviceId / processInstanceId / originProcessInstanceId | 诊断存储身份、实际写入记录器实例、事实原始记录器实例；补送时分别保留 |
| sequence / monotonicOffsetNs | 正序号与非负偏移；同记录器递增，单条 trace 序号不必连续 |
| atUtc / observedAtUtc | 原发生时间与本次落盘观察时间，均为 UTC |
| build / component / businessRefs | 构建与组件身份、类型明确的业务引用；epoch/attempt 为数字 |
| outcome | 空值用于观察；终态使用目录允许的 ok、succeeded、failed、cancelled、denied、rejected、incomplete、effect_unknown 等值 |
| dataRef | 含 schemaVersion、SHA-256、bytes、MIME、脱敏和完整性状态的证据引用 |
| segmentId / previousSegmentId / recordDigest | 追加段、前段或 null、当前事件行内容的完整性摘要 |
| contractIssues | 字段、身份或事件目录不符的具体问题；违规事实保留，但不能通过完整核验 |

- 一次入口动作一个 trace；一次模型调用或工具尝试一个 span。重试新建 span 并关联原尝试。
- 对话事件带 conversationId、originMessageId；模型带 requestId；工具带 executionCallId 并在存在模型调用时带 modelCallId；工单沿用 ticket、node、attempt、epoch；通知带 deliveryId 与原消息。
- 跨进程和跨设备使用 links，不把远端记录伪装成本地父子调用。配对代次与认证来源参与关联校验。
- 一件事结束后，它的 trace 不再追加。重启后的恢复核查、重新显示这类观察写进本次启动自己的 trace（`startup-<processInstanceId>`，profile=system），每条用 `links[{relation:"observes",traceId}]` 指向旧 trace。真正继续执行旧工单或旧对话轮次属于那件事本身，仍写回原 trace。
- 原业务发生时间与补送观察时间分别保存。单调时间仅在同一记录器实例内比较。
- 非终态事件不宣称成功；缺失信息标明原因，禁止用空身份或猜测值通过核验。

模型产生工具调用时，关联链为 `requestId → modelCallId → executionCallId`：requestId 标识这一轮实际模型请求，modelCallId 沿用该响应中的工具调用身份，executionCallId 标识宿主这次执行。ChatSession 与 OrchestrationTools 将同一轮 requestId 传给网关、model.tool.* 和 ToolRegistry；下一轮或重试使用新请求身份。嵌套工具沿实际 parentSpanId 记录，并引用 parentExecutionCallId；没有直接模型调用时 modelCallId 明确为空，不能借用父调用冒充新的模型指令。

后台入口必须声明 notificationExpected。只有入口明确没有原会话（originKnown=false，且没有 conversationId/originMessageId）的独立 background_task 才能设为 false；实际出现 published/received 仍会激活通知链。会话入口还可固定 speechExpected，已经链接的真实播放始终优先核验，不能事后用 skipped 隐去已经开始的语音。

本地模型适配器必须记录 adapterVersion。外部服务没有暴露部署版本时，providerVersion=unknown 与 versionStatus=not_observed 明示范围，不据此虚构提供方版本。它不阻断已声明的本地可见链路核验，但报告不能声称已核验提供方内部执行。

## 事件目录

保留现有明确的事件名。事件目录为每项登记正文类型、必填身份、证据引用、开始或终态角色及允许的前驱。异常观察与调用终态分开，避免同一调用重复结束。

`DiagnosticContract.catalog()` 返回可机读的完整目录，包含 requiredData、requiredRefs、lifecycle、role 和 identity。下面是目录的业务分组；精确字段类型以同版本目录为准。未知事件、缺字段和错类型返回缺口，不向业务调用方抛出契约异常。

| 类别 | 事件及必要内容 | 收尾要求 |
| --- | --- | --- |
| 输入 | conversation.input.submitted / persisted / rejected；原始与显示正文、附件、会话和消息身份 | 接受须有持久化证据；拒绝须有原因 |
| 提交校验 | conversation.submission.started / parsed / finished；原始附件请求证据、submissionAttemptId、解析结果与原因 | 解析前就记录实际请求；accepted/rejected/duplicate 各自是提交尝试的终态 |
| 上下文续接 | conversation.resumed；前序 event/span/process 身份与 resumed_from link | 新进程或新上下文使用新 span，不伪造旧父子关系；只在本进程真的往该 trace 记下新工作前写一次，仅打开或重新显示不写 |
| 会话异常 | chat.exception；实际异常原因链与发生 phase | 只观察模型准备或答复装配失败，不自行产生模型、工具或业务终态 |
| 图片退回 | conversation.image.fallback；会话身份与退回原因 | 只记录图片消息改走纯文本的实际原因，不表示文本没有送达 |
| 回复 | conversation.reply.persisted / failed；来源消息、回复身份、正文与保存结果 | 保存失败不能记作交付 |
| 模型 | model.request / first_output / response；实际消息、工具声明、模型配置、材料来源及版本、结束原因与分片范围 | model.response 为唯一收尾；exception 是异常观察 |
| 模型执行计划 | execution.model.planned / aborted；独立 requestId、provider、model、attempt 与准备边界 | 每个计划必须有同身份 request/response，或准备失败且 invocationStarted=false；两条路互斥 |
| 传输 | model.wire.request / response_batch / capture_closed、HTTP 状态；传输身份、可见请求、分片序号 | 流中断保留已收到部分及最后序号 |
| 工具 | tool.requested / authorization / executing / returned；请求与实际参数、声明、授权决定、输出和回执 | 拒绝可在开始前收尾；实际执行必须有结果或效果未知 |
| Shell | shell.launch.requested / started / first_output / launch.failed / exited / output；命令、cwd、进程身份、输出、退出与超时（无运行时限时 timeoutSeconds 为 null，exited 始终带实测 timedOut；launch.requested 的 cwd、actualWorkDirectory 与 workspace.path 是交给沙箱的主工作区真实路径，工单草稿目录只出现在 work.path） | launch.requested 开始尝试；started 仅在实际监督进程创建后观察（scope=supervisor），first_output 记录命令第一块输出到达及 elapsedNs；launch.failed 或 exited 唯一收尾；停止尚未确认保留未收尾状态 |
| 命令作业 | shell.job.dispatched / result；命令、退出码或 null、成功标记与输出前缀 | 记录已派发的后台命令作业及其实际结果，不替代 shell.exited 的进程结束事实 |
| 工作区运行 | workspace.* 观察（生命周期、任务事件、模型与工具观察、命令执行与传输）；动作、状态、身份与观察数据 | 只记录已提交的运行观察，不替代任务账本或业务回执 |
| 工单 | task.accepted / started / state.persisted；工单、尝试、授权代次、原件与产物引用 | 以业务账本和回执核对最终结果 |
| 上下文绑定 | task.context.bound；ticket、epoch、kind=node/model/chief_response 及实际绑定快照 | 只证明父作用域已经绑定，不表示模型或执行器已启动；子项不能指向从未留下事实的父 span |
| 复用报告 | task.reused；原报告版本、状态、原件摘要和当前交付身份 | outcome=referenced 只证明本次引用已核验报告，不伪造新的 accepted/started，也不展开旧 UI 义务 |
| 通知 | notification.received / acknowledged、conversation.delivery.persisted；投递身份、原消息、保存与确认 | acknowledged 只用于确认成功，false 另记失败或待重试 |
| 通知期望与终止 | subscription.bound / published / closed、mirror.acknowledged / mirror.closed（均在 notification 前缀下） | 按本入口已发布集合逐项闭合；镜像与原接收端分别核验，终止必须有独立权威回执 |
| 取消 | cancellation.requested / observed；目标调用、请求身份、实际停止或效果核对依据 | 请求取消不等于实际停止 |
| 页面 | conversation.rendered；会话、消息、内容版本和页面实例 | 必须来自实际渲染后的确认，刷新通知不算；本进程正在记录的轮次写原 trace，重启后重新显示写启动 trace 并 observes 原 trace |
| 恢复 | recovery.observed；旧进程、旧 span、发现时间、证据或坏段位置 | 写在启动 trace 并 observes 旧 trace；同一结论只记一次；不补造原退出码 |
| 采集 | evidence.capture.started / segment / interrupted / finished；采集身份、有序分段和摘要 | 递归核对分段；中断与存储失败分开报告 |
| 采集与消息绑定 | capture.bound / audio.persisted / submitted / transcription；captureId、submissionId、音频原件、转写 | 原消息通过 voice_input link 读取同一本机采集追踪，不复制或猜补设备事实 |
| 插件配置 | plugin.configuration.requested / saved / failed；插件身份、配置代次、动作、状态与业务回执 | 配置保存不表示插件实际就绪 |
| 插件运行 | plugin.requested / ready / released / failed；实际执行范围与资源回执 | 设备资源仍在释放中时只记 pending/error 观察，确认释放后才结束 |
| 语音输出 | speech.requested / finished / cancelled / failed；utteranceId、播放观察和生成线程结束 | 实际播放回调与生成线程退出均已观察，不能靠时长估计封存 |
| 语音合成 | tts.requested / returned / failed；请求身份、文本、实际音频与格式 | 每个合成请求独立收尾，保留实际生成与送去播放的音频 |

核心正文要求：

| 事件 | 必填正文与关联 |
| --- | --- |
| trace.started | profile、profileVersion=2、conditions；uiSubscribed/remoteExpected 必须为布尔值 |
| model.request | boundary、model、provider、messages、tools、materials；refs 含 requestId/model/provider/providerVersion/adapterVersion |
| model.response | boundary、events、content、streamComplete、doneObserved、elapsedNs；requestId 对应唯一 request |
| tool.requested / executing | name、arguments；executing 另有 declaration；refs 含 executionCallId、tool |
| tool.authorization | requestedArguments、allowed、scope；允许执行时另有 effectiveArguments |
| tool.returned | text、status、elapsedNs、receipts；executionCallId 对应同一执行 |
| tool.receipt.persisted | status、text、receipts、authorizedAtReturn；额外关联 operationId，需独立业务回读 |
| cancellation.requested / observed | requestId、targetSpanId；observed 另有 stopped、effectKnown、实际观察 evidence |
| conversation.rendered | messageId、contentDigest、pageInstanceId；关联原会话和原消息 |
| notification.acknowledged | acknowledged 必须为 true；关联原会话、原消息和 deliveryId |
| conversation.reply.persisted / conversation.delivery.persisted（要求 UI 时） | displayedContentDigest 为真实显示源文本的 SHA-256，digestScope 固定 original_displayed_text；同一业务事务回执绑定这些字段与脱敏 dataRef |
| recovery.observed | previousProcessInstanceId、recoveredFrom、reason、externalEffects、issues |

materials 每项带 messageIndex/source/status，observed 来源还必须带 sourceId/revision；每条实际组装消息均须有来源项。正文完整不代替来源完整，裁剪与摘要决策也需随组装来源保存。模型与传输分片按实际序号核对连续性。

授权分为 dispatch（当前已绑定目录允许派发）与 target_effect（业务所有者核对具体目标与副作用）。执行必须有同 executionCallId 的派发授权；副作用回执另需目标授权。前者不能证明后者。UI 展示进度使用 chat.tool.*，不冒充真实工具执行事件。tool.audit.cancelled 和 tool.exception 都是观察，真正收尾仍由 tool.returned/denied/cancelled 完成。

ToolRegistry 外层实际抛出异常时，tool.failed 是失败终态。task.started 与 task.execution.returned 使用同一 task-attempt span；后者只声明 scope=local_task_owner、localExecutionEnded=true 和 outcome=returned，不把普通本地返回等同于操作系统整棵进程树已停止。真正取消另按 cancellation 的执行范围核对停止与效果。停止尚未确认的 cancellation.observed 保留为非终态观察，后续实际停止可使新报告通过，旧报告不改写。

插件子链通过 tool.plugin.linked、model.plugin.linked 或 plugin.invocation.linked 关联。核验器读取同一本机 plugin profile，并核对反向 plugin_invocation 链接、插件身份、执行 scope 和来源 span；已声明 pluginId 的实际工具执行不能缺少该子链。配置 unknown 与 interrupted 保留实际未知状态，不伪称未写入或已保存。

## 入口覆盖

覆盖声明在入口开始时固定规则版本与期望阶段；不能根据最终缺少什么反向缩小范围。

| 入口 | 必需阶段 | 条件阶段 |
| --- | --- | --- |
| 文本会话 | 提交或拒绝、输入保存、处理结果、答复保存 | 模型、工具、工单、已订阅页面显示 |
| 附件会话 | 文本会话及附件原件、版本、模型实际使用表示 | 附件解析与材料裁剪 |
| 语音会话 | 采集申请、资源取得、停止与释放、原始录音、转写、原消息关联 | 后续模型、工具、语音播放 |
| 后台工单 | 接单、尝试、授权、结果回执、交付、原对话持久接收及确认 | 恢复、取消、页面显示 |
| 手机转发 | 本端请求、认证对端、请求身份、发送与返回、重送和取消结果 | 远端模型及工具，须取得远端证据才可核验 |
| 草稿 | 保存或恢复来源、修订、长度和摘要、实际持久化结果 | 入口显式启用时记录必要正文 |
| 设备及插件 | 选择、申请、获得、实际就绪、停止与释放、绑定代次 | 权限变化、断连和恢复 |

每阶段使用 observed、not_applicable、not_observed、not_instrumented 或 missing。后三者必须进入缺口报告；不得宣布对应范围端到端完整。not_applicable 必须有来自入口条件的依据。

profile 名称为 text_chat、attachment_chat、voice_chat、background_task、phone_forward、draft、device、plugin、plugin_configuration、speech、system。模型请求、工具调用、工单受理、手机转发会按目录激活相应子链；不能事后通过一条 coverage 事件把已触发的环节改成不适用。系统独立操作也需要 trace.finished。尚未接入的语音、草稿、设备或插件入口不能套用 text_chat 来绕过要求。

会话类入口必须声明 modelExpected。正常回复或交付在 modelExpected=true 时不能缺少执行计划；实际出现的 model.request/response 也始终需要对应计划。准备异常可由 execution.model.aborted 完整记录，但不能同时宣称已请求或已响应。删除全部 model.* 或只删掉某次请求的记录，都不能令计划消失并使报告通过。

提交尝试使用 submissionAttemptId；真正接收输入后，另开 inputAttemptId 和独立 input span，submitted/persisted/rejected 必须使用同一 span。历史保存失败后重试成功不会被误判为重复终态，先前的 rejected 也不能遮住后来的 accepted 输入。只有一个新追踪完全没有 input.submitted/persisted、没有后续业务启动，且所有提交尝试均已 rejected/duplicate，才可免除未发生的输入持久化、处理、语音和 UI 回复阶段。duplicate 还须独立回读既有 voice 收据、messageId 和原签名。

图片入口在解析前用 text_chat 固定接收范围并保留 attachmentRequestRef；合法空数组仍是纯文本。实际 parsed.attachmentCount>0 会激活附件核验，原件引用必须与收到或成功持久化的附件相符。即使早期拒绝，原始请求与已经解析出的证据也仍逐一校验，不能因拒绝而丢掉已收到的材料。

voice_chat 可以用 `links[{relation:"voice_input",traceId,submissionId}]` 指向本机 device 追踪。提交入口沿用录音协调器最初生成的 submissionId，把宿主已知的采集 traceId 直接交给会话，首条 `trace.started` 就写入关联；普通文字消息和没有录音关联的提交不调用全库反查。显式调用 `findTraces` 仍按增量索引补齐并回查原始记录，跨进程新增、重启重建和缺失报告都不变。核验器递归核对同一设备、实际绑定的 submissionId、原始录音、转写与资源释放；外部设备、循环引用或另一次录音都不能冒充本轮语音。缺失原始录音或转写仍如实产生缺口。UI 要求逐条匹配持久化助手消息的 messageId 与内容摘要；仅记录用户输入已经显示不能满足最终回复显示。

UI 摘要与诊断证据摘要有不同范围。displayedContentDigest 对实际保存、将交给页面的原始源文本 UTF-8 字节计算；dataRef.sha256 对已经脱敏的事件 JSON 字节计算。原回复含注册凭据时，两者仍各自有效，不能从已替换为 `[redacted]` 的正文重新推导原显示摘要。页面回执必须匹配同消息、同原消息、同会话的 displayedContentDigest，且相应持久事件的独立业务事务回读通过，才可记 uiRendered。

目录用 conditionalData.uiSubscribed 声明这两个字段的条件必填规则。已提供的 hash 或 scope 不合法始终产生契约缺口；v2 缺少原显示摘要且声明要求 UI 时，报告 display_digest_missing，绝不回退到脱敏正文或直接相信前端发来的 hash。不要求 UI 的范围可核验其他阶段，但不能因此声称 uiRendered；显式历史 v1 仍是 legacy_unverified。

## 完整性状态机

```mermaid
stateDiagram-v2
    state "已建立追踪" as Created
    state "记录事件与证据" as Recording
    state "证据有缺口" as Incomplete
    state "完整核验报告" as Complete
    state "部分核验报告" as Partial
    [*] --> Created
    Created --> Recording: DL01 建立上下文并记录首事件
    Recording --> Recording: DL02 记录关联的阶段与结果
    Recording --> Incomplete: DL03 发现字段、关联、写入或证据缺口
    Incomplete --> Incomplete: DL04 继续记录并保留缺口
    Recording --> Complete: DL05 按固定覆盖范围核验通过
    Incomplete --> Partial: DL06 生成具体缺口报告
    Complete --> [*]
    Partial --> [*]
```

报告是截至某个事件边界的不可变核验结果。迟到证据追加后可生成新报告并引用旧报告；原报告和事实不改写。

DL05 必须核对字段契约、身份关联、所有已开始调用的明确收尾、递归证据摘要、业务引用与所声明的交付确认。失败、拒绝与已经确认停止的取消也可以完整；业务成功但缺输出或回执只能生成部分报告。文件可读、业务成功、对话保存、页面显示分别报告。

核验 API 为 `DiagnosticVerifier(log).verify(traceId, businessEvidence)`。业务回读回调收到 eventType、eventId、businessRefs、data 与 dataRef，由所属业务库独立读取事务回执或持久对象；返回 verified 与 evidence。没有独立回读的持久化事件列为 business_readback_unobserved，不能拿诊断事件自己的成功文字当证据。历史调用 verifyLegacy，结果始终明确 legacy_unverified。

回调同时收到完整 record envelope。所有者核对事务保存的稳定事实头，包括 trace/span、原消息、会话、delivery、target/recipient、links 与原发生时间；只核 payload SHA 不足以为改错目标的事件背书。dataRef 比较实际格式、摘要、长度、MIME 与名称，允许同一 pendingData 后补落盘时 complete 状态从不可读变为可读。

工单以全部 accepted/reused ticket 为集合逐项核验，不能取最后一条 done 掩盖另一个 queued 或 failed。taskOutcomes 分别标注 observed/referenced；顶层只有所有必需状态一致才给出单一状态，否则给出 mixed。原报告历史缺少执行诊断时明确 legacy_unverified，本次报告复用的独立回读仍可成立，但不能因此降低当前入口的 modelExpected。

通知范围优先采用入口的 notificationSource；缺少时只能从同原消息和会话、独立回读通过的唯一 subscription.bound 目标解析，不能从已经收到的那一条通知反推范围。所有面向本入口目标的 published delivery 都必须闭合，即使尚无 received；真正收到的镜像也建立自己的义务。其它目标的订阅不会自动要求送到本机。

每条交付必须有同 origin/conversation/target/recipient 的接收、保存和正确类型的确认，或者权威终止。owner acknowledged 与 mirror acknowledged 分开，镜像 seen 不能替代原接收端 ACK。superseded 必须指向同订阅、同目标和原消息的实际新 publication，后继仍独立核验且不得成环。cleared 必须核对实际清理截止点，并使 originAt 与 publication 或权威 subscription 的原时间相符；伪造更早 originAt 不能吞掉较新的通知。

mirror_replaced 使用独立的 notification.mirror.closed：只有真实新增本机 owner 订阅、同 ticket/origin/at 的新 owner delivery 已出现，才能闭合旧镜像；新 owner delivery 仍需完成，旧目标 owner ACK 不变。chat.awaiting_chief 或 tool.returned.awaitingNotification=true 也会激活交付要求，即使本端尚无远端 task.accepted。保存一句“已交办”不代表最终通知已交付。

报告含 rulesVersion、profile/profileVersion、throughEventId、eventCount、evidenceCount、complete、status、businessOutcome、conversationPersisted、notificationAcknowledged、uiRendered、checks 与 gaps。状态机记录来自本次读取有效事件、发现缺口和继续核对的实际观察，observationScope=persisted_prefix_verification；它证明持久化前缀的核验路径，不声称观察过所有运行时崩溃边。

## 失败、取消与崩溃

取消请求单独记录。只有实际执行结束或效果已经核对，才能记 cancelled；副作用不明记 effect_unknown。异常原因链保留，但取消不统一写为 failed。

业务提交与诊断追加之间使用事务内待投递事实或可重建回执引用。稳定 eventId 支持至少一次投递与去重；同身份不同内容报冲突。诊断补送不能重新执行业务。丢失的输出和模型分片不能从成功回执补造。秘密必须在进入待投递记录前脱敏。

重启先核对旧记录器是否已失效。发现坏尾行时保留旧段全部字节，报告偏移、长度和摘要，在本次启动 trace 记 recovery.observed，并以 observes 链接指向坏段所在 trace；旧 trace 不新增段。不得截断或接在坏行之后拼写。旧记录器中断不证明外部工具已停止，必须另查执行身份或业务回执。核对中断按「来源记录器 + 轨迹」读取它实际写过的事件：同一来源在该轨迹里只写过 recovery.observed、段完整可读时，后续重开不再把这份恢复观察当成新的中断；真实业务事件、坏段或观察事实变化仍再次报告，不能仅因整条轨迹已有恢复记录就跳过。

恢复结论的 eventId 由旧 trace、来源与观察内容决定。写入前先查旧 trace 本身（兼容旧版本写进去的记录）和所有 observes 它的启动 trace，已有同一结论就不再记；内容变化才记新结论。一个中断记录器全部核对完、且没有遇到暂时读不了的段后，记录器目录写 `<processInstanceId>.recovered` 标记，之后启动不再逐 trace 重扫它。启动 trace 本身只装观察，它的记录器中断不再产生恢复观察，避免每次重启都多出一条。

Windows 上写入方持有段文件的字节区锁时，同进程的后台恢复线程读同一段会得到“另一个程序已锁定文件的一部分”。这类读不到（segment_unavailable）按暂时情况处理：本次跳过，不记成坏段、不写 recovered 标记，下次启动再查，不再让整个历史恢复失败。

读取 `readTraceReport(traceId)`（桌面 `/diagnostics/trace`）除了该 trace 自身的 `events`，还带 `observedBy`（链接到它的启动 trace）、`observations`（这些 trace 中 observes 它的事件，按落盘时间排序）和 `observationIssues`。反向链接进派生引用索引，读取前与 `findTraces` 一样增量补齐。核验器把 observations 里的 recovery.observed 计为该 trace 的 recorder_interrupted 缺口，把其中的 conversation.rendered 计入页面确认；启动 trace 自己核验时不把这些观察算作自身缺口。旧版本已经写进原 trace 的恢复与重新显示记录原样可读，不迁移、不改写。

磁盘满、权限拒绝、写入失败与不支持的格式必须可见；不得删除旧记录腾空间。非关键诊断错误不应把输入或录音卡死，也不得绕过业务必须持久化的意图与回执。

## 插件配置历史收据

配置所有者把历史保存事实与当前设置分开。文件配置在 `plugin-configuration-receipts/v1/<store>/<operation>` 保存不可变 intent、按摘要命名的 readback receipt 和独立的诊断投递记录。收据只含操作、前后原始配置摘要、回读时间和观察方式；完整正文在脱敏后的诊断证据中按引用保存。对旧操作的核验读取该历史收据，不拿后续的当前设置与它硬比较。

写入顺序是持久 intent → 原子替换配置 → 实际读回相同字节 → 持久收据 → 持久诊断投递内容 → 发布事件。每次新配置写入前，先在配置写锁内核对遗留 intent。恢复时当前摘要仍等于目标值，才记录“恢复时确认目标版本”；不会补造原始提交时间。目标值未观察到则追加 `effect_unknown` 结果并保留原件，不重跑操作，后来配置恰巧变回目标值也不能把旧操作追认为已提交。

个人库中的提供方选择复用 SQLite 事务：设置、不可变本机收据、诊断 outbox 一起提交。事务回滚不会留下“已保存”的收据；提交后未投递的事件用原 eventId 补送。投递之后只移除 outbox 待办，历史收据和旧日志继续保留。文件和数据库两种入口都要求业务 owner 回调核对 operationId、收据摘要以及对应诊断 eventId/dataRef，日志 payload 不能替代这个回读。

配置 intent 或保存本身失败时维持原有异常语义；配置已写入而收据或日志失败时保留 pending 并明确告警，不回滚已经提交的设置。版本不支持、收据损坏、独立回读失败都会阻止完整性通过。

## 跨设备

手机模型请求的防重放由桌面本机 `phone-model-requests/v1` 执行登记负责，独立于诊断日志。请求必须在启动上游前以独占创建方式持久化认证授权代次、请求 ID 和规范化请求摘要；执行结束后追加单独回执。原 claim 和回执不删除、不覆盖。重启发现 claim 而无回执表示本次效果尚未核实，不能自动重新执行；有回执也不能把同一请求身份当作新的尝试。诊断只观察这些事实。

```mermaid
stateDiagram-v2
    state "未登记请求" as NewRequest
    state "请求已持久登记" as ClaimedRequest
    state "本地执行已结束并有回执" as ReturnedRequest
    state "旧请求拒绝重放" as ReplayRejected
    [*] --> NewRequest
    NewRequest --> ClaimedRequest: PX01 独占写入执行身份后开始
    ClaimedRequest --> ReturnedRequest: PX02 本地执行退出后追加回执
    ClaimedRequest --> ReplayRejected: PX03 重启后缺回执拒绝同身份重放
    ReturnedRequest --> ReplayRejected: PX04 已有回执拒绝同身份重放
    ReplayRejected --> [*]
```

PX02 的失败或取消仍保存真实结果；收到取消请求本身不满足 PX02。若登记写入失败，上游不得开始；若回执写入失败，原登记保留且诊断报告缺口。已在本进程运行的相同请求及摘要只返回同一执行，不重新登记。摘要不同、认证来源或授权代次不符则拒绝。

以认证来源、配对代次、稳定传输请求 ID 与请求摘要建立 links。断线重送关联同一执行，新的模型尝试则使用新 span。迟到响应须核对原代次。发送 close 只证明请求取消，远端实际停止另有事件。

单端报告明确远端未观察范围；只有拿到双方证据后才可核验跨端链路。不默认同步日志正文，不根据两端墙钟推导精确网络或模型内部耗时。

### 已认证联合证据

联合输入是显式导入的 JSON 证据，link 使用 relation=remote_observation，并用 evidence 引用本机保存的整个导入包。只支持下列版本和 scope；普通 JSON、无关文件或自声明 complete 的对象都不能使远端阶段通过。

```json
{
  "kind": "diagnostic.remote.bundle",
  "version": 1,
  "correlation": {
    "transportRequestId": "原请求身份",
    "requestDigest": "原请求摘要",
    "peerHash": "双方共同配对身份摘要",
    "pairingGeneration": "配对代次身份",
    "direction": "request_receiver"
  },
  "remoteTrace": {
    "schemaVersion": 2,
    "scope": "paired_model_transport",
    "traceId": "远端追踪身份",
    "deviceId": "远端日志存储身份",
    "events": []
  },
  "evidence": [{"sha256": "证据摘要", "bytes": 0, "base64": "证据字节"}],
  "businessReceipts": [{"transportRequestId": "原请求身份", "evidence": {}}],
  "bindingReceipt": {"receiptId": "可信导入或配对回执身份"}
}
```

direction 只能为 request_sender 或 request_receiver，并且必须与本端实际方向相反。requestId、requestDigest、peerHash、pairingGeneration 全部匹配；两端日志 deviceId 必须不同。authenticatedSource 是方向相关的认证来源，不要求手机看到的电脑身份字符串与电脑看到的手机身份字符串相同，但同一侧、同一请求不能换来源。

核验器验证所有事件的契约版本、recordDigest、本地顺序和数据引用，递归核对每个证据与分段，检查远端请求与唯一终态、输出范围、wire 帧及关闭计数。异步 worker 的 finished 还需要本地执行结束、持久 receipt 和独立业务回执文件字节一致。接收方需保留实际上游传输观察；发送方需保留实际请求、响应或失败及关闭。包内不能用 complete=true 或额外的判定字段替代这些检查。

可信所有者的回读 hook 收到 eventType=diagnostic.remote.binding，以及本机/远端 deviceId、远端 traceId、请求四项关联、direction 和整个导入包的 bundleDigest。它必须从独立的认证导入/配对收据读取完全相同的 mapping，返回 verified、binding 与实际 evidence。只回传调用者提供的 mapping 不算验证。整个包的确切字节因此绑定来源；即使绑定通过，缺事件、缺原件或协议不闭合仍不通过。

所有者还必须返回 recordingProof：recordingComplete 来自真实远端 readTraceReport，sourceCutoff 包含 traceId、最后 eventId、eventCount 和 eventsDigest；healthSnapshot 来自实际诊断健康读取，healthDigest 验证该快照；proof 再绑定同一 bundleDigest。必须已初始化、当前 trace 没有 incomplete 记录且源前缀逐项一致。只有包自己说 healthy/complete 不算证明；已知 recording_gap 即使所有必需调用事件都可读，也不能经导入变成完整。

当前组件接受上述已认证的联合输入；默认生产单端查询没有可信导入和对端 device 映射收据时仍返回 partial。没有新增远程读取、自动日志同步或 relay 权限。scope=paired_model_transport 只证明这次跨端模型传输的必要观察，不宣称读取了对端其他会话、设备或提供方内部状态。

## 浏览器草稿提交

草稿采用显式 v2 容器 `reduction.chatComposer.v2`。一次原子 localStorage.setItem 同时保存当前业务 payload 和 pending 诊断元数据；pending 不保存历史草稿正文。同步 SHA-256 对固定顺序的 `JSON.stringify(payload)` 的 UTF-8 字节计算，digestScope=business_payload，避免摘要包含自身。length 为该字符串的 UTF-16 长度；文本原件仍只有当前业务 payload 一份。

元数据包含稳定 eventId、draftId、revision、原 pageInstanceId、atUtc、摘要和动作。重载后原事实不变，仅另带当前 observerPageInstanceId 证明本次投递页面。宿主在自己的事务持久化回执和有序诊断待投递事件后才返回 true。客户端仅在下一次业务保存时过滤已确认项，异步确认本身不重写正文，避免覆盖另一窗口更新。残留确认项可按原身份幂等重送。

旧结构化 v1 与纯文本草稿只在没有 v2 时显式读取，启动不迁移、不覆盖旧原件。空 v2 也保留，避免旧草稿重新出现。未知 v2 版本或存储写入失败保留原存储，不能用空稿替换。正文继续输入与诊断投递分开，宿主拒收不撤销已经成功的业务保存。

```mermaid
stateDiagram-v2
    state "等待草稿操作" as Ready
    state "草稿和待投递元数据已持久化" as Pending
    state "宿主已持久确认" as Acknowledged
    [*] --> Ready
    Ready --> Pending: DR01 同次原子写入草稿与待投递元数据
    Ready --> Ready: DR02 存储失败保留旧草稿
    Pending --> Pending: DR03 确认失败或崩溃后按原身份重送
    Pending --> Acknowledged: DR04 收到宿主持久化确认
    Acknowledged --> Pending: DR05 下一次保存只清理已确认元数据
    Pending --> Pending: DR06 尚未确认时继续保存并保留待投递
```

## 页面显示确认

用户刚打开带历史的对话就放大窗口时，页面仍要立即跟着重排，不能逐条等待历史消息的显示确认。页面先登记当前可见页面，再把每条真实显示的消息放进确认队列；同一时间只发一条确认，等到宿主的异步结果才记为成功。主机在后台按顺序保存确认并刷盘，页面继续处理缩放和输入。确认失败的消息留在待确认状态，下一次渲染、重新可见或宿主通知时再试；页面隐藏、注销或消息换了版本后，在途请求的迟到结果不能再标记新状态。

```mermaid
stateDiagram-v2
    state "未登记当前页面" as Unregistered
    state "可见页面已登记，等待确认" as Registered
    state "异步确认在途" as Sending
    state "该页面与消息版本已确认" as Acknowledged
    state "在途确认已失效" as Stale
    [*] --> Unregistered
    Unregistered --> Registered: RA01 登记可见页面，先于确认
    Registered --> Sending: RA02 可见消息摘要与身份匹配，异步发出确认
    Sending --> Acknowledged: RA03 异步回执为真，按页面与消息版本记确认
    Sending --> Registered: RA04 回执失败或拒绝，保留待确认供重试
    Sending --> Stale: RA05 在途页面隐藏、注销或消息修订变化
    Stale --> Stale: RA06 失效请求的迟到结果被忽略
    Stale --> Registered: RA07 重新可见并登记同一待确认消息
    Registered --> Unregistered: RA08 页面隐藏或注销
    Acknowledged --> Acknowledged: RA09 同一页面与消息版本再次渲染不重复确认
    Acknowledged --> Unregistered: RA10 页面隐藏或注销
```

确认键由页面实例、会话、来源消息、消息身份和内容摘要组成；浏览器等待异步桥接结果，桌面通道走 fetch，手机端同步返回的布尔结果也按同一等待路径处理。宿主按页面、消息身份和内容摘要给 `conversation.rendered` 固定事件身份，重送只返回已落盘结果，不重复记事件，也不删除刷盘或历史。本进程还没往原 trace 写过事实时（重启后重新显示旧消息），确认写进启动 trace 并 observes 原 trace。页面确认不等于用户已读，它只证明可见页面提交了这一消息版本的真实 DOM。

## 实际页面与播放观察

持久化消息带只读 diagnostic 身份，Web 解码器校验会话、原消息和 SHA-256。页面将消息插入真实 DOM 后，在动画帧中核对仍连接、仍显示同一内容，再计算摘要并按[页面显示确认](#页面显示确认)确认；临时流式气泡、已经移除的节点、隐藏面板和错误摘要不确认。pageInstanceId 与可见订阅单独记录，页面重开不会冒充旧页面。

uiRendered 证明指定可见页面已经提交对应消息的 DOM 和内容版本；它不证明消息位于用户当前视口，也不证明用户已经阅读或认可。

桌面浏览器的旧 `/audio-done` 计时回调继续负责已有业务行为，诊断旁路只接受实际 AudioBufferSource.onended。audioEnd 后全部音频源实际结束，才报告 completed；stop 请求也要等所有源结束，空队列则明确 empty_audio_queue。记录 playbackGeneration 与 session，宿主重启后同一数值 session 不能接受旧代次回执。网络重送只重送同一观察，不重新播放。

speech 的最终结果还需对应实际 playback.observed 和 worker.ended。生成失败可以伴随已确认 stopped 或 completed 的真实播放状态，不能把该事实改写为另一种失败回调；tts.failed 或异常类型单独解释生成错误。

## 验收与证据

实施后必须从真实入口及存储读取验证：正常两轮会话、工具失败恢复、拒绝、取消尚未停止、提交后追加前崩溃、追加后确认前崩溃、重复投递及冲突、坏尾行续段、缺失嵌套附件、摘要损坏、大输出、低空间和写入失败、跨设备断连重送、迟到与换代、实际页面确认。

状态机测试使用通用套件核验 DL01–DL06，并保留删除必需事件、错消息身份、缺附件和改摘要的负对照。历史 v1 测试夹具在新版本启动、查询和恢复前后逐文件比对字节与摘要。

模块测试、应用回归、桌面账本与进程契约、Android 编译、隔离真实对话以及文档构建和渲染均需记录实际结果。未接入入口和未完成验收必须列明，不能用单一路径通过代替全覆盖。

测试入口：

```sh
bash gradlew :logging:diagnostics:test :dev:checks:integration:application:test
bash gradlew :platform:windows:runLedgerStorageContract :platform:android:compileDebugKotlin
node dev/checks/logging/diagnostics/diagnostics.mjs --reports <完整与部分核验报告.json>
node dev/checks/logging/diagnostics/diagnostics.mjs --phone-claims <桌面执行登记回执.json>
node dev/checks/plugin/standard/ui/chat-diagnostics-contract.mjs <隔离回执目录>
node dev/checks/plugin/standard/ui/chat-composer-contract.mjs <隔离回执目录>
node dev/build/activity-view/check.mjs
node dev/checks/platform/windows/conversation-diagnostics.cjs
node dev/checks/platform/windows/conversation-diagnostics.cjs --real
npm --prefix dev/docs-site test
```

[组件核验测试](../../../logging/diagnostics/test/DiagnosticVerifierTest.kt)从真实日志存储读取完整与部分报告，覆盖失败模型、缺终态、重复终态、缺附件、取消未停止、错误消息归属、假确认、授权范围混淆与未接入入口；再调用[状态机适配器](../../../dev/checks/logging/diagnostics/diagnostics.mjs)核对 DL01–DL06 并拒绝伪造的完整封存。手机执行登记契约产生 PX01–PX04 的实际回执后，用同一适配器的 phone-claims 模式核对。

2026-11-28 的候选 candidate-07 已完成 `:verifyRelease :desktop:installDist`，退出码为 0。隔离目录 `D:/Reduction-review/diagnostics-component-20261128/candidate-07/test-summary.json` 汇总 JVM 与 Android 测试 762 项，0 失败、3 跳过；其中诊断组件 64 项、应用 441 项（1 跳过）、Android release 138 项（2 跳过）。总数包含当时工作树的 CARD 资源地址回归，不代表这些用例均由本次日志重构新增。构建日志 `full-regression-20261128T133238-283065.log` 的 SHA-256 为 `3578154a5e4698c193045d18c8152c662266fa8a43d3250abaac36f86b1cc0f2`。该结果证明对应构建和自动测试门禁通过。candidate-06 的报告、日志和原件继续保留；此前 v1 的真实对话结果不追认为 v2 全入口验收。

同一候选的合成两轮验收已经通过。两条追踪分别保存 140/34 条事件与 8/2 次模型请求；预期的 not_found 工具错误保留在原始结果、返回结果与模型接收三个边界，随后成功创建、回读测试卡并完成原会话交付和确认。两份 text_chat 报告均为 complete 且 gaps 为空。重启回读及 160 份原文件摘要核对通过，删除确认和篡改证据的负对照被实际核验器拒绝，DL01–DL06 均有实际报告。证据为隔离目录中的 `synthetic-candidate07-20261128T133955-290374.json`，SHA-256 为 `e3012e95fac83653edc6779eda14602a630b9223e3e6097e5907c06bf3958339`。

真实 GPT-Dot 两轮验收也已通过。两条追踪分别保存 124/33 条事件与 7/2 次模型请求；实际创建、回读隔离测试卡，原会话交付与确认完成，两份 text_chat 报告均为 complete 且 gaps 为空。重启后核验结果一致，152 份原文件摘要保持不变，删除确认和篡改摘要/证据的负对照均被拒绝。证据为同一隔离目录中的 `real-candidate07-20261128T134044-290855.json`，SHA-256 为 `edbee6e06839a92fa7ee0595ec7c03dc784b7d17a15e3bb7ba5020f7c5ce4c1b`。合成与真实运行使用 candidate-07 同一组 28 份 JAR，各文件摘要逐项一致，构建身份为 `2a15732a4709e6803160a97d12ffd09f15d8915ef3c1b635848ef1bc6c3031bc`。这两套结果证明已声明的无界面两轮文本范围；页面、语音和跨设备范围仍需各自的入口证据。

真实验收目录 `real-candidate07-20261128T134044-290855/` 中的 `complete-conversation-log-v2.json` 汇集两轮事件、已脱敏证据、会话历史、核验报告与完整性清单，共 2,778,479 字节，SHA-256 为 `70a0e959a547920a84fd729868e46686b8c9b32480aba6662d28cfde5eda2695`。导出明确声明 completeForDeclaredScope=true、allEntryPointsCovered=false；负对照的 partial 报告单独标明来自损坏副本，不混为成功对话本身的缺口。

Windows 路径回归使用实际 Java 17 写入新段并重启续写，再由 PowerShell 5.1 读取、复制和核对 SHA-256；两段路径均为 243 字符，原段字节不变。证据为隔离目录中的 `windows-path-regression-longname.json` 与 `windows-path-legacy-readback/readback.json`。组件回归另外覆盖早期长文件名与新段混读、坏尾续段、旧记录器中断恢复及并发排他创建。此前 280 字符路径导致清理失败的现场仍完整保存在 `windows-path-failure-22d080/case.json` 对应目录：即使当时 Package 与 Interactive 两套检查通过，overallReleasePassed 仍为 false，不改写为成功。

文档以同一冻结源码运行双语构建、链接和章节校验，以及 1440/390 宽度的浏览器验收。candidate-07 文档回执保存在 `D:/Reduction-review/diagnostics-component-20261128/docs-candidate-07/`，包括语言切换、CARD 与诊断状态图的渲染、字号和横向滚动观察；此前 docs-final、docs-release-final 等回执保留。最终 Windows 包与内测发布流程仍需独立完成，验收及封存本身不表示已发布内测版或切换日常版本。

隔离对话脚本要求全新空资料目录。`REDUCTION_TEST_LIBRARY` 指向同一封存候选的 lib，`REDUCTION_TEST_PROFILE` 指定保留的测试资料目录；`--real` 模式向官方 DeepSeek 发送合成任务，使用 `deepseek-flash`。用 `REDUCTION_TEST_DEEPSEEK_AUTH_FILE` 显式指定已授权的 OpenCode 认证文件，或在验收进程提供 `DEEPSEEK_API_KEY`；隔离应用仅持有本次运行的本地令牌。默认模式运行合成失败恢复对照。脚本记录实际 JAR 摘要，并保存两轮完整报告、重启回读和损坏副本负对照。DL03/DL04/DL06 来自对新建损坏副本的实际核验，不代表每种运行时崩溃都在真实设备上复现；原证据逐文件校验保持不变。

前端现有验证已加入同步摘要与 Node crypto 独立比对、原子草稿/outbox 保存、宿主拒收后的实际渲染进程崩溃恢复、原 eventId 重送、确认后元数据压缩及不覆盖其他窗口正文。DR01–DR06 从实际 localStorage 和桥接观察核对。播放 VM 对照明确证明时长定时器到期、仅发 stop 请求、旧宿主代次、仅收到一部分 onended 都不能宣称完成；这些对照不代替声卡硬件验收。

[远端联合证据测试](../../../logging/diagnostics/test/DiagnosticRemoteEvidenceTest.kt)从两个独立 DiagnosticLog 和单独的权威绑定收据构造输入，覆盖匹配正例以及错请求、错摘要、错 peer/代次/方向、自声明完整、无关 JSON、缺原件、缺 wire 关闭和伪事件摘要。该组件测试不宣称已经在真实手机上执行了跨设备联合导入。

远端健康负对照另在实际存储制造一次追加前证据缺失，使原 readTraceReport 出现 recording_gap；此前必需事件字节保持不变，联合核验仍须拒绝通过。这样缺口不会因为换了导入路径而被消除。

UI 摘要回归另验证：注册凭据在诊断正文中消失、真实原显示摘要与业务回执仍使显示核验通过；即使前端回执与错误的 original hash 一致，独立业务回读仍拒绝；缺字段不能在要求 UI 的范围中通过。原文保留在业务存储，诊断报告只保留必要摘要和已脱敏证据。

### 当前观察与验收边界

| 范围 | 当前结论与限制 |
| --- | --- |
| 文本、附件、模型、工具、工单与交付 | 已接入组件和独立业务回读；具体候选的端到端结论以隔离两轮报告为准，不能从编译通过推导 |
| 草稿与页面 | 有原子提交、真实渲染进程崩溃及页面回执测试；页面确认不等于用户已读 |
| 语音采集与播放 | 已接入实际资源和播放观察；控制器、模拟播放源与编译结果不能代替真机、USB 或耳机组合的硬件验收，缺少真实停止观察仍为 partial |
| 跨设备 | 组件从两个独立存储和权威绑定夹具验证联合证据；真实配对设备的联合导入尚未验收。默认本机查询没有可信导入回执时保持 partial，不自动同步日志或扩大 relay 权限 |
| 本地任务退出 | local_task_owner 返回有明确证据；操作系统子进程树或远端停止由各自取消观察证明，不能从本地返回反推 |
| 提供方内部与人的行为 | 隐藏推理不采集；内部排队时间、未暴露版本和用户阅读未观察，不属于本地完整报告可证明的事实 |

各入口先固定覆盖范围，再报告完整或缺口。已接入、自动用例通过、真实设备验收和发布是不同结果；本节不声明已部署或切换日常运行版本。
