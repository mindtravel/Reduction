# SuperAgent 的默认提示词与版本

工作区使用固定上游的默认提示词开始工作。团队可以预览或保存自己的沟通、任务范围、交付要求、技能与内置段落覆盖。预览不写库；保存带上读取时的版本号，遇到别人已经保存的新版本就返回冲突。第一次保存同时留下版本 0，以后恢复旧文本也会形成新版本。

本服务对照固定上游 `8c32a9dc5d72c033816c6a8110b37f40cf94fba4` 的 `app/prompts.ts`、`context.ts`、`skill-files.ts` 和 `versions.ts`。原始 prompts、skills 与 MIT LICENSE 放在新 engine 的 `resources/superagent/upstream/`，复制前对照固定提交的官方归档与逐文件 SHA256；用户正式提示词卡、旧 PromptPack 和根 README 不参与此流程。

## 版本操作

```mermaid
%%{init: {"state": {"nodeSpacing": 90, "rankSpacing": 90}}}%%
stateDiagram-v2
  state "已打开提示词库" as Ready
  state "配置已校验" as Validated
  state "版本已读回" as Read
  state "预览已生成" as Previewed
  state "新版本已保存" as Saved
  state "操作已拒绝" as Rejected
  [*] --> Ready
  Ready --> Read: PP01 查询真实版本
  Ready --> Validated: PP02 配置有效
  Ready --> Rejected: PP03 配置无效
  Validated --> Previewed: PP04 预览不写库
  Validated --> Saved: PP05 原子保存
  Validated --> Rejected: PP06 版本冲突<br/>PP08 保存事务失败
  Saved --> Read: PP07 重开读回
  Read --> [*]
  Previewed --> [*]
  Rejected --> [*]
```

PP01/PP07 的依据是实际 SQLite 回读、版本 0、历史分页和 changed 列表。PP02/PP03 核对完整配置、技能名称、内置部分、非空覆盖、模板占位符及序列化后的 UTF-16 长度。PP04 比较预览前后的 KV 内容。PP05 检查新快照、当前版本指针和内置基线一起保存。PP06 检查旧 baseRevision 不覆盖新版本。PP08 用 SQLite 写入失败确认版本 0、快照、指针和内置基线全部回滚。

## 组装与宿主接口

[RuntimePrompts.kt](../../../../plugin/harness/superagent/runtime/src/superagent/app/RuntimePrompts.kt) 接收 Store、配置长度上限、当前环境变量和 Feishu 是否启用的回调。公开 current、version、validate、compose、skills、defaultChanged、preview、save、history；配置与回执类型均可转换为有序 NativeData 或 JSON。

两个角色先读取 shared 和各自角色段，再读取团队段、订阅、回复、派发或工作规则及 handoff。空团队段省略。环境变量在这些段落之后；主会话最后追加当前 Policy，后面不再增加别的段落。模板只替换一次，因此规则或环境值里的 `{mode}` 等文本不会被二次解释。段落长度和分页沿用 JavaScript 的 UTF-16 单位。

内置覆盖记录编辑时的 base 摘要。文本恢复为当前默认值时删除覆盖；内置内容升级时保留团队文字并通过 defaultChanged 返回旧基线。已保存但当前版本已移除的部分可在校验时清除，客户端临时编造的部分会被拒绝。技能按可选 Feishu、GitHub、团队技能顺序返回。

数据使用新 SuperAgent Store 的 `prompt-revision`、`prompt-version:`、`prompt-built-in:` KV，使用 PolicyJson 保存有序内容。宿主负责实际 Session 使用的版本记录、管理界面，以及外部保存后通知主会话；保存接口只返回已提交的版本事实。

## 验证

### 模型请求使用的版本

预览只查看当前配置。真正构造模型请求时，宿主才把该会话使用的版本写入 `session-prompts:<sessionId>`。保存新版后，正在执行的请求保留原版本；下一次请求绑定新版。Worker 可以读自己用过的版本，不能因此读取别的会话独有的历史。技能内容跟随同一版本切换。用户或同步入口保存时，通过真实 Effects 给主会话注入通知；主会话自身工具保存不额外通知自己。

```mermaid
stateDiagram-v2
  direction LR
  state "会话已登记" as Registered
  state "请求版本已绑定" as Bound
  state "新版已保存" as Changed
  [*] --> Registered
  Registered --> Registered: PB01 预览
  Registered --> Bound: PB02 构造请求<br/>PB05 重开回读
  Bound --> Changed: PB03 保存新版
  Changed --> Bound: PB04 下一请求
  Changed --> Changed: PB06 拒绝越权版本
```

`RuntimeServices` 把核心编排工具直接接到 `RuntimeSettings`、`RuntimePrompts` 和 `RuntimeResources`。工具每次写入沿用当前调用的取消信号，并在异步工作之后重新核对会话、当前派工和工作区授权。文件系统、模型目录、外部 Source 与账户检查由必填宿主端口提供，不能以默认成功替代未接入的能力。

[提示词测试](../../../../tests/plugin/harness/superagent/runtime/test/superagent/SuperAgentPromptsTest.kt) 使用真实 SQLite，检查重开、并发冲突、历史恢复、失败回滚、覆盖基线、角色顺序、模板和资源加载。默认资源摘要、组装文本和关键输出另外与固定上游原型对照；模型调用与管理 UI 接线由宿主独立验证。
