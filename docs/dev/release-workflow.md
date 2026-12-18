# 标准测试与发版流程

发布一个版本时，先取得通过验收的源码候选，再用同一候选准备目标渠道安装包。然后在本次发布机上装好这个封存包并确认启动的是这一版，并把这一版的手机文件放进电脑的更新目录。测试成功和本机安装成功分别汇报；到这里发布就结束了。

日常改代码先走[迭代内环](iteration.md)：只测试改动模块和依赖方，并从源码启动桌面；需要完整门禁或渠道包时再回到本页。

做完一个任务分支、还没合并时，先运行合并前检查。它不打包、不安装，把原本要等打包和门禁才知道的失败提前指出来；通过或失败的结果和原因都要贴进交接记录，失败时按输出修好再重跑：

```bash
bash dev/release/release.sh early-checks
bash dev/release/release.sh early-checks --base beta
```

约定：改动落在哪个 Gradle 模块，就运行该模块在 `:verifyRelease` 任务图里的全部验证任务（由 Gradle 模型现场导出，不另抄门禁清单）；这些模块门禁走普通任务构建的共享位，不独占全机构建。改到前端资源时运行 `dev/release/stages.json` 里的快速界面和安装包 HTTP 两个门禁任务；改到文档时运行布局、文档与发布流程检查。Windows 包检查里不依赖完整安装包的六项（CARD01、GESTURE01、CAPTURE01、INSTALL01、WORKSPACEHOST01、REPLY01）在本机编译桌宠和辅助程序，用隔离目录和本地分发目录实际运行，并占用现有验收互斥锁；SHELL01 仍需要完整包里的 Python 与 Git 运行时，留在打包阶段。反射调用（例如回复框的 `ShowReply`）和文档状态图都由真实检查执行，不靠按名称或正则比对签名。

日常调用统一使用仓库现有入口 `bash dev/release/release.sh`；底层脚本继续负责冻结、签名、封存和本机安装事务。执行者不再编写串联这些步骤的包装脚本。

发布渠道新版本用一条不提问的命令：

```bash
bash dev/release/release.sh ship CHANNEL VERSION
```

它依次执行 `doctor`、`internal`、`prepare`、`install`，到本机安装和手机文件放置成功就结束。`internal` 生成的候选摘要自动传给 `prepare`，不需要手写 `--candidate`。某个阶段的回执已经存在且与当前输入一致时，命令跳过该阶段并用一行说明。失败时只输出一行：阶段、原因和恢复命令；修复后重跑同一条 `ship` 就从失败阶段继续。`install` 失败时不会改动更新目录里的清单。`ship` 不会询问任何问题。

## 从 Windows 启动构建

在仓库根目录的 PowerShell 运行 `wsl.exe -e bash dev/release/release.sh try` 即可试装本机 Beta。只核对环境用 `wsl.exe -e bash dev/release/release.sh doctor beta`。进入 WSL 后使用下文的 Bash 命令即可。

从 PowerShell 7 或编辑器启动 WSL 时，Windows PowerShell 5.1 可能继承不兼容的模块路径。发布入口、隔离构建和独立验收通过同一个环境函数清空传入 Windows 子进程的 `PSModulePath`，由目标 PowerShell 加载自己的模块，保留其他转发项。不改用户和系统环境。预检在解析脚本前用 `Get-FileHash` 实算 SHA-256，缺少命令时直接报告，不等到 Windows 打包后才发现。

## Windows 旧程序包回收

装好新版、电脑确认它正在运行、手机更新文件也放好之后，才检查旧程序包。保留当前版和本机上一个封存版。即使两次正式安装之间试装了好几次，试装也不会挤掉这个回退位置。回装旧版时额外保留较新的封存版。

```mermaid
stateDiagram-v2
  state "检查旧包" as Inspect
  state "保持原样" as Kept
  state "待回收" as Eligible
  state "已回收" as Removed
  state "已告警" as Warned
  [*] --> Inspect
  Inspect --> Kept: WR01 受保护或归属不明
  Inspect --> Eligible: WR02 旧包归属已确认
  Eligible --> Removed: WR03 校验通过并移除
  Eligible --> Warned: WR04 校验或移除失败
  Kept --> [*]
  Removed --> [*]
  Warned --> [*]
```

按同一渠道的封存和快速候选回执核对发布 ID、清单摘要，按封存构建号选回退版本。持有安装锁时再次检查安装记录。待恢复、正在运行、没有可靠回执或不属于本渠道的包原样保留。旧包须通过完整文件校验，配套修复 ZIP 如存在也须通过校验。遇到链接、额外文件或校验失败，告警并跳过。只处理当前安装目录下的 `bundles` 与 `repair-cache`，不动个人库、更新目录和发布归档。回收异常不改变安装结果。

隔离验收运行 `node --test dev/checks/dev/release/windows-retention.test.mjs`，以旧程序目录和对应修复包的实际存留情况验证 WR01–WR04。

## 先装本机、再跑门禁（试装）

有时你更想先用上这次改动的桌面版，再等完整门禁的结论。运行：

```bash
bash dev/release/release.sh try
```

它先用 `quick --desktop-only --channel beta --defer-checks` 从当前源码构建可安装的桌面快速候选：冻结源码，先跑[跨端测试](#跨端测试)，再编译桌面分发、生成页面资源和 Windows 安装包，但**不**在安装前跑界面检查（快速界面与安装包 HTTP）和 Windows 真机检查，也不跑 `:verifyRelease`。Beta 的格式兼容检查（CH04，“Stable 必须读得了这版写的东西”）照旧在安装前执行，不通过就不装。安装成功后立刻打印“预览已装好，可以测了”；随后在同一次命令里补跑全部检查：界面检查、Windows 真机检查，以及在同一份冻结源码上的 `:verifyRelease`，并把三组结果和日志路径写回这次试装的回执 `~/.local/state/reduction/channels/beta/try.json`。快速安装**不**产生封存、**不**写 `<DataDir>/updates/`，`prepare`、`ship` 和手机更新文件仍然只接受跑过门禁并封存的候选；`ship`/`internal` 不会把试装回执当作封存证据，同一份源码仍要重新取得界面检查、Windows 真机检查和 `:verifyRelease` 的通过证据，试装检查失败的候选不会被封存。

安装前只做源码冻结、跨端测试、Gradle 桌面构建、Windows 打包和安装；在这台机器上实测，冻结源码的 `source.archive` 原来约 97 秒，现在逐文件并行读取且保留全部内容校验，降到约 15–25 秒（其余构建和安装阶段不变）。安装后的界面检查与 Windows 真机检查并行运行，之后运行 `:verifyRelease`；结束时打印 doctor、quick、install、frontend、windows、gate 的壁钟耗时表和分阶段耗时。Windows 检查里 CARD01、GESTURE01、CAPTURE01、INSTALL01 不改用户桌面，可以并行，SHELL01、WORKSPACEHOST01、REPLY01 共用同一把验收互斥锁而依次执行。Windows 检查回执按整包哈希和检查脚本哈希判断：包中任何字节变化都会让七项检查全部重跑，只改某项检查的脚本时只重跑该项；封存仍然要求同一候选的全部检查通过。

试装回执 `beta/try.json` 分别记录 `build.outcome`、`install.outcome`，以及 `checks.frontend`、`checks.windows`、`checks.verifyRelease` 各自的结果和日志路径（顶层 `gate` 保留原来的 `task`/`outcome`/`log` 形状，旧回执和旧读者照旧可用）。构建、安装或任意一组装后检查失败时，整次 `try` 以非零退出，输出直接给出失败的任务名或检查编号、第一条断言或报错的原文、日志路径；所有装后检查仍会跑完并写进回执。失败不会自动回滚：已装上的快速候选保留，并给出一行装回该渠道上一个封存版本的 `release.sh install` 命令。`release.sh status` 会读出这份回执，显示“本机装的是未过门禁的候选，门禁结论：未运行 / 通过 / 失败”，有界面和 Windows 真机结果时一并列出；安装失败时显示“试装安装失败，未运行检查”。试装回执和它记录的 `releaseId` 只在发布状态目录里，不往用户数据（如 `installation.json`）加旧版本读不懂的新字段。

```mermaid
flowchart LR
  S["当前工作树"] ==>|TR01 quick --desktop-only --defer-checks| Q["快速候选<br/>未封存 · 装前不跑界面/Windows检查<br/>gate=not-run"]
  Q ==>|TR02 安装前存储兼容检查| CH{CH04<br/>Stable 读得了?}
  CH -- 通过 --> I["装入本机 Beta<br/>installation.json 记录 releaseId"]
  CH -.->|TR04 不通过| X["停止<br/>不调用安装器"]
  I ==>|TR05 写 try.json、立即打印预览已装好<br/>再跑界面检查 + Windows 真机检查| G{冻结源码上<br/>三组检查}
  G ==>|TR06 全部通过| P["完成<br/>try.json checks/gate=passed<br/>保留未封存安装"]
  G -.->|TR07 任一组失败| F["保留安装<br/>try.json 记录各组结果与日志<br/>输出任务名、断言原文、日志路径"]
  F -.->|TR08 用户运行 install CHANNEL VERSION| R["装回上一个封存版本"]
  Q -.->|TR09 prepare / ship / 手机文件| N["拒绝快速候选<br/>仍只走封存候选"]
  style Q fill:#184e50,stroke:#103e40,color:#ffffff,stroke-width:3px,font-weight:bold
  style I fill:#184e50,stroke:#103e40,color:#ffffff,stroke-width:3px,font-weight:bold
  style P fill:#184e50,stroke:#103e40,color:#ffffff,stroke-width:3px,font-weight:bold
  style X fill:#f6f7f8,stroke:#939d9e,stroke-width:1px,color:#465454
  style F fill:#f6f7f8,stroke:#939d9e,stroke-width:1px,color:#465454
  style R fill:#f6f7f8,stroke:#939d9e,stroke-width:1px,color:#465454
  style N fill:#f6f7f8,stroke:#939d9e,stroke-width:1px,color:#465454
```

| 边 | 从 → 到 | 判断依据（实际证据） |
| --- | --- | --- |
| TR01 | 工作树 → 快速候选 | `channels.sh quick --desktop-only --channel beta --defer-checks` 成功；快速候选 `candidate.json` 有 `quick=true`、`channel=beta`、`gate.outcome=not-run`、`checks.frontend/windows.outcome=not-run`、`windows`、`webAssets` 和 `sourceTarSha256` |
| TR02 | 快速候选 → 兼容检查 | 读快速候选的 `source.tar` 调用 `formats.refused_for_beta`，与封存 Stable 的声明比较 |
| TR03 | 兼容检查通过 → 本机安装 | 复用 `install_desktop` 的安装、健康检查和恢复；安装后 `installation.json` 的 `Package.releaseId` 与后端 `runtime-identity.json` 的 `releaseId` 相同 |
| TR04 | 兼容检查不通过 → 停止 | 安装器一次都没启动；没有 `beta/try.json`；命令非零退出并列出无法读写的格式 |
| TR05 | 本机安装 → 装后检查 | 安装成功后先写 `beta/try.json`（`sealed=false`、`build/install` 结果、`checks.*.outcome=not-run`），打印“预览已装好，可以测了”，再并行运行界面检查与 Windows 真机检查、随后在冻结源码上运行 `:verifyRelease`；三组都写回结果与日志路径；结束时打印阶段计时表 |
| TR06 | 装后检查通过 → 完成 | `beta/try.json` 的 `checks.frontend/windows/verifyRelease.outcome=passed`、`gate.outcome=passed`；本机安装仍是该快速候选的 `releaseId` |
| TR07 | 装后检查失败 → 保留安装 | `beta/try.json` 对应组 `outcome=failed` 并记录 `failures` 与日志路径；其余组照常运行；安装器没有被第二次调用，也没有 `-Recover`；输出失败任务名、断言原文、日志路径和一行 `release.sh install` 恢复命令 |
| TR08 | 装后检查失败/之后 → 装回上一个封存版本 | 用户运行该行 `install CHANNEL VERSION`；该渠道最新 `seal.json` 存在且 ZIP 摘要匹配后才安装 |
| TR09 | 快速候选 → prepare / ship / 手机文件 | `prepare` 读到 `quick=true` 时在任何构建前拒绝；`ship`/`internal` 不读取试装检查结论，重新运行全部检查后才封存；快速安装不调用 `place_update_files`，`<DataDir>/updates/` 下没有新文件 |

一个版本号只封存一份源码。这个版本已经封存、而当前源码算出的候选与封存里的不同（例如试装之后又改了代码）时，`ship` 在构建之前拒绝，并提示换一个版本号；它不会把旧封存件当作新代码发出去。源码没变时照常从失败阶段继续。

```mermaid
flowchart LR
  Source[确认本次源码] ==> Internal[冻结并验证内部候选]
  Internal ==> Beta[准备并验收渠道安装包]
  Beta ==> Seal[候选封存]
  Seal ==> Install[本机安装并确认运行版本]
  Install ==> Updates[放置手机更新文件]
```

## 跨端测试

```bash
./gradlew :crossDeviceCheck
```

不需要真机，也不需要模型额度。电脑端和手机端在同一个 JVM 里跑：电脑端是真实的手机路由（`DesktopPhoneRoutes`）和中转隧道（`RelayTunnel`），手机端是真实的中转客户端、`ComputerGateway` 和 `PhoneSync`，两边各有一份 SQLite 个人库，经真实的加密同步交换；模型是假的。测试本身约 15 秒，加上 Gradle 配置和增量编译，在这台机器上约 1–2 分钟；从零编译 Android 单测会更久。

| 场景 | 测试 |
| --- | --- |
| 经中转配对，两端得到同一把密钥，中转看不到密钥 | `CrossDeviceTest`、`PairedRelayEndToEndTest`（另含重放、撤销、重新配对）、`PairingQrPayloadTest` |
| 个人库同步：全量、增量、电脑丢基线时回退全量再恢复增量 | `CrossDeviceTest`（经中转）、`DeltaSyncTest`、`SyncExchangeTest` |
| 中转断开：这一轮失败，隧道重连后重试成功 | `CrossDeviceTest`、`PairedRelayEndToEndTest` |
| 手机发一条消息，电脑收到；电脑回复，手机收到 | `CrossDeviceTest`（经中转） |
| 断线时没发出去的消息在重连后重发，且只到一份 | `CrossDeviceTest` |
| 手机的消息交给电脑主线回答，回答回到手机并只播报一次；离线分支并回主线 | `OneConversationTest`（PE01–08、OB01–05，两份真实个人库加真实加密同步，不经中转） |

没覆盖的：线上中转服务器（测试用 `FakeRelayServer` 子进程代替）、SSH 直连、真实模型和语音、真机 WebView 与安卓系统行为、Windows 安装包。这些仍由 `:verifyRelease`、Windows 真机检查和手动真机检查负责；真实用例见[真实用例与发版标准](release-cases.md)。

`release.sh try` 和 `quick --channel beta` 在冻结源码、物化模型之后、构建任何安装包之前先跑它；失败时快速候选的 `last-failure.json` 记 `lane=cross-device` 和日志路径，不会装到本机。用例清单在根 `build.gradle.kts` 的 `crossDeviceSuites` 里，加一个测试类就加一行。

## 一份阶段清单，两个入口

所有发版阶段只写在 `dev/release/stages.json`。`release.sh`、`:verifyRelease`、冻结源码检查和 Windows 验收都读这一份清单，不再各自维护列表；新增阶段只改这里和它指名的执行入口。开发目录和发版目录走同一条路：开发时用固定入口跑单个阶段，发版时同一阶段由 `release.sh check` 或 `ship` 用完全相同的方式调用。

```mermaid
flowchart LR
  M["dev/release/stages.json<br/>一份阶段清单"] ==> D["开发入口<br/>release.sh stage NAME"]
  M ==> R["发版入口<br/>release.sh check / ship"]
  M ==> G[":verifyRelease<br/>Gradle 门禁"]
  M ==> F["冻结源码检查<br/>check_frozen_source.py"]
  M ==> W["Windows 验收<br/>windows_checks.py"]
  D ==> S["同一执行入口"]
  R ==> S
  G ==> S
  F ==> S
  W ==> S
```

| 阶段 | 执行入口 | 清单里的 surface |
| --- | --- | --- |
| `doctor` | `bash dev/release/release.sh doctor` | `release` |
| `check` | `bash dev/release/release.sh check` | `release` |
| `early-checks` | `bash dev/release/release.sh early-checks` | `release` |
| `internal` | `bash dev/release/release.sh internal` | `release` |
| `quick` | `bash dev/release/release.sh quick` | `release` |
| `try` | `bash dev/release/release.sh try` | `release` |
| `prepare` | `bash dev/release/release.sh prepare CHANNEL VERSION --candidate SHA256` | `release` |
| `install` | `bash dev/release/release.sh install CHANNEL VERSION` | `release` |
| `quick-ui` | `dev/release/run_release_gate.py quick` | `gate` |
| `frontend` | `dev/release/run_release_gate.py frontend` | `gate` |
| `python-tests` | `dev/release/run_release_gate.py python` | `gate` / `frozen` |
| `generated-sources` | `dev/release/run_release_gate.py generated` | `gate` / `frozen` |
| `windows-checks` | `dev/release/windows_checks.py run`（检查清单由阶段指向 `dev/checks/platform/windows/checks.json`） | `windows` |

开发时跑单个阶段：

```bash
bash dev/release/release.sh stage --list
bash dev/release/release.sh stage quick-ui
bash dev/release/release.sh stage python-tests --frozen
```

`--frozen` 先按发版流程生成不含 `.git` 的源码快照，再在快照里执行同一阶段，只转发流水线白名单里的环境变量。`stage python-tests` 与 `check_frozen_source.py` 默认运行清单里所有标了 `frozen` 的阶段；`stage NAME --frozen` 可指定其中任意一个阶段。`python3 dev/release/stages.py check` 检查清单里的每个阶段都有执行入口、每个执行入口都在清单里。

门禁、Windows 验收和本机安装使用同一个候选摘要：`:verifyRelease` 的结论按候选摘要写入内部回执，`prepare` 把同一 `candidate.json` 传给产物构建并复用候选里的桌面分发，Windows 回执绑定被检查 ZIP 的摘要与源码身份，`install` 核对封存 ZIP 的摘要后才执行安装。这些绑定由 `dev/release/test_stage_manifest.py`、`test_update_placement.py` 和 `test_release_entry.py` 锁住。

## Beta 与 Stable

`beta` 是日常使用的内测通道，`stable` 是正式通道。beta 使用 `beta/manifest.json`，stable 继续使用根目录的 `manifest.json`。两者各自封存、各自更新，互不改动对方的地址、封存或公开指针。

## 一次任务只固定一组发布身份

执行前明确渠道、版本和平台。默认 **beta、Android 与 Windows 双端**。`stable` 必须是用户明确指定的渠道；其准备和发布使用相同规则，桌面安装另按该渠道说明执行。

1. 在发布机 WSL 的仓库根目录执行。先读 `git status --short`，核对当前改动都属于本次发布；保留他人的在途修改。根 README 由用户定稿，不为发版改写。
2. 查看 `release.sh status`。成功记录来自本机回执；有未完成的内部冻结时，记录候选、工作树、阶段、进程和日志。已有本阶段进程时继续观察原进程，不并行重开同一阶段。
3. 执行 `release.sh doctor` 核对本机工具和下载入口。环境来自 `dev/local/local.env` 和仓库固定工具链。不要把密钥、令牌或整份环境打印到日志。
4. 从成功的内部构建结果取得完整候选摘要，记录候选、源码身份和证据位置。后面的准备和发布都显式传入这个摘要，不依赖可能变化的 `latest`。

发布工具的位置由统一契约解析：已提交的 `dev/release/requirements.env` 列出变量，机器相关的 `dev/local/requirements.env`（已忽略）覆盖模板，进程环境变量优先；可推导的 WSL 路径在值为空时通过 `cmd.exe`/`wslpath` 得到。`release.sh` 在 `doctor`、`internal`、`prepare`、`install` 和 `background` 开始时统一校验，打印一行 `env: N values, M from local`，缺少必需值会在任何构建前一次性列出。

后台运行调用同一入口的 `background` 子命令，向发布机现有用户服务管理器提交一次性服务。提交成功只表明管理器接单；服务使用固定 checkout 和其中的环境文件，不拷贝终端的临时密钥。

冻结的源码就是 git 认的文件：已跟踪的，加上未跟踪但没被 `.gitignore` 忽略的，再加上按清单下载的语音模型。没有另一份“哪些算源码”的名单，所以检查读得到的文件在冻结树里也一定在；想把某个文件排除在外，就让 `.gitignore` 忽略它。内部冻结包含这些文件的未提交改动。Git 已推送、工作树检查已通过，都不能单独证明某个候选包含这些改动。冻结后再修改源码不会进入原候选；需要发布新改动时重新取得候选，不改旧封存件。

## 固定调用顺序

下表中的 `X.Y.Z` 和 `CANDIDATE_SHA256` 是模板参数，执行时替换为本次明确版本和 64 位小写十六进制候选摘要。参数缺失或非法时，入口在外部操作前拒绝。

| 阶段 | 固定命令 | 完成依据 |
| --- | --- | --- |
| 一键发布 | `bash dev/release/release.sh ship beta X.Y.Z` | 依次完成下列阶段；匹配的回执被跳过，失败时给出一行恢复命令 |
| 先装后测 | `bash dev/release/release.sh try` | 快速候选装入本机 Beta 后立即报告“预览已装好”，随后补跑界面、Windows 真机和 `:verifyRelease` 检查并写进 `beta/try.json`；任一组失败非零退出、输出任务名/断言原文/日志路径并给出一行恢复命令 |
| 查看记录 | `bash dev/release/release.sh status` | 已有渠道与内部候选记录，以及本机是否装着未过门禁的试装候选；不启动构建 |
| 环境预检 | `bash dev/release/release.sh doctor` | 预检退出码为 0 |
| 发版前验证 | `bash dev/release/release.sh check` | 工作树干净；内部源码门禁通过并在私有状态里留下可复用的已封存候选 |
| 内部候选 | `bash dev/release/release.sh internal` | 进程成功退出，返回有效候选，且对应候选记录和验收回执存在 |
| 渠道准备 | `bash dev/release/release.sh prepare beta X.Y.Z --candidate CANDIDATE_SHA256` | 生成原版本目录的封存记录，候选、渠道、版本和各产物摘要匹配；beta 不要求真实用例；stable 封存前核对当前提交的真实用例回执，最近三遍都通过，回执随候选保存 |
| 本机安装 | `bash dev/release/release.sh install beta X.Y.Z` | 该版本封存存在、ZIP 摘要正确，安装程序和本机健康检查均成功，运行中的后端属于这一版；随后把手机文件放进本机更新目录 |

`release.sh ship beta X.Y.Z` 先冻结当前源码并自动取得候选，适合从源码直接发版。需要逐阶段汇报或恢复中断时使用 `prepare` 和 `install` 独立命令，两者显式传入同一候选摘要。

本机安装等待安装器最多 673 秒，这个数字是安装器内部各段已有时限之和（安装锁、中继排空和操作、进程停止、后端就绪、页面与身份请求、改名重试）。安装器超过时限仍未退出时，`install` 输出 `installer did not exit` 和当时的健康探测结果后失败；安装已经健康也不会再执行恢复，避免把成功的安装回滚掉。测试可以用 `REDUCTION_INSTALL_TIMEOUT_SECONDS` 缩短这个等待。

## 本机构建互斥

发布门禁里的中继排空测试和浏览器旅程对时间敏感。同一台机器上另起一个 Gradle 构建会挤占 CPU 和端口，让这些检查在无关的改动上失败。所以全机器只有一把构建队列，由 `dev/build/build-lock.sh` 统一管理；任务分支里的普通构建和 `early-checks` 的模块门禁只占一个共享位，默认两个共享位可同时工作；发版和完整门禁要独占。独占方到达并等待时，新来的任务构建排在它后面，不会一直续共享锁让独占方等不到；独占运行期间任务构建等待。等锁期间输出占用者的 PID 和命令，谁占着不用猜。`early-checks` 里的 Windows 检查仍占用原来的验收互斥锁。

日常把原构建命令交给包装器即可：

```bash
bash dev/build/build-lock.sh with_build_slot ./gradlew :platform:windows:installDist
bash dev/build/build-lock.sh with_build_lock ~/reduction-tasks/.bin/gradlew-serial ./gradlew :platform:windows:installDist
```

`bash dev/build/build-lock.sh path` 打印独占锁文件位置，默认是 `${XDG_STATE_HOME:-$HOME/.local/state}/reduction/build.lock`；共享位是同一目录下的 `task-build.N.lock`。锁被别人持有时，包装器先输出 `build-lock: waiting for another build to release ...` 和占用者 PID、命令，然后按确定事件阻塞等待；对方结束后原命令继续。`check`、`internal`、`prepare` 和整条 `ship` 自动独占持有这把锁，`ship` 内部的阶段复用同一把锁，不会自己等自己；`early-checks` 不再独占，只走共享位。

```mermaid
flowchart LR
  Idle["空闲"]
  Task["任务构建<br/>占 1 个共享位"]
  ExclusiveWait["独占等待<br/>build.lock 有等待标记"]
  Exclusive["独占运行<br/>共享位已排空"]
  NewTask["新任务构建等待<br/>输出占用者 PID 和命令"]
  Idle ==>|BL01 取到共享位| Task
  Task ==>|BL02 释放共享位| Idle
  Idle ==>|BL03 独占方取得 build.lock 并等待共享位| ExclusiveWait
  ExclusiveWait ==>|BL04 仍有共享位被占| ExclusiveWait
  ExclusiveWait ==>|BL05 共享位排空| Exclusive
  Exclusive ==>|BL06 独占结束并清除标记| Idle
  ExclusiveWait -.->|BL07 等待期间新任务到达| NewTask
  Exclusive -.->|BL08 独占运行期间新任务到达| NewTask
  NewTask -.->|BL09 独占结束| Task
  style Task fill:#184e50,stroke:#103e40,color:#ffffff,stroke-width:3px,font-weight:bold
  style Exclusive fill:#184e50,stroke:#103e40,color:#ffffff,stroke-width:3px,font-weight:bold
  style ExclusiveWait fill:#f6f7f8,stroke:#939d9e,stroke-width:1px,color:#465454
  style NewTask fill:#f6f7f8,stroke:#939d9e,stroke-width:1px,color:#465454
  style Idle fill:#f6f7f8,stroke:#939d9e,stroke-width:1px,color:#465454
```

| 边 | 从 → 到 | 判断依据（实际证据） |
| --- | --- | --- |
| BL01 | 空闲 → 任务构建占位 | `task-build.N.lock` 的 flock 成功，锁文件写入 `slot <pid> <command>` |
| BL02 | 任务构建占位 → 空闲 | 命令退出，关闭共享位 flock，清空该位记录 |
| BL03 | 空闲或共享中 → 独占等待 | 独占方在 `build.lock` 写入 `exclusive-waiting <pid> <command>`，取得独占锁后逐个等待共享位 |
| BL04 | 独占等待 → 独占等待 | 仍有共享位被占；stderr 打印 `build-lock: waiting for a task build slot ...` 和该位占用者 PID、命令，独占命令尚未开始 |
| BL05 | 独占等待 → 独占运行 | 独占方取得全部共享位；`build.lock` 内容为 `exclusive <pid> <command>` |
| BL06 | 独占运行 → 空闲 | 命令退出，释放共享位和 `build.lock` 独占锁，清空 `build.lock` 后等待中的任务得以进入 |
| BL07 | 独占等待 → 新任务等待 | 新任务在 `build.lock` 读到活的 `exclusive*` 标记；stderr 打印占用者 PID、命令，阻塞到独占释放，没有产生开始标记 |
| BL08 | 独占运行 → 新任务等待 | 新任务取得共享锁失败；stderr 打印占用者 PID、命令，阻塞到独占释放，没有产生开始标记 |
| BL09 | 新任务等待 → 任务构建占位 | 独占释放后等待中的新任务重新检查并取得共享位；独占命令已在它之前完成 |

## 发版前验证

发版前要在干净的源码上验证时，运行：

```bash
bash dev/release/release.sh check
```

它拒绝有未提交改动的树，并列出这些文件，因为验证结果必须对应一个明确的源码身份。树干净时，它执行与 `internal` 阶段相同的冻结、`:verifyRelease` 门禁和候选封存，把已封存的内部候选留在私有状态中，并打印候选摘要。随后对同一源码运行 `ship` 时，入口按候选摘要和 `latest` 记录复用这个候选，不再重复跑门禁。

不要用手工 `./gradlew :verifyRelease` 代替这一步。手工运行不会冻结源码、不会生成候选摘要，也不会把通过结论写进 `internal` 候选回执；`ship` 无法据此证明门禁已经通过，仍会重新验证同一源码。只有 `release.sh check` 留下的回执才是封存和后续渠道准备所认可的源码门禁。

`release.sh check` 在冻结树里跑同一组 Python 测试，而冻结树没有 `.git`，且只收到流水线转发的环境。改动测试或发布工具后，先在开发 checkout 里复现这个条件：

```bash
python3 dev/release/check_frozen_source.py
```

它按发布流程生成源码归档，解压到没有 `.git` 的临时目录，只转发流水线白名单里的环境变量，再运行 `dev/release` 的 Python 测试。退出 0 表示这组门禁在开发 checkout 和冻结快照里含义相同。依赖真实 Caddy 的检查在缺少 `REDUCTION_TEST_CADDY` 时记录 `not-run: caddy not configured`，而不是抛 `KeyError`；源码清单和构建脚本检查在快照里遍历解压出的同一批文件，不要求 git 仓库。

存在本机安装但尚未封存的较高 Android 构建号时，准备阶段可附加 `--minimum-version-code N`；该值必须来自实际安装身份。它不会改写已有封存件，不能靠手改构建号修复身份不匹配。

安装入口先核对目标版本的封存和 ZIP 摘要，再执行包内安装程序；安装不再要求发布回执。安装成功后，安装入口把这一版的手机文件放进电脑的更新目录，并最后原子替换清单。已经装好并正在运行同一封存件时，安装入口会识别出来并跳过，不会重装，因此中断后重跑不会让应用再次重启。安装失败后即使恢复程序成功回到旧版，也必须继续报告本次安装失败。健康检查会确认运行中的后端就是刚安装的这一版，不是任意一个能响应的后端；它仍不代表全部真实设备功能验收。

## 哪个阶段负责哪些检查

| 验证对象 | 负责入口 | 使用方式 |
| --- | --- | --- |
| 开发中的具体修复 | 所属模块的定向检查 | 编辑后先定位并修好失败，不把每个定向检查当作独立发布阶段 |
| 冻结的开发候选 | `internal` | 包含根发布门禁、Android 调试 APK（与 beta 同包名、调试签名，只用来核对它和桌面分发出自同一份源码，不装到手机）、桌面分发、快速界面检查、安装包 HTTP 检查及内部 Windows 包验收 |
| 最终渠道安装包 | `prepare` | 复用该候选在 `internal` 已通过的源码门禁，不再重跑；另做 beta 检查和签名、补丁及该版 Windows 包验收；stable 读取当前提交的真实用例回执，最近三遍全过才封存；beta 不读回执，`environment` 不计入三遍 |
| 用户本机安装 | `install` | 安装封存 ZIP 并执行健康检查，确认运行中的后端属于这一版，然后把手机文件放进本机更新目录 |

独立执行根发布门禁（包括手工 `./gradlew :verifyRelease`）只用于开发排障，不是发版前验证入口；发版前验证用 `release.sh check`，它会把通过结论绑定到候选。

根门禁与 `release.sh check` 现在使用同一组检查。此前 `release.sh check` 额外运行、而 `:verifyRelease` 没有的三个检查是：

| 检查 | 命令 | 额外条件 |
| --- | --- | --- |
| 快速界面回归 | `npm run test:ui --prefix dev/checks -- --quick --output <目录>` | Chrome |
| 安装包 HTTP 检查 | `python3 dev/release/run_release_gate.py frontend --evidence <目录>`（Windows 端 `installed-http-check.ps1`） | 能启动 Windows 桌面宿主，不需要浏览器 |
| 发布工具 Python 测试 | `python3 -m unittest discover -s dev/release -p 'test_*.py'` | Linux/WSL，含 `REDUCTION_TEST_CADDY` |

现在 `:verifyRelease` 通过 `dev/release/run_release_gate.py` 运行这三项，快速界面和安装包 HTTP 检查的命令由 `dev/release/internal_build.py` 与 `dev/release/installed_http_check.py` 单处定义，发行流水线也调用同一份，因此手工 `:verifyRelease` 退出 0 与 `release.sh check` 通过覆盖同一组检查。`release.sh check` 仍负责冻结源码、生成候选摘要并把 `:verifyRelease` 的结论写入内部候选回执，`prepare` 仍从该冻结源码重建渠道产物。`release.sh check` 还会构建内部 APK 和 Windows 包，并运行 `verify_android_desktop`（APK/JAR 源码身份、包名版本和签名）与 `verify_zip`（Windows 包回执）；这些是产物检查，需要先有产物，仍只在 `internal` 阶段执行。

安装包 HTTP 检查不启动浏览器。Windows 端的 PowerShell 用配置的 Windows Java 从冻结源码构建的 `:platform:windows:installDist` 启动打包宿主（独立临时资料目录、独立回环端口、记录 PID），等待就绪后按页面顺序取 `index.html` 和 UI 资源，用 Linux 侧从 checkout 算出的清单逐个核对 SHA-256；随后带 `X-Reduction: 1` 调用设置、历史、卡片创建/编辑/回读，再取一次 `/` 和 history 作为“刷新”，确认资源仍是同一份、history 两次读取一致、卡片仍以同一 ID 和路径读回。退出时只按记录的 PID 结束它启动的进程树，确认消失并删除临时目录。它证明安装包能启动、资源与 checkout 一致、桥端点按页面用法工作；浏览器里的布局、可见性和输入不在这里证明。

浏览器旅程 `npm run test:frontend --prefix dev/checks` 保留为开发者手工检查，不再进入发布门禁；`dev/checks/support/desktop/isolated-host.cjs` 也没有删除。浏览器只是测试工具，产品使用 WebView2。

Windows 桌面宿主只在能提供 `SystemRoot`（以及 `System32/WindowsPowerShell/v1.0/powershell.exe`）的机器上启动。门禁复用 `internal_build.frontend_platform_reason` 判定：无法运行时打印一行 `not-run: <原因>` 并让门禁失败，只有显式传入 `-PallowFrontendNotRun=true` 才把它记为已知未运行。快速界面只依赖 Chrome，不需要 Windows，始终运行。

发布工具 Python 测试不访问网络或服务器：Android 准备在本地封存目录上核对摘要，手机更新放置由 `test_update_placement.py` 覆盖。

快速界面回归、安装包 HTTP 检查和手工浏览器旅程覆盖不同观察，不能只凭名称相近删掉其中一个。原浏览器旅程的 13 个交互步骤现在这样覆盖：

| 原步骤 | 现在的覆盖 |
| --- | --- |
| 打开合成卡片并核对正文 | 安装包 HTTP 检查（创建、`readCard`、`listCards`） + 快速界面回归 |
| 选中目标后取消移动，原路径仍在 | 手工浏览器旅程 |
| 移动到归档并验证原链接 | 手工浏览器旅程 |
| 删除前从目录重开，回收站仍为空 | 手工浏览器旅程 |
| 删除卡片并核对回收站条目 | 手工浏览器旅程 |
| 恢复原卡并从目录打开 | 手工浏览器旅程 |
| 重新加载后验证路径、ID 和合成正文 | 安装包 HTTP 检查（再取 `/` 并读回同一卡片 ID/正文） + 快速界面回归 |
| E07、E09 从新草稿发送一条消息并回到空输入框 | 快速界面回归（chat-composer） |
| 等待普通对话回复并与宿主记录逐条比对 | 手工浏览器旅程 |
| 刷新后核对相同消息标识、可见正文和发送次数 | 安装包 HTTP 检查（history 两次读取一致） + 手工浏览器旅程 |
| E03、E05 从历史副本切回新草稿，刷新后分别恢复两处编辑 | 快速界面回归（chat-composer） |
| E08、E09 发送历史副本后追加一条，保留原记录并回到空输入框 | 快速界面回归（chat-composer） + 手工浏览器旅程 |
| 逐种核验单附件读卡、原件和拖放位置 | Windows 包检查 CARD01 + 手工浏览器旅程 |

根门禁只保留同一源码能重复得到同一结论的检查。依赖真实模型、外部网络或本机负载的观测不参与确定性门禁；真实 DeepSeek 用例回执另外作为正式封存的证据，桌面启动耗时和 CARD 浏览器耗时改为显式性能任务，仍可运行，但不再阻塞发布。

Windows 候选验收按 CARD01、GESTURE01、CAPTURE01、INSTALL01、SHELL01、REPLY01 逐项运行。编号、套件、脚本和运行顺序只写在 `dev/checks/platform/windows/checks.json`，Linux 的 `windows_checks.py` 和 Windows 的 `windows-contracts.ps1` 都读这一份，因此两边算出的脚本摘要不会各写各的。每个检查在自己的进程和临时目录里执行，并自行取得验收互斥锁；成功回执按包摘要、源码版本和所执行脚本的字节存入内容寻址的回执库，同一 ZIP 与同一组脚本已经通过的检查不会重跑。中断或单项失败后运行 `python3 dev/release/windows_checks.py run --failed`，只补跑缺少有效回执的检查并保留其余结果；需要暂时回到旧的一次性入口时设置 `REDUCTION_WINDOWS_CHECKS=monolithic`。渠道准备把检查失败的 Windows 包按源码指纹、版本和渠道保留在渠道状态目录；同一源码重试时先核对保留包的身份、类路径和安装程序字节，再只补跑缺少有效回执的检查，包进入候选后删除保留包。身份不符就丢弃并重新构建。失败提示逐个列出失败检查的最后几行输出，并说明哪些检查复用了回执、哪些本次运行。

INSTALL01 检查的是安装器的决定：用小文件夹具直接调用脚本里的函数，不启动安装器、后端或看门程序，同一份源码每次得到同一结论。真实的安装、升级和恢复只在发版最后的本机安装阶段执行一次。原先在候选验收里重复真实安装的 BUILD01、LIBRARY01 和 RELAY01 的进程部分已退役，逐条断言及其去向见 [Windows 安装验收断言清单](checks/windows-acceptance.md)。

真实联网模型验收统一使用官方 DeepSeek 的 `deepseek-flash`，只向 `https://api.deepseek.com/chat/completions` 发送真实请求。验收进程优先读取 `REDUCTION_TEST_DEEPSEEK_AUTH_FILE` 显式指定的 OpenCode `auth.json` 中 `deepseek` 的 `type=api` 非空 `key`，也接受进程环境的 `DEEPSEEK_API_KEY`；普通编译和离线回归清除这两项环境变量。文件无效会中止该次验收，不打印密钥。

真实用例按[真实用例与发版标准](release-cases.md)运行，汇总任务把每条用例在当前提交上最近的结果（最多三次）写入 `dev/checks/integration/delivery-benchmarks/build/reports/live-cases/receipt.json`。`prepare` 封存前读取这份唯一回执：提交必须等于当前候选提交，且每条用例最近的规定遍数（beta 一遍、stable 三遍）首个失败类别都不是 `behavior`、`external`、`delivery`；`interaction` 不挡 beta、挡 stable，`environment` 单独记且该次不计入遍数。没有满足条件的回执就不封存。没有凭据时真实用例记 `liveAcceptance: "not-run"`，不阻塞确定性门禁；预览（`try`）和确定性门禁不受影响，受影响的只是封存发布这一步。

因此，确定性门禁阻塞的只有可重复检查：冻结源码上的 `:verifyRelease`、Android 签名/补丁和包身份、冻结源码的 Windows 包验收、版本号与构建号冲突、本机安装健康检查和手机更新文件放置。stable 封存另外要求同一提交的真实用例回执三遍通过；beta 不跑真实用例（2026-12-18 起，用例发现的问题太少），手机可直接装预览包试用。

```mermaid
flowchart LR
  P["prepare 封存正式版本"] ==> R{当前提交真实用例回执}
  R ==>|LC01 规定遍数内挡发版通过| S["复制回执并封存"]
  R -.->|LC02 缺失、未运行或未满规定遍数| X["拒绝封存"]
  R -.->|LC03 有 behavior/external/delivery 失败，或 stable 有 interaction| X
  R -.->|LC04 只有 interaction 问题，且渠道是 beta| S
  style S fill:#184e50,stroke:#103e40,color:#ffffff,stroke-width:3px,font-weight:bold
  style X fill:#f6f7f8,stroke:#939d9e,stroke-width:1px,color:#465454
```

| 边 | 从 → 到 | 判断依据（实际证据） |
| --- | --- | --- |
| LC01 | 封存前 → 复制并封存 | 回执 `schema=1`、`commit` 等于候选 `head`、`complete=true`，且每个用例最近的规定遍数（beta 1 遍、stable 3 遍，见 `android_publish.LIVE_ROUNDS`）每次 `blockingPassed=true`；更早的结果不计 |
| LC02 | 封存前 → 拒绝 | 回执缺失、是链接、无法解析、提交不同、`complete=false`，或任一用例不足规定遍数 |
| LC03 | 封存前 → 拒绝 | 任一条 `runs` 的类别是 `behavior`、`external`、`delivery`，或 `blockingPassed=false`；stable 渠道下类别是 `interaction` 也拒绝 |
| LC04 | 封存前 → 复制并封存 | 只在 beta：类别为 `interaction` 时照常列出但 `blockingPassed=true`；stable 遇到 `interaction` 走拒绝封存那条边；候选保存 `live-cases-receipt.json` 和摘要 |


同一候选的源码门禁只在 `internal` 执行一次。`prepare` 先核对内部候选回执的候选、`sourceVersion`、`sourceTarSha256` 和已通过的 `:verifyRelease` 结论，再从同一冻结源码重建渠道专属产物；回执缺失或不匹配会在任何构建前拒绝。内部包与 beta 包的渠道、版本和字节不同，不能把内部包回执当成 beta 包验收。不得自行加 skip、删检查或伪造回执。

## Windows 包运行时规范化

Windows 安装包在 `bundle_windows_cards.py` 的 `stage` 阶段固定执行运行时规范化，渠道准备和 `ship` 不依赖手工预处理：

- JDK 只保留运行镜像、native 库、配置和法律文件；删除 `jmods`、`include`、`src.zip`、`ct.sym` 和编译器/开发启动器。
- `sqlite-jdbc` 只保留 `org/sqlite/native/Windows/x86_64` 的原生库，删除其它平台字节。
- PyMuPDF 只保留运行时文件，删除 `mupdf-devel` 头文件和开发库。

`seal` 阶段会再次检查 JDK 必需文件、SQLite 原生库平台和 PyMuPDF 开发文件；任何绕过 `stage` 的包都会在封存前失败。修改 Windows 打包规则时必须同时修改这里的固定步骤和 `test_windows_build.py` 回归，不要用一次性命令手工裁剪包。

## 失败后从哪里继续

| 当前事实 | 下一步 |
| --- | --- |
| 原进程仍在运行 | 继续观察原进程的退出结果和日志；不把暂时无输出当成失败重启 |
| ship 在任一阶段失败 | 读取唯一一行恢复提示，修复后用同一条 `ship` 命令继续；已匹配回执的阶段会跳过 |
| 内部构建失败 | 读取 `status` 的 `lastFailure`、失败证据和下一步命令；修复后立即用同候选重试，不等待冷却 |
| 内部构建的检查、界面或封包失败 | 保留失败日志和已完成阶段；修正外部条件后用同候选重试，从失败阶段继续。中断留下的冻结检查点只在其源码摘要仍等于当前工作树 inventory 时恢复；源码已变则放弃旧检查点，按当前源码重新冻结并生成新候选 |
| 源码已改变 | 明确生成新候选；旧候选和旧回执继续保留，不混用 |
| 准备失败，尚无封存 | 定位失败后用同版本、同候选重试；没有完整封存就不能发布。Windows 检查失败时保留构建好的包，重试会核对包身份后只补跑缺少有效回执的检查；身份不符就丢弃重建 |
| 已有封存，候选或渠道不匹配 | 停止并核对本次发布身份。已有版本不可换字节，需要新的发布意图和版本 |
| 本机安装失败 | 手机更新目录未改动；修复后用同一条 ship 继续，已匹配回执的阶段会跳过 |
| try 的构建、安装或装后检查失败 | 已装的快速候选保留；读 `beta/try.json` 或 `status` 中各组结果、日志路径和失败原因，或用输出给出的 `install` 命令装回上一个封存版本；快速候选不能封存或推给手机 |
| 版本号冲突、摘要不匹配、缺失验收 | 保留原证据并报告具体冲突；不改旧封存或检查条件来继续 |

发布在已有且匹配封存时复用封存件，不再构建。安装成功后直接结束，没有后续的公网核验或切换阶段。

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

读取本页，按固定入口运行已经授权的阶段。任务分支结束前必须运行 `bash dev/release/release.sh early-checks`（分支提交较多时用 `--base REF` 指向分支起点），把通过或失败结果及原因贴进交接记录；失败按输出修复后重跑，不跳过检查。保存原命令的进程句柄、退出码和日志位置；长时间构建继续跟踪原执行，不靠反复发起新命令判断进度。按候选身份归属检查结果，不把其它工作树或其它包的通过结果混入本次汇报。

不要生成新的发布包装脚本，不复制发布协议到一次性命令，不直接改电脑上的更新清单。已有入口不能完成时先定位到负责模块并报告；需要修入口时修改现有实现并运行隔离回归。不得在临近发布时临时重新设计流程。

发布不弹窗。运行 `ship` 就是本机安装决定，不写服务器，也不要求批准记录。设计见[发版到本机为止](release-publish.md)。

阶段状态必须根据实际证据汇报：

```text
目标：渠道 / 版本 / 平台
候选：candidate / sourceVersion
当前阶段：运行中、失败或完成；原进程及日志位置
验证：对应候选已完成的检查；缓存、未执行和失败分别说明
封存：路径与安装包摘要
安装：未开始 / 失败 / 入口健康检查通过；运行中的后端版本
更新：未开始 / 已放置；更新目录与清单路径
下一步：唯一需要执行的原阶段命令
```

## 维护

改动流程时同步本页、入口和对应回归。入口回归使用临时目录和受控替身，不执行真实发布或安装。缺少 Caddy、Windows 或验收锁仍被占用时，明确记录受限的检查项；不能报告整套通过。

文档按 [文档约定](documentation.md) 检查相对链接和模块归属；测试按 [测试约定](testing.md) 与源码一起演化。
