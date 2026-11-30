---
name: reduction-visual-style
description: 提炼 Reduction 当前皮肤、表单控件与页面布局的视觉规则，包含默认手写信笺、白色和黑色正式皮肤，以及用户在 2026-11-30 确认的纯色实线控件规范。Use when reviewing Reduction UI against the approved interface and visual references.
---

# Reduction 视觉规范

中文 · [English](SKILL.en.md)

## 何时用

- 为 Reduction 新增页面、项目主页、发布页、卡片模板或说明图。
- 需要判断某个按钮、输入框、弹层、状态色是否和现有界面一致。
- 需要把现有界面提炼成可复用规则，而不是凭感觉配色。
- 需要同时照顾桌面、手机、键盘操作和减少动效偏好。

不用于：给第三方项目套 Reduction 外观；改动现有产品视觉方向；在没有证据时补充品牌色、字体或图标体系。

## 边界与许可

- 规则只来自仓库现有样式和已公开页面。找不到的设计决策写“未定义”，不猜。
- 沿用项目 [MIT License](../../../../LICENSE)。界面截图与样式源码同属该仓库；第三方组件许可证见 [docs/overview/THIRD_PARTY.md](../../../overview/THIRD_PARTY.md)。
- 本技能只做整理与预筛，不替人决定品牌方向、信息架构或发布范围。

## 当前皮肤与表单控件约定

当前默认／回退皮肤为 `letter-paper`（手写信笺），正式目录还包含 `minimal`（白色主题）和 `classic`（黑色主题），另有 active 内测皮肤。[皮肤构建器](../../../../dev/build/build-skins.mjs)统一生成目录与资源；缺少所选皮肤时保留用户选择并临时回退，不把目录写死成两个值。

2026-11-30 用户确认的[表单控件视觉约定](../../../plugin/skin/form-controls.md)及仓库内截图是当前依据：控件内部纯色、无装饰线与纹理，1px 实线，基础圆角 6px，贴边的 2px 键盘焦点（`outline-offset: -2px`），细 chevron。保留 minimal composer 8px、其他既有 16px 等特例；纸面装订线和正文引用线不属于控件内部，不随之删除。

配色继续跟随当前皮肤。下文含旧 Android assets 路径的行号与非表单组件数值记录历史布局；当前表单声明、焦点和截图以本节链接的约定、`plugin/skin/` 及共享表单 CSS 为准。

## 1. 配色参考（原主题历史记录）

| 令牌 | 值 | 用途 | 源码 |
| --- | --- | --- | --- |
| `--bg` | `#000000` | 页面底色、代码块、主操作反白 | `platform/android/src/main/assets/css/app.css:3` |
| `--panel` | `#0E0E0E` | 面板、气泡、卡片底 | `platform/android/src/main/assets/css/app.css:4` |
| `--panel-2` | `#1A1A1A` | 次级按钮、悬停、菜单 | `platform/android/src/main/assets/css/app.css:5` |
| `--text` | `#F2F2F2` | 主文字、主操作背景 | `platform/android/src/main/assets/css/app.css:6` |
| `--muted` | `#8A8A8A` | 说明、标签、未激活状态 | `platform/android/src/main/assets/css/app.css:7` |
| `--accent` | `#FFFFFF` | 焦点、强调、反白文字 | `platform/android/src/main/assets/css/app.css:8` |
| `--accent-soft` | `rgba(255,255,255,0.14)` | 轻量填充、选中底 | `platform/android/src/main/assets/css/app.css:9` |
| `--border` | `rgba(255,255,255,0.08)` | 分隔线、卡片边框 | `platform/android/src/main/assets/css/app.css:11` |

补充色只用于状态，不作为大面积品牌色：

| 状态 | 值 | 源码 |
| --- | --- | --- |
| 运行 / 提醒 | `#B07A4A` | `platform/android/src/main/assets/css/app.css:119`、`:342` |
| 成功 / 在线 | `#4CAF50` | `platform/android/src/main/assets/css/app.css:122`、`:343` |
| 失败 / 危险 | `#C05050` | `platform/android/src/main/assets/css/app.css:123`、`:446` |
| 就绪 / 冷状态 | `#8FA6C6`、`#9FB6D4` | `platform/android/src/main/assets/css/app.css:120`、`:177` |

原则：黑底承托深灰面板，白色只给主文字与主操作，灰色承担层级。不要引入第二个高饱和主色；状态色面积要小，并同时给文字或形状。以上颜色与状态色用于原主题；白色主题（minimal）改成白底黑字与灰阶状态（见上一节），不要把这里的暖色和深色底当作默认。

## 2. 字体与排版

- 字体栈沿用系统字体：`-apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, "Noto Sans CJK SC", sans-serif`。源码：`platform/android/src/main/assets/css/app.css:21`。
- 等宽字体只给代码、时间、编号：`ui-monospace, SFMono-Regular, Menlo, Consolas, monospace`。源码：`platform/android/src/main/assets/css/app.css:136`、`:223`。
- 手机正文约 `15px`，行高 `1.65`；气泡 `15px`；页签 `15px`；设置标题 `18px`、字重 `700`；辅助文字 `11–13px`。源码：`platform/android/src/main/assets/css/app.css:1039–1045`、`:492`、`:981`、`:704`、`:131`。
- 短窗口桌面面板才比手机更紧凑：在 `@media (max-height: 600px)` 下页签变 `14px`，顶栏内边距更小；常规桌面页签仍沿用 `15px`。源码：`platform/windows/resources/desktop.css:60–68`、`platform/android/src/main/assets/css/app.css:981`。
- 大标题不要用全大写中文；英文 eyebrow 可以用 `letter-spacing: 0.08–0.12em`，但只作标签。

## 3. 圆角与间距（原主题）

表单控件以当前视觉约定为准。下表中的非表单组件数值是原主题（classic）的历史布局参考；不要把按钮、气泡与表单输入的圆角混为一条规则：

| 场景 | 圆角 | 源码 |
| --- | --- | --- |
| Logo 方框 | `11px` | `platform/android/src/main/assets/css/app.css:286` |
| 图标按钮、Toast、状态块 | `12px` | `platform/android/src/main/assets/css/app.css:308`、`:812` |
| 胶囊标签 | `999px` | `platform/android/src/main/assets/css/app.css:95`、`:146` |
| 当前表单输入与下拉框 | `6px` 基础 token | `plugin/standard/ui/resources/css/text-field.css`、`plugin/skin/*/skin.json` |
| 主/次按钮（历史参考） | `13px` | `platform/android/src/main/assets/css/app.css:748` |
| 新建卡片虚线块、录音条 | `14px` | `platform/android/src/main/assets/css/app.css:1020`、`:634` |
| 底部 composer（minimal） | `8px` | `plugin/skin/minimal/skin.css` |
| 底部 composer（classic、letter-paper 等） | `16px` | `plugin/standard/ui/resources/css/app.css` |
| 发送／麦克风按钮（历史参考） | `16px` | `platform/android/src/main/assets/css/app.css:592` |
| 消息气泡 | `18px` | `platform/android/src/main/assets/css/app.css:488` |
| 空状态图标（`.empty-icon`）、底部面板 | `24px` | `platform/android/src/main/assets/css/app.css:395`、`:691` |

间距以 `8 / 12 / 16 / 20 / 24` 为主；局部会用 `6 / 7 / 9 / 10 / 15 / 18` 做微调，`48` 多用于控件高度而不是间距。手机页边距常见 `20px`，卡片列表行内边距 `15px 0`；桌面面板页边距更小。源码：`platform/android/src/main/assets/css/app.css:1001`、`:1006`、`:1043`、`:1180`。不要用没有理由的随机值堆版式。

白色主题（minimal）的 composer 保留 `8px`，共享表单字段使用基础 `6px`。Logo、按钮、气泡和面板沿各自组件规则维护；不要把旧的 `.field input/select = 8px` 覆盖重新应用到当前控件。[当前 minimal 样式](../../../../plugin/skin/minimal/skin.css)

## 4. 主操作与次操作

- 主操作：白底黑字。源码：`platform/android/src/main/assets/css/app.css:598`、`:754`。按钮高度 `46px`，圆角 `13px`，字重 `600–700`。
- 次操作：透明或 `--panel` 底，细边框，文字为 `--text`。源码：`platform/android/src/main/assets/css/app.css:756–760`。
- 文本操作：无边框、`--muted` 或白色，最小点击区建议 `28–40px`。源码：`platform/android/src/main/assets/css/app.css:653`、`:1038`。
- `opacity: 0.35` 是历史按钮禁用样式记录，不是表单控件规则。当前表单使用皮肤的禁用底色、文字和边框，保持文字可读。
- 危险操作不靠红色大面积铺底；现有界面用文字色或细边框表达。源码：`platform/android/src/main/assets/css/app.css:653`、`:660`。
- 同一屏最多一个实心白主操作。其他操作降为描边、文本或图标。
- 白色主题（minimal）把主操作反转为黑底白字（`--text` 作背景、`--bg` 作文字），同一屏仍最多一个实心主操作。

## 5. 焦点与键盘

当前表单控件的焦点跟随皮肤 `--field-focus`，不得使用固定白色圈、分离的外圈或额外圆角覆盖。共享规则为：

```css
:where(textarea, input:not([type]),
  input:is([type=text], [type=search], [type=email], [type=url],
    [type=tel], [type=password], [type=number]), select):focus-visible {
  outline: 2px solid var(--field-focus);
  outline-offset: -2px;
}
```

轮廓保留组件原有圆角，贴着控件边缘成单圈。`:focus` 的边框颜色也可响应鼠标焦点；可见键盘焦点由 `:focus-visible` 维护。非表单按钮和菜单保持各自可访问焦点行为，不套用旧的通用外扩示例。[共享实现](../../../../plugin/standard/ui/resources/css/text-field.css)

1. 不隐藏焦点以换取简洁，键盘轮廓必须完整可辨。
2. 输入框内部保持纯色，不为焦点加装饰线或纹理。
3. 普通态截图先移走焦点并等待两帧；记录 `activeElement` 与 `:focus-visible`，不把光标所在输入框标成普通态。
4. 图标按钮使用 `aria-label` 或可见文字提供可读名称。
5. 交互顺序跟随 DOM，不使用正数 `tabindex`。
6. 跳过链接聚焦时可见，系统高对比度行为应被保留。

## 6. 层级与布局

- 页面结构：底色 `--bg` → 面板 `--panel` → 悬停/选中 `--panel-2`。边框 `--border` 只做分隔，不做重描边。
- 留白优先于装饰。现有界面大量使用 `20px` 页边距、`15–18px` 行内边距和 `8–12px` 组件间距。
- 阴影只给浮层：菜单 `0 16px 40px rgba(0,0,0,.45)`，Toast `0 12px 32px rgba(0,0,0,.4)`。源码：`platform/android/src/main/assets/css/app.css:944`、`:818`。
- 页面主体不要用大面积渐变或发光。项目主页可在背景加极低透明度的径向光，正文仍保持黑底。
- 桌面分屏：对话与卡片并排，卡片可单独占满；手机保留两个页签。源码：`platform/android/src/main/assets/css/app.css:985–986`、`platform/windows/resources/desktop.css:46–51`。
- 白色主题（minimal）把层级反过来：白底 `#FFFFFF`、悬停 `#F4F4F4`、边框 `rgba(0,0,0,.18)`；留白与字重仍然优先于装饰。

## 7. 状态与反馈

- 状态点 `7–8px`，用圆形；状态文字同时出现。源码：`platform/android/src/main/assets/css/app.css:118`、`:334`。
- 运行中可用闪烁，但必须尊重减少动效：
  ```css
  @media (prefers-reduced-motion: reduce) {
    /* 停止闪烁与大幅动画 */
  }
  ```
  现有启动动画在减少动效时直接隐藏。源码：`platform/android/src/main/assets/css/app.css:1121–1123`。
  项目主页里的 GIF 不用隐藏，换成同尺寸的静态首帧（`docs/site/assets/opening-first.png`），仍然交代画面内容。
- 错误提示写清“哪一步失败、能做什么”，不要只换颜色。
- 链接、按钮、状态都要有文字；不要用颜色作为唯一信息。
- 白色主题（minimal）把状态色改为灰阶（见 `skins.css` 里的 `.run-dot`、`.pc-pill`、`.tool-dot` 等覆盖），仍然同时给文字或形状。

## 8. 响应式

- 手机优先：内容单列，操作按钮可满宽，触控目标至少 `40px`。
- 平板/桌面：两列或三列网格；主内容最大宽度建议 `1120px`。
- 长英文、哈希、URL 必须 `overflow-wrap: anywhere` 或可横向滚动，不能撑破容器。
- 手机截图类图片用 `width: 100%`，不要固定像素宽度；需要裁切时保留顶部信息。
- 断点按内容决定，不照抄固定设备名。现有产品样式在 `520px`、`700px` 处切换；项目主页可用 `980px`、`760px`、`460px`。

## 9. 页面配方

一个符合 Reduction 的页面通常按这个顺序：

1. 顶栏：Logo 方框 + 产品名 + 少量导航 + GitHub。
2. Hero：一句判断句标题、两行说明、一个白色主操作、一个描边次操作。
3. 证据区：下载、版本、哈希、状态；缺资产直接写缺失。
4. 工作流：编号步骤 + 输入原文 + 结果 + 依据链接。
5. 公开记录：已公开链接；没有的内容标“未找到”。
6. 视觉规范：令牌、示例、技能链接。
7. 页脚：许可证、源码、第三方组件、返回顶部。

## 10. 自检清单

- [ ] 原主题：底色是纯黑或近黑；白色主题（minimal）：底色是纯白或近白，面板不比主文字更亮。
- [ ] 全页只有一个实心白主操作。
- [ ] 灰色文字对比度足够；`#8A8A8A`（原主题）或 `#666666`（白色主题（minimal））只用于辅助信息。
- [ ] 表单使用纯色、1px 实线、基础 6px；composer 保留 minimal 8px、其他既有 16px 特例；键盘焦点为 2px／-2px 贴边单圈。
- [ ] 间距来自 8/12/16/18/20/24/32/48。
- [ ] 键盘 Tab 能到所有交互元素，焦点环可见。
- [ ] 图标按钮有 `aria-label`；图片有 `alt`。
- [ ] 手机 390px 宽无横向滚动。
- [ ] `prefers-reduced-motion: reduce` 下没有大幅动画；GIF 换成同尺寸静态首帧。
- [ ] 外部资产和缺失资产都写清来源与状态。
- [ ] 没有引入未经验证的第二品牌色或装饰字体。

## 11. 源码索引

| 主题 | 文件与行号 |
| --- | --- |
| 颜色令牌 | `platform/android/src/main/assets/css/app.css:3–12` |
| 系统字体 | `platform/android/src/main/assets/css/app.css:17–23` |
| Logo 方框 | `platform/android/src/main/assets/css/app.css:278–291` |
| 图标按钮 | `platform/android/src/main/assets/css/app.css:304–315` |
| 气泡 | `platform/android/src/main/assets/css/app.css:485–505` |
| 输入与发送 | `platform/android/src/main/assets/css/app.css:570–600` |
| 录音条 | `platform/android/src/main/assets/css/app.css:630–651` |
| 底部面板 | `platform/android/src/main/assets/css/app.css:683–700` |
| 主/次按钮 | `platform/android/src/main/assets/css/app.css:746–760` |
| Toast | `platform/android/src/main/assets/css/app.css:804–821` |
| 页签 | `platform/android/src/main/assets/css/app.css:968–983` |
| 卡片行与新建 | `platform/android/src/main/assets/css/app.css:997–1026` |
| 当前表单描边与焦点 | `plugin/standard/ui/resources/css/text-field.css` |
| 减少动效 | `platform/android/src/main/assets/css/app.css:1121–1123` |
| 桌面布局 | `platform/windows/resources/desktop.css:1–58` |
| 短窗口桌面（页签 14px） | `platform/windows/resources/desktop.css:60–68`，条件 `max-height: 600px` |
| 项目主页 | `docs/site/index.html`、`docs/site/styles.css` |
| 当前皮肤目录与回退 | `dev/build/build-skins.mjs`、`plugin/standard/ui/resources/js/core/appearance.js`、`plugin/standard/ui/resources/index.template.html` |
| 空状态图标 | `platform/android/src/main/assets/css/app.css:392–402`、`platform/android/src/main/assets/index.html:96–100` |
| 产品说明 | `README.md:16–27`、`:44–63` |
| 安装与数据 | `docs/dev/DEVELOPMENT.md:93–99`、`README.md:98–105` |

## 12. 交回格式

1. 一句话：做了什么，文件在哪。
2. **依据**：原文、`文件:行号`、链接、实际 diff、命令输出。
3. **分析**：推断与判断，逐条对应依据。
4. **未定义 / 待核实**：没有源码依据的设计决策。

不发布、不推送、不替人下结论。
