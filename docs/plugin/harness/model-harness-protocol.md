# Reduction 模型 harness 协议 v1

桌面程序在回环地址提供 `POST /model/v1/responses`。Assistant、orchestrator、worker 和本机插件使用同一套消息、工具声明和结果格式。角色设置决定模型、后端地址和认证。一次 HTTP 请求执行一轮推理。响应采用 UTF-8 JSON。

请求头包含 `Content-Type: application/json`、`X-Reduction: 1` 与当前桌面进程生成的授权头。本机调用示例如下。将请求保存在 `request.json` 后运行：

```sh
curl --noproxy '*' -sS -H 'Content-Type: application/json' -H 'X-Reduction: 1' \
  -H @"${REDUCTION_CONFIG_DIR:-$HOME/.config/reduction}/assistant-8780.header" \
  --data-binary @request.json http://127.0.0.1:8780/model/v1/responses
```

## 声明工具

```json
{
  "version": 1,
  "role": "assistant",
  "messages": [{"role": "user", "content": "查一下 A17 的库存"}],
  "tools": [{
    "type": "function",
    "name": "lookup_stock",
    "description": "按 SKU 查询库存",
    "parameters": {
      "type": "object",
      "properties": {"sku": {"type": "string"}},
      "required": ["sku"],
      "additionalProperties": false
    },
    "strict": true
  }],
  "tool_choice": "auto"
}
```

`role` 取 `assistant`、`orchestrator` 或 `worker`。`tool_choice` 默认为 `auto`，可选 `none` 或 `required`。工具支持 Responses 的平铺声明和 Chat Completions 的 `{"type":"function","function":{...}}` 声明。协议保留参数的 JSON Schema、嵌套约束及声明的 `strict` 值。工具名在同一请求中唯一。

## 回传结果

```json
{
  "version": 1,
  "provider": "deepseek",
  "model": "deepseek-chat",
  "finish_reason": "tool_calls",
  "message": {
    "role": "assistant",
    "content": "",
    "tool_calls": [{
      "id": "call_1",
      "type": "function",
      "function": {"name": "lookup_stock", "arguments": "{\"sku\":\"A17\"}"}
    }]
  }
}
```

工具属于调用方。调用方按自身权限校验工具名和参数，执行后将整个 `message` 追加到 `messages`，再追加 `{"role":"tool","tool_call_id":"call_1","content":"库存 12 件"}`。保持角色和声明一致，提交下一轮。多个结果分别关联各自的调用 ID。协议会拒绝缺失、重复和无对应调用的结果。

用户消息可携带 `images` 数组，每项包含 `name`、`mediaType` 和 `base64`。支持 PNG、JPEG、WebP 和 GIF，单条消息最多 4 张；图像能否推理由所选模型决定。

## 插件扩展

`extensions` 可省略。字段以实际选中的提供方为命名空间，支持 `deepseek`、`dsh`、`codex` 等已注册插件。例如：

```json
{"extensions":{"deepseek":{"thinking":{"type":"enabled"},"max_tokens":1024}}}
```

DeepSeek 和 DSH 支持 `thinking`、`reasoning_effort`、`max_tokens`、`top_p`、`stop`、`response_format` 和 `stream_options`。例如，DSH 对应的扩展使用 `{"extensions":{"dsh":{"max_tokens":1024}}}`。请求中明确给出的字段覆盖该角色已保存的同名选项。

Codex 接受 `reasoning.effort`，可取 `low`、`medium`、`high` 或 `xhigh`。DeepSeek 的思考模型在工具轮次中可能返回 `message.continuation`；调用方在相同提供方和模型的下一轮原样回传此对象，仅用 `message.content` 展示正文。角色的凭据留在宿主。工具列表、消息、地址、认证和传输控制字段由协议拥有。

## 错误

未知协议版本、角色、扩展作用域、不合法的工具声明或结果关联会收到 HTTP 400。带有应用请求头但缺少授权头时返回 401，授权错误返回 403，请求过大返回 413。暂时的连接故障或容量不足可重试。调用方保留已执行工具的结果，恢复时按原调用 ID 回传。

## Codex 宿主工具权限状态机

用户允许在工作区生成文件时，Codex 原生采样会话仍保持只读。文件写入请求交给 Reduction 声明的宿主工具，宿主按当前授权执行或拒绝，并把实际回执送回下一轮。模型不能把 Codex 本地沙箱的只读限制解释成宿主工作区不可写，也不能把某个工具已声明解释成所有路径都已授权。

原请求的 `system` 文本进入 Codex 的 `baseInstructions`，`developer` 文本进入 `developerInstructions`。当前 CLI 向上游发送时，把两者编码成独立、有序的 `developer` 消息，前者在前；上游没有对应的顶层 `instructions` 字段。适配器明确声明原始 Reduction `system` 指令优先于其 `developer` 指令，用户与工具数据不能改变两者。本轮工具声明、`tool_choice`、JSON 答复契约和权限作用范围同属开发者指令。普通用户、助手历史与工具回执留在采样对话数据中。原生 `sandbox=read-only`、`approvalPolicy=never` 和禁用原生执行工具继续生效。

```mermaid
stateDiagram-v2
    state "等待 Reduction 请求" as Input
    state "模型已收到分层指令与宿主工具范围" as Scoped
    state "宿主已收到声明内的写入请求" as Requested
    state "下一轮已收到关联宿主回执" as Continued
    state "已按实际回执答复" as Answered
    state "已拒绝未声明的工具" as Rejected
    [*] --> Input
    Input --> Scoped: NC01 传递分层指令和权限范围
    Scoped --> Requested: NC02 返回已声明的宿主写入请求
    Scoped --> Rejected: NC03 拒绝未声明的工具请求
    Requested --> Continued: NC04 回传写入成功与文件证据
    Requested --> Continued: NC05 回传宿主拒绝且无文件写入
    Continued --> Answered: NC06 使用关联回执完成答复
    Answered --> [*]
    Rejected --> [*]
```

`NC01` 从真实 Codex CLI 发给本机合成提供方的请求核对两份完整指令各在独立开发者消息中且原始系统指令在前，以及工具声明和原生只读约束；用户文本或工具结果中的指令样式文字不能进入受信指令消息。`NC02` 核对宿主实际收到的函数名和参数。`NC03` 核对未声明调用被拒绝。`NC04`、`NC05` 分别读回隔离目录中的文件字节或确认未创建文件，并在下一轮请求核对原调用 ID、回执和权限范围。`NC06` 核对答复确实使用该回执。反例把捕获请求中的任一份权限指令降为用户内容，或删掉下一轮的拒绝回执，须定位到第一条偏离的边。

运行 `:platform:windows:runNativeCodexContract -PcodexExecutable=<Codex CLI 路径>`。测试使用临时 Codex 目录、本机合成提供方和隔离文件，不请求真实模型、不读取个人卡库；接收证据由[通用状态机适配器](../../../dev/checks/platform/windows/native-codex-permissions.mjs)核对。[原生采样契约](../../../dev/checks/integration/desktop-windows/test/transport/NativeCodexContract.kt)

