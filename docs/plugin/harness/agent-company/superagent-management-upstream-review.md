# 管理入口与固定 SuperAgent 的逐项对照

当前工作是把已有服务接到 Desktop/Phone 管理入口。设置、提示词、版本、通知和生效规则已经由固定上游的 Kotlin 移植实现，管理适配器不再实现一遍。职责复核已确认并进入实施；集成回归与外层接线仍需各自实际回执，本文不能代替完成证明。

基准提交为 8c32a9dc5d72c033816c6a8110b37f40cf94fba4。下列行号按本机未修改的固定副本 D:/Reduction-review/superagent-upstream-8c32a9d 读取；固定副本摘要随本轮对照证据保存。

## 调用链和返回语义

| 操作 | 固定上游入口与规则 | 现有 Kotlin 实现 | 管理入口应做的工作 |
| --- | --- | --- | --- |
| 设置快照 | app/views/settings.ts:23 的 settingsView 组合完整 policy/eval/executor 块、Source 元数据、执行环境；app/settings.ts:114 的 view 是模型资源摘要，二者用途不同 | RuntimeSettings.kt:57 view、:70 block；SourceRegistry.instances/kind；宿主公共环境和模型目录 | 复用 block 读完整块，移植 settingsView 的纯投影；不要把模型资源摘要当成可编辑完整配置 |
| 保存设置块 | app/http.ts:196–201 解析 block/value/revision，再直接调用 settings.save(..., 'panel') | RuntimeSettings.kt:87 save | 外层核当前工作区及管理权限，固定 panel，原样传入完整块；不另做业务合并 |
| 乐观版本与模型检查 | app/settings.ts:148–171 在异步模型/账户检查前后核同一块版本，返回前重新读其他块 | RuntimeSettings.save 的 Plan、模型/账户检查、第二次 blockRevision 核对与 merge | 完全复用；不能提前写 Store、不能用 UI 校验替代 validateRoleModel |
| 不变内容 | app/settings.ts:172–175 不增版本，仍返回真实 context_delivery | RuntimeSettings 的 Saved(changed=false) 分支 | 保留原回执；不把每次“保存”强行记成新版本 |
| 提交和策略影响 | app/settings.ts:182–186 在同一 store.atomic 保存版本、notice、policyChanged | RuntimeSettings.kt 的 store.atomic、saveSettings、runtime.notify、engine.policyChanged | 不在 adapter 增添 settings KV、额外版本、复制 policyChanged 或另建通知队列 |
| 提交后步骤 | app/settings.ts:187–195 先更新 blockedCommands，再等待 delivery；需要重启时返回 pending 并请求延后 restart | RuntimeSettings 的 host.blockCommands、delivery、host.restart 与 passes.request | 使用实际结果；blockedCommands 失败发生在提交之后，错误不等于未保存；readback 是观察，不是第二次保存 |
| 暂停 | app/http.ts:195 → app/settings.ts:202–213 的 pause；独立 pause 块，无变化不保存，Sources 仍记录事实 | RuntimeSettings.kt:150 pause | 直接调用 pause(paused, 'panel')；不暂停 OS 进程、不加 Ticket 状态、不要求 executor 的块版本 |
| 读取模型 | app/http.ts:206 → runtime.models()，由真实宿主提供目录 | RuntimeServicesHost.modelCatalog；SuperAgentRuntimeServicesHost.modelCatalog 复用 WorkspaceHost.modelsView | 序列化这个公共端口；不发模型请求试探，不编造模型/推理强度，不读 AppSettings 的 key/baseUrl |
| 读取提示词 | app/http.ts:122–133 promptsView：所选版本、默认内容、内置段、defaultChanged、sessions.status、history | RuntimePrompts.current/version/history/defaultChanged 与 bundled parts；RuntimeServices.promptStatus | 纯组合既有返回。查看旧版不保存；保存基线仍是当前最新 revision。Transport 嵌套字段只允许一一对应这些事实 |
| 预览提示词 | app/http.ts:212 → app/prompts.ts:195 preview | RuntimePrompts.kt:228 preview | 直接调用；不写版本、不改 Session 采用记录、不做模型请求 |
| 保存提示词 | app/http.ts:208–210 → app/prompts.ts:239–246 savePrompts；事务保存，非 tool 通知主会话，等待 delivery | RuntimeServices.kt:120 savePrompts → RuntimePrompts.kt:235 save | 直接调用服务包装，不能只调用 prompts.save 而漏 notice/delivery。返回 revision、effect=next-request、context_delivery |
| 提示词实际采用 | app/sessions.ts:188–202 的 status/version/mayRead；真正模型请求时绑定版本 | RuntimeServices.kt:97 promptStatus、:104 systemPrompt | 回读实际 session-prompts 记录；“已保存”与“当前请求使用新版”分别显示，不凭 current.revision 推断 |
| Origin 边界 | app/settings.ts:45/51 和 :143 明确环境/账户变更仅 panel；设置和提示词都用 policy.ts 的 SettingsOrigin，没有独立新业务角色 | RuntimeSettings.kt:245 guard；RuntimePrompts.save 校验 panel/tool/sync | 不新增 PromptOrigin 权限概念。模型端继续使用 tool；管理入口固定 panel，但来源名称不能代替授权 |
| 失败响应 | app/http.ts:81–89 将 schema 问题映射 400、UserError 保留 code/values、版本冲突映射 409，未知失败为 500 | SettingsConflict、PromptConflict、UserError 已存在 | 保留错误类别及安全的字段/模板诊断；宿主异常不可带出 key/baseUrl。保存后失败提示重读实际状态，不创造另一套保存状态机 |

对应固定来源：[HTTP](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/app/http.ts#L122)、[Settings](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/app/settings.ts#L148)、[Prompts](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/app/prompts.ts#L195)、[settingsView](https://github.com/deepseek-ai/dsh-superagent-prototype/blob/8c32a9dc5d72c033816c6a8110b37f40cf94fba4/src/app/views/settings.ts#L23)。

## 必要的原生边界

上游 app/http.ts:229–246 要求 loopback、sameOrigin，等待 runtime.ready 后调用所属 Runtime。Reduction 有多个个人库、工作区、Phone peer 与可撤销权限，不能只复制 sameOrigin。HTTP/Phone 所有者必须解析当前库与 authorizationId，在当前权限 gate 内把外部 scope 转为 Runtime 的稳定 bindingId；回包同样核当前授权。这个差异属于 UI/宿主授权适配，不修改 SuperAgent 的业务身份或持久状态。

原 SettingsInvocation 只有单次 authorize 检查。实际竞争用例复现检查返回后、SQL 写入前权限被另一线程改变。现已增加可选 SettingsAuthority.withCurrent，将每个同步控制线程动作及实际 store.atomic 放在原有权限门内；异步模型/账户检查只在门内取得 CompletionStage，随后释放门再等待。RuntimeSettings 的内部 sync 保存携带同一 invocation，RuntimeServices.savePrompts 使用同一门。旧工具和内部宿主调用保留现有检查模式。这个端口只承接外层已有的 authority.withCurrent，既不持有权限数据，也不引入新的授权判定。

API 的 scope/action 封装由现有 Desktop/Phone 传输决定，对应关系是 settings_save→PUT settings/:block、pause→POST executor/pause、prompts_read→GET prompts、prompts_preview→POST prompts/preview、prompts_save→PUT prompts、models→GET models。聚合 read 组合 settingsView、models 与 promptsView。封装不应改变服务参数、版本单位或返回语义；原服务回执需要保留。

Source 的能力来自实际 SourceRegistry。当前只安装 Assistant，其配置解析器要求空 config，没有外部账户、Source 专用 fields/rows/sync；管理页不能展示可启用的 GitHub/Feishu。模型目录来自本机 role 配置和已安装 profile，公共投影已经在 DesktopSuperAgentWorkspaceHost.modelsView 与 SuperAgentRuntimeServicesHost.modelCatalog 内建立，管理入口无需再次读取凭据或另建目录。

## 从草案中撤回的多余行为

1. **不裁剪 Policy 再由后台隐式补回。** 上游 settings.save 接收完整块。Policy.sources 是策略数据，Source 的账户配置和 AppSettings 模型凭据属于别处。可编辑块应完整读回并原样保存；UI 只呈现已安装 Source 的能力，未展示的合法策略字段由同一完整草稿保留。若遇到本机不支持的字段，须明确处理，不能在 adapter 悄悄合并或删除。
2. **不对已公开的模型 DTO 再造第二套目录规则。** 真实公共目录端口已经保证来源与凭据边界。adapter 不增加“可用模型”推断，也不因自己的白名单丢弃宿主合法元数据；防泄露验证应放在实际公共投影入口与完整序列化结果上。
3. **不新建保存/生效状态存储。** pending、restarting、next-request 与已采用版本全部来自原服务；额外 readback 只方便原作用域重新比较。后提交失败不能被“统一错误”写成未保存，也不要求用户经历原型没有的附加确认阶段。
4. **不重复实现冲突合并。** 上游 client/draft 与 panel-settings/panel-prompts 已定义：409 后读取当前值、保留用户修改并提示冲突，用户可再次保存。后台负责 CAS，UI 负责草稿；adapter 不合并用户文本、不创建新的 conflict 工单或协议。
5. **不另设管理业务层。** SuperAgentWorkspaceManagement 只保留传输解析、当前 scope 的短授权调用与纯视图组合。修改入口全部转交现有 RuntimeSettings/RuntimeServices，目录、命令、模型、通知和 Runtime 生命周期仍由原所有者负责。

前期草案的 current/selected、history/status/builtIn 嵌套与原型 promptsView 的扁平字段只是传输投影差异，不能新增版本语义。上游 current 是当前选看的版本，另有顶层 revision 表示最新版本。外层若保留已约定的命名，必须明确 selected 对应所选版本、current 对应最新版本；UI 载入历史文本不保存，回存仍携带最新基线。最终 wire 在接线前统一，不为已有临时 UI 再造后台存储。

## 测试对照与当前实证

| 固定上游测试 | 已有 Kotlin 回归 | 新管理集成应增加的边界 |
| --- | --- | --- |
| tests/settings.spec.ts:18 同块被异步检查超越；:88 no-op pause | SuperAgentSettingsServiceTest.kt:77、:87、:146 的同块/跨块、暂停用例 | 通过真实管理入口传版本，回读同一 Store，不能用 fake saved 文本代替 |
| tests/settings.spec.ts:44、:60 同步冲突及重试 | SuperAgentSettingsServiceTest.kt:174、:185、:195 | 当前 Assistant 没有同步能力，不添加伪成功按钮或新同步实现 |
| tests/prompts.spec.ts:24、:93、:164 版本、schema、模板 | SuperAgentPromptsTest.kt:32、:51、:69、:167 | 管理预览不写库、保存走现有包装、冲突保留原版本 |
| tests/panel-settings.spec.tsx:12、:26、:77 草稿冲突、完整块、保存条 | 现有 RuntimeSettings + 新 UI 的真实 API 回放 | 读取实际 adapter 请求/回执，验证保存后完整块及 pending/restart |
| tests/panel-prompts.spec.tsx:33、:63、:144 冲突、载入默认不保存、升级基线 | SuperAgentRuntimeServicesTest.kt:26、:77 与 SuperAgentPromptsTest.kt:117、:129 | actual ModelInput 和 session revision 证明下一请求才采用 |
| 上游 HTTP 同源入口；没有 Phone 权限代次 | SuperAgentSettingsServiceTest.kt:104 已覆盖异步期间撤权；未覆盖 check 到 SQL 之间竞争 | 两个新 mutationRace 在真实 settings-version/prompt-version INSERT 前竞争同一 authority 锁，另测等待外部检查时锁已释放 |

第一轮 red-1 的管理 3 项均失败：快照入口是未接通 stub；两个 race 因 SqlSession 可变参数委托绕过 observer，没有进入探针，因此未计作生产权限实证。修正 observer 后，red-2 两项都在真实 SQL 写入前读到 authorized=false，确认了检查与提交间的窗口。随后按上述职责全新实施管理入口，并接入短授权门；没有复制被撤回的旧外置草案。

MA11 回归除观察授权锁，还必须要求保存实际成功返回，并从独立 JDBC 连接读取相同 revision 与内容；图上的目标为 Saved。随后撤权的新管理读取应拒绝。这样不会把“锁正确但保存失败”误算为绿色。测试与界面回放导出完整 request/response，模型目录夹具只提供合法公共 DTO；真实凭据边界沿用 SuperAgentWorkspaceHostTest 的本机配置投影用例。
