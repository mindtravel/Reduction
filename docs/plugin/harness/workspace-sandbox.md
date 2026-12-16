# 一个沙箱接口：宿主给策略，沙箱管身份、权限和进程

你在对话里说一句话，执行者要跑命令。宿主先回答两件事：在哪个文件夹里跑、这次允许写哪里；剩下的都交给沙箱：它自己确定身份、自己改权限、自己起进程、自己收进程树。Shell、Git 校验、目录检查、以后的 MCP 命令都走同一个 `run`；授权变化和启动对账都走同一个 `reconcile`，草稿目录也由启动对账把它的上级目录整个登记，不再有第二条登记路径。两个平台都整盘可读（应用自己的目录除外，见下文清单）；Linux 把根挂成只读，只有获准写入的文件夹可写，Windows 用降到低完整性级别的受限令牌和可写根的低完整性标签限制写和删除。未授权的位置读得到但写不了、删不了。Windows 的已知边界是可写文件夹之间不互相隔离：一个任务能删除另一个 Low 可写根里的既有文件；细节见 [Windows 原地工作区](windows-workspace-sandbox.md)。

这篇文档先定形状，再让两个平台各自实现。形状在 `runtime/workspace/src/WorkspaceSandbox.kt`：

```kotlin
interface WorkspaceSandbox {
    fun reconcile(authorized: List<AuthorizedRoot>, protectedRoots: List<File>)
    fun run(policy: SandboxPolicy, argv: List<String>, signal: CancelSignal,
            channel: SandboxCardChannel? = null, stillAuthorized: () -> Unit = {}): SandboxResult
}
```

每个 `AuthorizedRoot` 带路径、权限档（只读 / 可写 / 完全权限）和是否保护 `.git`。`SandboxPolicy` 描述“这次允许写哪里”以及这次是否完全权限：真实 `cwd`、`writableRoots`、挂载项（真实路径、读写、是否保护 `.git`）、`excluded`（只读覆盖的嵌套根）、`hiddenRoots`（应用自己的、任务读不到也写不了的路径）、`scratch`、`environment`、可缺省的 `timeoutMillis`、`fullAccess`。`timeoutMillis` 缺省即运行不限时；任务里的命令都不带它，只有直接调用给了显式时限才计时。宿主不推导 SID、不读写授权清单、不知道 staging 在哪。完全权限不是第二个入口：`WorkspaceBash` 仍只调用同一个 `WorkspaceSandbox.run`，由策略决定是否加沙箱限制；它仍保留可选的显式时限、取消时收掉整棵进程树和输出上限。

`reconcile` 比原始方案多了 `protectedRoots`：应用自己的数据、配置和账号目录由宿主交进来，沙箱在两个平台上用同一份清单整目录隐藏它们。清单只在 `DesktopBetaWorkspace.protectedRoots` 定义一次：整个应用数据目录、整个配置目录（含加密密钥与设置）和 `~/.reduction-mcp-accounts`，不再逐个列举当时已存在的子路径，所以之后新写入的内部文件也自动受保护。任务自己的主工作区、草稿目录和只读附件目录作为本次挂载从这些整目录里放开，别的同级文件仍不可见。任务工作根是数据目录旁的独立目录 `<数据目录名>-work`，不在受保护清单里；Windows 对账把 `<数据目录名>-work/work` 登记为可写根，任务目录及全部父目录对沙箱可 stat，不使用隐藏目录里的开口；Linux 额外遮住整个任务工作根再挂回当前任务的目录，保持任务之间不可见。只有用户授权文件夹落在受限目录里时才保留 `EnsureHoleAccess` 和 `GitCeilings`。其余清单项两个平台都读不到也写不了。

```mermaid
flowchart LR
  U["你发一句话"] ==> H["宿主：cwd + 可写根 + 环境 + 可选时限"]
  H ==> R["WorkspaceSandbox.run"]
  R ==> G["沙箱：身份 / 权限 / 受限令牌 / 进程树"]
  G --> E["退出码 + 有上限的 stdout/stderr"]
  S["保存设置 / 启动"] ==> C["WorkspaceSandbox.reconcile"]
  C --> G
```

## 状态

```mermaid
stateDiagram-v2
  direction LR
  state "空闲（初态）" as Idle
  state "正在对账" as Reconciling
  state "已登记" as Ready
  state "运行中" as Running
  state "停止中" as Stopping
  state "已结束" as Finished
  state "未启动" as Refused
  state "登记失败" as Denied
  [*] --> Idle
  Idle --> Reconciling: SA01 启动或设置变化
  Reconciling --> Ready: SA02 每个可写根真实写入成功
  Reconciling --> Denied: SA03 某个可写根写入失败
  Denied --> Reconciling: SA04 修复后重新对账
  Ready --> Running: SA05 收到命令
  Running --> Finished: SA06 命令自行结束
  Running --> Stopping: SA07 取消 / 撤权 / 显式时限
  Stopping --> Finished: SA08 进程树确认退出
  Running --> Refused: SA09 准备失败（文件夹消失等）
  Finished --> Running: SA10 下一条命令，复用同一 SID
  Refused --> Ready: SA11 下一次请求
  Finished --> Ready: SA12 交付结果
```

| 边 | 事件 | 成功/失败去向 | 能区分结果的实际证据 |
| --- | --- | --- | --- |
| SA01 | 启动或设置变化 | 去对账 | 宿主只交授权根（路径、权限档、是否保护 `.git`）和唯一的受保护根清单；启动对账把任务工作根下的 `work/` 整个登记为可写（位于隐藏数据目录之外，不触发任务目录开口）；沙箱进程被启动；只有这一条登记路径 |
| SA02 | 每个可写根被真实写入验证 | 去已登记，可以跑命令 | 对每个新登记或变更的可写根，先加 Low 标签和能力 SID（嵌套只读根显式 Medium，完全权限根不标 Low、不加 SID），再用低完整性受限令牌真实创建、写入、删除一个临时文件成功；已有标签/SID 不重写；开启 `.git` 保护的可写根在存在的 `.git` 上只加目录删除/整体移走的拒绝；清单只记通过验证的根 |
| SA03 | 某个可写根标签或写入失败 | 去登记失败，命令不启动 | `sandbox_write_denied`，带路径、SID、ACL 和标签证据（非 NTFS 卷写明文件系统）；失败根不写进清单的 `roots`，进入拒绝清单并清除其标签/SID；模型在工具结果里收到原 code、路径和原因 |
| SA04 | 修复后重新对账 | 去对账 | 失败原因消失后，同一条根重新通过 SA02；下一次成功的对账清空拒绝清单 |
| SA05 | 收到命令 | 去运行中 | 命令进程与真实 `cwd`；受限模式下命令令牌是低完整性，整盘可读、只有获准可写的文件夹可写可删，可写根外和只读根的删除、空目录、整树、移入和重命名都被拒，应用自己的目录读不到也写不了；主工作区是完全权限时不进入低完整性令牌，以用户本人权限直接运行，完全权限根保持 Medium、受限任务删不了；写入直接落在硬盘同一路径 |
| SA06 | 命令自行结束 | 去已结束 | 沙箱进程退出码等于命令退出码；stdout/stderr 与命令实际输出一致；两种模式都保留有上限的 stdout/stderr 和 `truncated` 标记 |
| SA07 | 取消 / 撤权 / 显式时限 | 去停止 | 宿主按记录的 PID 结束；作业对象 / cgroup 收掉整棵树，完全权限模式也用同一收树路径；任务里的命令没有时限，只由取消、任务结束、软件退出或命令自己结束触发 |
| SA08 | 进程树确认退出 | 去已结束 | 沙箱进程已退出；没有残留进程；停止/超时后本来会写的文件不存在 |
| SA09 | 准备失败 | 去未启动，交回拒绝 | 保留退出码 125 + stderr 一行 JSON `{"stage":"prepare",…}`；没有命令进程和副作用；`WorkspaceBash` 把原 code、路径、原因交给模型，不再改写成 `executor_unavailable` |
| SA10 | 下一条命令 | 去运行中，复用同一 SID | 第二次命令和重复对账不重新加 ACL 或标签；启动时间不随文件数增长 |
| SA11 | 下一次请求 | 回已登记 | 不再遍历整个目录 |
| SA12 | 交付结果 | 回已登记 | 模型下一轮收到实测退出码、输出、`timedOut`、`truncated` |

## 不变量（各有检查）

1. **同一路径永远同一 SID。** 登记与令牌只调一个函数 `SidFor(规范路径)`。检查：`HostCommandContract` 在整个流程里收集出现过的 SID，只有 `f(路径)`。
2. **ACL 只由沙箱改。** 只有 `reconcile` 和 `run` 两个入口；宿主不写 ACL。检查：宿主侧没有任何 ACL 调用，沙箱的权限改动只发生在这两个入口。
3. **可写＝令牌带该 SID 且目标从父目录继承到同一 SID。** 可写根永远保持可继承，不因含受保护子目录而降级。检查：可写根下 `echo > new.txt`、`touch`、`mkdir -p a/b && echo > a/b/c` 成功。
4. **只读根永远没有可写 SID。** 检查：只读根读成功、写被拒；根下不出现该路径的写条目。
5. **应用自己的目录任务读不到也写不了。** 两个平台共用 `DesktopBetaWorkspace.protectedRoots` 的同一份整目录清单（数据目录、配置目录和 `~/.reduction-mcp-accounts`）：Linux 按路径深度把整目录遮成空只读临时挂载、文件遮成空只读占位（内容读不到、写被拒），任务自己的挂载按路径深度覆盖回来；Windows 给整目录设只允许 SYSTEM 与带 LOCAL 组的当前用户访问的受保护 DACL（受限令牌禁用 LOCAL 组），再只对本次需要的可写根和只读挂载目录加显式放行条目，目录内新建文件继承受保护 DACL。不触碰清单之外的用户文件夹。检查：含受保护应用目录的用户根下新建仍成功；对账后新写入内部目录的文件读不到；沙箱进程读、写、删除受保护目录及其子项都被拒；宿主进程仍可读写；`protected`、`privateWhole`、`stableInput` 在 Windows 实跑，`nativeWorkRootCannotReadOrWritePrivateToolStateOrFrozenInputs`、`privateWhole` 在 Linux 实跑。
6. **每个可写根在登记时被真实写入验证过。** 检查：预先制造失败（deny 或去掉继承）时 `reconcile` 返回 `sandbox_write_denied` 且带证据，命令不启动。
7. **登记失败的事实只有沙箱一份。** 某个可写根自检失败时，它不留在清单的 `roots` 里，只进拒绝清单，`WorkspaceSandbox` 实例记住该根与原因；之后任何把这些根（或其下目录）列为可写的 `run` 在启动进程前返回 `sandbox_write_denied`，其他登记成功的根不受影响；下一次对账成功即清空。检查：`deniedRoot` 用例没有进程、没有副作用、错误带原 code 和路径、健康根仍能运行，清单不含失败根。
8. **可写根内用户登记为只读的根不能被写穿也不能删。** 给只读子根显式设置可继承的 Medium 完整性标签，覆盖父根的 Low 继承，其他 DACL 条目不动；取消只读登记时清除显式标签，恢复继承父根 Low。检查：`nestedReadOnly` 在 Windows 上标签为显式 Medium、写/删被拒、读成功、非沙箱 ACL 条目逐条不变、撤销后恢复继承 Low 并可写；Linux 用只读挂载达到同一结果。
9. **Git 没有特殊身份。** `git init/config/status/log/commit` 与 Shell 是同一条 `run`。检查：不再有 `--sid`/`grant`/`run-spec` 入口，Git 流程里出现的 SID 也只有 `f(路径)`。
10. **第一条命令与后续一样快。** 每条命令（含首条）启动 < 2 秒；命令前不做准备性读写。检查：七万文件、带链接的目录里，登记单独计时，首条与复用命令都 < 2 秒。
11. **授权文件夹只有三档权限，默认只读。** 存储值是 `read`、`write` 或 `full`，不再用布尔格式；读到旧布尔值时按“可写=可写、其余=只读”一次性改写为新值，不在运行路径保留双格式。只读根没有可写能力也没有 Low 标签；可写根获得 Low 标签、能力 SID 并自检；完全权限根保持 Medium、不标 Low、不加 SID 或 `.git` 保护，主工作区任务在同一个 `run` 入口以用户本人权限直接运行，仍保留可选的显式时限、取消收树和输出上限，任务里的命令没有运行时限，受限任务不能删除它；改档位或撤销时标签和 SID 立即随档位加/撤。检查：`fullAccess` 在目录外写入成功、显式时限仍失败、取消后进程树退出且输出被截断；`threeTiers` 与 `labelRevoke` 检查三档标签、SID 和切换/撤销；旧布尔设置读回后写成新值。
12. **`.git` 默认只保护目录本身不被删除或整体移走。** 开启保护的可写根里，`.git` 目录不能删除、改名或整体替换；`.git` 里面的文件保持可写，`git add`、`commit`、切分支、`gc` 正常。保护开关关闭后删除成功；只读根不需要保护；完全权限档不适用保护。检查：`gitProtection` 在低完整性令牌下提交/切分支/回收成功、`rm -rf .git` 失败，关闭后删除成功；具体保护范围见 [Windows 原地工作区](windows-workspace-sandbox.md#git-保护) 与 Linux 等价挂载。
13. **撤权只处理根，子项随继承失效。** 撤销可写根后，根上的 Low 标签和能力 SID 立即移除，之后创建的令牌写不进、也删不掉它已有的子文件和新增子路径；对账后先写入子项再撤权，所有子项都拒绝写入和删除。检查：`revokedSubtree` 在撤权后写已有子文件和嵌套新文件都失败，删除被拒，文件字节不变。

## 两个平台都整盘可读

目标模型是“所有地方可以读，只有授权的文件夹可以写，应用自己的目录除外”。Windows 用当前用户的受限令牌启动命令，读和联网就是用户自己的权限，写要过可写根的能力 SID；应用自己的目录用只允许 SYSTEM 与带 LOCAL 组的当前用户的受保护 DACL，受限令牌禁用 LOCAL 组，所以读不到也写不了。Linux 用 Bubblewrap 把根 `/` 整个只读绑定，再用可写绑定覆盖授权的可写文件夹；同一份应用目录清单用空只读 tmpfs（目录）或空只读占位文件（文件内容读不到、写被拒）遮住，再把任务自己的主工作区、草稿目录和只读附件目录叠加回来。不再逐个挂载系统目录、`~/.local` 工具目录或额外数据目录，也不再因为挂载路径与工具目录重叠而拒绝挂载。两个平台使用真实文件夹路径（不再有 `/workspace`、`/work` 这类别名），命令的当前目录和模型看到的环境路径一致；网络跟随执行这条命令的系统，能联网不改变哪个文件夹能写。

未授权的位置（例如工单没写到的文件夹）两个平台都按真实路径读得到，但写不了、删不了；Linux 由只读根拒绝，Windows 由写限制令牌和低完整性级别一起拒绝新建、修改和删除。Windows 的可写根全是 Low，因此可写文件夹之间不互相隔离：一个受限制任务能删除另一个 Low 可写根里的既有文件（写和覆盖仍被能力 SID 拒绝），这是已接受的已知边界。应用自己的目录由上面的同一份清单遮住，两个平台都读不到也写不了。任务自己的附件目录在真实路径下只读挂载（`DSH_SUPERAGENT_INPUT` 在任务环境里给出这个真实路径）。

## 工单联网

你让助手在工单里下载资料，普通命令和指定助手都能直接访问网络，也能访问执行环境自己的本机服务。无需逐个授权域名。遇到断网或证书错误，返回实际失败，不能把连接失败说成沙箱禁网。

```mermaid
stateDiagram-v2
  state "工单已授权" as Ready
  state "请求已发出" as Running
  state "收到回复" as Received
  state "连接失败" as Failed
  state "已停止" as Stopped
  [*] --> Ready
  Ready --> Running: NW01 启动联网命令
  Running --> Received: NW02 收到预期字节
  Running --> Failed: NW03 对端拒绝连接
  Running --> Stopped: NW04 请求中取消
  Received --> [*]
  Failed --> [*]
  Stopped --> [*]
```

NW01–04 对应 SA05–08。新用例使用本机随机端口、随机响应和真实监督进程。成功要核对随机内容、DNS 配置、根证书、草稿写入与只读目录不变。拒绝要看到非零退出，取消要看到服务端连接关闭与监督进程退出。原先 Linux 在 SA05 已经启动，但 NW02 连 localhost 都无法解析。Windows 同一条边还要检查 HTTPS，系统 curl 曾在握手时报 SEC_E_NO_CREDENTIALS，单测 TCP 连通不能证明下载成功。构建在 Windows 工单路径中优先提供带 LibreSSL 的 curl，按锁文件检查下载包及程序摘要，保留证书验证。用工单内的 curl 查询版本并向 arXiv 请求 1706.03762v7，实际读取响应。系统路径和文件授权保持原样。工作区的网络能力与文件读取范围分别判定，给模型的命令环境统一声明 `network=true`。

在 WSL 用 `npm run test:workspace-network --prefix dev/checks` 单独运行 NW01–04。下文旧版跨平台合同中的 network 跳过记录仅代表该套件。NW01 还检查本机已安装的命令在工单内可启动；Linux 直接看见整盘只读文件并沿用宿主 `PATH`，无需逐个把工具目录挂进去。真实命令能执行版本查询，未安装的命令不虚报可用。

`mounts` 的读写标记在 Linux 决定哪些真实路径以可写挂载覆盖只读根，Windows 用 `writableRoots` 决定令牌里的 SID；`hiddenRoots` 是应用自己的、任务读不到也写不了的路径；`excluded` 只用于嵌套授权根的只读覆盖。

## 删除清单（本任务的净删除来源）

- Windows：`--sid`、`grant`、`run-spec` 三个入口，`LegacyIdentityGuid` 的运行时用途（只保留对账里按旧清单清理）；`ApplyAccess` 的“根降成不继承再逐项补”分支。Git 校验改为普通 `git`，`GitRuntime.gitVerification` 接口与 `WslGitRuntime` 删除。
- 宿主：`WorkspaceProcessRunner` 的 `if (windows)` 请求分叉、Linux 的每命令 `authorize` 帧、`WorkspaceBash` 与 `DesktopSuperAgent` 里的平台分叉。
- Linux 监督器：`READY`/`EXIT`/`NOT_STARTED` 文字信号、`exitToken`、`outputMarker` 及其读取和超时回执分支。
- 只测旧文字信号的用例（按测试精简标准逐条说明意图由谁覆盖）。

Windows 旧的 Python 助手已从源码树、安装包和检查入参中删除；产品路径只启动 `ReductionWorkspace.exe`，打包只带原生助手和它需要的运行时。

## 实现入口

| 谁 | 负责什么 |
| --- | --- |
| `CompanyPlatform.workspaceSandbox()` | 由所选桌面启动器给出 Windows 或 Linux 实例；平台差异只在这两个实现里 |
| `WindowsWorkspaceSandbox` | 对账时加/删 ACL、真实写入自检、按授权根的设置加/删 `.git` 保护；失败根移出清单并记入拒绝表；命令时按策略运行受限令牌或完全权限进程、起进程、收作业树；卡片回调走回环 HTTP + 一次性口令 |
| `LinuxWorkspaceSandbox` | 对账只记下受保护根清单，不做 ACL；命令时把 `mounts`、`hidden` 等交给 Python 监督器（Bubblewrap 把根只读绑定、把授权可写文件夹可写、把受保护路径遮住后再叠加挂载），按策略在挂载沙箱或用户本人权限下运行，成败只看退出码；卡片回调走一次性 Unix 套接字 |
| `WorkspaceProcessRunner` / `WorkspaceBash` / `DesktopSuperAgent` | 只构造策略、调用接口、读结果；不再出现 `if (windows)` 或 `readsRestricted` 平台读限制分支；完全权限只改策略一个值 |
| `WorkspaceAccess` / `DesktopCommandAccess` | 只产出授权根列表和受保护根列表 |

## 验证记录（2026-12-15，Linux/WSL 本机）

`:platform:windows:verifyHostCommandContract` 用同一份 Java 源码驱动真实 WSL 沙箱；整盘读取、目录外写拒、只读工作区、回环网络、`ticket` 草稿、嵌套只读、完全权限直跑和 `.git` 保护都在 Linux 上实跑：

```
PASS success
PASS nonzero
PASS timeout
PASS cancel
PASS git
PASS readOutside
PASS writeOutside
PASS readonly
PASS network
PASS checkout
     checkout: 70000 files, registration 0 ms, first command 112 ms, reused 106 ms
PASS card
PASS prepare
PASS newEntries
NOT-RUN protected: this platform does not model this case
NOT-RUN capability: this platform does not model this case
PASS ticket
NOT-RUN selfCheck: this platform does not model this case
NOT-RUN deniedRoot: this platform does not model this case
PASS nestedReadOnly
PASS fullAccess
PASS gitProtection
NOT-RUN revokedSubtree: this platform does not model this case
PASS all 17 host command cases on linux
```

Linux 的隐藏目录清单、MCP 账号遮罩和真实路径由 `dev/checks/platform/wsl/ticket-workspace.py` 11 条通过（含应用私有目录读不到、写不了）；`workspace-network.mjs` NW01–04 通过。Windows 的 22 条（含受保护应用目录、能力条目、自检失败根、撤权子项）见 [Windows 原地工作区](windows-workspace-sandbox.md)。`:app:desktop-superagent-host:test`、`:plugin:tool:workspace:test`、`:runtime:workspace:test` 通过；`:dev:checks:integration:desktop-superagent:test` 95 条通过。设置页浏览器回归（含三档权限、完全权限说明和 `.git` 开关）沿用上一轮结果，本轮未改设置页。
