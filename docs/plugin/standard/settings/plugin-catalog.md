# 在设置里找工具

想查笔记就在「设置 → 插件 → 工具」找小红书。点名字看用途，点同一行的「MCP ↗」打开它的 GitHub 项目。一般项目用「GitHub ↗」。工具按功能显示，用户无需知道连接方式。导出隐私规则放在工具下方，单独标明用途。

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

PC01 核对每个功能只出现一次，项目标签收起时可见。PC02 和 PC03 只改变说明可见性。PC04 拦截图标请求，核对文字标识。PC05 在隔离浏览器里拦截新页请求，核对地址、原列表、开关和展开状态。项目地址只取程序内置清单。外部页面加载失败也保留原列表，可再次点击。

## 图标来源

GitHub、小红书、WeChat 和 Tailscale 采用 [Simple Icons 15.0.0](https://github.com/simple-icons/simple-icons/tree/15.0.0/icons) 的图形。Microsoft Outlook 来自 [11.15.0](https://github.com/simple-icons/simple-icons/blob/11.15.0/icons/microsoftoutlook.svg)。图形按品牌配色，随客户端本地加载。[图标许可](https://github.com/simple-icons/simple-icons/blob/15.0.0/LICENSE)不影响各品牌的商标权。卡片、回声、隐私和圈画功能使用本项目绘制的图标。

在仓库根目录运行 `node dev/checks/plugin/standard/ui/plugin-catalog.mjs`，在隔离浏览器分别查看手机与桌面布局。
