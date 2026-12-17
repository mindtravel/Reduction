# 图与状态机测试

用户按 ↓ 回到刚才的草稿，刷新后却看到另一段文字。缺陷可以写成“聊天 E05：预期恢复新草稿，实际恢复了旧消息的编辑”。工具已经读到卡片、第二轮模型却只收到卡名，是另一条边：“Assistant H05：预期收到关联的正文，实际只有卡名”。这两种问题由同一个 `defineMachine` 校验，观察点分别是输入框和模型请求。

## 项目中怎样用

在已构建桌面分发、已安装浏览器测试依赖的工作树，从仓库根目录运行 `node dev/checks/integration/chat-and-harness.mjs`，可连续核验桌面和浏览器流程。Android 更新使用独立的模拟器测试入口。

| 流程 | 图上的操作与观察点 | 在仓库根目录运行 |
| --- | --- | --- |
| [对话输入框](../../../../docs/plugin/standard/chat/chat-composer.md) | E 系列。浏览器执行输入、翻历史、刷新和发送，回读正文、草稿和宿主记录 | `node dev/checks/plugin/standard/ui/chat-composer-contract.mjs` |
| [增量 Markdown 排版](../../../../docs/plugin/standard/chat.md#增量-markdown-排版) | MS 系列。浏览器分批送入回复，闭合后读取公式块、annotation、可见文字和节点复用 | `node dev/checks/plugin/standard/ui/stream-incremental-contract.mjs` |
| [卡片目录折叠](../../../../docs/plugin/standard/cards/card-directory.md#目录折叠状态) | CD 系列。浏览器点开、收起、重载和从卡片返回，回读各文件夹的 `aria-expanded` 与画出的行 | `node dev/checks/plugin/standard/ui/card-directory-folding.mjs` |
| [等你回答的问题](../../../../docs/plugin/standard/cards/card-directory.md#等你回答的问题) | WQ 系列。浏览器从行上的「等你」和任务卡的「回答」进入，回读列表、草稿、宿主收到的正文和问题消失后的空列表 | `node dev/checks/plugin/standard/ui/waiting-questions.mjs` |
| [删除文件夹](../../../../docs/data/storage/card-management.md#删除文件夹) | DF 系列。浏览器从文件夹菜单删除、取消、拒绝和丢回执后重试，回读目录、确认框文案、本机收件记录和回收站 | `node dev/checks/plugin/standard/ui/card-folder-delete.mjs` |
| [连接手机调试](../../../../docs/platform/android/phone-link.md#连接状态) | PL 系列。用替身 adb 走过已连接、未授权、服务过期、系统未识别等情形，核对结论和是否重启服务 | `node --test dev/checks/dev/device/phone.test.mjs` |
| [任务分支](../../../../docs/dev/task-branches.md#一个任务的状态) | TB 系列。在临时仓库里用真实的 git 开任务、合入、冲突、丢弃，核对主干是否保持原状 | `node --test dev/checks/dev/workflow/task.test.mjs` |
| [诊断完整性](../../../../docs/logging/diagnostics/README.md#完整性状态机) | DL01–DL06。真实存储核验报告、必需事件与递归证据负对照；禁止将 partial 伪封存为 complete | `node dev/checks/logging/diagnostics/diagnostics.mjs --reports <核验报告数组.json>`；报告由组件测试或隔离对话入口产生 |
| [配对模型执行登记](../../../../docs/logging/diagnostics/README.md#跨设备) | PX01–PX04。独占执行身份、实际返回、重启缺回执与重复调用拒绝 | `node dev/checks/logging/diagnostics/diagnostics.mjs --phone-claims <执行登记回执.json>`；回执由桌面 PhoneModelRequestClaimsContract 产生 |
| [草稿诊断提交](../../../../docs/logging/diagnostics/README.md#浏览器草稿提交) | DR01–DR06。原子正文与待投递保存、失败保留、实际渲染进程崩溃后重送及确认清理 | `node dev/checks/plugin/standard/ui/chat-diagnostics-contract.mjs <隔离回执目录>` |
| [页面显示确认](../../../../docs/logging/diagnostics/README.md#页面显示确认) | RA01–RA10。登记先于确认、异步确认、按页面和消息版本去重、失败重试、失效页面迟到结果忽略 | `node dev/checks/plugin/standard/ui/chat-diagnostics-contract.mjs <隔离回执目录>` |
| [手写板圈画批注](../../../../docs/platform/windows/pen-annotation.md) | INK 系列从原生画层核对落笔、录音和确认。PEN 系列从隔离宿主核对转写、补字、去重和图文答复 | [运行 Windows 模拟](../../../../docs/platform/windows/pen-annotation.md#运行模拟) |
| [Assistant 工具轮次](../../../../docs/plugin/harness/harness-loop-contract.md#assistant-工具轮次状态机) | H 系列。点名卡和未授权卡分别走成功与拒绝，比较真实工具事件、模型接收到的第二轮请求和重开后的答复 | `node --test dev/checks/integration/application/agent-contract-regression.test.mjs` |
| [工单生命周期](../../../../docs/overview/agent-workflow.md) | W 系列。观察桌面宿主领取、暂停、恢复、交付和停止工单后的账本状态 | `node dev/checks/platform/windows/workspace-dag.cjs --resume-queue-phase` |
| [任务结果播报时机](../../../../docs/plugin/harness/agent-company/superagent-conversation-delivery.md#任务结果播报时机) | CX08–CX13。真实语音控制器在空闲、播放、录音、取消和清空历史时合成与播放任务结果的次数和顺序 | `./gradlew :plugin:standard:voice:test` |
| [录音的所有权与期限](../../../../docs/app/desktop.md#录音的所有权与期限) | CAP01–CAP14。真实录音协调器在让路成功、超时强制结束、强制结束失败、预留和租约期限、释放失败与强制收回以及结束前定用途下的设备状态 | `./gradlew :dev:checks:integration:desktop-windows:test` |
| [Android 应用更新](../../../../docs/platform/android/update.md) | U 系列与 UT 系列。核对从已配对电脑读清单、续传、摘要校验、安装时机及草稿保存 | `./gradlew :platform:android:verifyUpdateContracts` |
| [电脑更新来源](../../../../docs/platform/android/update.md#更新来源状态机) | UT01–UT04、UT06。真实放置文件与真实本机路由的回执；UT05、UT07 由手机侧用例覆盖 | `./gradlew :app:desktop-host:test --tests '*DesktopUpdateRoutesTest*'`（测试进程内核对） |
| [Android 浮窗保存](../../../../docs/data/storage/card-management.md#android-浮窗保存状态) | FO 系列。原生控制器和真实个人库产出草稿、请求、回执及重开后的状态，适配器核对顺序与覆盖 | `node dev/checks/platform/android/overlay-card-save.mjs --trace <原生控制器测试回执>` |

浏览器用例使用 `dev/checks/plugin/standard/ui` 的锁定依赖和本机 Chromium。Assistant 用例使用项目 Gradle/JDK 与 Node，工单用例使用本次 `:platform:windows:installDist` 生成的分发包。Android 更新用例在 Linux 或 WSL 上使用 API 35 Google APIs x86_64 镜像、KVM 和两个同签名的测试 APK。其他阶段的设计与待验项继续由 [harness 清单](../../../../docs/plugin/harness/harness-loop-cases.md) 跟踪。

新增有状态行为时，先在对应项目文档写一个实际例子，再画状态图，给成功、失败和允许恢复的动作分配稳定编号。每条边写清可观察的判据。例如判定“已发送”要读取已追加的记录，判定“模型收到了”要检查接收端请求中的内容和调用 ID。

测试用 `readDocumentedMachine(documentUrl, {section, labels})` 读取 Markdown 指定标题下的 Mermaid `stateDiagram-v2`。用 `state "名称" as Alias` 声明状态，`[*] --> Alias` 标记初态，`Alias --> [*]` 标记终态。操作边形如 `Reading --> Read: H03 返回点名卡正文`。同起点、同终点的不同动作可以用 `<br/>` 共用一条画出来的箭头。适配器声明它实现的操作编号和含义，起点和终点从图读取。

每组场景从实际初态出发。驱动用户操作或宿主事件后，用独立证据生成 `{event, state}`，交给 `verifyTrace` 顺序核对，再用 `verifyCoverage` 检查所有可达边都有实测记录。对业务失败建模时，例如一次合法的未授权读卡请求，记录它到达“已拒绝”；`rejected: true` 专用于实现正确拒绝图中非法事件的情况。至少保留一个改错观测值或删除回执的反例，并确认校验器能指出对应文档行和编号。

缺陷记录保留 **文档与边编号、复现事件序列、第一处预期与实际差异、证据或命令**。实际行为偏离图时给该边加反例；图中缺少业务情形时先补状态、边和示例，再更新适配器和实现。单纯改动文档行数会自动更新失败位置。

## 通用组件

核心模块是 `model.mjs`，只需 Node.js。可在任意目录复制该文件使用。运行 `node --test dev/checks/support/model/model.test.mjs dev/checks/support/model/documented-machine.test.mjs` 验证图算法、Markdown 读取与失败定位。[文档读取器](documented-machine.mjs)

```js
import {defineMachine} from './model.mjs';

const job = defineMachine({
  initial: 'queued',
  states: ['queued', 'running', 'done'],
  terminal: ['done'],
  transitions: [
    {id: 'claim', from: 'queued', event: 'start', to: 'running', guard: ctx => ctx.available},
    {id: 'retry', from: 'running', event: 'retry', to: 'queued'},
    {id: 'finish', from: 'running', event: 'finish', to: 'done'},
  ],
});

const environment = {available: true};
const plan = job.coverage(environment);
const retry = plan.witnesses.find(edge => edge.id === 'retry');
console.log(retry.events); // ['start', 'retry']
```

| 方法 | 用法 |
| --- | --- |
| `replay(events, context)` | 从初态回放事件，返回包含初态的状态序列。非法事件、同一事件同时命中多条边或终态后继续迁移都会报错。 |
| `verifyTrace(records, context)` | 每条记录形如 `{event, state}`。`state` 来自实现执行该事件后的实际观测，例如文件是否已发布。若实现明确拒绝一个非法事件，记录 `rejected: true`，并核对状态保持原值。 |
| `coverage(context)` | 广度优先查找，给每条可达且启用的边生成一条最短事件序列。另列出不可达状态、从不可达状态出发的边、被守卫禁用的边，以及可达但无后继的非终态。 |
| `verifyCoverage(traces, context)` | 核验一组各自从初态开始的真实记录。错状态、意外接受或拒绝、漏测可达边都会失败，错误定位到场景序号或边。 |
| `uniquePath(from, to, context)` | 返回首次到达目标的唯一状态路径。不可达时返回 `null`，存在两条可行走法时报告分岔位置。能回到交付路径的重试环也构成多种走法。 |
| `topologicalOrder(context)` | 对必须无环的流程，返回可达图的拓扑顺序。遇到环即失败。允许重试的状态机可直接使用覆盖与回放接口。 |

守卫是同步纯函数，在一次回放中使用固定的场景上下文。运行中会改变的权限、版本和重试阶段应体现为状态或显式事件。想覆盖不同上下文，应分别运行各自的场景。同一状态和事件至多启用一条边。

接入新模块时，让测试夹具执行真实操作，记录事件和可独立读取的结果。可以把 `coverage()` 生成的事件交给夹具，也可以用已有的端到端日志调用 `verifyTrace()` 或 `verifyCoverage()`。用例应至少注入一次错误结果，确认比较器确实拒绝它。

CARD 用相同组件核验附件导出路由的唯一性和公开导出时序。[CARD 路径图](../../../../plugin/standard/cards/format/routes.md) · [CARD 验收入口](../../../../plugin/standard/cards/format/renderer.md)
