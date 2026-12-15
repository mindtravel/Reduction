# Windows 执行者：全盘可读，只有获准的文件夹可写

你在设置里授权“实验室”以后，Windows 上的执行者直接在真实文件夹里运行命令。它不需要把整个磁盘搬进沙箱：命令以当前用户的受限令牌启动，读文件和联网就是你自己用户的权限；写文件要同时过“你本人”和“本次可写文件夹对应的能力 SID”两道检查。因此整个磁盘照常可读，只有获准写入的文件夹能改。设置页里每个授权文件夹有三档：只读、可写、完全权限（默认只读）。任务的主工作区是完全权限时，任务的命令仍在同一个 `WorkspaceSandbox.run` 入口，但按策略不进入沙箱，以用户本人权限运行；取消时收掉整棵进程树和输出上限不变，任务里的命令没有运行时限。

授权文件夹的可写权限只在**授权时**加一次（保存设置或应用启动对账），不在每条命令里重复；取消授权或改成只读时立即撤销。对账时每个可写根用同一个受限令牌真实创建、写入、删除一个临时文件，失败就让这个根登记失败，并不把失败根写进清单的可写授权；关闭保护或完全权限档不适用 `.git` 保护。命令启动只做一件事：按宿主给出的真实工作目录、读写文件夹列表、环境、可选的显式时限启动受限进程（主工作区完全权限时启动普通用户进程），再用作业对象收掉整棵进程树；命令路径上没有任何准备性读写。请求不带 `timeoutMs` 时进程不限时运行，任务里的命令都是这样。

可写根本身始终保留一条可继承的 Modify 条目，所以根下新建的文件和目录自动继承。应用自己的受保护目录使用与 MCP 账号目录相同的受保护 DACL：只允许 SYSTEM 和同时带当前用户与 LOCAL 登录组的进程访问；工作区受限令牌禁用 LOCAL 组，所以读不到也写不了、删不了，普通桌面进程照常访问。受保护清单由 `DesktopBetaWorkspace.protectedRoots` 在一处给出，Linux 和 Windows 共用；用户文件夹原有的权限结构不在清单内，保持不变。草稿上级目录按用户决定整个登记为可写，宿主对账把它从 Windows 的受保护清单里排除，好让新任务目录继承写权限；因此 Windows 上同一上级目录里的其他任务草稿仍可被受限命令读写，Linux 则每命令只叠加当前任务草稿并遮住其他任务。

```mermaid
flowchart LR
  U["你在设置里授权文件夹"] ==> G["对账：给可写文件夹加一次能力 SID"]
  G ==> R["命令在真实路径下运行\n读和网络用当前用户"]
  R ==> D["写只过带 SID 条目的文件夹\n结果就是硬盘上的同一份文件"]
  G -.-> X["取消授权或改只读\n立即撤销，不等下一条命令"]
  R -.-> C["取消 / 显式时限：作业对象收树"]
```

## 职责

| 谁 | 负责什么 |
| --- | --- |
| 宿主（`DesktopSuperAgent.refresh` 的现有 reconcile 入口） | 保存设置和应用启动时交出授权的文件夹、权限档、是否保护 `.git` 和私有路径；取消授权时触发同一入口；草稿的上级目录也由这同一个入口整个登记为可写 |
| `ReductionWorkspace.exe` | 由真实路径确定稳定能力 SID；对账时加/删 ACL、给共享受保护清单设受限 DACL 和加/删 `.git` 保护；每条命令按宿主给出的 `cwd`、`argv`、环境、可选时限、本次可写文件夹列表和是否完全权限创建受限或普通用户令牌、启动进程、收作业树；没有 `timeoutMs` 时不设运行时限 |
| 宿主 `WorkspaceProcessRunner` / `WorkspaceBash` | 传真实 `cwd`、本次可写文件夹列表、是否保护 `.git`、环境、可选时限（任务命令不传）；读输出、判退出码、取消/显式超时；不再每命令授权 |
| 应用工作根 | 启动时只通过 `reconcile` 登记 `native-runtime/superagent-beta/work` 整个为可写；不再有单独的草稿登记入口或草稿清单 |

能力 SID 由规范化后的真实路径确定（SHA-256 后编码成 `S-1-5-21-…`），同一路径每次得到同一个 SID；不创建 AppContainer profile，也不按命令派生新身份。

## 受限令牌

- `CreateRestrictedToken(WRITE_RESTRICTED)`，限制 SID 列表为：本次可写文件夹的 SID、令牌的登录 SID、Everyone；同时把 LOCAL 登录组设为仅拒绝，应用自己的受保护目录只允许带 LOCAL 的用户进程访问。只限制写；读和网络保持当前用户的能力（受保护应用目录除外）。
- 新令牌的默认 DACL 给登录 SID 完全控制、给 OWNER RIGHTS 只读控制；启用 `SeChangeNotifyPrivilege`。这是官方 Windows 沙箱做法，避免受限令牌在启动时访问不了自己的进程/线程或桌面。
- 用 `CreateProcessAsUserW`、作业对象（`KillOnClose`、活动进程上限）和显式 `winsta0\default` 启动命令。命令的 stdout/stderr 就是助手的管道，退出码就是命令的退出码；未启动命令用保留退出码 125 加一行结构化 stderr。
- 只读工作区不把它的 SID 放进令牌；对它只做撤销，不加可写条目。可写根不因含受保护子目录而降级成不继承。

## 状态

```mermaid
stateDiagram-v2
  direction LR
  state "未授权" as Absent
  state "已授权（已登记可写 SID）" as Granted
  state "只读（无写条目）" as ReadOnly
  state "执行中" as Running
  state "已撤销" as Revoked
  state "文件夹不存在" as Missing
  state "已拒绝" as Refused
  [*] --> Absent
  Absent --> Granted: WW01 首次对账（授权）
  Granted --> Running: WW02 开始命令（把 SID 放进令牌）
  ReadOnly --> Running: WW03 只读命令开始（不放 SID）
  Running --> Granted: WW04 命令结束
  Running --> Granted: WW05 取消并确认进程树退出
  Granted --> Granted: WW06 再次命令复用权限
  Granted --> ReadOnly: WW07 改为只读
  ReadOnly --> Granted: WW08 改回可写
  Granted --> Revoked: WW09 取消文件夹授权
  ReadOnly --> Revoked: WW10 取消只读文件夹授权
  Absent --> Missing: WW11 文件夹已不存在
  Granted --> Missing: WW12 命令前发现文件夹已不存在
  Absent --> Refused: WW13 对账写入失败
  Granted --> Refused: WW14 对账写入失败
  Missing --> Granted: WW16 文件夹恢复后重新对账
  Refused --> Granted: WW17 修复后重新对账
  Revoked --> Granted: WW15 重新授权
```

| 边 | 能区分结果的证据 |
| --- | --- |
| WW01 | 真实文件夹的 ACL 出现该路径能力 SID 的可继承修改条目；没有 AppContainer profile、临时目录树、junction 或盘符 |
| WW02 | 命令在真实 `cwd` 里运行；写入直接出现在硬盘同一路径；`git status`、`git log`、`git diff`、`git add`、`git commit` 都成功；主工作区是完全权限时同一个 `run` 以用户本人权限直接运行，目录外写入成功，显式超时/取消和输出上限仍生效；任务命令没有运行时限 |
| WW03 | 只读工作区的命令能读不能写；写入失败，原文件字节不变 |
| WW04 | 助手退出即进程树已退出（作业对象 `KillOnClose`）；权限保持，下一条命令不重新授权；退出码就是命令的退出码 |
| WW05 | 宿主按 PID 结束助手，作业对象收掉整棵树；记录的 PID 全部不再存活；取消前已写出的字节保留 |
| WW06 | 第二次命令没有重新加 SID 条目；大目录的第二次启动时间不随文件数增长 |
| WW07 | 改成只读后，对账立即撤销该路径的可写条目；随后写入失败 |
| WW08 | 改回可写后，对账恢复修改条目；随后写入成功 |
| WW09 | 取消授权后，设置变化的对账立即撤销 ACL，不需要下一条命令；再按真实路径写入被拒 |
| WW10 | 只读文件夹撤销后同样不再有该路径的任何条目 |
| WW11 | 文件夹不存在的授权请求在命令前得到拒绝，并写明“文件夹已不存在” |
| WW12 | 已授权文件夹被删除后再命令，助手以 125 退出，stderr 写 `{"stage":"prepare",…}` 并带原路径；没有命令进程 |
| WW13 | 对账自检失败时，助手以 125 退出并写 `sandbox_write_denied`，带根路径、SID 和相关 ACL 条目；失败根不在 `grants.json` 的 `roots` 里，只进拒绝清单；宿主记录失败原因，而不是假装授权成功 |
| WW14 | 同上；失败发生在命令启动前，没有命令进程，助手 PID 已退出；模型收到的工具结果保留原 code、路径和原因 |
| WW15 | 重新授权后 ACL 重新出现，命令恢复可执行 |
| WW16 | 文件夹重新出现并再次对账后，命令照常启动 |
| WW17 | 修复失败原因后，下一次对账成功 |

## 独立复现

运行 `python -I -B dev/checks/platform/windows/native-workspace-command.py --shell <外壳目录> --git <Git>`，每次使用独立临时目录。无需启动桌宠、打开预览或授权个人文件夹。任一用例失败时进程返回非零退出码。Windows 的整盘读取、完全权限、`.git` 保护等宿主场景由 `HostCommandContract --platform windows` 运行。

原生用例覆盖只读盘下的受保护文件、嵌套可写项目和工单、重启后读取清单、相邻路径拒写、撤销后拒写，以及可写项目内只读子目录的权限切换。另有 `WORKSPACEHOST01` 从宿主的 Shell 工具运行 Git、超时、取消、网络和卡片回调等场景。

WW06 曾在每次启动时重复写权限。Windows 为允许修改的条目自动添加 Synchronize，直接与 Modify 比较总会失配。现在由同一个系统规则对象决定写入内容和比较值。测试监听真实安全描述符变化，第一次登记必须收到通知，再次对账不能收到重复写入通知；Windows 实跑确认快速路径命中（`test_repeat_reconcile_keeps_existing_grant_without_acl_rewrite`）。没有用执行耗时猜测是否重写。

## `.git` 保护

可写文件夹默认保护 `.git`，含义只是**防止删除或整体移走 `.git` 这个目录**，不干扰提交。设置页授权文件夹处可以关闭，默认开着；完全权限档不适用保护。

- 保护什么：开启保护的可写根里，已存在的 `.git` 目录不能被删除、改名或整体替换。Windows 在 `.git` 目录对象上对该能力 SID 和 `Everyone` 加显式拒绝 `DELETE`（写限制令牌不会用限制 SID 检查删除，所以不能只写能力 SID），并在它的上级目录加不继承到内部的显式拒绝 `DeleteSubdirectoriesAndFiles`，两条都不继承到 `.git` 内部；Linux 把 `.git` 作为独立的可写绑定挂载点，`rmdir`/`rename` 它得到忙错误。关闭保护或改只读/完全权限后下一次对账/命令撤掉保护。
- 不保护什么：`.git` 里面的文件不加只读，`git add`、`commit`、切分支、`gc` 正常；工作区里其他文件和目录不受保护；对仓库历史的任意改写（例如在 `.git` 内删除对象）不在这一层权限防护范围内；只读根本来就不能写，不需要另加保护；完全权限档不经过沙箱，不适用保护。

```mermaid
stateDiagram-v2
  direction LR
  state "未保护" as Off
  state "保护中（可写根）" as On
  state "删除被拒" as Refused
  [*] --> Off
  Off --> On: GP01 对账开启保护且存在 .git 目录
  On --> Off: GP02 关闭保护、改只读或完全权限
  On --> On: GP03 仓库内 add / commit / 切分支 / gc
  On --> Refused: GP04 rm -rf .git 或整体移走
  Refused --> On: GP05 .git 目录仍在
```

| 边 | 能区分结果的证据 |
| --- | --- |
| GP01 | 对账后 `.git` 有该能力 SID 和 Everyone 的拒绝 DELETE 条目，上级目录有不继承的拒绝 DeleteSubdirectoriesAndFiles；Linux 检查挂载点存在 |
| GP02 | 关闭开关重新对账后，两条拒绝条目消失；Linux 下一次命令不再绑定独立 `.git` 挂载 |
| GP03 | `git add`、`commit`、切分支、`gc` 的退出码为 0，提交与分支出现在真实仓库 |
| GP04 | `rm -rf .git` 以非零退出失败；`.git` 目录仍存在（内部文件仍可写，因此不把这一条说成保护历史内容） |
| GP05 | 失败后 `.git` 目录仍在，保护条目保持 |

检查 `gitProtection` 在保护开着时验证提交/切分支/回收成功、`rm -rf .git` 失败，关闭后删除成功；完全权限档下不修改 `.git` 保护。

## 应用自己的受保护目录

`DesktopBetaWorkspace.protectedRoots(data, config, home)` 是唯一清单：数据目录里除内部工作区自身以外的每一处（工具状态、各任务的草稿与冻结输入、会话与任务库、日志等）、配置目录（含保存密钥与设置）和 `~/.reduction-mcp-accounts`。Windows 对账把清单中除草稿上级目录（按用户决定整个登记为可写）以外的项交给助手，助手把每一项设成受保护 DACL（`D:P`，仅 SYSTEM 与同时带当前用户和 LOCAL 的进程可读写）；受限令牌禁用 LOCAL，因此读、写、删除都被拒。任务本次挂载的主工作区、草稿目录和只读附件目录不在受保护清单上，照常可见。检查用 `protected` 在 Windows 实跑读、写、删除三种拒绝（根内、根外各一份），并证明外层可写根仍可新建、宿主文件不变；Linux 用同一份清单遮成空只读挂载，在 `ticket-workspace.py` 和 `nativeWorkRootCannotReadOrWritePrivateToolStateOrFrozenInputs` 核对。

## 只读根与撤权范围

把整个盘设为只读时，其中可能有系统保护的文件。旧版在 WW01 对每个只读根调用撤权并读取全部直接子项的 ACL，遇到拒绝访问就中断，导致无关工作区也无法登记。WW07、WW09 同样会被无关子项阻塞。

当前授权只在根上写入可继承条目，撤销也只处理该根。嵌套只读目录、受保护路径和工单草稿上级目录各按自己的登记处理。旧版 AppContainer 授权保留原清理范围。回归用禁止读取权限信息的子文件，验证清单落盘、相邻可写根实际写入、撤销后拒写和原文件不变。另一个检查在对账登记后可写根下创建文件和子目录，再撤权，确认持有旧路径的令牌写不进任何已有子项或新增子路径（`revokedSubtree`）。目标根本身的权限故障仍须报错。

**删除的既有缺口（未修）**：写限制令牌只约束写权限，Windows 不把 `DELETE`（以及把已有文件移入可写根时的源删除）交给限制 SID 检查。因此在可写根之外，用户 ACL 允许删除的既有文件、空目录或整棵目录仍可被`rm`/`rm -rf` 删除，也可被移入可写根；只读授权根里的既有文件同样可删。覆盖已有文件内容仍被拒（新建/写入过不了限制 SID），受保护应用目录因为整份 DACL 不含受限令牌的 LOCAL 组也不受影响。修复需要覆盖可写根之外的删除权限，不能只靠当前令牌或单条能力 SID，方案见本任务报告。

## 工单草稿目录

草稿不再单独登记：启动对账把草稿的上级目录（`native-runtime/superagent-beta/work`）整个登记为可写，和普通授权根走同一个 `reconcile`。没有 `register-draft` 操作、没有 `WorkspaceDraftRegistrar`、没有 `Manifest.drafts` 或 `draftParent` 标志；命令的可写列表仍可写具体草稿目录，助手按清单里包含它的可写根的 SID 授权。登记失败时父目录和其他失败根一样不留在清单的 `roots` 里、进入拒绝清单，之后写该父目录下任何草稿的命令在启动前被拒。

## 工作区如何找到本机工具

在 Windows 命令行能运行的工具，工单也应该能按名称找到。比如生成报告时，先找桌面进程启动时继承的 Windows 工具，再找随包提供的工具。只继承工具路径，临时目录仍在工单内。Windows 和 WSL 是两个系统，不能借另一端的普通终端绕过目录授权。

- WP01 原先只读请求的 PATH，遗漏宿主 PATH。现在工作区自身的命令入口优先，接着按宿主绝对目录顺序查找，再用系统与安装包目录补缺。用带空格的独立目录启动一个只有宿主能找到的工具，检查退出码和真实输出。
- WP02 宿主缺少转换器时，用随包 Pandoc 在工单内把 Markdown 转成 HTML，读回生成的标题。工具缺失时保留命令失败结果。
- WP03 工作区之外仍不可写，宿主的密钥和私人环境变量不进入命令。Linux 只读挂载系统工具与运行数据，保留隔离的主目录和网络。

## 实现约定

- 权限的添加、撤销和稳定 SID 都在可信的 `ReductionWorkspace.exe`（C#）里完成。宿主只表达“文件夹、读或写、私有路径”，不读写授权清单。
- 登记自检失败的事实只有一份，存在 `WindowsWorkspaceSandbox` 实例里（宿主不另存）：一次对账会验证所有可写根，把失败的根和当时的路径、SID、ACL 证据写进结构化的 `sandbox_write_denied`，并把失败根从清单的 `roots` 移出、撤销其授权；之后任何把这些根或其下目录列为可写的 `run` 都在启动进程之前被拒绝，其他已通过自检的根照常运行。下一次对账成功即清空。
- 可写根里由用户自己登记为只读的根（`A\B`）不会写穿：对 `B` 上从 `A` 继承来的那个能力 SID 加一条显式拒绝写，不改动 `B` 原有的其他条目。选择这条而不是“转显式后删条目”，是因为 2026-12-13 的最小探针证明受限令牌的访问检查会执行限制 SID 的 deny：加 deny 前 `A\B` 可写，加 deny 后写被拒、读仍成功（原始输出见下）。取消该只读登记时删掉这条 deny，继承的条目原样恢复。
- 对账的清单只有一份：`<config>/native-workspace/grants.json` 保存通过登记的授权根（路径、读写级别、是否保护 `.git`）、已通过写入自检的根，以及为嵌套只读根加的 deny 条目；应用启动和设置变化走同一个入口，草稿上级目录也在同一份清单里；清单里不再出现的路径被撤销，级别变化的路径被降级或恢复；登记失败的根不在 `roots` 里。
- 授权文件夹的权限存储值是只读 `read` / 可写 `write` / 完全权限 `full`（默认只读），不再用旧的布尔字段；读到旧布尔记录时在加载事务里按“可写=可写、其余=只读”写回新值，之后只处理新格式。完全权限只改变主工作区命令的策略值，仍是同一个 `run` 入口。
- 命令被拒时 `WorkspaceBash` 把沙箱返回的原 code、路径和原因原样交给模型（结构化失败回执的 `errorCode` 是真实 code，正文带路径和原因），不再统一改写成 `executor_unavailable`。
- 旧版本留下的 `grants-*.json` 与 `Reduction.Workspace.*` AppContainer profile 只在对账时按旧清单清理；清单外的东西不碰。
- 授权条目用托管 ACL API 添加，因为能力 SID 不是本机账户，`icacls` 无法解析。撤销时删除显式条目，继承条目由系统随父项 DACL 更新。
- 命令不再复制 busybox/git、不再建临时目录树、不再映射盘符；`PATH` 直接加入安装包里 `busybox.exe` 与 `git` 的真实目录。
- 卡片回调：宿主为每条命令在 `127.0.0.1` 上开一次性 HTTP 端点（随机端口 + 一次性口令），把 URL 和口令放进受限命令的环境；`reduction` CLI 向它 POST 一次并打印宿主分派器的结果。网络已经可用，这比命名管道更简单，也便于两个平台以后共用同一协议。Linux 监督器本任务不改，仍走原有通道。
- 命令请求的 `timeoutMs` 可缺省：缺省时不设运行时限，只在命令自己结束、任务结束、用户停止或软件退出时收掉进程树；显式给出的正整数仍作为直接调用的时限，任务里的命令不带它。Windows 助手和 Linux 监督器都按同一个规则读取这个字段。
- Git 与 Shell 走同一个 `run`：目录校验只是普通 `git config`，没有第二个身份。助手不再提供 `--sid`、`grant`、`run-spec` 三个入口；同一路径永远只由 `SidFor(规范路径)` 得到一个 SID。
- 助手在“还没运行命令就失败”时用保留退出码 125，并在 stderr 按字节写一行 `{"stage":"prepare","code","message","path"}`；宿主只在 stderr 末行是这条且 `stage=="prepare"` 时判“未启动”。命令自己的 125 不会混淆。

## 验证记录（2026-12-12，本机 Windows）

### 阶段 0：最小探针（独立 C# 程序，临时目录，未改用户真实文件夹权限）

```
admin=False
sid=S-1-5-21-1290399462-2627614521-4044912436-3386168579
childExit=0
child-result:
windowsIni=; for 16-bit app support  [fonts]  [exte
homeRead=readable outside the writable folder
writeWritable=OK
writeBlocked=DENIED UnauthorizedAccessException 路径…blocked\no.txt…访问被拒绝
writeOutside=DENIED UnauthorizedAccessException 路径…outside-write-child.txt…访问被拒绝
writeHomeRead=DENIED UnauthorizedAccessException 路径…home-read-me.txt…访问被拒绝
gitStatus=exit=0 M tracked.txt
gitLog=exit=0 805a941 initial
gitDiff=exit=0 diff --git a/tracked.txt b/tracked.txt | … | +changed
gitAdd=exit=0
gitCommit=exit=0
gitLogAfter=exit=0 f19b1d3 restricted commit | 805a941 initial
network=pong
grandchildSpawned=50096
jobActiveAfterChildExit=2
jobActiveAfterTerminate=0
grandchildAliveAfterTerminate=False
removedGrant=…（能力 SID 条目已移除）
```

结论：不受限读 `C:\Windows\win.ini` 和用户主目录下的临时文件；只有带 SID 条目的目录可写，临时目录其他位置、用户主目录写入被拒；经过 `C:\Users` 的真实形状 Git 仓库里 `status/log/diff/add/commit` 全部成功；回环 HTTP 可用；子进程继承限制，作业对象关闭后整棵树退出；全程未提权。`CreateRestrictedToken` 在本机工作正常（未出现 87）。

### HostCommandContract（从源码编译的助手 + 安装包运行时）

Windows 12 个用例全部通过；7 万文件的登记发生在对账阶段，命令启动不随目录大小变化：

```
     reconcile: 1790 ms
PASS success
     reconcile: 115 ms
PASS nonzero
     reconcile: 945 ms
PASS timeout
     reconcile: 1789 ms
PASS cancel
     reconcile: 117 ms
PASS git
     reconcile: 119 ms
PASS readOutside
     reconcile: 116 ms
PASS writeOutside
     reconcile: 124 ms
PASS readonly
     reconcile: 116 ms
PASS network
     reconcile: 7239 ms
PASS checkout
     checkout: 70000 files, registration 7239 ms, first command 238 ms, reused 217 ms
     reconcile: 137 ms
PASS card
PASS prepare
PASS all 12 host command cases on windows
```

Linux 侧本任务不改，`git`、`readOutside`、`writeOutside`、`readonly`、`network` 在 Linux 上显式打印 `NOT-RUN`；其余用例保持原样。

### 保留的 `native-workspace-command.py` 用例

新模型的 6 个用例在 Windows 上全部通过：

```
......
Ran 6 tests in 1.861s
OK
```

覆盖：对账登记与无命令撤销、只读读成功写失败、工作区外读成功写被拒、文件夹消失的结构化拒绝、多命令逐条完成、取消后进程树退出。旧 AppContainer profile、盘符、junction 和“未授权位置不可读”的用例随机制删除；Git 命令的成功、非零、超时、取消、大目录与卡片回调由 `HostCommandContract.java` 覆盖。

## 验证记录（2026-12-13，本机 Windows，19 条）

源码编译助手 + 当前安装包 jar，`HostCommandContract --platform windows --files 70000`：

```
     reconcile: 1887 ms
PASS success
     reconcile: 254 ms
PASS nonzero
     reconcile: 290 ms
PASS timeout
     reconcile: 1118 ms
PASS cancel
     reconcile: 251 ms
PASS git
     reconcile: 262 ms
PASS readOutside
     reconcile: 281 ms
PASS writeOutside
     reconcile: 211 ms
PASS readonly
     reconcile: 272 ms
PASS network
     reconcile: 8857 ms
PASS checkout
     checkout: 70000 files, registration 8857 ms, first command 292 ms, reused 240 ms
     reconcile: 323 ms
PASS card
PASS prepare
     reconcile: 311 ms
PASS newEntries
     reconcile: 281 ms
PASS protected
     reconcile: 286 ms
     reconcile: 285 ms
PASS capability
     reconcile: 274 ms
PASS ticket
PASS selfCheck
PASS deniedRoot
     reconcile: 288 ms
     reconcile: 275 ms
     reconcile: 269 ms
PASS nestedReadOnly
PASS all 19 host command cases on windows
```

新增用例分别证明：可写根下新建文件/目录（`newEntries`）；含应用受保护目录的根下新建仍成功、受保护目录写被拒、原有非沙箱 ACL 条目不变（`protected`）；别的工具留下的 capability 条目不被删（`capability`）；`…\superagent-beta\work\<工单>` 形状可运行（`ticket`）；自检失败时 reconcile 以 125 + `sandbox_write_denied` 拒绝，带路径、SID、ACL 条目（`selfCheck`）；自检失败的根在后续 `run` 里启动前被拒、健康根照常运行（`deniedRoot`）；可写根内嵌套的只读根写被拒、读成功、非沙箱条目不变、撤销登记后恢复（`nestedReadOnly`）。检查结束后由宿主删除临时目录和 ACL，删除失败会记为失败。

### 嵌套只读根的 deny 探针（2026-12-13，最小独立探针）

先用最小探针确认“限制 SID 的显式 deny 是否生效”，不照搬上午 AppContainer SID 的结论。父根先登记、其下新建只读子根（让它继承父根的 SID），先用受限令牌写一次，再给子根加 `Modify` deny 后写一次、读一次：

```
B rows (created after grant):
S-1-5-21-662005379-1267989314-2917015442-2495484608:Modify, Synchronize:Allow:True   (inherited)
write B BEFORE deny:
  exit=0 stdout='WROTE\n' stderr=''
B rows after deny:
S-1-5-21-662005379-1267989314-2917015442-2495484608:Modify:Deny:False
S-1-5-21-662005379-1267989314-2917015442-2495484608:Modify, Synchronize:Allow:True
write B AFTER deny:
  exit=0 stdout='DENIED\n' stderr="sh: line 0: can't create …/A/B/after.txt: Permission denied"
read B AFTER deny:
  exit=0 stdout='readableREAD-OK\n' stderr=''
```

结论：在这种受限令牌里，限制 SID 的显式 deny 生效；写被拒而读仍成功。因此采用“只加一条 deny、不改动其他条目”的做法，不把继承条目转成显式再删除。探针目录与 ACL 已删干净。


## 验证记录（2026-12-15，本机 Windows，22 条）

源码编译当前 `workspace-command.cs`，配本工作树构建的 `desktop.jar` 与安装包内的 BusyBox/Git/Python，在独立临时目录运行 `HostCommandContract --platform windows`：

```
PASS ticket
PASS selfCheck
PASS deniedRoot
PASS nestedReadOnly
PASS fullAccess
PASS gitProtection
PASS revokedSubtree
PASS all 22 host command cases on windows
```

`native-workspace-command.py` 12 条通过（含 `test_repeat_reconcile_keeps_existing_grant_without_acl_rewrite` 的 Windows 实跑确认快速路径命中，不重写 ACL，以及草稿上级目录对账与撤权）。临时目录、ACL 与进程在检查结束后清理。

## 验证记录（2026-12-15，本任务收尾，本机 Windows，22 条）

源码编译当前 `workspace-command.cs` 和工作树构建的库，在独立临时目录运行 `HostCommandContract --platform windows`；`protected` 现在核对受保护应用目录在根内、根外都读不到、写不了、删不了，且外层可写根照常工作：

```
PASS protected
PASS ticket
PASS selfCheck
PASS deniedRoot
PASS nestedReadOnly
PASS fullAccess
PASS gitProtection
PASS revokedSubtree
PASS all 22 host command cases on windows
EXITCODE=0
```

临时目录与 ACL 在检查结束后清理；`protected` 的删除缺口探针另见任务报告。
