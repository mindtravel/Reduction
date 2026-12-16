# 数据目录与任务工作根

你在 Reduction 里让任务改文件、跑命令时，任务自己写出的东西现在放在数据目录旁边的独立文件夹里，不再藏在应用的数据目录内部。打开数据目录只会看到库、会话、设置、诊断和其它软件记录；任务的工作目录、命令暂存和产物草稿在平级的 `<数据目录名>-work` 里。这样任务在目录里运行 `git`、`node`、`python` 时，向上查看父目录都能正常完成，不需要为了自己的目录在隐藏目录里额外开口。

```mermaid
flowchart LR
  Home["用户主目录"] --> Share[".local/share"]
  Share --> Data["reduction<br/>隐藏的数据目录"]
  Share --> Work["reduction-work<br/>任务工作根"]
  Data --> Private["库 / 会话 / 状态 / 配置 / 诊断<br/>卡片历史与宿主侧记"]
  Work --> Tasks["work/&lt;任务目录&gt;"]
  Work --> Drafts["work-artifacts/&lt;任务产物草稿&gt;"]
  Work --> Staging["command-staging/ · mcp-queries/ · orchestrator-work/"]
  classDef task fill:#174c4c,color:#fff,stroke:#123f3f,stroke-width:3px;
  class Work,Tasks,Drafts,Staging task;
```

## 两个位置

| 位置 | 里面放什么 | 谁能读写 | 为什么 |
| --- | --- | --- | --- |
| 数据目录（`REDUCTION_DATA_DIR`，默认 `~/.local/share/reduction`；Windows 安装默认 `<DataHome>\.local\share\reduction`） | 个人库、卡片缓存、导出、会话库、工作区登记、密钥与设置、诊断日志、卡片历史、任务数据库 `native-runtime/superagent-beta/`、`ticket-workspaces.json`、`ticket-grants.json`、旧版状态 | 只有宿主和用户；任务沙箱读不到也写不了 | 这些都包含应用自己的事实或其它任务的信息，整目录受保护 |
| 任务工作根（数据目录旁边的 `<数据目录名>-work`，例如 `…/share/reduction-work`；Windows 为 `<DataHome>\.local\share\reduction-work`） | `work/<任务目录>`、`work-artifacts/<身份>`、`command-staging/`、`mcp-queries/`、`orchestrator-work/` | 宿主和当前任务；Linux 沙箱只挂载当前任务自己的目录，同级任务被遮住；Windows 按当前任务目录授权写入 | 这是任务自己过程的材料，放在隐藏目录外后，父目录对沙箱都可 stat，`git` 等工具不会在向上找仓库时被拒 |

选址理由：和默认数据目录放在同一个父目录、同一块盘，任务工作根不落在数据目录、配置目录或 `~/.reduction-mcp-accounts` 下面；默认迁移可用同盘改名，不跨盘复制。数据目录位置变化时任务工作根跟着变为同一父目录下的 `<数据目录名>-work`，不需要第二份配置。配置目录继续留在 `~/.config/reduction`（Windows `<DataHome>\.config\reduction`），`tool-state/`、`originals/`、`superagent-beta/workspace` 和数据库仍在数据目录内。

应用自己的隐藏清单仍是 `DesktopBetaWorkspace.protectedRoots`：整个数据目录、整个配置目录和 `~/.reduction-mcp-accounts`。任务工作根不在这个清单里，所以 Windows 不需要 `EnsureHoleAccess` 给任务目录开口；只有用户把授权文件夹放在隐藏目录里时才会用到该开口。`GitCeilings` 保留给这种授权文件夹，任务工作根不依赖它。

## 旧数据迁移

旧版本把未完成任务的工作目录放在 `native-runtime/superagent-beta/work/`，产物记录在 `work-artifacts/`，主会话工作在 `orchestrator-work/`，MCP 查询草稿在 `work/mcp-queries/`；Windows 还留有 `native-runtime/command-staging/`。新版在打开工作区前一次性把它们移到任务工作根下对应位置：未完成任务的工作目录、仍存在的 `work-artifacts/` 及其记录里的 `artifactDir`、`orchestrator-work/`、`mcp-queries/`、`command-staging/`。`ticket-workspaces.json` 和其它宿主侧记保留在隐藏数据目录里，任务编号和记录不变。

移动优先同盘改名；跨盘时先复制到新根下的临时目录，逐文件核对摘要后再改名并把旧目录删除。每一步写回执 `native-runtime/task-work-migration.json`，记录来源、目标、结果和失败原因；中途被结束时，下次启动按回执继续，已经完整复制但尚未删除的旧目录会先核对两棵树完全相同再删重复项。完成的任务工作目录留在旧位置，不搬动也不删除。

某个任务迁移失败（例如新旧两个目录同时存在且内容不同，或旧目录是符号链接）时，旧目录保持原样可读，任务的执行目录仍指向旧位置；任务详情里显示失败说明，回执状态为 `partial`，文件不丢。下次启动继续尝试。

```mermaid
stateDiagram-v2
  direction LR
  state "旧位置存在" as Old
  state "正在移动" as Moving
  state "同盘改名完成" as Renamed
  state "跨盘复制并校验中" as Copying
  state "已复制待删旧目录" as Copied
  state "已在新根" as New
  state "迁移失败（保留旧目录）" as Failed
  [*] --> Old
  Old --> Renamed: MW01 同盘直接改名到新根
  Old --> Copying: MW02 跨盘复制到新根临时目录
  Copying --> Copied: MW03 复制后逐文件摘要核对一致
  Copied --> New: MW04 改名就位并删除已校验的旧目录
  Old --> New: MW05 旧目录不存在且目标存在，或任务尚未创建目录时改写路径
  Old --> Failed: MW06 目标冲突、符号链接或读写失败
  Failed --> Old: MW07 下次启动重试
  Renamed --> New
  New --> New: MW08 再次启动跳过已迁移项
```

| 边 | 观察证据 |
| --- | --- |
| MW01、MW04 | 旧目录消失、新目录里有原文件字节；任务记录里的执行目录指向新位置 |
| MW02、MW03 | 临时目录在任务工作根下；两棵树路径集合、文件大小与字节相同 |
| MW05 | 待启动任务没有旧目录时，执行目录改到新根下，之后在正确位置创建 |
| MW06 | 旧目录仍可读、内容不变；回执含失败项，任务记录带失败说明（`TaskWorkMigrationTest`） |
| MW07、MW08 | 第二次启动不重复移动；中断留下的旧目录与新目录内容相同时只删除旧重复项 |

删除任务目录只通过一个受检入口：目标必须是任务工作根 `work/` 的直接子目录，必须是任务记录里登记的那个目录（目录名由模型决定，不靠名字后缀推断），路径上不能有符号链接，删除过程中不跟随链接。根外路径、别的任务目录和符号链接指向逃逸都会被拒绝（`TaskWorkMigrationTest`）。

降级回旧版本时，旧版本仍按数据目录里的 `native-runtime/superagent-beta/work` 找任务目录，已经迁移到任务工作根的任务在旧版本里会显示为空目录；文件仍在任务工作根里，没有被删除。
