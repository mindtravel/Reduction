# 只改卡片中选中的字

在演示卡里选中「主助手」，输入「换成总协调」。手机和电脑都只把这段文字和修改要求交给当前配置的对话模型。结果是候选文字。选区是否还有效由编辑器判断。切页、取消或离开后即使答案迟到也不能替你保存。

## 改字请求

```mermaid
stateDiagram-v2
  state "已选中" as Selected
  state "等待候选" as Waiting
  state "收到候选" as Returned
  state "保留原文" as Failed
  state "释放" as Released
  [*] --> Selected
  Selected --> Waiting: RW01 申请改字
  Waiting --> Returned: RW03 收到候选文字
  Waiting --> Failed: RW04 拒绝无效结果
  Waiting --> Released: RW05 取消等待
  Returned --> Released: RW06 取用后释放
  Failed --> Released: RW07 失败后释放
  Released --> [*]
```

宿主复用 PDF 翻译的后台队列，每个任务各自拥有模型会话和取消信号。RW01 核对请求仅含选区和要求，不带工具或会话历史。两者均为非空文本，分别最多 1024 字符。任务完成时宿主只发出一次带任务编号的结果事件，前端共用等待函数等这个事件，不轮询；九十秒没有结果就按 RW04 明确失败并释放。RW03 只接受单个 text 字段。RW04 包括无配置、服务错误、格式不符和等待超时，仅返回不含正文的错误。RW05–07 核对任务不可再取、模型会话已关闭。遗失连接的任务十分钟后释放。

验证时用隔离模型运行 `./gradlew :app:desktop-host:test --tests '*CardRewriteTest'`。可设置 `REDUCTION_REWRITE_TRACE` 指向临时文件，再运行 `node dev/checks/plugin/standard/cards/slide-ai.mjs <临时文件>` 核对状态图。
