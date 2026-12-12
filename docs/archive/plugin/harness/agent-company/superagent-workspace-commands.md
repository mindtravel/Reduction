# SuperAgent 工作区准备与 Git 校验

新工单第一次启动前，执行器按已保存配置准备执行目录，再检查该目录的 Git 凭据设置。准备脚本失败时保留真实错误，不把留下的目录冒充准备成功。`SuperAgentWorkspaceCommands` 是工具与原生能力适配；Ticket 和 Assignment 的结果仍由上游执行器决定。

原生进程监督已经归入工具模块 `plugin/tool/workspace` 的 `WorkspaceProcessRunner`，该模块只依赖运行时 API，不依赖 SuperAgent。它负责隔离进程、输出、取消和进程树退出确认；原 `SuperAgentWorkspaceCommands` 只保留上游准备命令与 Git 校验规则，以及宿主授权调用。操作系统通过 `ToolProcessPlatform` 提供；执行结果仍交给现有诊断回调，不建立新的日志或会话采集存储。

跨模块回归位于 [SuperAgentWorkspaceCommandsTest](../../../../../dev/checks/integration/desktop-superagent/test/integration/SuperAgentWorkspaceCommandsTest.kt)，观察同一条实际授权、进程执行和退出链。

## 授权与隔离

Runtime 必须提供 `authorize(request)`。准备请求包含配置中的完整命令、cwd 和环境；宿主核验当前工作区绑定、准备命令保存值和允许目录，再返回明确的挂载范围及 `checkCurrent`。校验请求只能读取获准执行目录。没有默认放行。运行期间继续检查授权，撤销时结束拥有的进程树。

Linux 宿主在普通用户的 systemd scope 内通过 Bubblewrap 启动准备命令。监督器清空继承环境，断开网络，隔离 PID namespace，限制 32 个任务和 384 MiB 内存，并按宿主授权映射只读、可写和遮蔽路径。

Windows 宿主从当前版本包启动原生监督器。每次调用创建专用 AppContainer 身份和临时盘符。自定义准备脚本按授权复制工作目录、排除受保护子目录，并分别设置只读副本、可写副本和工具的 ACL。固定 Git 校验按需捕获 HEAD、gitdir、commondir、普通配置、工作树配置和获准的相对 include 文件，复核读过的元数据后按权限初始化仓库。普通项目正文无需枚举或复制。Job Object 在子进程创建时绑定，限制 32 个进程和 384 MiB 内存。收到取消、超时或根进程退出后，监督器终止 Job 并核实活动进程数为零。取消的命令丢弃工作副本。正常退出后，宿主根据文件摘要将变化写回获准目录。含链接的树、覆盖受保护路径的配置和写回冲突会报告失败。

Windows 原生 Git 校验依次执行仓库初始化、顶层目录检查和带作用域的配置查询。准备命令使用随包固定版本的 BusyBox。Windows 11 26100 实测中，受限 Shell 发起第二次 CreateProcessW 时返回 ERROR_ACCESS_DENIED（5）。需要 Shell 派生子进程的脚本仍会失败，工作区可读到原始诊断。配置了禁止命令列表时，Windows 暂停执行自定义 Shell 命令。Git 校验由宿主按固定参数分别启动受限进程。[Windows 进程回归](../../../../../dev/checks/platform/windows/native-workspace-command.py) · [Windows 宿主入口回归](../../../../../dev/checks/integration/desktop-superagent/test/integration/WindowsWorkspaceCommandTest.kt)

它与模型 `shell` 工具共享隔离原则，但不复用其固定 /work 与 /workspace 参数：准备脚本的 cwd 是新目录的父目录，且可能需要对已批准的源仓库 .git 执行 worktree 操作。宿主须单独批准这些精确挂载；管理界面保存准备脚本不等于允许脚本访问整台机器。运行环境只来自显式环境及基础 PATH/LANG/HOME。固定上游 [infra/environment.ts](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/infra/environment.ts) 明确记录 DSH 按变量名排除 `KEY|PASSWORD|SECRET|TOKEN`；适配器复现该规则，名称匹配不区分大小写，其余显式值原样传入。Linux 宿主缺少 systemd/Bubblewrap、运行身份为 root，或当前平台无法建立授权隔离时，命令直接报告失败。

## 状态与证据

```mermaid
stateDiagram-v2
  state "等待授权" as Requested
  state "进程已启动" as Running
  state "执行成功" as Succeeded
  state "拒绝或失败" as Failed
  state "进程树已停止" as Cancelled
  [*] --> Requested
  Requested --> Running: WC01 授权后启动
  Requested --> Failed: WC02 授权拒绝
  Running --> Succeeded: WC03 完整成功
  Running --> Failed: WC04 命令或校验失败
  Running --> Cancelled: WC05 取消并确认退出
  Succeeded --> [*]
  Failed --> [*]
  Cancelled --> [*]
```

WC01 的证据是实际监督进程与其子进程 ID；WC03/WC04 保留退出码、分别有界的 stdout/stderr、截断标识和退出确认。stdout 最多 1 MiB，stderr 最多 64 KiB，超过上限继续排空管道，防止进程阻塞。准备脚本可以成功但输出被截断；Git 校验输出截断必须失败，不能漏掉后面的危险配置。

WC05 通过控制管道关闭请求停止，监督器先向命令进程树发送 TERM，沿用上游 `runAsWorker` 的 2 秒宽限并继续排空输出；宽限后强制结束余下进程，回收自己拥有的进程树后才报告完成。宿主断开同样结束该 namespace。取消 Future 本身不代表进程已退出，调用方使用 CancelSignal 并等待 CompletionStage。

准备超时也须先确认进程树退出；即使命令本身先返回成功，仍须回收它启动的后台进程。测试分别让后台进程保留输出管道、重定向输出并脱离会话，使用真实 PID 存活检查及禁止迟到写入的文件断言。`workspaceCommandsEvidence` 系统属性指定测试回执目录，回执保存实际命令退出、异常、进程 ID、完成后的存活检查和文件观察；文档校验从这些观察推导状态，再核对 WC01—WC05，篡改终态必须被拒绝。

## Git 行为

原样执行 `git config -z --show-scope --get-regexp '^(credential\..*|http\..*extraheader)$'`。退出 1 表示没有匹配配置；其它非零退出必须失败。输出按 NUL 成对解析 scope 与 key/value，local 或 worktree 来源的 credential.* 与 http.*extraheader 一律拒绝。global/system/command 来源沿用上游规则，不把它们误当本仓库配置。错误中只列配置键，不包含凭据值。

真实测试在隔离临时 Git 仓库执行本地与 worktree 配置负例、无匹配退出 1、语法错误退出、准备写文件与失败、输出截断、环境过滤、挂载只读/越界拒绝和取消后的实际进程退出。Windows 验收另外使用 Windows JDK 与真实 DesktopCompanyPlatform，经 WSL 检查带空格与中文的 cwd、挂载和遮蔽路径、包含引号与换行的环境值、Git 校验、只读拒绝及取消，并从 Linux /proc 回读确认所有记录的进程已退出。测试不读取用户 Git 配置或生产工作区。
