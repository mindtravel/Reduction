# 每工作区的设置与提示词管理

状态：按[固定上游对照](../../../archive/plugin/harness/agent-company/superagent-management-upstream-review.md)实施，等待统一集成回归与 HTTP/Phone 接线。下列 wire 结构对应既有服务事实，不能把源码已实现当作产品已安装。

用户打开某个工作区的管理页，读取该工作区已经保存的设置、本机可用模型和提示词版本。保存携带读取时的块版本；其他人改过同一块时返回冲突。提示词保存只影响下一次模型请求，正在执行的请求继续使用原版本。切换工作区或撤销权限后，迟到的管理结果不会交回页面。

适配固定上游 8c32a9dc5d72c033816c6a8110b37f40cf94fba4 的 app/http.ts、app/views/settings.ts、app/settings.ts、app/prompts.ts 和 005-panel.md，复用 RuntimeSettings、RuntimePrompts 与 RuntimeServices。只开放当前 Desktop 实际安装的 Assistant Source；本机模型目录只证明本机配置，不表示远端可连接。

## 管理操作

~~~mermaid
%%{init: {"state": {"rankSpacing": 25, "nodeSpacing": 50}}}%%
stateDiagram-v2
  direction LR
  state "等待当前工作区操作" as Ready
  state "已读回真实配置" as Read
  state "已生成预览" as Previewed
  state "已保存并取得回执" as Saved
  state "已保存待生效" as Pending
  state "新请求已采用" as Bound
  state "内容未变化" as Unchanged
  state "操作已拒绝" as Refused
  state "保存后步骤未确认" as Unconfirmed
  [*] --> Ready
  Ready --> Read: MA01 读取当前事实
  Ready --> Previewed: MA02 预览不写库
  Ready --> Saved: MA03 实际保存回执<br/>MA11 撤权与提交原子互斥
  Ready --> Refused: MA04 参数或范围拒绝<br/>MA05 乐观版本冲突<br/>MA06 异步返回前撤权
  Ready --> Pending: MA07 通知待送达或重启
  Ready --> Unconfirmed: MA08 保存后生效失败
  Saved --> Bound: MA09 下一请求采用新版
  Ready --> Unchanged: MA10 相同设置不增版本
  Read --> [*]
  Previewed --> [*]
  Pending --> [*]
  Bound --> [*]
  Unchanged --> [*]
  Refused --> [*]
  Unconfirmed --> [*]
~~~

设置保存可以在取得回执时结束观察。提示词保存也先到达 Saved，只有观测到下一次模型请求实际使用新版本，才沿 MA09 到达 Bound。

MA01 回读 SQLite 块版本、SourceRegistry 与宿主目录。MA02 比较预览前后的 KV 内容。MA03/MA10 回读设置历史与块版本。MA04 验证未知字段、伪造 origin、错工作区及未安装来源都未写库。MA05 验证旧版本不会覆盖新内容。MA06 在真实异步模型检查或目录读取期间撤权，确认没有新提交或迟到数据泄露。MA07 分别核对持久 notice 和真实 restart 请求。MA08 保存后宿主步骤失败时回读已提交版本，不返回“未保存”。MA09 检查实际 ModelInput 与 Session 已采用版本。MA11 在实际 SQL 写入前制造撤权竞争，提交先持有短 gate 时应成功返回，并从另一数据库连接读回同一版本；随后撤权的新请求被拒绝。不能只证明锁被占用，却把失败的保存计为成功。

## JSON 操作契约

所有请求必须包含 workspaceId、workspaceBinding、action。只接受下表列出的字段；origin 由后端固定为 panel，调用者不能传入。适配器不是模型工具，模型工具仍经过自身的 tool 来源与 Session 授权。

| action | 额外字段 | 响应数据 |
| --- | --- | --- |
| read | 无 | settings、models、prompts |
| models | 无 | models |
| settings_save | block、value、revision | 原服务保存回执字段、block、settings |
| pause | paused | paused、block、settings |
| prompts_read | 可选 revision、offset | prompts |
| prompts_preview | config | preview |
| prompts_save | config、baseRevision | 原服务保存回执字段、prompts |

响应总是携带同一 workspaceId、workspaceBinding、action。revision、baseRevision、offset 是非负安全整数。settings_save 只接受 eval、executor、policy、source:assistant；pause 沿用上游独立操作。块结构为 {block, revision, value}，settings.blocks 中还有 pause 块。

settings 包含全局 revision、policyVersion、blocks、sources、environment。来源仅列已安装的 Assistant，包含 id、kind、title、description、installed、revision、value、fields、restarts、labels、facts；本机 Assistant 不声明额外账户字段、会员同步或来源专用 admission 表。Policy 沿用上游完整块读写，不能裁剪后隐式补回；来源能力展示与持久策略值分别处理。环境返回实际执行目录 root，以及分 owner 的变量声明，工单专属变量不伪造当前值。

models 为 {default, groups, failures}；group 含 id、name、models。直接序列化宿主已经构造的公共目录，保留其合法元数据，不增加第二套模型白名单。凭据、API 地址和私有选项由 DesktopSuperAgentWorkspaceHost.modelsView 的公共投影边界排除，管理入口不读取这些配置。保存前仍调用实际角色校验器。

prompts 包含 current（最新版本）、selected（指定查看版本）、history（revisions 与 next_offset）、status（revision、notificationPending、sessions）、defaultChanged，以及 builtIn（sections、defaults、parts、skillName、skillPrefix、builtin）。parts 含 key、text、base、roles、placeholders；sessions 含实际绑定的 sessionId、role、revision、running。没有模型请求记录的会话不会虚构已采用版本。preview 沿用 RuntimePrompts 的 orchestrator、worker、parts、skills、scope。

保存回执保留 effect=next-request、context_delivery=injected|pending 和实际 restarting，不把保存或通知注入称为新提示词已采用。失败返回 {error:{code,message,operationMayHaveCommitted}}；已有 UserError 保留原 code、values 和 missing，模型不可用错误移除宿主原始 error 字符串，避免带出凭据。有当前权限时，冲突或保存后失败另返回实际 block/prompts 供重新比较。operationMayHaveCommitted 是失败时需要读回的提示，不是新的持久状态或提交证明。后续授权失败只返回拒绝，不附带旧快照。页面保留草稿并显式处理冲突，HTTP 状态映射由外层路由负责。

## 授权与宿主接线

SuperAgentWorkspaceManagement(runtime, services, host).execute(request, signal, authority) 返回 CompletionStage。解析后、控制线程实际读写、异步检查返回和结果交回均核对当前 scope 与生命周期。SettingsAuthority.withCurrent 包住同步读写及提交；创建异步工作后立即释放，绝不持锁等待。RuntimeSettings 的 SettingsInvocation 和 RuntimeServices.savePrompts 传播同一个 gate。旧模型工具与内部 sync 保留其原授权检查。

HTTP/Phone 所有者负责按当前库和 workspaceBinding 选择 Runtime，并提供真实管理权限 gate。管理适配器不修改 Desktop、Phone 或旧 orchestrator，不开启外部 Source，不改变现有正式提示词卡。

外层页面与 Phone 使用当前 authorizationId 作为 workspaceBinding。Desktop 先在同一权限 gate 下核对这个代次，再转换成 Runtime 内部稳定的 AssistantWorkspaceRef.bindingId；适配器始终校验稳定身份，外层回包再换回当前授权代次。权限变化不会另建 Core 数据目录，稳定工作区身份也不能替代当前授权。

实现为 [SuperAgentWorkspaceManagement](../../../../app/desktop-superagent-host/src/superagent/SuperAgentWorkspaceManagement.kt)，保存规则沿用[设置服务](../../../archive/plugin/harness/agent-company/superagent-settings.md)与[提示词服务](superagent-prompts.md)。[集成测试](../../../../dev/checks/integration/desktop-superagent/test/superagent/SuperAgentWorkspaceManagementTest.kt)使用真实 SQLite、Engine、RuntimeServices 和 NativeSessions，外部模型、目录及重启端口由明确夹具提供。[状态机门禁](../../../../dev/checks/plugin/harness/superagent/verify-workspace-management.mjs)读取实际回执，拒绝泄露凭据、伪造提示词已采用、未持授权 gate 写入，以及把已提交的失败说成未保存。
