# 容易回退的工程行为

模块职责、命名和旧实现删除条件见 [架构规范](architecture.md)。下文记录当前生产行为和回归入口。

## 验证入口

Android 和 JVM 使用根 Gradle 任务 `:verifyRelease`，运行 Android release 单测、lint、桌面 `check` 及共享模块测试。桌面账本、进程和恢复场景属于 `:platform:windows:runLedgerStorageContract`，由 `:platform:windows:check` 调用。Windows 还必须对同一封存 ZIP 运行 `dev/checks/platform/windows/windows-contracts.ps1 -Package <包> -EvidenceDir <隔离目录> -Suite All`。CI 的 Package 和 Interactive 两份结果只有候选摘要一致、全部必需检查通过才能合并，缺 Explorer 不能记为通过。已经封存的候选包按原摘要继续恢复。

本地运行 `bash gradlew :verifyRelease`。该入口包含 `:plugin:standard:cards:format:modelCheck`，统一运行组件能力和正式工具契约、浏览器编辑及复制、公开 ZIP 生命周期，不再只检查 JVM 核心。浏览器检查依赖 JDK 17、Node 22+、Python 3 和 Chrome／Edge；任务自动按锁文件准备浏览器测试依赖。发布脚本本身的并发、失败及恢复测试在 Linux 或 WSL 运行 `python3 -m unittest discover -s dev/release -p 'test_*.py'`，使用临时状态目录和替身更新通道。

Windows 候选包的运行时与验收编译器分别配置：`REDUCTION_WINDOWS_JAVA_RUNTIME` 指定封包用的 Java 17 JRE 或 JDK；`REDUCTION_WINDOWS_JAVA_HOME` 指定含 `bin/javac.exe` 的 Windows JDK 17。WSL 发布入口将后者转为原生路径并通过 `-JavaHome` 传到候选和 CARD 验收脚本。候选脚本在封包前验证编译器存在且报告 `javac 17`；没有显式配置时，先使用有效的 Windows `JAVA_HOME`，再尝试本身含编译器的打包运行时。缺少编译器直接失败，不跳过 CARD gate，也不把开发 JDK 换入原定 JRE 包。[候选工具链回归](../../../dev/release/test_windows_candidate.py)

公开导出通过绑定原卡库的提交接口，把最后复核和文件公开放在同一事务内。Android 仪器用例 `card-export-commit` 在真实 MediaStore pending 行上验证撤权、改稿和并发提交；默认 CARD 导出验收也包含它。[提交规则](../../../plugin/standard/cards/format/export-commit.md)

## 本机诊断与历史保留

诊断核心位于独立的 [shared/diagnostics](../../../logging/diagnostics/README.md)。[统一规范](../logging/diagnostics/README.md)规定事件目录、必填字段、入口覆盖及 DL01–DL06、PX01–PX04、DR01–DR06 状态机；[维护说明](../logging/diagnostics/maintenance.md)记录存储与读取入口。业务事务保存稳定诊断待投递身份，查询依赖业务所有者独立回读。失败任务可以拥有完整记录；业务成功、通知已确认或文件可读都不能单独证明整条追踪完整。

v2 追加段、证据和报告完整保留，v1 原件显式只读。坏尾行保留原字节并在新段继续；同事件身份冲突、缺附件、错摘要、未停止的取消和缺少已发布通知的确认都必须产生具体缺口。低空间仅告警，不自动清理或迁移。

根任务 `:verifyRelease` 包含 `:logging:diagnostics:test` 及所属应用、Android 和桌面接入回归。桌面账本入口覆盖事务补送、回执投影、归属核对、取消与通知全集；这些测试读取真实持久化结果，不从诊断的成功文字反推业务提交。[组件测试](../../../logging/diagnostics/test/DiagnosticVerifierTest.kt) · 业务投影回归](../../dev/checks/integration/desktop-windows/test/integration/workflow/ChiefDiagnosticProjectionContract.kt)

工单报告更新可能同时提交状态事实与新版本通知。若在批次首条写入后、待投递确认前退出，重启既要保留已发布事件，也要补送尚未发布的事件；恢复后的身份集合必须恰好等于退出前已发布与持久待投递集合的并集，每个身份一次，事实内容与业务引用不变。批次末条写入后退出才要求恢复时总数不增加。通知被新版本替代也不删除旧版本已经提交的诊断事实。对应既有 DL02/DL03 的诊断记录正确性测试](../../dev/checks/integration/desktop-windows/test/integration/workflow/RecordTest.kt)覆盖首条、末条、待投递通知被替代及再次重启，逐项读回日志与清空后的待投递账本。

浏览器运行 `node dev/checks/plugin/standard/ui/chat-diagnostics-contract.mjs <隔离回执目录>`，核对草稿原子提交、真实渲染进程崩溃恢复和页面确认。封存桌面分发后运行 `node dev/checks/platform/windows/conversation-diagnostics.cjs`；真实模型加 `--real`。两种运行分别使用全新空资料目录，通过 `REDUCTION_TEST_LIBRARY` 绑定同一候选；脚本保留包摘要、两轮报告、重启与损坏副本负对照。已有业务资料不作为测试写入目标，原始日志前后摘要必须相同。实际覆盖范围和未完成的真机验收写进证据，不能用单条文本链代表所有设备入口。

## 产品发布渠道

CI 验证和内测构建从同一个工作树生成同一份 `source.tar`。两者共用文件清单、排除规则、原始文件字节和归档权限。已跟踪与未跟踪的文件都要经过这条规则，固定语音模型的已物化输入也按原路径封存。桌面 JAR 的编译清单只用于核对名称和 SHA-256；清单提及已排除、缺失或已变化的文件时，封存失败。[共同归档实现](../../../dev/release/source_archive.py) · [CI 与内测归档对照](../../../dev/release/test_source_archive.py)

Reduction 的发布分为内部迭代版、内测版和正式版。内部迭代版供开发验证，内测版供测试者体验和反馈，正式版面向一般使用者。

发布页按指定版本标明渠道。Android 1.0.115（构建号 145）是历史内测版。

开发内部版由发布机监测源码变化，双端验收通过后才更新用户私有目录里的 `internal/latest.json`。内测版和正式版分别由当前 Windows 桌面用户批准。公开 `manifest.json` 使用已安装 Android 版本支持的字段。双端发布先上传两端安装包和版本化的 `release-<version>.json`，验证后再原子切换清单。通过清单中的版本可找到同版 Windows 发布信息，其中的清单 SHA-256 将两份信息关联。渠道、原清单摘要、版本、固定源码及所有封存摘要绑定到同一次批准。

现有正式渠道只服务 Android 时，`channels.sh prepare stable 版本 --android-only` 可单独封存手机更新。`promote` 使用同样参数，由桌面用户确认手机包，校验原清单并回读 APK 和补丁。已有 Windows 发布信息的渠道继续走双端流程。旧格式封存件仅在清单已上线且对应批准记录存在时才可继续回读。兼容格式封存件回读中断后复用同一份封存件。重启后仍需写入渠道时会再次请求桌面确认。[发布契约测试](../../../dev/release/test_channel_promotion.py)

## 发布事务的所有者

切换清单前，从读者使用的公网 HTTPS 路径完整读取 Android APK 和补丁，核对封存文件的长度与 SHA-256。双端发布还读取 Windows 元数据并校验摘要。重新签发公网验收回执时，重新读取发布文件。内部定时器先由 systemd 检查可信分支，再从工作树调用当前发布入口；发布工具移动目录后，重新运行 `dev/release/install-internal-trigger.ps1` 更新用户服务。[手机更新流程](../platform/android/update.md) · [切换回归](../../../dev/release/test_channel_promotion.py) · [定时器迁移回归](../../../dev/release/test_install_internal_timer.py)

Windows 内测包默认使用独立的安装目录和个人库。从 1.0.129 原位升级到同渠道的新版本时，先检查工作区账本。旧格式的 `workspace-chiefs/tickets.sqlite3` 需要单独离线转换，转换工具读原库、写新文件。含旧 Staff 副作用证据且无法自动判定的账本需要人工核验。安装器停机后给现有 schema 3 个人库建立检查点，再把旧设置的设备部分加密写入个人库。已经同步的个人偏好沿用库内版本。激活失败时，安装器恢复原库、原启动器和原快捷方式，并按升级前的运行状态启动旧程序。原始设置文件保留供旧版本读取。[账本转换工具](../../../dev/maintenance/convert-chief-ledger.py) · [设置升级验收](../../../dev/checks/platform/windows/windows-settings-upgrade.ps1)

两个发布者共用状态目录，或共用同一份 dist 时，只有一个能进入构建及上传。锁按状态目录、产物目录的顺序取得。未完成的发布在 `dist/.android-release/owner.json` 保留原状态目录和事务身份；上传中断后由原状态目录继续，新的封存件按事务分目录。普通 `dev/build/build-android.sh` 也持有产物锁，已有同名 APK 只接受相同内容。恢复者必须同时匹配创建事务的项目目录和更新通道；即使线上已经切换版本，也先核对归属和已封存的清单摘要。完成回读和本地核验后才删除事务。回归用例在 [发布契约](../../../dev/release/test_publish_contract.py)。

## 两端模块与插件

工作区工单把原题中明确要求的文件、ZIP 成员和工作簿条件保存在 `deliveryContract`。主管在计划中用 `requirementId` 指定负责的文件槽；漏项会退回主管补计划一次。Staff 只能提交产物。宿主按当前授权读回实际文件或冻结成果卡中的下载内容，harness 核验当前字节并给出具体缺项。可修复的缺项自动交回同一节点补交一次；权限不足或实际交付仍不完整时进入 Chief 核对与既有暂停控制。恢复沿用原要求，交付前重新核验。原题明确允许标记为未知的外部事实，要在研究结果中如实列明；文件校验只证明它实际检查过的条件。原始交付条件](../../plugin/harness/legacy/node/src/engine/OriginalDeliveryContract.kt) · [工单回归](../../../dev/checks/platform/windows/workspace-delivery-contract.cjs)

- Android 和桌面的生产构建依赖 `:app:assembly` 和各自使用的 `plugin/standard` 模块。`app/assembly` 集中兼容会话、模型路由与工具调用装配；卡片、待办、语音和设置用例分别留在所属标准插件，个人库与底层存储由 `:data` 提供。`dev/checks/integration/application` 是仅用于跨模块回归的测试工程。网页资源按能力归属保存，由 `assembleWebAssets` 按清单装配为 `build/generated/webAssets`，两端从这个固定 URL 布局打包界面；Android 的受管资源暂存和 Windows 的资源接入分别进入宿主构建。旧版桌面工单和待答领域规则位于 `:plugin:harness:legacy:host`。
- 模型目录来自 `dev/release/config/model-plugins.json`。角色选择、配置校验、流式路由和 Web 设置从同一份定义读取。新工单由 `ChiefOffice` 创建节点尝试，内置模型与选装 Harness 共用工具审计和交付核验。旧执行器只核对已有执行的状态、结果和停止回执，后续工作交办到 Chief 工单。模型和受限 CARD 命令走同一节点的工具目录，重复工具名称在注册时拒绝。
- 眼动设备的选择与工具启停使用独立声明。设备切换须关闭原会话再开始采集。公开卡片导出和文章预览使用同一个公开投影实现，导出落盘前复核共享权限及隐私配置。桌面待办由宿主明确报告本机提醒能力。
- 工单库在同一事务内写入答复收据、待发送内容、工作区绑定和发起设备的授权代次。会话持久接收后清除待发送内容。重启可用原请求身份继续；提交模型请求和工具调用前复核授权，进入工具前以数据库事务消耗重试标记。两次恢复竞争同一条答复时，只有一次能执行工具。
- 同步改名的旧路径从提交前镜像绑定，旧路径被同批新卡占用时仍解析到原卡。
- 回答主管提问时，「引用卡片」将所选卡的标题和稳定 ID 插入当前光标位置，由用户提交答复。聊天记录和验收意见按 ID 打开卡片，改名后仍指向同一张。选卡只读取目录。[答复引用回归](../../../dev/checks/platform/windows/question-card-answer.cjs)
- 主管按用户要收到的成果填写交付类型。核对卡片历史或回执后交调查报告用 `text`。要求交付可打开的卡片、移动、删除或恢复卡片时，须声明对应卡片交付并核对工作区权限。规划时找不到指定删除回执须保留 `trash_not_found`，授权拒绝使用 `permission`。卡片动作契约](../../dev/checks/integration/desktop-windows/test/integration/cards/ManagedCardOperationContract.kt)
- 工具调用与材料读取不设累计次数上限，翻页不会创建或重置隐藏预算。每批工具的协议大小、执行前授权和实际回执检查保持。重复失败仍交还模型，不由固定次数触发停止；节点产出由 Chief 按现有计划、交付核验和汇报路径决定继续、调整或结束。用户停止和撤权及时中止，实际传输与协议失败保留原原因。[继续与结束状态](../plugin/harness/harness-loop-contract.md#chief-控制继续与结束) · 节点尝试](../../plugin/harness/legacy/node/src/engine/WorkspaceNodeAttempt.kt) · [跨页回归](../../../dev/checks/platform/windows/workspace-paged-continuation.cjs)
- 工作区节点模型的材料分页请求须单独返回，并通过宿主已有的引用和偏移边界检查。正文混入未引用的分页对象时，每个节点最多澄清一次，澄清请求不开放工具。明确要求分页后才能读，仍不明或缺少证据时保留交付缺口。代码示例和引用按原文保留。Harness 的工具结果不能冒充模型提出新的分页请求。节点分页契约](../../dev/checks/integration/desktop-windows/test/integration/workflow/ChiefResponseContract.kt)
- 新增或卸载模型提供方时，个人库中的角色选择、模型配置和加密凭据可原样保存。设置页显示缺席的提供方。配对手机从桌面获取当前助手工具声明，调用时由桌面按原授权代次复核。手机助手的确认问题按原授权排队，重新连接后送入同一收件箱。
- 工单验收和退回在票据库的同一事务里保存决定、问题收据及必要的后续工单。主动打断同时撤销当前和排队答复的持久重试标记。审核回归](../../dev/checks/integration/desktop-windows/test/integration/workflow/ReviewSuccessorContract.kt) · [打断与恢复](../../../dev/checks/integration/application/test/kotlin/feature/chat/ui/ConversationHistoryTest.kt)
- 普通卡片编辑、附件导入和公开导出在提交点复核工作区、执行尝试、稳定卡片 ID 和目的地。同一动作从卡名和 ID 重试须命中同一条预留记录。工作区提交回归](../../dev/checks/integration/desktop-windows/test/integration/cards/WorkspaceCardCommitContract.kt)
- 扩展包的声明可随个人库传送。安装、启用和实际运行权限由各设备决定。[扩展包接口](../runtime/loading/capability-packages.md)

## 录音进程的所有者

Windows 后端通过子进程的标准输入管道维持录音助手的生命周期。管道关闭后，助手应自行退出，即使设备读取被阻塞，或父进程来不及发送取消。录音开始、取消、松开发送是不同的操作；验证取消时只检查状态和进程退出，保留用户对发送的控制。无声卡环境通过 [阻塞录音用例](../../../dev/checks/integration/desktop-windows/test/capture/RecordingOwnerContract.kt) 验证断开管道后的退出行为。

Windows 面板与桌宠共用本机输入选择。显式选择已断开的设备时，下一次采集明确报错。选择系统默认或重新连接后可再次开始。[输入选择与验收](../platform/windows/microphone.md)

## 一份数据的多个写入入口

- 卡片正文通过直接保存、自动保存、补丁、导出再同步等入口后应保留全文。以超过旧上限且带末尾标记的正文逐字读回。修改某个入口时沿用 [CardRepositoryTest](../../../dev/checks/integration/application/test/kotlin/feature/chat/data/CardRepositoryTest.kt) 的 `longBodySurvivesSaveEditorWritePatchAndSync`。
- 已有历史暂时不可读时，后续写入须保留原件。恢复读取后在同一会话重试。对应 [ConversationHistoryTest](../../../dev/checks/integration/application/test/kotlin/feature/chat/ui/ConversationHistoryTest.kt) 的 `unreadableHistoryCannotBeReplacedAndRecoversInSameSession`。
- 每次采集分配一个录音标识。同会话、同种类、同毫秒的两次录音各有自己的文件，两个日志引用都应读回原始字节。对应 [PersonalLogTest](../../../logging/audit/test/PersonalLogTest.kt) 的 `sameClockAndKindKeepDistinctJournalAudio`。

## 已安装程序与开发目录

桌面视觉导出使用固定的 Puppeteer 单文件，由宿主 JAR 提供渲染资源。Windows 卡片工具跟随程序包选择运行环境。安装包验收从空工作目录启动，清除开发机解释器路径，以包内 Java 运行 [CardPackageCheck](../../../dev/checks/platform/windows/CardPackageCheck.java)，检查真实组件编辑、预览、六种导出以及公开内容的隐私投影。Windows 包的验收回执须含 CARD01。通用 Gradle 检查覆盖源码构建。

桌面 PDF 打印完成后，Windows 导出程序回收本次启动的隔离浏览器进程。导出期间只在正文实际用到附件时才读取其字节，页尾仍会列出其他附件的名称。四页合成卡含中文、表格和图片，旧组件用了 8.2 秒，优化版用了 2.8 秒，逐页渲染完全一致。这组测量未计剪贴板复制。 [桌面渲染器](../../../app/desktop-host/card/render/export.mjs) · [剪贴板](../../../app/desktop-host/src/host/CardExportClipboard.kt)

Windows 安装时缓存同版本的 `card-runtime` 压缩文件。启动器发现缺件时，先解压到临时目录，逐个核对发布清单里的 SHA-256，再替换运行目录。验收覆盖整个目录缺失、单文件缺失和修复缓存损坏。 [自动重建](../../../platform/windows/windows-release.ps1) · [安装验收](../../../dev/checks/platform/windows/windows-installation-contract.ps1)

## 工具调用在确认前中断

CARD 的每种动作在 CardAction](../../plugin/standard/cards/tools/src/CardAction.kt) 声明对正文和外部文件的影响。执行器和 Staff 审计使用同一个动作解码器。读卡可以重复，写入或导出已经发起且结果不确定时，需要先核对已有产物。嵌套对象以 JSON 字符串或对象传入时视作同一动作。回归用例在真实卡库写入表格后中断回执，再模拟两次恢复，检查卡片里只有一张表。StaffDeliveryContract](../../dev/checks/integration/desktop-windows/test/integration/workflow/StaffDeliveryContract.kt)

## 任务写入的提交点

执行主机以带连续序号的 `EVENT64` 帧传输事件。相同帧可重发，序号缺失或已收到帧的正文发生变化时拒绝本次结果。未加帧的旧 JSONL 不再作为执行事件读取。`AgentEventJournalTest`](../../plugin/harness/legacy/node/test/AgentEventJournalTest.kt)

同名 `提示词/工作流/plan` 的正文在忽略换行格式和首尾空白后相同时，Chief 继续编排。正文不同则在模型调用前暂停，错误列出候选卡片 ID。用户改名移开一个候选后可以续跑原工单，两份原文保留。[工作流冲突回归](../../../dev/checks/platform/windows/chief-dag.cjs)

SQLite 是任务账本的唯一权威，提交成功即分配任务编号。运行时不读取旧 JSON 账本、不自动写镜像或重试镜像；诊断快照仅显式导出。回放查询同一 SQLite 仓库。发现旧 JSON 且当前数据库缺失时拒绝新建空账本，保留原件供独立转换。检查提交结果、重启读回、过期实例拒写及中断事务回滚。[RunLedgerStorageContract](../../../dev/checks/integration/desktop-windows/test/integration/RunLedgerStorageContract.kt)

SQLite 账本要求每次执行都有派发相位。旧记录缺相位时，离线转换工具在副本上将已结束记录标记为 `archived`，保留原结果和验收证据；仍在途的记录先核对执行主机上的状态。旧工单的待答来源、旧签收键和计划标记也通过离线转换处理。[`convert-dispatch-ledger.py`](../../../dev/maintenance/convert-dispatch-ledger.py) · [工单转换](../../../dev/maintenance/convert-chief-ledger.py)

## 工作区 GPT-Dot 请求

后台编排、节点执行和汇总使用同一工作区传输入口。选用 GPT-Dot 时，流式请求的整次截止时间为 10 分钟，包含代理恢复和流式传输时间。桌面对话和手机流式转发使用 180 秒，手机非流式查询使用 45 秒。取消工作区任务时关闭正在执行的 HTTP 请求，网络操作按现有上限各自重试。[桌面入口](../../../app/desktop-host/src/host/Desktop.kt) · 取消与重试](../../plugin/harness/legacy/host/src/chief/ChiefNetworkRetry.kt)

运行 `node dev/checks/platform/windows/storage-isolation.cjs --workspace-dot-budget`，使用隔离桌面实例和本机 SSE 夹具。在第 185 秒收到执行回执后，检查结果持久化且模型没有重试，再发起另一项合成任务并验证取消后连接关闭。[工作区回归](../../../dev/checks/platform/windows/workspace-dot-budget.cjs)

## Chief 交付已有卡片

生成计划时，模型可为交付项建议卡名。指定的卡片 ID 和已选原件按身份核验，用户明确指定的目的路径按原要求核验。原始请求要求查重或复用，并包含交付主题时，同一节点唯一一张标题确实含该主题的已有卡，可以作为该项成果。旧计划的空槽位回执只有在能唯一对应交付项时才可采用。

验收需要卡片工具成功回执、获准交付的冻结正文和一致的摘要。其他节点的回执、未获准发布的版本、同名替换的 ID，以及可对应多张卡或多个槽位的结果均需单独核实。示例见 回执归属测试](../../dev/checks/integration/desktop-windows/test/integration/cards/ReusedCardProofContract.kt)。

个人库链接须按本轮真实交付收据逐个核查。三卡回归覆盖固定版本读取、模型漏写链接、消息重启读回，以及逐个点击后的个人卡 ID 与正文。[操作手册与隔离证据](../dev/verification/card-delivery-links.md)

## 个人库、双端同步与桌面工作区

个人库先交换记录目录和原件摘要，再以独立认证的数据块传送双方缺失的原件，最后提交合并结果。中断后从确认位置继续。受限堆回归在 256 MiB 下双向传输六个不同的 15 MiB 原件，并在重启后逐一核对 ID 和字节。[分块与重试测试](../../../data/test/personal/LargeTransferTest.kt)

Assistant、Chief、Staff 的提供方、模型、API 地址、已保存密钥和提供方选项属于同一份个人库配置，任一设备修改后通过配对加密通道同步。每个角色的完整配置作为一份记录保存，冲突时由用户明确选择，不能拼接不同版本的地址和密钥。提示词版本与选择、助手名字、唤醒短语和朗读偏好继续同步；同名提示词版本同时新增时保留两份。电脑连接地址、独立语音凭据、目录绑定、配对材料、工具授权及 CLI 登录缓存仍属于本机。[偏好回归](../../../dev/checks/integration/application/test/kotlin/core/settings/LibrarySettingsTest.kt)

手机和电脑分别持有能离线使用的完整个人库。新增个人资料类型时，在 `shared:personal` 中定义记录、附件引用和同步规则。新增 Chief 类型时，在桌面工作区定义。上层业务通过仓库提交意图，SQLite 负责事务，已配对的设备负责全量交换。

卡片、消息、待办和建议由稳定 ID 标识。改名只更新同一张卡的标题和目录。选择同名卡时展示候选并使用选中的 ID。附件挂载由 AttachmentId 标识，原件按 SHA-256 去重。导入、阅读和导出通过仓库读取原件。程序生成的视图根据底层数据重建。

运行时只打开当前 schema 3 个人库，不执行旧文件导入或旧 schema 升级。存在旧资料而没有已完成初始化的当前库时，拒绝创建空库；原件不改写。卡片正文、用途、挂载原件和显式删除记录在同一事务内保存。读取失败或快照缺少原件时整次事务回滚。显示编号、提醒日期、模型上下文、工作区回执、配对密钥和原始录音保存在所属设备。对话内部使用类型化 Entry/Snapshot，JSON 保留在界面通信和数据库元数据编码边界。

共享模型配置在各设备以本机密钥加密保存，经已配对的加密交换传送后由接收设备重新加密；普通快照和公开导出不包含模型凭据。Android 密钥属于 Keystore，Windows 使用当前用户 DPAPI 包装本机 AES 密钥，其他桌面宿主用权限受限的密钥文件。本机连接与授权设置继续保存在 device 元数据。保存携带原个人库身份和角色修订，提交与配置读回在同一 SQLite 事务完成；并发冲突不覆盖新值，读取、解密或提交失败保留现有记录。界面只有收到实际对端确认才显示已同步，外观缓存只跟随已确认的宿主结果。[共享配置](../plugin/standard/settings/shared-model-settings.md) · [加密交换](../data/sync/model-settings.md)。[设置事务回归](../../../dev/checks/integration/application/test/kotlin/core/settings/LibrarySettingsTest.kt) · [外观回归](../../../dev/checks/plugin/standard/ui/appearance-cache.test.mjs)

Windows 安装事务在停机并建立 schema 3 个人库检查点后，显式把旧设备设置写入加密记录，保留原 `settings.json` 字节与库里已有的同步偏好。日常启动只读取现行格式。失败后先恢复个人库，再按记录处理本次创建的密钥。候选库留档时保留对应的受保护密钥。没有可用的个人库时，转换停止并保留旧文件。[旧设置升级和回退契约](../../../dev/checks/integration/desktop-windows/test/host/DesktopSettingsMigrationContract.kt)

Android 从旧版覆盖升级时，首次启动会读取旧偏好文件里的 `settings_v2`，把设备设置写入当前个人库的加密记录，并沿用已同步的偏好。原偏好文件保留。后续启动使用已写入的设备记录。验收要从旧版实际保存过设置的安装点击桌面图标，检查升级后连续两次冷启动和设置读回。[Android 设置迁移回归](../../../platform/android/instrumentation/AndroidSettingsMigrationCheck.kt)

同步用上次成功交换的内容摘要判断双方的编辑。重发同一交换只保留一份冲突记录；删改冲突保留编辑内容及删除请求。提交前重新校验库和设备，保留传输期间的新写入。公开中继传送已配对两端的密文，连通性检查使用只读健康请求。

手机在「电脑连接」扫描电脑显示的二维码，或粘贴同一个五分钟连接码。两种输入方式都提交给原配对表单，由已登录账户的电脑连接或已核对主机指纹的 SSH 通道兑换。界面在通道尚未就绪时提示登录或连接，失败后保留输入，收到成功回执才清空。替换已有手机由电脑单独确认。小屏布局、键盘提交、重复提交和失败重试用 `npm run test:phone-connection --prefix dev/checks` 验证。[连接页回归](../../../dev/checks/plugin/standard/ui/phone-connection-contract.mjs) · [二维码配对](device-pairing.md)

手机连接页分别显示 SSH 连接、个人库配对和同步进度。尚未取得远端目录时显示不定进度。进度按本轮待写入的去重原件统计，重试沿用已验真的暂存原件。目录和原件全部验真并提交后才显示个人库已同步。空库和缓存命中也以提交为准。原件拉取失败时提示应用会重试。连接设置改动会弃用旧连接的结果，卡片目录只读取已提交的本机资料。手机同步回归](../../platform/android/test/feature/sync/PhoneLibraryTransferTest.kt)

用户交给 Chief 的材料在电脑上冻结成只读副本。将工作成果保存为个人卡片时，正文和所需原件一起进入个人库。相关验收见 [SQLite 存储测试](../../../data/test/personal/PersonalStoreTest.kt)、[双端交换测试](../../../data/test/personal/SyncExchangeTest.kt) 和 Chief 材料与发布测试](../../tests/plugin/harness/shared/FrozenCardsTest.kt)。

## 交互会话与桌宠快捷键

跨窗口操作的可达性、状态回读、实际副作用和恢复路径见 [可自动验证的 UI 交互契约](../dev/checks/ui-interaction-contracts.md)。在项目根目录运行 `node --test dev/checks/integration/ui-interactions.test.mjs`。

桌宠和面板共用 capture/v2 协议，由后端协调器管理 owner 租约、采集资源和提交决定。第二个入口在设备忙时收到拒绝；旧 epoch 或过期 owner 不得重新开启采集。取消与提交只有一个决定，同一提交只派发一次识别。宿主录音进程实际退出后才能确认释放；浏览器负责停止自己的 tracks，迟到流也必须释放，后端失联时废弃其上传票据。全局快捷键策略和桌宠资料目录由启动参数明确指定。回复框尺寸、跳转和渲染失败属于生成它们的回复版本。[录音实现](../../../plugin/device/desktop-capture/src/CaptureCoordinator.kt) · [录音契约](../../../dev/checks/integration/desktop-windows/test/capture/CaptureSessionContract.kt) · [原生回复框契约](../../../dev/checks/platform/windows/PetReplyCheck.cs)

Windows 桌宠的普通关窗（包括 `Window.Close`、`WM_CLOSE` 和 Alt+F4）收起到托盘，保留同一个实例和托盘图标。从托盘打开主面板或重复启动 `--panel 1` 时，同时恢复桌宠；主动退出后注销图标并结束进程。运行 `dev/checks/platform/windows/pet-tray.ps1 -ShellDirectory <已构建桌宠目录>`，在独立副本和合成服务中检查这些行为，并验证任务栏重建后图标恢复。[托盘回归](../../../dev/checks/platform/windows/PetTrayCheck.cs)

## Windows 工作区授权的保存

保存新目录或收窄原授权时，原执行器须确认受影响的任务已经停止。旧记录缺退出回执时，可以用对应任务的有效进程身份、已核对的 Windows 重启时间和当前进程查询证明它早于本次启动结束。活进程、子进程或无法核实的状态继续等待原停机回执。历史记录保留原样。回归同时核对设置文件和执行状态。[原生设置保存契约](../../../dev/checks/integration/desktop-windows/test/host/WindowsPermissionSaveContract.kt)

## 聊天输入框

文字输入和已发送历史的接口由[对话输入框状态图](../plugin/standard/chat/chat-composer.md)定义。按 ↓ 回到底部恢复暂存的新草稿，宿主接受发送后追加一条并清空输入框。回归按图中的边验证实际操作、刷新和宿主回读。

## 聊天附件原件

文件先随聊天保存原件，委派 Chief 时自动交给对应任务。PDF 占一个附件位置，不预选页、不转换成 JPEG；Agent 使用已有 Bash 按需读取只读原件，派生文件写入任务工作目录。每条消息最多 4 份、原始字节合计最多 100 MiB。模型接收文件清单，文件正文不自动拼入提示词；小图片仍支持原有视觉输入。宿主接受后清空附件，拒绝时保留重试。手机必须先同步对应消息原件，电脑核验归属、摘要及当前授权后才能派单。[附件保存与委派状态图](../plugin/standard/chat/attachments.md) · [浏览器拖放回归](../../../dev/checks/platform/windows/markdown-drop-ui.cjs) · [真实宿主收发回归](../../../dev/checks/platform/windows/markdown-drop-host.cjs)

## 公开仓库资料的来源

公开仓库调研使用 Staff 的 `github_repository`。仓库星数应附采集时刻，发布使用 `published_at`，PR 合并使用 `merged_at`。`issues` 和 `pulls` 按创建顺序列出所有状态的记录，返回作者、标题、状态及 GitHub 原链接。Issue 页过滤掉 PR 后也可能有下一页，使用 `nextPage` 续读直至其为 null。读取嵌套文件时，首页把分支或标签解析为固定提交，并核对 Git blob。后续页沿用该提交。每页带完整正文的字节数和 SHA-256，拼接 PR 或发布说明的多页正文前先核对该摘要。工具回执另外保存本次实际返回内容的摘要。[公开资料回归](../../../dev/checks/integration/desktop-windows/test/integrations/PublicRepositorySourceContract.kt)

具备公开 GitHub 查询和目标卡编辑、交付权限的工作区可用 `card.do.githubActivity` 填写仓库名。宿主读完 Issue 和 PR 的所有页后，在同一张卡中更新带摘要的自动区。续刷使用原卡 ID，自动区内检测到手改时保留整卡；区外备注原样保留。个人库绑定遵循工作区授权。[卡片回归](../../../dev/checks/integration/desktop-windows/test/integrations/GitHubFeedbackCardContract.kt)

## 安装切换的证据

在 Windows 上运行 `node dev/checks/platform/windows/chief-dag.cjs --windows-upgrade` 可验证在途工单跨版本恢复。将 `REDUCTION_TEST_PREVIOUS_PACKAGE` 和 `REDUCTION_TEST_NEXT_PACKAGE` 分别指向含 `install-package.ps1` 的两个解包目录。初始测试宿主使用 `REDUCTION_TEST_JAVA`、`REDUCTION_TEST_LIBRARY` 或已构建的桌面分发目录；可用 `REDUCTION_TEST_POWERSHELL` 指定运行安装器的 PowerShell。测试在第二个节点运行时切换安装包，再续跑同一工单，核对第一个节点的文件摘要和两个节点的执行次数。临时 Git 工作树中的未合并提交及未提交文件也须能原样读回。[跨版本工单回归](../../../dev/checks/platform/windows/windows-chief-upgrade.cjs)

Windows 构建端编译原生壳，并将 EXE、DLL、资源与后端一起封存。安装只校验和复制包内字节，不在用户机器编译、不把现有文件摘要重新登记为可信值。唯一安装入口为 install-package.ps1，程序、快捷方式和 installation.json 共用恢复事务；安装和启动共用互斥锁。原生壳使用稳定 installationId 与显式资料目录。首次安装提供桌面入口和自启选择，升级保留关闭或删除自启入口的决定。

安装器停机前保存 `.activation-recovery`，候选确认运行后最后提交 installation.json。候选退出未确认时不得覆盖回旧文件；收据已提交而清理中断时只继续核验和清理，不误回滚已完成安装。公网中继随同一事务暂停并排空。个人库只接受当前 schema 3，以 SQLite 在线备份建立恢复点；失败时先封存候选期编辑，再恢复原库并逐项核对记录及原件。旧 schema 明确拒绝，原库不改写。[库恢复验收](../../../dev/checks/platform/windows/windows-library-rollback.ps1) · [安装计划验收](../../../dev/checks/platform/windows/windows-installation-contract.ps1) · [进程与恢复验收](../../../dev/checks/platform/windows/windows-transaction-contract.ps1)
