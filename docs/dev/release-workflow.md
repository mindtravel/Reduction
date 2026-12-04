# 标准测试与发版流程

发布一个版本时，先取得通过验收的源码候选，再用同一候选准备目标渠道安装包。用户确认具体封存件后，上传并完整回读公网文件，最后安装本机桌面版。测试成功、公开发布成功和本机安装成功分别汇报。

日常调用统一使用仓库现有入口 `bash dev/release/release.sh`；底层脚本继续负责冻结、签名、封存和发布事务。执行者不再编写串联这些步骤的包装脚本。

发布渠道新版本用一条不提问的命令：

```bash
bash dev/release/release.sh ship CHANNEL VERSION
```

它依次执行 `doctor`、`internal`、`prepare`、`promote`、`verify`、`install`。`internal` 生成的候选摘要自动传给 `prepare`，不需要手写 `--candidate`。某个阶段的回执已经存在且与当前输入一致时，命令跳过该阶段并用一行说明。失败时只输出一行：阶段、原因和恢复命令；修复后重跑同一条 `ship` 就从失败阶段继续。除 `promote` 已有的桌面确认窗口外，`ship` 不会询问其他问题。

```mermaid
flowchart LR
  Source[确认本次源码] ==> Internal[冻结并验证内部候选]
  Internal ==> Beta[准备并验收渠道安装包]
  Beta ==> Seal[候选封存]
  Seal ==> Approval[用户确认具体封存件]
  Approval ==> Public[上传与公网完整回读]
  Public ==> Install[本机安装与健康检查]
```

## Trial、Beta 与 Stable

`trial` 是用户主动试用的实验通道，`beta` 是日常使用的稳定通道，`stable` 是正式通道。trial 与 beta 各自有独立清单目录：`trial/manifest.json` 与 `beta/manifest.json` 并列，stable 继续使用根目录的 `manifest.json`。trial 出现故障不会改动 beta 的地址、封存或公开指针。

trial 的构建、封存、清单复核和本机安装复用与 beta 相同的入口，只把渠道名换成 `trial`：

```bash
bash dev/release/release.sh prepare trial X.Y.Z --candidate CANDIDATE_SHA256
bash dev/release/release.sh promote trial X.Y.Z --candidate CANDIDATE_SHA256
bash dev/release/release.sh verify trial X.Y.Z
bash dev/release/release.sh install trial X.Y.Z
```

trial 首次发布时允许清单真实返回 404，并从空基线开始，和 beta 一样；stable 仍然必须有自己的 HTTPS 基线。Android 的 trial 安装包使用 `.trial` 后缀和 `trial/manifest.json` 内嵌地址，Windows 包也记录 `channel=trial` 并使用独立的安装目录和默认端口。

### 从 trial 提升到 beta 的 soak 门禁

trial 封存时在 `seal.json` 写入 UTC 时间戳 `sealedAt`。当待提升的 beta 候选与某个 trial 封存使用同一版本和候选摘要时，发布器要求：

1. 该 trial 封存已至少经过配置的 soak 时长；
2. 它仍是当前最新的 trial 候选，没有被更高构建号的 trial 封存替换。

不满足时 `promote` 在请求桌面确认和任何公网写入之前拒绝。默认 soak 为 **24 小时**，可对单次调用显式覆盖：

```bash
bash dev/release/release.sh promote beta X.Y.Z --candidate CANDIDATE_SHA256 --soak-hours 48
```

也可以设置 `REDUCTION_TRIAL_SOAK_HOURS`（支持小数，例如 `1.5`）。显式 `--soak-hours` 优先于环境变量，环境变量优先于默认值。`prepare` 阶段只记录封存时间，soak 门禁在提升到 beta 时执行。

trial 的 `versionCode` 在所有公开通道中保持唯一：为 trial 分配新构建号时会跳过 beta/stable 已占用的编号，向 beta 提升时也会拒绝另一通道已经使用相同构建号的候选。既有 beta 与 stable 的通道内分配规则和原有地址保持不变。

## 一次任务只固定一组发布身份

执行前明确渠道、版本和平台。默认 **beta、Android 与 Windows 双端**。`stable` 必须是用户明确指定的渠道；其准备和发布使用相同规则，桌面安装另按该渠道说明执行。

1. 在发布机 WSL 的仓库根目录执行。先读 `git status --short`，核对当前改动都属于本次发布；保留他人的在途修改。根 README 由用户定稿，不为发版改写。
2. 查看 `release.sh status`。成功记录来自本机回执；有未完成的内部冻结时，记录候选、工作树、阶段、进程和日志。已有本阶段进程时继续观察原进程，不并行重开同一阶段。
3. 执行 `release.sh doctor` 核对本机工具和下载入口。环境来自 `dev/local/local.env` 和仓库固定工具链。不要把密钥、令牌或整份环境打印到日志。
4. 从成功的内部构建结果取得完整候选摘要，记录候选、源码身份和证据位置。后面的准备和发布都显式传入这个摘要，不依赖可能变化的 `latest`。

发布工具的位置由统一契约解析：已提交的 `dev/release/requirements.env` 列出变量，机器相关的 `dev/local/requirements.env`（已忽略）覆盖模板，进程环境变量优先；可推导的 WSL 路径在值为空时通过 `cmd.exe`/`wslpath` 得到。`release.sh` 在 `doctor`、`internal`、`prepare`、`promote`、`verify`、`install` 和 `background` 开始时统一校验，打印一行 `env: N values, M from local`，缺少必需值会在任何构建前一次性列出。

后台运行调用同一入口的 `background` 子命令，向发布机现有用户服务管理器提交一次性服务。提交成功只表明管理器接单；服务使用固定 checkout 和其中的环境文件，不拷贝终端的临时密钥。

内部冻结包含符合源码归档规则的未提交改动。Git 已推送、工作树检查已通过，都不能单独证明某个候选包含这些改动。冻结后再修改源码不会进入原候选；需要发布新改动时重新取得候选，不改旧封存件。

## 固定调用顺序

下表中的 `X.Y.Z` 和 `CANDIDATE_SHA256` 是模板参数，执行时替换为本次明确版本和 64 位小写十六进制候选摘要。参数缺失或非法时，入口在外部操作前拒绝。

| 阶段 | 固定命令 | 完成依据 |
| --- | --- | --- |
| 一键发布 | `bash dev/release/release.sh ship beta X.Y.Z` | 依次完成下列阶段；匹配的回执被跳过，失败时给出一行恢复命令 |
| 查看记录 | `bash dev/release/release.sh status` | 已有渠道与内部候选记录；不启动构建 |
| 环境预检 | `bash dev/release/release.sh doctor` | 预检退出码为 0 |
| 内部候选 | `bash dev/release/release.sh internal` | 进程成功退出，返回有效候选，且对应候选记录和验收回执存在 |
| 渠道准备 | `bash dev/release/release.sh prepare beta X.Y.Z --candidate CANDIDATE_SHA256` | 生成原版本目录的封存记录，候选、渠道、版本和各产物摘要匹配；已有通过的真实联网回执会随候选保存，没有则记录未运行 |
| 公开发布 | `bash dev/release/release.sh promote beta X.Y.Z --candidate CANDIDATE_SHA256` | 原封存件经桌面确认、上传及完整公网回读，生成匹配的验证回执 |
| 清单复核 | `bash dev/release/release.sh verify beta X.Y.Z` | 当前公网清单字节摘要及版本、构建号、APK 摘要与封存一致 |
| 本机安装 | `bash dev/release/release.sh install beta X.Y.Z` | 封存与发布回执匹配、ZIP 摘要正确，安装程序和本机健康检查均成功 |

`release.sh ship beta X.Y.Z` 先冻结当前源码并自动取得候选，适合从源码直接发版。`release.sh release beta X.Y.Z --candidate CANDIDATE_SHA256` 可串行调用准备、发布、清单复核和本机安装，使用指定的已有内部候选，不先构建当前工作树。需要逐阶段汇报或恢复中断时使用独立命令。

存在本地安装但未公开的较高 Android 构建号时，准备阶段可附加 `--minimum-version-code N`；该值必须来自实际安装身份。它不会改写已有封存件，不能靠手改构建号修复身份不匹配。

不要把 `verify` 的清单复核称为安装包完整验收；完整制品回读由 `promote` 负责。安装入口先核对目标版本的封存、验证回执和 ZIP 摘要，再执行包内安装程序。安装失败后即使恢复程序成功回到旧版，也必须继续报告本次安装失败。入口健康检查只证明本机后端可响应，不代表全部真实设备功能验收。

## 哪个阶段负责哪些检查

| 验证对象 | 负责入口 | 使用方式 |
| --- | --- | --- |
| 开发中的具体修复 | 所属模块的定向检查 | 编辑后先定位并修好失败，不把每个定向检查当作独立发布阶段 |
| 冻结的开发候选 | `internal` | 包含根发布门禁、Android APK、桌面分发、快速界面检查、前端旅程及内部 Windows 包验收 |
| 最终渠道安装包 | `prepare` | 复用该候选在 `internal` 已通过的源码门禁，不再重跑；另做 beta 检查和签名、补丁及该版 Windows 包验收；已有通过的真实联网回执随候选保存，不作为封存条件 |
| 已公开的同一封存件 | `promote` | 检查授权、不可变产物、渠道切换和公网实际下载字节，不重新执行源码检查 |
| 用户本机安装 | `install` | 安装封存 ZIP 并执行健康检查，不重新构建安装包 |

独立执行根发布门禁可用于开发排障，但不是每次内部构建前固定追加的一步。快速界面检查和真实前端旅程覆盖不同观察，不能只凭名称相近删掉其中一个。

根门禁只保留同一源码能重复得到同一结论的检查。依赖真实模型、外部网络或本机负载的观测不参与封存判断：真实 DeepSeek 回执按上文单独记录；桌面启动耗时和 CARD 浏览器耗时改为显式性能任务，仍可运行，但不再阻塞发布。

Windows 候选验收按 CARD01、GESTURE01、CAPTURE01、INSTALL01/02、BUILD01、LIBRARY01、RELAY01、SHELL01、REPLY01 逐项运行。每个检查在自己的进程和临时目录里执行，并自行取得验收互斥锁；成功回执按包摘要、源码版本和所执行脚本的字节存入内容寻址的回执库，同一 ZIP 与同一组脚本已经通过的检查不会重跑。中断或单项失败后运行 `python3 dev/release/windows_checks.py run --failed`，只补跑缺少有效回执的检查并保留其余结果；需要暂时回到旧的一次性入口时设置 `REDUCTION_WINDOWS_CHECKS=monolithic`。

真实联网模型验收是可选证据，不在阻塞路径。需要观察时，显式指定授权的 OpenCode `auth.json` 绝对路径（`REDUCTION_TEST_DEEPSEEK_AUTH_FILE`），或给验收进程提供 `DEEPSEEK_API_KEY`，再单独运行 `bash gradlew :dev:checks:integration:desktop-windows:runSuperAgentDeepSeekConcurrency`。普通编译和离线回归清除这两项环境变量。选定文件后，实际联网进程只接受其中 `deepseek` 的 `type=api` 和非空 `key`；文件无效会中止该次验收。

真实联网模型验收统一使用官方 DeepSeek 的 `deepseek-flash`，只向 `https://api.deepseek.com/chat/completions` 发送真实请求。冻结源码的桌面检查把一条合成需求送到指定工作区，核对两个子 Agent 实际完成的 HTTP 请求是否重叠，并读回工作区文件和原对话。通过的回执如果已经存在于当前源码的构建报告，`prepare` 会复制到候选并记录 `liveAcceptance: "passed"` 和回执摘要；不存在时记录 `liveAcceptance: "not-run"`，仍然可以封存。封存或提升时，只要携带了回执摘要，就继续校验对应字节。

因此，阻塞发布的只有可重复检查：冻结源码上的 `:verifyRelease`、Android 签名/补丁和包身份、冻结源码的 Windows 包验收、渠道基线与构建号冲突、桌面确认、公网完整回读和本机安装健康检查。缺少凭据、模型验收失败或没有回执都不再阻止发布。

同一候选的源码门禁只在 `internal` 执行一次。`prepare` 先核对内部候选回执的候选、`sourceVersion`、`sourceTarSha256` 和已通过的 `:verifyRelease` 结论，再从同一冻结源码重建渠道专属产物；回执缺失或不匹配会在任何构建前拒绝。内部包与 beta 包的渠道、版本和字节不同，不能把内部包回执当成 beta 包验收。不得自行加 skip、删检查或伪造回执。

## 失败后从哪里继续

| 当前事实 | 下一步 |
| --- | --- |
| 原进程仍在运行 | 继续观察原进程的退出结果和日志；不把暂时无输出当成失败重启 |
| ship 在任一阶段失败 | 读取唯一一行恢复提示，修复后用同一条 `ship` 命令继续；已匹配回执的阶段会跳过 |
| 内部构建失败 | 读取 `status` 的 `lastFailure`、失败证据和下一步命令；修复后立即用同候选重试，不等待冷却 |
| 内部构建的检查、界面或封包失败 | 保留失败日志和已完成阶段；修正外部条件后用同候选重试，从失败阶段继续。源码改变会生成新候选并从新源码重新准备 |
| 源码已改变 | 明确生成新候选；旧候选和旧回执继续保留，不混用 |
| 准备失败，尚无封存 | 定位失败后用同版本、同候选重试；没有完整封存就不能发布 |
| 已有封存，候选或渠道不匹配 | 停止并核对本次发布身份。已有版本不可换字节，需要新的发布意图和版本 |
| 发布上传或首次公网回读中断 | 重跑原版本、原候选的发布。复用原封存；已切换则继续回读，尚需写入渠道时沿用现有桌面确认规则 |
| 验证回执已生成，但安装失败 | 报告“已发布、本机安装未完成”，只重试同版安装；不重新构建 |
| 线上基线变化、摘要不匹配、缺失验收 | 保留原证据并报告具体冲突；不改旧封存、批准文件或检查条件来继续 |

发布在已有且匹配封存时复用封存件，不再构建；主动再次调用已经完成的发布阶段会重新公网核验，所以无复核需求时直接进入下一阶段。

## 清理发布状态

内部候选、失败构建和旧日志会一直留在 `~/.local/state/reduction/channels`。先运行不删除的预演，确认它列出的路径和字节数：

```bash
bash dev/release/release.sh prune
```

确认后再显式加 `--apply`：

```bash
bash dev/release/release.sh prune --apply
```

预演和实际删除共用同一份计划。永久保留：任何渠道、任何版本 `seal.json` 命名的候选；`internal/latest.json` 命名的候选；带 `verified.json` 的已发布版本目录；锁文件；按 `candidate.json` 修改时间最新的 3 个内部候选；24 小时内出现的路径；`superseded/`。删除旧候选时，同候选的 `build-runs/`、`frontend-evidence/` 一起删除。只有候选未被 live `.frozen-*/stage.json` 命名时，才删除对应的 `.resume-*`；渠道 `failures/` 和 `internal-validation-*.log` 只删除超过 14 天的部分。

正在发布时入口直接拒绝：它会对 `internal/.build.lock` 和各渠道锁做同样的非阻塞 flock，任意一把锁被持有就列出锁名并退出，不删除任何路径。所有计划路径先解析再检查，符号链接或解析到状态目录之外的路径一律拒绝。删除沿用仓库现有做法：先改名为 `.retired-prune-*`，fsync 父目录，再移除。不要在有发布运行时执行 `--apply`，也不要在真实状态目录上试验删除。

隔离回归使用临时状态树，覆盖封存、最新、已发布、最新三个、24 小时、失败日志、live/stale resume、被持有锁和符号链接：

```bash
cd dev/release && python3 -m unittest test_state_retention
```

## 给执行 Agent 的约定

读取本页，按固定入口运行已经授权的阶段。保存原命令的进程句柄、退出码和日志位置；长时间构建继续跟踪原执行，不靠反复发起新命令判断进度。按候选身份归属检查结果，不把其它工作树或其它包的通过结果混入本次汇报。

不要生成新的发布包装脚本，不复制发布协议到一次性命令，不直接改公网指针。已有入口不能完成时先定位到负责模块并报告；需要修入口时修改现有实现并运行隔离回归。不得在临近发布时临时重新设计流程。

桌面确认是发布器对具体封存件的最后确认步骤。先完成全部候选准备，再向用户说明窗口列出的版本、渠道和候选；不伪造批准记录或替用户点击确认。

阶段状态必须根据实际证据汇报：

```text
目标：渠道 / 版本 / 平台
候选：candidate / sourceVersion
当前阶段：运行中、失败或完成；原进程及日志位置
验证：对应候选已完成的检查；缓存、未执行和失败分别说明
封存：路径与安装包摘要
发布：未开始 / 待确认 / 公网回读中 / 已验证；验证回执路径
安装：未开始 / 失败 / 入口健康检查通过
下一步：唯一需要执行的原阶段命令
```

## 维护

改动流程时同步本页、入口和对应回归。入口回归使用临时目录和受控替身，不执行真实发布或安装。缺少 Caddy、Windows 或验收锁仍被占用时，明确记录受限的检查项；不能报告整套通过。

文档按 [文档约定](documentation.md) 检查相对链接和模块归属；测试按 [测试约定](testing.md) 与源码一起演化。
