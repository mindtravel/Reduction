# 手机与电脑的工作区工具协议

手机连上已配对的电脑后，会在每一话轮开始时问电脑：“这一轮你能给手机哪些工作区工具？”电脑把自己实际注册的 `send_request` 和 `read_result` 声明发回来，手机按版本和形状逐项核对，再决定是否把这几个工具交给模型。用户发消息时，手机带着同一版本号和绑定令牌调用电脑，电脑在真正的提交边界复核原文和授权。

这套内层协议现在是 `superagent-assistant-v2`，和它配套的还有外层 `workspace-control-v1`。两者要一起看：外层负责配对、加密、授权和传输；内层负责工作区工具长什么样。手机或电脑只要有一端的工作区工具形状变了，就必须同时改内层版本号，否则两端会各自说“我是对的”，用户却每条消息都失败。

## 双方交换什么

手机发起一次工作区目录请求时，带上外层 `protocol`、内层 `workspaceProtocol`、话轮号、配对凭据，以及（可选）已保存原消息的身份。电脑返回：

- `workspaceProtocol`：电脑当前的内层版本；
- `workspaceTools`：电脑实际注册的工具声明，当前是 `send_request` 和 `read_result`；
- `scope`：这一轮目录的绑定令牌，随后的调用必须原样带回；
- `authorizationScope`：工作区授权的版本；
- `extensions`、`apiModels` 等：电脑自己的对话扩展和可用模型。

手机发 `call` 时再带一次 `workspaceProtocol` 和 `scope`，并附上工具名、参数和原消息身份。电脑回执里也带 `workspaceProtocol`，手机再核对一次，避免把半路的旧回执当成当前结果。

当前内层形状固定为：

| 工具 | 参数 | 必填 |
| --- | --- | --- |
| `send_request` | `project`、`attachments` | `project` |
| `read_result` | `project`、`query`、`reference` | `project` |

`attachments` 是数组，每一项只有 `name` 和 `text`，两项都必填。`reference` 是对象，字段为 `harnessId`、`workspaceId`、`workspaceIdentity`、`resource`，四项都必填。这个形状只写在一个地方：`runtime/api` 里的 `WorkspaceAssistantProtocol`。手机和电脑都从那里取值，再校验收到的声明。

## 版本不匹配时

```mermaid
stateDiagram-v2
  state "手机请求工作区目录" as Requesting
  state "工具可用" as Usable
  state "提示更新配对两端" as Update
  [*] --> Requesting
  Requesting --> Usable: PWP01 版本相同且工具声明匹配
  Requesting --> Update: PWP02 手机比电脑旧
  Requesting --> Update: PWP03 手机比电脑新
  Requesting --> Update: PWP04 版本相同但工具声明不匹配
  Usable --> [*]
  Update --> [*]
```

| 边 | 发生什么 | 用户看到 |
| --- | --- | --- |
| PWP01 | 两端内层版本相同，目录、工具声明和附件形状都匹配，手机取得 `scope`，调用成功。 | 助手正常使用工作区，能提交原消息、读取结果。 |
| PWP02 | 手机版本低于电脑。手机带着旧版本请求目录，电脑发现版本不同，直接拒绝。 | 手机显示电脑回执里的「工作区协议不兼容，请更新配对两端」。 |
| PWP03 | 手机版本高于电脑。手机带着新版本请求目录，旧电脑只认自己的旧版本，拒绝请求。 | 手机显示旧电脑回执里的「工作区协议不兼容，请更新配对两端」。若旧电脑仍然返回目录，手机自己会显示「电脑返回了旧版工作区目录，请更新配对两端」。 |
| PWP04 | 两端版本号相同，但工具声明形状不同（例如一方说 `send_request` 只有 `project`，另一方多了 `attachments`）。 | 新构建不会进入这条边，因为形状摘要校验会先阻止合并。已经装在用户设备上的旧组合仍可能显示内部校验信息，例如 1.0.161 手机配 1.0.163 电脑时的「工作区工具不能接收原文、来源身份或旧工单字段」；这两端已经发出去，我们改不了，只能靠升级其中一端恢复。 |

PWP02 和 PWP03 都落在同一条“请更新配对两端”的提示上，但触发方向不同：PWP02 是电脑发现手机太旧，PWP03 是手机（或旧电脑）发现对方不是自己认识的版本。两个方向都不会把内部字段校验信息当成给用户看的解释。

## 为什么版本号必须和形状一起改

只改工具声明、不改版本号时，两端会先通过版本检查，再在字段集合上打架。2026-12-06 的事故就是这样：`send_request` 从 `{project}` 变成 `{project, attachments}`，两端声明都更新了，但内层版本仍是 `superagent-assistant-v1`。于是 1.0.161 手机和 1.0.163 电脑都能说“我们的版本一样”，随后每条消息都在字段校验处失败，用户看到的是内部错误，而不是“请更新”。

`runtime/api` 里的 `SHAPE_DIGEST` 把当前形状钉住：工具名、每个工具的参数集合、必填列表、附件项字段和结果引用字段都参与摘要。改动其中任何一项而不更新摘要，`runtime/api` 的测试就会失败，并提示同时修改 `PROTOCOL` 和摘要，再更新本文。这样“形状变了、版本没变”就不能合入。

## 接线

生产入口是电脑侧的 `app/desktop-host/src/pairing/PhoneAssistantEndpoint.kt` 和手机侧的 `platform/android/src/sync/PhoneWorkspaceControl.kt`、`platform/android/src/sync/PhoneAssistantTool.kt`。两端都用 `runtime/api/src/workflow/WorkspaceAssistantProtocol.kt` 里的字段集合和必填列表校验声明，不再各写一份。
