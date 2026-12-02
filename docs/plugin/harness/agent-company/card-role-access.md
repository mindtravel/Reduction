# 三个角色查读卡片，personal 负责写入

用户可以向 Assistant、Chief 或 Staff 查询已有卡片，再按返回的卡片 ID 阅读。需要修改时，由 personal 工作区的 Chief 或 Staff 执行。其他工作区即使保留旧的卡片编辑授权，也会在宿主拒绝写入。项目文件继续按工作区目录权限处理。

共用查询与读取使用宿主提供的个人卡库。旧工单已经绑定的工作区库、冻结版本和回执继续按原来源读取。卡片写操作沿用当前卡库、具体卡名范围和版本检查，正式提示词与程序卡仍受各自保护。

## 写入权限状态图

```mermaid
stateDiagram-v2
    state "已绑定工作区" as Bound
    state "卡片可读" as Readable
    state "写入已提交" as Written
    state "写入被拒绝" as Denied
    [*] --> Bound
    Bound --> Readable: CR01 读取卡片正文
    Readable --> Written: CR02 personal Chief 保存卡片
    Readable --> Written: CR03 personal Staff 保存卡片
    Readable --> Denied: CR04 其他工作区拒绝编辑
    Readable --> Denied: CR05 其他工作区 CLI 拒绝写入
    Readable --> Denied: CR06 其他工作区拒绝创建导入和生命周期操作
    Readable --> Denied: CR07 personal 撤权后拒绝写入
    Readable --> Denied: CR08 正式提示词和程序卡保持只读
    Written --> [*]
    Denied --> [*]
```

| 边 | 可观察证据 |
| --- | --- |
| CR01 | 实际工具返回同一卡片 ID、正文及修订，库内正文没有改变。 |
| CR02 | 宿主调度的 personal Chief 写入后，按卡片 ID 回读新正文和写入回执。 |
| CR03 | 宿主调度的 personal Staff 经过同一授权与事务提交，按卡片 ID 回读。 |
| CR04 | 其他工作区配置中即使有 edit，工具声明不暴露变更动作，伪造调用返回 permission，原文未改变。 |
| CR05 | Shell 的 reduction card edit、create、move、delete、restore 仍调用当前节点工具目录，不能绕过工作区边界。 |
| CR06 | 创建、导入、附加媒体、评论及移动、删除、恢复全部按 EDIT 归类并拒绝，卡片数量和生命周期修订保持原值。 |
| CR07 | personal 的具体卡片授权被撤回后，先前得到的工具实例不能提交写入，库内字节保持原值。 |
| CR08 | personal 写正式提示词或程序卡被拒绝，普通卡的合法写入不受此保护规则影响。 |

`WorkspaceCardPolicy` 从宿主构造参数取得工作区 ID。只有值为 `personal` 的执行上下文可通过 EDIT 动作检查。执行节点的身份由工单审计取得，Assistant 没有卡片写工具，模型参数不能替换宿主身份。卡片工具、Shell 内 CLI、导入和生命周期操作共用这一策略，在实际提交时再次核对授权。

运行 `node dev/checks/platform/desktop-common/card-role-contract.cjs` 核对正常提问入口及角色边界。执行层的原子写入、具体卡名限制和撤权回归继续由 `:platform:windows:runLedgerStorageContract` 覆盖。
