# 桌宠说话与截屏

默认长按桌宠，等到录音提示后再说话。松手发送，上滑取消，横向滑动附带截屏。附图需要在识别成功后通过系统授权，截取的是授权结束时可见的屏幕。单独截屏仍从侧边拉出的菜单选择，授权取得图片后直接发送。曾主动设置长按菜单或打开卡片的用户沿用选择。

## 长按录音

```mermaid
stateDiagram-v2
    state "空闲" as idle
    state "请求录音" as starting
    state "按住说话" as speaking
    state "语音识别" as recognizing
    state "等待截屏授权" as capture
    [*] --> idle
    idle --> starting: PV01 长按
    starting --> idle: PV02 过早松手或启动失败
    starting --> speaking: PV03 收到录音开始
    speaking --> idle: PV04 上滑松手或触摸中断
    speaking --> recognizing: PV05 松开发送
    recognizing --> idle: PV06 发送纯语音或识别失败
    recognizing --> capture: PV07 已选择附图且识别成功
    idle --> capture: PV08 单独截屏
    capture --> idle: PV09 收到首帧后提交一次
    capture --> idle: PV10 授权取消、服务启动失败或无有效画面
    speaking --> speaking: PV11 忽略其他会话的通知
    recognizing --> recognizing: PV12 忽略迟到的录音开始或旧转写
    capture --> capture: PV13 忽略旧截屏回调
    speaking --> idle: PV14 录音中断或达到内存上限
```

只有该轮松手或菜单停止后才能接收同一 ID 的转写。麦克风释放不决定发送，取消只作用于该轮 ID。观察录音开始事件、同一会话的转写结果和最终保存的消息。取消时不能提交文本或图片。授权丢失时不降级为单独发送。重复回调和上一轮的结果不允许发给下一轮。

例如，上一轮的授权拒绝晚于下一轮录音开始时，新录音继续。当前轮在录音开始前松手，直接取消；如果松手后又收到同一轮的开始通知，仍等待识别，不再打开麦克风。录音服务只限制启动等待时间。录音内容按单段 64 MiB PCM 限制，超过时停止并提示，不会自动发送。

截屏授权和图片必须属于同一个请求。拒绝授权、无法启动前台服务、画面超时均恢复桌宠并清除待附图文字。旧请求迟到的授权、画面或销毁通知不能消费新请求。提交前先收回令牌，即使提交被拒绝也不重复提交。
