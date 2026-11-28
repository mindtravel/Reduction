# 在任务中审阅文件原件

完整报告回传和产物来源绑定见 [在原对话打开完整结果](task-result-delivery.md)。

在实验室工作区选中发票和付款凭证，交给 Reduction 整理。任务列出实际接收的原件，审阅人可以打开当时那一版。任务在通过文件核验后显示可下载的成果和本次交付的卡片。卡片可以记录报销进度和待补项，任务保留相应的文件版本。

## 工单原件状态图

```mermaid
stateDiagram-v2
    state "准备提交" as Selecting
    state "工单已登记" as Submitted
    state "提交被拒绝" as Rejected
    state "交付可审阅" as Reviewable
    state "交付待补齐" as Blocked
    [*] --> Selecting
    Selecting --> Submitted: R01 登记所选原件与版本
    Selecting --> Rejected: R02 拒绝不可读取的原件
    Submitted --> Submitted: R03 打开冻结的输入原件
    Submitted --> Reviewable: R04 登记通过核验的交付
    Submitted --> Blocked: R05 标明交付缺项
    Reviewable --> Reviewable: R06 打开冻结的交付原件<br/>R07 拒绝已撤权的原件访问
    Rejected --> [*]
    Blocked --> [*]
```

| 边 | 可观察证据 |
| --- | --- |
| R01 | 工作区工单保存所选相对路径、名称和内容摘要。任务详情显示这些原件。 |
| R02 | 工作区外、丢失或无法读取的原件使提交失败，账本没有新增可执行工单。 |
| R03 | 替换输入路径上的文件后，从原工单下载所得字节仍与接单时的摘要匹配。 |
| R04 | 宿主从实际文件产生验收回执。工单详情列出通过核验的文件以及本次成果卡。 |
| R05 | 必交文件缺少或格式核验失败时，工单列出缺项并保持待补齐。 |
| R06 | 替换工作区的产物后，从该工单打开的仍是回执对应的字节。 |
| R07 | 撤销工作区绑定或文件授权后，原下载标识无法取回字节。 |

原件下载通过当前授权的工单和回执定位。显示名称、路径或摘要本身不提供访问权。旧工单沿用其已有来源和执行记录。工作区文件权限与个人卡片读写权限各自复核。

桌面从工作区内勾选材料。本版每单最多引用四份，支持每份 48 KiB 以内的 UTF-8 文本和 32 MiB 以内的 PDF。PDF 的原件和提取文字分别记录版本，扫描件提取不到文字时提示人工打开审阅。已核验的交付文件按实际格式下载，成果卡可以附指向本工单的原件入口。

从仓库根目录运行 `node dev/checks/platform/windows/workspace-delivery-contract.cjs --task-originals`，用实际宿主对照模型读取、账本及下载结果。运行 `node dev/checks/plugin/standard/ui/workspace-originals-contract.mjs` 复核桌面选取、预览和下载交互。

## 工单 Read 和 Shell 状态图

在实验室对话里发起整目录盘点。模型用 `read` 选择资料，用 `shell` 读取授权范围里的原件。第一条命令把中间结果写入 `/work`，后续命令或重启后的续办从同一工单目录取回。人从原对话收取完成的盘点结果。

```mermaid
stateDiagram-v2
    state "准备接单" as New
    state "按授权执行" as Active
    state "等候恢复" as Paused
    state "拒绝接单" as Rejected
    state "已撤销授权" as Revoked
    state "已交付" as Done
    [*] --> New
    New --> Active: F01 登记工单和可读范围
    New --> Rejected: F02 拒绝越界材料
    Active --> Active: F03 读取目录和原件<br/>F04 在工单目录保存并回读中间文件<br/>F05 拒绝越权路径和原件写入
    Active --> Paused: F06 暂停工单
    Paused --> Active: F07 重启后复用同一工单目录
    Active --> Revoked: F08 撤权后终止 Shell
    Active --> Done: F09 核验交付并回传原对话
    Rejected --> [*]
    Revoked --> [*]
    Done --> [*]
```

| 边 | 可观察证据 |
| --- | --- |
| F01 | 模型工具声明使用 `read` 和 `shell`。整目录工单读取当前工作区的许可范围，选定文件工单给 Shell 提供冻结原件。 |
| F02 | 提交工作区外材料失败，宿主账本无该项请求。 |
| F03 | 阅读工具有目录、文本或 PDF 页的来源证据。Shell 可读取 PDF 和 ZIP 成员等二进制原件。 |
| F04 | 第一条 Shell 调用写入 `/work`，另一调用读回相同字节，并能找到其宿主工单路径。 |
| F05 | Shell 写原件、越界链接、访问其他工作区及其他工单均失败。原件摘要保持一致。 |
| F06 | 工单状态和中间文件持久化，未完成的调用有终态或可核查记录。 |
| F07 | 重启实际宿主并恢复同一工单时，Shell 读取原中间文件。已选原件仍对应冻结版本。 |
| F08 | 宿主重新检查授权。运行中的 Shell 进程退出，后续读取被拒绝。 |
| F09 | 交付核验产生回执，原会话保存结果。目录盘点列出已确认原件及路径，明确记录打不开的范围。 |

Shell 的输入目录为只读 `/input`。宿主沿用工作区边界，排除私有路径、其他工作区和越界链接。可写的 `/work` 位于当前工单的宿主目录下。整目录任务另把实际工作区挂在 `/workspace`，读写方式取自建立工作区时保存的设置。选中文件任务的 `/workspace` 仍指向冻结材料。既有工单的冻结文本和旧工具回执通过兼容读取转到相同权限和审计规则。

## 工作区权限与 Shell 状态图

用户建立工作区时选择只读或读写。Chief 和 Staff 使用同一份工作区设置，关闭 OpenCode 后仍能执行工单。Chief 可修改自己已绑定工作区的读写方式，下一条命令按新设置运行。Shell 回执包含实际挂载方式、当前目录、限时和命令退出状态。批量 OCR 可在调用中指定更长限时。

```mermaid
stateDiagram-v2
    state "工作区只读" as ReadOnly
    state "工作区读写" as Writable
    state "命令运行" as Running
    state "命令结束" as Finished
    state "调用被拒绝" as Rejected
    [*] --> ReadOnly
    ReadOnly --> ReadOnly: P01 关闭 OpenCode 后执行读取
    ReadOnly --> Writable: P02 Chief 保存自己工作区的读写设置
    Writable --> Running: P03 Staff 继承读写并启动命令
    Running --> Finished: P04 实际工作区收到写入且私有路径被屏蔽
    Writable --> Rejected: P05 Staff 修改权限被拒绝
    Writable --> ReadOnly: P06 Chief 保存只读设置
    ReadOnly --> Rejected: P07 工作区写入被拒绝且工单目录可写
    Running --> Rejected: P08 执行中撤权终止进程
    Writable --> Finished: P09 自定义限时生效并返回超时类型
    Finished --> [*]
    Rejected --> [*]
```

| 边 | 可观察证据 |
| --- | --- |
| P01 | 两个旧 OpenCode 开关关闭，真实工作区工单仍取得 `read` 和 `shell` 并读到授权文件。 |
| P02 | 宿主验证当前执行者是该工作区 Chief。保存后读回 `agentDirectories[].writable=true`，其余绑定保持原值。 |
| P03 | Staff 的工具声明和实际挂载都显示 `/workspace` 读写。 |
| P04 | 工单命令写入 `/workspace` 后，宿主原路径出现相同字节。已有 `build`、`node_modules` 等生成目录继承读写设置，另一条命令能读回写入。私有文件、嵌套工作区和越界链接无法读取。 |
| P05 | Staff 没有权限管理参数，伪造调用被宿主拒绝，持久化设置保持原值。 |
| P06 | Chief 将既有工作区设为只读，宿主回读设置，后续调用重新取得只读挂载。 |
| P07 | 同一命令对 `/workspace` 写入失败，对 `/work` 写入成功。原件字节保持原值。 |
| P08 | 运行中的命令遇到绑定或读写变更后退出，后置标记未生成。 |
| P09 | `timeoutSeconds` 默认 35，可指定 1 至 300 秒。超时回执的错误类型为 `timeout`，普通非零退出为 `command_failed`。 |

执行节点的宿主身份决定是否允许管理权限。Chief 在 `shell` 调用中仅提交 `workspaceWritable` 时，宿主保存自己当前工作区的设置并返回确认；该调用不启动命令进程。路径和工作区身份均由宿主提供。普通命令使用 `command`，可另给 `timeoutSeconds`。修改权限与执行命令不可放在同一次调用。

源码列表为减少重复材料而省略的生成目录可以通过 `/workspace` 使用。`.git` 沿用工作区源码的明确私有路径规则，与凭据目录、敏感文件、宿主私有根和嵌套工作区一起屏蔽。Windows 目录联接的目标在沙箱命名空间内解析，无法通过越界目标读取宿主文件。

计划节点可指定 `actor` 为 `chief` 或 `staff`。需要先修改读写设置再执行时，由 Chief 节点保存设置，后继 Staff 节点继承。旧计划省略角色时仍沿用单节点 Chief、多节点 Staff 的规则。运行 `node dev/checks/platform/windows/workspace-shell-permissions-contract.cjs` 对照 P01–P09 核对宿主设置、进程终态和实际文件字节。
