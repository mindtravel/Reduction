# 测试版发布耗时优化实施方案

在开发机准备一个测试版时，开发者希望尽快拿到可安装的双端候选，并知道时间花在构建、等待、文件核验还是设备验收上。当前流程会先生成内部候选，再从同一份源码准备 beta；浏览器检查、Windows 打包、安装与恢复场景按顺序执行。优化目标是复用已证实相同的工作、减少重复数据处理，并让相互独立的步骤重叠执行，最终仍交付经过完整门禁的同一份 APK 和 Windows ZIP。

**这是用户已授权的目标设计，供 DeepSeek 实施；生产实现和优化收益尚未验证。** 本页不是发布授权。实现和基准测试使用隔离源码、状态目录、资料库、端口和产物目录；不得调用真实 promote、切换公开 manifest、安装到用户现有应用目录或借用发布批准。正式发布仍保留桌面批准、渠道基线 CAS、签名和完整公网回读。

日常调用遵循[标准测试与发版流程](release-workflow.md)，显式绑定候选摘要；本页的目标优化不能作为跳过当前检查的依据。

## 当前链路和已核实的基线

2026-11-30 将前轮审计记录中的 19 个源码摘要与当前工作树逐项比较，均未漂移。额外读取了 relay 生命周期测试、生产 owner、Windows 安装/核验代码和 CI 工作流。本页采用当前路径，不恢复历史目录。实现开始前仍须重新核对实际字节；若并发会话已修改同一入口，应保留其语义并重新建立基线。

[开发入口说明](DEVELOPMENT.md) 使用 `bash dev/release/channels.sh internal` 生成内部候选，再以 `prepare beta` 和 `promote beta` 准备、发布。[release.sh](../../../dev/release/release.sh) 的 `release beta` 包装 prepare、promote、额外清单核对和桌面安装，本身不会先构建当前工作树；[channels.py](../../../dev/release/channels.py) 默认选择最近成功的内部候选。基准驱动须显式指定冻结候选，不能把选择旧候选误记为加速。

```mermaid
flowchart TB
  Freeze[固定输入与工具链] --> Common[公共源码检查与双端构建]
  Common --> Quick[依赖准备与独占 quick UI]
  Quick --> UI[真实 host frontend]
  Quick --> Package[Windows 封包与候选验收]
  Quick --> Android[独立 Android 补丁验收]
  UI --> Join[核对全部必需回执与产物身份]
  Package --> Join
  Android --> Join
  Join --> Seal[私有封存候选]
  Seal -. 另行批准 .-> Publish[上传 公网回读 渠道切换]
```

上图是优化后的依赖目标，不表示当前已有并行调度。当前 [internal_build.py](../../../dev/release/internal_build.py) 的 `build_internal` 先跑 Gradle，再完整跑 `verify_frontend`，最后调用 `build_windows`；[android_publish.py](../../../dev/release/android_publish.py) 的 `prepare` 会再次执行完整 `verifyRelease`、`installDist`、渠道 APK 和补丁检查，之后 `channels.prepare_candidate` 再封装 Windows。

| 已有证据 | 观测结果 | 正确口径 |
| --- | --- | --- |
| 内部候选 `e2a1b156…fb438d`，2026-11-30 UI 报告 | quick UI 166.246 秒，真实 frontend 111.790 秒 | 有阶段起止时间的实际耗时；quick 模式跳过 host journey，后面的 frontend 不是同一旅程重复执行。 |
| 同候选 UI 开始至 Windows 最后验收完成 | 1,091.517 秒，约 18 分 11.5 秒 | 可观测子区间，尚不包含此前源码冻结、Gradle 和之后封存，不是整次发布总时长。 |
| 同候选 frontend 完成至 Windows 完成 | 813.350 秒 | 包含封包、两类 Windows 验收及阶段间开销，不能全部归为测试函数时间。 |
| beta 1.0.154 Package 完成至 Interactive 完成 | 408.695 秒；另一准备回执为 430.207 秒 | 两个完成时间之间的边界区间，旧回执没有 suite 开始时间，不能当作纯 Interactive runtime。 |
| 附近的 `last-build.log` | `BUILD SUCCESSFUL in 51s`，221 个任务中 99 FROM-CACHE、122 executed，含 17 个缓存测试任务 | 日志未绑定候选摘要，关联弱于正式回执；足以说明不是所有编译和测试都从头重跑。 |
| 当前原生 Windows 独立 IO 探针，beta154 ZIP | 全量 `Read-ReleaseManifest -VerifyFiles` 3.041 / 3.019 秒；同清单纯 .NET 哈希 1.213 秒 | 顺序探针，未清 OS 文件缓存；纯哈希不含完整路径/链接/缺失与额外文件验证，不能替代校验器。 |
| 同包 repair cache 探针 | 首次 4.626 秒，同身份再次 4.668 秒；缓存确实被替换但字节相同 | 证明当前命中同身份仍重新压缩，不是完整发布的时长。 |
| 同包 ZIP 压缩探针 | Optimal 16.134 秒、211,864,146 字节；Fastest 9.204 秒、231,896,353 字节 | 多出 20,032,207 字节；网络回读和安装成本未一起对比，压缩级别维持当前默认，列低优先级。 |

beta154 的 Windows 包含 1,244 个 ZIP 文件项，解压约 561.3 MiB；清单覆盖 1,241 个文件、588,435,019 字节。Java、Python、Node、Pandoc 占大部分体积，包内没有 JDK 标记，不提出“删掉 JDK”这种不符合当前产物的建议。

从当前成功执行完全部场景的调用链计算，Package＋Interactive 至少有 **27 次真实包全量核验、8 次 repair cache 重压缩**；另有 11 次小型合成夹具核验，不按大包计算。27 次来自外层 Package 1、包安装/恢复契约 14、个人库回滚契约 9、Interactive 外层 1 和其安装 2。每次完整扫描另算 manifest 摘要，共约 33,534 次 `Get-FileHash` 调用；这是逻辑调用量，不是秒数或物理磁盘 IO 量。普通启动只核对关键程序与 CARD 缺件，不是全包扫描。[核验实现](../../../platform/windows/windows-release.ps1) · [安装契约](../../../dev/checks/platform/windows/windows-package-contract.ps1) · [回滚契约](../../../dev/checks/platform/windows/windows-library-rollback.ps1)

原始审计回执名为 `timing-evidence.json`、`measured-bottlenecks.json`、`windows-io-probe.json`、`windows-compression-probe.json`、`local-pipeline.json`、`gradle-ci.json`，本次存于 `D:/Reduction-review/release-pipeline-audit-20261130`。本页已经保存关键数值、口径、源入口和候选身份，不要求阅读者能访问该磁盘。基线生产源码身份为 `2b4126d91f5ec3fca956a7c610504a3bfb7b00332f47192afb15ffc04074c3af`；冻结候选为 `e2a1b1565a73b138ff4622e040d6e65b78ffe2966804620f6558c6cc36fb438d`。

## RP00：先建立可比较的阶段计时

**当前入口与边界。** [run-windows-candidate.ps1](../../../dev/release/run-windows-candidate.ps1) 在封包前取得用户互斥锁，依次执行 Package、Interactive；复制汇总 JSON 后删除 suite 临时目录。[windows-contracts.ps1](../../../dev/checks/platform/windows/windows-contracts.ps1) 汇总目前只有 `completedUtc`。[ui-pipeline.mjs](../../../dev/checks/integration/ui-pipeline.mjs) 已有各 stage 的 `durationMs`，可以沿用，不能为了统一格式丢掉原证据。

实施顺序：

1. 在 orchestration 边界记录 `runId`、候选/源码/ZIP 摘要、runner recipe 摘要、平台与工具链、资源类别、父阶段、开始/结束 UTC、单调时钟耗时、退出码、缓存结果与原因、输入/输出字节数。凭据和环境变量值不能整体导出，只记录白名单字段及不可逆摘要。
2. 拆出源码 inventory/archive/materialize、Gradle、Node 依赖准备、各 UI stage、frontend、Windows 锁等待、renderer、运行时复制、原生壳编译、ZIP、每个 VerifyFiles 调用点、repair cache、各安装/恢复场景、三个观察窗口、Android 补丁生成与应用检查。每项结束或异常都写一次结果；取消不是成功。
3. suite 临时目录删除前，将详细计时、失败归因和完整观察回执复制到独立 evidence 目录并核对摘要；仅清理自有 scratch。汇总继续包含原有必需检查集合，不以新计时代替既有验收。
4. 提供只准备私有候选的基准入口；默认不触发用户批准、公开上传、真实安装和渠道指针写入。批准等待单列为人工时间，不能混进机器阶段收益。

**基准入口须新增，当前并没有现成的安全 CLI 开关。** `channels.py` 的 `STATE` 固定在用户活动状态目录，当前 CLI 不支持 `--state-dir` 或 `--dry-run`；不能把它们写成可运行命令，也不能改 `HOME` 冒充隔离。待实现的 benchmark harness 可调用现有 `build_internal(repo, state)` 并传入外置私有测试 state；prepare 侧须通过明确依赖注入使用 isolated STATE、冻结 baseline 与只读/拒写 Transport，禁止调用 `publish_sealed`。原 `channels.sh internal` 会更新真实私有 latest，`release.sh release` 会 promote 并安装，二者都不能直接作为无副作用 A/B 跑分入口。

harness 的负对照必须使任何活状态目录写入、网络上传/公开指针变更、桌面批准和用户安装调用立刻失败，并比较活动 latest、seal、安装回执前后未变。测试 scratch 和 cache namespace 明确列在 run receipt；不能通过全局环境重定向把未受控模块带入真实账户。

**验收。** 用可控时钟和可阻塞子进程验证成功、失败、超时、取消、锁等待均能记录，倒退的墙钟不产生负 duration；缺阶段/错候选/未退出子进程不能封存 passed。重跑同候选必须有不同 runId，旧回执不覆盖。缓存键不是 runId：runId 只归属一次观察，输入身份才决定是否复用。

**修改范围。** `internal_build.py`、`channels.py`、`android_publish.py`、Windows candidate/contract 脚本和就近计时辅助模块；先不改变任务顺序、生产 timer、门禁集合或压缩级别。先交纯计时基线，再合优化。

## RP01：三段 65 秒使用同一个真实观察窗口

**当前入口。** [windows-relay-lifecycle.ps1](../../../dev/checks/platform/windows/windows-relay-lifecycle.ps1) 100、105、110 行分别等待 65 秒；生产 [owner.ps1](../../../platform/windows/public-sync/owner.ps1) 的计划任务和失败重启间隔均为 `PT1M`。三个串行窗口有 195 秒固定等待，但改成共享窗口的 130 秒差值只是等待部分的理论上限，不能宣称总发布直接减少 130 秒。

实施步骤：

1. 每个 fixture 使用独立规范安装目录、owner 身份、端口、任务名、锁、资料库及 pause token；身份遵循当前 SID＋规范安装路径。保持一个 B 控制实例始终运行且 healthy。
2. A 保留原 RL01–RL04 的启动、异常恢复、子进程恢复、重复 Start 检查，再进入 Pause；C 独立执行 Start→Pause→Stop→Resume 原 token；D 独立执行 Start→Stop。不能在同一个 owner 上同时声称三个互斥状态。
3. 逐个确认目标 owner/计划任务状态正确，并确认其 supervisor、listener、SSH 子树已达到要求；记录每个场景就绪的单调时间。**从最后一个场景就绪时刻开始共同计时，所有场景实际稳定观察至少 65 秒。** 保留生产 `PT1M` 和真实 scheduler 行为，不将其替换成 fake timer，不只等待“收到一次回调”。
4. 窗口中及结束时核对 A 保持暂停、C 的 Stop 未被旧 Resume 撤销、D 保持停止，B 的健康和原 supervisor PID 不变。任一场景短暂复活、所有权变化或 B 失联即失败，不能重新开始计时掩盖已发生的异常。
5. 窗口结束后继续 A 的 RL07 Resume，并保留 C 的显式再启 RL01。每个 fixture 输出独立、从真实初态开始的 RL trace；分别 `verifyTrace`，最后以多个场景做 union coverage，不能把不同 owner 拼成一条状态轨迹。

**负例与证据。** 注入一例 64.9 秒的伪完成、一例错误 owner token、一例暂停期间复活、一例 C 被旧 Resume 拉起、一例 B 被误停。全部应失败并定位原 RL 边。报告记录各 owner ready/start/end/稳定时长、采样事实、B 身份、cleanup 回执；缺少任何一个 65 秒窗口不能 passed。

**修改范围。** 只改生命周期测试的 fixture 编排、证据及对应测试适配器；不得缩短或改写生产 owner/supervisor timer。测试没有长期结果缓存，每次 Windows Interactive 都必须重新观察真实 scheduler。

## RP02：减少候选重复核验与 repair cache 重压缩

**当前入口。** [windows-release.ps1](../../../platform/windows/windows-release.ps1) 的 `Read-ReleaseManifest` 每次重建路径表、枚举并哈希，无同进程 memoization。正常安装在 [install-package.ps1](../../../platform/windows/install-package.ps1) 245/259 行校验后，272 行调用 [New-InstallationPlan](../../../platform/windows/windows-installation.ps1) 又全量校验；`Save-CardRuntimeCache` 每个安装尝试都重新生成压缩包。

按三步实施，分别测量：

1. **单次核验实现。** 可将逐文件 PowerShell 调用替换为同进程 .NET 流式哈希，但保留完整语义：清单 schema、路径组件与摘要合法性、规范根目录、所有目录/文件 reparse point 拒绝、额外/缺失文件检测、逐字节哈希、manifest 与 release identity。纯 .NET 哈希探针不是可直接替换的 validator。
2. **同事务重复核验。** 将计划生成分成“验证输入”与“消费已验证事实”两层。copy 后的 245、Restore 后的 259 和回滚入口 168 是不同信任边界，默认保留，不能因为后面还有一次校验就删除前一次。仅在证明计划消费前没有等待、回调、写入或候选字节消费/派生的受控区间，才让 Plan 消费本次解析出的 identity。普通可写目录、安装 mutex、相同路径/mtime 均不能证明不可变；跨进程、解锁、修复、恢复和 fixture 改字节后事实立即失效。不能证明时保持完整核验次数，仅优化核验实现。
3. **repair cache 命中。** 以当前受信 manifest 的精确 CARD 子清单作为逻辑 key，验证已有 ZIP 的真实成员集合与内容后直接返回，省去压缩和替换，不能省去恢复目标的校验。若用 archive SHA 快验，expected SHA 必须由已受信的封存候选/回执独立绑定；缓存旁边可一起篡改的 sidecar 不构成信任锚。不能建立独立可信输出绑定就重新生成。未命中采用 per-key 独占锁、同卷唯一临时文件、完整验证后原子发布；读者固定同一受保护的文件 handle，替换、截断或身份变化不能继续使用旧 proof。坏项隔离，其他已验证好项不受影响。

进一步可让 Package、Interactive 共享一次只读解包输入，利用现有 [Open-ContractPackage](../../../dev/checks/platform/windows/package-input.ps1) 的 `ExtractedPackage` 能力；其 shared 分支目前只比较 ZIP 中的 manifest 和 installer，**不是全包 verified 证明**，消费边界的完整核验不能据此省略。两套安装目录、资料库、回滚原件和子进程仍独立；不以硬链接共享可变安装 fixture。Package/Interactive 的最终回执仍绑定同一 ZIP、manifest、releaseId 与 sourceVersion。

**负例。** 对验证后的输入同大小改字节并恢复 mtime、复制中变更、Restore 中污染、插入额外文件/链接、删清单文件、改大小写冲突路径、换 manifest/releaseId，必须失败或触发重新核验；缓存与 sidecar 一起篡改、同身份缓存截断、成员缺失/额外/重复、路径穿越、旧 recipe、并发双写、写入中被取消、读取期间替换，都不能命中。删除单个 CARD 可执行文件的恢复用例仍须真实恢复并验证，不能删掉它来减少 IO。

**验收与范围。** 报告每个调用点全量核验次数、文件数和耗时；同键 repair 第二次应为已验证命中、ZIP 不重写，坏项必须重建或拒绝。变更仅限上述 Windows 安装/验证/repair 与测试；不得放宽安装事务、回滚、签名或公网门禁。生产启动的关键文件检查保持，不把本方案变成“启动时不检查”。

评估 Plan 复用前，先识别首次派生步骤 `Save-CardRuntimeCache`：若要合并同次校验，应将其移到最后实际使用前的可信验证边界之后，并分别证明新 copy、已安装和 Restore 分支；不能跨已有字节派生步骤直接删校验。27 次是基线调用量，不是承诺可以删掉 27 次。

## RP03：统一 npm 准备与 renderer 内容缓存

**当前入口。** [format/build.gradle.kts](../../../plugin/standard/cards/format/build.gradle.kts) 的 `prepareCardBrowserDependencies` 在 `verifyRelease` 中安装 `dev/checks` 依赖，[internal_build.verify_frontend](../../../dev/release/internal_build.py) 又无条件 `npm ci` 同一目录；CI card/Linux 路径也有相同重复。[bundle_windows_cards.install_renderer](../../../dev/release/bundle_windows_cards.py) 每次在新目录运行 `npm ci`、bundle 并收集许可证。

1. 为每份冻结树设一个依赖准备 owner。Gradle、UI 和 frontend 消费同一个安装回执；回执匹配且内容校验通过才省去第二次安装。下载内容 cache 可以共享，正在读写的 `node_modules` 不跨候选共享。缺失、损坏或 recipe/环境变化时重建到新目录，再发布给读者。
2. renderer 使用内容寻址产物缓存，完整输出至少包含 `puppeteer.cjs`、`NOTICES.txt` 及其摘要；key 包含下表所有 renderer 输入。输出 hash 必须被独立受信的封存候选/回执绑定，包旁可共同改写的 hash 文件不够。无法建立可信产物回执时仍重新 bundle，只复用 npm 的 lockfile-integrity 下载 cache。与 repair cache 一样使用 per-key 锁、同卷 temp、验真后原子发布及一致读 handle；将已验证输出复制到当前 package，不把缓存目录当可变工作目录。缓存命中后仍经过现有 JAR/classpath/source 校验与最终 package 验收。
3. `dev/build/activity-view` 是另一套锁文件，不与 `dev/checks` 错合并。只对确定性的类型/生成代码一致性检查声明完整 Gradle inputs/outputs 和工具版本；行为测试仍由其 owner 执行。`verifyActivityView` 的 TS/JS 一致性保证不能删除。

**负例。** 同 lockfile 换 Node/npm/OS/architecture/安装 flags、改 package.json 或 bundle 脚本、缺许可证、损坏 bundle、外来链接、并发 ci 与测试读取、残缺 success receipt 均不能命中。跨 checkout 恢复后比较输出字节，证明缓存不嵌入临时绝对路径。

**验收与范围。** 同冻结树 `dev/checks` 只准备一次；第二次为可解释的 verified hit，cold miss 仍完整执行；renderer cold/warm 产物逐字节一致。改 npm 统一入口、renderer 构建及就近测试，不改变产品供应商、正式提示词或插件业务逻辑。

## 各类缓存键与失效规则

下表是完整的最低字段集合；实现发现新的实际输入须纳入 key 和负例，不能只用 Git commit、目录名或版本号。key 用规范编码后摘要，回执同时记录输入字段和输出摘要；秘密不得作为可读字段输出。按可证明的依赖闭包 allowlist 为每个 stage 定 key，不以完整 source.tar 摘要作为所有 stage 唯一 key，避免无关文档变化让全部工作失效。完整 archive/candidate 摘要仍作为来源记录，stage key 另外列出真正消费的路径、权限和字节摘要；依赖不能证明完整时保守 miss，不能静默省略。

工具链、版本属性、环境和文档也按实际消费范围选择：例如不读取 Android SDK 的 renderer 不把 SDK 变化纳入自己的 key，未使用的 version/code 属性不使纯源码检查失效。适配器需证明 allowlist 完整，并用逐项改动的正反例说明哪些变化必须失效、哪些无关变化应命中；不能只因路径在同一个目录就全部绑定或全部排除。

| 缓存/复用对象 | key 必含字段 | 失效与使用限制 |
| --- | --- | --- |
| 同事务 bundle 验证事实 | validator schema/recipe；规范 bundle 路径与文件身份；packageSha256、manifestSha256、releaseId、sourceVersion、完整文件清单；process nonce、installation transaction/generation、不可变作用域身份 | 仅内存、仅当前受控不变区间；解锁、修复、改字节/路径/身份、恢复或换进程立即失效；不能持久化为“以后不必哈希”的授权。 |
| CARD repair ZIP | schema/recipe、releaseId、manifestSha256、CARD 子清单的路径/长度/摘要、源内容根摘要、ZIP 格式与压缩参数 | 缓存字节大小/SHA、成员清单/内容与回执不符即 miss/隔离；源身份或 recipe 改变重新生成；活跃读者持有旧对象直到退出。 |
| npm 依赖树 | package.json 与 lockfile 原始字节摘要、npm/Node 精确版本及二进制身份、OS/architecture/ABI、安装 flags、影响解析/安装的白名单配置与 registry 来源身份、installer recipe/schema | 缺件/损坏、native ABI/平台变化或任何 key 字段改变即 miss；同 key 仅一 writer；只读租约期间不运行 ci；不把 npm 下载缓存当安装成功证明。 |
| renderer bundle | 三个原始输入 package.json/package-lock.json/bundle.cjs 及其导入资源；实际 Node/npm 版本与二进制身份、构建 OS/architecture/ABI 和 Windows→WSL fallback 路径、打包工具锁定依赖、完整 install/build flags、受控配置、recipe/schema、许可证生成规则 | bundle 或 NOTICES 缺失/损坏、输入/工具链改变、非确定性路径泄漏即 miss；输出须有独立可信绑定；消费时仍核验当前 classpath/source 关系。 |
| 固定模型物化结果 | 原模型下载 pin、完整 fetch recipe、解包工具/参数、目标布局、部署后每个路径/长度/摘要 | 不仅检查原压缩包；目标缺失/变更/链接、recipe/布局变化均失效；保持源码 archive 中的真实输入，不链接到可变主工作树。 |
| 公共源码验证证明 | 该 suite 的完整生产/测试/fixture/状态图依赖闭包，构建/验证 recipe、依赖锁、Gradle/JDK/Node/npm/Python/SDK/browser 版本、OS/architecture、有效 Gradle 属性与相关环境、必需 suite 集合、检查器 schema、输出/日志/回执摘要；source.tar/candidate 摘要另外记录来源绑定 | 测试或检查器更新也失效；无关文件只有在证明不属于闭包后才不影响此 key；缺回执、失败/取消、产物或环境漂移不复用；variant/签名/补丁/最终 ZIP 专属证明不归此类。 |
| 编译/封存 CI 产物 | source inventory、生产 sourceVersion、source.tar/desktop.tar/APK/ZIP 摘要、variant/version/code/channel/manifest URL、签名证书身份、构建 recipe/工具链、CI run/attempt 与产物生产者身份 | 消费者重新验证下载摘要和内嵌 source；新 run 的观测不能被旧报告冒名；公开审批与渠道指针不从 cache 恢复。 |

### 缓存生命周期状态机

这是每次缓存获取/生产操作的目标状态图，供实现后的测试读取，并发请求分别记 trace。对于内存验证事实，离开作用域就走失效；对于磁盘内容缓存，只有完整写入并验真后才能原子发布为可用。图不证明当前实现已通过。

```mermaid
stateDiagram-v2
  state "没有可用项" as Absent
  state "等待同键生产者" as Waiting
  state "持锁生成临时项" as Producing
  state "检查身份与真实字节" as Checking
  state "已验真可用" as Usable
  state "持有只读使用租约" as Using
  state "拒绝或隔离待清理" as Rejected
  [*] --> Absent
  Absent --> Producing: RPC01 获得独占生产权
  Absent --> Checking: RPC02 发现候选缓存
  Absent --> Waiting: RPC03 同键生产者占用
  Waiting --> Checking: RPC04 等到已封存候选
  Waiting --> Absent: RPC05 生产者失效且未封存
  Waiting --> Rejected: RPC16 等待期间取消
  Producing --> Checking: RPC06 完整写入临时产物
  Producing --> Rejected: RPC07 生产失败或取消
  Checking --> Usable: RPC08 身份字节与环境验真
  Checking --> Rejected: RPC09 错键损坏或路径非法
  Usable --> Using: RPC10 获取只读使用租约
  Using --> Usable: RPC11 使用完成并释放
  Usable --> Rejected: RPC12 作用域改变或发现漂移
  Using --> Rejected: RPC13 使用中漂移或取消
  Rejected --> Absent: RPC14 隔离坏项且清理已确认
  Usable --> Absent: RPC15 无活跃读者时受控淘汰
```

`RPC08` 对新生成项包括校验成功后的原子发布；对已有项只是验证后复用，不重写已封存回执。测试必须从真实文件、锁和消费者读取生成 trace，覆盖 miss→生成→命中、并发等待、半写入崩溃、坏缓存、取消、活跃读者期间禁止淘汰。修改观测摘要或删除退出回执的负对照须定位到对应 RPC 边。不得用图的最短路径自动制造“行为已通过”的记录。

`RPC14` 只能清理本操作拥有的临时项和租约；等待者取消不隔离、删除或解锁另一个仍活跃生产者的文件。缓存淘汰和坏项隔离也必须检查当前 writer/reader 所有权。

## RP04：冻结后并行，失败时先排空再退出

**当前入口。** `internal_build.build_internal` 的 `verify_frontend` 完成后才 `build_windows`；`channels.prepare_candidate` 等 Android 构建和补丁检查返回后才封 Windows。Gradle 已有 `parallel=true`、8 workers、build cache，不能把再次开启这些选项算作优化。

1. 先固定源码、编译产物、classpath 与 web assets，并证明后续消费者只读这些输入；生成器与编译步骤必须结束，不能在另一分支读取时继续重写 distribution。
2. 先完成依赖准备和独占的 quick UI；其中包含性能测量，不能与 Windows 重 IO 压缩并行。之后才将真实 host frontend 与冻结 distribution 的 Windows **计算型封包**分成独立工作/证据目录，以有限并发做 A/B；若具体 frontend 子项也要求性能隔离，继续保留独占。Android 最终补丁生成/验证与 Windows 封包可在公共产物准备后分支，但不得启动两个 Gradle 进程写同一 checkout。
3. 调度资源分成 compute、browser-timing、Windows-interactive。生产性能断言仍尊重 [CARD standaloneCheck](../../../plugin/standard/cards/format/build.gradle.kts) 的测量隔离；同 Windows 用户的 Explorer、热键和原生输入场景保留互斥。Package 内也有原生资源，不能凭名称把整套 Package 与 Interactive 放在同一桌面并发。
4. 每个分支返回产物身份、结果、子进程/资源退出事实和证据摘要。首个失败立即停止接纳新工作，向已启动分支发取消，等待退出并保留日志。子进程仍存活或资源状态未知时只能标记清理未完成，不能先删除工作目录、释放所有者锁或返回成功。
5. 汇总只接受同候选、同最终产物的完整必需分支。取消或失败分支不得被“其余分支成功”覆盖；原子封存和 latest 指针更新仅在 join 全部通过之后执行。

**负例。** 故意让 UI 失败而 Windows 子进程阻塞、让某个 child 忽略取消、让分支写入冻结 lib、返回另一 ZIP 的回执、漏一个 suite、让两个任务争用同 Explorer；应分别进入排空/阻断/拒绝，不伪造成功或误杀用户进程。退出身份须绑定 PID＋创建时间/owner，不能按宽泛进程名清理。

**验收与范围。** 用同一候选比较串行和受控并行，记录阶段重叠、资源占用与关键路径；并行造成性能测试噪声或资源冲突时保持相关步骤串行。只改发布 orchestration、进程生命周期与测试，不将任务时长超时放大来掩盖挂起。

### 候选任务调度状态机

```mermaid
stateDiagram-v2
  state "待固定输入" as Initial
  state "输入已固定" as Frozen
  state "必需分支运行中" as Running
  state "核对全部结果" as Joining
  state "私有候选可封存" as Ready
  state "正在取消并排空" as Draining
  state "退出未确认需恢复" as Blocked
  state "失败且资源已退出" as Failed
  [*] --> Initial
  Initial --> Frozen: RPS01 固定输入验真
  Initial --> Failed: RPS02 输入不完整或漂移
  Frozen --> Running: RPS03 取得资源并启动必需分支
  Frozen --> Draining: RPS12 启动期间失败或取消
  Running --> Running: RPS04 分支成功且保存回执
  Running --> Draining: RPS05 分支失败或用户取消
  Running --> Joining: RPS06 全部分支报告完成
  Joining --> Ready: RPS07 同产物完整门禁通过
  Joining --> Draining: RPS08 缺失失败或异源回执
  Draining --> Failed: RPS09 子进程资源退出已确认
  Draining --> Blocked: RPS10 清理超时或退出未确认
  Blocked --> Draining: RPS11 原事务恢复清理
  Ready --> [*]
  Failed --> [*]
```

`RPS04` 不是整个候选成功，`RPS06` 也不是验收通过。测试读取实际分支退出、文件和资源回执；注入一份“完成但未退出”的报告应被拒绝。`Blocked` 保留自己的锁/所有权与可恢复记录，不能让后继候选接管仍被占用的资源。

## RP05：internal 到 beta 复用公共检查，保留专属门禁

**当前入口。** [internal_build.gradle](../../../dev/release/internal_build.py) 执行 `verifyRelease + assembleInternal + installDist`；[android_publish.prepare](../../../dev/release/android_publish.py) 在新快照执行 `verifyRelease + installDist + assembleBeta`，另加 beta unit/lint。即使业务源码相同，variant、version/code、签名和 update URL 也可能不同。

1. 列出 `verifyRelease` 当前实际任务图，按“公共源码/确定性检查”“平台与变体”“具体产物/环境观察”分组，给每个必需 suite 一个 owner；不得简单增加 `-x test` 或跳过整个聚合任务。
2. 公共证明按完整 key 表记录生产源码、测试/fixture/图、工具链、环境、recipe 和结果。beta prepare 在读取内部候选时逐项验真；只在全部匹配时复用该项，并将其原回执摘要写入本次汇总。测试新增、recipe 改动或环境不符必须重新执行。
3. 当前平台需要的编译/装配继续按 Gradle inputs/cache 行为进行。保留 beta variant unit/lint、APK identity 与证书、内嵌渠道与 sourceVersion、version/code 单调、实际 baseline→candidate 补丁应用、最终 Windows ZIP 的 Package/Interactive 以及同 ZIP join。
4. Windows channel/releaseId/ZIP 字节变了就需要新产物身份与专属回执，不能把 internal ZIP 的通过记录改字段后当 beta 记录。普通公共验证证明也不授予任何发布权限。
5. 失败恢复复用同一私有 sealed output 与已验证阶段，不更改旧 seal、approval、baseline 或原历史回执。缺证据应重跑或拒绝，不补写“历史已通过”。

**负例。** 仅改一个测试或状态图、换 JDK/browser、改包 recipe、同 version 换源码、换签名/渠道/URL、替换 baseline、提交旧 ZIP 回执、删除一次工具生命周期观察，必须相应 miss 或拒绝。专属门禁故障时公共命中不能让候选成功。

**验收与范围。** 相同输入时公共项显示来源可核对的 hit，不再重新调度；任何单字段变更均能解释失效。修 `internal_build.py/channels.py/android_publish.py` 与分组验证入口、回执消费者和测试；不改发布审批政策、产品配置或静默选择 latest。入口显式转交 `--candidate`、最低版本号等条件，并核对它们与现有封存一致。

## RP06：CI 拆分 build/freeze，去掉重复调度

**当前入口。** [.github/workflows/verify-release.yml](../../../.github/workflows/verify-release.yml) 的 Linux job 先构建，再跑额外 lifecycle、host、frontend，225 行附近才冻结上传。Android WebView 与 Windows 都 `needs: linux`；把上传步骤移到同一 job 前面仍然不能解除 job 完成依赖。`verifyRelease` 已包含 CARD lifecycle，Linux 后续又调用一次；独立 card job 与 Linux 聚合也重复 standalone。

1. 拆出 compile/freeze producer：固定源码与工具链，完成编译、资源生成和必要的一致性检查，产出 `source.tar`、`desktop.tar`、`inputs.json`、Debug/instrumentation APK 及摘要。完整行为门禁归后继消费者，不能仍在 producer 里跑完全部 `verifyRelease` 再声称已解除等待。保持当前 [source_archive.write_ci_inputs](../../../dev/release/source_archive.py) 对实际 JAR 编译清单和归档输入的校验，不拿工作目录路径当已冻结身份。
2. Linux host/frontend、Android WebView、Windows 候选 build 分别下载并核对同一 producer 的摘要后运行。Debug 与 release 的 `updateManifestUrl` 不同，不能盲目合并为一条使用错误属性的 Gradle 调用。
3. Windows 构建只生成一次最终 ZIP，然后 Package 与 Interactive 可在**不同隔离 Windows runner/session**成为 sibling consumers；本机同桌面规则仍按 RP04 串行。最终 [verify_windows_receipts.py](../../../dev/release/verify_windows_receipts.py) 继续比较 packageSha256、manifestSha256、sourceVersion、releaseId 和完整必需 checks。
4. 去掉 Linux 第二次 `cardLifecycleCheck` 调度前，先确保第一次产生的真实观察和 XML 已上传、终态 gate 必需依赖仍完整。跨 job 的 CARD standalone 只保留一个 canonical owner；若保留早期诊断副本，标明这是主动选择的重复成本。不得通过取消 `outputs.upToDateWhen(false)` 把应真实产生的观察变成旧缓存。
5. 用任务/脚本清单核对 `verifyActivityView` 与 UI 聚合的重叠行为检查，拆分确定性生成校验和行为 suite owner。docs、Android update、真实导出、UI 负对照等现有必需门禁保持在最终 `verified` 的依赖集合。
6. final gate 在失败、取消或漏 job 时必须失败；不要用 `if: always()` 把失败依赖隐藏，也不要把 early artifact upload 解释为已验证或已发布。

**负例。** 下载被替换的 tar/APK/ZIP、同 run 但不同 attempt 的旧证据、删一个 required job、一个 sibling 失败/取消、另一候选 sourceVersion 混入、只上传而未验收的包，均不能通过 final gate。相同源码但不同环境的证明不能越过 key 检查。

**验收与范围。** 对一次相同 producer 产物验证所有消费者回执；工作流图能显示 build/freeze 后独立分支真实重叠，最终候选仍只对应一个 ZIP。修改 workflow、产物/回执校验与就近测试，不增加 publish permission、自动批准或自动 promote。

## RP07：公网完整回读的有界并发与安全续传

**现状与测量口径。** [android_transport.py](../../../dev/release/android_transport.py) 的 `Transport.download` 已经使用 512 KiB 分片和 `ThreadPoolExecutor(max_workers=5)`，不是完全串行下载；分片按序合并后核对整文件长度与 SHA-256。当前 Range 响应只检查 HTTP 206 和 body 长度，没有核对 `Content-Range`；全局临时缓存 key 只有 expected SHA＋chunk，已存在分片仅按大小命中，没有 URL、交易或验证 epoch。[channels.publish_sealed](../../../dev/release/channels.py) 要求完成后的重新验收读取新公网字节，但仅换目标临时目录不会隔离这份全局分片 cache。

2026-11-30 03:05:45 UTC 的只读缓存快照发现，对 beta154 ZIP 摘要对应的缓存有 125 个数值分片、共 65,536,000 字节（62.5 MiB），最后文件 mtime 为 02:51:56 UTC，未见该版本本地 `verified.json` 和 readback 目录，本地 beta latest 仍为 153。这只能说明当时本机留有分片且本地完成回执未形成，**不证明发布进程仍活跃、分片已验真、线上指针状态或实际吞吐**。模型描述的速度、百分比和“增加并发会更快”均未作为实测基线。

**正在进行的发布保持原样。** 本项优化不得重启、打断、清理其 cache 或修改并发；不得用额外大下载争抢其带宽。先在隔离 Transport 与受控 HTTP/HTTPS 服务中实现和验收，真实网络比较另选没有活跃发布的窗口，并保持只读。

实施步骤：

1. 给每次完整公网验证显式分配 readback identity，由调用方注入：schema/recipe、渠道、批准的 publication/seal 摘要、交易身份、验证目的（切换前、切换后、重新验收）、attempt epoch、规范公网 URL、expected length/SHA、分片策略和公开传输配置。属于同一未完成验证的重试才能续传；已经完成后的重新签发验证用新 epoch，必须重新读取公网字节，不能命中上一轮 completed ranges。
2. HEAD/Range/完整 GET 全部走真实读者的 HTTPS 公网入口，保留证书、主机名、协议和重定向约束。不能使用 origin-only curl、服务器本地文件/内网 hash、已封存本地包或普通 HEAD 结果替代公网内容读取。记录最终 URL、HTTP 状态和来源策略；保持 `asset_client(public=True)` 与上传/原站控制客户端的边界。
3. Range 必须精确核对 `Content-Range: bytes start-end/total` 的起点、终点、总长、HTTP 206、实际 body 长度和 identity 编码，且与冻结长度一致；不接受“同长度但错偏移”。服务器忽略 Range 返回 200 时，只能停止/排空其他分片后在新临时文件走完整 GET fallback，不能把整个文件当一块 append。416、总长变化、重叠/空洞和错误响应必须明确失败或重新开始同一验证，不从响应擅改批准的 expected identity。
4. 对每个完整分片记录受控来源上下文、offset/end/total、实际字节摘要、响应元数据和原子完成标记；半写文件不命中。per-attempt/per-artifact 锁防止并发写与跨验证复用，读取固定同一文件 handle 并拒绝链接/换文件。恢复时检查上下文、范围、实际长度和分片内容，缓存旁可共同修改的 metadata 不能独立证明公网真实性；最终仍须全量整文件 SHA。不能确认来源或身份时重新读取。
5. 保持可配置但有上限的并发、分片大小、重试次数、退避和总资源预算。先测连接建立、TLS、单片时间、请求数、网络有效字节/重试字节与合并开销，再比较连接复用、较大分片或并发调整；不默认把 5 改成 12/16，也不承诺它会更快。429/5xx 与临时网络错误使用有界退避，永久拒绝和格式错误不无休止重试。
6. 首个不可恢复失败停止调度并排空 curl/连接与写入者，保留已完成、同验证上下文的可恢复分片；未确认退出时不能清目录或报告恢复就绪。全片到齐后按严格连续范围合并到私有文件，核对总长和整文件 SHA 后原子发布本地 readback。整文件 SHA 错误不能续用同一批不可信片；旧的好 `verified.json`、readback 和渠道回执保持不变。
7. 保留 Android 更新器的真实整文件 GET 检查、同次批准、渠道基线 CAS、切换后的 manifest 再核对和所有公开产物回读；优化不能把部分下载或本地正确包当成发布通过。

**负例。** 本地服务分别返回 206 但错 offset/total、缺 `Content-Range`、同长坏字节、200 忽略 Range、416、压缩表示、断流、重复/遗漏分片、先正确后替换内容、错误 HTTPS/未批准重定向。另测跨渠道/URL/交易/验证 epoch 复用、篡改分片与 metadata、同大小恢复 mtime、并发双 writer、取消后迟到写入、新 reverify 偷用旧完整 cache。异常分片本身不得生成 verified 回执。对 200 忽略 Range，另设正例证明停止分片后重新发起完整 HTTPS GET、且整文件验真后才可成功；完整 GET 失败的反例仍不得生成回执。错误时保留上次好回执。具体测试跟随现有 [test_channel_promotion.py](../../../dev/release/test_channel_promotion.py)、[test_android_channels.py](../../../dev/release/test_android_channels.py) 和新增 transport 范围测试，不操作活服务。

**验收与边界。** 报告每一轮真实网络读取字节、复用字节及其原 attempt、重试、并发峰值、Range 观察、合并和最终 hash 结果。速度使用有起止时间的独立采样，静态 cache 大小不能换算为吞吐；新验收的 network bytes 不得靠继承旧缓存伪增。修改只限 Transport、readback 上下文/回执与测试，发布批准和活跃交易完全保留。

### 公网回读状态机

以下是 RP07 的目标状态图。分片的锁、临时写入和原子发布沿用 RPC 规则；进程取消与失败排空沿用 RPS 规则。未确认子进程退出时不能进入可续传的 Paused。

```mermaid
stateDiagram-v2
  state "待绑定公网验证" as Pending
  state "同验证分片读取中" as Fetching
  state "已排空可恢复" as Paused
  state "核对连续分片并合并" as Joining
  state "核对整文件身份" as Verifying
  state "完整公网回读已验真" as Verified
  state "验证失败且保留好回执" as Rejected
  [*] --> Pending
  Pending --> Fetching: RPD01 绑定批准身份与新验证上下文
  Fetching --> Fetching: RPD02 精确范围验真后原子保存
  Fetching --> Paused: RPD03 中断且子进程退出后保留进度
  Paused --> Fetching: RPD04 同一未完成验证安全续传
  Paused --> Rejected: RPD05 上下文漂移或片段不可信
  Fetching --> Joining: RPD06 所有范围完整到齐
  Joining --> Verifying: RPD07 连续范围和总长吻合
  Verifying --> Verified: RPD08 整文件公网身份验真
  Verifying --> Rejected: RPD09 整文件摘要不符
  Fetching --> Rejected: RPD10 协议或HTTPS身份校验失败
  Joining --> Rejected: RPD11 范围缺失重叠或长度变化
  Pending --> Rejected: RPD12 拒绝旧完成验证冒充新回读
  Verified --> [*]
  Rejected --> [*]
```

RPD10 的失败回执同样只能在 RPS 排空确认后完成；不得因本图画到 Rejected 就跳过实际资源退出。实现后由受控服务和真正 Transport 产生 trace，篡改一份 Content-Range 或删除最终 SHA 证据的负对照须拒绝。图解析不是网络吞吐或发布成功证据。


## 实施顺序和最终比较方法

按 RP00→RP01→RP02/RP03→RP04→RP05→RP06 分批提交，RP07 的公网回读可在没有活跃发布的独立测试窗口并行实施。RP01 的测试编排不依赖缓存，可以先验证；RP02/RP03 各自保持关闭缓存的基线入口，RP04 保留串行运行方式，便于同输入 A/B 和回退。ZIP 保持 Optimal 默认，除非以后把上传、完整公网读取和安装纳入同场测量，证明整条链确有收益并另行批准改变。

基准必须分两层：对哈希、repair 和观察窗口使用同一份 beta154 sealed ZIP、同一源码输入与固定工具链；对完整 orchestration 分别冻结 A/B 两树，保持应用 payload、目标版本/渠道、基线 APK、工具链和有效配置一致，仅允许审计过的 pipeline/tests 优化差异，并记录两份执行 recipe 摘要。脚本/安装器变化会使 sourceVersion 和 ZIP 改变，不能要求整轮包 SHA 相同，也不能混用旧 ZIP 收据。最终门禁始终验证各自真正生成的产物。

先执行一对 before/after，检查正确性和收益方向，再至少做 3 次 warm after 观察稳定性；要比较 p50，baseline 也须有对应重复样本（至少 3 次），单次基线不能叫 p50。cold 定义为本方案任务 cache namespace 的首次未命中，warm 为指定 key 和产物已经验真后的命中；报告每类实际样本数，cold 样本不足时只列原始值、不推导其分位数。不得清空用户全局 Gradle/npm 或 OS 缓存；两类均记录 OS 文件缓存未清理这一限制，不把第一次运行自动叫 cold。固定候选、机器/runner、CPU/IO 并发负载、工具链和参数，穿插 before/after 次序减少顺序偏差。真实 65 秒 scheduler 观察每次仍完整运行。

报告至少给出阶段 p50/max、每次原始值、cache hit/miss 及原因、总墙钟与 dependency critical path、锁等待和清理耗时。并行阶段不能直接相加当总耗时；不能把 195→65 理论差、27×单次 probe 或 compression 单项差直接算成总收益。波动大、环境不同或样本不足时标记未证实，不报百分比改善。

交付物应包含：

- 生产改动及逐项 RP 范围说明，未触及的业务行为和保留的门禁映射；并发工作树采用精确 diff/三方整合，不覆盖其他会话未交付修改。
- 真实 baseline/after 原始回执、统计脚本、源码/recipe/环境摘要、全部失败反例和可复现命令；测试不能通过删反例、放宽阈值或改为 skip 来变绿。
- `RPC01–RPC16`、`RPS01–RPS12`、`RPD01–RPD12` 的实际观察轨迹和覆盖说明；尚未覆盖的边明确列出，不生成假通过轨迹。
- 缓存关闭/损坏、分支失败和中断恢复仍正确的报告；任何资源退出未确认都保留证据而不宣称清理完成。
- 不含真实凭据、用户资料或发布授权的交接包。实际 promote 仍须按原流程另行批准。

## 测试接入位置与现有命令

模块测试随被测代码归属，新增缓存/调度/回读测试优先放 `dev/release/test_*.py` 与 `dev/checks/platform/windows`；通用状态图适配器使用 [readDocumentedMachine](../../../dev/checks/support/model/documented-machine.mjs)，章节为 `缓存生命周期状态机`、`候选任务调度状态机`、`公网回读状态机`，`labels` 使用测试固定的完整编号与中文标题。新适配器和执行入口须由实现方实际注册后记录，不能在报告中声称尚不存在的命令已运行。

实现状态图适配器时，将本页和相关脚本纳入对应 Gradle/CI 测试输入，并核对 `source_archive.py` 的冻结清单，证明隔离源码包能读取同一文档。仅文档能够解析不等于生产缓存、调度或回读行为已通过验收。

现有回归入口如下，按修改范围由实现方执行；本页编写过程没有运行完整门禁：

```sh
python3 -B -m unittest discover -s dev/release -p 'test_*.py'
node --test dev/checks/support/model/model.test.mjs dev/checks/support/model/documented-machine.test.mjs
npm run test:layout --prefix dev/checks
bash gradlew :verifyRelease
```

Windows 针对性验收沿用 [run-windows-candidate.ps1](../../../dev/release/run-windows-candidate.ps1)、[windows-contracts.ps1](../../../dev/checks/platform/windows/windows-contracts.ps1)、[windows-installation-contract.ps1](../../../dev/checks/platform/windows/windows-installation-contract.ps1) 和 relay 生命周期入口，在隔离候选中执行。发布事务回归保留 [test_channel_promotion.py](../../../dev/release/test_channel_promotion.py)、[test_publish_contract.py](../../../dev/release/test_publish_contract.py)、[test_source_archive.py](../../../dev/release/test_source_archive.py)、[test_internal_build.py](../../../dev/release/test_internal_build.py)、[test_windows_candidate.py](../../../dev/release/test_windows_candidate.py)；图与发布不变量继续服从[工程行为约定](../overview/engineering-contracts.md)。

