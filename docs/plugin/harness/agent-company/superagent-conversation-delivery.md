# SuperAgent 原对话交付

工作区的结果直接写进桌面对话，随个人库同步到手机；手机没念过的念一次。旧的手机补收桥 `SuperAgentConversationDelivery`（要约、设备回执、Core 回填）已经删除，见 [Super-agent beta：手机接入](../superagent-beta.md#手机接入一个对话已实现)。

## 完整报告

用户要求把完整报告一次发回桌面对话时，编排者用一次 `orchestrator_reply` 提交 `purpose=result` 和工单 ID。宿主默认展示已就绪的原报告，口播使用独立的短说明。用户明确要求简报时可传 `full_report=false` 并提供简短说明。Core 核验结果已就绪并保存短回执。

展示前，宿主复核当前工作区、卡库、来源对话和设备授权，按引用读取同一版本的报告。正文摘要变化或权限撤销会阻止写入。如果进程在写入后重启，同一交付 ID 的历史回读用于确认已保存的消息。其他来源的 IM 字数约束仍由各自的通道执行。

## 任务结果摘要与播报

用户用文字或语音交付任务后，主会话通过 `orchestrator_reply` 发回结果。默认的桌面结果在同一条对话记录中保存完整报告正文和独立的口播摘要。Assistant 根据已保存的用户原话和报告正文生成摘要。摘要服务不可用时，使用报告中的短摘录口播。助手已经自己说明交付的受理回执只记送达、不再进入对话；普通答复、待用户处理的消息和未受理的回执按原文交付。

```mermaid
stateDiagram-v2
  state "Core 回复已排队" as Queued
  state "摘要已准备" as Prepared
  state "原文已准备" as Original
  state "原设备已保存" as Saved
  state "播报已提交" as Spoken
  [*] --> Queued
  Queued --> Prepared: CX01 生成任务结果摘要
  Queued --> Original: CX02 使用原始回复
  Prepared --> Saved: CX03 回读原设备历史
  Original --> Saved: CX04 回读原始回复
  Saved --> Spoken: CX05 首次按设置播报
  Saved --> Saved: CX06 镜像或重送保持静音
  Spoken --> Spoken: CX07 重送不重复播报
```

CX01 从实际模型请求核对用户原话和完整报告。CX02 核对普通答复与摘要失败后的原文保留。CX03–CX04 从设备历史分别回读报告正文和口播字段。CX05–CX07 用交付 ID 核对合成输入、PCM 输出和重送、镜像后的调用计数。摘要请求在交付授权锁外执行，设备保存前沿用工作区、设备和清空时间校验。CX05 遇到正在说话、录音或语音对话时先记待播，结束后再补播，见下一节。

## 任务结果播报时机

用户戴着耳机等后台任务的结果，结果写入对话时可能正在听另一段回复、正在按住说话或正在语音对话。以前这时播报被跳过，之后不再出声。现在结果先记为待播，等正在进行的说话、录音或语音对话结束后补播一次；正忙期间到达的多条结果按到达顺序合成一段，只播一次。待播期间用户取消任务或清空历史，就不再播。普通聊天回复不走这条路径，只在任务结果上生效。

```mermaid
stateDiagram-v2
  state "空闲" as Idle
  state "正忙" as Busy
  state "待播" as Pending
  state "已取消或清空历史" as Dropped
  [*] --> Idle
  Idle --> Busy: CX12 开始播报、录音或空闲结果立即播出
  Busy --> Idle: CX13 播报或录音结束，没有待播
  Busy --> Pending: CX08 结果到达时正忙，记为待播
  Pending --> Pending: CX11 后续结果按到达顺序并入待播
  Pending --> Busy: CX09 空闲后补播一次
  Pending --> Dropped: CX10 待播期间取消任务或清空历史，不播
  Dropped --> [*]
```

| 编号 | 实际证据 |
| --- | --- |
| CX12 | 空闲时任务结果到达，立即合成并开始一次播放；普通播报或开始录音进入正忙，期间没有任务结果被合成 |
| CX13 | 当前播报结束或录音释放后没有待播，回到空闲；播放器完成回调和宿主活动释放都实际观察 |
| CX08 | 正在播放或录音时任务结果到达，当前播放器尚未结束前没有新的合成和播放 |
| CX09 | 挡住播报的播放、录音或语音对话结束后，待播文本恰好合成并播放一次，随后回到空闲 |
| CX10 | 待播期间调用取消（停止播报或中断对话）或清空历史后，待播文本不再合成和播放；反例核对播放次数为零 |
| CX11 | 正忙期间连续到达两条结果，按到达顺序合成在同一段待播文本里，只开始一次播放 |

验证入口在 `plugin/standard/voice/test/TaskResultSpeechTest.kt`，通过 `dev/checks/plugin/standard/voice/task-result-speech.mjs` 读取本图核对所有边；`plugin/standard/chat/test/history/PointerContextTest.kt` 核对清空历史会丢弃待播。

## 工单摘要中的卡片入口

执行者交回一张卡后，用户在回复下面直接点卡名打开它，不用先展开全文。多张卡按交付顺序列出。下方卡片链接由软件按回复记录的 `cards` 字段画出：任务结果取该任务核对过的成品卡片，其他回复只取本轮工具回执确认搬运或写入过的卡片（查卡、读卡不算），两者按稳定 ID 去重；正文里的链接不再是来源。同一张卡只出现一次。口播仍读原口播稿。

```mermaid
stateDiagram-v2
    state "已核实报告" as Report
    state "摘要含入口" as Linked
    state "仅显示原答复" as Plain
    state "已打开原卡" as Open
    [*] --> Report
    Report --> Linked: LK01 本轮读到已核实卡片
    Report --> Plain: LK02 无可用卡片
    Linked --> Linked: LK03 重载对话
    Linked --> Open: LK04 点击卡名
    Linked --> Linked: LK05 卡片已删除
    Plain --> [*]
    Open --> [*]
```

- LK01 原先主会话改写摘要后只剩卡名或路径。宿主把唯一的卡片 ID 绑定到报告和投递消息，在本轮输出时按实际读取的消息取回核对过的成品卡片，与这一轮改动卡片的工具回执合并去重，写入回复记录；对话页和桌宠读同一份。
- LK02 没有交付卡、授权失效或目标不可用时，不从文本推断地址。普通聊天和后续答复不继承上一次交付。不能唯一核实的同名交付物请执行者重新确认。
- LK03–LK05 刷新后仍按 ID 打开原卡。改名后显示当前内容，已删除时提示无法定位，不能跳到同名新卡。
