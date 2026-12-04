# CARD 表格选择、合并单元格与完整编辑操作需求

**用途：** 交给 GPT 作为 CARD 表格能力扩展的工作说明。  
**基线：** 现有 CARD HTML 表格、`blocks:true` 目录、`tableRef` / `cellRef` / `revision`、`table.cell.replace` / `table.cells.replace` / `table.reconcile`。  
**目标：** 在现有 CARD 设计上补齐单元格/区域选择、合并/取消合并和结构化编辑，不另造表格格式。

## 1 当前实现

现有协议已经有：

- 稳定表引用 `data-card-table-ref`
- 稳定单元格引用 `data-card-cell-ref`
- `blocks:true` 返回表格目录、列名、每格文本和引用
- `table.cell.replace`
- `table.cells.replace`
- `table.reconcile`
- `revision`、`old`、`text` 校验
- 批量原子写入和操作回执

当前限制：

- `CardTableEdits.requireEditableCardTable()` 拒绝任何 `rowspan` / `colspan`、嵌套表和隐式边界。
- 表格编辑只支持纯文本单元格替换。
- 没有“选择”“区域”“合并”“取消合并”“插入/删除行列”等一等操作。
- `blocks:true` 不返回合并区域、覆盖关系或选择范围。
- 现有测试明确断言合并/跨列表格返回 `table_structure_unsupported`；扩展后必须替换这些断言。

## 2 设计目标

1. 把“选择”和“合并单元格”变成表格协议的正式概念，而不是 UI 临时状态。
2. 合并单元格不再整体拒绝；只拒绝真正无法安全表达的结构。
3. 所有写操作继续满足：同一张表、同一 revision、旧值校验、原子提交、可 reconcile。
4. 保持现有简单表格和现有 `table.cell.replace` / `table.cells.replace` 调用兼容。
5. 表格工具描述、CARD 文档和测试一起更新，不能只改实现。

## 3 非目标

以下不作为本次默认要求，除非后续单独设计：

- 嵌套表格
- 任意 HTML/CSS 注入
- 公式引擎
- 单元格内嵌图片、音视频、图表组件
- 任意富文本编辑器
- 跨卡片、跨表格的区域操作

单元格内联格式（粗体、对齐、边框、底色）可以作为后续阶段；不要让“支持格式”变成绕过 CARD 安全边界的任意 HTML 编辑。

## 4 逻辑表格模型

必须把 DOM 表格映射成从 1 开始的逻辑网格：

- 行：`row = 1..rows`
- 列：`column = 1..columns`
- 锚点单元格：实际存在 `td/th` 元素，拥有 `cellRef`
- 覆盖槽位：被 `rowspan` / `colspan` 覆盖、逻辑上存在但没有独立 DOM 单元格的位置
- 合并区域：由锚点、`rowSpan`、`colSpan` 和覆盖槽位共同描述

要求：

- 一个 `cellRef` 只标识锚点单元格，不标识被覆盖槽位。
- 对覆盖槽位的读写必须归一到锚点，或明确返回 `cell_covered`。
- `blocks:true` 必须返回逻辑行列、`rowSpan`、`colSpan`、`anchorCellRef`、`coveredBy` / `mergedRange` 等事实。
- 任何行列操作后，逻辑网格和 DOM 结构必须一致；不能留下半合并结构。
- 表格目录中的 merge 信息必须足以重建选择、校验和 UI 高亮。

建议目录项：

```json
{
  "row": 2,
  "column": 2,
  "cellRef": "…",
  "text": "",
  "editable": true,
  "rowSpan": 2,
  "colSpan": 2,
  "anchorCellRef": "…",
  "coveredBy": null
}
```

覆盖槽位可返回：

```json
{
  "row": 3,
  "column": 3,
  "cellRef": null,
  "anchorCellRef": "…",
  "coveredBy": "…"
}
```

最终字段名由实现统一，但语义必须是“锚点 + 覆盖关系 + 逻辑坐标”。

## 5 选择模型

选择是请求/响应中的临时结构，不是持久业务身份。

必须支持：

- 单格选择：`cellRef`
- 矩形区域选择：锚点到焦点的逻辑范围
- 行/列选择：整行、整列或连续行列
- 选择归一化：反向拖选、跨合并区域时统一成规范矩形
- 选择与 revision 绑定；revision 变化后旧选择失效

推荐请求结构：

```json
{
  "selection": {
    "tableRef": "…",
    "anchor": {"cellRef": "…"},
    "focus": {"cellRef": "…"}
  }
}
```

或使用逻辑坐标：

```json
{
  "selection": {
    "tableRef": "…",
    "start": {"row": 2, "column": 2},
    "end": {"row": 3, "column": 4}
  }
}
```

要求：

- `cellRef` 与行列坐标只能选一种，不能混用。
- 区域必须是矩形；非矩形选择必须由 UI 归一化或明确拒绝。
- 选择覆盖合并单元格时，以锚点参与编辑；不能把同一个合并区域重复计算成多个可写目标。
- 选择不持久化到 CARD 正文；不得为了保留选择写入新的永久 data 属性。

## 6 操作集合

### 6.1 读取与描述

保留 `blocks:true` 作为表格目录入口，并增加：

- 选择描述：返回规范化范围、逻辑单元格、锚点、合并区域和可编辑性
- 必要时提供只读 `table.range.describe` 或等价查询

读取必须只读，不创建选择身份，不写 revision，不产生写入回执。

### 6.2 单元格与区域替换

保留：

- `table.cell.replace`
- `table.cells.replace`

扩展：

- `changes` 中允许 `cellRef`、`row + column` 或 `selection` / `range`。
- 一个区域替换必须展开成明确的逻辑目标；对合并区域只写锚点。
- 同一批不能重复写同一个锚点。
- 继续使用 `old` 和 `text` 做精确校验。
- 保持 1..128 项上限，或明确调整上限。
- 所有目标先全部校验，再一次性提交；任何一项失败整批不写入。

建议区域项：

```json
{
  "range": {
    "start": {"row": 2, "column": 2},
    "end": {"row": 3, "column": 4}
  },
  "old": [["A", "B"], ["C", "D"]],
  "text": [["1", "2"], ["3", "4"]]
}
```

如果二维 `old/text` 过于复杂，可要求区域操作只用于清空、合并或统一填充；普通逐格替换继续使用 `cellRef`。

### 6.3 合并与取消合并

新增：

- `table.merge`
- `table.unmerge`

`table.merge`：

- 只接受同一张表内的矩形选择。
- 不能跨表、不能部分覆盖已有合并区域。
- 目标区域不能与现有合并结构交叉。
- 合并后锚点为选择左上角。
- 多个非空单元格的内容冲突必须明确处理：
  - 默认拒绝 `merge_text_conflict`，要求调用方传 `text`；或
  - 明确指定保留哪个锚点文本。
- 合并后设置锚点 `rowspan` / `colspan`，覆盖槽位不再作为独立单元格存在。
- 必须返回新的 revision、`tableRef`、锚点 `cellRef`、合并范围和更新后的文本。

`table.unmerge`：

- 接受合并区域内的任意锚点或覆盖槽位，归一到锚点。
- 恢复矩形单元格；锚点文本保留，其他新单元格为空。
- 必须返回新的 revision、恢复后的单元格列表和引用。
- 不允许取消不存在合并的单元格，或返回明确 `not_merged`。

示例：

```json
{
  "action": "table.merge",
  "tableRef": "…",
  "revision": "…",
  "selection": {
    "start": {"row": 2, "column": 2},
    "end": {"row": 3, "column": 4}
  },
  "text": "可选：合并后的锚点文本"
}
```

### 6.4 行列结构操作

新增：

- `table.row.insert`
- `table.row.delete`
- `table.column.insert`
- `table.column.delete`

要求：

- 插入/删除后保持所有现有合并区域的语义。
- 插入到合并区域内部时，扩展相应 span；不能产生半个合并。
- 删除只覆盖合并区域的一部分时，必须拒绝 `merge_split_unsupported`，除非操作明确要求拆分并同时提供取消合并规则。
- 删除整行/整列时，若会删除锚点，必须先决定合并区域如何收缩；不能静默破坏结构。
- 行列操作必须返回新的 revision 和受影响单元格/合并区域。
- 空表格、删除最后一行/列、表头与表体边界都要有明确结果。

可选后续：

- `table.row.move`
- `table.column.move`
- `table.resize`
- `table.range.clear`
- `table.range.fill`

这些也遵循同一 revision、原子性和 reconcile 规则。

### 6.5 操作回执

所有写操作沿用现有回执机制：

- 提交成功返回新 `revision`、`tableRef`、受影响单元格、合并区域和 `operationId`。
- 失败返回稳定错误码和可读提示。
- `table.reconcile` 继续只读查询，不能因为查询而写表。
- 相同 operation 的重复提交必须可安全识别，不产生重复结构变更。
- 任何失败都不能留下半合并、半插入或部分文本更新。

## 7 错误码

至少需要区分：

- `version_conflict`
- `table_ref_invalid`
- `cell_ref_invalid`
- `cell_covered`
- `cell_not_found`
- `range_invalid`
- `range_non_rectangular`
- `duplicate_cell`
- `old_mismatch`
- `merge_conflict`
- `merge_partial_overlap`
- `merge_text_conflict`
- `not_merged`
- `merge_split_unsupported`
- `table_structure_unsupported`
- `invalid_arguments`
- `invalid_cell_text`
- 现有 `operationId` / reconcile 相关错误

`table_structure_unsupported` 只用于真正无法安全处理的嵌套表、隐式边界、损坏 DOM 等；不能再用于所有带 `rowspan` / `colspan` 的表格。

## 8 UI 与交互要求

CARD 表格编辑界面需要支持：

- 单击选中单元格
- 拖选矩形区域
- Shift 连选
- 方向键移动选择，Shift + 方向键扩展
- 合并区域的整体高亮与锚点提示
- 合并、取消合并、清空、插入/删除行列的工具栏或菜单
- 选中合并区域时，不把覆盖槽位显示成可独立编辑的单元格
- 编辑后只提交协议请求，不直接改 DOM 作为最终事实
- revision 变化、保存失败、冲突时丢弃旧选择并提示重读
- 键盘焦点、读屏标签和禁用状态
- 复制选中区域时按实际逻辑值复制，不重复覆盖槽位

如果现有编辑器只支持文本直接编辑，必须先补选择模型和提交协议，再接 UI；不能只做 DOM 选区然后绕过 CARD 工具。

## 9 兼容与迁移

- 现有纯文本、无合并表格必须继续使用原 `table.cell.replace` / `table.cells.replace` 行为。
- 首次读取旧表仍可使用 revision 临时引用；第一次成功写入时持久化表/单元格身份。
- 已有 `rowspan` / `colspan` 表格不再整体拒绝，必须能读取目录并执行允许的操作。
- 没有持久 `cellRef` 的合并单元格在首次读取时生成当前 revision 引用，首次写入后固化。
- 旧测试中“合并/跨列必须拒绝”的断言要改成“可读取、可安全编辑”；嵌套表仍保留拒绝。
- 文档需同步更新：
  - `plugin/standard/cards/format/component-operations.md`
  - `plugin/standard/cards/format/html-components.md`
  - `plugin/standard/cards/tools/src/CardTool.kt` 的工具说明
  - `CardTableProtocol` 的 schema 与提示

## 10 测试与验收

必须覆盖：

1. 无合并表格的现有单格/批量行为不回归。
2. 逻辑网格映射：`rowspan` / `colspan` 的锚点和覆盖槽位。
3. 单格选择、矩形选择、反向选择、跨合并选择。
4. 合并：矩形合并、文本冲突、部分重叠、跨表。
5. 取消合并：锚点/覆盖槽位输入、恢复后的单元格和引用。
6. 行列插入/删除：合并扩展、合并部分删除拒绝、表头/表体边界。
7. 批量原子性：任一 `old`/结构校验失败，全部回滚。
8. 旧 revision、旧 cellRef、重复目标、覆盖槽位写入。
9. `table.reconcile` 幂等和迟到回执。
10. 图表表格编辑后仍能重算 `data-chart`。
11. UI：鼠标拖选、键盘选择、合并/取消合并、冲突后选择失效。
12. 权限：只读入口不能调用写操作；跨卡/跨表引用拒绝。

现有测试入口：

- `plugin/standard/cards/format/test/kotlin/CardComponentsTest.kt`
- `dev/checks/integration/desktop-windows/test/integration/cards/CardComponentOperationsContract.kt`
- `dev/checks/integration/desktop-windows/test/integration/cards/WorkspaceCardCommitContract.kt`
- CARD 浏览器/renderer 测试

## 11 交付顺序

### 阶段 1：模型与读取

- 逻辑网格、锚点/覆盖槽位
- `blocks:true` 返回合并事实和范围
- 选择描述
- 兼容旧表

### 阶段 2：合并与区域编辑

- `table.merge`
- `table.unmerge`
- 区域替换/清空
- 错误码、回执、reconcile

### 阶段 3：行列结构

- 插入/删除行列
- 合并区域收缩/扩展规则
- 结构冲突拒绝

### 阶段 4：UI 与文档

- 选择交互
- 合并工具栏
- 工具描述、CARD 文档、测试更新

## 12 不能接受的实现

- 只把 `rowspan` / `colspan` 从拒绝列表删掉，但选择和编辑仍按 DOM 单元格数计算。
- 合并后保留多个可独立写入的覆盖槽位。
- 只在 UI 改 DOM，不提交 CARD 协议。
- 合并/行列操作失败后留下半张表。
- 用 `table_structure_unsupported` 继续拒绝所有合并表格。
- 为了支持合并而引入第二套表格数据模型或绕过 `revision` / `old` / 回执。
