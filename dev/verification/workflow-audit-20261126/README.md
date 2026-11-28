# Reduction 工作流复盘 · 2026 年 11 月 26 日

## 现场

按北京时间核对 00:00 起的当日活动。Windows 主机按 `workspace-chiefs/tickets.sqlite3` 的事件及报告生成时间归日，跨午夜工单按同一个 ticket 追溯此前调用。00:58:56 再次核对 Windows 票据、调用计数和运行版本。WSL 单独核对其票据库、工单库与 systemd 日志。测试夹具产生的数据只用作回归证据。

| Windows 主管报告 | 终态 | 原因与核对结果 |
| --- | --- | --- |
| #218 · 00:02:33 | 暂停，交付 0/1 | 唯一节点留下 `partial / round_limit`。该票的 26 个工具调用发生于前一晚。 |
| #219 · 00:05:04 | 完成，交付 1/1 | 两次读取后完成交付。 |
| #220 · 00:15:41 | 暂停，交付 0/1 | 唯一节点留下 `partial / round_limit`。每轮可发出多个调用，合计 33 次成功读取、1 次读取返回 `not_found`、1 次执行 bash。 |
| #221 · 00:16:16 | 主管编排时暂停 | 主管为一项调查提议了卡片交付。宿主在保存节点和执行工具之前拒绝计划，记录 `failureKind=permission`。详细的拟议计划没有保存。该单收到暂停通知，未提出需要用户回答的问题。 |

窗口内 Windows 票据库有 18 个事件、4 份主管报告和 37 个新开始的工具调用。WSL 的 ticket、ticket_event、chief_report、delivery_order、order_evidence、super_question 均为 0 行。00:34 在 Windows 8781 回读到的运行身份与安装配置一致，版本为 1.0.129，JAR SHA-256 为 `905017d89f0d8cafcbce4695dc2ee55f161ed23bb71b052cb8cda18135921b85`。四份报告均早于 00:23:58 的后端启动。

00:38 逐份对照四个报告归档，正文与 SQLite 一致，文件摘要与修订号一致。00:44 复查数据库时，最新事件仍为 00:16:16.907 的 #1658。个人日志另记录了 00:38:53 提交、00:39:44 完成的一次聊天。原生执行账本 `agent-runs.json` 的文件时间为 00:24，其中 491 条执行记录的最晚结束时间是 11 月 23 日 21:59:33。三个旧工作流也都在 11 月 23 日或更早停止更新。

## 节点用完 24 轮工具调用

#218、#220 都要求文本交付。旧循环在第 24 批工具执行之后立即报告触顶，最后一批工具回执已写入会话，却没有机会交给模型形成最终正文。#220 只有一次读取未找到，记录的停止原因是轮数上限。

工作区节点现在可以在原上限处带上已有回执，发起一次零工具的收尾请求。正常结束且明确提交完整正文后，才可作为文本交付。证据不足时保留已知结果和具体缺口。截断、再次请求工具或继续申请分页均不能作为文本交付。文件或卡片仍按各自的实际回执验收。[节点收尾](../../desktop/src/main/kotlin/com/mindtravel/reduction/desktop/WorkspaceNodeFinalReply.kt) · [主管回归](../../desktop/src/test/kotlin/com/mindtravel/reduction/desktop/ChiefResponseContract.kt)

用隔离宿主和合成模型从正常入口重放。封存的 1.0.129 在 24 次调用后直接暂停，SQLite 显示交付 0/1。修复后的同一份 JAR 在 Windows、WSL 各运行四张工单，每单恰有 24 次工具调用和一次零工具收尾。证据齐全的工单完成 1/1，缺证、再次请求工具和继续申请分页的三单均暂停，交付 0/1。两端均在收尾前释放原工具会话。验证还覆盖了残缺或截断的收尾回复。生产工单保留原状态。[旧版本对照](node-budget-129.json) · [Windows 实测](node-budget-windows.json) · [WSL 实测](node-budget-wsl.json)

## 规划时的卡片交付和错误原因

#221 的调查目标可能提到卡片，但接收人要拿到的是调查结论。已修改 `submit_plan` 的 `kind` 和 `subject` 字段说明，明确调查报告用 `text`，用户要求交付可打开的卡片才用 `card`。对确需卡片交付的计划，宿主逐项核对授权。历史工单保留原结果。[主管计划表单](../../desktop/src/main/kotlin/com/mindtravel/reduction/desktop/ChiefResponseTools.kt)

检查同一校验路径时，还发现一个可独立复现的诊断错误。原实现把解析恢复目标时抛出的各种工具错误统一改写成了权限不足。现在先核对编辑授权，只在工作区可编辑的卡片中查找删除回执。无编辑授权时返回 `permission`，有相应权限但回执已消费时返回 `trash_not_found`。按卡名授权的工作区看不到其他卡片的回执是否存在。#221 的归档没有证据表明它走了回执失效的分支。[动作验收](../../desktop/src/test/kotlin/com/mindtravel/reduction/desktop/ManagedCardOperationContract.kt)

## 测试写入了真实用户目录

WSL 当日新增的 40 个空锁文件，其名称均能按宿主的路径摘要算法匹配到临时 Harness 测试数据。其中 16 个是测试项目锁，24 个是执行尝试锁。两处真实脚本测试继承了用户 HOME，锁便落到实际用户的 `~/.local/share/reduction/workspace-locks` 下。

已让脚本使用测试自己的 HOME，并从测试子进程环境移除继承的锁目录覆盖值。隔离快照上运行 `:shared:application:test --tests '*AgentHarnessTest' --tests '*PcPublisherTest'`，64 项均通过。用一个外部目录作探针，运行结束后该目录仍未被创建。生产锁及历史现场保留。

## 手机连接电脑

核对了 Windows 1.0.129 和 Android 1.0.120 的制品。电脑端签发五分钟有效的一次性连接码。手机端同屏展示连接码输入、SSH 参数及执行命令。新机要先给 SSH 账户配置手机公钥，填写主机、端口和用户名，核验指纹并连通后才能兑换邀请。命令执行是单独的功能。旧文档遗漏了首次连接的前置条件，还保留着八位授权码和旧任务查询协议的说明。

已校正当前行为说明，并记录两步扫码方案及全新手机验收条件。方案要求应用自行建立可信连接，并在断线后自动重连。新机扫码尚待实现和真机验收。[首次配对方案](../../../docs/device/windows/chief/workspace-chief.md#首次配对的简化方案待实现) · [角色工具与当前手机授权](../../../docs/plugin/tool/agent-tools.md)

## 候选包的验收记录

早期候选包在切换英文后仍显示中文占位符。旧验收脚本在运行最后的语言断言之前打印两次 `PASS` 并写出 `result.json`，随后进程退出 1。最终候选包已经修正语言切换。复盘另行改正[答复引用验收脚本](../../tools/desktop-check/question-card-answer.cjs)的记录顺序。

启动检查就写入 `running`。每种宽度记录实际观察值并验证语言。两种宽度均通过且隔离宿主清理完成后，才写入 `passed` 并打印通过日志。运行出错时写入 `failed` 并保留错误及已采集的观察值。

用同一份修正后的脚本启动隔离 Java 宿主和 Edge，直接加载两个候选 JAR 的资源。早期 JAR（`6d9bc809…740a12`）在 390 宽度命中原断言，退出 1，回执为 `failed`，通过日志 0 条。最终 JAR（`905017d8…921b85`）在 390、1280 宽度均通过，退出 0，回执为 `passed`。两个会话均使用合成卡片和合成主管。[失败回执](question-answer-failed.json) · [通过回执](question-answer-passed.json)

同日 00:02 的首次 Gradle 构建使用 JDK 25，在进入验证任务前失败。使用项目约定的 JDK 17 后，同一组 `:verifyRelease :desktop:installDist` 于 00:13 成功退出。现有 CI 已固定使用 JDK 17。来源为 `D:/Reduction-review/question-card-link-q80r3rq1/` 下的 `jdk25-preflight.json`、`jdk25-preflight.log` 与 `verify-final.json`。

## 修复后的联验

节点修复的共享应用模块全量测试结果为 329 项通过、1 项跳过。合并本次节点、卡片和测试隔离改动后，01:05 再次验证桌面账本契约、个人库模块和相关应用测试。桌面契约成功，个人库 27 项、共享应用定向用例 75 项全部通过。回执记录了 16 份相关源文件与最终工作树一致的 SHA-256。上述联验使用隔离数据，本机 1.0.129 是重现旧行为的对照版本。[合并验证回执](combined-regression.json)
