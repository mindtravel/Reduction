# 在手机上听歌、找外卖

在 Android 上启用 Mika 后，对 Reduction 说「网易云继续播放」「暂停网易云」或「在美团找牛肉面」。音乐优先在后台操作，遇到需要切换界面的步骤就请你接手。找外卖时只看店铺、菜品和价格，选规格、加购、提交和支付由你在手机完成。收到任务编号只说明 Mika 接单了，等结果回来再核对播放状态或搜索结果。

## 手机任务

```mermaid
stateDiagram-v2
  state "准备" as Ready
  state "已接单" as Queued
  state "等待本人" as User
  state "收到结果" as Result
  state "未执行" as Rejected
  [*] --> Ready
  Ready --> Queued: MK01 播放网易云
  Ready --> Queued: MK02 暂停网易云
  Ready --> Queued: MK03 美团查找
  Ready --> Rejected: MK04 拒绝越界参数
  Queued --> Result: MK05 读取完成回执
  Queued --> User: MK06 需要本人处理
  Queued --> Rejected: MK07 任务失败
  User --> [*]
  Rejected --> [*]
  Result --> [*]
```

MK01–03 检查本机任务接口实际收到的目标和任务号。MK04 检查没有发出网络请求。MK05–07 用原编号核对结果、等待状态和错误码。结果来自 Mika，真机另核对曲目进度和购物车是否保持原样。

在已有 `mika_phone_task` 中任选 `netease_play`、`netease_pause` 或 `meituan_search` 作为 action。只在点歌或搜索时传 query，不能混用通用 goal。查询、重试、停用和取消沿用原协议。

[Mika 的手机任务接口](https://github.com/wangzan101/Mika/blob/v0.1.50/docs/computer.md)接收文字目标，具体点击由 Mika 决定。Reduction 没有逐次批准点击的接口。通用任务和后续补充仍可描述其他操作，文字检查无法证明不会误点。这里不提供自动下单或支付动作。
