# 命令执行：一份请求，只看退出码

> 一个沙箱接口、状态图、不变量和两平台差异见 [一个沙箱接口](workspace-sandbox.md)。

你在对话里说“把实验室的清单整理一下”。执行者不是在你电脑上随便开一个 shell：宿主要先确认这段命令属于哪个文件夹、能读还是能写，然后在一个只能看到这些文件夹的沙箱里跑。命令的每一行输出都由宿主从管道读走，命令结束时的退出码就是成败；没有 `READY`、`EXIT`、`NOT_STARTED` 这种“文字信号”。

2026-12-12 的事故就是文字信号造成的。Windows 上命令其实跑成功了，应用却判失败：`workspace_command.py` 用 `print("READY")` 写标准输出，Windows 文本模式写成了 `READY\r\n`；宿主 `WorkspaceBash.frame()` 读到 `\n` 为止，拿 `READY\r` 和 `"READY"` 比较，永远不相等。同一行的 stderr 是按字节写的，没有这个问题。于是同一套逻辑在 Windows 和 Linux 悄悄分叉。

本文是第 1 步的约定：先写清目标形态、状态机和验收检查，之后再删旧实现。本文不删除也不改写现有实现。

```mermaid
flowchart LR
  U["你发一句话"] ==> H["宿主：确定文件夹和读/写"]
  H ==> S["启动沙箱助手"]
  S ==> R["命令在沙箱里运行<br/>stdout/stderr 走管道"]
  R ==> E["助手退出 = 进程树已退出<br/>退出码即成败"]
  E ==> M["把退出码、输出、是否超时交给模型"]
  R -.-> C["取消 / 超时 / 撤权：按 PID 结束助手<br/>作业对象或 cgroup 收掉整棵树"]
  H -.-> X["保存设置或启动对账时：文件夹不存在/写入失败<br/>不登记可写条目"]
  R -.-> K["卡片命令：一次性口令的回调通道"]
```

## 一份请求

执行者命令和目录检查（例如 Git 校验）共用下面这一份请求。不存在第二种“Shell 帧”。

| 字段 | 含义 | 谁给 | 备注 |
| --- | --- | --- | --- |
| `identity`（Linux） | 这个沙箱的稳定身份 | 宿主 | 由工作区真实路径散列；同一路径复用同一个身份 |
| `mounts`（Linux） | 要交给沙箱的文件夹 | 宿主 | 每项 `{path, source, writable}`；`path` 是沙箱里的名字，`source` 是硬盘上的真实文件夹，整个交出，不遍历、不复制 |
| `writable`（Windows） | 本次可写文件夹 | 宿主 | 真实路径列表；助手只为这些路径把能力 SID 放进受限令牌。只读文件夹不在列表里 |
| `excluded`（Linux） | 授权文件夹里必须挡住的私有目录 | 宿主 | 应用的私有目录、工单输入、内嵌的另一个授权根 |
| `cwd` | 命令从哪开始 | 宿主 | Linux 通常是 `/workspace`；Windows 是主工作区或草稿目录的真实路径 |
| `argv` | 程序和参数 | 模型 | Shell 就是 `["/bin/sh","-c",脚本]`；目录检查就是 `git …` |
| `environment` | 允许带进沙箱的变量 | 宿主 | 名字含 `KEY|PASSWORD|SECRET|TOKEN` 的丢弃 |
| `timeoutMs` | 这条命令的时限 | 宿主 | 从“命令开始运行”算，不含授权 |
| `outputLimitBytes` | stdout/stderr 各保留多少 | 宿主 | 超过就只留前 N 字节并标记 `truncated`，其余继续排空 |
| `callback`（Windows） | 卡片回调通道 | 宿主 | `{kind:"http", url, token}`；`127.0.0.1` 随机端口 + 一次性口令 |
| `callback`（Linux） | 卡片回调通道 | 宿主 | 沿用现有本地套接字通道；本任务不改 Linux 监督器 |
| `stateRoot` | 授权记录和撤销对账的位置 | 宿主 | 只有宿主读写 |

Windows 上授权不再是每条命令前的控制操作：宿主在保存设置和应用启动对账时把“文件夹、读或写、私有路径”交给助手一次，助手加/删 ACL。命令请求里只带本次可写文件夹列表。Linux 仍保留现有的每命令授权步骤，本任务不改它；这样两个平台的“首次授权很慢”都不会落进命令时限。

## 结果怎么取

- **退出码**：命令自己的退出码就是成败。助手完成沙箱准备后运行命令，并把命令的退出码作为自己的退出码；`0` 成功，非零原样交回。助手在“还没运行命令就失败”时使用一个保留退出码并在 stderr 写一段结构化错误，宿主据此判“未启动”（不是命令失败）。
- **stdout / stderr**：直接从助手的两个管道读到 EOF。宿主按 `outputLimitBytes` 保留并给出 `stdoutTruncated`、`stderrTruncated`；超出部分继续读掉，避免命令阻塞。
- **是否超时**：由宿主按墙上时钟判定（它知道用户给的时限）。到点后宿主按记录的 PID 结束助手；Windows 作业对象的 `KillOnClose`、Linux cgroup 的 `--die-with-parent` 保证整棵树一起退出。助手另有一个略大于用户时限的硬上限作为兜底。
- **进程树是否退干净**：不看任何文本回执。助手退出就代表树已退出；助手被外力强杀时，作业对象 / cgroup 在内核里收尾。宿主只根据“助手进程已退出”判断。
- **卡片回调**：命令运行期间，`reduction` CLI 走宿主给的 `callback` 通道调用卡片工具；返回值是宿主分派器的真实结果，不是再走一条 stdout 文字通道。

## 状态

```mermaid
stateDiagram-v2
  direction LR
  state "空闲（初态）" as Idle
  state "正在授权文件夹" as Authorizing
  state "正在启动沙箱" as Starting
  state "命令运行中" as Running
  state "已请求停止，等树退出" as Stopping
  state "命令已结束，有退出码" as Finished
  state "未启动命令" as Refused
  state "助手异常，效果未知" as Unconfirmed
  state "已交给模型（终态）" as Returned
  [*] --> Idle
  Idle --> Starting: CX01 收到执行请求（Windows）
  Idle --> Authorizing: CX01 收到执行请求（Linux）
  Authorizing --> Starting: CX02 授权成功
  Authorizing --> Refused: CX03 授权失败 / 文件夹不存在 / 身份建立失败
  Starting --> Running: CX04 助手开始运行命令
  Starting --> Refused: CX05 助手起不来或准备阶段失败
  Running --> Finished: CX06 命令自行结束（成功或非零）
  Running --> Stopping: CX07 到时限（宿主判定超时）
  Running --> Stopping: CX08 用户取消
  Running --> Stopping: CX09 运行中授权被撤销
  Running --> Finished: CX10 输出达到上限（排空并截断）
  Running --> Running: CX17 卡片回调成功
  Running --> Running: CX18 卡片回调失败（命令继续）
  Stopping --> Finished: CX11 进程树确认退出
  Stopping --> Unconfirmed: CX12 助手被强杀或无法确认
  Finished --> Returned: CX13 交付退出码与输出
  Refused --> Returned: CX14 交付结构化拒绝
  Unconfirmed --> Returned: CX15 交付“效果未知”
  Returned --> Idle: CX16 下一次命令
```

| 边 | 事件 | 成功/失败去向 | 能区分结果的实际证据 |
| --- | --- | --- | --- |
| CX01 | 收到执行请求 | Windows 直接去启动，Linux 去授权阶段 | 宿主记录本次真实 `cwd`、可写文件夹、环境和时限；Windows 的命令启动不遍历或复制文件夹；助手进程尚未启动 |
| CX02 | 授权成功（Linux） | 去启动沙箱 | 真实文件夹的 ACL 出现该身份的可继承条目（或本来就有一条且级别相同）；授权耗时与命令时限分开记录。Windows 的条目在设置对账时已经加好 |
| CX03 | 授权失败 / 文件夹不存在 / 身份建立失败 | 去“未启动”，交回拒绝 | 助手返回保留退出码和结构化错误；没有命令进程，没有命令副作用；文件夹不存在时错误里带原路径 |
| CX04 | 助手开始运行命令 | 去运行中 | 助手 PID 存在；命令写入的标记文件出现或第一块输出到达；命令计时从这里开始 |
| CX05 | 助手起不来或准备阶段失败 | 去“未启动” | 启动器抛错或助手以保留退出码退出；stderr 有结构化“准备失败”；没有命令副作用 |
| CX06 | 命令自行结束 | 去“已结束” | 助手退出码等于命令退出码；stdout/stderr 与命令实际输出一致；写出的文件在真实文件夹里 |
| CX07 | 到时限 | 去停止，最终交回“超时” | 宿主按记录的 PID 结束助手；进程树不再存活；超时后本来会写的文件不存在 |
| CX08 | 用户取消 | 去停止，最终交回“已取消” | 取消信号后助手进程退出；记录过的 PID 全部不存活；取消后本来会写的文件不存在 |
| CX09 | 运行中授权被撤销 | 去停止，最终交回拒绝 | 授权检查在运行中失败；宿主结束命令；之后的请求直接走 CX03；没有新的副作用 |
| CX10 | 输出达到上限 | 去“已结束”，标记截断 | `stdoutTruncated`/`stderrTruncated` 为真；保留的字节数等于上限；命令仍拿到自己的退出码 |
| CX11 | 进程树确认退出 | 去“已结束” | 助手进程已退出；Windows 作业对象没有活动进程 / Linux cgroup 没有残留 PID |
| CX12 | 助手被强杀或无法确认 | 去“效果未知” | 助手退出码不是它给的命令退出码；没有清理回执；作业对象 / cgroup 里没有存活进程 |
| CX13 | 交付结果 | 回终态 | 模型下一轮收到的工具回执里，退出码、stdout、stderr、`timedOut`、`truncated` 都是实测值 |
| CX14 | 交付拒绝 | 回终态 | 模型收到结构化错误和原路径；本轮没有任何命令副作用；下一轮可以重试 |
| CX15 | 交付“效果未知” | 回终态 | 回执明确写“效果未知”，不冒充成功；可独立查到的副作用（写出的文件）与实际一致 |
| CX16 | 下一次命令 | 回空闲 | 复用同一身份，不再遍历整个目录；新命令重新计时 |
| CX17 | 卡片回调成功 | 留在运行中 | 宿主卡片分派器执行了一次；CLI 拿到它的结果；命令继续 |
| CX18 | 卡片回调失败 | 留在运行中 | 分派器或通道返回结构化错误；CLI 拿到错误；命令按自己的逻辑继续或退出，不被判成沙箱失败 |

## 首次授权的耗时

大目录第一次授权时系统要遍历现有内容，这一步**不计入命令时限**：状态机上它是 CX01→CX02，命令计时从 CX04 才开始。

界面在 `Authorizing` 阶段显示“正在授权文件夹…”和文件夹名，让用户知道在等授权而不是卡住。授权完成后命令才启动，用户看到的“命令用时”不含前面这段时间。第二次命令复用同一身份，不再遍历目录（CX16），所以首条命令的启动时间不随文件数量增长。

## 卡片回调

Windows 现在读和联网都保持当前用户的能力，所以卡片回调选**回环 HTTP + 一次性口令**：宿主为每条命令在 `127.0.0.1` 上开一个随机端口，生成一次性口令，把 URL 和口令放进受限命令的环境变量；`reduction` CLI 向它 POST 一次，宿主分派器执行卡片工具并返回结果。

理由：这是两个平台都能直接实现的最小协议，不需要给管道写 DACL、不需要额外助手进程，也不需要放宽任何文件名或目录权限。Linux 监督器本任务不改，仍走原有的本地套接字通道；等 Linux 执行层迁移时可以直接复用同一个 HTTP 协议。

旧的 AppContainer 探针结论（命名管道可行、回环不可达）只记录当时机制；新的 Windows 模型不再使用 AppContainer，因此回环 HTTP 成为更简单的选择。

## 文件改动与行数（第 2、3 步）

| 文件 | 现在 | 目标 | 大约 |
| --- | --- | --- | --- |
| `platform/windows/native/workspace-command.cs` | 1039 | 受限令牌、稳定能力 SID、对账时加/删 ACL、真实路径执行；删掉 AppContainer、临时树、junction、盘符和运行时复制 | 约 978 |
| `platform/windows/native/workspace_command.py` | 421 | Git 校验改用助手的 `grant`/`--sid`/`run-spec` 受限令牌；去掉 AppContainer 与盘符映射 | 约 390 |
| `plugin/tool/workspace/src/WorkspaceBash.kt` | 386 | Windows 传真实 `cwd` 和真实路径环境；保留挂载、取消、输出、退出码 | 约 234 |
| `plugin/tool/workspace/src/WorkspaceProcessRunner.kt` | 122 | Windows 分支发真实 `cwd` + 可写文件夹列表 + 回环 HTTP 卡片通道；Linux 保持原请求 | 约 300 |
| `dev/checks/platform/windows/native-workspace-command.py` | 795 | 保留新模型的 ACL/命令用例；旧 AppContainer profile/盘符/未授权不可读用例删除 | 约 198 |
| `dev/checks/platform/windows/HostCommandContract.java` | 580 | 增加 Git、工作区外读写、只读、联网；7 万文件登记与命令启动分开计时 | 约 773 |

净删除来自两处：Windows Python 启动器整层，以及两个宿主里只为文字信号存在的读取/超时/回执分支。

## 迁移顺序

**先 Windows（第 2 步），再 Linux（第 3 步）。** 这次事故在 Windows，新检查也先在 Windows 上红；第 2 步把 Windows 换成“退出码 + 作业对象”，检查转绿。第 3 步把 Linux 监督器改成同一份请求并去掉文字回执，继续保持绿。两边共用本文这一份约定，各自只实现“怎么起沙箱”。

## 现有文档要改的边

| 文档 | 要改的边 | 改什么 |
| --- | --- | --- |
| `windows-workspace-sandbox.md` | WW04、WW05、WW12、WW13、WW14 | 现在靠 `EXIT …`、`NOT_STARTED …`、`READY` 和 `treeExited=true` 取证；改为“助手退出码 + 作业对象无活动进程”。WW12/WW13/WW14 的“启动器写出的 NOT_STARTED 原文”改为结构化的“未启动”错误。实现约定里“ACL 在 Python 里、C# 不碰 ACL”要反过来。 |
| `ticket-workspace.md` | TW08、TW09、TW11 | TW08/TW09 的失败证据改为命令退出码；TW11“运行中撤权”改为宿主按 PID 结束助手、作业对象/cgroup 收树，不再等 `EXIT` 回执。补充卡片回调走一次性通道。 |
| `harness-loop-contract.md` | N/T 工具往返、HC06、HC07 | “只在模型下一轮收到真实回执”不变；Shell 的“停止”不再以发出取消信号记为已停止，而是以助手退出、作业对象无存活进程为准；“执行状态未知”对应本文 CX12/CX15。 |
| `agent-company/superagent-tools.md` | SB01–SB07 | Shell 退出状态机里的 marker/READY/EXIT 支路改为本文 CX06/CX11/CX12；SB05/SB06/SB07 合并到 CX05/CX12。 |

## 验收检查

`dev/checks/platform/windows/HostCommandContract.java` 从**宿主的真实代码路径**（`WorkspaceBash.executeWithOutcome`，与工单用的是同一个对象）驱动真实沙箱，不直接读启动器输出判断成败。同一组用例：

1. 成功并取到输出；
2. 非零退出码原样返回；
3. 超时；
4. 取消后进程树已退出（不再出现“取消后本来会写的文件”，也没有残留进程）；
5. 工作区里 `git status`、`git log`、`git diff` 与一次提交成功；
6. 读工作区外的文件成功，写工作区外被拒；
7. 只读工作区读成功、写被拒，`/work` 仍可写；
8. 回环 HTTP 可用；
9. 卡片 CLI 到达宿主分派器；
10. 文件夹消失时在命令前结构化拒绝；
11. 在七万文件、带重解析点链接的目录里，登记（对账）单独计时；首条命令和复用命令都小于 2 秒。

怎么进门禁：

- **Windows**：`dev/checks/platform/windows/checks.json` 新增 `WORKSPACEHOST01`（Interactive），由 `dev/release/windows_checks.py` 的 `windows-checks` 阶段编译并执行；失败就是门禁失败，不会静默跳过。
- **Linux**：`:platform:windows:verifyHostCommandContract`（`verification` 组）在 `:verifyRelease` 里运行同一份 Java 源码；缺 `systemd-run`/`bwrap` 时任务被跳过并出现在 `notRun` 汇总，同时程序本身在平台不满足时以 `NOT-RUN` 退出码 3 明确报告。
- 同一份源码由 `verifyWindowsCheckSources` 在任意宿主上编译，接口一变就编译失败。

在今天的代码上（Windows，两万文件用例里先用两千文件复现），检查是红的，第一处偏差就是本文开头的事故：

```
FAIL success: ToolProblem: 未收到受限 Bash 的完整进程退出凭据 (the sandbox sent READY\r\n)
FAIL nonzero: ToolProblem: 未收到受限 Bash 的完整进程退出凭据 (the sandbox sent READY\r\n)
FAIL timeout: ToolProblem: 未收到受限 Bash 的完整进程退出凭据 (the sandbox sent READY\r\n)
FAIL cancel: expected cancellation, got ToolProblem: 未收到受限 Bash 的完整进程退出凭据 / outcome null
FAIL checkout: ToolProblem: 未收到受限 Bash 的完整进程退出凭据 (the sandbox sent READY\r\n)
```

实现后的 Windows 实测（7 万文件）全部通过：登记 7239 ms，首条命令 238 ms，复用命令 217 ms；原始输出见 [Windows 原地工作区](windows-workspace-sandbox.md#验证记录2026-12-12本机-windows)。Linux 侧本任务不改，`git`、`readOutside`、`writeOutside`、`readonly`、`network` 在 Linux 上显式打印 `NOT-RUN`，其余旧用例保持。

## 拿不准的地方

- 授权交给 C# 助手还是由 Kotlin 直接驱动，本文倾向 C#（只有它在改 ACL，且它已经持有身份和作业对象）；若 Kotlin 驱动，manifest 的归属要再定，保证“每个事实只有一个主人”。
- 助手“准备失败”的保留退出码和结构化 stderr 记录，具体码值要在第 2 步和第 3 步统一，避免和命令自己的退出码混淆。
- 卡片回调选 (b) 后，Windows 命名管道的 DACL 是否要在每次命令都重写、还是随身份复用，需要在第 2 步用真实大目录和多次命令验证。
- 输出上限的默认值现在是各执行层各写一份；合并时应只留宿主一份，具体字节数待集成者定。
