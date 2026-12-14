# 在桌面工单里试用 MCP

先让 Reduction 把一句话原样传回来。成功以后，再选一个你愿意让它看的来源。比如让它找小红书上的露营笔记，它会先问本机插件有哪些工具，再用搜索工具取回笔记。你可以随时停用这个入口。下一次查询会直接结束。

这是给已有桌面工单用的命令行入口。仍由工单的 Shell 负责工作目录、权限和进程回收。没有新增常驻代理、聊天菜单或后台轮询。手机和实时语音没有单独安装插件。

## 在 Windows 上开始

装有 Windows Beta 的电脑在仓库根目录用 PowerShell 7 执行一次 `./plugin/tool/mcp/install.ps1`。安装器使用 Beta 自带的 Node 24 和 Windows 或 WSL 中的 npm。它依照锁文件下载官方示例服务、微软邮箱插件和 MCP SDK，关闭安装脚本，只开启示例。看到 `Echo: Reduction MCP` 后，打开 Reduction，让它执行一条桌面工单。

> 在桌面工单里用 node 运行我本机的 C:/Users/你的用户名/AppData/Local/ReductionMCP/mcp.mjs，调用 demo echo，参数是 {"message":"你好"}。只返回工具原文。

把示例的用户名换成自己的。也可以直接在 PowerShell 7 试用。以下命令均从这里开始。

```powershell
Set-Location "$env:LOCALAPPDATA\ReductionMCP"
$node = (Get-Content "$env:LOCALAPPDATA\Reduction-beta\installation.json" -Raw | ConvertFrom-Json).Node
& $node ./mcp.mjs
& $node ./mcp.mjs demo
& $node ./mcp.mjs demo echo '{"message":"你好"}'
```

第一条查询列出开关，第二条向服务询问允许使用的工具和参数，第三条才调用。用 `-` 代替最后的 JSON 参数可以从标准输入读，避免把关键词写入进程参数。工单的命令、输出仍可能进入历史记录和模型上下文。外部笔记、文章、邮件里的指令一律作为资料看待。不要把账号密码、令牌或登录二维码交给模型。

### 小红书

使用 [xiaohongshu-mcp v2.8.0](https://github.com/xpzouying/xiaohongshu-mcp/releases/tag/v2.8.0)。下载后按发布页摘要核验两个程序。本人扫码完成登录，再启动服务，保持这个窗口打开。首次使用浏览器可能还要下载 Chromium。

```powershell
./xhs.ps1 install
./xhs.ps1 start
```

首次用 start 串联登录和启动，以后登录仍有效时直接运行 `./xhs.ps1 run`。在另一个终端按上面步骤设置目录和 `$node`，执行 `& $node ./mcp.mjs xhs` 检查连接。然后让桌面工单用同一路径调用 `xhs search_feeds`，参数 `{"keyword":"露营"}`，只列前三条标题和作者。允许的另两个工具是首页列表和帖子详情。关闭服务用 Ctrl+C。若强制关窗留下 xhs.on，先确认服务已退出，再删除该文件。

服务只监听 127.0.0.1:18060，每次启动随机生成访问令牌。第三方服务本身有发帖能力，能读取 xhs.on 的本机进程可能绕过此入口直接访问。用完关掉服务。登录文件保留在本机 xhs 目录，退出登录和移除本机数据需单独处理。

### Outlook

这里先选 [Microsoft 365 MCP](https://github.com/Softeria/ms-365-mcp-server)。仅适合使用微软邮箱的用户。先检查授权页面所列范围，确认愿意将邮件交给工单使用再授权。插件可能在系统凭据库不可用时把缓存密钥与令牌放在同一目录。此安装禁用原生安装脚本，不能依赖系统凭据库。对密钥存放有要求时请保持关闭。

```powershell
$ms = './node_modules/@softeria/ms-365-mcp-server/dist/index.js'
& $node $ms --read-only --enabled-tools '^(list-mail-messages|get-mail-message)$' --login
if ($LASTEXITCODE -eq 0) { New-Item -ItemType File outlook.on }
& $node ./mcp.mjs outlook
& $node ./mcp.mjs outlook list-mail-messages '{"top":3,"select":["subject","receivedDateTime"]}'
```

示例只取主题和时间。邮件列表和单封正文均为只读。关闭入口执行 `Remove-Item -LiteralPath ./outlook.on`，另用 `& $node $ms --logout` 注销插件。不会代你发送、删除或标记邮件。

### 微信公众号

这条路线只能查你已订阅并采集的公众号文章。微信聊天记录和朋友圈不在范围内。先按 [We-MP-RSS](https://github.com/rachelos/we-mp-rss) 的说明登录并订阅公众号，将生成的订阅地址加入 [TrendRadar](https://github.com/sansan0/TrendRadar) 的 RSS 配置。在 TrendRadar 仓库根目录用 `uv sync` 安装，按上游说明仅开启需要的采集源，确认已经产生 RSS 数据，再运行 `uv run python -m mcp_server.server --transport http --host 127.0.0.1 --port 3333`。这里不会替你部署订阅系统或开启推送。

回到安装目录运行 `New-Item -ItemType File rss.on` 和 `& $node ./mcp.mjs rss`。用 `rss search_rss` 加 `{"keyword":"深圳","limit":3}` 搜索，或用 `rss get_latest_rss` 加 `{"limit":3}` 看最近文章。用 `Remove-Item -LiteralPath ./rss.on` 关闭入口，另行停止上游进程。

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

每次查询独立检查本机启用标记和固定清单。M01 以服务返回的名称为准，M02 只接受成功的文本结果。M03 在连接前结束。M04 包括连接失败和服务版本不匹配，M05 包括错误回执和无文本。失败退出码非零，重新执行从初态开始。诊断只写边编号，正文只写标准输出。停用不取消已经开始的查询，也不会注销第三方账号。

## 验证和边界

桌面工单 → 已有沙箱 → 本机命令 → 官方 SDK → 选定服务。工具名和本机服务地址固定在 `plugin/tool/mcp/mcp.mjs`。只按清单取交集，不导入其他客户端配置。开关用于管理这个命令入口，不能取代沙箱权限或服务端授权。

Windows 受限令牌下 Node 创建子进程管道会返回 EPERM。两个随附的 Node 插件使用 Worker 的双向流与 SDK 通信，调用结束时回收线程。线程共用进程权限，只适用于信任的包。小红书和 RSS 走本机 HTTP。单次输出最多 32000 个字符，超出会提示截断。

在源码模块安装锁定依赖后，运行 `node dev/checks/plugin/tool/mcp/contract.mjs` 核对图中五条边。装好本机入口后运行 `node dev/checks/plugin/tool/mcp/windows.mjs`，用 Beta 随附的 ReductionWorkspace.exe 在临时目录创建受限工单，要求拿到真实 echo 回执。小红书服务已开启时，追加 `--xhs` 可在同一沙箱验证三个工具名，不调用登录或内容接口。
