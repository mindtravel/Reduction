# SuperAgent 上下文资源读取

`RuntimeResources` 对应[固定上游 resources.ts](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/app/resources.ts)；`ResourceViews` 补齐同版本 `cards.ts` 中尚未由 RuntimeMessages 提供的投影。完整 `RESOURCE_DESCRIPTORS` 保留上游 26 项资源及说明，其中 14 项向 worker 开放；工具参数直接使用同一个 `resourceGrammar`。

## 读取范围

| 资源 | Main Session | Worker Session |
| --- | --- | --- |
| `tickets`、`triggers`、`threads`、`decisions`、`decision/<id>` | 可读 | 拒绝 |
| `ticket/<id>` 及 assignment、assignments、inputs、input、result、report、transcript、message | 可读 | 只能读取自己的工单 |
| `thread/<key>` | 工单、最近五条决策、消息分页 | 只读自己订阅或跟随的线程；不显示其他工单和决策 |
| `trigger/<id>` | 可读 | 已触达、起始批次或跟随线程中的消息 |
| `settings`、`settings/<block>` | 真实 RuntimeSettings 摘要或完整块 | 拒绝 |
| `prompts`、`prompts/defaults`、`prompt-preview/<id>` | 可读；预览按当前会话隔离 | 拒绝 |
| `prompts/<revision>`、`prompts/current` | 可读 | 只读本会话当前或曾运行的版本 |
| `models`、`models/<provider>` | 通过模型目录端口读取 | 拒绝 |
| `feishu/<trigger-id>/…` | 按来源消息读取 | 先核对该 trigger 的读取权限 |
| `github/…` | 通过绑定的 GitHub 读取端口 | 使用相同的安装账户与工作区权限边界 |

worker 读取 trigger 时，投影去除决策编号，将投递目标限定为自己，并过滤没有读取权限的父消息及前后消息。读取工单详情时，起始批次、订阅线程、只读上下文订阅及 Source 绑定的线程分别保留。旧的 `event/`、`task/`、`observation/` 前缀仍归一到现有资源名称。

Assistant 来源额外返回 `source_details.origin_message_id` 和附件清单。清单只含 trusted ingress 已持久化的 `id`、`name`、`mediaType`、`sha256`；同样先执行 trigger 权限检查，不展开任意 meta，也不在此读取附件正文。该适配让模型能按原消息和附件身份使用已授权的原件工具。

## 分页与会话

文本默认每页 4000 个 UTF-16 单元，最多 8000；列表默认 20 项，最多 50 项。工单详情先展示三次派工和十条输入，后续按返回的引用读取。offset 使用 Long，先按边界判断再转换为集合索引，较大的 offset 不得回绕到开头。切片可位于 emoji 的两个代理项之间；最终 JSON 编码须把孤立代理项转义，以便分页拼接恢复原文。

外部 Source 的 offset 0 先完成真实读取，再将序列化快照放入当前 Session 的缓存；后续 offset 读取该快照。首次从非零 offset 读取会明确失败。`RuntimeTextCache` 按 UTF-16 总长度做 LRU 淘汰，并始终保留最新写入项，即使该项本身超过容量。不同 Session 不能复用彼此的 Source 快照或提示词预览。

transcript 从实际 SessionInbox 历史读取，索引沿用持久化顺序，摘要按新到旧排列。原生消息转换为 user/message、assistant/message、tool/result 可见投影，保留文本、工具调用和图片块，排除 reasoning 与非消息事件。单条消息仍通过 message 资源分页读取。

`prompts/current` 指本会话正在使用的版本，返回值中的 resource 指向明确版本号。保存了更新的全局提示词，不会使 worker 获得它从未运行过的版本。版本绑定和已用版本集合由宿主的会话提示词跟踪器提供，预览不建立版本使用记录。

## 宿主接口

构造 `RuntimeResources(RuntimeResourceHost)`；`read(resource, offset, limit, ticketId, signal)` 返回 CompletionStage。入口、核心数据读取及异步完成后的核验都在宿主 control 执行器上运行。

Host 提供实际 Store、SessionInbox、RuntimePrompts 和 Main 的 RuntimeSettings；`checkRead` 核验当前会话、工作区绑定、授权与取消状态。模型目录、模型重试状态、来源链接、GitHub/Feishu 读取及提示词版本使用状态均为必填端口。未安装的 Source 明确拒绝。外部读取失败或取消不会写入成功快照；Feishu 返回后还会重新核对 trigger 是否仍属于 worker 的可读范围。

## 状态与证据

```mermaid
stateDiagram-v2
  state "收到读取请求" as Requested
  state "会话授权有效" as Authorized
  state "等待来源返回" as Fetching
  state "已取得快照" as Snapshot
  state "已返回一页" as Returned
  state "读取被拒绝" as Rejected
  [*] --> Requested
  Requested --> Authorized: RR01 核验会话
  Requested --> Rejected: RR02 会话无效
  Authorized --> Snapshot: RR03 读取核心快照<br/>RR07 读取会话缓存
  Authorized --> Fetching: RR04 请求来源
  Authorized --> Rejected: RR09 资源不可访问
  Fetching --> Snapshot: RR05 来源成功
  Fetching --> Rejected: RR06 失败或权限失效
  Snapshot --> Returned: RR08 返回分页
  Returned --> [*]
  Rejected --> [*]
```

测试使用隔离的真实 WorkspaceRuntime、SQLite Store、SessionInbox、RuntimePrompts 和 RuntimeSettings。回执记录实际会话核验、完成的读取、未完成的 Source Future、外部调用次数和缓存条目；状态校验从这些观察推导转换，并验证篡改终态及遗漏边会失败。外部 Source 与模型目录使用明确的受控端口，网络读取本身不由这些测试证明。

固定上游 resources.ts 路由与实际 cards/core/prompts/context 函数还会对照这些数据库产生的读取结果，覆盖主/worker 权限、完整资源投影、别名前缀、提示词及目录分页。文档在桌面与手机宽度检查 Markdown、锚点、Mermaid 及溢出。
