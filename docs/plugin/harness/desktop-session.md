# 继续电脑上那一条对话

你在手机说「继续刚才选中的 Codex 对话」。Reduction 先核对你选的应用、账号、项目和具体对话。输了一半的文字仍留在原处。换了会话、程序重启、控件读不到或消息还没处理完，都会停下来。即使只打开一个窗口，也需要你选定会话。不会把这条指令转交另一个新开的命令行任务。

## 接续一次

```mermaid
stateDiagram-v2
  state "等待选择" as Ready
  state "已选定" as Selected
  state "停止" as Stopped
  state "已接收" as Received
  state "待核对" as Unknown
  [*] --> Ready
  Ready --> Selected: DS01 本人选中唯一会话
  Ready --> Stopped: DS02 缺少选择或身份不完整
  Selected --> Stopped: DS03 窗口或会话已变化
  Selected --> Stopped: DS04 有草稿或正在处理
  Selected --> Stopped: DS05 无法核对或不支持条件投递
  Selected --> Received: DS06 原会话返回本次接收凭据
  Selected --> Unknown: DS07 回执丢失或不匹配
  Received --> Stopped: DS08 重复请求未投递
  Stopped --> [*]
  Unknown --> [*]
```

DS01–02 核对本机可信选择结果中的窗口、进程出生时间、应用、账户、项目和线程标识，标题相同不能代替线程标识。DS03–05 在下发前重新观察并核对编辑框身份、草稿状态与忙碌状态。发送端还必须在提交时原子复核以上条件，不能只靠两次独立的键鼠操作。DS06 核对应用确认的请求、线程和运行标识，收到消息只代表已接单。DS07–08 检查实际调用次数，回执未知只允许按原请求查证。单次选择一经使用即失效，跨进程恢复由工单保存原请求编号，不能为不确定的投递重新生成请求。

## 本机边界

- [Codex App Server](https://developers.openai.com/codex/app-server/) 提供 thread/resume 和 turn/start。需要从用户选定的桌面会话取得可信线程标识和可写状态。CLI 进程、相同标题、可恢复的历史记录都不能证明这一点。
- [Antigravity ACP](https://antigravity.google/docs/ide/extensions/acp/) 不能恢复桌面应用或 IDE 保存的会话。保留桌面选定流程，缺少可靠的会话证据时停止。
- 在本机只读取 [Cua Driver](https://github.com/trycua/cua) 工具声明和进程元数据。0.73.7 的 type_text 可以指定 PID、窗口和控件，不能同时确认线程、无草稿、空闲和接收凭据。当前只报告能力缺口，不读取对话、不截图、不点击或自动切前台。Windows 的 Codex 应用程序可能名为 ChatGPT.exe，要区分 OpenAI.Codex 安装包和命令行进程。
- 真实投递暂不启用。单测用隔离的应用端验证比较后提交、丢失响应、误投防护和一次性选择等行为。显式提供本机驱动路径时，用例只执行 describe。
