# 插件与组装层设计（草案，待确认）

用户在桌面发出一个请求，交付由一组正交插件完成：harness 执行工单，model 调用模型，tool 提供能力，standard 标准组件提供对话和卡片。哪一端在运行，由组装层决定；插件本身不知道自己运行在桌面、手机还是测试里。

> 状态：已确认方向，按“实施顺序”分步实现。

## 第一原则

1. 插件只依赖契约，不依赖其他插件，也不依赖端。
2. 只有 PluginHost 实例化插件；宿主和插件都不直接 `new` 插件类。
3. 端（desktop、android、windows、wsl、apple）只出现在 `platform/` 和 `app/`。
4. 组装层只连线，不含业务逻辑。
5. 每个插件有唯一的 kind 和 id，能力由插件自报。

## 层次

```mermaid
flowchart TB
  App["app/&lt;host&gt; 组装层"] ==> Host["PluginHost"]
  App ==> Platform["platform/&lt;os&gt;"]
  Host ==> Plugins["plugin/&lt;kind&gt;/&lt;id&gt;"]
  Plugins ==> Runtime["runtime/* 契约与引擎"]
  Platform ==> Runtime
  Plugins -.-> Data["data / logging"]
```

| 层 | 可以依赖 | 不得依赖 |
| :-- | :-- | :-- |
| `runtime/*` | `runtime/*` | 插件、端、app |
| `data`、`logging` | `runtime/api` | 插件、端、app |
| `plugin/<kind>/<id>` | `runtime/*`、`data`、`logging`、同 id 子模块 | 其他插件、`platform/*`、`app/*` |
| `platform/<os>` | `runtime/*` | 插件、app |
| `app/<host>` | 全部 | — |

## 插件轴

| kind | 契约 | 职责 | 现有模块 |
| :-- | :-- | :-- | :-- |
| harness | `HarnessPlugin` | 执行工单 | superagent、opencode |
| model | `ModelPlugin` | 调用模型 | deepseek、chatgpt、chatgpt-dot |
| tool | `ToolPlugin` | 模型可调用的能力 | search、workspace、github、calculator、article、email、wechat、zhihu |
| device | `DevicePlugin` | 端上的 I/O 能力 | desktop-capture、mika |
| skill | `SkillPlugin` | 提示词与技能数据 | skill |
| skin | `SkinPlugin` | 外观数据 | 三套皮肤 |
| standard | `StandardPlugin` | 标准组件：对话、卡片、设置、任务、语音 | chat、cards、settings、tasks、voice |

## harness 端口

harness 声明自己需要的端口，组装层用其他插件和 platform 的实现满足它们。SuperAgent 只保留 `core` 与 `runtime`。

| 端口 | 含义 | 桌面实现来自 |
| :-- | :-- | :-- |
| `ConversationPort` | 把结果交回原对话并取得回执 | standard:chat |
| `WorkspacePort` | 工作区目录、授权、挂载 | platform + runtime:workspace |
| `ShellPort` | 命令执行、后台作业、子进程监督 | platform |
| `ModelPort` | 按角色取模型会话 | PluginHost 中的 model 插件 |
| `ToolCatalogPort` | worker 可用工具 | PluginHost 中的 tool 插件 |

今天 `plugin/harness/superagent/{host,desktop}` 中的通用适配并入 `superagent:runtime` 的端口实现，端绑定上移到 `app/desktop`。

## assistant 与 harness 的交流

`send_request`、`read_result`、`WorkspaceResultRef` 与交付回执是 standard:chat 和任意 harness 之间的协议，契约放在 `runtime/api/workflow`。结果路由放组装层。`plugin/standard/agent-company` 删除。

## PluginHost

- 位于 `runtime:loading`，是唯一的 `ServiceLoader` 入口。
- `PluginHost.create(kind, id, context)`；`PluginContext` 只携带契约实例。
- 插件自报元数据：id、kind、能力、工具名、默认启用、互斥组；前端 catalog 由 PluginHost 生成。
- 权限策略只认能力名，不硬编码工具 id。

## 端

- `platform/{desktop-common,windows,wsl,apple}` 实现 `runtime:platform`。
- `app/desktop` 是桌面组装层，按 OS 选择 platform。
- Android 目前在 `platform/android` 中静态装配插件，后续拆成 `app/android` 组装层与 `platform/android` 端实现。

## 最小组装

交付基准使用最小组装：`runtime/*`、`data`、`logging`、`harness:superagent:{core,runtime}`、`model:deepseek`、`tool:{search,workspace}`、`skill`、`standard:{chat,cards,settings}`。classpath 允许列表作为门禁，出现额外模块即失败。

## 命名

- `chief` 是 legacy Chief 的概念，活代码里不再出现。模型角色统一为 `assistant / orchestrator / worker`。桌面数据库在打开时做一次性迁移，把旧键和旧角色记录改写成新名并写入 schema 标记；迁移代码是唯一认识旧名的地方。运行时只读写新名，手机同步桌面迁移后的数据，不再保留旧名兼容读取。
- `plugin/standard` 保持原名，是标准组件。
- 旧对话记录（chief/staff 时期的交付回执与旧结果前缀）不保留，迁移时可以直接丢弃；卡片和卡片库不受影响，它们是必须保留的交付物。

## 实施顺序（确认后）

1. 契约与 PluginHost，旧机制逐个收敛；角色名 chief/staff 改为 orchestrator/worker；桌面数据库一次性迁移，运行时只认新名。
2. harness 端口：通用适配下沉，端绑定上移。
3. 最小组装与 classpath 门禁，在最小插件集上跑基准。
