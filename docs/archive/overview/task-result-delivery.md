# 在原对话打开完整结果

发票盘点完成后，原对话显示摘要和“查看完整结果”。点击即可读取这次交付的全部报告，报告中的文件入口打开宿主核验过的原件。再次汇报会产生新的修订，旧消息仍指向原来的报告。工作区撤权或重绑后，旧链接按当前授权拒绝访问。

## 完整结果回到原对话

```mermaid
stateDiagram-v2
    state "等待交付" as Pending
    state "已封存报告" as Published
    state "原对话可打开" as Linked
    state "完整结果可读" as Readable
    state "访问被拒绝" as Denied
    [*] --> Pending
    Pending --> Published: D01 封存完整报告及产物版本
    Published --> Linked: D02 回传并保存固定版本链接
    Linked --> Readable: D03 打开链接并读到末页
    Readable --> Readable: D04 新报告产生后仍可读原修订
    Linked --> Denied: D05 撤权或重绑后拒读
    Readable --> Denied: D06 翻页期间撤权即停止
    Denied --> [*]
```

| 边 | 可观察证据 |
| --- | --- |
| D01 | 账本保存完整 Markdown 及其摘要，交付文件入口含工单、文件槽和已核验的 SHA-256。 |
| D02 | 原消息后的完成回复持久保存报告入口。Assistant 总结和重复通知均保留该入口，重开对话仍可打开。 |
| D03 | 真实链接打开报告，固定同一修订连续读到末页，末条路径可见。 |
| D04 | 后续报告产生后，先前链接仍请求原修订，正文及原件 SHA-256 保持一致。 |
| D05 | 当前设备失去该工作区读取范围后，链接无法取得正文。 |
| D06 | 每页复查当前绑定，撤权后的下一页拒绝返回并清除已打开的报告。 |

报告分页通过工作区只读入口执行。打开结果不会启动模型、派发工单或替用户确认验收。报告的修订与读权限由宿主核对。

## 文件产物绑定

新工单默认在 `/work` 生成交付文件。需要交付工作区已有文件时，计划显式选择 `workspace` 来源。宿主按每个交付槽选定的位置核验，不同来源的同名文件各自独立。旧工单沿用已保存的来源，未声明来源的历史任务保留原来的查找顺序，先查工作区，文件缺失时再查该工单目录。续办核验后的回执记录实际来源。

```mermaid
stateDiagram-v2
    state "已指定来源" as Bound
    state "产物已核验" as Verified
    state "交付待补齐" as Missing
    state "冻结原件可读" as Frozen
    [*] --> Bound
    Bound --> Verified: A01 核验指定来源并冻结字节
    Bound --> Missing: A02 拒绝同名文件替代缺失产物
    Verified --> Missing: A03 完成交付前源文件丢失或改变
    Verified --> Frozen: A04 完成交付后读取冻结版本
    Missing --> Verified: A05 在原来源补齐后重新核验
    Frozen --> [*]
```

| 边 | 可观察证据 |
| --- | --- |
| A01 | 回执含 `source=work` 或 `source=workspace`、相对路径、摘要与大小。两处同名时返回指定来源的实际字节。 |
| A02 | 指定来源缺少文件或校验失败时报告缺项，另一来源已有同名文件仍不能通过。 |
| A03 | 汇报期间再次核验读取同一来源，文件变化产生新摘要，文件删除产生缺项。 |
| A04 | 完成后即使源文件变化，从旧交付链接读取的仍是原摘要对应字节。 |
| A05 | 恢复同一工单并补齐原来源后，回执与最终下载均对应补交字节。 |

## 验收入口

`node dev/checks/platform/windows/task-result-delivery.cjs` 使用隔离宿主和真实浏览器，观察 D01–D06 的原对话链接、重启后持久化、全文末页与撤权拒绝。

桌面测试类 `TaskResultDeliveryContract` 核对实际文件、冻结字节和报告账本。将其标准输出传给 `node dev/checks/platform/windows/task-result-artifacts.mjs`，按 A01–A05 检查观测轨迹及缺失证据反例。共享会话测试 `ConversationHistoryTest.deliveryPersistsItsFullReportLinkAcrossSummaryAndRestart` 另验证摘要、通知重放和对话重开保留同一链接。
