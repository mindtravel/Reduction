# 手机控制请求的重试（已移除）

手机不再借电脑的模型回答，在线时的模型往返（`api-start/read/close`）和它的丢回执重试已经删除。电脑在线时手机只把消息存进个人库并同步，回答由电脑写进同一个对话。见 [Super-agent beta：手机接入](../../plugin/harness/superagent-beta.md#手机接入一个对话已实现)。

中转返回 502、503、504 时，同步和任务请求仍按网络失败处理（`PhoneRelayClient`），在下一次同步时重试。
