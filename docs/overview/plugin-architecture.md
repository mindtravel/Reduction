# 插件与组装层

用户在桌面发出一个请求，交付由一组正交插件完成：harness 执行任务，model 调用模型，tool 提供能力，standard 提供对话和卡片。哪一端在运行由组装层决定；插件本身不知道当前是桌面、手机还是测试。

## 第一原则

1. 插件只依赖契约，不依赖其他插件，也不依赖端。
2. 只有 PluginHost 实例化插件；宿主和插件都不直接 `new` 插件类。
3. 端（desktop、android、windows、wsl）只出现在 `platform/` 和 `app/`。
4. 组装层只连线，不含业务逻辑。
5. 每个插件有唯一的 kind 和 id，能力由插件自报。

## 层次

```mermaid
flowchart TB
  App["app/{desktop-host, desktop-superagent-host, assembly}"] ==> Host["PluginHost"]
  App ==> Platform["platform/&lt;os&gt;"]
  Android["platform/android 第二装配根"] ==> Host
  Host ==> Plugins["plugin/&lt;kind&gt;/&lt;id&gt;"]
  Plugins ==> Runtime["runtime/* 契约与引擎"]
  Platform ==> Runtime
  Plugins -.-> Data["data / logging"]
```

## 插件轴

| kind | 契约 | 职责 | 现有模块 |
| :-- | :-- | :-- | :-- |
| harness | `HarnessPlugin` | 执行任务 | superagent、opencode |
| model | `ModelPlugin` | 调用模型 | deepseek、chatgpt、chatgpt-dot |
| tool | `ToolPlugin` | 模型可调用的能力 | search、workspace、github、calculator、article、email、wechat、zhihu |
| device | `DevicePlugin` | 端上的 I/O 能力 | desktop-capture、mika |
| skill | `SkillPlugin` | 提示词与技能数据 | skill |
| skin | `SkinPlugin` | 外观数据 | 各套皮肤 |
| standard | `StandardPlugin` | 标准组件 | chat、cards、settings、tasks、voice |

## harness 端口

harness 声明自己需要的端口，组装层用其他插件和 platform 的实现满足它们。SuperAgent 只保留 `core` 与 `runtime`。

| 端口 | 含义 | 桌面实现来自 |
| :-- | :-- | :-- |
| `ConversationPort` | 把结果交回原对话并取得回执 | standard:chat |
| `WorkspacePort` | 工作区目录、授权、挂载 | platform + runtime:workspace |
| `ShellPort` | 命令执行、后台作业、子进程监督 | platform |
| `ModelPort` | 按角色取模型会话 | PluginHost 中的 model 插件 |
| `ToolCatalogPort` | worker 可用工具 | PluginHost 中的 tool 插件 |

通用适配沉入 `superagent:runtime` 的端口实现，端绑定上移到 `app/desktop-host`。

## 助手与 harness 的交流

`send_request`、`read_result`、`WorkspaceResultRef` 与交付回执是 standard:chat 和任意 harness 之间的协议，契约放在 `runtime/api/workflow`。结果路由放组装层，harness 不直接依赖对话插件。

## PluginHost

- 位于 `runtime:loading`，是唯一的服务发现入口。
- `PluginHost.create(kind, id, context)`；`PluginContext` 只携带契约实例。
- 插件自报元数据：id、kind、能力、工具名、默认启用、互斥组；前端目录由 PluginHost 生成。
- 权限策略只认能力名，不硬编码工具 id。
- 已配置但未安装的插件显示为不可用，不伪造成已启用。

## 端与装配

- `platform/{desktop-common,windows,wsl}` 实现 `runtime:platform`。
- `app/` 共 3 个模块：`desktop-host` 是桌面组装层，按 OS 选择 platform；`desktop-superagent-host` 是 SuperAgent 桌面宿主；`assembly` 是公共装配。
- Android 目前在 `platform/android` 中静态装配插件，后续拆成 `app/android` 组装层与 `platform/android` 端实现。因此它是临时的第二装配根，不是普通端实现。
- 门禁为这个第二装配根显式豁免并固定允许清单：`standard:{cards:privacy,cards:format,chat,cards,tasks,voice,settings}`、`skill` 与 `model:{deepseek,chatgpt,chatgpt-dot}`。新增插件必须先更新清单、本页和门禁；测试只允许额外的 `harness:superagent:runtime`。
- 标准组件目前仍保留拆分前的跨插件边：`standard:chat → standard:cards`，以及 `standard:{cards,chat,settings,cards:tools} → skill`。这些边由门禁列为已知例外；90 号任务拆分期间新增同类边会直接失败，拆完后收紧为普通插件边界。

`logging` 是基础设施层，`runtime/*` 可以使用它；`logging:audit` 也可以使用 `data` 的数据契约。它仍不得反向依赖插件、端或 app。

## 最小组装

交付基准使用最小组装：`runtime/*`、`data`、`logging`、`harness:superagent:{core,runtime}`、`model:deepseek`、`tool:{search,workspace}`、`skill`、`standard:{chat,cards,settings}`。classpath 允许列表作为门禁，出现额外模块即失败。

## 命名与迁移

模型角色统一为 `assistant / orchestrator / worker`。桌面数据库在打开时做一次性迁移，把旧键和旧角色记录改写成新名并写入 schema 标记；迁移代码是唯一认识旧名的地方。运行时只读写新名，手机同步桌面迁移后的数据，不再保留旧名兼容读取。

旧交付回执和旧结果前缀不保留，迁移时可以直接丢弃；卡片和卡片库是必须保留的交付物，不受影响。
