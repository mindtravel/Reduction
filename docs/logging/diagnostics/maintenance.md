# 本机诊断日志维护

用户遇到对话中断、工具失败或重启后结果缺失时，可以按原消息找到对应追踪，检查实际请求、执行、输出、业务回执和原对话保存结果。诊断不会替代业务账本，也不会重新执行已记录的操作。

统一格式、事件目录、入口覆盖和完整性规则已经收拢到[诊断事件与完整性规范](README.md)。本文只说明组件位置、读取与维护边界，字段和状态机以统一规范及同版本可执行目录为准。

## 实现位置

| 职责 | 入口 |
| --- | --- |
| 共享组件 | [shared/diagnostics](../../../logging/diagnostics/README.md)；Kotlin/JVM 17，Android 与桌面共用 |
| 事件和字段契约 | [DiagnosticContract.kt](../../../logging/diagnostics/src/DiagnosticContract.kt)，未知或非法事实保留并产生缺口 |
| 存储、脱敏、分段采集 | [DiagnosticLog.kt](../../../logging/diagnostics/src/DiagnosticLog.kt)、[DiagnosticTextCapture.kt](../../../logging/diagnostics/src/DiagnosticTextCapture.kt) |
| 完整性核验 | [DiagnosticVerifier.kt](../../../logging/diagnostics/src/DiagnosticVerifier.kt)，核验器只读业务所有者返回的独立证据 |
| 模型入口 | [DiagnosticChatGateway.kt](../../../runtime/assembly/src/model/chat/DiagnosticChatGateway.kt)，保存实际装配结果和传输观察 |
| 会话入口 | [Conversation.kt](../../../plugin/standard/chat/src/conversation/Conversation.kt)，原消息、附件、回复和交付关联 |
| 工具与副作用 | [ToolRegistry.kt](../../../runtime/assembly/src/tools/ToolRegistry.kt)、[StaffCallAudit.kt](../../../plugin/harness/agent-company/jvm/src/staff/StaffCallAudit.kt)；派发与目标授权分别记录 |

个人日志、工单账本和现有历史回放各自保留职责。新会话使用诊断组件，历史 TurnReplay 文件继续可查；不能为统一组件而删除个人资料或历史执行证据。

## 数据位置与保留

Android 在应用本机 filesDir 的 diagnostics 目录记录；桌面在所选数据目录的 diagnostics 下记录。新版本写入独立 v2 代次：

```text
diagnostics/
├─ manifest.json / traces/ / evidence/   既有 v1 原件，只读
└─ v2/
   ├─ manifest.json                    格式与本机存储身份
   ├─ health.json                      当前健康状态
   ├─ health-events.jsonl               保留的健康状态变化
   ├─ event-identities.lock             并发事件身份核对锁
   ├─ recorders/                       记录器实例和退出观察
   ├─ traces/<traceId>/                有前段关联的 JSONL 段
   ├─ evidence/<摘要前两位>/<sha256>    去重后的正文与原件
   ├─ index/references.json            可从原记录重建的查询索引
   └─ reports/                         固定截止点的核验报告
```

所有事件、证据和历史报告完整保留，不按时间或容量淘汰。空间低于 256 MiB 会提示位置与迁移需求；当前低空间状态恢复后解除，但历史告警继续保存。迁移需要单独操作、完整文件校验和切换，不在告警时自动执行。

v1 没有记录的新字段显示为历史未记录，核验状态为 legacy_unverified。不得伪造会话身份或补造旧进程终态，不能把旧路径的成功验收追认为符合 v2。

新 v2 段名为 16 位序号与完整进程 UUID，共 59 字符，使用排他创建防止覆盖；早期 96 字符段继续原名读取。格式版本、进程身份、恢复关联和摘要规则保持不变。路径修复不迁移旧目录；此前 Windows 清理失败的现场也保留，用后续新候选独立验收。

## 查看与核验

桌面诊断接口全部使用 POST，要求实际宿主 Authorization 和 loopback 来源，响应禁止缓存；请求正文上限为 16 KiB。读取和核验不发起模型或工具执行。

| 路径 | 返回内容或效果 |
| --- | --- |
| `/diagnostics/status` | 记录器健康、位置与空间告警；complete 的含义仅为 recorder_health_only |
| `/diagnostics/catalog` | 当前契约版本、入口 profile 与事件字段目录 |
| `/diagnostics/traces`、`/diagnostics/trace` | v2 追踪身份，以及指定 trace 的有效事件、截止点和存储缺口 |
| `/diagnostics/legacy-trace` | 显式读取保留的 v1 原件，标记 legacy_unverified |
| `/diagnostics/verify` | 核验当前前缀，按业务所有者独立回读返回完整或部分报告 |
| `/diagnostics/report` | 核验后保存内容寻址的不可变派生报告，返回摘要、长度与 traceId；不改写业务或原事件 |
| `/diagnostics/evidence` | 验真后返回 base64 字节；适合小证据，会在内存中形成完整结果 |
| `/diagnostics/evidence-bytes` | 先核对 SHA-256 与长度，再按字节流读取大证据 |

报告文件属于新的派生结果，因此 report 接口会写磁盘。当前健康、索引缓存与不可变历史事实分开；索引丢失可以从原事件重建，不能通过重建索引抹去原记录缺口。

`readTraceReport` 返回有效事件和明确的存储缺口。坏尾行与坏证据不会使所有先前有效事件消失，也不会在读取时修剪原件。新的记录在新段继续追加。`readLegacyTraceReport` 明确读取 v1，运行时不猜测代次。

`verifyTrace` / `DiagnosticVerifier.verify` 在固定前缀上检查目录字段、调用收尾、消息与请求身份、递归证据、业务提交回读及入口要求。回调必须从所属业务库读取事务回执或当前可证实的对象；诊断事件自己的成功文字不算独立回执。报告分别给出业务结果、保存状态、通知确认和页面显示，不压成一个模糊的 complete。

当前可读性健康、单份证据完整、模型协议结束和整条追踪完整是不同概念。失败任务可以完整；业务成功但缺原始输出、对应回执或页面确认时，按声明范围列明缺口。

大段 Shell 文本在有界缓冲内跨块脱敏，再保存为有序证据段；不再等待整条无换行输出结束。模型的显示上限不影响诊断副本。缓冲需求仍取决于已注册秘密的最长长度；二进制通过流式读取核对，便利的 base64 接口不提供相同的内存界限。

## 取消和恢复

取消请求与实际停止分别记录。本机执行退出不能证明远端服务停止；没有业务回执的副作用标为 effect_unknown。手机转发的认证来源、配对代次、请求 ID 和摘要必须一致，不能因为内容相同就推断为同次请求。

业务提交与诊断追加之间通过事务内待投递事实或回执引用补送。补送使用稳定 eventId，同身份相同事实只追加一次，同身份不同事实报冲突。补送只恢复已持久化事实，不能重跑业务或补造丢失输出。

重启只追加恢复观察。坏尾行保留其原字节、偏移、长度和摘要；旧记录器失效与外部进程停止分别核实。发现故障仍继续保留可观察部分，不能删除旧记录腾空间。

## 验收范围

v2 组件与接入已经实现，candidate-07 的 `:verifyRelease :desktop:installDist`、隔离合成及真实 GPT-Dot 两轮对话已通过。两种对话使用同一组候选 JAR，重启和损坏副本负对照分别核验；原日志保持不变。新段在真实 Windows Java 17 与 PowerShell 5.1 的路径回归中通过重启、读取、复制及摘要核对，旧失败现场和 candidate-06 证据继续保留。测试命令、构建与对话证据、完整对话导出及文档验收位置见[统一规范验收](README.md#验收与证据)。真机音频、真实配对设备联合导入和提供方内部状态的边界见[当前观察与验收边界](README.md#当前观察与验收边界)，不得用控制器测试或编译结果代替。最终 Windows 包与内测发布流程仍待完成，此处不声明已发布或部署。

2026-11-28 的 v1 真实 GPT-Dot 两轮验收已验证当时路径的输入、模型与工具采集、附件/正文摘要、原会话通知、确认和重启回读；合成对照另验证实际工具错误正文及恢复。原始日志和完整导出仍保留。该结果只覆盖当时已接线的路径与 DL01–DL02，不证明 v2 的封存、所有设备入口或页面渲染已经全部通过。
