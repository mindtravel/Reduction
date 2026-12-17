# 数据目录与自动清理

Reduction 把运行数据放在一个数据目录里。旧版本留下的文件、迁移前备份、诊断记录和结束任务的工作目录会越积越多。应用启动完成后会在后台空闲时检查这些内容：确实不再使用的旧文件先移进 `retired/<日期>/`，放满 30 天后才删除；第一次运行只移入、不删除任何东西。导出文件是用户成果，应用不会自动删除，只在设置页显示占用了多少空间并提供一个打开文件夹的按钮。

## 数据清单

下表和 `DataDirectoryManifest`（`app/desktop-host/src/host/DataDirectoryManifest.kt`）是同一张表，默认值集中在 `DataDirectoryMaintenancePolicy`。路径相对于数据目录。没有登记的文件和目录一律列为「未知」，清理时不移动、不删除。

| 类别 | 路径 | 谁写 | 当前版本是否读取 | 保留规则（默认值） | 数据占用分项 |
| --- | --- | --- | --- | --- | --- |
| 个人库 | `personal.sqlite3`、`personal.sqlite3-wal`、`personal.sqlite3-shm`、`personal.sqlite3-journal` | PersonalStore / JdbcLedger | 是，正在打开的个人库 | 不自动清理 | 库 |
| 升级前快照 | `personal-library-snapshots/` | LibrarySnapshots.beforeOpen | 是，恢复时读取 | 保留最近 3 份，由 LibrarySnapshots 自己轮转，本模块不清理 | 库 |
| 安装回退检查点 | `personal-library-recovery/` | LibraryRecovery（安装器） | 是，安装和回退读取 | 安装结束后由安装器删除；失败候选保留供回退，本模块不清理 | 库 |
| 迁移备份 | `personal.sqlite3.before-*`、`settings.json.before-*` | 历史迁移留下的备份，当前不再写入；名字取自当前库文件名和安装器转换的旧设置文件名 | 否，无当前代码路径读取 | 只认这两个确切前缀；同类保留最近 2 份，且最近 14 天内的都保留，更早的移入 `retired/`，30 天后删除。数据目录根下其他带 `.before-` 的文件或目录（如 `notes.before-2026.txt`、`随便.before-x/`）归未知，不动 | 库 |
| 转换前备份 | `backup-before-personal/` | 旧个人资料转换前留下的备份 | 是，`OpenPersonalLibrary` 仅检查存在性，防止缺少当前库时误建空库；不解析内容 | 受保护，不清理：移走会让「旧个人资料存在时拒绝建空库」的护栏失效 | 库 |
| 本机上下文检查点 | `chat_history.json.context` | HistoryRepository / ContextCheckpoint | 是，本机模型上下文 | 不自动清理 | 历史 |
| 卡片历史 | `card-history.git/`、`card-history-empty/` | CardVersionStore | 是，卡片历史读写 | 另任务处理，本任务不清理 | 历史 |
| 私有操作日志与录音 | `personal-log/` | PersonalLog | 是，用户私有日志 | 不自动清理；清空聊天记录只删除消息行 | 库 |
| 诊断 | `diagnostics/v1/`、`diagnostics/v2/traces/`、`diagnostics/v2/reports/`、`diagnostics/v2/evidence/` | DiagnosticLog（v1 历史只读，新记录写 v2） | 是，诊断查询与核验 | `v1` 原件和 `v2/evidence` 不动；`v2/traces` 与同名 `v2/reports` 按目录时间滚动：超过 14 天或总量超过 500 MB 时从最旧的 trace 开始移入 `retired/`，30 天后删除；正在写的 trace 不碰；属于还没结束的任务或对话的 trace 也不碰——主程序内存里没有 trace 与任务的对应关系时按「说不清」处理，整轮不清 trace；单次最多检查 500 个 trace，其余下次继续 | 诊断 |
| 导出文件 | `exports/` | CardFileOperations / CardFiles | 是，用户成果 | 不自动删除；设置页显示占用并提供「打开文件夹」 | 导出 |
| 导出暂存 | `.card-export-*` | CardFileOperations 导出期间的暂存目录 | 仅导出期间使用 | 导出结束后自行删除，本模块不碰 | 导出 |
| 朗读缓存 | `tts_cache/` | TtsCache | 是，朗读缓存 | 自带上限 50 MB，超过时清到 40 MB；本模块不碰 | 库 |
| 语音计时日志 | `voice-first-response.log`、`voice-first-response.log.1`、`voice-first-response.log.2`、`voice-first-response.log.3` | VoiceTrace | 否，只写入供人查看 | 保留最近四份，自己轮转，不自动清理 | 库 |
| 卡片渲染缓存 | `.cards-render/` | CardRepository | 是，程序生成的视图缓存 | 随个人库重建，不自动清理 | 库 |
| 任务账本与授权 | `native-runtime/workspace-bindings.sqlite3`、`native-runtime/ticket-grants.json`、`native-runtime/ticket-workspaces.json`、`native-runtime/superagent-beta/orchestrator.sqlite3`、`native-runtime/superagent-beta/orchestrator.sqlite3-wal`、`native-runtime/superagent-beta/orchestrator.sqlite3-shm` | DesktopSuperAgent / DesktopWorkspaces / 引擎 Store | 是，任务状态与授权 | 不自动清理 | 库 |
| 工作区运行目录 | `native-runtime/superagent-beta/workspace/`、`native-runtime/superagent-beta/orchestrator-work/`、`native-runtime/superagent-beta/work-artifacts/`、`native-runtime/command-staging/` | 工作区运行时、主会话和命令暂存 | 是 | 不自动清理 | 任务工作目录 |
| 任务工作目录 | `native-runtime/superagent-beta/work/`（其中每个 `ticket-*`、`<短名>-<编号>` 目录） | 任务执行目录（`ticketExecution`） | 是，未结束任务与交付核对读取 | 任务结束满 7 天、最新交付里有卡片且卡片仍在卡库里时移入 `retired/`，30 天后删除；未交付、未结束、未登记或卡片已不在库里的目录保留，并在设置页标出保留数量；数据目录旁的新任务工作根（`<数据目录名>-work`）不在数据目录内，本模块绝不触碰 | 任务工作目录 |
| 手机更新文件 | `updates/` | DesktopUpdateRoutes / 发布工具 | 是，手机读取更新 | 更新工具只保留最近两个版本；本模块不碰 | 库 |
| 目录锁 | `.reduction-desktop.lock` | DataDirectoryLock | 是，单实例互斥 | 不自动清理 | 库 |
| 清理状态与回执 | `.data-maintenance/` | DataDirectoryMaintenance | 是，读取第一次运行标记、上次清理时间和回执 | 不自动清理 | 库 |
| 待删除 | `retired/` | DataDirectoryMaintenance | 是，清理时检查并删除过期批次 | 每个批次带自己的 `.batch.json` 回执，记下移入时间；移入满 30 个日历天、之后本机又有至少 5 个不同的运行日，并且当前时间不早于上次记录的清理时间，三条都满足才删除；没有回执的批次不碰；第一次运行不删除任何内容 | 待删除 |
| 旧任务与计划 | `agent-runs.json`、`agent-runs.json.events/`、`agent-workflow.json`、`review-question.json` | 旧版任务、计划与事件数据，当前不再写入 | 否，无当前代码路径读取 | 启动后移入 `retired/`，30 天后删除 | 历史 |
| 旧聊天文件 | `chat_history.json`、`chat_history.json.cleared` | 旧版聊天 JSON，已迁入个人库 | 是，`OpenPersonalLibrary` 仅检查存在性以阻止误建空库 | 受保护，不清理：移走会让「旧个人资料存在时拒绝建空库」的护栏失效 | 历史 |
| 旧任务账本 | `harness.sqlite3`、`harness.sqlite3-wal`、`harness.sqlite3-shm` | 旧版任务账本，当前不再写入 | 否，无当前代码路径读取 | 启动后移入 `retired/`，30 天后删除 | 历史 |
| 旧个人资料文件 | `cards/`、`memos.json`、`appearance.json` | 旧版个人资料文件，已迁入个人库 | 是，`OpenPersonalLibrary` 仅检查存在性以阻止误建空库 | 受保护，不清理：移走会让「旧个人资料存在时拒绝建空库」的护栏失效 | 历史 |
| 旧回看与预览 | `review-recordings/`、`native-agent-runs/`、`.edge-chat-preview/`、`turn-replay/` | 旧版回看、运行记录和预览数据，当前不再写入 | 否，无当前代码路径读取 | 启动后移入 `retired/`，30 天后删除 | 历史 |
| 运行日志 | `logs/`、`desktop.log` | 桌面启动脚本写入后端输出 | 否，供人查看 | 不自动清理 | 诊断 |
| 未知 | 未在上表登记的文件或目录 | 未知 | 未知 | 不移动、不删除，清理时跳过；未计入六个占用分项 | — |

## 默认保留值

默认值只在一个地方修改：`DataDirectoryMaintenancePolicy`。下表是发布默认值，需要用户确认。

| 名称 | 默认值 | 依据 |
| --- | --- | --- |
| 旧版文件在 `retired/` 保留 | 30 天 | 给回退和误判留出一个月恢复窗口，之后才真正释放空间 |
| 迁移备份同类保留份数 | 2 份 | 最近两次升级出错时还能回到上一份，超过两份的旧备份很少再用 |
| 迁移备份最短保留天数 | 14 天 | 两周内刚做的升级备份即使已经超过两份也先保留 |
| `retired/` 删除期限 | 30 天 | 与旧版文件一致，第一次运行不执行删除 |
| 诊断 trace 最长保留 | 14 天 | 一次草稿保存就可能生成一个 trace，两周足够回查近期问题 |
| 诊断 trace 总量上限 | 500 MB | 单个 trace 通常很小，500 MB 能覆盖近期排障，同时把诊断目录限制在可预期大小；超出后从最旧的 trace 开始移入 `retired/` |
| 待删除批次最少后续运行日 | 5 个不同运行日 | 防系统时钟前跳或持续走错：批次回执记下移入时间，删除除了要过 30 个日历天，还要在本机再出现至少 5 个不同运行日，且当前时间不早于上次清理时间。一周开两次的人约 30 天后释放；一月开一次的人第 5 个月释放；两三天内反复启动或时钟一直偏快都凑不够 5 个运行日 |
| 单次清理时间上限 | 2 秒 | 大量诊断 trace 时一次只做一部分，下次启动继续，不拖慢启动 |
| 单次诊断 trace 检查上限 | 500 个 | 与时间上限一起兜底，最旧优先 |
| 已结束任务工作目录保留 | 7 天 | 任务结束后可能马上追问或继续修改，一周后且交付卡片还在才清理 |

## 清理状态机

```mermaid
stateDiagram-v2
    direction LR
    state "未初始化：还没有成功完成第一次清理" as Fresh
    state "已初始化：可以移入并删除超期待删除项" as Ready
    [*] --> Fresh
    Fresh --> Ready: DC01 第一次清理完成，只移入待删除项，不删除任何内容
    Fresh --> Ready: DC02 第一次清理没有可移入项，也写初始化状态和回执
    Fresh --> Fresh: DC03 第一次清理中途被杀死，重启后仍未初始化并继续未完成项
    Ready --> Ready: DC04 后续清理移入新到期项并删除超过 30 天的待删除批次
    Ready --> Ready: DC05 后续清理没有到期项，仍写一条回执并更新上次清理时间
    Ready --> Ready: DC06 后续清理中途被杀死，重启后跳过已完成项并继续剩余项
    Ready --> Ready: DC07 根外路径、符号链接、使用中文件或未登记文件被跳过，原样保留
    Ready --> Ready: DC08 点「现在清理」与启动后后台清理走同一条清理通路
    Fresh --> Fresh: DC09 个人库不健康（缺失、0 字节或正在恢复）时不执行任何清理，也不写状态或回执
    Ready --> Ready: DC10 系统时钟前跳时，待删除批次按自己的移入回执和后续成功清理天数判断，不整批删除
```

| 边 | 实际证据 |
| --- | --- |
| DC01 | 第一次清理后旧文件、迁移备份、到期诊断 trace、已交付任务目录出现在 `retired/<日期>/`；原路径消失；提前存在的超期 `retired/` 批次仍在；状态标记为已初始化；回执有类别、数量、字节，没有文件名或正文 |
| DC02 | 空数据目录第一次清理后生成状态文件和一条空动作回执，`lastCleanupAt` 更新 |
| DC03 | 子进程在移完第一项后被强制结束，退出码不是 0，状态文件仍不存在；下一次清理继续移完剩余项后才写入初始化状态 |
| DC04 | 第二次清理移入新到期项，并删除日期早于 30 天的 `retired/` 批次；未超期批次和未知文件保留 |
| DC05 | 后续没有可清理项时仍追加一条回执并更新 `lastCleanupAt`，已有状态不变 |
| DC06 | 已初始化的数据目录在清理中途被杀死后再次清理，已完成移动的项不重复移动，剩余项继续处理，最终回执和状态完整 |
| DC07 | 指向数据目录外的任务目录、符号链接、持有文件锁的备份和未登记文件在清理后仍在原处，外部目标字节未变，回执只记跳过数量 |
| DC08 | 设置页按钮调用与后台清理相同的清理入口，返回同结构回执并刷新数据占用和上次清理时间 |
| DC09 | 库文件缺失或 0 字节、或 `personal-library-recovery/` 存在时，清理返回 `library_unhealthy`，任何登记项和旧个人资料都在原处，状态与回执未写入，`openPersonalLibrary` 仍拒绝建空库 |
| DC10 | 时钟前跳 30 天以上、甚至此后一直走快时，刚移入的批次因移入之后的运行日不足 5 个而保留；满 5 个不同运行日才删除；当前时间早于上次记录的清理时间时整轮不删除，并记 `retired:clock_backwards`；没有 `.batch.json` 的 `retired/` 目录也保留 |

## 安全边界

- 只处理上表登记了规则的路径。未知文件和目录不移动、不删除。
- 每项在操作前核对真实路径仍在数据目录之内，路径本身和上级目录都不是符号链接；递归移动、统计和删除都不跟随目录里的链接。
- 个人库缺失、0 字节、正在恢复或完整性无法确认时，整次清理不运行。
- 清理开始前先确认自己仍持有这个数据目录的单实例租约（`.reduction-desktop.lock`，与主程序启动时取的是同一把）；没有有效租约就整次不跑，也不写任何回执。另一份程序仍占用数据目录时不会同时清理。
- 正在打开的个人库、目录锁、正在写入的诊断 trace、活动任务工作目录和无法取得独占锁的普通文件不碰；只读文件用共享锁探测，不会被永久当成「使用中」。
- 任务或卡片信息只读 WAL 模式的库；不是 WAL 时视为不可读，任务工作目录一律保留。
- `exports/` 不自动删除。设置页的「打开文件夹」只打开导出目录。
- 每次清理追加一条回执到 `.data-maintenance/receipts.jsonl`，只记时间、是否第一次、类别、数量、字节和跳过原因，不含文件名或内容。状态写在 `.data-maintenance/state.json`。
- 清理在启动完成 10 秒后的低优先级后台线程执行，不在 `Desktop` 构造和页面首次绘制之前扫描目录；设置页按钮只是调用同一个入口。这是依据代码路径的推断（`serverReady()` 才启动清理线程，线程先等 10 秒），**未在 Windows 实测首绘**。应用退出时先停清理线程并按线程句柄等它这一轮结束（最多 3 秒，覆盖它 2 秒的库忙等待），再关闭库；未完成的清理下次启动重新扫描。
- 单次清理有时间与数量上限，超出了下次继续；诊断只看目录时间和大小，不逐个解析 trace 内容。
- 设置页的占用统计异步获取、30 秒缓存，不阻塞页面。

### 大目录上的实测

合成目录：`diagnostics/v2/traces` 下 10,000 个 trace 目录、`diagnostics/v2/evidence` 下 1,000 个事件文件。用 `:app:desktop-host:test` 里的 `largeDirectoryStaysInsideTheRunBudget` 在同一台开发机上测得：

| 动作 | 耗时 | 说明 |
| --- | --- | --- |
| 设置页占用统计 `usage()` 首次调用 | 153 ms | 异步获取、30 秒缓存；页面不等它 |
| 后台清理一轮 `cleanup()` | 65 ms | 只 stat 目录，单轮最多检查 500 个 trace，其余下次继续 |

清理在 `serverReady()` 之后 10 秒才由低优先级后台线程启动，启动到首绘的路径上不包含这两项。这同样是依据代码路径的推断，未在 Windows 实测首绘；上面的数字是这项后台工作本身的开销，不是首绘耗时。

## 尚未验证

- **Windows 首绘实测**：上面的「清理不在首绘路径上」来自代码路径，未在 Windows 上实测启动到首绘的耗时。
- **退出时的 `-wal`/`-shm`**：清理中途的只读连接如果和退出撞上，可能让库关闭时的 `wal_checkpoint(TRUNCATE)` 返回 busy，`-wal`/`-shm` 留在个人库旁，「退出即单文件」退化。现在退出先停清理线程并等它这一轮结束再关库（见 `closeWaitsForTheRunningCleanupBeforeExit`），但 Windows 上的实际表现仍待观察：退出后检查个人库旁是否只剩 `personal.sqlite3`。
