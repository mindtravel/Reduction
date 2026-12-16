# 工程行为约定

模块职责、命名和旧实现删除条件见 [架构规范](architecture.md)。本页记录容易回退的生产行为；测试从实际界面、模型请求、宿主回执或存储读取结果，不反过来规定文档结构。

## 发布与安装

- 内部迭代版、内测版和正式版共用同一份源码归档。已跟踪与未跟踪文件、固定语音模型输入都按同一规则封存。
- 发布前从读者使用的公网 HTTPS 路径完整读取安装包和补丁，核对长度与 SHA-256；双端发布还读取桌面元数据并核对摘要。
- 两个发布者共用状态目录或产物目录时，只有一个能进入构建和上传。未完成的发布保留原事务身份，恢复者必须匹配项目目录和更新通道。
- Windows 安装只校验并复制包内字节，不在用户机器编译。安装、快捷方式和安装记录共用恢复事务；激活失败时恢复原库、原启动器和原快捷方式。
- 个人库只接受当前 schema。升级前建立检查点，失败时先封存候选期编辑，再恢复原库并逐项核对记录与原件。[发布流程](../dev/release-workflow.md)

## 个人库与同步

- 卡片正文、用途、挂载原件和显式删除记录在同一事务内保存；读取失败或快照缺少原件时整次回滚。
- 卡片、消息、待办和建议用稳定 ID 标识。改名只更新同一张卡的标题和目录；选择同名卡时展示候选并使用选中的 ID。
- 同步用上次成功交换的内容摘要判断双方编辑。重发同一交换只保留一份冲突记录；删改冲突保留编辑内容及删除请求。
- 手机和电脑分别持有完整个人库。新增资料类型时定义记录、附件引用和同步规则，不在业务层另写按名称对齐实体的逻辑。
- 共享模型配置在各设备以本机密钥加密保存，经配对通道传送后由接收设备重新加密；公开快照和导出不包含凭据。[存储与同步](../data/storage.md)

## 任务、工单与交付

- 任务编号在 SQLite 提交成功时分配。运行时只读取当前库，不双读旧 JSON，也不自动写镜像。
- 同一请求重试复用原操作身份和回执。工具已写入但回执丢失时，按已提交的操作身份核对，最终只有一份副作用。
- 工单的答复收据、待发送内容、工作区绑定和发起设备授权代次在同一事务写入。会话持久接收后清除待发送内容。
- 工作区只按当前授权执行工具。撤权立即拒绝新调用和宿主提交；外部进程取得退出证据后才能确认停止。
- 交付结果回到原对话，并保留原消息身份、原工单和原 harness 归属。查询旧执行不得按工作区当前选择重新解释。[交付与交接](../plugin/harness/superagent-delivery.md)
- 应用自己的会话交付回执和 Assistant 待答问题只存在 `native-runtime/session-log.sqlite3` 的追加日志及其投影里。固定引擎的 `orchestrator.sqlite`、`sessions.sqlite` 是可重建缓存，不是事实来源。[应用会话存储](../data/storage.md#应用会话存储唯一事实)

## 卡片写入与导出

- 新建、保存、移动、删除和恢复分别使用稳定操作 ID。发起前持久化原请求；重试携带同一操作 ID 和原请求。
- 保存只保存正文；改名通过卡库的同一个改名入口单独提交，返回已改、重名、不存在、不许改或版本已变。编辑器分开提交正文保存和改名：改名被拒绝不影响正文保存，原因显示在名字旁。
- 编辑窗口保存时核对打开时读到的修订；改名和换文件夹也核对读卡时得到的同一个版本，不能覆盖别处刚完成的改动。
- 编辑区拥有屏幕上的字；自己的保存回执只更新基线版本，绝不重写编辑区。拼音组词期间不保存、不采纳外部内容、不重画编辑区；组词结束后再保存。保存正文比基线短两成以上且不是明确删除时仍保存，并记不含正文的诊断事件。
- 公开导出和文章预览使用同一个公开投影实现，导出落盘前复核共享权限及隐私配置。
- CARD 的每种动作声明对正文和外部文件的影响。读卡可重复；写入或导出已发起且结果不确定时，先核对已有产物。
- 读卡只传 `card` 读取正文和版本；读源码和版本在 `do` 内传 `source`。模型把字段放在顶层或把 `do` 留空时严格拒绝、不读写卡库，失败回执直接给出这两种最短写法；写入校验保持严格。[读卡与参数错误](../../plugin/standard/cards/format/component-operations.md#读卡和写错参数)
- 交付一张 CARD 时导出 PDF 和超链接附件；ZIP 交付包不含卡片源。[卡片协议](../plugin/standard/cards.md)

## 权限与工作区

- 有效权限取角色、工作区、工具、手机委派和系统授权的交集。缓存只供展示，调用时重新核对授权。
- `allowed` 表示授权，`ready` 表示就绪。有写权限但配置未就绪时显示“已授权，配置待处理”；断线、缺模型或缺资源不能改写授权事实。
- 保存新目录或收窄原授权时，原执行器须确认受影响任务已经停止。活进程、子进程或无法核实的状态继续等待停机回执。
- 权限查询返回宿主事实，不创建工单、不调用模型、不执行写探针。
- 授权文件夹有三档权限（只读 / 可写 / 完全权限，默认只读），存储为三档值；旧布尔记录在加载事务中一次性改写。主工作区完全权限时同一 `WorkspaceSandbox.run` 以用户本人权限运行，仍有取消收树、输出上限和直接调用可给的显式时限，任务里的命令没有运行时限；完全权限根保持 Medium，不标 Low。
- 两个平台都整盘可读、只有获准可写文件夹可写，未授权位置写不了也删不了；Linux 用只读根、可写挂载和隐藏遮罩，Windows 用低完整性令牌、可写根的 Low 标签、能力 SID 和受保护 DACL；Windows 可写文件夹之间不互相隔离（一个受限任务能删除另一个 Low 可写根里的既有文件，已接受的已知边界，见 [Windows 原地工作区](../plugin/harness/windows-workspace-sandbox.md)）。应用自己的数据目录、配置目录和账号目录整体在两边都读不到也写不了（唯一整目录清单在 `DesktopBetaWorkspace.protectedRoots`，之后新写入的文件也自动受保护；只按任务需要放开草稿、只读附件等挂载，Windows 的放行与草稿上级目录限制见 Windows 文档）。
- 授权登记只有 `reconcile` 一条路径：启动对账把草稿上级目录整个登记为可写；首次授权在一次树遍历里同时设置 DACL 和 Low 标签并逐对象报告进度，宿主只在长时间没有进展时判失败，总时长不设上限；清单记录进行中的根，中断后下次对账重走整棵树，完成前不运行命令。登记失败根不留在清单 `roots`、进入拒绝清单并拒绝命令；命令被拒时工具结果保留原 code、路径和原因。
- 可写文件夹默认保护 `.git` 目录不被删除或整体移走（只拦目录本身，不干扰 add/commit/切分支/gc；设置页可关，完全权限不适用）。[沙箱接口](../plugin/harness/workspace-sandbox.md)

## 聊天与附件

- 输入框保存草稿和历史消息。发送那一刻固定本次文字、所选历史副本、附件和编辑代次并清空输入框；宿主接受只结算原消息，期间写的下一条草稿和附件保持原样；失败且输入区未改时恢复原稿，已有新稿时保留新稿并让原消息可重试。按 ↓ 回到底部恢复暂存的新草稿。
- 聊天流断开、重新订阅或刷新历史后，用同一快照协议恢复当前回复；发送途中撤销不能抹掉已经发生的送达事实。
- 文件先随聊天保存原件，派工或交付时自动交给对应任务。每条消息最多 4 份、原始字节合计最多 100 MiB。
- 模型接收文件清单，文件正文不自动拼入提示词；小图片仍支持原有视觉输入。附件在发送时归该消息所有，下一条从空附件开始；宿主接受只结算原消息，拒绝且未改输入时恢复，已有新稿时保留新稿并让原消息可重试。
- 图片进入卡片必须使用程序分配的编号；补丁里出现未分配的编号时整份拒绝。

## 录音与桌宠

- Windows 后端通过子进程标准输入管道维持录音助手生命周期。管道关闭后助手自行退出，即使设备读取被阻塞。
- 录音开始、取消、松开发送是不同的操作；验证取消时只检查状态和进程退出，保留用户对发送的控制。
- 录音没有时长上限，只在用户发送或取消时结束；保持连接的续约不算时限。唯一的上限是内存保护（单段 64 MB，16 kHz 单声道约 35 分钟），不按时间截断。
- 面板与桌宠共用本机输入选择。显式选择已断开的设备时，下一次采集明确报错；重新选择默认或重连后可再次开始。
- 桌宠普通关窗收起到托盘并保留同一实例；主动退出后注销图标并结束进程。

## 诊断与保留

- 业务事务保存稳定诊断待投递身份；查询依赖业务所有者独立回读。失败任务可以拥有完整记录，业务成功或通知已确认不能单独证明整条追踪完整。
- 坏尾行保留原字节并在新段继续；同事件身份冲突、缺附件、错摘要、未停止的取消和缺少已发布通知的确认都产生具体缺口。
- 低空间仅告警，不自动清理或迁移。历史验收记录保留原路径和内容，归档材料不参与现行入口。

## 已安装程序与开发目录

桌面视觉导出使用固定的 Puppeteer 单文件，由宿主 JAR 提供渲染资源。Windows 卡片工具跟随程序包选择运行环境。安装包验收从空工作目录启动，清除开发机解释器路径，以包内 Java 运行 [CardPackageCheck](../../dev/checks/platform/windows/CardPackageCheck.java)，检查真实组件编辑、预览、五种导出以及公开内容的隐私投影。Windows 包的验收回执须含 CARD01。通用 Gradle 检查覆盖源码构建。

桌面 PDF 打印完成后，Windows 导出程序回收本次启动的隔离浏览器进程。导出期间只在正文实际用到附件时才读取其字节，页尾仍会列出其他附件的名称。四页合成卡含中文、表格和图片，旧组件用了 8.2 秒，优化版用了 2.8 秒，逐页渲染完全一致。这组测量未计剪贴板复制。 [桌面渲染器](../../app/desktop-host/card/render/export.mjs) · [剪贴板](../../app/desktop-host/src/host/CardExportClipboard.kt)

Windows 安装时缓存同版本的 `card-runtime` 压缩文件。启动器发现缺件时，先解压到临时目录，逐个核对发布清单里的 SHA-256，再替换运行目录。验收覆盖整个目录缺失、单文件缺失和修复缓存损坏。 [自动重建](../../platform/windows/windows-release.ps1) · [安装验收](../../dev/checks/platform/windows/windows-installation-contract.ps1)

## 工具调用在确认前中断

CARD 的每种动作在 [CardAction](../../runtime/api/src/card/CardAction.kt) 声明对正文和外部文件的影响。执行器和 worker 审计使用同一个动作解码器。读卡可以重复，写入或导出已经发起且结果不确定时，需要先核对已有产物。嵌套对象以 JSON 字符串或对象传入时视作同一动作。回归用例在真实卡库写入表格后中断回执，再模拟两次恢复，检查卡片里只有一张表。回执回归记录保存在归档中。

## 任务写入的提交点

执行主机以带连续序号的 `EVENT64` 帧传输事件。相同帧可重发，序号缺失或已收到帧的正文发生变化时拒绝本次结果。未加帧的旧 JSONL 不再作为执行事件读取。`AgentEventJournalTest`

同名 `提示词/工作流/plan` 的正文在忽略换行格式和首尾空白后相同时，orchestrator 继续编排。正文不同则在模型调用前暂停，错误列出候选卡片 ID。用户改名移开一个候选后可以续跑原工单，两份原文保留。[工作流冲突回归](../../dev/checks/platform/windows/workspace-dag.cjs)

SQLite 是任务账本的唯一权威，提交成功即分配任务编号。运行时不读取旧 JSON 账本、不自动写镜像或重试镜像；诊断快照仅显式导出。回放查询同一 SQLite 仓库。发现旧 JSON 且当前数据库缺失时拒绝新建空账本，保留原件供独立转换。检查提交结果、重启读回、过期实例拒写及中断事务回滚。[RunLedgerStorageTest](../../dev/checks/integration/desktop-windows/test/integration/RunLedgerStorageTest.kt)

SQLite 账本要求每次执行都有派发相位。旧记录缺相位时，离线转换工具在副本上将已结束记录标记为 `archived`，保留原结果和验收证据；仍在途的记录先核对执行主机上的状态。旧工单的待答来源、旧签收键和计划标记也通过离线转换处理。[`convert-dispatch-ledger.py`](../../dev/maintenance/convert-dispatch-ledger.py) · [工单转换](../../dev/maintenance/convert-chief-ledger.py)

## 工作区 GPT-Dot 请求

后台编排、节点执行和汇总使用同一工作区传输入口。选用 GPT-Dot 时，流式请求的整次截止时间为 10 分钟，包含代理恢复和流式传输时间。桌面对话和手机流式转发使用 180 秒，手机非流式查询使用 45 秒。取消工作区任务时关闭正在执行的 HTTP 请求，网络操作按现有上限各自重试。取消与重试沿用当前工作区执行器的实现。[桌面入口](../../app/desktop-host/src/host/Desktop.kt)

运行 `node dev/checks/platform/windows/storage-isolation.cjs --workspace-dot-budget`，使用隔离桌面实例和本机 SSE 夹具。在第 185 秒收到执行回执后，检查结果持久化且模型没有重试，再发起另一项合成任务并验证取消后连接关闭。[工作区回归](../../dev/checks/platform/windows/workspace-dot-budget.cjs)

## orchestrator 交付已有卡片

生成计划时，模型可为交付项建议卡名。指定的卡片 ID 和已选原件按身份核验，用户明确指定的目的路径按原要求核验。原始请求要求查重或复用，并包含交付主题时，同一节点唯一一张标题确实含该主题的已有卡，可以作为该项成果。旧计划的空槽位回执只有在能唯一对应交付项时才可采用。

验收需要卡片工具成功回执、获准交付的冻结正文和一致的摘要。其他节点的回执、未获准发布的版本、同名替换的 ID，以及可对应多张卡或多个槽位的结果均需单独核实。示例见 回执归属测试。

个人库链接须按本轮真实交付收据逐个核查。三卡回归覆盖固定版本读取、模型漏写链接、消息重启读回，以及逐个点击后的个人卡 ID 与正文。[操作手册与隔离证据](../archive/dev/verification/card-delivery-links.md)

## 个人库、双端同步与桌面工作区

个人库先交换记录目录和原件摘要，再以独立认证的数据块传送双方缺失的原件，最后提交合并结果。中断后从确认位置继续。受限堆回归在 256 MiB 下双向传输六个不同的 15 MiB 原件，并在重启后逐一核对 ID 和字节。[分块与重试测试](../../data/test/personal/LargeTransferTest.kt)

Assistant、orchestrator、worker 的提供方、模型、API 地址、已保存密钥和提供方选项属于同一份个人库配置，任一设备修改后通过配对加密通道同步。每个角色的完整配置作为一份记录保存，冲突时由用户明确选择，不能拼接不同版本的地址和密钥。提示词版本与选择、助手名字、唤醒短语和朗读偏好继续同步；同名提示词版本同时新增时保留两份。电脑连接地址、独立语音凭据、目录绑定、配对材料、工具授权及 CLI 登录缓存仍属于本机。[偏好回归](../../dev/checks/integration/application/test/kotlin/core/settings/LibrarySettingsTest.kt)

手机和电脑分别持有能离线使用的完整个人库。新增个人资料类型时，在 `shared:personal` 中定义记录、附件引用和同步规则。新增 orchestrator 类型时，在桌面工作区定义。上层业务通过仓库提交意图，SQLite 负责事务，已配对的设备负责全量交换。

卡片、消息、待办和建议由稳定 ID 标识。改名只更新同一张卡的标题和目录。选择同名卡时展示候选并使用选中的 ID。附件挂载由 AttachmentId 标识，原件按 SHA-256 去重。导入、阅读和导出通过仓库读取原件。程序生成的视图根据底层数据重建。

运行时只打开当前 schema 3 个人库，不执行旧文件导入或旧 schema 升级。存在旧资料而没有已完成初始化的当前库时，拒绝创建空库；原件不改写。卡片正文、用途、挂载原件和显式删除记录在同一事务内保存。读取失败或快照缺少原件时整次事务回滚。显示编号、提醒日期、模型上下文、工作区回执、配对密钥和原始录音保存在所属设备。对话内部使用类型化 Entry/Snapshot，JSON 保留在界面通信和数据库元数据编码边界。

共享模型配置在各设备以本机密钥加密保存，经已配对的加密交换传送后由接收设备重新加密；普通快照和公开导出不包含模型凭据。Android 密钥属于 Keystore，Windows 使用当前用户 DPAPI 包装本机 AES 密钥，其他桌面宿主用权限受限的密钥文件。本机连接与授权设置继续保存在 device 元数据。保存携带原个人库身份和角色修订，提交与配置读回在同一 SQLite 事务完成；并发冲突不覆盖新值，读取、解密或提交失败保留现有记录。界面只有收到实际对端确认才显示已同步，外观缓存只跟随已确认的宿主结果。[共享配置](../plugin/standard/settings/shared-model-settings.md) · [加密交换](../data/sync/model-settings.md)。[设置事务回归](../../dev/checks/integration/application/test/kotlin/core/settings/LibrarySettingsTest.kt) · [外观回归](../../dev/checks/plugin/standard/ui/appearance-cache.test.mjs)

Windows 安装事务在停机并建立 schema 3 个人库检查点后，显式把旧设备设置写入加密记录，保留原 `settings.json` 字节与库里已有的同步偏好。日常启动只读取现行格式。失败后先恢复个人库，再按记录处理本次创建的密钥。候选库留档时保留对应的受保护密钥。没有可用的个人库时，转换停止并保留旧文件。[旧设置升级和回退契约](../../dev/checks/integration/desktop-windows/test/host/DesktopSettingsMigrationContract.kt)

Android 从旧版覆盖升级时，首次启动会读取旧偏好文件里的 `settings_v2`，把设备设置写入当前个人库的加密记录，并沿用已同步的偏好。原偏好文件保留。后续启动使用已写入的设备记录。验收要从旧版实际保存过设置的安装点击桌面图标，检查升级后连续两次冷启动和设置读回。[Android 设置迁移回归](../../platform/android/instrumentation/AndroidSettingsMigrationCheck.kt)

同步用上次成功交换的内容摘要判断双方的编辑。重发同一交换只保留一份冲突记录；删改冲突保留编辑内容及删除请求。提交前重新校验库和设备，保留传输期间的新写入。配对密钥同时用于转接凭证、内容加密、按方向与用途递增的防重放序号和更新清单签名；服务器只存凭证再摘要，不保存配对密钥。连通性检查使用只读健康请求。

手机在「电脑连接」扫描电脑显示的二维码，或粘贴同一个五分钟连接码。扫码生成一把长期配对密钥，转接凭证、密文、递增序号和更新签名都只认它；能直连就直连，否则经转接，对上层是同一个接口。电脑移除手机后，服务器立刻删除对应凭证摘要并拒绝该手机的请求。失败后保留输入，收到成功回执才清空。小屏布局、键盘提交、重复提交和失败重试用 `npm run test:phone-connection --prefix dev/checks` 验证。[连接页回归](../../dev/checks/plugin/standard/ui/phone-connection-contract.mjs) · [互联设计](../data/sync/paired-relay.md)

手机连接页分别显示 SSH 连接、个人库配对和同步进度。尚未取得远端目录时显示不定进度。进度按本轮待写入的去重原件统计，重试沿用已验真的暂存原件。目录和原件全部验真并提交后才显示个人库已同步。空库和缓存命中也以提交为准。原件拉取失败时提示应用会重试。连接设置改动会弃用旧连接的结果，卡片目录只读取已提交的本机资料。[手机同步回归](../../platform/android/test/sync/PhoneLibraryTransferTest.kt)

用户交给 orchestrator 的材料在电脑上冻结成只读副本。将工作成果保存为个人卡片时，正文和所需原件一起进入个人库。相关验收见 [SQLite 存储测试](../../data/test/personal/PersonalStoreTest.kt)、[双端交换测试](../../data/test/personal/SyncExchangeTest.kt) 和 [orchestrator 材料与发布测试](../../dev/checks/integration/superagent-runtime/test/FrozenCardsTest.kt)。

## 交互会话与桌宠快捷键

跨窗口操作的可达性、状态回读、实际副作用和恢复路径见 [可自动验证的 UI 交互契约](../archive/dev/checks/ui-interaction-contracts.md)。在项目根目录运行 `node --test dev/checks/integration/ui-interactions.test.mjs`。

桌宠和面板共用 capture/v2 协议，由后端协调器管理 owner 租约、采集资源和提交决定。按住语音快捷键开始录音时，命令只登记意图并立即返回回执；停扬声器和打开麦克风是随后按固定顺序执行的副作用，不再压在 Begin 请求里。设备由一个带期限的预留项占用：还在停扬声器或打开麦克风的开始阶段最多占用 5 秒，到期后 `expire()` 把设备还给空闲；停扬声器在专用执行器上最多等 3 秒，超时后只强制结束本程序启动的那个播放子进程句柄并等待退出，再打开麦克风；强制结束仍失败才以 `SpeakerBusy` 失败并把原因显示给用户，且绝不打开麦克风。第二个入口在设备忙时收到拒绝；旧 epoch 或过期 owner 不得重新开启采集。客户端在命令两次超时后先查 `GetReceipt` 对账：查到回执就认为命令已生效并继续，确认没有提交才在清理本地状态前尽力发送 `Discard`，不再丢弃 owner 身份。取消与提交只有一个决定，同一提交只派发一次识别。宿主录音进程实际退出后才能确认释放；释放失败进入 `ReleaseFailed` 后仍列入占用快照并保留错误，1 秒兜底时限后强制结束录音进程并取得退出证据才回到空闲，确认不了就继续报错并按同样间隔重试；浏览器负责停止自己的 tracks，迟到流也必须释放，后端失联时废弃其上传票据。录音快照通过现有 capture/v2 状态回执列出占用者、占用的来源与用途、开始时间和已占用时长。全局快捷键策略和桌宠资料目录由启动参数明确指定。回复框尺寸、跳转和渲染失败属于生成它们的回复版本。[录音实现](../../plugin/device/desktop-capture/src/CaptureCoordinator.kt) · [录音契约](../../dev/checks/integration/desktop-windows/test/capture/CaptureSessionContract.kt) · [原生回复框契约](../../dev/checks/platform/windows/PetReplyCheck.cs) · [所有权状态图](../app/desktop.md#录音的所有权与期限)

Windows 桌宠的普通关窗（包括 `Window.Close`、`WM_CLOSE` 和 Alt+F4）收起到托盘，保留同一个实例和托盘图标。从托盘打开主面板或重复启动 `--panel 1` 时，同时恢复桌宠；主动退出后注销图标并结束进程。运行 `dev/checks/platform/windows/pet-tray.ps1 -ShellDirectory <已构建桌宠目录>`，在独立副本和合成服务中检查这些行为，并验证任务栏重建后图标恢复。[托盘回归](../../dev/checks/platform/windows/PetTrayCheck.cs)

## 聊天输入框

文字输入和已发送历史的接口由[对话输入框状态图](../plugin/standard/chat/chat-composer.md)定义。按 ↓ 回到底部恢复暂存的新草稿；发送时固定原消息并开始下一条，回执只结算原消息。回归按图中的边验证实际操作、刷新和宿主回读。

## 聊天附件原件

文件先随聊天保存原件，委派 orchestrator 时自动交给对应任务。PDF 占一个附件位置，不预选页、不转换成 JPEG；Agent 使用已有 Bash 按需读取只读原件，派生文件写入任务工作目录。每条消息最多 4 份、原始字节合计最多 100 MiB。模型接收文件清单，文件正文不自动拼入提示词；小图片仍支持原有视觉输入。宿主接受后清空附件，拒绝时保留重试。手机必须先同步对应消息原件，电脑核验归属、摘要及当前授权后才能派单。[附件保存与委派状态图](../plugin/standard/chat/attachments.md) · [浏览器拖放回归](../../dev/checks/platform/windows/markdown-drop-ui.cjs) · [真实宿主收发回归](../../dev/checks/platform/windows/markdown-drop-host.cjs)

## 公开仓库资料的来源

公开仓库调研使用 worker 的 `github_repository`。仓库星数应附采集时刻，发布使用 `published_at`，PR 合并使用 `merged_at`。`issues` 和 `pulls` 按创建顺序列出所有状态的记录，返回作者、标题、状态及 GitHub 原链接。Issue 页过滤掉 PR 后也可能有下一页，使用 `nextPage` 续读直至其为 null。读取嵌套文件时，首页把分支或标签解析为固定提交，并核对 Git blob。后续页沿用该提交。每页带完整正文的字节数和 SHA-256，拼接 PR 或发布说明的多页正文前先核对该摘要。工具回执另外保存本次实际返回内容的摘要。[公开资料回归](../../dev/checks/integration/desktop-windows/test/integrations/PublicRepositorySourceContract.kt)

具备公开 GitHub 查询和目标卡编辑、交付权限的工作区可用 `card.do.githubActivity` 填写仓库名。宿主读完 Issue 和 PR 的所有页后，在同一张卡中更新带摘要的自动区。续刷使用原卡 ID，自动区内检测到手改时保留整卡；区外备注原样保留。个人库绑定遵循工作区授权。[卡片回归](../../dev/checks/integration/desktop-windows/test/integrations/GitHubFeedbackCardContract.kt)

## 安装切换的证据

在 Windows 上运行 `node dev/checks/platform/windows/workspace-dag.cjs --windows-upgrade` 可验证在途工单跨版本恢复。将 `REDUCTION_TEST_PREVIOUS_PACKAGE` 和 `REDUCTION_TEST_NEXT_PACKAGE` 分别指向含 `install-package.ps1` 的两个解包目录。初始测试宿主使用 `REDUCTION_TEST_JAVA`、`REDUCTION_TEST_LIBRARY` 或已构建的桌面分发目录；可用 `REDUCTION_TEST_POWERSHELL` 指定运行安装器的 PowerShell。测试在第二个节点运行时切换安装包，再续跑同一工单，核对第一个节点的文件摘要和两个节点的执行次数。临时 Git 工作树中的未合并提交及未提交文件也须能原样读回。[跨版本工单回归](../../dev/checks/platform/windows/windows-workspace-upgrade.cjs)

Windows 构建端编译原生壳，并将 EXE、DLL、资源与后端一起封存。安装只校验和复制包内字节，不在用户机器编译、不把现有文件摘要重新登记为可信值。唯一安装入口为 install-package.ps1，程序、快捷方式和 installation.json 共用恢复事务；安装和启动共用互斥锁。原生壳使用稳定 installationId 与显式资料目录。首次安装提供桌面入口和自启选择，升级保留关闭或删除自启入口的决定。

安装器停机前保存 `.activation-recovery`，候选确认运行后最后提交 installation.json。候选退出未确认时不得覆盖回旧文件；收据已提交而清理中断时只继续核验和清理，不误回滚已完成安装。公网中继随同一事务暂停并排空。个人库只接受当前 schema 3，以 SQLite 在线备份建立恢复点；失败时先封存候选期编辑，再恢复原库并逐项核对记录及原件。旧 schema 明确拒绝，原库不改写。恢复前的每个决定（日志格式、安装目录归属、快照或检查点被改、端口被别的程序占用）用小文件夹具检查，不启动安装器和后端；真实的停机、切换与恢复由发版最后一步在本机的实际安装验证。[恢复决定验收](../../dev/checks/platform/windows/windows-activation-decisions.ps1) · [安装计划验收](../../dev/checks/platform/windows/windows-installation-contract.ps1) · [改名重试验收](../../dev/checks/platform/windows/windows-rename-retry.ps1) · [断言清单](../dev/checks/windows-acceptance.md)
