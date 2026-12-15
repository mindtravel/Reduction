# SuperAgent Desktop 宿主

Assistant 把当前已保存的用户消息交给工作区。Desktop 提供当前库、工作区绑定和授权；宿主重新核对原消息，交给该工作区的 SuperAgent。模型使用设置中的 orchestrator 和 worker 配置，分别服务 orchestrator 和 worker。结果沿原消息的库和对话返回。

## 绑定与关闭

```mermaid
stateDiagram-v2
  direction LR
  state "已关闭" as Closed
  state "打开中" as Opening
  state "已就绪" as Ready
  state "停止中" as Stopping
  [*] --> Closed
  Closed --> Opening: DH01 打开
  Opening --> Ready: DH02 就绪
  Opening --> Closed: DH03 失败关闭<br/>DH13 取消打开
  Ready --> Ready: DH04 复用<br/>DH07 拒绝
  Ready --> Stopping: DH05 停止
  Stopping --> Closed: DH06 释放
```

manager 在 Desktop 指定的状态根目录下使用 `superagent-workspaces/<库、工作区、绑定和路径摘要>`。它不打开、迁移或清空旧任务库。同一个工作区重新绑定时，先等待旧运行时实际停止，再打开新的运行时。

## 原消息与工具结果

```mermaid
stateDiagram-v2
  direction LR
  state "已绑定" as Bound
  state "已接收" as Received
  state "已保存结果" as Returned
  state "已拒绝" as Refused
  [*] --> Bound
  Bound --> Received: DH08 接收
  Bound --> Refused: DH09 拒绝来源
  Received --> Returned: DH10 保存结果
  Returned --> Returned: DH11 恢复
  Returned --> Refused: DH12 身份冲突
  Refused --> [*]
```

原消息身份来自调用端，模型不能选择 library、conversation 或 message ID。当前对话为 `assistant-main`；Source 上下文仅查询本工作区已接收的 Trigger。附件快照复用现有 `WorkspaceChatAttachments` 和内容寻址原件，复制前后核对授权与原消息。

工具调用继续由 `SuperAgentWorkspaceTools` 和核心编排工具执行。独立工具回执保存在运行时 Store 的专属键中，包含库、绑定、会话、调用、参数、结果、图片和卡片快照。恢复只读取匹配回执，不重做未知副作用。

## 已冻结的聊天材料

清空聊天后，已接收任务仍可使用此前冻结的原件。这里只恢复已有 Trigger 的材料，不从缓存制造新用户消息。当前消息还在时，继续通过可信来源端口验证正文和附件，不能跳过验证直接选旧缓存。

```mermaid
stateDiagram-v2
  direction LR
  state "检查来源及快照" as Checking
  state "交办证据已保存" as Handoff
  state "材料已核验" as Ready
  state "主会话略过缺失材料" as Omitted
  state "材料不可用" as Refused
  [*] --> Checking
  Checking --> Handoff: FM06 纯文字交办时核验来源并保存空快照
  Handoff --> Ready: FM07 聊天清空后核验交办快照并恢复任务
  Checking --> Ready: FM01 验证当前原件<br/>FM02 核验已冻结缓存
  Checking --> Omitted: FM03 无关原件未冻结
  Checking --> Refused: FM04 worker 缺少材料<br/>FM05 身份或内容不符
  Ready --> [*]
  Omitted --> [*]
  Refused --> [*]
```

FM02 核对库、工作区及 binding、Trigger 与 message 身份、时间、正文摘要、附件清单和每个内容对象的 SHA-256、长度、固定相对路径。这里的正文是发送方交付时写下的需求，不是用户的原话：用户事后编辑聊天里那句话，不改变这件事要做什么，材料照常可用。FM05 仍然拒绝伪造的来源，以及删除后重建、时间已不同的消息。缺失或被替换的对象不能计为已恢复。FM03 只适用于主会话从历史消息收集可选材料；worker 缺少自己任务需要且未冻结的原件时走 FM04，明确失败。主会话声明工具时只打开有明确附件依赖的来源，已确认的空附件清单不创建原件目录或冻结空附件；未知、缺失或损坏的清单仍须核验并拒绝。纯文字交办在确认交办时核验来源并留下一次空快照证据（FM06），聊天清空后恢复任务据此核验（FM07）。

## Desktop 装配

Desktop 必须传入实际 PersonalStore、ChatGateway、卡片服务、当前授权检查、可信 AssistantIngressHost、原对话 SourceChannel 工厂、角色提示词与核心编排工具工厂、命令挂载授权及诊断上下文。Source 工厂收到所属 Runtime，用它绑定停止信号与真实 Outbox；宿主没有读取全局生产库或默认放行权限的路径。SourceChannel 必须按 OutboundMessage.id 幂等提交原对话消息；只有实际投递确认才能返回 sent。

已有角色配置作为默认值；运行时 `eval.model` 或 `executor.model` 设置了覆盖项时，按安装目录匹配提供方和模型，只使用对应角色为该提供方保存的配置。缺少凭据、未知提供方或不支持的推理强度明确失败。IM 正文校验通过必填 `validateImText` 接入共享实现。

角色模型改变后，在下一次请求协商时打开新模型并关闭旧模型；已经协商的请求保持原模型直到返回。只有 ModelBinding 完全一致才可移交 opaque continuation，跨提供方或配置时使用已有完整消息历史。更换模型不新建工单、不重做工具；新模型打不开时明确失败，不悄悄继续使用旧配置。

### 角色模型请求

模型选择与切换已归入现有模型模块。MR01–MR07 的状态图和实际资源证据见[模型选择与请求切换](../../model/model-selection.md)，Desktop 只传入对应角色的当前配置与授权检查。

`SuperAgentRuntimeServicesHost` 把本机模型目录与上述同一模型校验器接到 `RuntimeServices`。目录分别返回 orchestrator 和 worker 的真实本机默认配置，并标明未进行远端探测；它不泄露凭据、API 地址或私有选项。重试视图只读取当前实际运行会话的持久重试记录。部署检查、受限命令应用、重启、worker 原生与仓库指令仍是 Desktop 必须提供的实际端口。当前宿主只安装 Assistant Source，未安装的 GitHub/Feishu 读取会明确拒绝。

`DesktopWorkspaces` 暴露 runtime、submit、read、stop 和 shutdown。Assistant 的通知注册由原对话所有者完成；收到 Trigger 回执不能当作通知注册成功。任务面板无搜索时在同一 SQLite 快照里读取当前页与总数，按 `rowid` 降序分页并只解码本页记录；搜索路径保留原筛选行为。worker 会话定位按当前任务 ID 直接读取，复核会话身份、当前 assignment、活动状态、目录与取消。

## 验收

对应测试为 [BetaWorkspaceTest](../../../../app/desktop-superagent-host/test/BetaWorkspaceTest.kt)。测试从实际 SQLite、模型请求、文件和卡片结果验证 DH01–DH13，覆盖原对话 Outbox 回执、重启、跨工作区、撤权、取消尚未打开的运行时以及状态目录链接反例。正式 Desktop/Phone 入口装配和端到端验收另行完成，本文不把隔离宿主测试当作产品切换。
