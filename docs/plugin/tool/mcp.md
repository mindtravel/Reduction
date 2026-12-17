# 让桌面语音使用 MCP 插件

你说“在小红书搜露营装备”，桌面助手就能选中小红书的搜索工具。首次使用需要本人完成扫码。装好的插件默认启用，不需要逐个开关。本机没有安装或删掉程序后，它的整组工具一起消失，上一轮已经取到的工具也不能继续读。没有登录或服务离线时，告诉你缺哪一步，不能编造笔记。

普通对话、语音转写后的对话、实时语音和新工单共用桌面插件目录。每个来源是一个插件，提供一组工具；每个工具声明自己是只读、会修改还是不可逆。插件决定哪些工具能用，工单授权可以进一步缩小范围。工具组以服务名区分，不能拿小红书组的权限看邮件。桌面不会将本机工具装到配对手机的实时工具列表。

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

平时直接用语音。单独排查服务或读取工具清单时，桌面把当前插件清单、账号目录和请求一起通过标准输入交给 `mcp.mjs`，它用一行 JSON 回答；任务查询在同一条任务连接里逐行往返。请求参数不放在命令行里，避免关键词进入进程参数。账号查询、登录和复核由服务侧一次完成并返回结构化身份与连接结果，桌面只发起请求并保存结果。工单的命令、输出仍可能进入历史记录和模型上下文。外部笔记、文章、邮件里的指令一律作为资料看待。不要把账号密码、令牌或登录二维码交给模型。

### 小红书

使用 [xiaohongshu-mcp v2.8.0](https://github.com/xpzouying/xiaohongshu-mcp/releases/tag/v2.8.0)。在插件设置里点小红书的「安装」，软件按目录声明的摘要核验并保存两个程序。装好后点“登录”，在弹出窗口扫码。也可直接发起一次前台查询。官方程序首次运行还会下载、校验内置浏览器。已装好时直接打开登录程序即可。之后说“搜一下小红书的露营装备，列三篇笔记”。也可以询问首页推荐，或者接着问其中一篇的详情。

受限查询只提交已经绑定的请求。桌面在任务第一次用到本机服务时启动它，使用随机的回环端口和临时令牌，任务期间复用同一连接；任务结束、取消或撤权后收回并核实进程退出。没有需要手动保持的常驻窗口。插件只提供搜索、首页、详情三个工具。第三方程序本身还具备其他能力，不能将浏览器登录凭据交给模型。登录只保留 `mcp.mjs` 这一条实现，退出本机账号可在插件设置单独操作。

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
  state "程序没装好" as Missing
  [*] --> Start
  Start --> Ready: M01 已安装且服务列出该工具
  Ready --> Done: M02 收到工具结果
  Start --> Denied: M03 未安装或超出清单
  Start --> Denied: M06 服务需要密钥但未填写
  Start --> Failed: M04 无法发现工具
  Start --> Missing: M07 本机程序不存在或起不来
  Ready --> Failed: M05 调用失败
  Done --> [*]
  Denied --> [*]
  Failed --> [*]
  Missing --> [*]
```

插件清单只在软件里解析一次，经标准输入交给 `mcp.mjs`；它不再读安装目录里的第二份目录，也不再读旧开关文件。M01 以服务返回的名称为准，M02 只接受成功的文本结果，图片和文字作为同一份 JSON 结果里的正式字段返回。M03 和 M06 在连接前结束；M06 直接说明服务密钥缺失，不发网络请求；M07 说明本机程序没装好。M04 包括连接失败和服务版本不匹配，M05 包括错误回执和无文本。失败退出码非零，标准输出仍是一行 JSON，重新执行从初态开始。没有用输出文字或正则猜登录状态，也没有固定间隔轮询和自动重试。卸载不取消已经开始的查询，也不会注销第三方账号。

## 工具参数说明

服务返回的工具参数说明原样交给模型：布尔、数字、整数、数组、对象和枚举都保持不变，不再由清单改写成文本和正整数。模型按这份说明填写的参数由同一份说明校验；缺少必填项、类型不对或不在枚举里时，这一步不调用服务。已有的回声、小红书、Outlook 邮件和公众号订阅仍按各自服务声明的参数工作。

通用层只在自己的两个通用参数上补说明，不写任何服务的名称或分支：会修改且清单声明了同意范围参数时，在该参数说明后补上「同意范围」怎么填；清单标记可能提交时，补上必填布尔 `commits` 的说明。清单条目的插件级 `usage`（使用须知）由通用层原样附在该插件第一个可用工具的说明后，只发一次面，让模型跟着工具看到窗口读回、结构化结果和真实鼠标等插件特有的用法。

```mermaid
stateDiagram-v2
  state "服务列出工具" as Listed
  state "模型看到原样参数说明" as Declared
  state "参数不符，未调用服务" as Rejected
  state "按原样参数调用服务" as Called
  state "已返回结果" as Returned
  state "调用失败" as Failed
  [*] --> Listed
  Listed --> Declared: S01 服务返回的 inputSchema 原样给模型
  Declared --> Called: S02 布尔、数字、数组、对象和枚举原样传给服务
  Declared --> Rejected: S03 缺少必填项、类型或枚举不符，不调用服务
  Called --> Returned: S04 服务返回结果
  Called --> Failed: S05 服务调用失败
  Returned --> [*]
  Rejected --> [*]
  Failed --> [*]
```

| 边 | 验收证据 |
| --- | --- |
| S01 | 模型收到的工具声明保持假服务返回的完整 `inputSchema`（布尔、数字、数组、对象和枚举）；未声明通用参数的声明完全相同，声明了同意范围或可能提交的只在对应参数上多出通用说明，第一个工具的说明后附上插件级使用须知（只一次） |
| S02 | 模型按声明传入的值原样到达假服务，返回正文 |
| S03 | 缺少必填项、类型不符、枚举外值分别被拒绝，假服务调用次数不增加 |
| S04、S05 | 假服务成功响应返回正文；服务报错记入失败，不重试 |

## 结构化结果

清单可以为服务声明需要把结构化结果一并交给模型（例如窗口位置这类机器可读字段）。声明后，服务在文字之外返回的 `structuredContent` 会作为 JSON 附在文字结果后面；没有声明的服务保持原样，只返回原来的文字和图片，已有的回声、小红书、Outlook 邮件和公众号订阅行为不变。

```mermaid
stateDiagram-v2
  state "收到工具结果" as Received
  state "服务未声明结构化结果" as TextOnly
  state "已附带结构化数据" as Structured
  [*] --> Received
  Received --> TextOnly: F01 未声明，只返回文字和图片
  Received --> Structured: F02 已声明且服务返回 structuredContent，附在文字后
  TextOnly --> [*]
  Structured --> [*]
```

| 边 | 验收证据 |
| --- | --- |
| F01 | 未声明的服务返回文字和图片，结果文字与原来完全相同 |
| F02 | 声明的假服务在文字外返回结构化字段，模型收到的文字包含原文字和完整 JSON |

## 工具副作用与确认

每个 MCP 工具先看它自己声明的副作用：服务返回的 `annotations`（`readOnlyHint`、`destructiveHint`、`idempotentHint`）和插件清单里按工具名的覆盖（`risk` 为 `read`、`mutate` 或 `irreversible`，`idempotent` 为是否可重复）。只读工具直接执行；会修改或不可逆的工具先问本人，同意后才执行。没有声明的一律按「会修改」处理，不能因为服务没写声明就当成只读。已有的回声、小红书、Outlook 邮件和公众号订阅都是只读、可重复的查询，行为不变。

确认绑定到这一次的工具、目标和内容：等待期间授权被撤销、密钥变化或确认过期，即使后来点了同意也不会执行。确认请求同时出现在电脑确认框和「待答」列表里，手机也能在同一个列表里看到并回答；任一处先回答，另一处随之消失。详见[确认项的生命周期](#确认项进入待答列表)。

```mermaid
stateDiagram-v2
  state "收到调用" as Received
  state "只读执行中" as ReadRunning
  state "等待用户确认" as Confirming
  state "修改执行中" as Mutating
  state "已返回结果" as Returned
  state "已拒绝" as Denied
  state "已过期或失效" as Expired
  [*] --> Received
  Received --> ReadRunning: C01 声明为只读直接执行
  ReadRunning --> Returned: C02 只读结果返回
  Received --> Confirming: C03 会修改或没有声明
  Confirming --> Mutating: C04 用户同意且工具、目标、授权未变
  Mutating --> Returned: C05 修改结果返回
  Confirming --> Denied: C06 用户拒绝
  Confirming --> Expired: C07 过期或工具、目标、授权变化
  Returned --> [*]
  Denied --> [*]
  Expired --> [*]
```

| 边 | 验收证据 |
| --- | --- |
| C01、C02 | 只读工具直接调用服务，不弹确认；实际服务调用次数增加，返回正文 |
| C03、C06 | 没有 annotations 的工具默认会修改；拒绝后服务调用次数为零 |
| C04、C05 | 同意后带原参数执行；确认信息包含工具名、目标和内容；结果返回 |
| C07 | 等待中授权变化、拒绝响应晚于期限，都记入未执行，服务调用次数为零 |

## 确认项进入待答列表

需要你确认的 MCP 调用除了桌面确认框，也会在「待答」列表出现一项。电脑和手机打开的是同一个列表、同一个回答入口：这一项写清是哪个任务、要去操作的程序或窗口（同意范围）、工具名和它的白话说明，以及这次会不会提交（`commits`）。在确认框、列表或手机上同意或拒绝，结果只有一个；其他入口随后再回答时返回「已处理」，不会重复执行。任务取消或结束、或者确认超过原来的等待时限，列表里的这一项自动消失。

```mermaid
stateDiagram-v2
  state "尚无确认" as Absent
  state "等待确认" as Waiting
  state "已同意" as Approved
  state "已拒绝" as Denied
  state "已撤回" as Withdrawn
  [*] --> Absent
  Absent --> Waiting: CF01 需要确认，确认框和待答列表同时出现这一项
  Waiting --> Approved: CF02 确认框、待答列表或手机第一个同意
  Waiting --> Denied: CF03 确认框、待答列表或手机第一个拒绝
  Waiting --> Withdrawn: CF04 任务取消或结束、确认超时，待答项自动撤回
  Approved --> Approved: CF05 其他入口随后回答，显示已处理且结果不变
  Denied --> Denied: CF06 其他入口随后回答，显示已处理且拒绝结果不变
  Withdrawn --> Withdrawn: CF07 其他入口随后回答，显示已处理且不执行
```

| 边 | 验收证据 |
| --- | --- |
| CF01 | 调用等待确认时，桌面确认框出现同一项，待答列表里也有这一项；项内带任务、同意范围、工具名与白话说明、是否会提交 |
| CF02、CF03 | 在列表或确认框第一次同意时服务调用次数增加且工具继续返回；第一次拒绝时不调用服务，模型收到拒绝回执；另一处入口的确认项和确认框消失 |
| CF04 | 任务取消或结束时待答项与确认框消失；确认超时沿用原有等待时限，不执行服务调用 |
| CF05、CF06、CF07 | 已同意、已拒绝或已撤回后再回答只返回已处理，服务调用次数和第一个结果都不变 |

## 按任务记住同意过的对象

清单可以给一组会修改的工具声明同意范围取自哪个参数，比如目标窗口所属的程序；通用层在该参数的说明里写清怎么填，模型因此知道要带目标程序。同一任务里，你同意过某个范围值后，这个范围内会修改的调用不再问；范围值变了（换了程序）会再问一次并说明换成了什么。任务结束或取消后忘记这些同意。你选「不用问我」时，本任务里换范围也不再问，但发送、保存、删除、关闭有未保存内容的窗口这类不可逆调用仍然每次都问并显示具体内容。

```mermaid
stateDiagram-v2
  state "任务开始，尚无同意" as Start
  state "等待新调用" as Idle
  state "等待同意程序范围" as Confirm
  state "范围内直接执行" as Execute
  state "不可逆，每次等待同意" as Irreversible
  state "已拒绝" as Denied
  state "任务结束，同意清空" as Cleared
  [*] --> Start
  Start --> Idle: G01 任务开始，没有同意过的范围
  Idle --> Execute: G02 已同意同一范围，直接执行
  Idle --> Confirm: G03 首次调用或换了范围，等待同意
  Idle --> Irreversible: G04 不可逆调用，每次都问
  Idle --> Execute: G10 已选不用问我，换范围也直接执行
  Confirm --> Idle: G05 用户同意当前范围并记住
  Confirm --> Denied: G06 用户拒绝、超时或已失效
  Irreversible --> Idle: G07 用户每次单独同意并执行
  Irreversible --> Denied: G08 用户拒绝或超时
  Execute --> Idle: G09 同范围会修改调用完成
  Idle --> Cleared: G11 任务结束或取消，清掉同意
  Denied --> [*]
  Cleared --> [*]
```

| 边 | 验收证据 |
| --- | --- |
| G01、G02、G09 | 同一任务第一次同意范围后，同范围的后续会修改调用不再弹确认，服务调用次数照常增加 |
| G03、G05 | 首次调用和范围值变化时都弹确认；变化时的确认写明新范围值，同意后记忆新范围 |
| G04、G07、G08 | 不可逆工具即使已同意范围或已选「不用问我」仍每次确认，拒绝时不调用服务 |
| G06 | 拒绝、超时、等待期间授权变化或任务取消都未执行，服务调用次数不增加 |
| G10 | 用户选「不用问我」后，本任务内换范围不再确认；不可逆调用仍确认 |
| G11 | 任务结束或取消后，同一范围值在新任务里重新确认 |

## 可能提交的工具

同一个点击或快捷键有时只是编辑，有时却会发送、保存、删除或关闭有未保存内容的窗口。清单可以把这类工具标为「可能提交」；通用层给它们加一个必填的布尔参数 `commits`，说明用白话写清上面四种情况，由模型按本次动作如实填写。填 `true` 时按不可逆处理，每次确认并显示工具、目标和内容；填 `false` 时仍按会修改的工具和同意范围处理。这个参数只用于确认，不会传给服务。

识别「发送、保存、删除」只靠模型在调用时声明的 `commits`，不做按键或按钮的硬规则清单。弱点是模型可能填错，因此模型填 `false` 执行后仍要读回应用状态；如果读回发现已经保存、已经发送、删除了内容或关闭了未保存内容的窗口，而这次没有声明 `commits=true`，要立刻停下并报告差异。

```mermaid
stateDiagram-v2
  state "收到可能提交的调用" as Received
  state "声明不提交，按会修改处理" as Mutating
  state "声明会提交，按不可逆等待确认" as Confirm
  state "已执行" as Executed
  state "已拒绝" as Denied
  [*] --> Received
  Received --> Mutating: T01 声明不提交，按会修改处理
  Received --> Confirm: T02 声明会提交，按不可逆每次确认
  Received --> Denied: T03 缺少提交声明或不是布尔值，不调用服务
  Mutating --> Executed: T04 同意后执行并去掉提交声明
  Confirm --> Executed: T05 用户同意具体内容后执行
  Confirm --> Denied: T06 用户拒绝、超时或已失效
  Executed --> [*]
  Denied --> [*]
```

| 边 | 验收证据 |
| --- | --- |
| T01、T04 | 模型看到必填布尔 `commits` 及四种情况说明；填 `false` 走同意范围，服务收到的参数里没有 `commits` |
| T02、T05 | 填 `true` 时即使在已同意范围或已选「不用问我」后仍弹不可逆确认，确认里有工具、目标和内容；同意后只执行一次 |
| T03 | 缺少 `commits` 或不是布尔值时不调用服务 |
| T06 | 拒绝、超时或失效时不调用服务 |
| 读回核对 | 工具结果的说明要求填 `false` 后读回应用状态；发现未声明的保存、发送、删除或关闭未保存窗口变化时立刻停下报告 |

## 任务期间的连接

一个任务第一次用到某个 MCP 服务时启动一次连接进程，之后同一任务的调用复用它和会话状态，不再每次新起服务。任务结束、取消、撤权或长时间没有进展时收回，只有进程树真的退出才算关闭；当前由哪个任务持有哪个连接、进程号是多少可以查询。

```mermaid
stateDiagram-v2
  state "未连接" as Idle
  state "本任务持有连接" as Open
  state "已关闭并核实退出" as Closed
  [*] --> Idle
  Idle --> Open: L01 任务首次调用服务，启动连接进程
  Open --> Open: L02 同一任务再次调用复用连接
  Open --> Closed: L03 任务结束或取消，进程树退出
  Open --> Closed: L04 撤权或密钥变化，进程树退出
  Open --> Closed: L05 无进展超时，收回并核实退出
  Closed --> [*]
```

| 边 | 验收证据 |
| --- | --- |
| L01、L02 | 两次调用的服务连接进程号相同，服务侧只建立一次会话 |
| L03 | 任务结束后连接进程和它启动的服务子进程都已退出，回执带退出码 |
| L04 | 权限或密钥变化后连接进程退出，后续调用被拒绝 |
| L05 | 服务不回应超过期限，强制收回进程树并核实全部退出 |

## 本机程序作为 MCP 服务

有的服务是本机已经装好的独立程序，由清单写出可执行文件的相对路径和参数，软件用标准输入输出和它说话。程序不在、不能执行或启动不起来时，设置和工具列表都明确显示「没装好」，不把它当成已安装，模型也看不到它的工具。程序启动后仍按任务持有连接，任务结束或取消时核实整个进程树退出。

```mermaid
stateDiagram-v2
  state "没装好" as Missing
  state "程序已就绪" as Ready
  state "本任务已连接" as Open
  state "已核对退出" as Closed
  [*] --> Missing
  Missing --> Ready: P01 清单声明的相对路径是可执行文件
  Ready --> Open: P02 任务首次调用并成功连接
  Ready --> Missing: P03 程序缺失、不能执行或启动失败
  Open --> Open: P04 同一任务再次调用复用连接
  Open --> Closed: P05 任务结束或取消，进程树退出
  Closed --> [*]
```

| 边 | 验收证据 |
| --- | --- |
| P01 | 清单只写相对路径和参数；把它放到插件目录后设置显示已安装，工具出现 |
| P02 | 首次查询与独立程序建立标准输入输出连接，返回服务列出的工具和结果 |
| P03 | 文件不存在、没有执行权限或启动失败时设置显示未安装，直接查询报「没装好」 |
| P04 | 同一任务两次调用只启动一个连接，服务侧只建立一次会话 |
| P05 | 任务结束后连接进程、独立程序和它启动的子进程都已退出，回执带退出码 |

## 叫停后的收尾工具

有的服务在清单里声明一个收尾工具。用户叫停任务时，通用层在关闭连接之前先调用这个收尾工具，再把连接进程和它启动的程序一起收回，回执记录收尾是否成功和进程树是否退出。清单没有声明收尾工具时跳过这一步。收尾工具只按清单数据调用，不在通用层写某个服务的分支。

```mermaid
stateDiagram-v2
  state "任务连接中" as Open
  state "已叫停" as Cancelled
  state "收尾工具已调用" as Wrapped
  state "跳过收尾" as Skipped
  state "已核实进程树退出" as Closed
  [*] --> Open
  Open --> Cancelled: E01 用户叫停任务
  Cancelled --> Wrapped: E02 按清单调用声明的收尾工具
  Cancelled --> Skipped: E03 清单没有声明收尾工具
  Wrapped --> Closed: E04 收尾后连接进程树退出并有回执
  Skipped --> Closed: E05 连接进程树退出并有回执
  Closed --> [*]
```

| 边 | 验收证据 |
| --- | --- |
| E01、E02、E04 | 叫停后假服务收到一次收尾工具调用，随后连接进程和子进程都已退出，回执含收尾结果与退出码 |
| E01、E03、E05 | 没有声明收尾工具时不发收尾调用，连接进程和子进程仍退出并有回执 |

## 回执丢失后的处理

工具已经执行但没留下结果时，先按原操作身份找回执。幂等的工具可以重试同一调用；不幂等的工具不自动重发，只把“结果不明”交给模型，先读回实际状态再决定下一步。已有回执和原生会话核对继续使用，不另建一套。

```mermaid
stateDiagram-v2
  state "收到调用" as Received
  state "已有持久回执" as ReceiptFound
  state "回执丢失" as Missing
  state "可重复调用已重试" as Retried
  state "已返回结果" as Confirmed
  state "不幂等，等待读回" as Verify
  [*] --> Received
  Received --> ReceiptFound: R01 持久回执仍在
  ReceiptFound --> Confirmed: R02 直接恢复原结果
  Received --> Missing: R03 建立调用后未见持久回执
  Missing --> Retried: R04 声明幂等，重发同一调用
  Retried --> Confirmed: R05 重试返回结果
  Missing --> Verify: R06 声明不幂等，不重发并给出读回提示
  Verify --> Confirmed: R07 按读回状态继续
  Confirmed --> [*]
```

| 边 | 验收证据 |
| --- | --- |
| R01、R02 | 已有持久回执时不再次调用工具，恢复原正文 |
| R03、R04、R05 | 幂等工具回执丢失后重试一次并取得结果，服务调用记录只有重试后的完成 |
| R03、R06、R07 | 不幂等工具回执丢失后调用次数不增加，模型收到先读回状态的提示再继续 |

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
