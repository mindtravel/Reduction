# Windows 安装验收断言清单

发版时，候选包先过七项 Windows 检查，再在本机真实安装一次。安装器和中继脚本「遇到这种状态该怎么办」的决定，由小文件夹具检查：几秒钟跑完，同一份源码每次结论相同。真实的停机、切换、回滚和计划任务只在最后的本机安装里执行一次。

七项检查的编号、套件、脚本和运行顺序只维护在 `dev/checks/platform/windows/checks.json`。Linux 的 `dev/release/windows_checks.py` 和 Windows 的 `dev/checks/platform/windows/windows-contracts.ps1` 都从这一份文件生成脚本列表和摘要；要加脚本或改顺序，只改这一处，不要在两个运行器里各写一遍。

```mermaid
flowchart LR
    A[候选包] ==> B[决定夹具<br/>INSTALL01 · RELAY01]
    B ==> C[界面与导出<br/>CARD01 · GESTURE01 · CAPTURE01 · SHELL01 · REPLY01]
    C ==> D[本机真实安装]
    B -. 任一决定不符 .-> X[停在这里，报出编号]
```

BUILD01、LIBRARY01 和 RELAY01 的进程部分原来在候选验收里各做一遍真实安装、打断和恢复，按 2026-12-05 两轮回执的时间戳，占一轮约十五分钟验收的大半。同一份源码两次运行在三个不同位置失败过，结论随机器负载变化，因此已退役，脚本已删除。下面三张表是退役前的逐条断言，保留作记录：哪些由夹具接手见「已由夹具覆盖的真实断言」一节，其余不再有自动检查。

类型只有两种：

- **DECISION**：结果只取决于文件、参数或已经读入的对象。
- **REAL**：需要真实安装、后端、JVM、端口、SSH 子进程或计划任务。

表中的位置指向退役前的脚本行号。

## 已退役：BUILD01

| ID | 断言（证明什么） | 类型 | 耗时线索 | 位置 |
| --- | --- | --- | --- | --- |
| BUILD01-01 | 夹具目录必须是新目录、不能是重解析点且为空 | DECISION | 瞬时 | `windows-package-contract.ps1:11` |
| BUILD01-02 | 共享包不能同时用外部安装器覆盖 | DECISION | 瞬时 | `windows-package-contract.ps1:23` |
| BUILD01-03 | 封存包的 `release-manifest.json` 与文件哈希一致 | DECISION | 随包大小做哈希，未计秒 | `windows-package-contract.ps1:26` |
| BUILD01-04 | internal/beta 安装器使用独立 profile，不共用 stable 安装或资料库 | REAL | 真实安装器加后端启动，未写超时 | `windows-package-contract.ps1:30`、`:46` |
| BUILD01-05 | 首次安装后 HTTP 返回的发布身份与包一致 | REAL | `Invoke-RestMethod` 5 秒超时 | `windows-package-contract.ps1:53` |
| BUILD01-06 | 当前 release 声明了 `Restore-CardRuntime` 能力 | DECISION | 瞬时 | `windows-package-contract.ps1:56` |
| BUILD01-07 | 删掉封存 CARD 的 `node.exe` 后，启动器会重建它 | REAL | 启动器真实启动后端，未写超时 | `windows-package-contract.ps1:60` |
| BUILD01-08 | 重建后 HTTP 身份仍是同一发布 | REAL | 5 秒超时 | `windows-package-contract.ps1:65` |
| BUILD01-09 | 不透明源（`Origin: null`）可带 CORS 加载 WebGazer 模型 | REAL | 5 秒超时 | `windows-package-contract.ps1:68` |
| BUILD01-10 | 不透明源不能读取 `desktop.js`（403） | REAL | 5 秒超时 | `windows-package-contract.ps1:75` |
| BUILD01-11 | 端口被别的进程占用时以 `different backend` 拒绝 | REAL | 真实监听端口加安装器 | `windows-package-contract.ps1:91` |
| BUILD01-12 | 激活失败后回滚把每个激活文件恢复到原字节 | REAL | 失败激活后再比较文件 | `windows-package-contract.ps1:98` |
| BUILD01-13 | 回滚后 HTTP 身份仍是原发布 | REAL | 5 秒超时 | `windows-package-contract.ps1:103` |
| BUILD01-14 | 当前 release 带有 `Recover` 参数 | DECISION | 瞬时 | `windows-package-contract.ps1:106` |
| BUILD01-15 | 后端进程清单不可用时激活保持 pending，候选 receipt 和回滚副本不变 | REAL | 真实候选后端；`Invoke-RestMethod` 5 秒 | `windows-package-contract.ps1:115` |
| BUILD01-16 | 未确认停止时重试 `-Recover` 仍不修改激活 | REAL | 同上 | `windows-package-contract.ps1:136` |
| BUILD01-17 | 存在 pending recovery 时普通启动器拒绝进入 | DECISION | 只读目录是否存在 | `windows-package-contract.ps1:145` |
| BUILD01-18 | 重试恢复会停掉候选、退出进程并清除日志 | REAL | `-Recover`、进程退出检查 | `windows-package-contract.ps1:150` |
| BUILD01-19 | 恢复后每个激活文件回到原字节 | REAL | 恢复后比较文件 | `windows-package-contract.ps1:153` |
| BUILD01-20 | 恢复后 HTTP 身份仍是原发布 | REAL | 5 秒超时 | `windows-package-contract.ps1:158` |
| BUILD01-21 | 再次 `-Recover` 幂等 | REAL | 第二次恢复 | `windows-package-contract.ps1:159` |
| BUILD01-22 | 已停止的原后端保持停止；占用原端口的无关进程在回滚后仍存活 | REAL | 真实端口和进程检查 | `windows-package-contract.ps1:162` |

`:178` 起的 `finally` 只做清理（`-Recover`、停止启动器），不是断言。

## 已退役：LIBRARY01

| ID | 断言（证明什么） | 类型 | 耗时线索 | 位置 |
| --- | --- | --- | --- | --- |
| LIBRARY01-01 | 共用同一不可变包时不能用外部覆盖 | DECISION | 瞬时 | `windows-library-rollback.ps1:18` |
| LIBRARY01-02 | 两个包都必须是 schema 2 且声明当前资料库恢复能力 | DECISION | 瞬时 | `windows-library-rollback.ps1:26` |
| LIBRARY01-03 | 同包回滚走当前写入契约（含初始 seed），只有旧归档才用历史 `saveCard` | DECISION | 瞬时 | `windows-library-rollback.ps1:66` |
| LIBRARY01-04 | 原包安装后由来源包的写入 receipt 创建合成卡片 | REAL | 真实安装器加后端 | `windows-library-rollback.ps1:97` |
| LIBRARY01-05 | 历史归档用 `saveCard` 作为唯一旧路径 | REAL | 只有不同归档才走，真实后端 | `windows-library-rollback.ps1:103` |
| LIBRARY01-06 | 98311 字节的原始附件可写入 | REAL | 真实后端 | `windows-library-rollback.ps1:106` |
| LIBRARY01-07 | 基线 schema 3、卡 id、正文、唯一原始附件挂载不变 | REAL | 读 SQLite 和 bridge | `windows-library-rollback.ps1:87`、`:111` |
| LIBRARY01-08 | 下载回来的附件字节与原始哈希一致 | REAL | HTTP 下载 | `windows-library-rollback.ps1:92` |
| LIBRARY01-09 | 激活在候选写入后于 Verifying 中断；运行中的确实是候选 release | REAL | 真实候选后端 | `windows-library-rollback.ps1:124` |
| LIBRARY01-10 | 原检查点损坏时激活保持 pending，不被当作成功 | REAL | 真实失败激活 | `windows-library-rollback.ps1:149` |
| LIBRARY01-11 | 未验证的恢复没有破坏候选写入 | REAL | 读候选数据库 | `windows-library-rollback.ps1:154` |
| LIBRARY01-12 | 损坏的原始快照被拒绝，候选数据仍是 schema 3 | REAL | `-Recover` 读检查点 | `windows-library-rollback.ps1:156` |
| LIBRARY01-13 | 恢复有效快照后原后端、原卡和原附件都回来 | REAL | 真实后端和 SQLite | `windows-library-rollback.ps1:161` |
| LIBRARY01-14 | 候选写入保留在 `candidate.json` 指向的副本里 | REAL | 读保留副本 | `windows-library-rollback.ps1:165` |
| LIBRARY01-15 | 成功升级启动候选并保留原卡和附件 | REAL | 真实安装器和后端 | `windows-library-rollback.ps1:170` |
| LIBRARY01-16 | 成功升级不遗留临时检查点（恢复目录恰好一个） | REAL | 真实升级后列目录 | `windows-library-rollback.ps1:173` |

`:176` 起的 `finally` 只停止启动器。

## 已退役：RELAY01 relay contract

| ID | 断言（证明什么） | 类型 | 耗时线索 | 位置 |
| --- | --- | --- | --- | --- |
| RELAY01-C01 | 升级测试必须同时给两个包安装器 | DECISION | 瞬时 | `windows-relay-contract.ps1:17` |
| RELAY01-C02 | 未配置的 relay 执行 pause/activate/restore 不留下状态 | DECISION | 无后端，瞬时 | `windows-relay-contract.ps1:53` |
| RELAY01-C03 | 升级要两个当前 schema、带 relay 恢复的包 | DECISION | 瞬时 | `windows-relay-contract.ps1:57` |
| RELAY01-C04 | 旧包安装器启动旧后端，健康协议为 v2 | REAL | 真实后端，`Await` 默认 35 秒 | `windows-relay-contract.ps1:63`、`:111` |
| RELAY01-C05 | 注入失败前运行的是候选 release | REAL | 真实候选后端 | `windows-relay-contract.ps1:118` |
| RELAY01-C06 | 包安装器在候选启动后遇到一次注入失败 | REAL | 真实安装器 | `windows-relay-contract.ps1:127` |
| RELAY01-C07 | 包回滚恢复原 relay 适配器、后端身份、无 pending、健康 v2 | REAL | 5 秒超时 | `windows-relay-contract.ps1:131` |
| RELAY01-C08 | 包切换成功后身份、适配器哈希和健康都是 v3 | REAL | 5 秒超时 | `windows-relay-contract.ps1:136` |
| RELAY01-C09 | 升级不改 relay 配置、令牌、身份文件和 known-hosts 的哈希 | REAL | 升级后比较文件 | `windows-relay-contract.ps1:140` |
| RELAY01-C10 | 配置 relay 启动并健康后，安装的 B 载荷仍与封存清单一致 | REAL | 真实安装加 HTTP 后校验 | `windows-relay-contract.ps1:141` |
| RELAY01-C11 | pause 把适配器停到既非旧版也非新版的状态 | REAL | 真实进程 | `windows-relay-contract.ps1:149` |
| RELAY01-C12 | activate 后适配器为新版，健康协议为 v3 | REAL | 真实进程 | `windows-relay-contract.ps1:153` |
| RELAY01-C13 | 新的原始分片路由到达真实后端 | REAL | 真实 HTTP 和后端 | `windows-relay-contract.ps1:156` |
| RELAY01-C14 | 第一次 pause 被中断后仍持有出站请求；重试等它退出并在退出后才结束 | REAL | `Await` 35 秒、`WaitForExit(15000)` | `windows-relay-contract.ps1:161`、`:192` |
| RELAY01-C15 | restore 恢复旧适配器、旧 supervisor 和 v2 健康 | REAL | 真实进程 | `windows-relay-contract.ps1:200` |
| RELAY01-C16 | restore 不改 relay 绑定和凭据哈希 | REAL | 恢复后比较文件 | `windows-relay-contract.ps1:203` |
| RELAY01-C17 | 已停止的 relay 不会被 capture/pause/activate 重新拉起 | REAL | 真实端口检查 | `windows-relay-contract.ps1:204` |
| RELAY01-C18 | 无关监听者占用 relay 端口时不被干扰，capture 以 `different process` 拒绝 | REAL | 真实端口 | `windows-relay-contract.ps1:213` |

`:220` 起的 `finally` 只收尾恢复、停任务和删夹具。

## 已退役：RELAY01 relay lifecycle

| ID | 断言（证明什么） | 类型 | 耗时线索 | 位置 |
| --- | --- | --- | --- | --- |
| RELAY01-L01 | Java supervisor 的三个值要么全给，要么全不给 | DECISION | 瞬时 | `windows-relay-lifecycle.ps1:6` |
| RELAY01-L02 | 证据目录必须是空目录 | DECISION | 瞬时 | `windows-relay-lifecycle.ps1:12` |
| RELAY01-L03 | 用 Java 状态时还必须给 `RelayLibrary` | DECISION | 瞬时 | `windows-relay-lifecycle.ps1:19` |
| RELAY01-L04 | relay 状态必须含 schema 1、各字段、合法 state 和 starts | REAL | 需要真实 JVM 调 Status | `windows-relay-lifecycle.ps1:57` |
| RELAY01-L05 | 四个隔离夹具同时启动并 ready，B 的 supervisor 可识别（RL01） | REAL | `Await` 默认 35 秒 | `windows-relay-lifecycle.ps1:175` |
| RELAY01-L06 | 杀掉 supervisor 后计划任务拉起新 supervisor，旧监听者退出（RL02） | REAL | 最多 95 秒 | `windows-relay-lifecycle.ps1:182` |
| RELAY01-L07 | 杀掉监听者后恢复；有源地址后真实 SSH 子进程启动（RL03） | REAL | 多段 10 秒等待，默认 35 秒 | `windows-relay-lifecycle.ps1:196` |
| RELAY01-L08 | 杀掉 SSH 子进程后 supervisor 启动新的（RL03） | REAL | 10 秒加默认等待 | `windows-relay-lifecycle.ps1:234` |
| RELAY01-L09 | 重复 Start 不产生第二个 supervisor（RL04） | REAL | 真实进程 | `windows-relay-lifecycle.ps1:245` |
| RELAY01-L10 | Pause 停掉进程；外来 token 的 Resume/Pause/Start 被拒且不改 `owner.json`（RL06） | REAL | `Await` 默认 35 秒 | `windows-relay-lifecycle.ps1:252` |
| RELAY01-L11 | 共享暂停的 C 的旧 Resume 无法复活它（RL08） | REAL | 真实进程 | `windows-relay-lifecycle.ps1:268` |
| RELAY01-L12 | Stop 停掉进程；已停的 A/C 不会被重新拉起（RL05） | REAL | 真实进程 | `windows-relay-lifecycle.ps1:272`、`:329` |
| RELAY01-L13 | 65 秒观察窗内 A/C/D 保持停止，B 一直健康且 pid 不变（RL09） | REAL | 至少 65 秒 | `windows-relay-lifecycle.ps1:276`、`:323` |
| RELAY01-L14 | 原 pause token 的 Resume 启动原服务（RL07） | REAL | `Await` 默认 35 秒 | `windows-relay-lifecycle.ps1:327` |
| RELAY01-L15 | C 能被显式重新启动 | REAL | `Await` 默认 35 秒 | `windows-relay-lifecycle.ps1:328` |
| RELAY01-L16 | 收尾时独立的 B 仍健康、pid 不变 | REAL | 真实进程 | `windows-relay-lifecycle.ps1:333` |
| RELAY01-L17 | 清理后无 supervisor/监听者/SSH/后端/peer 残留，计划任务删除有证据 | REAL | 真实进程表和任务表 | `windows-relay-lifecycle.ps1:337`、`:383` |

## 安装器恢复决策夹具

`dev/checks/platform/windows/windows-activation-decisions.ps1` 用同一思路测 `platform/windows/install-package.ps1` 里恢复开始前的决定：小文件代替 bundle 和 journal，读取函数体但不执行脚本顶层，进程表用空桩。它不需要安装器、后端、JVM、端口或计划任务。

| ID | 决定 | 对应生产代码 |
| --- | --- | --- |
| AD01 | format 1 的未完成激活要找原包，不由新包猜 | `install-package.ps1:164` |
| AD02 | 只接受 format 2，其他格式拒绝 | `install-package.ps1:165` |
| AD03 | journal 记录的安装目录必须与当前安装一致 | `install-package.ps1:165` |
| AD04 | 目录末尾分隔符会被规范化，等价路径仍接受 | `install-package.ps1:165` |
| AD05 | journal 必须给出完整候选（`Java`、`Library`、`DataHome`） | `install-package.ps1:166` |
| AD06 | `backendRunning`/`petRunning` 必须是布尔值 | `install-package.ps1:167` |
| AD07 | journal 的文件集合必须与激活文件集合完全一致 | `install-package.ps1:168` |
| AD08 | 候选 bundle 必须位于本安装的 `bundles` 下 | `install-package.ps1:171` |
| AD09 | bundle 目录名必须是 release id | `install-package.ps1:173` |
| AD10 | 激活快照字节与 journal 不符时按文件名拒绝 | `install-package.ps1:179` |
| AD11 | 目标文件变成既非旧版也非新版的第三版时拒绝 | `install-package.ps1:190` |
| AD12 | 个人资料库检查点哈希不符时拒绝 | `install-package.ps1:208` |
| AD13 | 设置转换检查点哈希不符时拒绝 | `install-package.ps1:211` |
| AD14 | 活动 receipt 已是新版本时只退役 journal，不改活动 receipt | `install-package.ps1:185` |
| AD15 | 端口被非本安装后端的程序占用时以 `different backend` 拒绝 | `start-windows.ps1:90` |

以下决定和动作缠在同一个函数体里，本任务不重构安装器，先记录它们需要的接缝：

- **`Clear-ActivationSnapshot` 的退役目录名校验**（`install-package.ps1:93-94`）：函数自己生成 `.activation-finished-<guid>` 名字，外部无法传入非法名字，因此只测到合法名字会被清理（AD14），非法名字分支无法从输入触发。最小接缝：把“给定已解析路径，是否为本安装下合法退役目录”拆成纯函数，夹具传入构造路径即可覆盖拒绝分支。
- **个人资料库和设置检查点在恢复动作之后才校验**（`install-package.ps1:204-213`）：要走到校验点会先调用 `Invoke-PublicRelay pause`、停宠物和后端。AD12/AD13 用空进程表和缺失 relay 状态把这些动作变成无副作用，但仍调用了 `Stop-*` 函数。若希望安装器从不碰进程的纯函数开始校验，最小接缝是把 journal 检查点与快照文件比对提前到任何 stop 调用之前，或抽成 `Test-RecoveryCheckpoints`。
- **“端口属于不同后端”的完整判断**（`start-windows.ps1:90-96`）：`Find-Backend` 嵌在 `Start-InstalledReduction` 里。AD15 通过桩替换 `Get-NetTCPConnection`/`Get-ActivationBackends` 调用了同一个决定，但没有执行真实 `Get-ActivationBackends` 的命令行匹配。若要让夹具覆盖那段匹配，最小接缝是把 `Get-ActivationBackends` 的纯匹配部分抽成接受进程行数组的函数。

## 已由夹具覆盖的真实断言

退役的真实断言里，由夹具接手的决定：

- BUILD01-11（占用端口以 `different backend` 拒绝）← AD15。
- BUILD01-12、BUILD01-19（回滚/恢复把激活文件恢复原字节）中的快照比对 ← AD10、AD11、AD14 覆盖恢复前的接受与拒绝决定；真实回滚动作不再有自动检查，由本机安装阶段观察。
- BUILD01-15、BUILD01-16 的前置判断“活动 receipt 与 staged receipt 相同则只退役 journal” ← AD14。
- LIBRARY01-10、LIBRARY01-12 中“损坏检查点被拒绝” ← AD12、AD13；真实数据库恢复和候选编辑保留不再有自动检查。
- RELAY01-C02 的“未配置 relay 不留下状态”与恢复 journal 无关，未由本夹具覆盖。

## 运行

在 Windows 上直接运行；不需要安装包：

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File dev\checks\platform\windows\windows-activation-decisions.ps1
```

INSTALL01 在安装计划检查之前运行同一脚本（脚本列表见 `dev/checks/platform/windows/checks.json` 的 `INSTALL01` 条目，两个运行器共用）。脚本默认从自身位置推断 `platform/windows`，也可用 `-PlatformRoot` 指向另一份平台脚本。
