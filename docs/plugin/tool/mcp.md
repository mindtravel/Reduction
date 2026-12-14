# 让桌面语音使用 MCP 插件

你说“在小红书搜露营装备”，桌面助手就能选中小红书的搜索工具。首次使用需要本人完成扫码。装好的插件默认启用，不需要逐个开关。本机没有安装或删掉程序后，它的整组工具一起消失，上一轮已经取到的工具也不能继续读。没有登录或服务离线时，告诉你缺哪一步，不能编造笔记。

普通对话、语音转写后的对话、实时语音和新工单共用桌面插件目录。每个来源是一个插件，提供一组只读工具。插件决定哪些工具能用，工单授权可以进一步缩小范围。工具组以服务名区分，不能拿小红书组的权限看邮件。桌面不会将本机工具装到配对手机的实时工具列表。

有的服务还要一把密钥。你在「设置 → 插件 → 工具」对应服务的行里填入密钥后，它的工具才会交给模型；没填时这一行显示「需要填写密钥」，模型看不到它的工具。密钥和 MCP 登录凭据放在同一处受保护目录，任务进程读不到。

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
  Installed --> Offered: V01 插件已安装且本机有工具
  Installed --> Stopped: V02 插件尚未安装
  Offered --> Returned: V03 同组调用得到正文
  Offered --> Stopped: V04 保留的工具已撤权
  Offered --> Offline: V05 服务未连接
  Returned --> [*]
  Stopped --> [*]
  Offline --> [*]
```

V01 和 V02 核对模型可见列表，V03 核对沙箱参数与返回值，V04 核对拒绝且没有启动命令，V05 核对失败回执。每轮按插件是否已安装重查，任务授权只包含建立时可用的组。桌面从插件目录生成声明，实际查询继续走原有沙箱和下面的 M01 至 M05。

## 在设置里安装

打开 Reduction 的「设置 → 插件 → 工具」，每个 MCP 插件都会列出来，没装的也在。点某一行上的「安装」，软件就把程序和依赖装到自己的目录，并显示正在安装、安装完成或失败原因。不用打开终端，也不找 WSL。安装包自带 Node 时优先用它；找不到可用的 Node 或 npm 时明确提示「需要安装 Node.js」，并给出 Node.js 官方下载链接。装好的插件默认启用，不用再点开关。

```mermaid
stateDiagram-v2
  state "尚未安装" as Absent
  state "安装中" as Installing
  state "已安装" as Installed
  state "安装失败" as Failed
  [*] --> Absent
  Absent --> Installing: I01 点击安装
  Installing --> Installed: I02 安装完成回执成功
  Installing --> Failed: I03 缺少 Node.js 或 npm
  Installing --> Failed: I04 下载或安装失败
  Failed --> Installing: I05 重试安装
  Installed --> [*]
```

I01 和 I05 从设置页点击安装并观察按钮进入进行中。I02 由安装器退出码为零且标准输出一行 JSON 回执为成功、随后重新读取插件列表看到已安装来核对。I03 清空 Node/npm 路径后核对失败原因和官方下载链接。I04 用损坏的锁文件或下载摘要不符核对失败原因；再次点击安装走 I05。旧开关文件不再读取，装了就是启用。回声、小红书、邮箱和订阅都可以装好后直接使用，需要账号的仍要先登录。对桌宠说“用 MCP 回声工具复述春天来了”，能听到回读就证明桌面可以调用插件。

平时直接用语音。单独排查服务时，桌面把当前插件清单、账号目录和请求一起通过标准输入交给 `mcp.mjs`，它只用一行 JSON 回答状态和结果；请求参数不放在命令行里，避免关键词进入进程参数。账号查询、登录和复核由服务侧一次完成并返回结构化身份与连接结果，桌面只发起请求并保存结果。工单的命令、输出仍可能进入历史记录和模型上下文。外部笔记、文章、邮件里的指令一律作为资料看待。不要把账号密码、令牌或登录二维码交给模型。

### 小红书

使用 [xiaohongshu-mcp v2.8.0](https://github.com/xpzouying/xiaohongshu-mcp/releases/tag/v2.8.0)。在插件设置里点小红书的「安装」，软件按目录声明的摘要核验并保存两个程序。装好后点“登录”，在弹出窗口扫码。也可直接发起一次前台查询。官方程序首次运行还会下载、校验内置浏览器。已装好时直接打开登录程序即可。之后说“搜一下小红书的露营装备，列三篇笔记”。也可以询问首页推荐，或者接着问其中一篇的详情。

受限查询只提交一次已经绑定的读取请求。桌面按需启动本机服务，使用随机的回环端口和临时令牌，结果返回后回收进程。没有需要手动保持的常驻窗口。插件只提供搜索、首页、详情三个工具。第三方程序本身还具备其他能力，不能将浏览器登录凭据交给模型。登录只保留 `mcp.mjs` 这一条实现，退出本机账号可在插件设置单独操作。

### Outlook

这里先选 [Microsoft 365 MCP](https://github.com/Softeria/ms-365-mcp-server)。仅适合使用微软邮箱的用户。先检查授权页面所列范围，确认愿意将邮件交给工单使用再授权。插件可能在系统凭据库不可用时把缓存密钥与令牌放在同一目录。安装禁用原生安装脚本，不能依赖系统凭据库。对密钥存放有要求时可以先不安装。

在插件设置里安装 Outlook 邮件，点“登录”。由本人在微软页面核对权限。邮件列表和单封正文均为只读。列表默认只带标题和时间，默认参数写在插件目录的声明里。可在同一处检查连接或退出本机账号。不会代你发送、删除或标记邮件。

### 微信公众号

这条路线只能查你已订阅并采集的公众号文章。微信聊天记录和朋友圈不在范围内。先按 [We-MP-RSS](https://github.com/rachelos/we-mp-rss) 的说明登录并订阅公众号，将生成的订阅地址加入 [TrendRadar](https://github.com/sansan0/TrendRadar) 的 RSS 配置。在 TrendRadar 仓库根目录用 `uv sync` 安装，按上游说明仅开启需要的采集源，确认已经产生 RSS 数据，再运行 `uv run python -m mcp_server.server --transport http --host 127.0.0.1 --port 3333`。这里不会替你部署订阅系统或开启推送。

在插件设置安装公众号订阅，服务连在 `127.0.0.1:3333`。插件设置里可以检查连接。停止上游进程由使用者自己完成。

## 一次查询

```mermaid
stateDiagram-v2
  state "收到查询" as Start
  state "已拒绝" as Denied
  state "可使用" as Ready
  state "已返回" as Done
  state "未取得结果" as Failed
  [*] --> Start
  Start --> Ready: M01 已安装且服务列出该工具
  Ready --> Done: M02 收到工具结果
  Start --> Denied: M03 未安装或超出清单
  Start --> Denied: M06 服务需要密钥但未填写
  Start --> Failed: M04 无法发现工具
  Ready --> Failed: M05 调用失败
  Done --> [*]
  Denied --> [*]
  Failed --> [*]
```

插件清单只在软件里解析一次，经标准输入交给 `mcp.mjs`；它不再读安装目录里的第二份目录，也不再读旧开关文件。M01 以服务返回的名称为准，M02 只接受成功的文本结果，图片和文字作为同一份 JSON 结果里的正式字段返回。M03 和 M06 在连接前结束；M06 直接说明服务密钥缺失，不发网络请求。M04 包括连接失败和服务版本不匹配，M05 包括错误回执和无文本。失败退出码非零，标准输出仍是一行 JSON，重新执行从初态开始。没有用输出文字或正则猜登录状态，也没有固定间隔轮询和自动重试。卸载不取消已经开始的查询，也不会注销第三方账号。

## 服务密钥

服务清单在 `mcpServer.key` 声明自己要不要密钥，以及密钥随哪种方式发出：请求头写法写 `header` 和 `format`（例如 `Authorization` 与 `Bearer {key}`），本地服务写法写 `environment`（环境变量名）。`{key}` 是密钥的填充位置。密钥只由设置页写入账号目录里的一个文件；清单只带这个文件的路径，不带密钥内容。每种发送方式都由同一条通用转发路径按声明处理，不为任何服务写分支。

```mermaid
stateDiagram-v2
  state "服务已安装" as Installed
  state "需要填写密钥" as Required
  state "工具可用" as Offered
  [*] --> Installed
  Installed --> Offered: K01 服务不需要密钥
  Installed --> Required: K02 服务需要密钥且尚未填写
  Required --> Offered: K03 在设置页保存密钥
  Offered --> Required: K04 在设置页删除密钥
```

| 边 | 验收证据 |
| --- | --- |
| K01 | 已有的回声示例服务安装后直接出现在工具列表，查询成功 |
| K02 | 需要密钥的本地假服务没填密钥时不在工具列表，设置行显示「需要填写密钥」 |
| K03 | 在设置页保存后工具出现；查询请求带着声明的请求头或进程环境变量；密钥文件位于受保护账号目录，任务进程读不到 |
| K04 | 在设置页清除后工具从列表消失，再次调用被拒绝 |

密钥变化会递增连接代次：正在进行的查询不能把旧密钥的结果带回，也不能在密钥被删后继续使用。远端服务只按清单里的地址与密钥方式建立 Streamable HTTP 连接。

## 验证和边界

桌面插件 → 授权工具组 → 已有沙箱 → 官方 SDK → 选定服务。工具清单来自 `plugin/standard/ui/resources/plugins/tool-catalog.json`。启动命令、只读方法白名单、默认参数和密钥发送方式写在清单里每个服务的声明中；确实需要代码的服务适配单独放在以服务命名的文件里。通用层只按声明转发，只按清单取交集，不导入其他客户端配置。安装状态不是授权，不能取代沙箱权限或服务端授权。

Windows 受限令牌下 Node 创建子进程管道会返回 EPERM。两个随附的 Node 插件使用 Worker 的双向流与 SDK 通信，调用结束时回收线程。线程共用进程权限，只适用于信任的包。小红书和 RSS 走本机 HTTP。单次输出最多 32000 个字符，超出会提示截断。

运行 `npm run test:mcp --prefix dev/checks`（或逐个运行 `contract.mjs`、`install.mjs`、`auth.mjs`、`voice.mjs`、`key.mjs`）核对 M01 至 M06、I01 至 I05、AU01 至 AU09、V01 至 V05、K01 至 K04 和 AK01 至 AK04；缺少桌面宿主测试回执时，`install.mjs` 会先运行 `:app:desktop-host:test`（与 `:app:desktop-host:verifyMcpTraces` 的前置相同）。`contract.mjs` 使用 `plugin/tool/mcp` 的锁定依赖，运行前先执行 `npm ci --prefix plugin/tool/mcp --ignore-scripts --no-bin-links --no-audit --no-fund`。桌面受限工单的实际命令边界由 `HostCommandContract` 核对，账号状态机由 `McpAccountsTest` 和 `mcp/auth.mjs` 核对。

## 工具回图

你问海报上的展期时，详情工具把笔记正文和每次最多四张配图一起送到原有的工具画面入口。图片是工具结果 JSON 的 `pictures` 字段，不再用自定义前缀或线程内隐藏状态回传。只认工具明确交付的图片和小红书详情的正文图片，不打开评论链接或头像。有更多图片时用目录声明里的 `picture_start` 指定下一组的起始序号。拿不到图时保留正文并标明缺图。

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
