# 在手机上听歌、找外卖

在 Android 上启用 Mika 后，对 Reduction 说「网易云继续播放」「暂停网易云」或「在美团找牛肉面」。Reduction 把这句话作为目标交给手机上的 Mika，具体怎么操作由 Mika 决定。需要切换界面或本人确认的步骤请你接手；选规格、加购、提交和支付由你在手机完成。收到任务编号只说明 Mika 接单了，等结果回来再核对播放状态或搜索结果。

## 手机任务

```mermaid
stateDiagram-v2
  state "准备" as Ready
  state "已接单" as Queued
  state "等待本人" as User
  state "收到结果" as Result
  state "未执行" as Rejected
  state "请求被拒" as Denied
  [*] --> Ready
  Ready --> Queued: MK01 播放网易云
  Ready --> Queued: MK02 暂停网易云
  Ready --> Queued: MK03 美团查找
  Ready --> Rejected: MK04 拒绝越界参数
  Queued --> Result: MK05 读取完成回执
  Queued --> User: MK06 需要本人处理
  Queued --> Rejected: MK07 任务失败
  Queued --> Denied: MK08 取消被拒
  Queued --> Denied: MK09 补充指令被拒
  User --> [*]
  Rejected --> [*]
  Result --> [*]
  Denied --> [*]
```

MK01–03 都通过同一个提交调用把目标文字交给本机任务接口，检查实际收到的目标和任务号。MK04 检查没有发出网络请求。MK05–07 用原编号核对结果、等待状态和错误码。MK08–09 检查 Mika 对取消或补充指令返回 `accepted=false` 时，工具结果是失败，Mika 给的原因原样交给模型，不能报告已经停止或已经补充。结果来自 Mika，真机另核对曲目进度和购物车是否保持原样。

在 `mika_phone_task` 里直接写清目标，例如「播放网易云音乐里的晴天并核实播放状态和进度」。查询、回答、补充指令和取消沿用同一套参数。不按应用或关键词另设专用动作，也不靠文字匹配判断意图或是否在下单。电脑和手机两端共用同一份工具声明与回执判定，只各自负责把调用送到 Mika。

[Mika 的手机任务接口](https://github.com/wangzan101/Mika/blob/v0.1.50/docs/computer.md)接收文字目标，具体点击由 Mika 决定。Reduction 没有逐次批准点击的接口，文字无法证明不会误点；需要本人确认的步骤和付款由 Mika 留在手机上交给你处理。
