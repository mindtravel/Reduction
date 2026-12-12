# 技术选型与改进建议

审查日期：2026-11-30。源码基线：`5d52a74`。本页记录下一轮改进建议，不改变正在发布的 1.0.156。

用户点导出时界面卡住、改一个 Kotlin 测试也要准备前端环境、发布时反复启动下载进程，这些问题值得先处理。当前 Kotlin 共用业务层、Windows C# 外壳、共享网页和 Go 账号服务都有明确用途；本次没有发现需要整体换语言的证据。

以下区分源码直接证明的成本、包体统计和仍待测量的假设。没有实测的地方不承诺提速比例。

## 优先顺序

| 顺序 | 问题 | 直接影响 | 最小改进方向 |
| --- | --- | --- | --- |
| 1 | PowerShell 承担过多发布与数据处理职责 | 多层脚本重复核验、压缩，且启动环境不一致 | 收敛为 Windows 操作适配层，统一阶段和产物管理 |
| 2 | 长任务经过同步网页桥接 | 导出期间网页线程等待后端返回 | 先将导出等长操作改为异步任务与结果回执 |
| 3 | 构建依赖挂得过宽 | 局部 JVM 工作被 Web、npm、Python 准备链拖带 | 按真实使用者拆开资源生成、静态检查和行为测试 |
| 4 | 分片下载反复启动外部进程 | 大包产生数百次 curl 与路径转换调用 | 用一个下载器批量处理并复用连接 |
| 5 | 完整 Pandoc 默认随主包分发 | 不使用文档转换的用户也下载大型运行库 | 先评估按需文档转换能力包 |
| 6 | 数据库接口统一用字符串和写事务 | 数值语义靠调用方补偿；纯读也申请写事务 | 增加类型化参数和明确的只读入口 |
| 7 | 视觉导出跨语言多次中转 | 参数、错误、超时、取消需要跨多个进程维护 | 让纯视觉导出直接进入 Node 渲染 worker |

优先顺序综合了用户可感知性、证据强度和改动范围，不代表所有项目都应同时开始。先从前三项中边界明确的小改动入手，分别验收，再处理下载和包体；PowerShell 的职责调整分步进行，不整体重写发布器。

## 1. PowerShell 承担过多职责

PowerShell 适合调用 Windows 安装、快捷方式、计划任务、进程与系统接口。现在它还承担了大量文件核验、压缩、恢复状态拼装，并在多层脚本间传递同一包的身份。具体入口包括 [windows-release.ps1](../../../platform/windows/windows-release.ps1)、[install-package.ps1](../../../platform/windows/install-package.ps1) 和 [Windows 候选验收入口](../../../dev/release/run-windows-candidate.ps1)。

已有[发布性能审计](../dev/release-performance-plan.md)按完整调用链统计，Package 与 Interactive 合计至少有 27 次包全量核验、8 次 repair cache 重压缩。它们覆盖不同安装和故障场景，不能全部当作冗余删除；值得收敛的是同一事务、同一份未变字节上重复派生和校验的部分。

1.0.156 本机安装还暴露了环境边界问题：同一封存安装器从 WSL 启动时未加载到 `Get-FileHash`，从原生 Windows 启动后正常激活。验收入口已经主动设置 PowerShell 模块路径，实际安装入口的启动环境却不同。

建议由现有发布器统一管理版本、candidate、seal 和阶段。PowerShell 接收明确输入，完成 Windows 专用操作并返回结构化回执；公共哈希、文件清单和压缩逻辑集中实现，避免各层重复解释。保留必要的操作系统适配，不以换语言本身作为目标。

验收要求：同一候选的全部既有场景继续通过；对比实际进程启动数、全包读取次数、压缩次数和端到端耗时；新终端、WSL 和原生 Windows 入口具有一致的环境前提。安装失败后回滚到旧版仍须报告升级失败。65 秒真实观察窗口属于行为测试，不能以脚本精简为由缩短或删除。

## 2. 长任务经过同步网页桥接

**实例：点“导出 PDF”后，页面必须等导出完成才能结束这次调用。**

[desktop.js](../../../app/desktop-host/resources/desktop.js) 第 13 行使用同步 XHR：`request.open('POST', ..., false)`。[DesktopBridge.kt](../../../app/desktop-host/src/http/DesktopBridge.kt) 的 `exportCard` 分支同步调用 `exportToClipboard`；CardScript.kt](../../plugin/tool/workspace/src/cards/CardScript.kt) 再启动子进程并等待。由这条调用链可以确定，该次导出会占住网页线程。

建议保留现有 HTML、WebView 和 Kotlin，只改变长操作的调用契约：提交后立即返回任务身份，通过已有事件通道报告进度、成功、失败与取消。先迁移导出和外部文档读取，短状态查询保持现状。

验收不能只看“按钮很快返回”：导出期间仍可操作页面；取消后不能出现旧结果；失败可见；公开投影、权限撤销、剪贴板结果及产物字节保持原契约。迁移前先补齐对应状态和回执设计。

## 3. 构建依赖挂得过宽

**实例：验证一个纯取消信号测试，也可能先进入 Web 资源与前端检查链。**

[根构建文件](../../../build.gradle.kts) 第 170 行起为所有 `Test` 挂上 `assembleWebAssets`。`verifyActivityView` 同时依赖资源装配、浏览器依赖准备，并挂到 Android `preBuild` 和 Windows `processResources`。[check.mjs](../../../dev/build/activity-view/check.mjs) 不只检查 TypeScript，还执行多个领域的 JS 行为测试。

建议拆清三个职责：

- 资源生成：由实际消费资源的编译或打包任务依赖。
- 静态一致性检查：声明完整输入和工具版本，允许正确的增量命中。
- 行为回归：保留在所属模块及完整发布验证入口。

以 [CancelSignalTest](../../../runtime/api/test/CancelSignalTest.kt) 作为局部验证样本，核对它真正需要哪些资源。验收要求是局部入口不执行无关准备，完整 `verifyRelease` 仍覆盖全部原有测试；任何输入、测试或工具链变化仍能正确使相关缓存失效。

## 4. 分片下载反复启动外部进程

[android_transport.py](../../../dev/release/android_transport.py) 第 301 行将大文件分片固定为 512 KiB；第 343 行每个分片调用一次 curl，Windows 路径转换也通过子进程完成；第 372 行使用五个并发 worker。

1.0.156 的 Windows ZIP 为 212,417,215 字节，单轮完整分片回读对应 **406 个分片请求**，不含重试。实际发布过程中已观察到相应的 curl 子进程。这证明存在进程和连接管理开销，但本次没有单独测出它占总下载时间的比例。

建议先选用一个能够批量请求、复用连接的下载器，保留当前 Windows 网络出口，不在 WSL 与 Windows 之间随意更换网络观察口径。是否增大片段、先完整流式下载再续传，应通过网络失败样本比较后决定。

必须保留：Range 返回值与 `Content-Range` 校验、正文长度、内容编码检查、整包 SHA-256、同事务续传证明、服务端忽略 Range 时的处理，以及不同发布之间不得误用缓存。

切换前的公开可下载检查与切换后的最终回读，目前证明的是不同阶段。即使发现重复传输，也不能直接删除一次；需要先定义可复用的证据和仍须重新观察的部分。

## 5. 完整 Pandoc 默认随主包分发

当前 [files.py](../../../app/desktop-host/card/files.py) 使用 Pandoc 将 DOCX 转成 Markdown，[markdown_export.py](../../../app/desktop-host/card/markdown_export.py) 使用它将 HTML 转成 GFM。[bundle_windows_cards.py](../../../dev/release/bundle_windows_cards.py) 第 52 行无条件复制完整 `pandoc.exe`。

对已封存 **1.0.156 Windows ZIP** 的只读统计如下；这是该样本的实际大小，不是所有版本的固定值。包 SHA-256 为 `1e6b6c9205e2bc76adc8c50939fe41b7d40c2e7fe2bd8f5e81b12f692e9fd727`。

| 运行库 | 解压后大小 |
| --- | ---: |
| Pandoc | 约 221.0 MiB |
| Java | 约 125.1 MiB |
| Node | 约 91.3 MiB |
| Python | 约 50.4 MiB |

Pandoc 解压后占用最大；在该 ZIP 内的压缩大小约 **39.0 MiB**。

建议先评估把文档转换做成按需能力包，明确首次使用、离线不可用、安装失败和版本匹配的行为。复杂 DOCX 的表格、公式、图片、链接与样式需要真实语料回归；只有证明兼容后，才考虑替换转换器。不能仅凭当前命令数量少就删除 Pandoc。

## 6. 数据库接口丢失了类型与读写意图

[RunLedgerDatabase.kt](../../../data/src/storage/RunLedgerDatabase.kt) 的 SQL 参数及结果统一为字符串。[JdbcLedger.kt](../../../data/src/storage/JdbcLedger.kt) 第 12 行统一执行 `BEGIN IMMEDIATE`，参数统一使用 `setString()`。部分纯读也经过同一事务入口。

ChiefTickets.kt](../../plugin/harness/legacy/host/src/chief/ChiefTickets.kt) 的 epoch 查询因此需要显式 `CAST(? AS INTEGER)` 与 JSON 整数比较。这是接口已经要求调用方补偿的具体例子。纯读申请写事务会增加并发写入的等待可能；是否已成为用户端瓶颈仍需测量。

建议先给少量关键参数增加明确整数绑定，再将已经证明只读的查询迁到独立读入口。保留写事务原有的原子性、幂等和恢复保证。当前不需要先引入 ORM 或更换 SQLite。

验收覆盖整数与字符串边界、空值、读取一致性、并发读写、事务回滚及重启；不能将所有 `BEGIN IMMEDIATE` 统一替换成弱事务来取得表面提速。

## 7. 视觉导出跨语言多次中转

公开 PNG/PDF 导出的典型路径是：

```mermaid
flowchart LR
  JVM[Kotlin 宿主] ==> Python[Python 导出入口]
  Python --> Privacy[Node 隐私检查]
  Privacy --> Python
  Python ==> Node[另一个 Node 渲染进程]
  Node ==> Browser[系统 Edge 或 Chrome]
```

入口见 CardScript.kt](../../plugin/tool/workspace/src/cards/CardScript.kt)、[files.py](../../../app/desktop-host/card/files.py)、[card_privacy.py](../../../app/desktop-host/card/card_privacy.py) 和 [export.mjs](../../../app/desktop-host/card/render/export.mjs)。这条链增加了进程启动，以及参数、超时、失败和取消的传递边界。

建议按现有 pipeline 分流，让纯视觉导出直接进入 Node，将需要相同 JS 解析器的隐私检查与渲染放在同一受控 worker。Python 继续承担需要其库的文档解析与图片拼接。当前渲染器使用系统浏览器，并非安装包另带一份 Chromium。

验收比较端到端耗时和进程数量，同时逐项保持隐私过滤、附件身份、输出范围、中文排版、超长图片分段、失败清理和取消行为。本次没有性能数据支持删除整个 Python 运行环境。

## 后续观察项

| 观察项 | 已见证据 | 先做什么 |
| --- | --- | --- |
| 诊断补送逐次扫描日志 | [DiagnosticLog.kt](../../../logging/diagnostics/src/DiagnosticLog.kt) 的稳定身份查重扫描该 trace 各段；ChiefTickets.kt](../../plugin/harness/legacy/host/src/chief/ChiefTickets.kt) 在业务提交后同步 drain pending | 测长 trace 和积压恢复耗时，再考虑可重建的身份索引；保留冲突和损坏检测，不直接取消落盘保证 |
| 录音小任务启动 JVM 子进程 | [SystemAudio.kt](../../../plugin/device/desktop-capture/src/SystemAudio.kt) 在 Windows 采集入口启动 Java worker | 测首帧延迟与内存，再评估受控复用 worker；[WindowsPcm.kt](../../../platform/windows/src/WindowsPcm.kt) 的父管道断开即退出契约必须保留 |
| 可变 JSON 承担过多内部业务状态 | ChiefTickets.kt](../../plugin/harness/legacy/host/src/chief/ChiefTickets.kt) 的 `update(JSONObject)` 可修改整单，`save()` 隐式触发报告和通知 | 先用明确的完成、取消、更新汇报操作收窄接口；JSON 仍用于协议和持久化快照，不必一次迁移整个 schema |

## Chief 管理入口核对

当前已有管理能力，但各入口并不一致。不能仅凭后端有方法，就认为用户能从任务页或 `@Chief` 咨询中调用。

| 入口或能力 | 当前状态 |
| --- | --- |
| 普通待答手动归档 | 已接通：待答的“更多 → 无需再问 → 确认无需再问”；仅普通 input 问题，验收 review 不提供此操作 |
| 执行任务时的 Chief | 实际请求中已注册 `task_list`、`task_read`、`task_manage`、`task_operation`；支持待答归档/恢复、任务取消/恢复/归档及批量 targets |
| 当前任务页 | 没有对应的取消、继续和通用批量管理按钮；旧单项后台路由不能直接算作页面入口 |
| `@Chief` 咨询 | 未注入任务管理工具；可能具有卡片读取工具，不能笼统称为完全无工具 |
| 主 Assistant | 有委派及单项恢复/取消能力，没有直接注册 `task_manage` |

证据：[待答菜单](../../../plugin/standard/tasks/ui/workspace/workspace-questions.js)、[桌面任务路由](../../../app/desktop-host/src/host/Desktop.kt)、Chief 工具装配](../../plugin/harness/legacy/host/src/chief/ChiefOffice.kt)、实际工具声明与执行](../../plugin/harness/legacy/host/src/chief/ChiefResponseTools.kt)、管理工具](../../plugin/harness/legacy/host/src/management/TaskManagementTools.kt)、[咨询装配](../../../plugin/standard/chat/src/conversation/ChatController.kt)。

待答归档会保留历史，不替用户回答，也不自动结束关联任务。积压的 queued/paused 任务可取消，归档仅接受 done/cancelled；取消回执区分“已请求停止”和“已确认停止”。默认 Chief 管理范围来自可读的已绑定工作区，不覆盖无工作区的全局待答。

下一步应把现有 `TaskManager` 接到明确的用户入口，并说明咨询与执行态的能力区别。复用同一权限检查、固定目标集合和持久操作回执，不另造第二套批量管理服务。当前版本未实施这些入口调整，也未操作任何真实待答或任务。

## 实施与测试边界

每项改进单独提交，先明确功能与输入输出，再决定是否值得抽象。对比时计入新增组件、调用方和打包配置的总代码及维护成本。

本页不建议删除任何既有测试。若后续认为某项测试可以合并或取消，须先逐项说明原场景、能发现的错误、保留的替代证据及差异，交由用户判断。结构重组、缓存复用与异步化也必须保留所承诺的观察和失败路径，不能用“重构”隐含降低验收。

发布流程的专项测量和已知重复成本另见[发布性能计划](../dev/release-performance-plan.md)；实际发版继续遵循[标准测试与发版流程](../dev/release-workflow.md)。
