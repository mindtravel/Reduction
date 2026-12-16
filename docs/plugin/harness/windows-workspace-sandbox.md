# Windows 执行者：全盘可读，只有获准的文件夹可写

你在设置里授权“实验室”以后，Windows 上的执行者直接在真实文件夹里运行命令。它不需要把整个磁盘搬进沙箱：命令以当前用户降低到低完整性级别（Low）的受限令牌启动，读文件和联网就是你自己用户的权限；写文件要同时过“你本人”和“本次可写文件夹对应的能力 SID”两道检查，删除还要过 Low 与目标完整性级别的检查。因此整个磁盘照常可读，可写文件夹能新建、修改、删除和提交代码，可写根外的既有文件、空目录和整棵树都删不掉，也移不进可写根。设置页里每个授权文件夹有三档：只读、可写、完全权限（默认只读）。任务的主工作区是完全权限时，任务的命令仍在同一个 `WorkspaceSandbox.run` 入口，但按策略不进入沙箱，以用户本人权限运行；取消时收掉整棵进程树和输出上限不变，任务里的命令没有运行时限。

**已知边界：可写文件夹之间不互相隔离。** 所有可写根都是 Low，任何受限制任务都能删除另一个 Low 可写根里的既有文件（即使那个根不在本次任务的可写列表里）；用户目录里本来就被其他软件显式标成 Low 的文件也能被删除。从别处移入可写根的中完整性或无标签文件不会自动变成 Low（复制或新建的文件会继承），任务能读、能删但改不了。FAT、exFAT、网络共享等不支持 NTFS 完整性标签的位置不能当可写根：授权时会如实报错，不静默降级。只读根不需要标签，嵌套在可写根里的只读根会显式标成 Medium；完全权限根保持 Medium，不打 Low 标签。

授权文件夹的可写权限和 Low 标签只在**授权时**加一次（保存设置或应用启动对账），不在每条命令里重复；取消授权、改成只读或改成完全权限时立即撤销标签和能力 SID（嵌套只读改为显式 Medium；撤销嵌套只读后恢复继承）。对账时每个可写根用同一个低完整性受限令牌真实创建、写入、删除一个临时文件，失败就让这个根登记失败，并不把失败根写进清单的可写授权；关闭保护或完全权限档不适用 `.git` 保护。命令启动只做一件事：按宿主给出的真实工作目录、读写文件夹列表、环境、可选的显式时限启动低完整性受限进程（主工作区完全权限时启动普通用户进程），再用作业对象收掉整棵进程树；命令路径上没有任何准备性读写。请求不带 `timeoutMs` 时进程不限时运行，任务里的命令都是这样。

第一次给刚建好的大文件夹授权时，DACL 和 Low 标签在同一次 `TreeSetNamedSecurityInfo` 遍历里设置，系统按对象回调进度，整棵树只走一遍。宿主不设总时长上限，只看进度：连续 15 秒没有收到进度才判“卡住”并结束助手。授权开始前清单会记下正在处理的根（`pending`），整棵树和写入自检都完成后才清空；助手中途被结束时，下一次对账会重走这些根的整棵树，不只看根目录。授权进行中到达的命令会等对账完成后再开始，不会在半套权限上运行；崩溃留下的 `pending` 根在下次对账完成前拒绝命令。

可写根本身始终保留一条可继承的 Modify 条目和一条可继承的 Low 标签，所以根下新建的文件和目录自动继承。应用自己的受保护目录使用受保护 DACL：只允许 SYSTEM 和同时带当前用户与 LOCAL 登录组的进程访问；工作区受限令牌禁用 LOCAL 组，所以读不到也写不了、删不了，普通桌面进程照常访问。受保护清单由 `DesktopBetaWorkspace.protectedRoots` 在一处给出，内容是整个数据目录、整个配置目录和 `~/.reduction-mcp-accounts`；对账后新写入内部目录的文件继承保护。任务工作根是数据目录旁边的独立目录 `<数据目录名>-work`，不在受保护清单里，启动对账把它下面的 `work/` 整个登记为可写根；任务目录及其全部父目录对沙箱都可 stat，因此不需要在隐藏目录里给任务目录开口。用户授权文件夹仍可能位于别的受限目录，`EnsureHoleAccess` 和 `GitCeilings` 只为那种授权文件夹保留，任务工作根不依赖它们。只读附件目录仍在命令启动时按同一规则放开为只读，旧 job 私有目录不在放行名单里。

```mermaid
flowchart LR
  U["你在设置里授权文件夹"] ==> G["对账：可写根低完整性标签 + 能力 SID\n嵌套只读显式 Medium；完全权限不标 Low"]
  G ==> R["命令：低完整性令牌 + 写限制令牌\n读和网络用当前用户，整盘可读"]
  R ==> OK["可写根内：新建 / 修改 / 删除 / git commit\n启动 Python / Node / Git"]
  R ==> DENY["可写根外或只读根：删除 / 空目录 / rm -rf\n移入可写根 / 重命名 被拒"]
  G -.-> X["取消授权、改只读或改完全权限\n立即撤销标签和 SID，不等下一条命令"]
  R -.-> C["取消 / 显式时限：作业对象收树"]
  R -.-> GAP["已知边界：另一个 Low 可写根里的删除仍放行"]
```

## 职责

| 谁 | 负责什么 |
| --- | --- |
| 宿主（`DesktopSuperAgent.refresh` 的现有 reconcile 入口） | 保存设置和应用启动时交出授权的文件夹、三档权限（`read` / `write` / `full`）、是否保护 `.git` 和私有路径；取消授权时触发同一入口；草稿的上级目录也由这同一个入口整个登记为可写 |
| `ReductionWorkspace.exe` | 由真实路径确定稳定能力 SID；对账时加/删 ACL、加/删完整性标签（可写 Low、嵌套只读显式 Medium、撤销恢复）、给共享受保护清单设受限 DACL 和加/删 `.git` 保护；每条命令按宿主给出的 `cwd`、`argv`、环境、可选时限、本次可写文件夹列表和是否完全权限创建低完整性受限令牌或普通用户令牌、启动进程、收作业树；没有 `timeoutMs` 时不设运行时限 |
| 宿主 `WorkspaceProcessRunner` / `WorkspaceBash` | 传真实 `cwd`、本次可写文件夹列表、是否保护 `.git`、环境、可选时限（任务命令不传）；读输出、判退出码、取消/显式超时；不再每命令授权 |
| 应用工作根 | 启动时只通过 `reconcile` 登记数据目录旁 `<数据目录名>-work/work` 整个为可写；不在隐藏数据目录内，不需要 `EnsureHoleAccess`；不再有单独的草稿登记入口或草稿清单 |

能力 SID 由规范化后的真实路径确定（SHA-256 后编码成 `S-1-5-21-…`），同一路径每次得到同一个 SID；不创建 AppContainer profile，也不按命令派生新身份。

## 受限令牌

- `CreateRestrictedToken(WRITE_RESTRICTED)`，限制 SID 列表为：本次可写文件夹的 SID、令牌的登录 SID、Everyone；同时把 LOCAL 登录组设为仅拒绝，应用自己的受保护目录只允许带 LOCAL 的用户进程访问。再把令牌的完整性级别设为 Low；读和网络保持当前用户的能力（受保护应用目录除外）。
- 新令牌的默认 DACL 给登录 SID 完全控制、给 OWNER RIGHTS 只读控制；启用 `SeChangeNotifyPrivilege`。这是官方 Windows 沙箱做法，避免受限令牌在启动时访问不了自己的进程/线程或桌面。
- 用 `CreateProcessAsUserW`、作业对象（`KillOnClose`、活动进程上限）和显式 `winsta0\default` 启动命令。命令的 stdout/stderr 就是助手的管道，退出码就是命令的退出码；未启动命令用保留退出码 125 加一行结构化 stderr。
- 只读工作区不把它的 SID 放进令牌，也不加 Low 标签；嵌套在可写根里的只读根显式标成 Medium，挡住父根的 Low 和对父根 SID 的继承写入。完全权限根同样不标 Low、不加 `.git` 保护，命令以用户本人令牌启动。受保护应用目录靠受保护 DACL 和禁用 LOCAL 组挡住，不依赖完整性标签。

## 状态

```mermaid
stateDiagram-v2
  direction LR
  state "未授权" as Absent
  state "可写（Low + 能力 SID）" as Granted
  state "只读（Medium，无写条目）" as ReadOnly
  state "嵌套只读（显式 Medium）" as Nested
  state "完全权限（用户令牌）" as Full
  state "执行中（低完整性令牌）" as Running
  state "已撤销" as Revoked
  state "文件夹不存在" as Missing
  state "已拒绝" as Refused
  [*] --> Absent
  Absent --> Granted: WD02 / WW01 对账登记可写（一次遍历 DACL + Low 标签）
  Absent --> ReadOnly: WD01 / WW18 对账登记只读（不加标签）
  Absent --> Full: WD08 / WW19 对账登记完全权限（不标 Low）
  Granted --> Running: WD04 / WW02 开始受限命令（Low 令牌 + 该根 SID）
  ReadOnly --> Running: WW03 只读根命令（不放该根 SID，Medium 挡住写删）
  Full --> Running: WD08 / SA05 完全权限命令（用户令牌，不受限）
  Running --> Granted: WW04 命令结束
  Running --> Granted: WW05 取消并确认进程树退出
  Running --> Running: WD05 可写根外或只读根的删除/移走/重命名被拒（命令非零，原文件仍在）
  Granted --> Granted: WD04 / WW06 再次命令或对账复用标签和 SID
  Granted --> ReadOnly: WD03 / WW07 改为只读（移除 Low 标签 + SID）
  ReadOnly --> Granted: WD02 / WW08 改回可写（恢复 Low 标签 + SID）
  Granted --> Full: WD08 改为完全权限（移除 Low 标签 + SID）
  Full --> Granted: WD09 改回可写（恢复 Low 标签 + SID）
  Granted --> Revoked: WD03 / WW09 取消可写授权（移除 Low 标签 + SID）
  ReadOnly --> Revoked: WW10 取消只读授权
  Full --> Revoked: WD08 取消完全权限授权
  Granted --> Nested: WD06 可写根内登记只读子根（显式 Medium）
  Nested --> Granted: WD07 嵌套只读改可写（恢复 Low + SID）
  Nested --> Revoked: WD03 取消嵌套只读授权（移除显式 Medium，恢复继承）
  Absent --> Missing: WW11 文件夹已不存在
  Granted --> Missing: WW12 命令前发现文件夹已不存在
  Absent --> Refused: WW13 对账标签或写入失败
  Granted --> Refused: WD02 / WW14 对账标签或写入失败
  Granted --> Refused: WD10 连续 15 秒没有进度（卡住）
  Missing --> Granted: WW16 文件夹恢复后重新对账
  Refused --> Granted: WW17 修复后重新对账
  Revoked --> Granted: WW15 重新授权
```

| 边 | 失败去向 | 能区分结果的证据 |
| --- | --- | --- |
| WD01 / WW01、WW18 | 根不存在去 Missing/拒绝 | 只读根没有能力 SID 条目，也没有 Low 标签；读成功，写/删失败 |
| WD02 / WW01、WW06 | 标签或自检失败去 Refused（`sandbox_write_denied`，带路径、SID、ACL 和标签） | 一次 `TreeSetNamedSecurityInfo` 同时设置可继承 Modify 和 Low 标签并逐对象报告进度；可写根出现 `Low Mandatory Level:(OI)(CI)(NW)`，已有子文件变为 `(I)(NW)`；自检在 Low 令牌下真实创建、写入、删除成功；重复对账不重写既有标签和 ACL |
| WD10 / `interruptedReconcile`、`test_in_progress_root_rewalks_whole_tree` | 连续 15 秒没有任何进度时报“卡住”（不是总时长超时）；中断后未完成的根在再次对账前拒绝命令（`sandbox_write_denied`），下次对账重走整棵树 | 助手 stderr 逐对象写 `{"stage":"progress","root","objects"}`；打断后 `grants.json` 的 `pending` 含该根，再次对账后清空且深处文件有 Low 标签和能力 SID，受限命令可写，外部仍不可删；授权进行中到达的命令等对账完成后第一条命令立刻启动 |
| WD03 / WW07、WW09、WW10 | 移除失败保留拒绝原因，不等下一条命令 | 改只读或取消授权后原根不再是 Low（顶层清除显式标签，嵌套只读改为显式 Medium 或恢复继承）；能力 SID 消失；随后写/删失败，原文件字节不变 |
| WD04 / WW02、WW04、WW05、WW08 | 准备失败或目录不存在去 WW12，返回 125 | 命令在真实 `cwd` 里以 Low 令牌运行；可写根内新建/修改/删除、`git status/log/diff/add/commit` 都成功；退出码等于命令退出码；取消后作业树退出；重复命令和重复对账没有新的安全描述符变化；任务里的命令请求不带 `timeoutMs`，没有运行时限，停止任务后进程树退出 |
| WD05 / WW03、WW13、WW14 | 失败表现为命令非零、原文件仍在、目标不存在 | 可写根外文件、空目录、`rm -rf` 整棵树、移入可写根的源文件、同目录重命名、只读根文件删除全部被拒且原文件字节不变；仍可读可写根外文件和启动常用程序 |
| WD06 / 原 `nestedReadOnly` | 写或删除被拒时命令非零 | 可写根内只读子根显式为 `Medium Mandatory Level:(OI)(CI)(NW)`，非沙箱 ACL 条目逐条不变；读成功，写/新建/删失败；文件内容不变 |
| WD07 / 新增 `nestedReadOnly` 恢复段 | 失败保留拒绝原因 | 取消嵌套只读登记后子根恢复继承 Low，能力 SID 条目回到登记前状态，写入成功 |
| WD08 / SA05、`fullAccess` | 显式时限/取消仍失败并收树 | 完全权限根不标 Low、没有能力 SID，命令以用户身份运行；目录外写入和删除成功；受限任务不能删除该根文件（Medium 挡住 Low）；显式超时仍报超时，取消后进程树退出；任务里的命令没有运行时限 |
| WD09 / 新增 | 自检失败去 Refused | 完全权限改回可写后重新出现 Low 标签和能力 SID 条目；受限命令恢复根内写/删、根外拒绝 |
| WW11 | 授权请求被拒并写明“文件夹已不存在” | 文件夹不存在的授权请求在命令前得到拒绝 |
| WW12 | 命令前发现文件夹已不存在，返回 125 且没有命令进程 | 助手 stderr 写 `{"stage":"prepare",…}` 并带原路径 |
| WW13、WW14 | 对账自检或标签失败时返回 125 并写 `sandbox_write_denied`，带根路径、SID、ACL 和标签；失败根不在 `grants.json` 的 `roots` 里，只进拒绝清单 | 失败发生在命令启动前，没有命令进程，助手 PID 已退出；健康根照常运行；模型收到的工具结果保留原 code、路径和原因 |
| WW15 | 重新授权后标签和 ACL 重新出现，命令恢复可执行 | 重新授权后受限命令恢复成功 |
| WW16 | 文件夹重新出现并再次对账后，命令照常启动 | 文件夹恢复后命令成功 |
| WW17 | 修复失败原因后，下一次对账成功 | 下一次对账清空拒绝清单 |

## 独立复现

运行 `python -I -B dev/checks/platform/windows/native-workspace-command.py --shell <外壳目录> --git <Git>`，每次使用独立临时目录。无需启动桌宠、打开预览或授权个人文件夹。任一用例失败时进程返回非零退出码。Windows 的整盘读取、完全权限、`.git` 保护等宿主场景由 `HostCommandContract --platform windows` 运行。

原生用例覆盖只读盘下的受保护文件、嵌套可写项目和工单、重启后读取清单、相邻路径拒写、撤销后拒写，以及可写项目内只读子目录的权限切换。另有 `WORKSPACEHOST01` 从宿主的 Shell 工具运行 Git、超时、取消、网络和卡片回调等场景。

WW06 曾在每次启动时重复写权限。Windows 为允许修改的条目自动添加 Synchronize，直接与 Modify 比较总会失配。现在由同一个系统规则对象决定写入内容和比较值。测试监听真实安全描述符变化，第一次登记必须收到通知，再次对账不能收到重复写入通知；Windows 实跑确认快速路径命中（`test_repeat_reconcile_keeps_existing_grant_without_acl_rewrite`）。没有用执行耗时猜测是否重写。

## `.git` 保护

可写文件夹默认保护 `.git`，含义只是**防止删除或整体移走 `.git` 这个目录**，不干扰提交。设置页授权文件夹处可以关闭，默认开着；完全权限档不适用保护。

- 保护什么：开启保护的可写根里，已存在的 `.git` 目录不能被删除、改名或整体替换。Windows 在 `.git` 目录对象上加 `Everyone` 的显式拒绝 `DELETE`，并在它的上级目录加不继承到内部的显式拒绝 `DeleteSubdirectoriesAndFiles`，两条都不继承到 `.git` 内部；Low 令牌与可写根内的 `.git` 同级，完整性挡不住删除，所以这条显式拒绝仍然需要；`Everyone` 一份即可覆盖所有受限令牌，不再重复给能力 SID 加一份。Linux 把 `.git` 作为独立的可写绑定挂载点，`rmdir`/`rename` 它得到忙错误。关闭保护或改只读/完全权限后下一次对账/命令撤掉保护。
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
| GP01 | 对账后 `.git` 有 Everyone 的拒绝 DELETE 条目，上级目录有不继承的拒绝 DeleteSubdirectoriesAndFiles；Linux 检查挂载点存在 |
| GP02 | 关闭开关重新对账后，两条拒绝条目消失；Linux 下一次命令不再绑定独立 `.git` 挂载 |
| GP03 | `git add`、`commit`、切分支、`gc` 的退出码为 0，提交与分支出现在真实仓库 |
| GP04 | 低完整性令牌下 `rm -rf .git` 以非零退出失败；`.git` 目录仍存在（内部文件仍可写，因此不把这一条说成保护历史内容） |
| GP05 | 失败后 `.git` 目录仍在，保护条目保持 |

检查 `gitProtection` 在保护开着时验证提交/切分支/回收成功、`rm -rf .git` 失败，关闭后删除成功；完全权限档下不修改 `.git` 保护。

## 应用自己的受保护目录

`DesktopBetaWorkspace.protectedRoots(data, config, home)` 是唯一隐藏清单：整个数据目录、整个配置目录（含保存密钥与设置）和 `~/.reduction-mcp-accounts`，不再按快照逐项列举，下一层嵌套的路径去重。Windows 对账先给这些整目录设受保护 DACL（`D:P`，仅 SYSTEM 与同时带当前用户和 LOCAL 的进程可读写），再对位于其中的用户授权根和本次只读挂载加显式放行：写根的用户本人与能力 SID Modify、只读挂载的用户本人与能力 SID ReadAndExecute。受限令牌禁用 LOCAL，所以只有带本次 SID 的命令能打开放行的那一块，别的内部文件和旧 job 目录仍读不到、写不了、删不了。任务工作根是数据目录的平级目录，不属于受保护清单，里面的任务目录不需要开口；Linux 额外把任务工作根整体遮住再挂回当前任务自己的目录，保持任务之间不可见。检查用 `protected`、`privateWhole`、`stableInput`、`taskWorkRoot` 在 Windows 实跑读、写、删除拒绝、对账后新文件、第二命令仍可读输入以及任务目录全部父目录可 stat；Linux 用同一份清单遮成空只读挂载，在 `ticket-workspace.py`、`HostCommandContract` 和 `nativeWorkRootCannotReadOrWritePrivateToolStateOrFrozenInputs` 核对。

## 只读根与撤权范围

把整个盘设为只读时，其中可能有系统保护的文件。旧版在 WW01 对每个只读根调用撤权并读取全部直接子项的 ACL，遇到拒绝访问就中断，导致无关工作区也无法登记。WW07、WW09 同样会被无关子项阻塞。

当前授权只在根上写入可继承条目，撤销也只处理该根。嵌套只读目录、受保护路径和工单草稿上级目录各按自己的登记处理。旧版 AppContainer 授权保留原清理范围。回归用禁止读取权限信息的子文件，验证清单落盘、相邻可写根实际写入、撤销后拒写和原文件不变。另一个检查在对账登记后可写根下创建文件和子目录，再撤权，确认持有旧路径的令牌写不进任何已有子项或新增子路径（`revokedSubtree`）。目标根本身的权限故障仍须报错。

**删除边界（2026-12-15 实现）**：命令令牌降到 Low，可写根及其已有内容在授权时打上可继承的 Low 标签。Windows 不把 `DELETE` / 父目录 `FILE_DELETE_CHILD` 交给写限制令牌的限制 SID 检查，但完整性检查会覆盖删除：范围外的 Medium 文件、空目录、整棵树、只读根里的文件和移入可写根的源删除都被拒，原文件仍在；可写根内新建、修改、删除和 `git commit` 正常。已知边界见开头的“可写文件夹之间不互相隔离”和下面“实现约定”。

## 工单草稿目录

草稿不再单独登记：启动对账把任务工作根下的 `work/`（`<数据目录名>-work/work`）整个登记为可写，和普通授权根走同一个 `reconcile`。它在隐藏数据目录之外，因此对账不触发任务目录的 `EnsureHoleAccess`，目录及其全部父目录对沙箱可 stat。没有 `register-draft` 操作、没有 `WorkspaceDraftRegistrar`、没有 `Manifest.drafts` 或 `draftParent` 标志；命令的可写列表仍可写具体草稿目录，助手按清单里包含它的可写根的 SID 授权。登记失败时父目录和其他失败根一样不留在清单的 `roots` 里、进入拒绝清单，之后写该父目录下任何草稿的命令在启动前被拒。旧版本工作目录的启动迁移见[数据目录与任务工作根](../../app/data-layout.md)。

## 工作区如何找到本机工具

在 Windows 命令行能运行的工具，工单也应该能按名称找到。比如生成报告时，先找桌面进程启动时继承的 Windows 工具，再找随包提供的工具。只继承工具路径，临时目录仍在工单内。Windows 和 WSL 是两个系统，不能借另一端的普通终端绕过目录授权。

- WP01 原先只读请求的 PATH，遗漏宿主 PATH。现在工作区自身的命令入口优先，接着按宿主绝对目录顺序查找，再用系统与安装包目录补缺。用带空格的独立目录启动一个只有宿主能找到的工具，检查退出码和真实输出。
- WP02 宿主缺少转换器时，用随包 Pandoc 在工单内把 Markdown 转成 HTML，读回生成的标题。工具缺失时保留命令失败结果。
- WP03 工作区之外仍不可写，宿主的密钥和私人环境变量不进入命令。Linux 只读挂载系统工具与运行数据，保留隔离的主目录和网络。

## 实现约定

- 权限的添加、撤销、完整性标签和稳定 SID 都在可信的 `ReductionWorkspace.exe`（C#）里完成。宿主只表达“文件夹、三档权限（`read` / `write` / `full`）、是否保护 `.git`、私有路径”，不读写授权清单。
- 登记自检失败的事实只有一份，存在 `WindowsWorkspaceSandbox` 实例里（宿主不另存）：一次对账会验证所有可写根，把失败的根和当时的路径、SID、ACL 证据写进结构化的 `sandbox_write_denied`，并把失败根从清单的 `roots` 移出、撤销其授权；之后任何把这些根或其下目录列为可写的 `run` 都在启动进程之前被拒绝，其他已通过自检的根照常运行。下一次对账成功即清空。
- 可写根里由用户自己登记为只读的根（`A\B`）不会写穿：给 `B` 显式设置可继承的 `Medium` 完整性标签覆盖父根 `A` 的 Low 继承，读仍成功，写、新建、删除失败；不改动 `B` 原有 DACL 条目。取消该只读登记时清除显式标签，`B` 恢复继承父根的 Low，可写恢复。
- 对账的清单只有一份：`<config>/native-workspace/grants.json` 保存通过登记的授权根（路径、权限档 `read`/`write`/`full`、是否保护 `.git`）、已通过写入自检的根，以及本轮对账开始前记下、全部完成才清空的 `pending` 根；应用启动和设置变化走同一个入口，草稿上级目录也在同一份清单里；清单里不再出现的路径被撤销并清除其标签，级别变化的路径按新档位加/撤标签和 SID；登记失败的根不在 `roots` 里。`pending` 中的根下一次对账强制重走整棵树；命令的 `cwd` 或可写路径与 `pending` 相交时在启动前以 `sandbox_write_denied` 拒绝，授权进行中到达的命令由宿主等到对账完成后再启动。
- 首次注册可写根用一次 `TreeSetNamedSecurityInfo` 同时写入可继承 Modify 和 `S:(ML;OICI;NW;;;LW)`，并逐对象回调把进度以 `{"stage":"progress","root","objects"}` 写到 stderr；嵌套只读的显式 Medium 与清除显式标签也走同一次树遍历并报告进度。宿主只在连续 15 秒（正常每个对象几毫秒，即使杀毒软件拖慢也很少超过这个间隔）没有收到进度时判“卡住”并结束助手，总时长不设上限；成功退出码仍由最后的 `stage="prepare"` 行或 0 判定。
- 授权文件夹的权限存储值是只读 `read` / 可写 `write` / 完全权限 `full`（默认只读），不再用旧的布尔字段；读到旧布尔记录时在加载事务里按“可写=可写、其余=只读”写回新值，之后只处理新格式。助手对账请求和清单也只带 `access` 档位。完全权限只改变主工作区命令的策略值，仍是同一个 `run` 入口；完全权限根不标 Low、不加 `.git` 保护，受限任务不能删除它。
- 命令被拒时 `WorkspaceBash` 把沙箱返回的原 code、路径和原因原样交给模型（结构化失败回执的 `errorCode` 是真实 code，正文带路径和原因），不再统一改写成 `executor_unavailable`。
- 旧版本留下的 `grants-*.json` 与 `Reduction.Workspace.*` AppContainer profile 只在对账时按旧清单清理；清单外的东西不碰。
- 授权条目由托管 ACL API 计算目标 DACL（能力 SID 不是本机账户，`icacls` 无法解析），再与完整性标签组成同一个安全描述符交给 `TreeSetNamedSecurityInfo`：可写根 `S:(ML;OICI;NW;;;LW)`，嵌套只读/完全权限根在可写父根内用显式 `ME`，撤销时清除显式标签。撤销时删除显式条目，继承条目由系统随父项 DACL 更新；对账先比较已有标签和规则，已是目标值不重写，非 NTFS 卷在授权时返回 `sandbox_write_denied`（带文件系统和标签证据），不静默降级。
- 命令不再复制 busybox/git、不再建临时目录树、不再映射盘符；`PATH` 直接加入安装包里 `busybox.exe` 与 `git` 的真实目录。
- 卡片回调：宿主为每条命令在 `127.0.0.1` 上开一次性 HTTP 端点（随机端口 + 一次性口令），把 URL 和口令放进受限命令的环境；`reduction` CLI 向它 POST 一次并打印宿主分派器的结果。网络已经可用，这比命名管道更简单，也便于两个平台以后共用同一协议。Linux 监督器本任务不改，仍走原有通道。
- 命令请求的 `timeoutMs` 可缺省：缺省时不设运行时限，只在命令自己结束、任务结束、用户停止或软件退出时收掉进程树；显式给出的正整数仍作为直接调用的时限，任务里的命令不带它。Windows 助手和 Linux 监督器都按同一个规则读取这个字段。
- Git 与 Shell 走同一个 `run`：目录校验只是普通 `git config`，没有第二个身份。助手不再提供 `--sid`、`grant`、`run-spec` 三个入口；同一路径永远只由 `SidFor(规范路径)` 得到一个 SID。
- 助手在“还没运行命令就失败”时用保留退出码 125，并在 stderr 按字节写一行 `{"stage":"prepare","code","message","path"}`；宿主只在 stderr 末行是这条且 `stage=="prepare"` 时判“未启动”。命令自己的 125 不会混淆。
- 低完整性下 BusyBox 执行最后一条外部命令时不会等它结束；助手在 `/bin/sh -c` 脚本末尾补一个 shell 内建的状态保存与 `exit`，让最后一条命令的 stdout/stderr 和退出码都保留原样。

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

## 验证记录（2026-12-15，Low 完整性删除边界，本机 Windows，27 条）

源码编译当前 `workspace-command.cs`，配本工作树构建的 `desktop.jar` 与临时暂存的 BusyBox、Git、Python、Node，在独立临时目录运行 `HostCommandContract --platform windows --files 10000`：

```
     reconcile: 3431 ms
PASS success
PASS nonzero
PASS timeout
PASS cancel
PASS git
PASS readOutside
PASS writeOutside
PASS readonly
PASS network
     reconcile: 6774 ms
PASS checkout
     checkout: 10000 files, registration 6775 ms, first command 378 ms, reused 278 ms
PASS card
PASS prepare
PASS newEntries
PASS protected
PASS capability
PASS ticket
PASS selfCheck
PASS deniedRoot
PASS nestedReadOnly
PASS fullAccess
PASS gitProtection
PASS revokedSubtree
PASS deleteBoundary
PASS threeTiers
PASS labelRevoke
     known gap: a restricted task deleted a file in another Low writable root (accepted)
PASS crossRootDelete
PASS runtimeTools
PASS all 27 host command cases on windows
```

`native-workspace-command.py` 在暂存外壳上 11 条通过（含重复对账不重写 ACL 和 Low 标签、嵌套只读显式 Medium 与恢复继承）；`test_host_path_and_packaged_document_conversion` 因暂存目录没有 pandoc 未通过（`pandoc: not found`），不是本轮改动引入。非 NTFS 卷和从别处移入的中完整性文件未在本机单独实验；它们的处理与边界写在上文。临时目录、标签和进程在检查结束后清理。

## 验证记录（2026-12-16，首次授权一遍走完、进度看门狗与可续做）

测量都在 `%TEMP%` 下自建的独立临时目录里完成；每档每个状态各新建目录测三次。改前用探针分别调用托管 ACL 写入与标签写入（对应旧 `EnsureRule` 和 `EnsureLowLabel` 两次遍历）；改后调用真实助手的 `reconcile`（一次 `TreeSetNamedSecurityInfo` 同时写 DACL 与 Low 标签，含写入自检和清单）。单位毫秒：

| 文件数 | 状态 | 改前 DACL 三次 | 改前标签三次 | 改前两遍合计（三组） | 改后 reconcile 三次 |
| --- | --- | --- | --- | --- | --- |
| 1,000 | 刚创建 | 85 / 74 / 64 | 76 / 71 / 67 | 161 / 145 / 131 | 283 / 296 / 265 |
| 1,000 | 已存在（20 秒后） | 67 / 64 / 59 | 64 / 71 / 84 | 131 / 135 / 143 | 291 / 293 / 256 |
| 10,000 | 刚创建 | 751 / 820 / 886 | 1043 / 1120 / 685 | 1794 / 1940 / 1571 | 1243 / 1096 / 1010 |
| 10,000 | 已存在（20 秒后） | 921 / 1151 / 830 | 563 / 642 / 742 | 1484 / 1793 / 1572 | 1520 / 1305 / 1285 |
| 70,000 | 刚创建 | 13874 / 9080 / 10760 | 11959 / 8757 / 8651 | 25833 / 17837 / 19411 | 16047 / 16568 / 8736 |
| 70,000 | 已存在（20 秒后） | 20586 / 15739 / 14450 | 15357 / 16395 / 16734 | 35943 / 32134 / 31184 | 23194 / 15829 / 9759 |

测量期间机器上有用户正在运行的 Reduction 应用进程，没有其他 Windows 包检查；不同批次磁盘负载有波动。改后总时长比改前两遍短，且进度行约每 128 个对象一行（70,000 文件 1096 行）。

打断实证：用自己启动的助手 PID，在 30,000 文件首次对账的 DACL 与标签传播中分别 `taskkill /PID <pid> /F`。打断后检查到部分子项已有权限/标签而深处文件没有（中途状态），根目录当时未提交；再次对账重走整棵树后深处文件恢复可写、外部文件删除仍被拒。授权开始前 `grants.json` 写入 `pending`，完成后清空；把根目录已完好但深处文件缺少标签的现场标记为 `pending` 后再次对账，整棵树被重写（`test_in_progress_root_rewalks_whole_tree`）。`pending` 期间命令在启动前以 `sandbox_write_denied` 拒绝；`HostCommandContract` 的 `interruptedReconcile` 在 Windows 上实跑通过。

进度看门狗：假进程不输出进度时 15.06 秒报 `Windows workspace reconciliation stuck: no progress for 15 seconds`；每秒输出进度行的假进程运行 32.6 秒后正常通过（没有总时长上限）。

本机 Windows 上 `HostCommandContract` 29 条用例连续三次通过（`--files 70000`，三次均 `PASS all 29 host command cases on windows`）；`native-workspace-command.py` 14 条通过；Linux 上 `HostCommandContract` 18 条通过；`:platform:windows:verifyWindowsCheckSources` 通过。

## 验证记录（2026-12-16，任务工作根移到隐藏数据目录之外）

源码编译当前 `workspace-command.cs`，Java 用本机 Windows JDK 17，Packaged BusyBox、Git、Python、Node 放在独立临时 bundle 中，`HostCommandContract --platform windows --files 1000` 32 条全部通过。`taskWorkRoot` 用例让任务目录位于数据目录旁的 `<数据目录名>-work/work/`，隐藏数据目录仍设受保护 DACL，任务目录不在 `privatePaths` 内：

```
PASS taskWorkRoot
PASS all 32 host command cases on windows
```

该用例依次运行 `git init && git status`、`git rev-parse --show-toplevel`、`node -e "require('fs').statSync('..')"`、`python -c "import os;os.stat('..')"`、逐级 `os.stat` 全部父目录和 `npm --version`（打包环境没有 npm 时输出 `NPM_NOT_PRESENT` 且退出码 0），全部退出码 0；同时核对任务目录和任务工作根没有显式用户 FullControl 放行条目（`EnsureHoleAccess` 未触发），隐藏数据目录里的文件仍不可读。把 `workspace-command.cs` 的 `GitCeilings` 临时置空后重编，同一 `taskWorkRoot` 用例仍全部通过，证明任务目录不再依赖 ceiling。Linux 同一用例在 `:platform:windows:verifyHostCommandContract` 通过。

反例对照：把任务目录放回隐藏数据目录之下（`data/native-runtime/superagent-beta/work/sample-ticket`）并把 `GitCeilings` 临时置空后，同一组检查在逐级 `os.stat` 访问 `…/native-runtime/superagent-beta` 时以 `PermissionError: [WinError 5] 拒绝访问` 失败；原任务目录在工作根外时同样的 `os.stat('..')` 正常，说明用例能区分隐藏父目录与平级工作根。
