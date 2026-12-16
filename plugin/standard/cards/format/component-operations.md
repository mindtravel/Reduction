# CARD 组件操作与能力

在卡片中选中图片，可以在它前后插入段落、在同一容器内移动，或把它设为私密。选中私密组只解除这一层时，内部的私密组仍保留。工具先读取当前组件引用，再通过正式 `card` 工具提交操作，卡库负责权限、版本和持久化。

## 能力矩阵

`resources/com/mindtravel/reduction/plugin/standard/cards/format/component-capabilities.json` 是 JVM 与浏览器共同的组件能力声明。浏览器模块由它生成；一致性检查拒绝过期的生成文件。目录选择、隐私包裹、移动、插入锚点、公开复制和文字编辑分别声明能力，不能把能显示的节点全部当成可移动或可复制节点。JVM 的组件目录、隐私包装和文字标注直接读取同一份声明，不再另存选择器。`privacyWholeUnits` 只属于浏览器隐私控件，用于把整张表或整个 figure 当成一个操作单位；JVM 不参与该界面选择。父子边界与当前私密状态仍须在执行时检查。

| 组件 | 目录与隐私 | 移动与插入 | 文字编辑 | 公开复制 |
| --- | --- | --- | --- | --- |
| 段落、标题、源码块 | 可选，可包裹 | 独立组件且同父容器 | 普通文字可改，混排需定位原句 | 从完整公开正文取得 |
| 表格、图表、figure、图片、音视频 | 整体可选，可包裹 | 同父容器，空元素用原始开始标签范围 | 表格通过单元格；媒体不能冒充文字块 | 依据公开投影和原件权限 |
| PDF／附件组、列表、details | 组可选，可包裹 | 同父容器，不能拆坏内部结构 | 内部可编辑节点另行定位 | 公开组件或其公开子块 |
| 链接 | 可选，可包裹 | 不作为任意块插入或移动锚点 | 文本可改 | 仅公开链接文字 |
| 私密容器 | 可选；可解除选中层 | 保持完整容器及同父边界 | 旧单行纯文字兼容；复杂组定位子组件 | 只能复制其投影后仍公开的部分 |

`bounds` 统一处理明确开闭元素和 HTML 空元素，裸 `img` 没有结束标签不构成错误。隐式修复出来的非空元素边界仍拒绝修改。目录返回的能力只描述组件类型，无法越过卡库权限、过期引用或父容器限制。

组件引用同时绑定正文和能力声明文件的 SHA-256。即使正文没有改变，只要能力声明发生变化，旧引用也必须重新读取；不能让新增的前置组件把旧序号悄悄指向另一段内容。摘要由运行时读取的声明字节自动计算，无需另外维护版本常量。

## 读卡和写错参数

模型要读一张卡的正文时只传卡名，需要源码和版本时把 `source` 放在 `do` 里。若模型把 `source` 放到顶层，或给了空的 `do`，工具不执行读写，卡库保持原样，失败回执直接给出这两种最短写法。写入仍按原规则严格校验，不会为了兼容而接受错误位置。

```mermaid
stateDiagram-v2
    state "等待卡片调用" as Ready
    state "已返回卡片正文" as Read
    state "已返回源码与版本" as Source
    state "已拒绝且卡库未变" as Refused
    [*] --> Ready
    Ready --> Read: CR01 只传 card 读取正文和版本
    Ready --> Source: CR02 do 内 source=true 读取源码和版本
    Ready --> Refused: CR03 顶层放 source 等字段，回执给出最短读法和读源码写法
    Ready --> Refused: CR04 do 为空或缺少操作，回执给出最短读法和读源码写法
    Ready --> Refused: CR05 写入参数非法，严格拒绝且不改卡
    Read --> [*]
    Source --> [*]
    Refused --> [*]
```

模型实际收到的声明和失败回执由 `CardDeclarationAuthorizationTest`、`CardReadReceiptTest` 和 `CardOperationTest` 核对。

## 卡片改名与换文件夹

卡片改名或换文件夹时，界面和模型都只把「上次读到的版本」交给卡库：卡库核对版本、重名、内置卡和提示词卡限制后，用同一个改名入口更新同一张卡。卡片链接保存的是卡片 ID，所以改名后其他卡片里指向它的链接、对话里的旧链接都仍打开这张卡；旧名字只在卡库已有的路径记录里用于提示「已改名为 X」。模型用 `{"card":"卡名或#card=ID","do":{"rename":"新名字","revision":"读卡得到的版本"}}` 改卡名，用 `{"card":"卡名或#card=ID","do":{"moveFolder":"目标文件夹","revision":"读卡得到的版本"}}` 换文件夹；改名只改卡名（不含 `/`），换文件夹保留卡名。`moveFolder` 避开已被卡内组件移动占用的 `move`。

```mermaid
stateDiagram-v2
    state "等待改名请求" as Ready
    state "卡片已改名" as Renamed
    state "重名，原卡未变" as Conflict
    state "卡片不存在" as Missing
    state "不许改，原卡未变" as Forbidden
    state "版本已变，原卡未变" as Stale
    [*] --> Ready
    Ready --> Renamed: RN01 按当前版本改名成功<br/>RN06 模型改名成功<br/>RN07 模型换文件夹成功
    Ready --> Conflict: RN02 重名返回已有卡片
    Ready --> Missing: RN03 卡片不存在并指出改后的名字
    Ready --> Forbidden: RN04 内置卡或流程提示词卡不许改
    Ready --> Stale: RN05 版本已变
    Renamed --> [*]
    Conflict --> [*]
    Missing --> [*]
    Forbidden --> [*]
    Stale --> [*]
```

| 边 | 从实际卡库、工具回执和存储读到的证据 |
| --- | --- |
| RN01 | 改名回执返回 `status=renamed`、同一卡片 ID、新旧名字和新版本；库中只有新名字下有这张卡，正文和附件不变。 |
| RN02 | 目标位置已有另一张卡时返回 `path_conflict`，回执包含已有卡的 ID 和名字；两张卡都保持原样。 |
| RN03 | 不存在的名字返回 `not_found`；旧名字在卡库已有的路径记录里时，回执指出卡片已改名为当前名字。 |
| RN04 | 内置程序卡和模型不能修改的流程提示词卡返回 `forbidden` 和原因，原卡不变。 |
| RN05 | 提交的版本与当前版本不同时返回 `version_conflict`，原卡不变，提示重新读取。 |
| RN06 | 模型 `rename` 动作用读卡得到的同一个 `revision` 改卡名，回执带新名字和新版本。 |
| RN07 | 模型 `moveFolder` 动作用同一个 `revision` 换文件夹，卡名、ID 和正文不变。 |

模型动作和卡库入口由隔离卡库与真实工具回执核对；界面上的改名与正文保存分开提交，改名被拒绝时正文仍已保存，原因显示在名字旁。

## 正式工具入口

- `{"card":"卡片ID","do":{"blocks":true}}` 返回当前组件目录和引用。
- 追加二级标题用 `{"card":"卡片ID","do":{"text":"小标题","style":"h2"}}`。`text` 按纯文本保存，省略 `style` 写为段落。写入后用 `blocks` 核对组件的 `tag`。
- `ref` 或 `target` 与 `text` 一起使用时只修改原组件的文字。所有修改已有卡片正文的操作都要带读取时的版本：`blocks` 或 `source` 返回的 `revision`；用 `ref` 或 `at` 定位组件时，引用本身也绑定读取时的正文版本。版本过期或缺失会拒绝并提示重新读取，不会用旧内容覆盖用户刚写的内容。要把已有段落改成标题，先读取 `source` 和 `revision`，再用 `replace` 提交完整正文及该版本。整卡的 `create` 和 `replace` 接受 HTML 或 Markdown。
- 带出处的引用用 `{"card":"卡片ID","do":{"quote":"引文","source":"https://example.org/report"}}`。只读卡片正文和版本用 `{"card":"卡片ID"}`；读完整源码和版本用 `{"card":"卡片ID","do":{"source":true}}`，与 `import` 或 `importMarkdown` 同用时 `source` 传挂载目录名。
- `{"card":"卡片ID","do":{"ref":"当前引用","private":true}}` 包裹完整组件；`false` 只解除所选隐私容器。
- `{"card":"卡片ID","do":{"components":[{"type":"text","text":"私密说明"},{"type":"media","id":"本卡附件ID"}]}}` 新建私密组，子项允许继续嵌套 `type:private`。
- 组内媒体由宿主递归解析，必须属于当前卡片；无效、其他卡片或不存在的 ID 都在保存前拒绝。纯组件核心只使用宿主提供的类型映射，不自行读取文件或扩大授权。
- 旧 `target + text` 与 `ref + old + text` 仍可修改单行私人备注，保留容器和其他字节。复杂容器不允许被一句文字替换而丢掉其他组件。

## 表格组件协议

如果已经读取整卡源码，响应中的 `tableDirectory` 提供同一版表格目录。用其中的 `revision`、表与格引用直接编辑即可。源码顶层的 `revision` 用于整卡替换。

先读 `blocks:true`，使用同次返回的 revision、tableRef、cellRef 和单元格原文。单格替换示例为 `{"action":"table.cell.replace","tableRef":"…","row":2,"column":"负责人","old":"小李","text":"小王","revision":"…"}`。行列从 1 开始，列也可用唯一的表头。多格用 `table.cells.replace`，传入同一张表、同一版本和 `changes:[{"cellRef":"…","old":"小李","text":"小王"}]`。所有旧值都匹配才保存。纯文本锚点可以直接编辑；写覆盖坐标返回 cell_covered。目录按表体行列列出实际锚点、rowSpan 和 colSpan，覆盖位置由跨度推导。旧的行标签和位置编辑入口仅适用于简单表。

结构操作使用 tableRef、revision 和 selection。start/end 均为坐标或均为 cellRef。table.range.describe 只读返回归一化范围、锚点引用和 partialMerge。table.merge 保留左上格身份，唯一非空文本自动移入锚点；多个非空格需要显式 text。部分相交整笔拒绝。table.unmerge 可指定覆盖坐标，保留锚点并为其余空格分配新引用。结构写入沿用 operationId 和 table.reconcile。

行列从表体第一个位置开始编号。多行或带跨度的表头请用列号或 cellRef。单次合并最多涉及 128 个锚点、4096 个逻辑位置，取消合并最多生成 4096 格。嵌套表、跨行组、图表结构变更以及会丢失格式或属性的合并会被拒绝。

旧表首次读取使用当前版本的临时引用；第一次成功写入时持久化其表与单元格身份，此后改文字或移动行仍能按引用定位。丢失回复或收到 reconcile_write 后，用 `{"action":"table.reconcile","operationId":"…"}` 查询该卡持久回执。confirmed 表示已经提交；当前值以最新 blocks 为准。没有回执时，先核对当前版本与原值。相同请求可安全重发。

```mermaid
stateDiagram-v2
    state "读取当前版本" as Read
    state "整批已提交" as Saved
    state "原卡未变" as Rejected
    state "已核对回执" as Checked
    [*] --> Read
    Read --> Saved: CT01 精确单格提交<br/>CT02 原子批量提交
    Read --> Rejected: CT03 冲突保留原文
    Read --> Checked: CT04 核对提交回执
    Saved --> [*]
    Rejected --> [*]
    Checked --> [*]
```

## 组件提交状态

```mermaid
%%{init: {"state": {"useMaxWidth": false}}}%%
stateDiagram-v2
    state "已取得当前组件引用" as Ready
    state "卡库已保存修改" as Saved
    state "拒绝且原卡未变" as Rejected
    [*] --> Ready
    Ready --> Saved: CO01 正式工具保存隐私包裹<br/>CO02 正式工具保存单层解除<br/>CO03 合法嵌套媒体组已保存<br/>CO07 单行私密备注修改保留边界<br/>CO08 裸图片定位与移动保留原件<br/>CO09 声明标题样式并保存标题<br/>CO10 带出处的引用保存
    Ready --> Rejected: CO04 权限拒绝且卡库未变<br/>CO05 过期引用拒绝且卡库未变<br/>CO06 非本卡媒体拒绝且卡库未变<br/>CO11 文字替换中的样式被拒绝
    Saved --> [*]
    Rejected --> [*]
```

## 验收

核心矩阵检验目录、包裹、解除、插入、移动及文字修改。浏览器矩阵检验链接和各类组件的隐私控件。正式工具契约通过 `WorkspaceTools` 和 `ToolRegistry` 验证模型声明、执行动作并读回隔离卡库。标题和带出处的引用需要同时通过参数校验与结构回读。权限拒绝、过期引用、外来附件和无效样式修改保留原文与原件列表。真实观察记录覆盖 CO01—CO11，删去拒绝记录或把拒绝改成成功时校验必须失败。
