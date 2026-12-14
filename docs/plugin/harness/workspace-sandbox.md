# 一个沙箱接口：宿主给策略，沙箱管身份、权限和进程

你在对话里说一句话，执行者要跑命令。宿主先回答两件事：在哪个文件夹里跑、这次允许写哪里；剩下的都交给沙箱：它自己确定身份、自己改权限、自己起进程、自己收进程树。Shell、Git 校验、目录检查、以后的 MCP 命令都走同一个 `run`；授权变化和启动对账都走同一个 `reconcile`。

这篇文档先定形状，再让两个平台各自实现。形状在 `runtime/workspace/src/WorkspaceSandbox.kt`：

```kotlin
interface WorkspaceSandbox {
    fun reconcile(authorized: List<AuthorizedRoot>, protectedRoots: List<File>)
    fun run(policy: SandboxPolicy, argv: List<String>, signal: CancelSignal,
            channel: SandboxCardChannel? = null, stillAuthorized: () -> Unit = {}): SandboxResult
}
```

`SandboxPolicy` 只描述“这次允许写哪里”：真实 `cwd`、`writableRoots`、`readOnlyRoots`、沙箱里看到的名字（`mounts`）、`scratch`、`environment`、`timeoutMillis`。宿主不推导 SID、不读写授权清单、不知道 staging 在哪。

`reconcile` 比原始方案多了 `protectedRoots`：应用自己的数据、配置和安装目录必须由宿主交进来，沙箱才知道该在哪个子目录上阻断继承。

```mermaid
flowchart LR
  U["你发一句话"] ==> H["宿主：cwd + 可写根 + 环境 + 时限"]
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
  Running --> Stopping: SA07 超时 / 取消 / 撤权
  Stopping --> Finished: SA08 进程树确认退出
  Running --> Refused: SA09 准备失败（文件夹消失等）
  Finished --> Running: SA10 下一条命令，复用同一 SID
  Refused --> Ready: SA11 下一次请求
  Finished --> Ready: SA12 交付结果
```

| 边 | 事件 | 成功/失败去向 | 能区分结果的实际证据 |
| --- | --- | --- | --- |
| SA01 | 启动或设置变化 | 去对账 | 宿主只交授权根、受保护根；沙箱进程被启动 |
| SA02 | 每个可写根被真实写入验证 | 去已登记，可以跑命令 | 对每个新登记或变更的根，受限令牌真实创建、写入、删除一个临时文件成功；清单记下结果 |
| SA03 | 某个可写根写入失败 | 去登记失败，命令不启动 | `sandbox_write_denied`，带路径、SID 和相关 ACL 条目 |
| SA04 | 修复后重新对账 | 去对账 | 失败原因消失后，同一条根重新通过 SA02 |
| SA05 | 收到命令 | 去运行中 | 命令进程与真实 `cwd`；写入直接落在硬盘同一路径 |
| SA06 | 命令自行结束 | 去已结束 | 沙箱进程退出码等于命令退出码；stdout/stderr 与命令实际输出一致 |
| SA07 | 超时 / 取消 / 撤权 | 去停止 | 宿主按记录的 PID 结束；作业对象 / cgroup 收掉整棵树 |
| SA08 | 进程树确认退出 | 去已结束 | 沙箱进程已退出；没有残留进程；超时/取消后本来会写的文件不存在 |
| SA09 | 准备失败 | 去未启动，交回拒绝 | 保留退出码 125 + stderr 一行 JSON `{"stage":"prepare",…}`；没有命令进程和副作用 |
| SA10 | 下一条命令 | 去运行中，复用同一 SID | 第二次命令不重新加 ACL；启动时间不随文件数增长 |
| SA11 | 下一次请求 | 回已登记 | 不再遍历整个目录 |
| SA12 | 交付结果 | 回已登记 | 模型下一轮收到实测退出码、输出、`timedOut`、`truncated` |

## 不变量（各有检查）

1. **同一路径永远同一 SID。** 登记与令牌只调一个函数 `SidFor(规范路径)`。检查：`HostCommandContract` 在整个流程里收集出现过的 SID，只有 `f(路径)`。
2. **ACL 只由沙箱改。** 只有 `reconcile` 和 `run` 两个入口；宿主不写 ACL。检查：宿主侧没有任何 ACL 调用，沙箱的权限改动只发生在这两个入口。
3. **可写＝令牌带该 SID 且目标从父目录继承到同一 SID。** 可写根永远保持可继承，不因含受保护子目录而降级。检查：可写根下 `echo > new.txt`、`touch`、`mkdir -p a/b && echo > a/b/c` 成功。
4. **只读根永远没有可写 SID。** 检查：只读根读成功、写被拒；根下不出现该路径的写条目。
5. **受保护子目录只屏蔽该 SID，不影响根下其他新文件继承。** 只对应用自己的目录断继承并移除该 SID；不动用户文件夹原有的权限结构。检查：含受保护应用目录的根下新建仍成功，受保护目录内写被拒，目录原有非沙箱 ACL 条目逐条不变。
6. **每个可写根在登记时被真实写入验证过。** 检查：预先制造失败（deny 或去掉继承）时 `reconcile` 返回 `sandbox_write_denied` 且带证据，命令不启动。
7. **登记失败的事实只有沙箱一份。** 某个可写根自检失败时，`WorkspaceSandbox` 实例记住该根与原因；之后任何把该根列为可写的 `run` 在启动进程前返回 `sandbox_write_denied`，其他登记成功的根不受影响；下一次对账成功即清空。检查：`deniedRoot` 用例没有进程、没有副作用、错误带路径，健康根仍能运行。
8. **可写根内用户登记为只读的根不能被写穿。** 对只读子根上从可写父根继承来的能力 SID 加显式写拒绝，其他条目不动；取消只读登记时删掉这条拒绝，继承恢复。检查：`nestedReadOnly` 在 Windows 上写被拒、读成功、非沙箱条目逐条不变、撤销后恢复；Linux 用只读挂载达到同一结果。
9. **Git 没有特殊身份。** `git init/config/status/log/commit` 与 Shell 是同一条 `run`。检查：不再有 `--sid`/`grant`/`run-spec` 入口，Git 流程里出现的 SID 也只有 `f(路径)`。
10. **第一条命令与后续一样快。** 每条命令（含首条）启动 < 2 秒；命令前不做准备性读写。检查：七万文件、带链接的目录里，登记单独计时，首条与复用命令都 < 2 秒。

## 两个平台在“读”上的差异

目标模型是“所有地方可以读，然后一部分可以写”，Windows 已经这样：命令以当前用户的受限令牌启动，读和联网就是用户自己的权限，写要过可写根的能力 SID。

Linux 继续使用 bwrap 的只读挂载。命令能看到宿主交进来的挂载名（`/workspace`、`/work`、`/input`、`/workspace-also/<名>`），网络跟随执行这条命令的系统。能联网不改变哪个文件夹能写。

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

在 WSL 用 `npm run test:workspace-network --prefix dev/checks` 单独运行 NW01–04。下文旧版跨平台合同中的 network 跳过记录仅代表该套件。NW01 还检查本机已安装的命令在工单内可启动。Linux 将用户安装的程序目录和包目录只读交给工单，不引入整个用户目录。真实命令能执行版本查询，未安装的命令不虚报可用。

因此 `SandboxPolicy.readOnlyRoots` 在 Windows 上只用于记录与诊断（读本来不受限），在 Linux 上决定只读挂载。`mounts` 只在读受限的平台使用；Windows 用 `writableRoots` 决定令牌里的 SID。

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
| `WindowsWorkspaceSandbox` | 对账时加/删 ACL、真实写入自检；命令时按 `writableRoots` 组受限令牌、起进程、收作业树；卡片回调走回环 HTTP + 一次性口令 |
| `LinuxWorkspaceSandbox` | 对账不做 ACL（bwrap 按挂载读写）；命令时把 `mounts` 交给 Python 监督器，成败只看退出码；卡片回调走一次性 Unix 套接字 |
| `WorkspaceProcessRunner` / `WorkspaceBash` / `DesktopSuperAgent` | 只构造策略、调用接口、读结果；不再出现 `if (windows)` |
| `WorkspaceAccess` / `DesktopCommandAccess` | 只产出授权根列表和受保护根列表 |

## 验证记录（2026-12-13，Linux/WSL 本机）

`:platform:windows:verifyHostCommandContract` 用同一份 Java 源码驱动真实 WSL 沙箱：

```
PASS success
PASS nonzero
PASS timeout
PASS cancel
PASS git
NOT-RUN readOutside: this platform does not model this case
NOT-RUN writeOutside: this platform does not model this case
NOT-RUN readonly: this platform does not model this case
NOT-RUN network: this platform does not model this case
PASS checkout
     checkout: 70000 files, registration 0 ms, first command 112 ms, reused 124 ms
PASS card
PASS prepare
PASS newEntries
NOT-RUN protected: this platform does not model this case
NOT-RUN capability: this platform does not model this case
PASS ticket
NOT-RUN selfCheck: this platform does not model this case
NOT-RUN deniedRoot: this platform does not model this case
PASS nestedReadOnly
PASS all 11 host command cases on linux
```

`nestedReadOnly` 在 Linux 上用只读挂载实现同一形状：可写父根下新建成功，子根只读挂载内写被拒、读成功，父根对子根的路径也被挡住（嵌套根同时是一个挂载时，排除项必须相对外层挂载表达）。`:dev:checks:integration:desktop-superagent:test` 94 条通过、1 条跳过；`ticket-workspace.py` 8 条通过。Windows 的 19 条见 [Windows 原地工作区](windows-workspace-sandbox.md)。
