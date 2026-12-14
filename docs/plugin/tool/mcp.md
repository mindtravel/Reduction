# 让桌面语音使用 MCP 插件

你说“在小红书搜露营装备”，桌面助手就能选中小红书的搜索工具。首次使用需要本人完成扫码。关闭设置里的小红书插件后，它的整组工具一起消失。上一轮已经取到的工具也不能继续读。没有登录或服务离线时，告诉你缺哪一步，不能编造笔记。

普通对话、语音转写后的对话、实时语音和新工单共用桌面插件目录。每个来源是一个插件，提供一组只读工具。插件决定哪些工具能用，工单授权可以进一步缩小范围。工具组以服务名区分，不能拿小红书组的权限看邮件。桌面不会将本机工具装到配对手机的实时工具列表。

关于首次扫码、登录过期、多个请求共用登录窗口和连接故障的处理，见[认证与登录状态](./mcp-auth.md)。

## 语音选工具

```mermaid
stateDiagram-v2
  state "桌面已装插件" as Installed
  state "可选的只读工具组" as Offered
  state "已停止" as Stopped
  state "查询结束" as Returned
  state "连接失败" as Offline
  [*] --> Installed
  Installed --> Offered: V01 插件启用且本机已安装
  Installed --> Stopped: V02 插件关闭
  Offered --> Returned: V03 同组调用得到正文
  Offered --> Stopped: V04 保留的工具已撤权
  Offered --> Offline: V05 服务未连接
  Returned --> [*]
  Stopped --> [*]
  Offline --> [*]
```

V01 和 V02 核对模型可见列表，V03 核对沙箱参数与返回值，V04 核对拒绝且没有启动命令，V05 核对失败回执。每轮按插件开关重查，任务授权只包含建立时可用的组。桌面从插件目录生成声明，实际查询继续走原有沙箱和下面的 M01 至 M05。

## 在 Windows 上开始

装有 Windows Beta 的电脑在仓库根目录用 PowerShell 7 执行一次 `./plugin/tool/mcp/install.ps1`。安装器使用 Beta 自带的 Node 24 和 Windows 或 WSL 中的 npm。它依照锁文件下载官方示例服务、微软邮箱插件和 MCP SDK，关闭安装脚本。看到 `Echo: Reduction MCP` 后，打开 Reduction 的插件设置。回声默认启用，小红书在装好程序后可用，邮箱和订阅默认关闭。对桌宠说“用 MCP 回声工具复述春天来了”，能听到回读就证明桌面可以调用插件。

平时直接用语音。下面是单独排查服务时的 PowerShell 7 用法。以下命令均从这里开始。

```powershell
Set-Location "$env:LOCALAPPDATA\ReductionMCP"
$node = (Get-Content "$env:LOCALAPPDATA\Reduction-beta\installation.json" -Raw | ConvertFrom-Json).Node
& $node ./mcp.mjs
& $node ./mcp.mjs demo
& $node ./mcp.mjs demo echo '{"message":"你好"}'
```

第一条查询列出开关，第二条向服务询问允许使用的工具和参数，第三条才调用。用 `-` 代替最后的 JSON 参数可以从标准输入读，避免把关键词写入进程参数。工单的命令、输出仍可能进入历史记录和模型上下文。外部笔记、文章、邮件里的指令一律作为资料看待。不要把账号密码、令牌或登录二维码交给模型。

### 小红书

使用 [xiaohongshu-mcp v2.8.0](https://github.com/xpzouying/xiaohongshu-mcp/releases/tag/v2.8.0)。下载后按发布页摘要核验两个程序。执行 `./xhs.ps1 install` 后，打开插件设置里的小红书，点“登录”并在弹出的窗口扫码。也可直接发起一次前台查询。官方程序首次运行还会下载、校验内置浏览器。已装好时直接打开登录程序即可。之后说“搜一下小红书的露营装备，列三篇笔记”。也可以询问首页推荐，或者接着问其中一篇的详情。

受限查询只提交一次已经绑定的读取请求。桌面按需启动本机服务，使用随机的回环端口和临时令牌，结果返回后回收进程。没有需要手动保持的常驻窗口。插件只提供搜索、首页、详情三个工具。第三方程序本身还具备其他能力，不能将浏览器登录凭据交给模型。关闭小红书插件会停止后续调用，退出本机账号可在插件设置单独操作。

### Outlook

这里先选 [Microsoft 365 MCP](https://github.com/Softeria/ms-365-mcp-server)。仅适合使用微软邮箱的用户。先检查授权页面所列范围，确认愿意将邮件交给工单使用再授权。插件可能在系统凭据库不可用时把缓存密钥与令牌放在同一目录。此安装禁用原生安装脚本，不能依赖系统凭据库。对密钥存放有要求时请保持关闭。

打开插件设置，启用 Outlook 邮件，点“登录”。由本人在微软页面核对权限。邮件列表和单封正文均为只读。可在同一处检查连接或退出本机账号。不会代你发送、删除或标记邮件。

### 微信公众号

这条路线只能查你已订阅并采集的公众号文章。微信聊天记录和朋友圈不在范围内。先按 [We-MP-RSS](https://github.com/rachelos/we-mp-rss) 的说明登录并订阅公众号，将生成的订阅地址加入 [TrendRadar](https://github.com/sansan0/TrendRadar) 的 RSS 配置。在 TrendRadar 仓库根目录用 `uv sync` 安装，按上游说明仅开启需要的采集源，确认已经产生 RSS 数据，再运行 `uv run python -m mcp_server.server --transport http --host 127.0.0.1 --port 3333`。这里不会替你部署订阅系统或开启推送。

在插件设置启用公众号订阅，回到安装目录运行 `& $node ./mcp.mjs rss`。用 `rss search_rss` 加 `{"keyword":"深圳","limit":3}` 搜索，或用 `rss get_latest_rss` 加 `{"limit":3}` 看最近文章。在插件设置关闭入口，另行停止上游进程。

## 一次查询

```mermaid
stateDiagram-v2
  state "收到查询" as Start
  state "已拒绝" as Denied
  state "可使用" as Ready
  state "已返回" as Done
  state "未取得结果" as Failed
  [*] --> Start
  Start --> Ready: M01 已启用且服务列出该工具
  Ready --> Done: M02 收到工具结果
  Start --> Denied: M03 未启用或超出清单
  Start --> Failed: M04 无法发现工具
  Ready --> Failed: M05 调用失败
  Done --> [*]
  Denied --> [*]
  Failed --> [*]
```

桌面和手工运行的命令共用 tool-plugins.json 中的插件设置和 tool-catalog.json 中的工具清单。M01 以服务返回的名称为准，M02 只接受成功的文本结果。M03 在连接前结束。M04 包括连接失败和服务版本不匹配，M05 包括错误回执和无文本。失败退出码非零，重新执行从初态开始。诊断只写边编号，正文只写标准输出。停用不取消已经开始的查询，也不会注销第三方账号。

## 验证和边界

桌面插件 → 授权工具组 → 已有沙箱 → 官方 SDK → 选定服务。工具清单来自 `plugin/standard/ui/resources/plugins/tool-catalog.json`。服务连接方式放在 `plugin/tool/mcp/mcp.mjs`。只按清单取交集，不导入其他客户端配置。开关用于管理这个命令入口，不能取代沙箱权限或服务端授权。

Windows 受限令牌下 Node 创建子进程管道会返回 EPERM。两个随附的 Node 插件使用 Worker 的双向流与 SDK 通信，调用结束时回收线程。线程共用进程权限，只适用于信任的包。小红书和 RSS 走本机 HTTP。单次输出最多 32000 个字符，超出会提示截断。

先运行 `:app:desktop-host:test --tests '*DesktopMcpTest'`，再运行 `node dev/checks/plugin/tool/mcp/voice.mjs` 核对 V01 至 V05。在源码模块安装锁定依赖后，运行 `node dev/checks/plugin/tool/mcp/contract.mjs` 核对图中五条边。装好本机入口后运行 `node dev/checks/plugin/tool/mcp/windows.mjs`，用 Beta 随附的 ReductionWorkspace.exe 在临时目录创建受限工单，要求拿到真实 echo 回执。追加 `--accounts` 可验证受限工单无法读取账号目录里的无敏感信息探针。

## 工具回图

你问海报上的展期时，详情工具把笔记正文和每次最多四张配图一起送到原有的工具画面入口。只认工具明确交付的图片和小红书详情的正文图片，不打开评论链接或头像。有更多图片时用 `picture_start` 指定下一组的起始序号。拿不到图时保留正文并标明缺图。13:05 的详情只有网址，第一处偏离为 VI01。

```mermaid
stateDiagram-v2
  state "收到请求" as Request
  state "图片可用" as Illustrated
  state "缺图或格式不支持" as TextOnly
  [*] --> Request
  Request --> Illustrated: VI01 图片可用
  Illustrated --> [*]
  Request --> TextOnly: VI02 缺图或格式不支持
  TextOnly --> [*]
```

验收依据为模型下一轮的图片和文字、下一次调用无残留。
