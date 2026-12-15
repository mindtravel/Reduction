# Claude Code 命令行当分配者和执行者

你安装并登录 Claude Code 订阅后，可以在设置里把它选来分配任务，也可以选来执行任务。Reduction 先只读核对程序路径和订阅登录；当前不是订阅登录、尚未登录或程序不可用时，这个角色不会启动，也不会改用 API 密钥。角色启动后只保留一个常驻命令行会话，第一轮给它这个角色的说明和你交代的事，之后每轮只送新增输入。Claude Code 自带的系统提示、内置工具、项目说明（`CLAUDE.md`）、插件和记忆都不加载；它需要的工具由 Reduction 在本机回环地址上提供，只列出这个角色当前获准使用的工具。你取消、撤权、切换卡库或角色结束时，Reduction 先收回工具调用权，再结束本次启动的进程并核对它确实退出；没有进展才判失败，模型一直有进展时不设整轮时限。

这是设计文档，本轮不实现。现有的“整件事委托”方式（`LocalAgentRunner`）保持原样；本设计是让 Claude Code 作为分配或执行角色的新路径，两者不混用。文中每条结论标明来源：**已实测**（本轮在这台机器上执行过只读检查或命令）、**来自帮助输出**（本机 Claude Code 2.1.325 的 `claude --help` / `claude mcp --help` 原文）、**推测**（需要实现后验证）、**未量**（本轮没有测到数值）。

## 本机只读检查结论

- **已实测** 本机程序：`claude --version` 输出 `2.1.325 (Claude Code)`；帮助输出来自同一程序。
- **已实测** 登录检查（只读，不登录、不登出）：运行 `claude auth status --json`，结果为 `loggedIn: true`，但 `authMethod: "api_key"`、`apiKeySource: "ANTHROPIC_API_KEY"`、`loginExpiresAt: null`。`~/.claude/.credentials.json` 不存在，`~/.claude.json` 没有 `oauthAccount` 字段。因此本机当前是 API 密钥方式，不是 Claude 订阅登录。
- **已实测** 因为本机没有登录 Claude 订阅，按任务要求只做帮助输出分析：没有发送任何模型请求（0 次，额度 30 次），所有输入 token 数字都记为**未量**。
- **风险** 用户设置的环境变量里配置了 `ANTHROPIC_API_KEY`（以及自定义 `ANTHROPIC_BASE_URL`）。即使以后用订阅账号登录，直接启动仍可能被这个环境变量按 API 密钥方式使用。角色启动时必须忽略这些设置来源并拒绝 API 密钥方式，不能悄悄扣 API 密钥额度；本轮没有修改用户设置。
- **风险** 用户 2026-12-15 同意个人使用接入订阅命令行；下面关于订阅登录的判断以 Claude Code 自己的只读状态为准，不读取、不保存登录令牌或真实对话。

## 帮助输出里与此设计直接相关的原文

**来自帮助输出**：以下是本机 `claude --help` 和 `claude mcp --help` 的相关行，原文照录（省略号表示中间其他选项）。

```text
  --bare                                Minimal mode: skip hooks (those defined
                                        in settings and by installed plugins;
                                        features built into Claude Code are
                                        unaffected), LSP, plugin sync,
                                        attribution, auto-memory, background
                                        prefetches, keychain reads, and
                                        CLAUDE.md auto-discovery. Sets
                                        CLAUDE_CODE_SIMPLE=1. Anthropic auth is
                                        strictly ANTHROPIC_API_KEY or
                                        apiKeyHelper via --settings (OAuth and
                                        keychain are never read). ...
  --safe-mode                           Start with all customizations
                                        (CLAUDE.md, skills, installed plugins,
                                        hooks, MCP servers, custom commands and
                                        agents, output styles, workflows, custom
                                        themes, keybindings, and more) disabled
                                        — useful for troubleshooting a broken
                                        configuration. Admin-managed (policy)
                                        settings still apply. Auth, model
                                        selection, built-in tools and plugins,
                                        and permissions work normally. Sets
                                        CLAUDE_CODE_SAFE_MODE=1.
  --restricted                          Restricted mode: removes the built-in
                                        tools that run commands or code (Bash,
                                        PowerShell and the other code-running
                                        tools) and WebFetch unless --tools names
                                        them, and ignores user, project and
                                        local settings files (managed settings
                                        and --settings still apply; add
                                        --strict-mcp-config to skip MCP servers
                                        too). Also confines the file tools to
                                        the working directories (--add-dir
                                        included), refuses bypassPermissions,
                                        and lets only a person or the configured
                                        permission handler approve writes to
                                        settings, git and tool-configuration
                                        files.
  --tools <tools...>                    Specify the list of available tools from
                                        the built-in set. Use "" to disable all
                                        tools, "default" to use the default set,
                                        or specify tool names (e.g.
                                        "Bash,Edit,Read").
  --allowedTools, --allowed-tools <tools...>
      Comma or space-separated list of tool names to allow (e.g. "Bash(git *)
      Edit")
  --disallowedTools, --disallowed-tools <tools...>
      Comma or space-separated list of tool names to deny (e.g. "Bash(git *)
      Edit")
  --disable-slash-commands              Disable all skills and commands
  --no-chrome                           Disable Claude in Chrome integration
  --system-prompt <prompt>              System prompt to use for the session
  --append-system-prompt <prompt>       Append a system prompt to the default
                                        system prompt
  --system-prompt-snapshot <on|off>     Record the system prompt once per
                                        conversation and reuse it verbatim on
                                        every request and resume. on (the
                                        default, except under --bare outside
                                        cloud and background sessions): the
                                        prompt is rendered on the conversation's
                                        first request — a --system-prompt or
                                        --append-system-prompt included — sent,
                                        and recorded; every later request and
                                        resume sends the record as-is, even when
                                        a later launch passes different text,
                                        until the conversation is compacted.
                                        off: never record; the prompt is
                                        rendered fresh every request (for
                                        iterating on prompt text). (choices:
                                        "on", "off")
  --exclude-dynamic-system-prompt-sections
      Move per-machine sections (cwd, env info, memory paths, git status) from
      the system prompt into the first user message. Improves cross-user
      prompt-cache reuse. Only applies with the default system prompt (ignored
      with --system-prompt). (default: false)
  --setting-sources <sources>           Comma-separated list of setting sources
                                        to load (user, project, local).
  --settings <file-or-json>             Path to a settings JSON file or a JSON
                                        string to load additional settings from
  --mcp-config <configs...>             Load MCP servers from JSON files or
                                        strings (space-separated)
  --strict-mcp-config                   Only use MCP servers from --mcp-config,
                                        ignoring all other MCP configurations
  --print                               Print response and exit (useful for
                                        pipes). ...
  --input-format <format>               Input format (only works with --print):
                                        "text" (default), or "stream-json"
                                        (realtime streaming input) (choices:
                                        "text", "stream-json")
  --output-format <format>              Output format (only works with --print):
                                        "text" (default), "json" (single
                                        result), or "stream-json" (realtime
                                        streaming output) (choices: "text",
                                        "json", "stream-json")
  --include-partial-messages            Include partial message chunks as they
                                        arrive (only works with --print and
                                        --output-format=stream-json)
  --replay-user-messages                Re-emit user messages from stdin back on
                                        stdout for acknowledgment (only works
                                        with --input-format=stream-json and
                                        --output-format=stream-json)
  -c, --continue                        Continue the most recent conversation in
                                        the current directory
  -r, --resume [value]                  Resume a conversation by session ID or
                                        name, or open interactive picker with
                                        optional search term
  --session-id <uuid>                   Use a specific session ID for the
                                        conversation (must be a valid UUID)
  --fork-session                        When resuming, create a new session ID
                                        instead of reusing the original (use
                                        with --resume or --continue)
  --no-session-persistence              Disable session persistence - sessions
                                        will not be saved to disk and cannot be
                                        resumed (only works with --print)
  --permission-mode <mode>              Permission mode to use for the session
                                        (choices: "acceptEdits", "auto",
                                        "bypassPermissions", "manual",
                                        "dontAsk", "plan")
  --permission-prompts <target>         Who answers permission prompts with
                                        --print: "host" (the SDK host or
                                        --permission-prompt-tool) or "none"
                                        (nobody: anything that would prompt is
                                        denied automatically; the permission
                                        mode still decides everything else)
                                        (choices: "host", "none", default:
                                        "host")
  --model <model>                       Model for the current session. Provide
                                        an alias for the latest model (e.g.
                                        'fable', 'opus', or 'sonnet') or a
                                        model's full name.
```

`claude mcp --help` 和 `claude mcp add --help`：

```text
  add-json [options] <name> <json>      Add an MCP server (stdio, SSE, HTTP, or
                                        WebSocket) with a JSON string
  -t, --transport <transport>  Transport type (stdio, sse, http). Defaults to
                               stdio if not specified.
  -H, --header <header...>     Set headers for HTTP/SSE servers, repeat for more
                               (e.g. -H "X-Api-Key: abc123")
```

## 空载测量

**未量** 本机没有订阅登录，所以下表没有任何 token 数值。测量计划和脚本已经准备好；等本机有 Claude 订阅登录后，同一脚本在空临时目录里对每种配置只发一句「回复 ok」的最小请求，读取 CLI 输出里的用量字段，总请求不超过 30 次。配置只使用上面帮助输出列出的开关，不猜参数。

| 配置 | 帮助列出的开关 | 帮助说明或推断 | 输入 token（样本数） |
| --- | --- | --- | --- |
| 默认（空临时目录） | 无额外开关 | 自带系统提示 + 内置工具说明 + 项目/记忆加载 | **未量** |
| 替换系统提示 | `--system-prompt <prompt>` | 替换默认系统提示（不是追加；追加是另一个开关） | **未量** |
| 清空内置工具 | `--tools ""` | 帮助原文：Use `""` to disable all tools | **未量** |
| 替换提示 + 清空工具 | 以上两者 | 组合后的固定开销 | **未量** |
| 不加载设置来源 | `--setting-sources ""` | 帮助只列出 user、project、local 逗号分隔；空值是否等价于一个都不加载需实测（**推测**） | **未量** |
| 安全模式 | `--safe-mode --setting-sources ""` | 关闭 CLAUDE.md、技能、插件、钩子、MCP、自定义命令与代理等；保留登录、模型选择、内置工具和权限 | **未量** |
| 目标空载配置 | `--safe-mode --setting-sources "" --system-prompt <本角色提示> --tools "" --strict-mcp-config --no-chrome --disable-slash-commands` | 只留显式 Reduction MCP 与角色提示；不带工具时先量内置开销 | **未量** |
| 受限模式 | `--restricted` | 只移走运行命令/代码的内置工具和 WebFetch，文件工具仍在（帮助原文），不能单独当作全部关闭 | **未量** |
| 流式 JSON 输入输出 | `--print --input-format stream-json --output-format stream-json` | 常驻会话与每轮增量输入；消息格式需先按本机输出确认（**推测**） | **未量** |
| 会话续接 | `--session-id <uuid>`、`--resume <id>`；对照 `--no-session-persistence` | 续接不重发正文；恢复后的用量和 stdin 字节需实测（**推测**） | **未量** |
| 裸最小模式 | `--bare` | 跳过钩子、插件、自动记忆、CLAUDE.md 自动发现和钥匙串读取，但帮助明确说 OAuth 和钥匙串永不读取，订阅登录不可用 | 不测（与订阅登录冲突） |

测量脚本放在 `dev/checks/plugin/harness/claude-code-measure.mjs`。它只读检查登录；不是订阅登录时立即输出未量并退出，不发送请求。是订阅登录时，它在系统临时目录下新建空目录并清理，对表中的单请求配置逐一执行最小请求（默认 1 个样本，可用 `--samples` 指定，最多 3 个，总请求不超过 30），输出 JSON 用量摘要。流式 JSON 输入输出和会话续接的消息格式帮助里没有给出，需先按本机输出确认，确认后再补入测量。

## 常驻进程、增量输入与会话续接

**来自帮助输出** 帮助同时提供了 `--print`、`--input-format stream-json`（realtime streaming input）、`--output-format stream-json`（realtime streaming output）、`--include-partial-messages` 和 `--replay-user-messages`（标准输入重发用户消息作为确认）。`--resume`、`--session-id`、`--continue` 和 `--fork-session` 提供会话续接；`--system-prompt-snapshot on` 把系统提示在会话第一次请求时记录，之后每次请求和续接原样复用。

**推测** 一个角色启动一个 `--print --input-format stream-json --output-format stream-json` 常驻进程；第一轮通过标准输入送角色提示与本次输入，后续每轮只送新增的一条用户输入，不再把之前对话或工具说明重复拼成文字送进去。Claude Code 自己维护会话上下文。若要确认这一点，不能只看命令行退出码，要同时核对：多轮只有一个进程、标准输入每轮只增加新增输入、同一会话 ID 保持、用量字段随历史的变化。

**推测** 断线或进程意外退出后，Reduction 用原会话 ID 执行 `--resume <session-id>` 而不是重新把历史发一遍。恢复前先核对会话属于同一个角色、同一个工作目录、同一份订阅登录和同一个卡库/工作区；原会话不存在、不属于该角色或被其他活进程同时写入时停下并报告，不能悄悄新开一个会话继续。`--no-session-persistence` 会禁止落盘，也就不能续接，所以角色需要续接时不能加这个开关。另需注意帮助原文：`--system-prompt-snapshot on` 在续接时仍发送第一次记录的系统提示；角色的提示版本变化后，旧会话不能悄悄换提示续用，应作为新的角色会话或在版本不匹配时停止。是否需要保存会话文件、保存多久、如何清理，是需要用户定的选择。

## Reduction 的工具通过本机 MCP 反向提供

**来自帮助输出** `--mcp-config` 可以从 JSON 文件或字符串加载 MCP 服务，`--strict-mcp-config` 只使用这里给出的 MCP 服务，忽略其他 MCP 配置；`claude mcp add-json` 说明支持 stdio、SSE、HTTP 或 WebSocket，HTTP 传输可带请求头。因此“Claude Code 连到 Reduction 提供的 MCP 服务”在帮助层面有入口，具体 JSON 字段和请求头写法要在实现时用本机假 MCP 服务实测（**推测**）。

**推测 / 现状核对** 当前 beta 只有外部的 MCP 接入层（Reduction 作为客户端连接第三方 MCP 服务），没有现成的入站 MCP 服务端点。s50 的通用 MCP 接入层补齐副作用声明、确认、任务期间保持连接和重复调用语义后，应在同一个工具调度器/能力注册表上增加一个只监听回环地址的 MCP 端点，而不是另外写一套工具转发。端点为每个角色会话签发随机令牌，只绑定本机地址、当前角色、会话和授权代次；令牌放在仅本进程可读的临时配置文件里交给 `--mcp-config`，不放命令行参数。`tools/list` 每次按该角色当前授权取交集；`tools/call` 只接受已声明工具和合法参数，执行前重新核对授权，结果通过现有回执、确认和幂等语义返回。端点不暴露任意 HTTP 转发、工作区路径参数或模型自选的命令、地址、请求头。撤销、取消、切换卡库立即递增代次并拒绝新调用。

**来自帮助输出** 内置工具可以用 `--tools ""` 全部关闭（帮助原文：Use `""` to disable all tools）；`--tools` 明确说的是 built-in set，MCP 工具是否在 `""` 下仍然可用需要实测（**推测**）。`--restricted` 只移走运行命令/代码的工具和 WebFetch，文件读写工具等仍在，不能单独满足要求。

**来自帮助输出 / 推测** 目标启动组合先用：`--tools ""` 关闭全部内置工具；`--system-prompt <角色说明>` 替换默认系统提示（不用 `--append-system-prompt`）；`--safe-mode` 关闭 `CLAUDE.md`、技能、插件、钩子、MCP、自定义命令和代理等自定义内容，同时保留订阅登录、模型选择和权限；`--setting-sources ""` 不读用户/项目/本地设置来源，避免自定义环境变量和 API 密钥混入（空值行为需实测，管理策略设置仍会生效）；`--strict-mcp-config` 加显式 `--mcp-config` 只连 Reduction 的端点；`--no-chrome` 关闭 Chrome 集成；`--disable-slash-commands` 关闭技能和命令；`--permission-mode manual` 与 `--permission-prompts none` 让任何需要弹窗的默认权限自动拒绝，真正的工具授权由 Reduction 的 MCP 端点判断。工作目录用每个会话独立的空临时目录，不放项目文件。是否需要 `--disable-slash-commands` 与安全模式组合、自动记忆是否被安全模式完全关闭，都必须通过实际捕获的请求和工具列表确认（**推测**）。

**关不掉时怎么办** `--bare` 明确跳过自动记忆、`CLAUDE.md`、钩子和插件，但帮助明确说 OAuth 和钥匙串永不读取，订阅登录用它就用不了；所以不能把 `--bare` 当作订阅角色的方案，也不为它改用 API 密钥。若实现后实测仍发现自带系统提示、内置工具、项目说明或记忆进入实际请求（例如 `--tools ""` 不能去掉工具声明、或安全模式不能关闭自动记忆），就停止接入并报告缺口，不把工具说明拼进文字硬凑，也不默认接受“有一点额外开销”。需要用户决定是等待 CLI 提供开关，还是只在明确的“整件事委托”模式下使用现有 `LocalAgentRunner`。

## 两种角色各自需要什么

以下角色边界是**推测**/设计约定，实施后从实际启动参数、MCP 工具清单和回执核对。

| | 分配者 | 执行者 |
| --- | --- | --- |
| 用途 | 理解用户意图，查获准资料，决定交给谁或直接回答 | 完成被分配的独立任务，交回结果和证据 |
| 会话与进程 | 每个分配角色一个常驻进程和会话 | 每个执行角色一个常驻进程和会话；不共享分配者的会话 |
| 工作目录 | 空临时目录，不挂项目文件 | 空临时目录；文件读写和命令只通过 Reduction 的 MCP 工具进入授权工作区沙箱 |
| 系统提示 | Reduction 给该角色的说明，替换自带系统提示 | 同左 |
| 可用工具 | 只由 MCP 端点暴露该角色获准的只读/决策工具；不需要文件或命令行就不提供 | 由 MCP 端点暴露该任务获准的文件、命令、卡片等工具；全部沿用工作区授权和沙箱 |
| 记忆/项目说明 | 不加载 `CLAUDE.md`、技能、插件、用户记忆 | 同左 |
| 输出 | 通过既有模型会话协议返回决定/计划或文字；需要结构化结果时由宿主校验末端工具回执 | 返回结果文字和工具回执；完成仍由既有验收核对，不接受一行“完成” |
| 不做什么 | 不直接写工作区，不把越权工具暴露给执行者 | 不取得分配者以外的权限，不跳过确认和回执 |

**推测** Claude Code 自己会在一次会话内循环调用 MCP 工具并接收工具结果，然后再继续推理或给出最终文字。为了让权限和回执只有一条路径，MCP 端点的每次调用都走现有工具调度器；Reduction 的角色会话适配层把这次 CLI 会话的最终答复接回现有 `ModelSession`/模型协议，并核对本轮必需的结构化结果是否真的由端点收到有效回执。若某个角色必须由 Reduction 的模型循环逐次拿工具调用来校验，而不是由 CLI 在会话内完成工具往返，需要单独设计并与本方案二选一；这是下面列出的用户选择之一。

## 授权、取消、撤权、切库、无进展失败

以下是**推测**/设计约定，实施后以进程退出回执、端口关闭和令牌拒绝为证据：

- **授权**：进程启动前只读核对程序路径、角色设置、工作区授权和订阅登录；只有订阅登录可用，API 密钥或未知方式直接拒绝。MCP 令牌绑定角色、会话、卡库/工作区和授权代次；每次工具调用在端点重新核对当前授权。
- **取消**：停止接收新输入，撤销该会话的 MCP 令牌并拒绝迟到调用，结束本次启动的进程树；只有拿到进程树退出回执、端口关闭和令牌失效的证据才记为已停止，确认不了就保持“退出未确认”，不自动重发。
- **撤权**：先拒绝新调用和宿主提交，再收回进程；进行中的工具按现有取消和回执规则处理，已产生的副作用先按回执核对，不重放。
- **切库**：会话属于原卡库/工作区身份。切换时先撤销并收回原库的全部角色进程，确认退出后才按新库建立新会话；旧会话不能继续向旧库或新库写入。无法确认退出时报告占用的进程编号和未回收状态，不悄悄新开进程顶替。
- **无进展判失败**：不设整轮或整会话总时限。只有实际的流式输出、工具调用/回执、进程 I/O 或用户确认结果才算进展；等待用户确认时按确认自身的过期规则处理，不当作模型有进展。连续没有进展达到约定窗口后撤销令牌并收回进程，确认退出后判失败；退出未确认则记为退出未确认。保活、心跳或固定轮询不算进展。

## 和 Codex 共用的“一家订阅 = 一个插件”接口

**推测 / 依据现有代码** 现在 `runtime/model` 已有 `LocalModelAccess` + `LocalModelCatalog`：插件报告 provider、名称、默认模型、是否已安装、是否锁定、不可用原因、程序身份 `programKey`，并通过只读 `discover` 返回登录状态、可用模型及能力，`open` 创建绑定该模型配置的 `ModelSession`。Codex 的 `CodexRole` 已是这个形状；Claude Code 应作为第二个实现接入同一接口，不在模型选择和路由层为某一家写专门分支。

| 报告项 | 订阅自己怎么给 | Claude Code 本轮依据 |
| --- | --- | --- |
| 程序与版本 | 插件解析可信绝对路径，报告程序文件身份和版本 | 已实测 `claude --version`；程序路径沿用现有本机助手环境变量的项目绑定方式需用户确认 |
| 登录状态 | 只读检查自己的账号；统一状态为就绪/未登录/登录方式不符/无法核对 | 已实测 `claude auth status --json`；只接受订阅方式，`authMethod` 为 `api_key` 或带 `apiKeySource` 时归为登录方式不符；检查失败归无法核对 |
| 可用模型 | 由订阅自己的模型目录/命令报告；不能确认就不编造 | 帮助只列出 `--model` 接受别名或完整名称，没有列出可用模型列表的命令；需要决定是只报告默认/已配置模型，还是做一次有界的真实探测（推测） |
| 支持能力 | 输入类型、输出类型、是否支持工具、可承担的角色 | 文字与工具调用需实测；图片输入和输出、思考配置等未经实测只报未知/不支持；两种角色各自由会话提示和工具集决定，不写死一家能力 |
| 会话与工具 | 插件打开自己的常驻会话，把 Reduction 工具按该订阅支持的协议提供 | Claude Code 用流式输入输出和本机 MCP；Codex 用 App Server；通用层只认同一份模型会话、工具声明、授权和回执契约 |

登录状态和模型/能力都只由该订阅实现报告；Reduction 通用层不做“某家命令输出文字”的判断，也不把未确认能力说成已支持。订阅不覆盖听写整理、识图、论文翻译等其他模型调用；角色未选订阅时不启动对应本机进程。

## 需要你定的选择

1. **本机订阅登录**：现在本机 Claude Code 是 API 密钥方式，无法做真实订阅空载测量。是否准备一个 Claude 订阅登录并去掉/隔离设置里的 `ANTHROPIC_API_KEY` 后再跑测量和验收？（本轮没有动任何登录或用户设置。）
2. **启动配置**：是否接受用 `--safe-mode` + 空设置来源 + 替换系统提示 + `--tools ""` + 严格 MCP 配置作为订阅角色的唯一启动配置；`--bare` 因为不读 OAuth 只能放弃。若实测仍去不掉任何自带上下文或内置工具，是否同意按“不接入”处理，而不是退而求其次。
3. **两种角色的工具范围**：分配者只给只读/决策工具，执行者通过 Reduction 沙箱工具读写文件和执行命令；是否同意执行者也不直接挂载项目目录、完全经由 MCP 工具访问工作区。
4. **CLI 内部工具循环的接入方式**：是否接受 Claude Code 在自己的会话里经 Reduction 的 MCP 端点多轮调用工具、最终交回结果（Reduction 记录每次授权与回执）；还是要求工具往返仍由现有 Reduction 模型循环逐次驱动。前者更符合常驻会话和只发新增输入；后者需要另外的协议设计。
5. **模型列表来源**：本机帮助没有模型列表命令。可先只报告默认模型/设置中指定的模型，不花请求探测；也可允许一次有上限的真实探测来核对可用模型和图片能力。
6. **会话落盘与续接**：续接需要 Claude Code 把会话保存在本机（`--no-session-persistence` 就不能续接）。是否允许保存在 Claude Code 自己的配置目录并约定清理，还是要求单独隔离的配置目录/会话目录。
7. **本轮后是否实施**：本轮只交文档和测量脚本；实施顺序建议先等 s51（Codex 常驻会话）和 s50（通用 MCP 三项能力）落地，再按本设计接 Claude Code 插件、回环 MCP 端点和状态机验收。

## 过程状态机

### 订阅登录只读检查

```mermaid
stateDiagram-v2
  state "等待检查" as Idle
  state "核对订阅" as Checking
  state "订阅就绪" as Ready
  state "尚未登录" as SignedOut
  state "登录方式不符" as WrongAuth
  state "无法核对" as Unavailable
  [*] --> Idle
  Idle --> Checking: CP01 请求检查本机程序与登录
  Checking --> Ready: CP02 确认订阅登录且程序可用
  Checking --> SignedOut: CP03 明确没有登录
  Checking --> WrongAuth: CP04 是 API 密钥或其他登录方式
  Checking --> Unavailable: CP05 程序缺失、超时或结果不合法
  SignedOut --> Checking: CP06 用户自行登录后再次检查
  WrongAuth --> Checking: CP06 用户自行登录后再次检查
  Ready --> [*]
  Unavailable --> [*]
```

| 边 | 实际可观察证据 |
| --- | --- |
| CP01 | 记录请求检查的角色与程序绝对路径；不登录、不登出 |
| CP02 | 命令行只读状态结果明确为已登录且登录方式是订阅，程序文件和版本可读回 |
| CP03 | 只读状态结果明确未登录；没有启动角色进程 |
| CP04 | 只读状态结果为 `api_key`、存在 API 密钥来源或其他非订阅方式；不启动进程、不发请求 |
| CP05 | 程序不可执行、超时、非 JSON 或字段缺失；只报告无法核对，不猜测成功 |
| CP06 | 用户在本机自行登录后重新检查；Reduction 不代登录、不改凭据 |

### 角色进程与会话

```mermaid
stateDiagram-v2
  state "尚未开启" as Absent
  state "核对程序与订阅" as Checking
  state "拒绝启动" as Refused
  state "启动或恢复中" as Starting
  state "会话可用" as Active
  state "断线待续接" as Disconnected
  state "收回中" as Reclaiming
  state "已停止" as Stopped
  state "退出未确认" as Unknown
  state "失败" as Failed
  [*] --> Absent
  Absent --> Checking: CC01 请求开启角色会话
  Checking --> Refused: CC02 程序或订阅登录不合要求
  Checking --> Starting: CC03 程序与订阅就绪且配置通过
  Starting --> Active: CC04 会话标识与 MCP 注册均已观察
  Starting --> Failed: CC05 启动或恢复失败且没有存活进程
  Active --> Active: CC06 只送新增输入并收到进展
  Active --> Disconnected: CC07 原会话断开且可续接
  Disconnected --> Starting: CC08 用原会话标识恢复
  Disconnected --> Failed: CC09 会话不存在、不属于该角色或无法恢复
  Active --> Reclaiming: CC10 取消、撤权、切库或角色结束
  Active --> Reclaiming: CC11 无进展窗口到期
  Reclaiming --> Stopped: CC12 进程树退出、端口关闭且令牌失效
  Reclaiming --> Unknown: CC13 退出或关闭无法确认
  Reclaiming --> Failed: CC14 无进展且确认退出
  Refused --> [*]
  Stopped --> [*]
  Unknown --> [*]
  Failed --> [*]
```

| 边 | 实际可观察证据 |
| --- | --- |
| CC01 | 宿主拿到开启请求、角色、工作区和程序路径；尚未启动进程 |
| CC02 | 只读登录结果不是订阅、程序不可执行或配置校验失败；实际进程数为零 |
| CC03 | 程序版本、订阅登录、角色提示版本、工具授权和临时工作目录都对应当前请求 |
| CC04 | 收到新启动进程的 PID、会话标识；回环 MCP 端口已登记且只列出该角色获准工具 |
| CC05 | 启动或恢复在取得会话前退出，退出码和进程树退出已核对；没有活进程 |
| CC06 | 本轮写入标准输入只有新增内容；收到实际流式输出、工具回执或进展事件，并刷新进展时间 |
| CC07 | 观察到原进程退出或管道断开；原会话标识和角色/目录/登录仍匹配 |
| CC08 | 用同一会话标识恢复，没有把旧对话作为新文字重发；新进程 PID 与旧会话身份核对一致 |
| CC09 | 恢复被拒绝、会话缺失或身份不匹配；没有另开新会话，记录原因 |
| CC10 | 记录取消/撤权/切库/结束事件，令牌代次递增，原句柄进入收回，不接受新调用 |
| CC11 | 进展时间最后更新点与无进展窗口对照到期；没有把心跳当成进展 |
| CC12 | 进程树退出回执、端口关闭、令牌调用被拒绝；三项都观察到才报告已停止 |
| CC13 | 进程仍存活或退出/端口关闭无法确认；保留 PID、会话和“退出未确认”，不自动重发 |
| CC14 | 无进展原因、令牌撤销和退出回执同时成立后报告失败；不把失败伪装成已停止 |

### 角色工具调用

```mermaid
stateDiagram-v2
  state "收到调用" as Requested
  state "核对调用" as Checked
  state "已拒绝" as Denied
  state "等待确认" as Confirming
  state "执行中" as Running
  state "已回执" as Returned
  state "失败或结果不明" as Failed
  state "已取消" as Cancelled
  [*] --> Requested
  Requested --> Checked: TC01 收到带会话令牌的工具调用
  Checked --> Denied: TC02 令牌、代次或角色授权不符或工具未声明
  Checked --> Confirming: TC03 会造成后果且需要用户确认
  Confirming --> Denied: TC04 用户拒绝、确认过期或目标变化
  Confirming --> Running: TC05 用户同意且绑定工具、目标和内容
  Checked --> Running: TC06 只读或可撤销动作且授权有效
  Running --> Returned: TC07 取得真实执行回执
  Running --> Failed: TC08 执行失败或结果不明
  Running --> Cancelled: TC09 取消、撤权或切库
  Denied --> [*]
  Returned --> [*]
  Failed --> [*]
  Cancelled --> [*]
```

| 边 | 实际可观察证据 |
| --- | --- |
| TC01 | 端点收到工具名、参数、会话令牌；记录调用编号、角色、会话和授权代次 |
| TC02 | 校验当前令牌、代次、工具在角色授权清单和参数；拒绝时工具本体执行次数为零 |
| TC03 | 按工具声明的副作用判断需要确认；确认绑定具体工具、目标和内容 |
| TC04 | 用户明确拒绝或确认过期/目标变化；没有执行副作用 |
| TC05 | 收到对应这次确认的同意；执行身份和参数与确认内容一致 |
| TC06 | 只读或可撤销动作在当前授权内执行；不产生越权路径、命令或地址 |
| TC07 | 返回实际结果和回执，宿主保存调用编号、参数摘要、结果及是否成功 |
| TC08 | 保留失败分类；不幂等且结果不明时先核对，不盲目重发 |
| TC09 | 立即拒绝新调用；取消原调用并保留已发生副作用的回执；收回整个进程见 CC10–CC14 |
