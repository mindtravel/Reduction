# 检查电脑上的 Codex 订阅登录

你在手机上说「让电脑改一处代码」。电脑先查选定的 Codex 是否用 ChatGPT 登录。若显示 API 密钥、未登录或检查失败，本次订阅模式就停在这里，现有账号不变。调度者和执行者都应在实际接单前检查各自选择的环境。Windows 的登录不能代替 WSL 的登录。

Codex 的登录检查、程序查找、版本探测、隔离参数、会话和角色都收在 `plugin/model/codex` 插件里，经 PluginHost 清单注册为 `SubscriptionModelPlugin`。通用模型层和桌面宿主只通过这个接口读取安装、登录、模型和能力，不在源码里写 Codex 分支；`verifyPluginBoundaries` 的 BM15 检查会拒绝通用模块或宿主重新写回 Codex 标识。

Codex 自动更新会换到新的版本目录并删掉旧目录。插件每次读取安装状态和启动 Codex 进程前都重新定位：`REDUCTION_CODEX_EXE` 指向的文件还在就用它；不在了，只在同一安装布局里找最新的同级版本（`OpenAI\Codex\bin\<hash>\codex.exe`，或同一发布者的 `OpenAI.Codex_<版本>_<架构>__<发布者>\app\resources\codex.exe`），不到别处搜索，所以更新后不用重启 Reduction。

## 登录检查

```mermaid
stateDiagram-v2
  state "等待检查" as Idle
  state "核对账号" as Checking
  state "ChatGPT 已登录" as Ready
  state "请先登录" as SignedOut
  state "登录方式不符" as WrongAuth
  state "无法核对" as Unavailable
  [*] --> Idle
  Idle --> Checking: CS01 请求检查
  Checking --> Ready: CS02 确认订阅登录
  Checking --> SignedOut: CS03 尚未登录
  Checking --> WrongAuth: CS04 其他登录方式
  Checking --> Unavailable: CS05 检查失败
  Ready --> [*]
  SignedOut --> [*]
  WrongAuth --> [*]
  Unavailable --> [*]
```

CS01 用指定的本机程序通过标准输入输出启动 [Codex App Server](https://developers.openai.com/codex/app-server/)，握手后只发 `account/read`，关闭主动刷新。CS02 仅接受 `account.type=chatgpt`。CS03 要求明确的空账号，CS04 覆盖 API 密钥和其他身份。CS05 包括未安装、超时、协议错误和进程异常。只返回状态，丢弃原始响应与错误流，退出时回收本次进程。模型提供方和本机助手工具共用这一安装与账号检查；本机助手不再解析命令输出文本，也不再有第二套项目或程序开关。

检查只说明当前登录方式，不保证剩余额度、模型权限或实际执行成功。后续正式执行要在执行会话再次核对登录和提供方，禁止失败转用 API 密钥；调度者与执行者分线程，权限仍由工单控制。

## 验证

运行 `./gradlew :app:desktop-superagent-host:test --tests '*CodexSubscriptionTest'`。设置 `REDUCTION_CODEX_TRACE` 为临时文件绝对路径可导出脱敏状态，再运行 `node dev/checks/app/desktop-superagent-host/codex-subscription.mjs <临时文件>` 核对所有结果。独立验证真实账号时把 `REDUCTION_CODEX_EXE` 设为本机 Codex 可执行文件绝对路径。测试不发送模型请求，也不登录或登出。

## 在一个工作区试用

给启动 Reduction 的进程指定 `REDUCTION_CODEX_EXE` 为可信的 Windows 官方 codex.exe 绝对路径，再用 `REDUCTION_LOCAL_AGENT_PROJECT=beta` 指定唯一项目。启动桌面 Beta 后，内部项目 beta 的调度、执行和本机编程助手都用这一处解析，其他项目保持原设置。退出后去掉这两个变量就恢复原来的配置。上线前先在隔离工作区验证，不把变量写成系统默认值。

也可以只设置程序路径，在设置里为角色选择 `codex-subscription` 和模型。设置页只提交角色、提供方和模型，由工作区完成块修订检查、保存、读回和失败回滚，不读写内部设置块。显式指定项目时两种角色都锁定到订阅。订阅不覆盖听写整理、识图、论文翻译等其他模型调用。会话含图片时先核对实际模型能否接收原图，无法确认就保留材料并说明原因。

## 选定模型和查看状态

在设置的「插件 → Agent」可以分清谁负责派工、谁能接受委托。SuperAgent 负责组织工作。Codex CLI 可用同一份订阅分别承担派工和执行。Claude Code 与 dsh 是可以委托的本机程序，只有在 Windows 配好可执行文件和项目之后才显示已配置。WSL 里的安装不算 Windows 已配置。列表不启动这些程序，不读取对话，也不会把「已配置」说成「登录成功」。

Windows 启动时优先用配置好的程序。如果该位置已经失效，只在用户的 OpenAI Codex 安装目录内寻找签名有效的官方程序。没有可用文件时提示未找到，不改用别人的密钥。

两个角色沿用工作区的模型设置。填入 `codex-subscription` 和指定的模型名（例如 `gpt-6.3-astra`）后，每个新线程先按[官方协议](https://learn.chatgpt.com/docs/app-server)指定模型并核对返回值，成功才交给它本轮内容。选择 `default` 时使用 Reduction 默认的本机 Codex 模型 `gpt-6.3-astra`（隔离目录只包含这一项，便于在启动时停用内置工具；以后若 CLI 默认模型变化需另行核对）。清空该角色的覆盖即可恢复应用模型。文字和图片按[模型和多模态接入设计](../model/model-modalities.md)分别传输。用户和工具引用同一张图时，保留两处引用，只发送一份图像。

```mermaid
stateDiagram-v2
  state "读取角色设置" as Reading
  state "使用已选模型" as Ready
  state "未发送内容" as Stopped
  [*] --> Reading
  Reading --> Ready: CM01 创建指定模型的线程
  Reading --> Stopped: CM02 返回另一模型
  Reading --> Stopped: CM03 没有回传模型
  Ready --> [*]
  Stopped --> [*]
```

核对启动请求中的模型、返回的模型和线程 ID。CM02、CM03 必须在发送用户输入前停止。真实账号的协议检查只开两个临时线程，不发送推理请求。

## 设置里的同一份状态

在「常规」展开助手或执行者，在同一个下拉框选 DeepSeek、Codex 或其他模型。选 Codex 时用电脑上的订阅，隐藏 API 字段。选回 DeepSeek 时显示原来的地址和密钥。两个角色各选各的，点保存后生效。「插件 → Agent」只展示程序和承担的角色。

同一订阅下的模型各占一项。选中后，下方显示本机的登录状态和能收发的内容。模型支持看图并不代表它能生成图片。电脑未能确认时显示「待确认」。找不到程序、未登录或版本太旧时，同一行显示不可用及插件报告的原因。切回 API 或换了地址后，旧订阅的登录状态和能力立即消失。

在手机上，普通聊天所选服务与电脑任务分别显示。展开助手时，「电脑分配任务」只说明配对电脑用什么模型分配任务。展开执行者时，「电脑执行」说明工单实际使用的模型。这两行只读，失去连接或授权时隐藏，不改变手机的选择。

```mermaid
stateDiagram-v2
  state "读取配置" as Reading
  state "显示当前任务模型" as Selected
  state "显示共享模型" as Shared
  state "显示电脑任务模型" as Paired
  state "状态不可用" as Unknown
  [*] --> Reading
  Reading --> Selected: CA01 两角色选用订阅
  Selected --> Selected: CA02 改变模型与工具配置
  Selected --> Shared: CA03 清空覆盖
  Selected --> Unknown: CA04 配置读取失败
  Reading --> Paired: CA05 查看电脑分配任务与执行
  Paired --> Paired: CA06 电脑模型更新
  Paired --> Unknown: CA07 电脑状态失效
  Shared --> [*]
  Unknown --> [*]
```

检查角色标题、Agent 行、工具启用状态和刷新后的旧值消失，表单草稿始终不变。配置源是执行时选择模型的函数和组装本机助手工具时读取的程序、项目设置。工单自身还要通过权限及登录检查。

## 保存角色选择

```mermaid
stateDiagram-v2
  state "已读当前选择" as Ready
  state "重新显示原值" as Dropped
  state "保留本页选择" as Draft
  state "读回已保存选择" as Saved
  state "保留修改并提示" as Failed
  [*] --> Ready
  Ready --> Draft: MS01 选择另一种模型
  Draft --> Saved: MS02 读回订阅
  Draft --> Saved: MS03 读回共享配置
  Draft --> Failed: MS04 版本变化或读回不符
  Draft --> Dropped: MS05 放弃修改
  Draft --> Draft: MS06 切换同一服务下的模型
  Draft --> Draft: MS07 刷新能力与登录状态
  Draft --> Failed: MS08 另一角色保存失败
  Failed --> [*]
  Saved --> [*]
  Dropped --> [*]
```

下拉框合并共享配置目录和本机返回的模型选项。标题跟随选中项，Agent 页只显示实际运行状态。订阅选择只修改当前工作区对应角色的模型；设置页通过语义化角色接口提交提供方和模型，工作区核对版本并保留其他字段，随后读回实际角色模型。选回共享配置时清空该角色的本机选择。共享配置沿用原有保存与冲突检查，订阅不进入同步数据。

在同一工作区内用服务标识和模型标识一起定位选项。候选来自执行端返回的模型目录，工具行只读工具配置。刷新时允许登录状态和能力更新，保留草稿及编辑前的角色版本。两角色均被修改时，先检查两份版本。第二项保存失败时，用第一项的保存回执尝试撤回，不覆盖其他窗口的新修改。撤回未确认时也要保留草稿，提示重新读取。

用浏览器在同一选择器切换，核对字段是否隐藏、关闭后重开、提交的角色与版本、运行时读回，以及失败时草稿仍可见。共享配置已经保存但本机未确认时明确提示，不能报告整体成功。

## 请求状态

```mermaid
stateDiagram-v2
  state "角色已选择" as Selected
  state "校验环境" as Checking
  state "停止" as Stopped
  state "结构化回答" as Answer
  state "交还工具请求" as Tool
  [*] --> Selected
  Selected --> Checking: CR01 请求角色推理
  Checking --> Stopped: CR02 拒绝不符环境或答复
  Checking --> Answer: CR03 收到文字
  Checking --> Tool: CR04 返回已声明工具
  Checking --> Stopped: CR05 取消请求
  Stopped --> [*]
  Answer --> [*]
  Tool --> [*]
```

CR01 检查本机程序、当前登录、工具开关和官方提供方。CR02 包括权限不明、登录改变、未声明调用、协议异常和不完整回复。CR03–04 在完整响应结束后交给 Reduction；同一角色的常驻线程见下一节。所有工具执行继续经过原有权限和回执。CR05 终止本次子进程并确认退出。没有订阅时不会自动改用其他提供方。测试使用协议夹具，不代表真实额度或模型响应已经验证。

### 只读检查与限制

CR01 的本机检查还要实际创建两个不同的临时线程。每个线程只能读、不能联网，启动后重新检查账号。缺少线程编号或重复使用同一个编号不能算作双角色验证。检查到此为止，不发送 `turn/start`，不读取其他会话，也不能据此推断计费成功。

- 项目标识按完整字符串匹配，通配符无效。指定项目后，其他项目即使保存了订阅覆盖也不能借用该启动配置。Windows 进程必须能找到指定的 codex.exe。角色列表中的本地可用仅表示安装位置符合要求。
- 运行 `./gradlew :app:desktop-superagent-host:test --tests '*CodexRoleTest'`。Windows 设置了上述程序路径时，测试还会实际读取账号、检查本次进程是否禁用扩展和本机工具。测试不会提交真实推理。若设置了 `REDUCTION_CODEX_ROLE_TRACE`，用 `node dev/checks/app/desktop-superagent-host/codex-roles.mjs <临时文件>` 读取结果。
- 当前使用 [App Server](https://developers.openai.com/codex/app-server/) 的实验字段 `environments` 禁用本地环境，另设只读沙箱。版本升级后需复查。两角色共享 [ChatGPT 套餐限额](https://help.openai.com/en/articles/11369540-using-codex-with-your-chatgpt-plan)。尚未进行真实模型验收。


## 常驻会话与工具

一个角色选用 Codex 后，Reduction 只启动一个 App Server 进程并建立一个线程。进程和线程会一直留到这个角色结束：主会话在应用退出、切库、撤权或登出时归还，任务在结束时归还；同一角色跨多条用户消息继续使用同一个进程和线程。第一轮把已有上下文写入线程，之后每条用户消息只发送新增输入或工具回执，不再重发整段对话。模型直接看到 Reduction 声明的工具；同一个回合里可以连续调用多个工具，工具仍由宿主按原有权限执行并把结果交回。没有整轮 180 秒上限；只有连续 120 秒收不到任何协议消息才判失败，收到任何消息就重新计时。

这 120 秒计的是 App Server 标准输出上相邻两条消息的间隔，握手、建线程和推理共用同一个计时，不是整轮耗时，也不区分消息是不是模型输出。Codex 自己重试传输时发来的 `error`（`willRetry=true`）和 `warning` 都算进度，并各记一条诊断事件 `model.transport_notice`（`kind` 为 `retry` 或 `warning`，带 Codex 的原话和距本次请求开始的 `elapsedMs`）。2026-12-18 在 0.179.0-alpha.5.1 上实测：新进程的第一轮先用 WebSocket 连 `chatgpt.com`，本机网络下连不上，Codex 重试 5 次后改用 HTTPS 并在这个进程里一直沿用；一次真实工单因此首轮等了 117 秒（7 次连接各等 15 秒），其中最长的静默只有 30 秒，模型本身只用了约 4 秒。当前版本没有可由线程配置关闭 WebSocket 的开关：`responses_websockets` 功能已标为 `removed`，模型目录里的 `prefer_websockets=false` 不起作用，内置提供方 `openai` 不允许覆盖。

如果历史被外部改写（已处理消息的指纹前缀不符）或进程意外退出，下一次需要模型时只重建一次进程和线程并重灌当前历史，同时记一条可见的诊断事件 `model.session_rebuilt`；不会每轮静默重建。后续用户消息只发送新增输入，不再注入历史；同一张图片同时出现在历史注入、工具回执和新输入时只发送一份图像数据，其余位置保留同样的文字引用说明。

```mermaid
stateDiagram-v2
  state "未连接" as Idle
  state "准备会话" as Preparing
  state "线程常驻" as Ready
  state "等待工具回执" as WaitingTool
  state "重建会话" as Rebuilding
  state "退出中" as Closing
  state "已退出" as Stopped
  state "退出未确认" as Unclean
  [*] --> Idle
  Idle --> Preparing: CP01 启动进程并核对账号与配置
  Preparing --> Ready: CP02 建立常驻线程并写入已有上下文
  Preparing --> Closing: CP03 取消或检查不通过
  Ready --> WaitingTool: CP05 只发送新增输入并交还工具请求
  WaitingTool --> WaitingTool: CP06 收到工具回执并继续同一回合
  WaitingTool --> Ready: CP07 模型完成最终回答
  Ready --> Ready: CP12 下一条用户消息只发送新增输入并完成回答
  Ready --> Rebuilding: CP13 历史被改写或进程已退出
  Rebuilding --> Ready: CP14 重建进程和线程并重灌历史
  Rebuilding --> Closing: CP15 重建时取消或检查不通过
  Ready --> Closing: CP08 角色结束、切换模型、切库、撤权、登出或应用退出
  WaitingTool --> Closing: CP09 取消、断线或登录失效
  Closing --> Stopped: CP10 确认进程退出
  Closing --> Unclean: CP11 无法确认退出
  Stopped --> [*]
  Unclean --> [*]
```

CP01 只启动一个 App Server 进程，不向启动命令写入任何版本相关的功能开关；先读 `initialize` 握手返回的 Codex 版本（无法识别时再运行同程序 `--version`），低于支持 `dynamicTools` 的 `0.177.4` 就在建立线程前提示「Codex 版本太旧，需要升级到 0.177.4」；再核对 ChatGPT 登录，通过 `config/read` 和当前版本的功能列表读取实际存在的配置键与功能名，按语义清单生成只包含这些键的隔离配置，随后在 `thread/start` 的 `config` 中关闭并回读核对；任何一项无法确认都不建立线程。CP02 用 `thread/start` 的 `dynamicTools` 声明本角色实际可用的 Reduction 工具；响应必须回传指定模型、只读沙箱、空的 `instructionSources`。CP05–07 用 `item/tool/call` 服务端请求接收工具调用，再用同一条请求编号回传 `contentItems`；同一个 Codex 回合没有工具次数上限。CP12 在已常驻的线程上只发送下一条用户消息。CP13–15 只在历史前缀不符或连接已断时重建一次并重灌历史，诊断事件带 `reason`；重建仍走 CP01 相同的账号、版本与配置检查。CP08–09 在角色结束、关闭会话、取消、选择改变、切换库、撤权或退出时终止进程；CP10 必须等到进程实际退出，CP11 保留未确认状态交给上层重试。`CodexProcesses.list()` 可查当前占用的进程编号、会话、账号提供方、模型、开始时间和线程编号。通用会话层只按 `SubscriptionModelPlugin` 的跨轮保持声明决定是否留下会话，不识别 Codex。**未验证**：真实账号的模型响应、额度、服务端实际收到的工具列表和真实退出时序。

## 支持的版本与按版本探测

Reduction 需要 Codex App Server 的 `dynamicTools` 和只读线程能力，最低支持 `0.177.4`。用户电脑上实际安装的版本可能比最低版本新，功能开关的名字和位置会变化；2026-12-16 实测的 Windows 安装是 `codex-cli 0.178.0-alpha.5`，它的 `config/read` 只列出 20 个已显式出现的功能键（完整配置里共有 109 个顶层键），而功能列表接口列出 254 个功能名和各自阶段。旧版写死的 47 个 `features.*` 参数在 0.178 启动时直接报 `unknown configuration field features.config_tools`，所以不再把功能清单写死在启动命令里。

现在每个角色仍只启动一个 App Server 进程，启动命令不写任何 `-c` 配置。握手并核对 ChatGPT 登录后，先用 `config/read` 读取这个版本实际返回的配置键，再用同一版本提供的只读功能列表（`experimentalFeature/list`，App Server 的等价只读接口）读取实际存在的功能名和阶段。必须关闭的能力用语义清单表达：内置命令行、查看与等待工具、补丁、联网搜索、项目说明与环境提示、记忆、插件与应用、MCP 服务器、技能、计划与提问工具、浏览器与电脑操作、图片生成、自动化脚本与代码模式。对每一项：

- 当前版本有对应配置键或功能名时，只把这些存在的键写进 `thread/start` 的 `config`；`config` 只使用 `config/read` 列出的顶层键，功能开关只使用功能列表里的名字。字段包括项目文档、环境说明、权限/应用/协作说明、技能说明、记忆、计划/提问工具、用户已有的 MCP 服务器和插件条目，以及临时模型目录 `model_catalog_json`。
- 功能列表把某项能力的所有候选开关都标为 `removed` 时，才把它当作该版本已经没有这项能力，依据是该版本自己的 `stage=removed` 记录。
- 缺少必关能力的配置键，功能列表里也找不到对应项，也没有 `removed` 依据时，在建立线程前拒绝启动，错误信息写明是哪一项能力无法确认。例如缺少 `project_doc_max_bytes` 时提示「项目说明与环境提示」无法确认。

```mermaid
stateDiagram-v2
  state "启动进程" as Probe
  state "核对登录与版本" as Reading
  state "读取实际键集合" as Keys
  state "建立隔离线程" as Ready
  state "拒绝启动" as Refused
  [*] --> Probe
  Probe --> Reading: CV01 握手与版本探测
  Reading --> Keys: CV02 读取 config/read 与功能列表
  Keys --> Ready: CV03 每项必关能力有键或 removed 依据，thread/start 成功并回读
  Keys --> Refused: CV04 必关能力无法确认
  Reading --> Refused: CV05 版本过旧或登录不符
  Ready --> [*]
  Refused --> [*]
```

`thread/start` 返回后，再用带 `threadId` 的只读功能列表回读本次线程的开关，任何应关未关的功能都使本次启动失败。真实 0.178.0-alpha.5 只读核对（不发对话，临时目录结束后删除）的记录：`initialize` 返回 `reduction/0.178.0-alpha.5`，`account/read` 为 `chatgpt`/`pro`，`config/read` 109 个顶层键，功能列表 254 项；生成的线程配置关闭 66 个当前版本存在的语义功能开关，回读 `still_enabled` 为空，`thread/start` 返回 `model=gpt-6.3-astra`、`sandbox={readOnly,networkAccess=false}`、`instructionSources=[]`。没有登录、登出、读取凭据文件内容或改动安装。

## 实测空载开销

先看结论：新版本按上面的语义清单关闭功能后，「回复 ok」一轮的空载输入从上一轮的 32,827 token 降到 22 token（我们的 11 字短提示 + 「回复 ok」）。32,827 不是 `baseInstructions` 或模型目录里的提示模板造成的：把短提示换成空串只少 14 token，把模型目录换成 Codex 自带的大目录条目只到 3,643 token。真正的大头是插件、应用和 MCP 这组功能开关：只把这组开关重新打开（其余仍关闭），输入立刻回到 30,045 token，并出现 `mcpServer/startupStatus/updated`；把全部语义开关关闭再测是 22 token。也就是说约 3.0 万 token 来自这组功能带来的附加内容，剩余约 2.8 千由其他内置功能开关带来；只靠回执无法区分服务端请求里逐条是哪段说明或工具定义，这一点仍未被直接观察。

每次真实对话都在单独的 Windows 临时空目录中运行，只发送「回复 ok」，结束后删除目录；每行只改一个变量，模型目录统一用 `context_window=100000` 便于确认目录确实生效（回执 `modelContextWindow=95000`）。共 8 次真实对话：

| 变量 | 输入 token | 缓存命中 | 输出 token | 说明 |
| --- | ---: | ---: | ---: | --- |
| 基线：短提示、短模型目录、无 `dynamicTools`、默认推理 | 22 | 0 | 5 | 全部语义开关关闭 |
| `baseInstructions` 改为空串 | 8 | 0 | 5 | 短提示本身占 14 token；自带系统提示没有叠加进来 |
| 模型目录去掉提示模板与 `base_instructions`（空串） | 22 | 0 | 5 | 线程的短提示已覆盖，不再增加输入 |
| `dynamicTools` 带 1 个工具 | 58 | 0 | 5 | 一个工具声明增加 36 token |
| 模型目录默认推理摘要改为 `none` | 22 | 0 | 5 | 输入不变，输出仍为 5 |
| 模型目录换成 Codex 自带完整条目 | 3,643 | 0 | 5 | 仍远低于 3.2 万，说明大头不是目录模板 |
| 只保留上一轮的 5 个功能开关（其余语义开关未关） | 32,807 | 0 | 5 | 复现上一轮约 3.2 万 |
| 只打开插件/应用/MCP 功能组，其余关闭 | 30,045 | 0 | 5 | 这组开关是主要来源 |

协议依据仍是 App Server 0.177.4 的 `thread/start.dynamicTools`、服务端 `item/tool/call` 和 `DynamicToolCallResponse.contentItems`；0.178.0-alpha.5 的实际协议和只读核对已按上面的流程通过。收到任何未声明的内置工具或本机操作请求仍立即停止本轮，登录和密钥规则不变：启动进程时移除 `CODEX_API_KEY`、`OPENAI_API_KEY`、`OPENAI_BASE_URL`，只接受 `account/read` 的 `chatgpt`，运行中改用 API 密钥立即失败并退出。

版本升级后要重新核对协议字段与功能列表。Codex 专属代码和夹具都在 `plugin/model/codex`；隔离测试覆盖：`./gradlew :plugin:model:codex:test`，`./gradlew :app:desktop-superagent-host:test --tests '*Codex*'`，以及 `:plugin:model:codex:verifyCodexSession`（核对本页常驻会话状态图与基准）、`:plugin:model:codex:verifyModalities`（核对多模态状态图）。夹具覆盖 0.177 与 0.178 两种键集合、缺少必关项时拒绝启动、应关未关时失败，以及 `removed` 能力依据。
