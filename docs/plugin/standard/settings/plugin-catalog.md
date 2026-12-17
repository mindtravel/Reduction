# 在设置里找工具

想查笔记就在「设置 → 插件 → 工具」找小红书，或者看设置最上面「连接账号」里对应的一行。连接账号只列需要本人安装、登录或填写密钥的工具，按钮沿用本页同一套安装、登录、密钥和检查通路；原有工具行保持不变。点名字看用途，点同一行的「MCP ↗」打开它的 GitHub 项目。一般项目用「GitHub ↗」。工具按功能显示，用户无需知道连接方式。导出隐私规则放在工具下方，单独标明用途。

## 浏览工具

```mermaid
stateDiagram-v2
  state "全部插件" as All
  state "工具列表" as Tools
  state "用途说明" as Detail
  [*] --> All
  All --> Tools: PC01 选择工具
  Tools --> Detail: PC02 展开小红书
  Detail --> Tools: PC03 收起说明
  Tools --> Tools: PC04 图标加载失败
  Tools --> Tools: PC05 点击项目标签
```

PC01 核对每个功能只出现一次，项目标签收起时可见。PC02 和 PC03 只改变说明可见性。PC04 拦截图标请求，核对文字标识。PC05 在隔离浏览器里拦截新页请求，核对地址、原列表和展开状态。项目地址只取程序内置清单。外部页面加载失败也保留原列表，可再次点击。

## 互斥的一组选项

眼动追踪提供方、导出遇到私密内容时的处理规则和操作电脑的插件，各自是一组互斥选项。操作电脑组先放 Cua Driver，以后同类的 DSH CUA 作为同组另一个选项；装了 Cua Driver 后不默认选中，等用户点一次。设置页按目录里的 `exclusiveGroup` 把同组条目画成一组单选按钮，选中的就是当前使用的规则；点击另一项会保存新选择，旧选择随之取消。组里没有安装任何一项时，这一组不显示。其他工具行装好即用，不显示开关。

```mermaid
stateDiagram-v2
  direction LR
  state "已加载插件目录" as Loaded
  state "按目录分组显示单选" as Options
  state "未安装任何一项，整组隐藏" as Hidden
  state "新选项已保存并选中" as Selected
  [*] --> Loaded
  Loaded --> Options: RD01 组内至少有一项已安装
  Loaded --> Hidden: RD02 组内没有已安装项
  Options --> Selected: RD03 点击同组另一项
  Selected --> Options: RD04 重新读取设置仍显示这一项
  Hidden --> [*]
```

RD01–RD04 在真实设置页读取单选按钮的 `name`、选中状态和保存回执；页面按目录的 `exclusiveGroup` 渲染，不在页面写死组名。目录里没有互斥组的工具行不出现启用开关。控件沿用[表单控件视觉约定](../../../archive/plugin/skin/form-controls.md)的实线边框、纯色底和贴边单圈焦点。

## 图标来源

GitHub、小红书、WeChat 和 Tailscale 采用 [Simple Icons 15.0.0](https://github.com/simple-icons/simple-icons/tree/15.0.0/icons) 的图形。Microsoft Outlook 来自 [11.15.0](https://github.com/simple-icons/simple-icons/blob/11.15.0/icons/microsoftoutlook.svg)。图形按品牌配色，随客户端本地加载。[图标许可](https://github.com/simple-icons/simple-icons/blob/15.0.0/LICENSE)不影响各品牌的商标权。卡片、回声、隐私和圈画功能使用本项目绘制的图标。

在仓库根目录运行 `node dev/checks/plugin/standard/ui/plugin-catalog.mjs`，在隔离浏览器分别查看手机与桌面布局。
