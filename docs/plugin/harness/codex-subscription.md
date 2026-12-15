# 检查电脑上的 Codex 订阅登录

你在手机上说「让电脑改一处代码」。电脑先查选定的 Codex 是否用 ChatGPT 登录。若显示 API 密钥、未登录或检查失败，本次订阅模式就停在这里，现有账号不变。调度者和执行者都应在实际接单前检查各自选择的环境。Windows 的登录不能代替 WSL 的登录。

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

同一订阅下的模型各占一项。选中后，下方显示本机的登录状态和能收发的内容。模型支持看图并不代表它能生成图片。电脑未能确认时显示「待确认」。切回 API 或换了地址后，旧订阅的登录状态和能力立即消失。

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

CP01 在启动进程时传入隔离参数；先读 `initialize` 握手返回的 Codex 版本（无法识别时再运行同程序 `--version`），低于支持 `dynamicTools` 的 `0.177.4` 就在建立线程前提示「Codex 版本太旧，需要升级到 0.177.4」；再核对 ChatGPT 登录、`config/read` 和用户的 MCP/插件开关，任何一项未通过都不建立线程。CP02 用 `thread/start` 的 `dynamicTools` 声明本角色实际可用的 Reduction 工具；响应必须回传指定模型、只读沙箱、空的 `instructionSources`。CP05–07 用 `item/tool/call` 服务端请求接收工具调用，再用同一条请求编号回传 `contentItems`；同一个 Codex 回合没有工具次数上限。CP12 在已常驻的线程上只发送下一条用户消息。CP13–15 只在历史前缀不符或连接已断时重建一次并重灌历史，诊断事件带 `reason`；重建仍走 CP01 相同的账号、版本与配置检查。CP08–09 在角色结束、关闭会话、取消、选择改变、切换库、撤权或退出时终止进程；CP10 必须等到进程实际退出，CP11 保留未确认状态交给上层重试。`CodexProcesses.list()` 可查当前占用的进程编号、会话、账号提供方、模型、开始时间和线程编号。通用会话层只按 `SubscriptionModelPlugin` 的跨轮保持声明决定是否留下会话，不识别 Codex。**未验证**：真实账号的模型响应、额度、服务端实际收到的工具列表和真实退出时序。

### 协议依据和停用的内置能力

启动时先核对版本：`initialize` 返回的 `userAgent` 带可用版本号时以它为准，否则运行同一可执行文件的 `--version`；两者都拿不到或低于 `0.177.4` 时，在 `thread/start` 之前失败并给出升级提示，不退回旧的单工具或拼文字方式。

依据是 App Server 0.177.4 的协议 schema 与源码：`thread/start` 的 `dynamicTools`（初始化时声明 `experimentalApi: true`）、服务端 `item/tool/call` 请求及 `DynamicToolCallResponse.contentItems`。没有把工具说明拼进文字或沿用单工具输出格式。

- **系统提示**：`thread/start.baseInstructions` 使用 Reduction 给这个角色的系统消息，`developerInstructions` 置空；不叠加 Codex 自带提示。
- **项目说明和环境**：启动参数 `project_doc_max_bytes=0`、`include_environment_context=false`、`include_environment_context_time=false`、`include_collaboration_mode_instructions=false`、`include_apps_instructions=false`、`include_permissions_instructions=false`、`skills.include_instructions=false`；`thread/start` 返回的 `instructionSources` 非空即判失败。
- **内置工具**：进程启动时用临时 `model_catalog_json` 把所选模型的 `shell_type` 设为 `disabled`、`apply_patch_tool_type` 设为 `null`、`tool_mode` 设为 `direct`、`supports_search_tool` 设为 `false`，避免模型自带的 shell、补丁和代码模式工具进入请求；同时用 `features.*=false` 停用 `shell_tool`、`unified_exec`、`unified_exec_tty`、`view_image`、`sleep_tool`、`image_generation`、`web_search_request`、`web_search_cached`、`web_search_indexed_default`、`standalone_web_search`、`multi_agent*`、`code_mode*`、`config_tools`、`request_permissions_tool`、`exec_permission_approvals`、`write_stdin_approval`、`goals`、`token_budget`、`current_time_reminder`、`tool_suggest`、`recommended_plugins`、`default_mode_request_user_input`、`send_message_to_user_async` 等工具开关；`web_search="disabled"`，`tools.update_plan.enabled=false`，`tools.experimental_request_user_input.enabled=false`。`config/read` 逐项核对功能开关，线程配置把用户已启用的 `mcp_servers` 和 `plugins` 全部设为 `enabled=false`。收到任何未声明的内置工具或本机操作请求立即停止本轮。
- **记忆与插件**：`features.memories=false`、`features.memory_tool=false`、`features.chronicle=false`、`memories.generate_memories=false`、`memories.use_memories=false`；`features.plugins=false`、`features.remote_plugin=false`、`features.apps=false`、`features.hooks=false`、`features.plugin_hooks=false`、`features.agent_message_board*` 关闭。`notify=[]`，不启动用户配置的通知程序。
- **登录和密钥**：启动进程时移除 `CODEX_API_KEY`、`OPENAI_API_KEY`、`OPENAI_BASE_URL`；只接受 `account/read` 的 `chatgpt`，运行中收到 `account/updated` 换成 API 密钥等非 ChatGPT 方式立刻失败并退出，不改用 API 密钥。

版本升级后要重新核对协议字段和上述配置项。隔离测试覆盖：`./gradlew :plugin:model:support:test --tests '*Codex*'`，`./gradlew :app:desktop-superagent-host:test --tests '*Codex*'`，以及 `:plugin:model:support:verifyCodexSession`（核对本页常驻会话状态图与基准）。
