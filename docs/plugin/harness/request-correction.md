# 赶在派工前撤回上一条

你交代一件事，又说「忽略上一条」。即使第一条还在等模型回答，旧回答回来也不能建单。已经建单但还在排队的任务按原来的停止流程收尾，执行者不会收到它。新发一句「还有多久」不影响原任务。

## 连续说两句话

第一句还在等回答时，第二句已经保存。回复仍然排队，明确撤回要先交给正在工作的宿主。只有排在前面的原消息 ID 与工单来源一致才提前处理。轮到第二句答复时按原消息 ID 去重。

```mermaid
stateDiagram-v2
  state "前一句正在处理" as Busy
  state "已收到撤回" as Marked
  state "没有派工" as Clear
  [*] --> Busy
  Busy --> Marked: CQ01 首轮未返回时收到改口
  Marked --> Clear: CQ02 处理迟到的派单决定
  Clear --> [*]
```

原先在 CQ01 处就会偏离。聊天队列等第一轮回复结束才把改口送给宿主。回放用真实聊天入口暂停第一轮，先查两条用户输入已入库，再放行派单。查完工具回执和第二轮答复后，仍须零工单。

## 撤回与派工

```mermaid
stateDiagram-v2
  state "等待输入" as Ready
  state "等待决定" as Pending
  state "撤回已保存" as Withdrawn
  state "已排队" as Queued
  state "没有工单" as Refused
  state "已停止" as Stopped
  state "执行者已接收" as Running
  [*] --> Ready
  Ready --> Pending: RC01 收到请求
  Pending --> Withdrawn: RC02 同对话明确撤回上一条
  Withdrawn --> Refused: RC03 拒绝过期决定
  Pending --> Queued: RC04 建单等待执行
  Queued --> Stopped: RC05 启动前收到撤回
  Pending --> Pending: RC06 无关追问或其他对话
  Queued --> Running: RC07 未撤回时正常启动
  Refused --> [*]
  Stopped --> [*]
  Running --> [*]
```

HF02 的第一处偏离是 RC03。旧路径在后续输入到达约 26 秒后仍建单，又过约 2 秒开始执行。用例分别检查实际 SQLite 工单数、决定、启动回调次数和停止状态，重复收取同一条消息不改变结果。

只在 Beta 主对话接收本人原始输入时处理。每条消息有自己的线程，关联依据是同一库、同一工作区绑定、同一对话、同一发送者的紧邻请求。只处理指向上一条的完整撤回指令。带附件、同时间多条、转述、疑问、条件句、超过两分钟或目标不确定的情况仍交给原有对话流程判断。这里不推测模糊指代，也不根据单个关键词撤回。

撤回标记与新消息一起提交。旧决定通过既有建单事务复核。已有工单走原有停止流程，启动前读回工单及当前执行尝试，等待准备目录或读取原文的过程中也要重新检查。已经执行的外部操作不能靠停止回滚。
