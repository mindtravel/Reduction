# 标准测试与发版流程

要求发布一个版本时，先取得通过验收的源码候选，再用该候选准备目标渠道安装包。用户确认具体封存件后，上传并完整回读公网文件，最后安装本机桌面版。测试成功、公开发布成功和本机安装成功分别汇报。

这是 DeepSeek 和其他执行 Agent 共用的操作规范。日常调用统一使用仓库现有入口 `bash dev/release/release.sh`；底层 `channels.sh`、`channels.py` 继续负责冻结、签名、封存和发布事务。执行者无需再编写串联这些步骤的脚本。

```mermaid
flowchart LR
  Source[确认本次源码] ==> Internal[冻结并验证内部候选]
  Internal ==> Beta[准备并验收渠道安装包]
  Beta ==> Seal[候选封存]
  Seal ==> Approval[用户确认具体封存件]
  Approval ==> Public[上传与公网完整回读]
  Public ==> Install[本机安装与健康检查]
```

## 一次任务只固定一组发布身份

执行前明确渠道、版本和平台。本页默认 **beta、Android 与 Windows 双端**。`stable` 必须是用户明确指定的渠道；其 `prepare`、`promote` 使用相同规则，桌面安装另按该渠道安装说明执行。

1. 在发布机 WSL 的仓库根目录执行。先读 `git status --short`，核对当前改动都属于本次发布；保留他人的在途修改。根 README 若需同步，按仓库协作约定核对上游，不改写用户定稿。
2. 查看 `release.sh status`。成功记录来自本机回执；有未完成的内部冻结时，`internalPending` 列出候选、工作树、分支、阶段、原始与本次 PID、工作进程是否仍在运行、日志及本次回执路径。公网发布须另行回读。已有本次构建进程时继续观察原进程，不并行重开同一阶段。
3. 执行 `release.sh doctor` 核对本机工具和 beta 下载入口。环境来自 `dev/local/local.env` 和仓库固定工具链（`.venv`、`.tools/node`、JDK 17、Gradle 8.9、Android 35）；`doctor` 会运行 `dev/build/check-toolchain.sh`。不要把密钥、令牌或整份环境打印到日志。
4. 从本次成功内部构建的结果取得完整 `candidate` 摘要，记录候选、源码身份和证据位置。后面的 `prepare` 和 `promote` 都显式传入这个摘要，不依赖可能变化的 `latest`。

内部进程在冻结检查点落盘后异常中断，从相同工作树和分支再次执行内部构建会重新验算候选清单与归档，并从该冻结件重新执行构建。后续工作树改动留给下一候选。正常门禁失败仍按失败回执和退避规则处理。每次尝试的阶段、进程和 Gradle 日志保存在私有状态目录的 `internal/build-runs/<摘要>/<尝试>/`，成功候选的 `buildRun` 指向对应回执。未经观察的中断退出码保存为 `null`。

后台运行直接调用同一入口。`bash dev/release/release.sh background internal` 与 `bash dev/release/release.sh background prepare beta X.Y.Z --candidate SHA256` 向发布机现有 systemd 用户管理器提交一次性服务，返回 unit 名。同一 checkout 和同一参数的活动 unit 会被复用；提交成功只表明管理器接单。服务使用固定 checkout 和其中的 `dev/local/local.env`，不会拷贝调用终端的临时密钥。一次性服务不需要启用轮询 timer。发布确认与安装继续走各自原有入口。

前台和后台 prepare 使用相同的私有回执。`release.sh status` 中的 `prepareRuns` 展示各渠道最近一次 prepare；`release.sh status prepare beta X.Y.Z --candidate SHA256` 可查指定候选，即使渠道后来处理了其它版本。每次尝试在 `prepare-runs/<渠道>/<版本>/<摘要>/<runId>/` 保存 `run.json`、`phase.json` 和独立 stdout、stderr 日志。记录包含原始与本次 worker PID、启动身份、监督 PID、unit、阶段和退出码；成功时附 seal、产物和已有验收回执的摘要。

中断后按相同渠道、版本、候选重新提交 prepare。若监督进程已退出而 worker 仍在运行，继续查看该 run；它仍持有准入锁。两者均消失且没有 wait 回执时退出码保留 null。新尝试从该候选的冻结归档重新准备，或在封存已原子落盘时核对现代 seal 声明的产物字节并复用。中断尝试若留下临时目录，路径记录于其阶段回执，不作新的候选输入。

内部冻结包含符合源码归档规则的未提交改动。Git 已推送、工作树测试已通过，都不能单独证明某个候选包含这些改动。冻结后再修改源码不会进入原候选；需要发布新改动时重新取得候选，不改旧封存件。

## 固定调用顺序

下表中的 `X.Y.Z` 和 `CANDIDATE_SHA256` 是模板参数，执行时分别替换为本次明确版本和 64 位小写十六进制候选摘要。参数缺失或非法时，入口应在外部操作前拒绝。

| 阶段 | 固定命令 | 完成依据 |
| --- | --- | --- |
| 查看记录 | `bash dev/release/release.sh status` | 已有渠道与内部候选记录；不启动构建 |
| 环境预检 | `bash dev/release/release.sh doctor` | 预检退出码为 0 |
| 内部候选 | `bash dev/release/release.sh internal` | 进程成功退出，返回有效 candidate，且对应 `candidate.json` 和验收回执存在 |
| 渠道准备 | `bash dev/release/release.sh prepare beta X.Y.Z --candidate CANDIDATE_SHA256` | 成功生成原版本目录的 `seal.json`，候选、渠道、版本和各产物摘要匹配 |
| 公开发布 | `bash dev/release/release.sh promote beta X.Y.Z --candidate CANDIDATE_SHA256` | 原封存件经桌面确认、上传及完整公网回读，生成匹配的 `verified.json` |
| 清单复核 | `bash dev/release/release.sh verify beta X.Y.Z` | 当前公网清单字节摘要及版本、构建号、APK 摘要与 seal 一致 |
| 本机安装 | `bash dev/release/release.sh install beta X.Y.Z` | seal 与发布回执匹配、ZIP 摘要正确，安装程序和本机健康检查均成功 |

`release.sh release beta X.Y.Z --candidate CANDIDATE_SHA256` 可串行调用准备、发布、清单复核和本机安装。**它使用指定的已有内部候选，不先构建当前工作树。** 需要逐阶段汇报或恢复中断时使用上表的独立命令。

存在本地安装但未公开的较高 Android 构建号时，准备阶段可附加 `--minimum-version-code N`；这个值必须来自实际安装身份。它不会改写已有 seal，不能靠手改构建号修复身份不匹配。

不要把 `verify` 的清单复核称为安装包完整验收；完整制品回读由 `promote` 负责。公开清单的字段以[发布协议](../../../dev/release/release_protocol.py)为准，渠道身份来自 seal 和目标地址，不要求公开 Android 清单携带 `channel`。

安装入口先核对目标版本的 seal、`verified.json` 和 ZIP SHA-256，再执行包内安装程序。安装失败后即使恢复程序成功回到旧版，也必须继续报告本次安装失败；不能仅因旧版后端能响应就宣称升级成功。入口健康检查只证明本机后端可响应，不代表已完成全部真实设备功能验收。

## 哪个阶段负责哪些测试

| 验证对象 | 负责入口 | 使用方式 |
| --- | --- | --- |
| 开发中的具体修复 | 所属模块的定向测试 | 编辑后先定位并修好失败，不把每个定向测试当作独立发布阶段 |
| 冻结的开发候选 | `internal` | 包含 `:verifyRelease`、内部 Android APK、桌面分发、quick UI、前端旅程及内部 Windows 包验收 |
| 最终渠道安装包 | `prepare` | 当前实现再次调用 `:verifyRelease`，另做真实 DeepSeek 并发验收、beta 单测/lint、发行签名、补丁及该版 Windows 包验收 |
| 已公开的同一封存件 | `promote` | 检查授权、不可变产物、渠道切换和公网实际下载字节，不重新执行源码测试 |
| 用户本机安装 | `install` | 安装封存 ZIP 并执行健康检查，不重新构建安装包 |

独立执行 `:verifyRelease` 可用于开发排障，但**不是每次 `internal` 前固定追加的一步**。quick UI 与真实前端旅程覆盖不同观察，不能只凭名称相近删掉其中一个。

渠道准备需要显式指定授权的 OpenCode `auth.json` 绝对路径（`REDUCTION_TEST_DEEPSEEK_AUTH_FILE`），或给真实验收进程提供 `DEEPSEEK_API_KEY`。普通编译和离线回归清除这两项环境变量。选定 OpenCode 文件后，实际联网进程只接受其中 `deepseek` 的 `type=api` 和非空 `key`；文件无效会中止。冻结源码的桌面测试使用官方 DeepSeek API，把一条合成需求送到指定工作区，核对两个子 Agent 实际完成的 HTTP 请求是否重叠，并读回工作区文件和原对话。缺少凭据、执行失败或缺少通过回执都会阻止封存。成功的回执随渠道产物保存在 `superagent-deepseek-concurrency.json`。公开切换前会核对该回执与封存摘要，尚未发布且早于此门禁的旧封存件需要重新准备候选。可单独运行 `bash gradlew :dev:checks:integration:desktop-windows:runSuperAgentDeepSeekConcurrency` 排查。

目前 internal 与渠道 prepare 仍各有一次完整验证入口。这是现有构建链的边界，不表示所有 Gradle 任务都从头执行；有效缓存命中仍可使用。内部包与 beta 包的渠道、版本和字节也不同，不能把内部包回执直接当成 beta 包验收。通用验证证明的复用属于[发布性能计划](release-performance-plan.md)，在实现并验证之前不得自行加 skip、删测试或伪造回执。本规范减少入口外的重复调用，保留已有门禁。

每次 `verifyRelease` 都从 Assistant 发出「@Knowledge 调查 Orca 这个 AI workflow 项目」。它用隔离的 Knowledge 目录和固定的本地项目资料，核对原消息登记、真实 Shell 启动、原目录读取、报告生成、进程退出及原对话交付。同时检查大文件仍可从 `/workspace` 读取且未出现在 `/input`，并验证私有文件保持屏蔽。由 `:dev:checks:integration:desktop-windows:verifySuperAgentDesktopEntry` 校验回执。

## 失败后从哪里继续

| 当前事实 | 下一步 |
| --- | --- |
| 原进程仍在运行 | 继续观察原进程的退出结果和日志；不得将暂时无输出当成失败重启 |
| internal 返回 `retry-later` | 记录 `retryAt` 并等待；即使退出码为 0，也不算取得了本次候选 |
| internal 的测试、UI 或封包失败 | 保留失败日志，定向修复；当前实现会清理临时构建树，下一次 internal 重新准备。不得声称能从任意失败步骤原地续跑 |
| 源码已改变 | 明确生成新候选；旧候选和旧回执继续保留，不混用 |
| prepare 失败，尚无 seal | 定位失败后用同版本、同候选重试；没有完整 seal 就不能 promote |
| 已有 seal，候选或渠道不匹配 | 停止并核对本次发布身份。已有版本不可换字节，需要新的发布意图和版本 |
| promote 上传或首次公网回读中断 | 重跑原版本、原候选的 promote。复用原 seal；已切换则继续回读，尚需写入渠道时沿用现有桌面确认规则 |
| `verified.json` 已成功生成，但安装失败 | 报告“已发布、本机安装未完成”，只重试同版 install；不再整段 release 或重新构建 |
| 线上基线变化、摘要不匹配、缺失验收 | 保留原证据并报告具体冲突；不改旧 seal、批准文件或测试条件来继续 |

`promote` 在已存在且匹配 seal 时复用封存件，不再构建；主动再次调用已经完成的 promote 会重新公网核验，所以无复核需求时直接进入下一阶段。

## 给 DeepSeek 的执行约定

读取本页，按固定入口运行已经授权的阶段。保存原命令的进程句柄、退出码和日志位置；长时间构建继续跟踪原执行，不靠反复发起新命令判断进度。按候选身份归属测试结果，不把其它工作树或其它包的 PASS 混入本次汇报。

日常执行不生成新的发布包装脚本，不复制发布协议到一次性 Python/PowerShell 命令，不直接改公网指针。已有入口不能完成的情况先定位到负责模块并报告；需要修入口时，修改现有实现并运行隔离回归。不得让执行 Agent 在临近发布时临时重新设计流程。

桌面确认是现有发布器对具体 seal 的最后确认步骤。先完成全部候选准备，再向用户说明窗口列出的版本、渠道和候选；不伪造 `approved.json` 或替用户点击确认。

阶段状态必须根据实际证据汇报：

```text
目标：渠道 / 版本 / 平台
候选：candidate / sourceVersion
当前阶段：运行中、失败或完成；原进程及日志位置
验证：对应候选已完成的检查；缓存、未执行和失败分别说明
封存：seal 路径与 APK、ZIP 摘要
发布：未开始 / 待确认 / 公网回读中 / 已验证；verified.json 路径
安装：未开始 / 失败 / 入口健康检查通过
下一步：唯一需要执行的原阶段命令
```

## 维护与验证

入口参数、候选传递与清单复核由[入口回归](../../../dev/release/test_release_entry.py)验证；冻结、签名、双端验收、路由与发布事务继续由各自现有测试负责。回归使用临时目录和受控替身，不执行真实发布或安装。

改动流程时同步本页、入口和对应回归。入口的定向检查为 `python3 -m unittest discover -s dev/release -p 'test_release_entry.py'`。发布机用户管理器的隔离回归为 `REDUCTION_TEST_USER_SYSTEMD=1 python3 -m unittest discover -s dev/release -p 'test_prepare_run.py'`；该用例只启动临时夹具 checkout 的一次性用户服务。整套发布回归需要先按[下载隔离验证](release-downloads.md#隔离验证)设置 `REDUCTION_TEST_CADDY`，并等待其它 Windows 候选验收退出，再运行 `python3 -m unittest discover -s dev/release -p 'test_*.py'`。原生工具链用例会取得同一验收锁，不能与在途发布同时启动后又把等待误报为测试失败。

缺少 Caddy、Windows 或验收锁仍被占用时，明确记录受限的检查项；不能报告整套通过。文档按[网页预览与检查](../README.md#检查文档)验证。测试应证明缺少候选、候选漂移、错误清单和阶段失败不能被报告成成功。
