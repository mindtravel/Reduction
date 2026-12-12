# 工具组与唯一的授权判断

你装了一个搜索插件，执行者马上就能搜索；主会话是只读的，所以它拿不到写卡片那一组，但拿得到读工作区那一组。插件说清楚自己提供哪些工具、各自读还是写，宿主把它们收成“组”；工单接受时只带组名，不再抄一份工具名单。真正放行前只问一个函数：“这份工单授权、这个工作区授权，对这个工具放不放行？”

这一页先讲人看到的操作，再讲组怎么起、判定怎么走、旧数据怎么读。代码只落在 `runtime/**`；插件、桌面宿主和 Android 的迁移在后续任务里按这里的接口接入。

## 从注册到放行

```mermaid
flowchart TB
  P["插件交出工具<br/>provider + risk + 名字"] ==> G["宿主按 provider+读/写<br/>收成工具组"]
  T["工单接受<br/>只记组名"] ==> D{"唯一判断函数"}
  G ==> D
  W["工作区授权<br/>denyTools 等"] ==> D
  D ==>|组已授予且工作区允许| Y["放行"]
  D ==>|工作区禁用| N["拒绝：工作区禁用压过组"]
  D ==>|组未授予或未知| N2["拒绝：组未授予"]
  classDef main fill:#174c4c,color:#fff,stroke:#123f3f,stroke-width:3px;
  class G,T,D main;
```

列表里能看到的工具和真正能调用的工具是同一个判断：`WorkspaceToolCatalog.enabled` 先问 `requireEnabled`，执行前再问一次。组只是把“插件提供什么”和“工单被授予什么”接起来，不另存第三份名单。

## 授权判定

```mermaid
stateDiagram-v2
    direction LR
    state "未注册" as Unregistered
    state "工具已注册、组已声明" as Registered
    state "工单已带组" as Granted
    state "旧格式授权" as Legacy
    state "放行" as Allowed
    state "拒绝" as Denied
    [*] --> Unregistered
    Unregistered --> Registered: TG01 插件注册只读组
    Registered --> Granted: TG02 工单接受时得到组
    Granted --> Allowed: TG03 组已授予且工作区允许
    Granted --> Denied: TG04 工作区禁用压过组
    Granted --> Denied: TG06 授权含未知组
    Unregistered --> Legacy: TG05 读到旧格式授权
    Legacy --> Allowed: TG07 旧格式按能力放行
    Legacy --> Denied: TG08 旧格式仍受工作区禁用
    Allowed --> [*]
    Denied --> [*]
```

| 边 | 能区分结果的证据 |
| --- | --- |
| TG01 | `ToolGroup.of(...)` 的成员等于插件交出的工具名；`card.read` 与 `card.mutate` 是两个 id，harness 组带角色、MCP 组带服务器；`workspace.read` 的成员是 `read` 和 `workspace_summary`，`shell` 不在其中。 |
| TG02 | `TicketGrant.toJson()` 带 `groups`，重新 `fromJson` 后 `groups` 逐项相同；工单不再写工具名单。 |
| TG03 | `ToolAuthorization.decide(...)` 返回 `Allowed`，因为工单组匹配且工作区没有禁用。 |
| TG04 | 同一个已授予组，只要 `WorkspaceGrant.denyTools` 含该工具，`decide` 就返回 `Denied(WORKSPACE_DENIED)`；工作区禁用压过组。 |
| TG05 | 只有 `capabilities`（含 `LEGACY_ALL`）的旧 JSON 仍能 `fromJson`，读出的 `groups` 为空，旧放行结果不变。 |
| TG06 | `knownGroups` 不含工具声明的组 id 时返回 `Denied(UNKNOWN_GROUP)`，即使工单恰好写了这个名字。 |
| TG07 | 迁移旧工单的 `LEGACY_ALL` 加工作区允许时返回 `Allowed`，旧工单既不加权也不失权。 |
| TG08 | `LEGACY_ALL` 仍先看工作区：`denyTools` 命中时返回 `Denied(WORKSPACE_DENIED)`。 |

卡片效果（读、交付、导出、编辑和卡名范围）暂不并入这一个函数，仍由 `TicketGrant.permitsCard` 判断；等卡片迁移到 `card.read` / `card.mutate` 时再并入，并在迁移报告里补边。

## 组的标识怎么起

- **普通提供方：`<provider>.read` 或 `<provider>.mutate`。** 读风险进 `read`，写和不逆风险进 `mutate`。例如 `card.read`、`card.mutate`、`workspace.read`、`plugin.mutate`。
- **同一提供方读写必须拆两组。** 主会话只带 `harness.main.read`、`card.read`、`workspace.read` 这三个只读组，因此拿不到 `card.mutate` 和 `workspace.mutate`。`search_cards`/`read_card` 在 `card.read`，`card`/`card_files`/`organize_cards` 在 `card.mutate`；`read`/`workspace_summary` 在 `workspace.read`，`shell` 在 `workspace.mutate`。
- **harness 组随角色自带：`harness.<角色>.read|mutate`。** 主会话和执行者各按自己的角色声明得到组，不另抄一份编排工具名单。执行者的组还包含引擎旁路加入的 `skill`（读取当前会话已注册的技能）；主会话没有它，工作区 `denyTools` 含 `skill` 时执行者既看不到也调不了。
- **MCP 一台服务器一组：`mcp.<服务器>.read|mutate`。** 服务器名进入 id，两个服务器不会因为都叫 `mcp` 而混成一组。
- **成员由注册方给出。** `ToolGroup.of(tools)` 直接取 `ChatTool.metadata` 的提供方和风险，成员就是这些工具自己的名字；组里不允许再出现第二份手写成员表。`ToolGroupCatalog` 一个组 id 只保留一份成员，重复注册不同成员会被拒绝。
- **未知组一律拒绝。** 判定函数要求传入已注册的组 id 集合；工单或工具声明了一个没注册的组，不会因为“名字像是自己的”而放行。

## 主会话读工作区

主会话和执行者共用 `WorkspaceReadTool` 与 `WorkspaceSummaryTool`，也共用 `workspace.read` 组。区别只在范围：执行者按工单写着的工作区读写，主会话对**全部授权文件夹只读**。它没有 `shell`、`card`、`todo`，也没有 `workspace.mutate`；写和跑命令仍然只能派工。

读工作区时按**工作区名**访问，不出现磁盘绝对路径。根引用仍是现有的 `workspace/source`：

- 根引用 `workspace/source` 列出工作区名（每页 40 个，`nextOffset` 续读），每一项是目录，引用形如 `workspace/source/path/<工作区名>`。
- 目录和文件沿用同一套引用形状：`workspace/source/path/<工作区名>/<相对路径>`；续读用返回的 `workspace/source/version/<摘要>/<工作区名>/…`。
- 工作区名不存在或不在授权里时返回“工作区不存在或未授权”，不会退回去读别的目录。
- 应用私有目录和密钥类文件名沿用 `WorkspaceSourcePages` 的排除：`.git`、`.ssh`、`.env`（样例除外）、`*.key`、`*.pem`、`*.sqlite3` 等既不出现在列表里，也不能按引用读到。
- 授权里含盘根（`C:\`、`D:\` 这类）时，列目录只列一层、按页返回，不递归扫描；多个授权文件夹在根引用里按名字并列，互不遮挡。

这条边没有新增状态：主会话的启动、派工和旁支状态不变，变的只是 `READ_ONLY_GROUPS` 里多了一个已注册的 `workspace.read`。

## 旧格式与降级

`TicketGrant` 增加 `groups`，旧的 `capabilities` 字段保留并继续读：

- 只有 `capabilities` 的旧行照常打开；`LEGACY_ALL`（`*`）仍表示“沿用旧工作区门”，放行结果与升级前一致。
- 新格式在 `groups` 非空时写出 `groups`；旧的 `capabilities` 不会被改写。
- **旧版本读不了带 `groups` 的新行。** `fromJson` 对未知顶层键严格拒绝，`TicketGrantStore.readEntriesStrict` 会因此抛出，不会误读成空授权。本次按任务要求不写降级迁移代码；要回退版本，先备份，再按旧格式重建工单授权。
- 旧行没有 `groups`，所以迁移后的旧工单重新写回时仍可能保持旧形状；新接受的工单写出组。

## 测试

`runtime/tool/test/registry/ToolAuthorizationTest.kt` 用实际的 `ToolGroup`、`TicketGrant` 和判定函数产生 TG01–TG08 的记录，写到 `runtime/tool/build/tool-groups-trace.json`，再由 [`dev/checks/runtime/tool/tool-groups.mjs`](../../dev/checks/runtime/tool/tool-groups.mjs) 从本页“授权判定”一节读取状态图，交给[通用状态机套件](../../dev/checks/support/model/README.md) 的 `verifyCoverage` 核对每条可达边，并故意改错一个观测值确认比较器会拒绝。

`runtime/loading/test/tool/ToolGroupTest.kt` 核对组 id、读写拆分、harness 角色、MCP 服务器和成员只来自注册；`runtime/permissions/test/TicketGrantTest.kt` 核对旧格式、未知键和组序列化。`app/desktop-superagent-host/test/BetaDispatchIntegrationTest.kt` 从真实的 beta 主会话请求核对：`read`/`workspace_summary` 出现在工具清单里，能按工作区名读到文件，写组仍以 `GROUP_NOT_GRANTED` 拒绝，未授权文件夹和私有文件读不到，盘根列目录分页返回。

## 后续迁移

三个后续任务按这个接口接入，不改线上工具名和协议：

1. 各插件在现有注册点用 `ToolGroup.of(tools, scope)` 交出组；`WorkspaceToolCatalog` 记录组并让 `requireEnabled`/`enabled` 调用唯一判定函数。
2. 8 处旧判断点改成调用 `ToolAuthorization.decide`；工单接受时写 `groups`，旧 `denyTools` 先保留为工具级拒绝。
3. 所有角色都只带组后，`tools.json` 的工具名名单和 `MAIN_SESSION_CAPABILITIES` 才可删除；在那之前两者仍供旧路径读取。
