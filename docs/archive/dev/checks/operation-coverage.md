# 操作追溯覆盖盘点

| 入口 | 当前落点 | 待补证据 |
| --- | --- | --- |
| 聊天、语音 | Conversation、VoiceBridge 写 PersonalLog。发送、消息和结果共用 session。设置中的「清空聊天记录」需二次确认，清理本机聊天消息及个人日志中截止时刻以前、带行标识的聊天消息副本 | 私有录音、回看及动作行独立留存。单独删除录音及其他入口的操作关联仍待核对 |
| 桌面保存卡片 | `submitCardWrite` 每次调用均记录开始、结束、结果标签和 `sourceVersion`。日志操作号关联一次调用的两条记录；重试使用原写请求的操作号，从卡库读取同一回执。运行 `node dev/checks/platform/windows/storage-isolation.cjs --card-save-journal` 可核对拒绝、异常与重启读回 | 中断后仅有开始行的操作，完成情况未知 |
| 其他卡片、设置、PC 入口 | CardBridge、SettingsBridge、PcBridge，桌面端由 Main 分派 /bridge/ 请求 | 同一会话内多次操作的独立标识、执行结果 |
| 子代理 | AgentRuns 保存运行记录，AgentLedger 渲染卡片，AgentEventJournal 按 run/seq 读取回执和附件 | 与发起端操作、构建版本关联 |
| 文章、复习 | Web 界面 features/article、features/review | 渲染、复习写入及删除的端到端验证 |
| 桌面集成 | integrations/ZhihuTool.kt 的 read 使用公开页面或本机配置的 Cookie | 独立命令行和响应正文验证 |

Android 账本在 filesDir/personal-log/journal.jsonl，桌面在 data/personal-log/journal.jsonl。录音位于同目录 audio。PersonalLog 尝试设置 POSIX 目录 0700、文件 0600，Windows 上的有效访问权限取决于数据目录的 ACL。127 版在使用默认继承的隔离目录中清理日志后，原文件和替换文件具有相同的 DACL。部署时可用 Get-Acl 核对哪些本机用户或组有读取权。日志按行扫描，大范围查询会把匹配行放入返回结果。目前没有自动轮转。容量取决于日志行和录音总字节数。Windows 隔离测试覆盖 24 个会话、12,288 条消息和 96 条独立动作。显式清理截止点之前的 8,192 条消息后，进程重启读回 4,096 条消息、96 条动作和一条清理回执，保留行的原始字节摘要相同。127 版日志测试回执](../../../dev/verification/task363-retention/windows-acl-size-127.json)

桌面 data 是用户目录下的 .local/share/reduction。以下路径相对于各宿主数据目录。

| 数据或入口 | 文件或调用位置 | 留存与待核实项 |
| --- | --- | --- |
| 聊天记录与同步 | personal.sqlite3 保存消息及清除标记。chat_history.json 和 .cleared 是旧版导入来源，.context 是本机模型上下文 | 本机明确清空时，消息删除与待清理截止时间一起提交。日志改写失败会提示，重开时按已提交的截止时间补清 |
| 卡片、备忘、外观 | cards/、memos.json、appearance.json | 使用各自仓库，修改和删除的操作级归因待补 |
| 派工、计划 | agent-runs.json、agent-workflow.json、Windows native-agent-runs/ | 状态及回执持久化，事件账本附件可能含原图，保留期及 ACL 待核实 |
| 录音、回看、导出 | Android recordings/、cacheDir/tts_cache/；桌面 review-recordings/、exports/、captures/、tts_cache/ | 「清除音频缓存」处理朗读器生成的散列名 PCM 文件及其临时文件，设置页即时显示剩余容量。导出、截屏保留期仍待核实 |
| 桌面浏览器、桌宠、授权 | /events、/bridge/、/pet、/pet/interrupt、/pet/talk、/approve、/asr、/audio-done、/review/recording | Main.kt 绑定回环地址，尚无逐路由追溯验证 |
| Android 系统与更新 | AndroidBridge 分派，SystemBridge、UpdateBridge | 待验证更新失败、权限拒绝及重启后查询 |
| HTML 文档与渲染 | index.html、card-render.html、article/{builder,host,template}.html | 静态文档与运行入口需区分，导出文件生命周期待验证 |

建议在原账本中追加操作标识、构建指纹、阶段及受控结果枚举。数据引用沿用原数据所有者的权限和删除流程。轮转前应按设备实测每日写入量设置字节配额，按完整操作回收，并验证历史分段和录音同步删除。

聊天提交时确定 session，语音沿用 trace。消息和录音记录带有 line 或 file 引用。工具事件记录注册工具名和执行器给出的成功标志。账本的 sourceVersion 是构建输入清单的 SHA-256。清单包含 Android、桌面、共享应用、共享网页及构建脚本等输入，逐文件记录 SHA-256。旧行可以缺少 sourceVersion。[构建输入清单](../../../../platform/android/build.gradle.kts)

Android 和桌面在同一个提交入口写入 `chat.submitted`，之后的消息与完成、失败或取消沿用该次 session。空消息拒绝使用独立 session。运行 `node dev/checks/platform/windows/storage-isolation.cjs --chat-journal` 可用隔离宿主验证操作归属、重启后读回、凭据过滤和聊天历史清除。验证已封存桌面包时，从已核实的包清单读取 `sourceVersion`，通过 `REDUCTION_TEST_SOURCE_VERSION` 传入以核对版本完全一致。

用 Playwright 和 Chromium 运行 `--chat-journal --retention-ui`。隔离宿主先按同一消息 ID 实读聊天和 JSONL 正文，再通过设置清空并重开。用例还检查数据库提交失败、日志改写失败后的重开补清，以及动作行、截止后消息、手写卡片和两份 WAV。此验证针对本机明确清空；其他设备的历史衔接及录音删除需单独验证。

独立运行 `node dev/checks/platform/windows/storage-isolation.cjs --audio-cache` 验证缓存清理失败可重试、非缓存文件留存和重开后的容量。两个设置操作均使用合成资料。

共享卡片有单独的跨设备删除契约。「删除卡片」按稳定 ID 将选中卡移入本机回收站，配对端收到删除标记后也从活动目录移除，两个回收站各自保留恢复所需原件。运行 `node dev/checks/integration/pairing/paired-media-sync.mjs --card-delete-sync` 可在临时 Android API 35 和真实隔离桌面宿主验证：同名不同 ID 及无关卡继续可读，已删卡的活动附件链接失效，两端重开、重放删除前的密封请求并再次同步后，删除标记仍在。[双端正常入口回归](../../../../dev/checks/integration/pairing/card-delete-sync.mjs) · [存储层删除与恢复契约](../../../../data/test/personal/CardLifecycleTest.kt)

桌面命令行使用 JDK 17。从项目根目录执行：

```powershell
.\gradlew.bat :platform:windows:installDist
java --class-path "platform/windows/build/install/reduction/lib/*" dev/build/article/ZhihuRead.java https://zhuanlan.zhihu.com/p/2104561652888876670
```

命令复用 ZhihuTool 和桌面集成配置，限制为 HTTPS 专栏文章编号，关闭跳转。成功时执行既有工具的状态卡更新。退出码 0 表示提取正文，1 表示读取失败，2 表示地址错误。
