# 手机转发守护进程

手机不在电脑旁边时，要靠电脑主动拉出的一条 SSH 隧道连回来。这条隧道得一直有人看着：断了重连，电脑重启后自己起来，你停用或升级时干净退出。负责"看着"的程序就是转发守护进程。

以前它是两个 PowerShell 脚本加一个 Windows 计划任务。计划任务每分钟检查一次，所以它恢复一次要等一分钟，验证它也只能真的杀进程再等一分钟，而且每次触发都可能闪一个窗口。现在守护进程是一个随包发行的 JVM 程序：它自己重启子进程，计划任务只在你登录时把它拉起来一次。

```mermaid
flowchart LR
  Task[登录时的计划任务] ==>|启动一次| Supervisor[守护进程]
  Supervisor ==>|拉起并看护| Listener[本机监听器]
  Supervisor ==>|拉起并看护| Tunnel[SSH 隧道]
  Owner[启用 / 停用 / 暂停] -.->|写入意图| Intent[(owner.json)]
  Supervisor -.->|读取意图| Intent
```

## 三层，各自能单独验证

守护进程做两件性质不同的事：**决定**该做什么，和**动手**去做。以前这两件事写在一起，要验证决定就只能连系统一起真跑。现在分开。

| 层 | 负责 | 不碰什么 | 怎么验证 | 在哪跑 |
| --- | --- | --- | --- | --- |
| 意图与决策 | 运行、暂停、停用三种意图的转换，暂停令牌的归属，子进程退出后隔多久重启 | 文件、进程、时钟 | 纯函数测试，时间由测试给出 | 任何机器，毫秒级 |
| 进程看护 | 按决策拉起、结束、替换子进程；确认旧进程确实退出 | 计划任务、注册表 | 用假的可执行程序当子进程 | Linux 和 Windows，几秒 |
| 状态报告 | 把意图、源地址、守护进程身份和两个子进程的启动/退出写成 `status.json`，保留受限的 stderr 尾部 | 决策、进程控制、清理记录 | 假时钟与假启动器检查 start → ready → exit → restart；无守护进程时读回 null/absent | Linux，毫秒级 |
| Windows 接入 | 登录时启动、无窗口、卸载时注销 | 决策 | 注册、读回、注销 | 仅 Windows，十几秒 |

## 状态机

意图只有三个状态，转换沿用原有编号。

```mermaid
%%{init: {"layout": "elk", "state": {"rankSpacing": 140, "nodeSpacing": 140}}}%%
stateDiagram-v2
    direction LR
    state "已停用" as Stopped
    state "运行意图生效" as Running
    state "安装事务暂停" as Paused
    [*] --> Stopped
    Stopped --> Running: RL01 显式启用
    Running --> Running: RL02 守护进程异常退出后恢复<br/>RL03 子进程异常退出后恢复<br/>RL04 重复启动保持单实例
    Running --> Stopped: RL05 主动停用并确认进程退出
    Running --> Paused: RL06 安装事务暂停
    Paused --> Running: RL07 同事务恢复且运行意图仍有效
    Paused --> Stopped: RL08 暂停期间停用后完成事务
    Stopped --> Stopped: RL09 停用状态下任何触发都不启动
```

每条边由哪一层负责、用什么证据判断：

| 边 | 负责层 | 判断依据 |
| --- | --- | --- |
| RL01 | 决策 | 写入的意图为 Running，且没有未结束的暂停 |
| RL02 | 进程看护 + Windows 接入 | 守护进程被结束后，下一次登录触发或显式启用得到一个不同的进程；期间子进程随旧守护进程一并结束 |
| RL03 | 进程看护 | 某个子进程退出后，在退避时间内出现一个不同的子进程；另一个子进程不受影响 |
| RL04 | 决策 + 进程看护 | 意图已是 Running 时再次启用，守护进程与子进程的身份都不变 |
| RL05 | 决策 + 进程看护 | 意图为 Stopped，先通知所有子进程停止，再在共同期限内逐一确认。守护进程和全部子进程都已退出才算完成 |
| RL06 | 决策 | 令牌格式正确，且当前没有属于别的事务的暂停；意图保留原值，进程全部退出 |
| RL07 | 决策 | 只有持有同一令牌的事务能解除暂停；解除后按保留的意图决定是否启动 |
| RL08 | 决策 | 暂停期间收到停用，再用原令牌恢复，结果是 Stopped，不启动 |
| RL09 | 决策 | 意图为 Stopped 或 Paused 时，启动入口被调用任意多次都立即返回，不产生子进程 |

失败去向：令牌不属于当前事务时拒绝，意图文件不变；子进程拉不起来时按退避重试，意图不变；确认不了旧进程退出时报告"未确认"，不声称已停用。

## 决策是一个纯函数

```
decide(意图, 观察到的子进程状态, 当前时间) → 动作列表
```

动作只有四种：启动监听器、启动隧道、结束某个子进程、等到某个时间再看。它不读文件、不看时钟、不起进程。测试直接给它输入，核对输出。

"停用后 65 秒内不得复活"在这一层变成：对 Stopped 意图，无论时间参数取什么值，动作列表里都没有"启动"。不再需要真的等 65 秒。

## 实现约定

- 模块 `platform/relay-supervisor`，只依赖 Kotlin 标准库和 `org.json`，不依赖 `plugin/` 和 `app/`。
- 意图文件沿用 `public-sync/owner.json` 的现有字段（`schema`、`identity`、`desired`、`pause`、`completedPause`、`runtime`），已安装用户不需要迁移。
- 包装里的 `ReductionWorkspace.exe` 只提供受限工作区进程的作业模式，没有可供任意子进程使用的"加入 kill-on-close 作业"入口，因此本任务不新增原生代码。守护进程正常退出时靠 shutdown hook 结束自己的后代；被强制杀死时，等待计划任务把守护进程重新拉起来。新守护进程启动后读取 `public-sync/children.json` 里记录的"进程号加启动时间"，只结束启动时间相同的遗留子进程并清空该文件，然后才拉起自己的子进程。计划任务的一分钟重复和失败重启是这段兜底的唯一来源。`children.json` 是遗留子进程清理的唯一来源；`status.json` 只供读取，不参与清理。
- 进程身份用"进程号加启动时间"，只看自己拉起或记录过的进程，不扫描全机进程表。
- `--operation Status` 只读 `public-sync/status.json` 并打印一行 JSON，不询问运行中的进程。运行中的守护进程用 `runtime.api.io.UserFile`（`BackupThenOverwrite`）在意图、源地址或任一子进程状态变化时原子重写该文件；`supervisor` 记录当前守护进程，`starts` 统计本次守护进程启动以来的拉起次数。拿不到 `supervisor.lock` 时，`supervisor` 报 null、两个子进程都报 absent，旧文件不作数。
- 监听器与隧道分别把 stderr 追加到 `public-sync/listener.err.log` 和 `transport.err.log`；文件超过 256 KiB 时只留最后 64 KiB。`lastExit.error` 取子进程退出前最后一行非空 stderr，去掉 `Bearer …` 后截到 300 字符。
- 监听器就绪由注入的 `isListening(port, ownerPid)` 每轮判断：真实实现向 `127.0.0.1:<LocalPort>` 发起回环 TCP 连接，并确认自己拉起的进程仍存活；JVM 无法证明套接字所有者时，精确的 owner-pid 校验留给 Windows 接入任务。就绪前只等待，不启动隧道。
- 隧道每轮重新查询注入的 `sourceAddress()`；没有首选 IPv4 地址时只等待，不启动隧道。
- 停止时先记录监听器的后代进程，再结束后最多等 `drainTimeoutMillis`（默认 68000）让其退出；仍有存活后代就报"未确认"，不声称已停用。
- RL05 回归覆盖监听器等待隧道关闭的情形。旧实现等待监听器时还没有通知隧道，可能耗尽两者共用的退出期限。测试检查第一次等待时两者均已收到停止通知，另用真实进程确认孙进程退出和排空超时。
- Python 运行时先用 `-B -I -c 'import sys; print(sys._base_executable)'` 解析基础可执行文件；命令失败或结果路径不存在都报"Python runtime is unavailable"。
- `--operation Stop`（以及暂停、移除或恢复到 Stopped）写入意图后，在 `public-sync/` 写停止标记，并等待取得 `supervisor.lock`（上限 `stopTimeoutMillis`）；拿不到锁时退出码为 1，并报"Relay supervisor exit is unconfirmed"。
- 监听器与隧道的 argv 与 `supervise.ps1` 逐项一致，包含 `-F NUL`、`BatchMode=yes`、`IdentitiesOnly=yes`、`StrictHostKeyChecking=yes`、`UserKnownHostsFile=…`、`ExitOnForwardFailure=yes` 以及后续选项和顺序。
- 退避时间、关停与排空等待上限、停止标记轮询间隔等数值写在 `public-sync.json`，产品默认值不变；测试传入小值。
- 守护进程通过包内自带的 JRE 以无窗口方式启动。
- `owner.ps1` 保留七个操作参数，只负责计划任务的注册、启用、停用、启动、注销和状态读取；意图转换、校验与进程停止都交给守护进程。`supervise.ps1` 只保留参数转发：旧的计划任务和旧调用方仍然能按原方式启动或停止。这样已注册的计划任务和安装脚本的调用方式不变。

## 升级到一半时，看门程序算哪个版本的

你开着手机转发升级 Reduction。安装器先暂停转发，换上新版本的程序，确认新后端起来，再恢复转发，最后才把"当前安装的是哪一版"登记下来。也就是说，有一小段时间里新程序已经在跑，登记却还写着旧版本。

Beta 1.0.161 就坏在这一小段：安装器想看一眼转发的状态，新脚本却照着登记去旧版本的目录里找看门程序，旧版本没有，升级于是失败，转发也停着没恢复。

规则只有一条：**脚本只用和它自己同一版的看门程序。**

管理脚本 `owner.ps1` 和看门程序装在同一个版本目录里。它从版本目录里运行时，就用这个目录里的看门程序，不去查登记。安装器换版本时，从头到尾调用的都是新版本目录里的那份脚本，所以查询、暂停、停止、恢复、移除用的都是新版本，而新版本的文件在整个安装过程中一直在磁盘上。

只有两处例外：

- 安装目录里还留着一份 `owner.ps1` 的副本，给开机启动和旧入口用。它周围没有版本目录，所以按登记找；登记在安装结束后才会更新，那时两者一致。
- 升级失败、退回旧版本之后，由旧版本自己的脚本把转发接回去。

认领计划任务不看版本：任务名由"当前用户和安装目录"算出，再核对运行账户。任务指向哪个版本目录不影响它是不是我们的，因为那个目录可能已经随旧版本删掉了。

```mermaid
stateDiagram-v2
    direction LR
    state "旧版本在跑，登记是旧版本" as Old
    state "新程序已换上，登记还是旧版本" as Half
    state "新版本在跑，登记是新版本" as New
    [*] --> Old
    Old --> Half: RU01 RU02 新版本的脚本暂停转发
    Half --> New: RU01 RU02 新版本的脚本恢复转发
    Half --> Old: RU02 失败后由旧版本的脚本接回
    New --> New: RU03 安装目录里的副本按登记找到新版本
    Half --> Half: RU04 副本指到没有看门程序的版本，报错并指明
    New --> New: RU05 认领任务，不看它指向哪个目录
    Half --> Old: RU06 看门程序失败或不回应，脚本报错返回
```

| 边 | 判断依据 |
| --- | --- |
| RU01 | 登记指向没有 `entry-points.json` 的版本时，版本目录里的脚本对七种操作解析出的 Java、类路径和计划任务动作都在它自己的版本目录里 |
| RU02 | 安装钩子里没有一处直接调用安装目录里的副本；交还给副本只发生在退回旧版本之后 |
| RU03 | 副本拿到指定的登记时，解析出那一版的目录 |
| RU04 | 副本指到没有 `entry-points.json` 的版本时，错误信息写出那个文件的路径；不推导入口 |
| RU05 | 指向已删除目录的 Java 任务、旧版 PowerShell 任务都被认领；别的安装目录的任务、运行别的程序的任务被拒绝 |
| RU06 | 被调用的程序以 20 万字符的错误输出失败时，脚本几秒内返回，退出码和两路输出完整；程序一直不回应时，脚本在时限到达后停掉它并报错 |

这六条由 `dev/checks/platform/windows/windows-relay-upgrade-contract.ps1` 检查。它只摆几个小文件、直接调用脚本里的函数，不运行安装器，不启动后端或看门程序，几秒钟跑完。RELAY01 只覆盖源地址和升级到一半时的版本决策（RU01–RU06），不启动看门程序，也不执行跨版本升级。

## 验收

| 检查 | 位置 | 覆盖 |
| --- | --- | --- |
| 决策单元测试 | `platform/relay-supervisor/test` | RL01、RL04–RL09 的全部转换与拒绝，RL03 的退避，监听器就绪与未就绪，源地址消失与恢复 |
| 进程看护集成测试 | 同上，用假子进程与真实孙进程 | RL02 的子进程随守护进程结束、RL03 的替换、RL05 的退出确认；停止等待孙进程退出，排空超时报未确认 |
| 命令构造测试 | 同上 | Python 基础可执行文件解析成功、非零退出和路径缺失；监听器与隧道 argv 与 `supervise.ps1` 逐项相等 |
| 停止操作测试 | 同上，用运行中的守护进程 | `--operation Stop` 在一秒内停住运行中的守护进程并等它退出；锁被占住时报未确认 |
| 状态与错误日志测试 | `platform/relay-supervisor/test`，假时钟、假启动器和真实子进程 | 启动 → ready → 退出码与最后一行 stderr → 重启时 `starts` 增加且 pid 改变；无守护进程时旧 `status.json` 仍报 null/absent；日志限长保留尾部；真实子进程的非零退出留下最后一行；`Bearer xyz` 被脱敏 |
| Windows 接入冒烟 | `dev/checks/platform/windows/windows-relay-task.ps1` | 任务注册为隐藏、登录触发、读回与注销；只用一次性身份 |

前五项进入每次提交的门禁。Windows 接入冒烟只在 `platform/windows/public-sync/` 或 `platform/relay-supervisor/` 有改动时阻塞发版，其余时候沿用上一次的回执。

原来用真实计划任务和 65 秒观察窗口复查同一组边的 `windows-relay-lifecycle.ps1` 和 `windows-relay-contract.ps1` 已退役：它们的结论随机器负载变化，同一份源码两次运行给出过不同结果。

## 受限手机检查更新

在手机上用专用 SSH 账号连接电脑后，点「检查并自动下载更新」。手机从这台电脑取版本清单，再按清单下载差分包或安装包。断线后从已有字节继续。手机核验文件和签名，最后由用户点安装。账户和云连接仍不传安装包。

旧版的第一处偏差在 RUP01。1.0.190 发出的清单命令在公网主机被拒绝，未到达桌面。安装新版桌面时要同时升级公网主机的固定命令。旧手机沿用原命令。

```mermaid
stateDiagram-v2
    state "收到手机请求" as Start
    state "完成" as Done
    state "拒绝" as Denied
    state "暂时不可用" as Failed
    [*] --> Start
    Start --> Done: RUP01 读取当前清单
    Start --> Done: RUP02 获取完整安装包
    Start --> Done: RUP03 续传差分包
    Start --> Denied: RUP04 拒绝额外命令和非更新路径
    Start --> Denied: RUP05 拒绝未授权读取
    Start --> Denied: RUP06 拒绝非当前文件和无效范围
    Start --> Failed: RUP07 拒绝异常桌面响应
    Done --> [*]
    Denied --> [*]
    Failed --> [*]
```

RUP01 核对手机读到的版本与 HTTP 状态，RUP02、RUP03 比较实际字节、偏移和响应范围。RUP04 在固定命令处拒绝，RUP05 在 Windows 监听器核对凭据。RUP06 的未知文件或越界偏移不得返回安装包，RUP07 不回传桌面错误正文。只允许 GET，桌面仍须按当前清单核对文件。验收入口为 `node dev/checks/platform/windows/relay-update.mjs`。
