# 模型插件

在设置里给某个角色选「DeepSeek · API」「GPT · API」「GPT-6.2-Sol」或「GPT-Dot」时，选中的是模型目录里的一个条目。发出请求时，路由按这个条目所属的提供方找到对应的模型插件，由它打开会话。没装这个插件的设备会直接报「此设备未安装模型适配器」，不会悄悄换成别的模型。

一个厂商一个插件，放在 `plugin/model/<id>/`：

| 插件 | 负责的提供方 | 走的协议 | 需要宿主提供 |
| --- | --- | --- | --- |
| `deepseek` | `deepseek`、`dsh`，以及只声明 `completions` 适配器的外装模型 | Chat Completions | 无；宿主可以共用一个 HTTP 客户端 |
| `chatgpt` | `chatgpt`（直连 API）、`codex`（经 Codex 的托管型号） | Chat Completions、Responses | `codex` 需要宿主的 Codex 通道 |
| `chatgpt-dot` | `gpt-dot` | 带工具租约的 Responses | 宿主的 Dot 通道 |

```mermaid
flowchart LR
  R[角色选中的目录条目] ==> G[RoutingChatGateway]
  G ==> D[deepseek]
  G ==> C[chatgpt]
  G ==> T[chatgpt-dot]
  D & C & T -.共用.-> S[plugin/model/support<br/>协议实现]
```

协议本身只有一份实现，在 `plugin/model/support`：Chat Completions 的会话与流解析、Responses 的会话与流解码。插件只说明自己负责哪些提供方、各用哪种协议、需要宿主的哪条通道。`dsh` 目前由 `deepseek` 插件代管，待 DSH 作为 Harness 落位后再迁走。

## 约定

- 契约是 `runtime/model/src/ModelPlugin.kt` 的 `ModelPlugin`，与工具插件一样经 `META-INF/services` 登记、由 `Plugins.discover` 发现。
- 宿主通过 `ModelTransports` 把 Codex、Dot 通道交给插件；通道缺失时插件对该提供方返回空，路由据此报未安装。
- 插件还回答三件与厂商有关的事：角色可选的思考强度（`reasoningEfforts`）、保存前的参数校验（`validateOptions`）、请求必须携带且由中继宿主核对的固定说明（`hostInstructions`）。提供网页搜索的插件实现 `search`。
- `plugin/model/*` 只依赖 `runtime/model` 及更底层模块，不依赖 `runtime/chat`、`runtime/lifecycle` 或任何 Harness；测试可以用 `runtime/chat` 驱动真实轮次。
- 路由、诊断观察和角色模型选择在 `runtime/model`，不含厂商名。

## 新增一个厂商

1. 建 `plugin/model/<id>/`，实现 `ModelPlugin`，登记到 `META-INF/services`。
2. 在 `dev/release/config/model-plugins.json` 加提供方和型号。
3. 两个宿主各加一行 `runtimeOnly`，并在 `dev/release/config/products.json` 对应产品下登记。宿主源码不引用插件的类。
