# Reduction 架构规范

Reduction 按职责分为运行机制、数据、日志、插件、平台端和宿主装配。模块声明一次，构建自动登记，宿主按用户选择、设备能力和实时授权装配。Android、Windows 和 WSL 共享业务实现，平台差异由适配器处理。

## 仓库地图

| 目录 | 职责 |
| --- | --- |
| `app/` | 宿主装配，共 3 个模块：`desktop-host`（桌面宿主）、`desktop-superagent-host`（SuperAgent 桌面宿主）、`assembly`（公共装配） |
| `runtime/` | 与具体插件无关的契约和机制，共 12 个模块：api、chat、config、http、lifecycle、loading、model、permissions、platform、tokenizer、tool、workspace |
| `data/` | 个人库、卡片、同步与底层存储 |
| `logging/` | 诊断、审计和事件保留 |
| `platform/` | android、windows、wsl、desktop-common |
| `plugin/harness/` | 执行框架：SuperAgent、OpenCode；历史执行器已归档 |
| `plugin/model/`、`plugin/tool/`、`plugin/skill/`、`plugin/device/` | 模型、工具、技能、设备 |
| `plugin/standard/` | 对话、卡片、设置、任务、语音等标准组件 |
| `plugin/skin/` | 皮肤与控件外观资源 |
| `services/` | 账户、发布等外部服务 |

Gradle 模块由目录下的 `build.gradle.kts` 自动注册，模块名即路径，例如 `:plugin:harness:superagent:runtime`。

## 分层与依赖

```mermaid
flowchart TB
  App["app/{desktop-host, desktop-superagent-host, assembly}"] ==> Host["PluginHost"]
  App ==> Platform["platform/&lt;os&gt;"]
  Host ==> Plugins["plugin/&lt;kind&gt;/&lt;id&gt;"]
  Plugins ==> Runtime["runtime/* 契约与引擎"]
  Platform ==> Runtime
  Plugins -.-> Data["data / logging"]
```

| 层 | 可以依赖 | 不得依赖 |
| :-- | :-- | :-- |
| `runtime/*` | `runtime/*`、`logging` | 插件、端、app |
| `data` | `runtime/api` | 插件、端、app |
| `logging` | `runtime/api`、`data`（审计）、同层 `logging/*` | 插件、端、app |
| `plugin/<kind>/<id>` | `runtime/*`、`data`、`logging`、同 id 子模块 | 其他插件、`platform/*`、`app/*` |
| `platform/<os>` | `runtime/*` | 插件、app |
| `app/<host>` | 全部 | — |

`logging` 是基础设施层：运行机制可以依赖它，审计需要的数据契约也显式允许；它本身不得反向依赖功能插件。`platform/android` 目前兼任 Android 组装根，按 `app/<host>` 的装配职责对待，只允许清单内的插件，后续拆出 `app/android` 后恢复普通端边界。

一个职责只由一个模块决定。平台适配器、只读投影和生成文件可以保留；业务规则不能复制到宿主或界面。

## 核心模块

| 模块 | 职责 |
| --- | --- |
| 模型 | 推理请求、工具声明、结果关联、会话续接与取消 |
| 工具 | 同一注册实例产生声明并承担调用；完整 Schema 不经降级重建 |
| 工作区 | 工具来源、启用条件、参数授权和副作用规则 |
| 执行 | 交付要求、执行条件、状态转移和外部进程监督 |
| 提示词 | 资源 ID、正文摘要、组合顺序与技能 |
| 个人库 | 实体 ID、事务、原件引用与同步合并 |
| 皮肤 | 皮肤 ID、资源和控件变量声明一次，各端使用同一生成目录 |
| 文档 | 分离存储、阅读和编辑，按目录选择处理器 |

## 基本约束

1. 显示名称、目录名和翻译文案不能承担实体身份或授权判断。
2. 同一工具的声明、执行入口和副作用分类只能来自一次注册；手机代理不得手写另一份工具声明。
3. 模型、角色和执行器是独立选择。更换模型不改变权限，更换执行器不改变任务的交付语义。
4. 用户选用项与本次可用项分开。外观可临时显示默认皮肤并保留用户选择；提示词、执行器和权限缺失必须返回明确状态。
5. 提示词正文、版本和正式选择归个人库。配对后电脑确认正式选择，手机同步采用同一版本。模型配置和 API 凭据也归个人库，经配对加密同步；本机密钥、连接材料、目录绑定、系统授权、独立语音凭据和 CLI 登录缓存归所属宿主。
6. 接单、调用和提交结果分别有检查点。已展示的目录和已冻结的任务不能绕过后续撤权。
7. 一个逻辑操作重试复用原操作身份。未确认的副作用按审计回读，不自动重放。
8. 迁移完成后只保留当前数据模型和运行接口。旧结构由独立转换工具处理，普通启动不双读、不双写、不猜旧字段。
9. 稳定身份贯穿迁移、同步和执行。正文及摘要描述版本，用户选择由独立绑定持久化，执行尝试保存本次实际采用的版本。

## 数据与同步

手机和电脑各持有可离线使用的完整个人库。个人库先交换记录目录和原件摘要，再以认证数据块传送双方缺失的原件，最后提交合并结果。卡片、消息、待办和建议用稳定 ID 标识；附件按 ID 挂载、按 SHA-256 去重。

新增个人资料类型时定义记录、附件引用和同步规则。上层业务通过仓库提交意图，SQLite 负责事务，已配对设备负责全量交换。读取失败或快照缺少原件时整次事务回滚。[存储与同步](../data/storage.md)

## 任务执行

任务请求先核对提示词绑定、正文完整性、模型与执行器可用性、工作区授权和工具目录。检查失败时保留阻断回执，不进入模型规划；修复后沿用原请求，避免重复建单。

检查通过后保存任务快照：提示词实际文本及摘要、模型与工具声明版本、交付要求。各阶段和 worker 使用同一快照；采用新配置时登记新尝试。队列只读取已提交的任务。

撤权立即拒绝新调用和宿主提交。外部进程取得退出证据后才能确认停止，否则保持阻断。派工、交付和原对话回执见 [SuperAgent 工作区](../plugin/harness/superagent.md) 与 [交付与交接](../plugin/harness/superagent-delivery.md)。

## 命名

| 术语 | 含义 |
| --- | --- |
| 规格 Spec | 输入、输出及约束 |
| 协议 Protocol | 通信格式与交互规则 |
| 目录 Catalog / Registry | 发现声明，并绑定声明与执行 |
| 资源包 Pack | 随包发布的资源及组合关系 |
| 仓库 Store | 数据读取、提交及事务 |
| 提示词 | 定义、版本、绑定 |
| 任务 | 请求、工单、尝试、回执 |
| 权限 | 授权、就绪 |

模型角色统一为 `assistant / orchestrator / worker`。旧概念只出现在归档和历史迁移说明中，活代码和现行文档不再使用。
