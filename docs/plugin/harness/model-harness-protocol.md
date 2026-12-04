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

`extensions` 可省略。字段以实际选中的提供方为命名空间，当前支持 `deepseek`。例如：

```json
{"extensions":{"deepseek":{"thinking":{"type":"enabled"},"max_tokens":1024}}}
```

DeepSeek 支持 `thinking`、`reasoning_effort`、`max_tokens`、`top_p`、`stop`、`response_format` 和 `stream_options`。请求中明确给出的字段覆盖该角色已保存的同名选项。

DeepSeek 的思考模型在工具轮次中可能返回 `message.continuation`；调用方在相同提供方和模型的下一轮原样回传此对象，仅用 `message.content` 展示正文。角色的凭据留在宿主。工具列表、消息、地址、认证和传输控制字段由协议拥有。

## 错误

未知协议版本、角色、扩展作用域、不合法的工具声明或结果关联会收到 HTTP 400。带有应用请求头但缺少授权头时返回 401，授权错误返回 403，请求过大返回 413。暂时的连接故障或容量不足可重试。调用方保留已执行工具的结果，恢复时按原调用 ID 回传。
