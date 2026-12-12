# 表单控件视觉约定

中文 · [English](form-controls.en.md)

选择任务执行记录、模型或皮肤，以及在底部输入消息时，控件应呈现纯色底、清晰实线边框和可见的键盘焦点。2026-11-30，用户确认了这套设计，并要求作为后续维护的固定依据。本页记录约定、保留的特例和已确认的真实页面截图。

## 适用范围

约定适用于共享表单样式覆盖的原生 `select`、`textarea` 和文本类 `input`，包括 `.run-history-select`、设置页的模型与设备下拉框，以及底部 `#textInput`。应用内跟随皮肤的 CARD iframe 控件也使用这套规则；独立导出的 PDF、PNG 不因此被强制注入应用皮肤。

控件内部不得出现装饰竖线、双竖线、斜纹、网格、编织纹理或其他花纹。手写信笺输入框左侧原有的装饰线已经移除。页面纸张的装订线、正文引用线、皮肤背景图案属于各自内容或布局，不属于控件内部纹理，不随这次控件约定删除。原有信纸正文与页边线间距仍由专门的检查维护。

## 固定视觉规则

| 部位或状态 | 约定 |
| --- | --- |
| 普通底色 | 使用当前皮肤的纯色 `controls.surface`；`controls.texture` 固定为 `none`。文本输入框的背景图为 `none`，单选下拉框只保留功能性的细箭头。 |
| 普通描边 | `controls.borderWidth = 1`，`controls.borderStyle = "solid"`；显示为一条清晰实线。 |
| 基础圆角 | `controls.radius = 6`；下文的既有 composer 特例单独保留。 |
| 聚焦描边 | 使用皮肤的 `controls.focus` 颜色。键盘 `:focus-visible` 为 `2px solid`，`outline-offset: -2px`，与边缘贴合成单圈，不另画分离的外圈或双框。不能通过隐藏焦点来实现简洁。 |
| 下拉箭头 | 使用细的向下 chevron，不用实心小三角，也不增加装饰图案。多选或列表式 `select` 不强加单选箭头。 |
| 悬停与禁用 | 保留皮肤各自的纯色悬停、禁用底色、文字和边框；禁用状态可辨认，文字仍可读。 |
| 配色与可读性 | 保留每款皮肤的配色和现有对比度校验。浅色、深色与手写皮肤都应看清正文、边框、箭头、禁用状态和焦点。 |
| 系统高对比度 | 尊重 `forced-colors` 的系统配色及原生选择器；不为了自绘 chevron 覆盖系统可访问性行为。 |

声明位于各皮肤的 `skin.json.controls`，由[皮肤构建器](../../../../dev/build/build-skins.mjs)生成共享字段变量。[共享表单 CSS](../../../../plugin/standard/ui/resources/css/text-field.css)负责控件内部、箭头和焦点行为。新增皮肤也遵守本页，不能因为某个历史声明曾被解析而重新启用装饰纹理。

## Composer 的既有特例

基础圆角不能被理解为所有组件都要改成 `6px`。底部输入框保留既有组件造型：`minimal` 的 `.text-input` 圆角为 `8px`；`classic`、`handwritten_letter` 以及本次验收的其余皮肤使用现有 `16px` composer 规则。来源是 minimal 样式](../../../plugin/skin/minimal/skin.css)和[共享应用样式](../../../../plugin/standard/ui/resources/css/app.css)。

本次确认简化的是输入框内部纹理与描边／焦点关系，不统一重做 composer 圆角、按钮、纸张背景或正文排版。回归时分别核对基础下拉框与具体 composer 的实际样式，不用一条“所有 textarea 都是 6px”或“所有 textarea 都是 16px”的断言取代这些特例。

## 已确认的视觉基准

以下图片是 2026-11-30 实际应用页面的浏览器截图拼版，不是生成图。它们按原字节归档在本页的 `assets/`，与文档一起维护，不依赖某台电脑的外部证据目录。

### 三款正式皮肤的前后对比

普通态与键盘聚焦分别采集；底部输入框展示左侧近景，以便辨认内部竖线和外侧分离焦点圈的移除。完整输入框的右端没有画入这张近景，不能据此改变组件宽度或圆角。

![白色主题、黑色主题与手写信笺的下拉框及底部输入框：修改前后，分别展示普通态与键盘聚焦。](assets/form-controls-2026-11-30-release-before-after.png)

### 全部已验收皮肤

当时 active 目录包含 3 款正式皮肤与 12 款内测皮肤。总览展示每款下拉框和底部输入框的普通态、键盘聚焦。今后增加皮肤时按当前目录检查；不要把数量 15 当作永久白名单，也不要重新启用已退休皮肤。

![2026-11-30 的 15 款 active 皮肤控件总览：纯色内部、实线描边与贴边的键盘焦点。](assets/form-controls-2026-11-30-all-skins.png)

归档图片清单：

| 文件 | 字节数 | SHA-256 |
| --- | ---: | --- |
| `form-controls-2026-11-30-release-before-after.png` | 129589 | `871c6fc7ccdcb9e80247dd3671df366ad8feab5bc1ef7349d2d83f209edfcd19` |
| `form-controls-2026-11-30-all-skins.png` | 331771 | `4283481cf54985a9d8c1b4ea25d5e8db8fa07de76fef98f4748e79fe02b49590` |

## 浏览器验收与维护

检查当前目录中的全部 active 皮肤，包含正式与内测条目。至少覆盖桌面和 390 CSS 像素窄屏，并分别检查任务下拉框、设置下拉框和实际底部 `#textInput`。确认：

1. 普通态先把焦点移至稳定按钮，等待两帧，记录 `activeElement` 与 `:focus-visible`；截图不能带着输入光标却标成普通态。
2. 键盘聚焦实际可见，贴边单圈；原生选择、方向键和输入仍正常。禁用控件和窄屏下的边界、换行也要检查。
3. 控件内是纯色，输入框没有装饰竖线；皮肤外部背景与正文页边线仍按各自规则显示。
4. 原生选项弹层只有在真正打开、且截图确实包含弹层时才可声明已验收。不能把 `size` 列表或自制选项列表冒充原生展开。没有捕获到弹层时，明确范围并提供可交互的原生控件预览。
5. 修改前后使用相同页面、数据、视口和状态。保存输入摘要、实际截图与结果；源码变更后重新生成对应证据。

2026-11-30 的确认记录覆盖 36 个页面场景：15 款皮肤的桌面／窄屏修改后页面共 30 个，以及 3 款正式皮肤的修改前页面共 6 个。全部通过，普通态均无焦点，样式源码未漂移。三款正式皮肤的 Chromium 桌面原生展开截图已目视核对；这不代表 Windows 或 Android 的系统弹层已经过同样验收。

当前维护入口在仓库根目录运行：

```sh
control_assets="$(mktemp -d)"
node dev/build/assemble-web-assets.mjs "$control_assets"
REDUCTION_WEB_ASSETS="$control_assets" node --test dev/checks/dev/build/skin-catalog.test.mjs
REDUCTION_WEB_ASSETS="$control_assets" CHROME_PATH=/usr/bin/google-chrome \
  node dev/checks/plugin/standard/ui/control-contract.mjs build/reports/control-contract
npm run test:ui --prefix dev/checks -- --quick
```

上例为 Linux／WSL：`REDUCTION_WEB_ASSETS` 让定向检查读取本次临时资源，不覆盖别的构建；`CHROME_PATH` 指定浏览器。Windows PowerShell 使用同名的 `$env:REDUCTION_WEB_ASSETS`、`$env:CHROME_PATH` 环境变量，浏览器默认是 Edge。`test:ui -- --quick` 是现有聚合入口；构建期结构校验与浏览器控件检查都已接入。

[控件浏览器检查](../../../../dev/checks/plugin/standard/ui/control-contract.mjs)核对控件状态；[信纸间距检查](../../../../dev/checks/plugin/standard/ui/letter-spacing.mjs)维护仍保留的纸面边线。[UI 测试说明](../../../../dev/checks/plugin/standard/ui/README.md)提供聚合入口和证据目录约定。

发生视觉回退时，先按本页和已确认图片定位声明或共享 CSS 的偏差。不能只替换截图，让不符合本页的样式变成“通过”。新的明确设计决定需要同时更新约定、参考图和对应检查；旧日期图片保留其历史含义。
